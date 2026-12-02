package org.qemu.x86android;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.app.GameManager;
import android.hardware.input.InputManager;
import android.view.Display;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.IBinder;
import android.os.SystemClock;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.Callable;
import java.util.function.Consumer;

/**
 * Full-screen VM display with a burger side menu for VM control, boot
 * media, input helpers, display/VM settings and qemu-img tools.
 */
public class MainActivity extends Activity implements DisplayView.Callback {

    private static final int REQ_DISK = 1;
    private static final int REQ_ISO = 2;
    private static final int REQ_TOOL_INFO = 3;
    private static final int REQ_TOOL_RESIZE = 4;
    private static final int REQ_TOOL_CONVERT = 5;
    private static final int REQ_TOOL_CHECK = 6;
    private static final int REQ_SHARE_FOLDER = 7;

    private VmPrefs prefs;
    private QemuLauncher launcher;
    private QemuService service;

    private DisplayView display;
    private View scrim;
    private ScrollView drawer;
    private LinearLayout menu;
    private TextView burger;
    private boolean drawerOpen;
    private int drawerWidth;

    private RfbClient rfb;
    private PenClient penClient;
    private PenClient touchClient;
    private int displayGen;
    private boolean started;
    private boolean bootPrompt;
    private String guestRes = "";

    private final QemuService.StateListener stateListener = running -> runOnUiThread(() -> {
        if (running) {
            connectDisplay();
        } else {
            disconnectDisplay("VM stopped. Open the menu (☰) to start it.");
            showExitReportIfAny();
        }
        updateKeepScreenOn();
        refreshMenu();
    });

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((QemuService.LocalBinder) binder).getService();
            service.addStateListener(stateListener);
            if (service.isRunning()) {
                connectDisplay();
            } else if (showExitReportIfAny()) {
                // the report dialog is shown first
            } else if (prefs.firstRun() || (prefs.diskPath() == null && prefs.isoPath() == null)) {
                prefs.setFirstRunDone();
                showBootMediaDialog();
            }
            updateKeepScreenOn();
            refreshMenu();
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
        }
    };

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        prefs = new VmPrefs(this);
        launcher = new QemuLauncher(this);
        if (Build.VERSION.SDK_INT >= 28) {
            WindowManager.LayoutParams lp = getWindow().getAttributes();
            lp.layoutInDisplayCutoutMode =
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES;
            getWindow().setAttributes(lp);
        }
        setContentView(buildUi());
        preferHighestRefreshRate();
        hideSystemUi();

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(
                "android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 0);
        }
    }

    // ------------------------------------------------------------------
    // Physical mice: usable at any time, announced when (dis)connected
    // ------------------------------------------------------------------

    private final java.util.Set<Integer> mice = new java.util.HashSet<>();

    private final InputManager.InputDeviceListener inputListener =
            new InputManager.InputDeviceListener() {
                @Override
                public void onInputDeviceAdded(int id) {
                    InputDevice d = InputDevice.getDevice(id);
                    if (isMouse(d) && mice.add(id)) {
                        toast("Mouse connected: " + d.getName() + ". It controls the VM pointer.");
                    }
                }

                @Override
                public void onInputDeviceRemoved(int id) {
                    if (mice.remove(id)) {
                        toast("Mouse disconnected");
                    }
                }

                @Override
                public void onInputDeviceChanged(int id) {
                }
            };

    private static boolean isMouse(InputDevice d) {
        return d != null && !d.isVirtual()
                && d.supportsSource(InputDevice.SOURCE_MOUSE)
                && !d.supportsSource(InputDevice.SOURCE_TOUCHSCREEN)
                && !d.supportsSource(InputDevice.SOURCE_STYLUS);
    }

    /** Ask for the display's highest refresh rate at the current resolution. */
    private void preferHighestRefreshRate() {
        Display disp = getWindowManager().getDefaultDisplay();
        Display.Mode cur = disp.getMode();
        Display.Mode best = cur;
        for (Display.Mode m : disp.getSupportedModes()) {
            if (m.getPhysicalWidth() == cur.getPhysicalWidth()
                    && m.getPhysicalHeight() == cur.getPhysicalHeight()
                    && m.getRefreshRate() > best.getRefreshRate()) {
                best = m;
            }
        }
        WindowManager.LayoutParams lp = getWindow().getAttributes();
        lp.preferredDisplayModeId = best.getModeId();
        getWindow().setAttributes(lp);
    }

    /** Android game mode (set by Samsung Game Booster / Game Dashboard). */
    private String gameModeName() {
        if (Build.VERSION.SDK_INT < 31) {
            return null;
        }
        GameManager gm = getSystemService(GameManager.class);
        if (gm == null) {
            return null;
        }
        switch (gm.getGameMode()) {
            case GameManager.GAME_MODE_PERFORMANCE:
                return "Performance";
            case GameManager.GAME_MODE_BATTERY:
                return "Battery saver";
            case GameManager.GAME_MODE_STANDARD:
                return "Standard";
            default:
                return "Not set";
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        started = true;
        InputManager im = getSystemService(InputManager.class);
        im.registerInputDeviceListener(inputListener, null);
        for (int id : im.getInputDeviceIds()) {
            if (isMouse(InputDevice.getDevice(id))) {
                mice.add(id);
            }
        }
        bindService(new Intent(this, QemuService.class), conn, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onStop() {
        started = false;
        getSystemService(InputManager.class).unregisterInputDeviceListener(inputListener);
        disconnectDisplay("VM running in the background");
        if (service != null) {
            service.removeStateListener(stateListener);
        }
        unbindService(conn);
        service = null;
        super.onStop();
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) {
            hideSystemUi();
        }
    }

    @Override
    public void onConfigurationChanged(Configuration newConfig) {
        // Rotation is handled in place (see configChanges in the manifest):
        // DisplayView gets its new size and asks the guest to follow.
        super.onConfigurationChanged(newConfig);
        drawerWidth = computeDrawerWidth();
        drawer.getLayoutParams().width = drawerWidth;
        drawer.requestLayout();
        if (!drawerOpen) {
            drawer.setTranslationX(-drawerWidth);
        }
        hideSystemUi();
    }

    @SuppressWarnings("deprecation")
    @Override
    public void onBackPressed() {
        if (drawerOpen) {
            closeDrawer();
        } else {
            openDrawer();
        }
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        // A mouse right-click is also reported as BACK; the display view
        // already handled the button itself.
        if (event.getKeyCode() == KeyEvent.KEYCODE_BACK
                && event.getSource() == InputDevice.SOURCE_MOUSE) {
            return true;
        }
        return super.dispatchKeyEvent(event);
    }

    @SuppressWarnings("deprecation")
    private void hideSystemUi() {
        getWindow().getDecorView().setSystemUiVisibility(
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        | View.SYSTEM_UI_FLAG_FULLSCREEN
                        | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                        | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                        | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    private void updateKeepScreenOn() {
        if (service != null && service.isRunning()) {
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        } else {
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    // ------------------------------------------------------------------
    // Layout: display + burger button + side drawer
    // ------------------------------------------------------------------

    private View buildUi() {
        FrameLayout root = new FrameLayout(this);
        root.setBackgroundColor(Color.BLACK);

        display = new DisplayView(this);
        display.setCallback(this);
        display.setOnPenSeen(() -> {
            if (SPen.isSamsung() && !prefs.spenSeen()) {
                prefs.setSpenSeen();
                toast("S Pen detected: it can be used as a pen tablet in the VM "
                        + "(Settings \u2192 S Pen)");
            }
        });
        display.setScale(prefs.scale());
        int[] fixed = prefs.fixedResolution();
        if (fixed[0] > 0) {
            display.setFixedResolution(fixed[0], fixed[1]);
        }
        display.detach("VM not running. Open the menu (☰) to start it.");
        root.addView(display, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        burger = new TextView(this);
        burger.setText("☰");
        burger.setTextColor(Color.WHITE);
        burger.setTextSize(TypedValue.COMPLEX_UNIT_SP, 22);
        burger.setGravity(Gravity.CENTER);
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0x66000000);
        burger.setBackground(bg);
        burger.setAlpha(0.7f);
        burger.setContentDescription("Menu");
        burger.setOnClickListener(v -> openDrawer());
        FrameLayout.LayoutParams blp = new FrameLayout.LayoutParams(dp(44), dp(44),
                Gravity.TOP | Gravity.START);
        blp.setMargins(dp(8), dp(8), 0, 0);
        root.addView(burger, blp);

        scrim = new View(this);
        scrim.setBackgroundColor(0x99000000);
        scrim.setVisibility(View.GONE);
        scrim.setOnClickListener(v -> closeDrawer());
        root.addView(scrim, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        drawerWidth = computeDrawerWidth();
        drawer = new ScrollView(this);
        drawer.setBackgroundColor(0xFF1F2023);
        drawer.setElevation(dp(16));
        drawer.setTranslationX(-drawerWidth);
        drawer.setVisibility(View.INVISIBLE);
        menu = new LinearLayout(this);
        menu.setOrientation(LinearLayout.VERTICAL);
        menu.setPadding(0, dp(8), 0, dp(24));
        drawer.addView(menu);
        root.addView(drawer, new FrameLayout.LayoutParams(drawerWidth,
                ViewGroup.LayoutParams.MATCH_PARENT, Gravity.START));
        return root;
    }

    private int computeDrawerWidth() {
        int w = getResources().getDisplayMetrics().widthPixels;
        return Math.min(dp(320), Math.round(w * 0.85f));
    }

    private void openDrawer() {
        refreshMenu();
        drawerOpen = true;
        drawer.setVisibility(View.VISIBLE);
        scrim.setVisibility(View.VISIBLE);
        scrim.setAlpha(0f);
        scrim.animate().alpha(1f).setDuration(200).start();
        drawer.animate().translationX(0).setDuration(200).start();
        burger.setVisibility(View.GONE);
    }

    private void closeDrawer() {
        if (!drawerOpen) {
            return;
        }
        drawerOpen = false;
        scrim.animate().alpha(0f).setDuration(200)
                .withEndAction(() -> scrim.setVisibility(View.GONE)).start();
        drawer.animate().translationX(-drawerWidth).setDuration(200)
                .withEndAction(() -> drawer.setVisibility(View.INVISIBLE)).start();
        burger.setVisibility(View.VISIBLE);
        display.requestFocus();
    }

    // ------------------------------------------------------------------
    // Menu contents
    // ------------------------------------------------------------------

    private void refreshMenu() {
        if (menu == null) {
            return;
        }
        menu.removeAllViews();
        boolean running = service != null && service.isRunning();
        boolean paused = running && service.launcher().isPaused();

        TextView title = new TextView(this);
        title.setText("QEMU x86_64");
        title.setTextColor(Color.WHITE);
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 20);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        title.setPadding(dp(16), dp(12), dp(16), 0);
        menu.addView(title);
        TextView status = new TextView(this);
        status.setText(!running ? "Stopped" : (paused ? "Paused" : "Running")
                + (guestRes.isEmpty() ? "" : " · screen " + guestRes));
        status.setTextColor(running ? 0xFF8BC34A : 0xFFAAAAAA);
        status.setPadding(dp(16), dp(2), dp(16), dp(8));
        menu.addView(status);

        header("Virtual machine");
        if (!running) {
            item("▶  Start VM", bootSummary(), this::startVm);
        } else {
            item(paused ? "▶  Resume" : "⏸  Pause", null, () -> monitor(() ->
                    service.launcher().setPaused(!service.launcher().isPaused())));
            item("⏻  Power button", "Ask the guest OS to shut down (ACPI)",
                    () -> monitor(() -> service.launcher().powerDown()));
            item("↻  Reset", "Hard reset the VM", () -> confirm("Reset the VM?",
                    "Unsaved data in the guest will be lost.",
                    () -> monitor(() -> service.launcher().reset())));
            item("■  Force stop", "Kill QEMU immediately", () -> confirm("Force stop?",
                    "Like pulling the power cord. Unsaved data in the guest will be lost.",
                    () -> service.stopVm()));
        }

        header("Boot media");
        item("Hard disk (qcow2)", name(prefs.diskPath()), this::diskMenu);
        item("CD/DVD (ISO)", name(prefs.isoPath()), this::isoMenu);
        item("Boot order", prefs.bootFromCd() ? "CD first, then disk" : "Disk first, then CD",
                () -> {
                    prefs.setBootFromCd(!prefs.bootFromCd());
                    refreshMenu();
                    openDrawerSilently();
                });

        header("Keyboard & mouse");
        item("⌨  Show keyboard", null, () -> display.postDelayed(display::showKeyboard, 250));
        item("Ctrl + Alt + Del", null, () -> display.sendKeyCombo(
                KeyMap.XK_Control_L, KeyMap.XK_Alt_L, KeyMap.XK_Delete));
        item("Esc", null, () -> display.sendKeyCombo(KeyMap.XK_Escape));
        item("Tab", null, () -> display.sendKeyCombo(KeyMap.XK_Tab));
        item("Windows / Super key", null, () -> display.sendKeyCombo(KeyMap.XK_Super_L));
        item("Alt + Tab", null, () -> display.sendKeyCombo(KeyMap.XK_Alt_L, KeyMap.XK_Tab));
        item("Alt + F4", null, () -> display.sendKeyCombo(KeyMap.XK_Alt_L, KeyMap.XK_F1 + 3));
        item("Function keys…", "F1 – F12", this::functionKeys);
        TextView hint = new TextView(this);
        hint.setText("Tap = click · long press = right click · drag = drag · "
                + "two fingers = scroll. Back button opens this menu.");
        hint.setTextColor(0xFF888888);
        hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hint.setPadding(dp(16), dp(4), dp(16), dp(4));
        menu.addView(hint);

        header("Display");
        int[] fixedRes = prefs.fixedResolution();
        item("Screen resolution", (fixedRes[0] > 0 ? "Fixed " + sizeString(fixedRes)
                        : Math.round(prefs.scale() * 100) + "% of the phone screen ("
                        + sizeString(display.desiredGuestSize()) + ")")
                        + ". Changes apply live with virtio-vga.", this::scaleDialog);
        String gm = gameModeName();
        if (gm != null) {
            item("Game mode", gm + " (set it in Samsung Game Booster / Game Launcher)",
                    () -> toast("Add this app to Game Launcher, then choose the performance "
                            + "profile in Game Booster"));
        }
        item("Fit VM to screen now", "Re-send the phone screen size to the guest",
                display::fitGuestToScreen);
        item("Display adapter", displayName(prefs.display()), () -> choice(
                "Display adapter (next start)",
                new String[]{"virtio-vga: follows phone size and rotation "
                        + "(Linux, Windows with virtio-win driver)",
                        "Standard VGA: size set at boot",
                        "Cirrus: Windows XP / 2000 / older systems"},
                "std".equals(prefs.display()) ? 1 : "cirrus".equals(prefs.display()) ? 2 : 0,
                i -> prefs.setDisplay(i == 1 ? "std" : i == 2 ? "cirrus" : "virtio")));

        header("Settings (next start)");
        item("Preset: Windows XP / old systems",
                "pc machine, IDE disk, Cirrus display, XP-compatible ACPI",
                () -> {
                    prefs.setTouchscreen(false);   // no touch drivers in XP
                    prefs.setAcpi(true);
                    prefs.setXpAcpiCompat(true);
                    prefs.setMachine("pc");
                    prefs.setDiskInterface("ide");
                    prefs.setDisplay("cirrus");
                    toast("Preset applied (next start)");
                });
        item("Preset: modern systems", "q35, IDE/SATA disk, virtio-vga (rotation)",
                () -> {
                    prefs.setTouchscreen(true);
                    prefs.setAcpi(true);
                    prefs.setXpAcpiCompat(false);
                    prefs.setMachine("q35");
                    prefs.setDiskInterface("ide");
                    prefs.setDisplay("virtio");
                    toast("Preset applied (next start)");
                });
        item("Memory", prefs.memoryMb() + " MiB", () -> numberDialog("Memory (MiB)",
                prefs.memoryMb(), 128, 16384, prefs::setMemoryMb));
        item("CPUs", Integer.toString(prefs.cpus()), () -> numberDialog("Virtual CPUs",
                prefs.cpus(), 1, 16, prefs::setCpus));
        item("Machine", "q35".equals(prefs.machine()) ? "q35 (modern)" : "pc / i440fx (legacy)",
                () -> choice("Machine type", new String[]{"q35 (modern, SATA disk)",
                                "pc / i440fx (legacy, IDE disk: Windows XP and older)"},
                        "q35".equals(prefs.machine()) ? 0 : 1,
                        i -> prefs.setMachine(i == 0 ? "q35" : "pc")));
        item("Disk interface", "virtio".equals(prefs.diskInterface())
                        ? "VirtIO (fast, needs drivers)" : "IDE/SATA (works everywhere)",
                () -> choice("Disk interface", new String[]{"IDE / SATA (no drivers needed)",
                                "VirtIO block (faster, needs virtio drivers)"},
                        "virtio".equals(prefs.diskInterface()) ? 1 : 0,
                        i -> prefs.setDiskInterface(i == 1 ? "virtio" : "ide")));
        item("Touch input", prefs.touchscreen()
                        ? "Touchscreen: fingers touch the VM's screen (Windows 7+ / Linux)"
                        : "Mouse: tap = click, long press = right click (Windows XP)",
                () -> {
                    prefs.setTouchscreen(!prefs.touchscreen());
                    toast("Applies at the next VM start");
                    refreshMenu();
                    openDrawerSilently();
                });
        if (SPen.supported(this, prefs)) {
            item("S Pen", prefs.spenEnabled()
                            ? "Pen tablet with pressure and tilt (Windows 7+ / Linux); "
                            + "Windows XP: turn off to use it as a mouse"
                            : "Off: the S Pen works as a mouse",
                    () -> {
                        prefs.setSpenEnabled(!prefs.spenEnabled());
                        toast("Applies at the next VM start");
                        refreshMenu();
                        openDrawerSilently();
                    });
        }
        item("Phone disk", prefs.shareEnabled()
                        ? "On: drive PHONE shows " + shortPath(prefs.sharePath())
                        : "Off (show the phone's files as a disk in the VM)",
                () -> {
                    prefs.setShareEnabled(!prefs.shareEnabled());
                    if (prefs.shareEnabled()) {
                        checkShareAccess();
                    }
                    refreshMenu();
                    openDrawerSilently();
                });
        item("Phone disk folder", shortPath(prefs.sharePath()), this::shareFolderDialog);
        item("ACPI compatibility for Windows XP / 2003", prefs.xpAcpiCompat()
                        ? "On (no 64-bit PCI window: avoids STOP 0xA5)" : "Off",
                () -> {
                    prefs.setXpAcpiCompat(!prefs.xpAcpiCompat());
                    refreshMenu();
                    openDrawerSilently();
                });
        item("ACPI", prefs.acpi() ? "On" : "Off (no ACPI tables; 64-bit Windows needs ACPI)",
                () -> {
                    prefs.setAcpi(!prefs.acpi());
                    refreshMenu();
                    openDrawerSilently();
                });
        item("Network", prefs.network() ? "On (NAT, e1000)" : "Off", () -> {
            prefs.setNetwork(!prefs.network());
            refreshMenu();
            openDrawerSilently();
        });
        item("JIT mode", jitName(prefs.jitMode()), () -> choice("JIT mode (next start)",
                new String[]{"Default (multi-threaded)",
                        "Single-threaded (slower, most compatible)",
                        "Split W^X (separate write/execute mappings)",
                        "BTI protection on (hardening; may crash on some phones)"},
                "single".equals(prefs.jitMode()) ? 1 : "splitwx".equals(prefs.jitMode()) ? 2
                        : "bti".equals(prefs.jitMode()) ? 3 : 0,
                i -> prefs.setJitMode(i == 1 ? "single" : i == 2 ? "splitwx" : i == 3 ? "bti"
                        : "default")));
        item("Extra QEMU arguments", prefs.extraArgs().isEmpty() ? "none" : prefs.extraArgs(),
                () -> textDialog("Extra QEMU arguments", prefs.extraArgs(),
                        InputType.TYPE_CLASS_TEXT, prefs::setExtraArgs));

        header("Tools");
        item("Create qcow2 disk…", "qemu-img create", this::createDiskDialog);
        item("Disk image info…", "qemu-img info", () -> pickForTool(REQ_TOOL_INFO));
        item("Check disk image…", "qemu-img check", () -> pickForTool(REQ_TOOL_CHECK));
        item("Resize disk image…", "qemu-img resize", () -> pickForTool(REQ_TOOL_RESIZE));
        item("Convert image to qcow2…", "raw, vmdk, vdi, vhdx → qcow2",
                () -> pick(REQ_TOOL_CONVERT));
        item("QEMU monitor & log", "Run monitor commands, see QEMU output", this::consoleDialog);
        item("Last stop report", "Why QEMU last stopped, with its log", () -> {
            ExitReport r = ExitReport.last(this);
            if (r == null) {
                toast("QEMU has not stopped yet");
            } else {
                showExitReport(r);
            }
        });
        if (!StoragePaths.hasAllFilesAccess(this)) {
            item("Allow file access", "Use disks and ISOs where they are, without copying",
                    this::requestAllFilesAccess);
        }
        item("Exit", running ? "Stops the VM" : null, () -> {
            if (service != null && service.isRunning()) {
                confirm("Exit?", "The VM will be stopped.", () -> {
                    service.stopVm();
                    finishAndRemoveTask();
                });
            } else {
                finishAndRemoveTask();
            }
        });
    }

    /** Re-opens the drawer after a toggle item closed it. */
    private void openDrawerSilently() {
        display.post(this::openDrawer);
    }

    private void header(String text) {
        TextView t = new TextView(this);
        t.setText(text.toUpperCase());
        t.setTextColor(0xFF64B5F6);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(dp(16), dp(16), dp(16), dp(4));
        menu.addView(t);
    }

    private void item(String title, String subtitle, Runnable action) {
        menu.addView(menuRow(title, subtitle, () -> {
            closeDrawer();
            action.run();
        }));
    }

    private View menuRow(String title, String subtitle, Runnable action) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(dp(16), dp(10), dp(16), dp(10));
        TypedValue tv = new TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, tv, true);
        row.setBackgroundResource(tv.resourceId);
        row.setClickable(true);
        row.setOnClickListener(v -> action.run());
        TextView t = new TextView(this);
        t.setText(title);
        t.setTextColor(Color.WHITE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        row.addView(t);
        if (subtitle != null) {
            TextView s = new TextView(this);
            s.setText(subtitle);
            s.setTextColor(0xFFAAAAAA);
            s.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            row.addView(s);
        }
        return row;
    }

    // ------------------------------------------------------------------
    // VM control
    // ------------------------------------------------------------------

    private interface MonitorAction {
        void run() throws IOException;
    }

    private void monitor(MonitorAction a) {
        try {
            a.run();
        } catch (Exception e) {
            toast("Monitor: " + e.getMessage());
        }
        display.postDelayed(this::refreshMenu, 300);
    }

    private void startVm() {
        if (service == null) {
            toast("Service not ready, try again");
            return;
        }
        if (service.isRunning()) {
            toast("VM already running");
            return;
        }
        if (prefs.diskPath() == null && prefs.isoPath() == null) {
            showBootMediaDialog();
            return;
        }
        if (!launcher.systemBinary().exists()) {
            alert("QEMU not found", "The APK does not contain " + launcher.systemBinary().getName()
                    + ". Rebuild it with android/build-qemu-android.sh or use the prebuilt binaries.");
            return;
        }
        int[] size = display.desiredGuestSize();
        VmConfig cfg = prefs.toConfig(size[0], size[1]);
        cfg.spen = prefs.spenEnabled() && SPen.supported(this, prefs);
        service.clearLog();
        guestRes = "";
        display.detach("Starting VM…");
        startForegroundService(new Intent(this, QemuService.class)
                .putExtra(QemuService.EXTRA_CONFIG, cfg));
    }

    // ------------------------------------------------------------------
    // Display connection (QEMU VNC server on a unix socket)
    // ------------------------------------------------------------------

    private void connectDisplay() {
        if (rfb != null || !started) {
            return;
        }
        final int gen = ++displayGen;
        final File sockFile = launcher.vncSocket();
        display.detach("Connecting to the VM display…");
        new Thread(() -> {
            for (int attempt = 0; attempt < 200; attempt++) {
                QemuService s = service;
                if (gen != displayGen || s == null || !s.isRunning()) {
                    return;
                }
                if (sockFile.exists()) {
                    LocalSocket ls = new LocalSocket();
                    try {
                        ls.connect(new LocalSocketAddress(sockFile.getAbsolutePath(),
                                LocalSocketAddress.Namespace.FILESYSTEM));
                        RfbClient c = new RfbClient(ls.getInputStream(), ls.getOutputStream(),
                                listenerFor(gen));
                        c.setOnClose(() -> {
                            try {
                                ls.close();
                            } catch (IOException ignored) {
                                // already closed
                            }
                        });
                        c.handshake();
                        runOnUiThread(() -> {
                            if (gen != displayGen) {
                                c.close();
                                return;
                            }
                            rfb = c;
                            display.attach(c);
                            display.requestFocus();
                            connectPen(gen);
                            connectTouch(gen);
                        });
                        c.run();
                        return;
                    } catch (IOException e) {
                        try {
                            ls.close();
                        } catch (IOException ignored) {
                            // ignore
                        }
                    }
                }
                SystemClock.sleep(100);
            }
        }, "vm-display").start();
    }

    /** Forwards to the display view, but ignores events of stale connections. */
    private RfbClient.Listener listenerFor(int gen) {
        return new RfbClient.Listener() {
            @Override
            public void onFramebufferResized(int w, int h) {
                display.onFramebufferResized(w, h);
            }

            @Override
            public void onFramebufferUpdated(int x, int y, int w, int h) {
                display.onFramebufferUpdated(x, y, w, h);
            }

            @Override
            public void onUpdateComplete() {
                display.onUpdateComplete();
            }

            @Override
            public void onDesktopSizeReply(int reason, int status, int w, int h) {
                display.onDesktopSizeReply(reason, status, w, h);
            }

            @Override
            public void onDisconnected(Exception error) {
                runOnUiThread(() -> {
                    if (gen != displayGen) {
                        return;
                    }
                    rfb = null;
                    boolean running = service != null && service.isRunning();
                    display.detach(running ? "Display disconnected, reconnecting…"
                            : "VM stopped. Open the menu (☰) to start it.");
                    if (running && started) {
                        display.postDelayed(MainActivity.this::connectDisplay, 500);
                    }
                });
            }
        };
    }

    /** Connects the fingers to QEMU's touchscreen, if the VM has one. */
    private void connectTouch(int gen) {
        File sock = launcher.touchSocket();
        if (!sock.exists()) {
            return;
        }
        new Thread(() -> {
            for (int attempt = 0; attempt < 50 && gen == displayGen; attempt++) {
                try {
                    PenClient c = PenClient.connect(sock.getAbsolutePath());
                    runOnUiThread(() -> {
                        if (gen != displayGen) {
                            c.close();
                            return;
                        }
                        touchClient = c;
                        display.setTouch(c);
                    });
                    return;
                } catch (IOException e) {
                    SystemClock.sleep(100);
                }
            }
        }, "touch-connect").start();
    }

    /** Connects the S Pen to QEMU's pen tablet, if the VM has one. */
    private void connectPen(int gen) {
        File sock = launcher.penSocket();
        if (!sock.exists()) {
            return;
        }
        new Thread(() -> {
            for (int attempt = 0; attempt < 50 && gen == displayGen; attempt++) {
                try {
                    PenClient c = PenClient.connect(sock.getAbsolutePath());
                    runOnUiThread(() -> {
                        if (gen != displayGen) {
                            c.close();
                            return;
                        }
                        penClient = c;
                        display.setPen(c);
                    });
                    return;
                } catch (IOException e) {
                    SystemClock.sleep(100);
                }
            }
        }, "pen-connect").start();
    }

    private void disconnectDisplay(String message) {
        PenClient tc = touchClient;
        touchClient = null;
        display.setTouch(null);
        if (tc != null) {
            tc.close();
        }
        PenClient pc = penClient;
        penClient = null;
        display.setPen(null);
        if (pc != null) {
            pc.close();
        }
        displayGen++;
        RfbClient c = rfb;
        rfb = null;
        if (c != null) {
            c.close();
        }
        display.detach(message);
    }

    @Override
    public void onGuestResolution(int width, int height) {
        guestRes = width + "×" + height;
    }

    @Override
    public void onDisplayDisconnected(Exception error) {
        // handled by listenerFor()
    }

    // ------------------------------------------------------------------
    // Boot media
    // ------------------------------------------------------------------

    private String bootSummary() {
        String d = prefs.diskPath(), i = prefs.isoPath();
        if (d == null && i == null) {
            return "Choose a qcow2 disk and/or an ISO first";
        }
        return (d != null ? "Disk: " + new File(d).getName() : "No disk")
                + (i != null ? " · ISO: " + new File(i).getName() : "");
    }

    /** Asks for a qcow2 disk and/or an ISO, then offers to start. */
    private void showBootMediaDialog() {
        if (isFinishing()) {
            return;
        }
        bootPrompt = true;
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(8), 0, 0);
        TextView summary = new TextView(this);
        summary.setText("Hard disk (qcow2): " + name(prefs.diskPath())
                + "\nCD/DVD (ISO): " + name(prefs.isoPath())
                + "\n\nPick a qcow2 disk image, an ISO, or both.");
        summary.setPadding(dp(24), 0, dp(24), dp(8));
        box.addView(summary);
        AlertDialog[] dlg = new AlertDialog[1];
        Runnable[] actions = {
                () -> pick(REQ_DISK),
                this::createDiskDialog,
                () -> pick(REQ_ISO),
        };
        String[] titles = {"Choose existing qcow2 disk…", "Create new qcow2 disk…",
                "Choose ISO image…"};
        for (int i = 0; i < titles.length; i++) {
            final Runnable a = actions[i];
            box.addView(menuRow(titles[i], null, () -> {
                dlg[0].dismiss();
                a.run();
            }));
        }
        boolean ready = prefs.diskPath() != null || prefs.isoPath() != null;
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("Boot media")
                .setView(box)
                .setNegativeButton("Close", (d, w) -> bootPrompt = false)
                .setOnCancelListener(d -> bootPrompt = false);
        if (ready) {
            b.setPositiveButton("Start VM", (d, w) -> {
                bootPrompt = false;
                startVm();
            });
        }
        dlg[0] = b.show();
    }

    private void diskMenu() {
        String[] items = {"Choose qcow2 file…", "Create new qcow2 disk…", "Remove disk"};
        new AlertDialog.Builder(this).setTitle("Hard disk: " + name(prefs.diskPath()))
                .setItems(items, (d, i) -> {
                    if (i == 0) {
                        pick(REQ_DISK);
                    } else if (i == 1) {
                        createDiskDialog();
                    } else {
                        prefs.setDiskPath(null);
                        refreshMenu();
                    }
                }).show();
    }

    private void isoMenu() {
        String[] items = {"Choose ISO file…", "Eject"};
        new AlertDialog.Builder(this).setTitle("CD/DVD: " + name(prefs.isoPath()))
                .setItems(items, (d, i) -> {
                    if (i == 0) {
                        pick(REQ_ISO);
                    } else {
                        prefs.setIsoPath(null);
                        if (service != null && service.isRunning()) {
                            monitor(() -> service.launcher().ejectCd());
                        }
                        refreshMenu();
                    }
                }).show();
    }

    private void pick(int request) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        if (request == REQ_ISO) {
            i.putExtra(Intent.EXTRA_MIME_TYPES, new String[]{
                    "application/x-iso9660-image", "application/octet-stream", "*/*"});
        }
        try {
            startActivityForResult(i, request);
        } catch (RuntimeException e) {
            toast("No file picker available");
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            if (bootPrompt && (requestCode == REQ_DISK || requestCode == REQ_ISO)) {
                showBootMediaDialog();
            }
            return;
        }
        Uri uri = data.getData();
        switch (requestCode) {
            case REQ_SHARE_FOLDER: {
                String path = StoragePaths.resolveTree(uri);
                if (path == null) {
                    alert("Unsupported folder", "Choose a folder in the phone's internal "
                            + "storage or on an SD card.");
                } else {
                    prefs.setSharePath(path);
                    prefs.setShareEnabled(true);
                    checkShareAccess();
                    refreshMenu();
                }
                break;
            }
            case REQ_DISK:
                usePicked(uri, true);
                break;
            case REQ_ISO:
                usePicked(uri, false);
                break;
            case REQ_TOOL_INFO:
            case REQ_TOOL_CHECK:
            case REQ_TOOL_RESIZE:
            case REQ_TOOL_CONVERT:
                withPath(uri, requestCode != REQ_TOOL_RESIZE, f -> runTool(requestCode, f));
                break;
            default:
                break;
        }
    }

    /** Uses a picked disk/ISO in place if possible, else offers access or a copy. */
    private void usePicked(Uri uri, boolean isDisk) {
        String path = StoragePaths.resolve(this, uri);
        File f = path == null ? null : new File(path);
        if (f != null && f.canRead() && (!isDisk || f.canWrite())) {
            applyMedia(f.getPath(), isDisk);
            return;
        }
        boolean access = StoragePaths.hasAllFilesAccess(this);
        AlertDialog.Builder b = new AlertDialog.Builder(this)
                .setTitle("Can't use the file in place")
                .setMessage((isDisk
                        ? "QEMU needs direct read/write access to the disk image."
                        : "QEMU needs direct access to the ISO file.")
                        + (access ? "\n\nThis location can't be opened directly. "
                        + "You can copy the file into the app's storage instead."
                        : "\n\nAllow \"All files access\" for this app, then choose the "
                        + "file again, or copy it into the app's storage."))
                .setNeutralButton("Copy into app", (d, w) -> runBusy("Copying…",
                        () -> StoragePaths.copyIn(this, uri,
                                StoragePaths.importDir(this, isDisk ? "images" : "iso")).getPath(),
                        p -> applyMedia(p, isDisk)))
                .setNegativeButton("Cancel", (d, w) -> {
                    if (bootPrompt) {
                        showBootMediaDialog();
                    }
                });
        if (!access) {
            b.setPositiveButton("Allow access", (d, w) -> requestAllFilesAccess());
        }
        b.show();
    }

    private void applyMedia(String path, boolean isDisk) {
        if (isDisk) {
            if (!isQcow2(new File(path))) {
                alert("Not a qcow2 image", new File(path).getName() + " is not in qcow2 format. "
                        + "Use Tools → Convert image to qcow2 first.");
                return;
            }
            prefs.setDiskPath(path);
            if (service != null && service.isRunning()) {
                toast("The new disk is used the next time the VM starts");
            }
        } else {
            prefs.setIsoPath(path);
            if (service != null && service.isRunning()) {
                monitor(() -> service.launcher().changeCd(path));
                toast("ISO inserted");
            }
        }
        refreshMenu();
        if (bootPrompt) {
            showBootMediaDialog();
        }
    }

    private static boolean isQcow2(File f) {
        byte[] magic = new byte[4];
        try (InputStream in = new FileInputStream(f)) {
            return in.read(magic) == 4 && magic[0] == 'Q' && magic[1] == 'F'
                    && magic[2] == 'I' && (magic[3] & 0xFF) == 0xFB;
        } catch (IOException e) {
            return false;
        }
    }

    private void createDiskDialog() {
        File dir = StoragePaths.imageDir(this);
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        int n = 1;
        while (new File(dir, "disk" + n + ".qcow2").exists()) {
            n++;
        }
        EditText name = new EditText(this);
        name.setText("disk" + n + ".qcow2");
        name.setSingleLine(true);
        EditText size = new EditText(this);
        size.setText("32G");
        size.setSingleLine(true);
        TextView l1 = new TextView(this);
        l1.setText("File name");
        TextView l2 = new TextView(this);
        l2.setText("Size (e.g. 512M, 20G). Space is only used as the guest writes.");
        TextView l3 = new TextView(this);
        l3.setText("Saved in " + dir);
        l3.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        box.addView(l1);
        box.addView(name);
        box.addView(l2);
        box.addView(size);
        box.addView(l3);
        new AlertDialog.Builder(this).setTitle("New qcow2 disk").setView(box)
                .setPositiveButton("Create", (d, w) -> {
                    String nm = name.getText().toString().trim();
                    String sz = size.getText().toString().trim().toUpperCase();
                    if (!nm.matches("[A-Za-z0-9._ -]+")) {
                        toast("Invalid file name");
                        return;
                    }
                    if (!nm.endsWith(".qcow2")) {
                        nm += ".qcow2";
                    }
                    File img = new File(dir, nm);
                    runBusy("Creating disk…", () -> launcher.createQcow2(img, sz),
                            out -> applyMedia(img.getPath(), true));
                })
                .setNegativeButton("Cancel", (d, w) -> {
                    if (bootPrompt) {
                        showBootMediaDialog();
                    }
                })
                .show();
    }

    // ------------------------------------------------------------------
    // Tools
    // ------------------------------------------------------------------

    private void pickForTool(int request) {
        String disk = prefs.diskPath();
        if (disk == null) {
            pick(request);
            return;
        }
        new AlertDialog.Builder(this).setTitle("Which image?")
                .setItems(new String[]{"Current disk: " + new File(disk).getName(),
                        "Choose a file…"}, (d, i) -> {
                    if (i == 0) {
                        runTool(request, new File(disk));
                    } else {
                        pick(request);
                    }
                }).show();
    }

    private void withPath(Uri uri, boolean copyAllowed, Consumer<File> use) {
        String path = StoragePaths.resolve(this, uri);
        if (path != null && new File(path).canRead()) {
            use.accept(new File(path));
            return;
        }
        if (!StoragePaths.hasAllFilesAccess(this)) {
            AlertDialog.Builder b = new AlertDialog.Builder(this)
                    .setTitle("File access needed")
                    .setMessage("qemu-img needs to open the file directly. Allow "
                            + "\"All files access\" and choose the file again"
                            + (copyAllowed ? ", or work on a copy." : "."))
                    .setPositiveButton("Allow access", (d, w) -> requestAllFilesAccess())
                    .setNegativeButton("Cancel", null);
            if (copyAllowed) {
                b.setNeutralButton("Copy", (d, w) -> runBusy("Copying…",
                        () -> StoragePaths.copyIn(this, uri, getCacheDir()), use));
            }
            b.show();
        } else {
            toast("Can't open this location directly");
        }
    }

    private void runTool(int request, File f) {
        boolean inUse = service != null && service.isRunning()
                && f.getPath().equals(prefs.diskPath());
        switch (request) {
            case REQ_TOOL_INFO:
                runBusy("qemu-img info", () -> launcher.imageInfo(f), out -> showText("Image info", out));
                break;
            case REQ_TOOL_CHECK:
                if (inUse) {
                    toast("Stop the VM before checking its disk");
                    return;
                }
                runBusy("qemu-img check", () -> launcher.checkImage(f), out -> showText("Check", out));
                break;
            case REQ_TOOL_RESIZE:
                if (inUse) {
                    toast("Stop the VM before resizing its disk");
                    return;
                }
                textDialog("New size for " + f.getName() + " (e.g. 64G or +10G)", "+10G",
                        InputType.TYPE_CLASS_TEXT, size -> runBusy("Resizing…",
                                () -> launcher.resizeImage(f, size.trim().toUpperCase()),
                                out -> showText("Resize", out + "\nNow grow the partition "
                                        + "inside the guest OS.")));
                break;
            case REQ_TOOL_CONVERT: {
                String base = f.getName().replaceAll("\\.[^.]*$", "");
                File out = new File(StoragePaths.imageDir(this), base + ".qcow2");
                runBusy("Converting to qcow2…", () -> launcher.convertToQcow2(f, out),
                        r -> new AlertDialog.Builder(this).setTitle("Converted")
                                .setMessage("Created " + out)
                                .setPositiveButton("Use as VM disk",
                                        (d, w) -> applyMedia(out.getPath(), true))
                                .setNegativeButton("OK", null).show());
                break;
            }
            default:
                break;
        }
    }

    private void consoleDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(16), dp(8), dp(16), 0);
        TextView log = new TextView(this);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        log.setTextIsSelectable(true);
        ScrollView sv = new ScrollView(this);
        sv.addView(log);
        box.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(320)));
        LinearLayout row = new LinearLayout(this);
        EditText cmd = new EditText(this);
        cmd.setHint("e.g. info status");
        cmd.setSingleLine(true);
        Button send = new Button(this);
        send.setText("Send");
        row.addView(cmd, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
        row.addView(send);
        box.addView(row);

        QemuService s = service;
        QemuLauncher.LogListener l = line -> runOnUiThread(() -> {
            log.append(line + "\n");
            sv.post(() -> sv.fullScroll(View.FOCUS_DOWN));
        });
        if (s != null) {
            s.addLogListener(l);
        }
        send.setOnClickListener(v -> {
            String c = cmd.getText().toString().trim();
            if (c.isEmpty()) {
                return;
            }
            if (s == null || !s.isRunning()) {
                toast("VM not running");
                return;
            }
            l.onLine("(qemu) " + c);
            try {
                s.launcher().sendMonitorCommand(c);
            } catch (Exception e) {
                l.onLine("error: " + e.getMessage());
            }
            cmd.setText("");
        });
        new AlertDialog.Builder(this).setTitle("QEMU monitor & log").setView(box)
                .setPositiveButton("Close", null)
                .setOnDismissListener(d -> {
                    if (s != null) {
                        s.removeLogListener(l);
                    }
                })
                .show();
    }

    private void functionKeys() {
        String[] keys = new String[12];
        for (int i = 0; i < 12; i++) {
            keys[i] = "F" + (i + 1);
        }
        new AlertDialog.Builder(this).setTitle("Send key")
                .setItems(keys, (d, i) -> display.sendKeyCombo(KeyMap.XK_F1 + i)).show();
    }

    private void scaleDialog() {
        float[] scales = {1f, 0.75f, 0.5f, 0.33f};
        int[][] fixed = {{800, 600}, {1024, 768}, {1280, 720}, {1366, 768},
                {1600, 900}, {1920, 1080}};
        String[] labels = new String[scales.length + fixed.length];
        int[] cur = prefs.fixedResolution();
        int checked = -1;
        for (int i = 0; i < scales.length; i++) {
            labels[i] = "Match the screen, " + Math.round(scales[i] * 100) + "%";
            if (cur[0] == 0 && Math.abs(scales[i] - prefs.scale()) < 0.01f) {
                checked = i;
            }
        }
        for (int i = 0; i < fixed.length; i++) {
            labels[scales.length + i] = sizeString(fixed[i]);
            if (cur[0] == fixed[i][0] && cur[1] == fixed[i][1]) {
                checked = scales.length + i;
            }
        }
        new AlertDialog.Builder(this).setTitle("VM screen resolution")
                .setSingleChoiceItems(labels, checked, (d, i) -> {
                    if (i < scales.length) {
                        prefs.setFixedResolution(0, 0);
                        prefs.setScale(scales[i]);
                        display.setScale(scales[i]);
                    } else {
                        int[] r = fixed[i - scales.length];
                        prefs.setFixedResolution(r[0], r[1]);
                        display.setFixedResolution(r[0], r[1]);
                    }
                    d.dismiss();
                    boolean live = service != null && service.isRunning()
                            && "virtio".equals(prefs.display());
                    toast("VM screen: " + sizeString(display.desiredGuestSize())
                            + (live ? " (applied now)" : " (at next start / needs virtio-vga)"));
                }).show();
    }

    private void requestAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(StoragePaths.allFilesAccessIntent(this));
            } catch (RuntimeException e) {
                startActivity(new Intent(
                        android.provider.Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
            }
        } else {
            requestPermissions(new String[]{Manifest.permission.READ_EXTERNAL_STORAGE,
                    Manifest.permission.WRITE_EXTERNAL_STORAGE}, 1);
        }
    }

    // ------------------------------------------------------------------
    // Dialog helpers
    // ------------------------------------------------------------------

    private <T> void runBusy(String title, Callable<T> task, Consumer<T> done) {
        ProgressBar pb = new ProgressBar(this);
        pb.setIndeterminate(true);
        pb.setPadding(0, dp(16), 0, dp(16));
        AlertDialog d = new AlertDialog.Builder(this).setTitle(title).setView(pb)
                .setCancelable(false).show();
        new Thread(() -> {
            try {
                T r = task.call();
                runOnUiThread(() -> {
                    d.dismiss();
                    done.accept(r);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    d.dismiss();
                    alert("Error", String.valueOf(e.getMessage()));
                });
            }
        }, "busy").start();
    }

    private void showText(String title, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTypeface(Typeface.MONOSPACE);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        t.setTextIsSelectable(true);
        t.setPadding(dp(24), dp(8), dp(24), 0);
        ScrollView sv = new ScrollView(this);
        sv.addView(t);
        new AlertDialog.Builder(this).setTitle(title).setView(sv)
                .setPositiveButton("OK", null).show();
    }

    private void alert(String title, String msg) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(msg)
                .setPositiveButton("OK", null).show();
    }

    private void confirm(String title, String msg, Runnable yes) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(msg)
                .setPositiveButton("Yes", (d, w) -> yes.run())
                .setNegativeButton("Cancel", null).show();
    }

    private void choice(String title, String[] options, int checked, Consumer<Integer> pick) {
        new AlertDialog.Builder(this).setTitle(title)
                .setSingleChoiceItems(options, checked, (d, i) -> {
                    pick.accept(i);
                    d.dismiss();
                    refreshMenu();
                }).show();
    }

    private void numberDialog(String title, int value, int min, int max, Consumer<Integer> set) {
        textDialog(title + " (" + min + "–" + max + ")", Integer.toString(value),
                InputType.TYPE_CLASS_NUMBER, s -> {
                    try {
                        int v = Integer.parseInt(s.trim());
                        set.accept(Math.max(min, Math.min(max, v)));
                    } catch (NumberFormatException e) {
                        toast("Not a number");
                    }
                });
    }

    private void textDialog(String title, String value, int inputType, Consumer<String> set) {
        EditText e = new EditText(this);
        e.setText(value);
        e.setInputType(inputType);
        e.setSingleLine(true);
        FrameLayout box = new FrameLayout(this);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        box.addView(e);
        new AlertDialog.Builder(this).setTitle(title).setView(box)
                .setPositiveButton("OK", (d, w) -> {
                    set.accept(e.getText().toString());
                    refreshMenu();
                })
                .setNegativeButton("Cancel", null).show();
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    // ------------------------------------------------------------------
    // Phone disk (vvfat view of a phone folder)
    // ------------------------------------------------------------------

    private static String shortPath(String p) {
        String root = android.os.Environment.getExternalStorageDirectory().getAbsolutePath();
        if (p.equals(root)) {
            return "whole internal storage";
        }
        return p.startsWith(root + "/") ? p.substring(root.length() + 1) : p;
    }

    private void shareFolderDialog() {
        String root = android.os.Environment.getExternalStorageDirectory().getAbsolutePath();
        String[] items = {"Whole internal storage", "Download", "DCIM (photos)",
                "Documents", "Choose a folder\u2026"};
        new AlertDialog.Builder(this)
                .setTitle("Folder shown as the PHONE disk")
                .setItems(items, (d, i) -> {
                    if (i == 4) {
                        try {
                            startActivityForResult(
                                    new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), REQ_SHARE_FOLDER);
                        } catch (RuntimeException e) {
                            toast("No folder picker available");
                        }
                        return;
                    }
                    String[] sub = {"", "/Download", "/DCIM", "/Documents"};
                    prefs.setSharePath(root + sub[i]);
                    prefs.setShareEnabled(true);
                    checkShareAccess();
                    refreshMenu();
                }).show();
    }

    /** The QEMU process reads the folder directly: it needs "All files access". */
    private void checkShareAccess() {
        File dir = new File(prefs.sharePath());
        if (StoragePaths.hasAllFilesAccess(this) && dir.canRead()) {
            toast("PHONE disk: " + shortPath(prefs.sharePath())
                    + " (read-only for the phone, up to ~4 GB; applies at next start)");
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("File access needed")
                .setMessage("To show the phone's files in the VM, allow \"All files access\" "
                        + "for this app.")
                .setPositiveButton("Allow access", (d, w) -> requestAllFilesAccess())
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static String jitName(String j) {
        if ("single".equals(j)) {
            return "Single-threaded";
        }
        if ("splitwx".equals(j)) {
            return "Split W^X";
        }
        if ("bti".equals(j)) {
            return "BTI protection on";
        }
        return "Default (multi-threaded)";
    }

    // ------------------------------------------------------------------
    // Exit report: why QEMU stopped, with a copyable log
    // ------------------------------------------------------------------

    /** Shows the report of the last stop if it was not shown yet. */
    private boolean showExitReportIfAny() {
        ExitReport r = ExitReport.takeUnseen(this);
        if (r == null || isFinishing()) {
            return false;
        }
        showExitReport(r);
        return true;
    }

    private void showExitReport(ExitReport r) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(24), dp(8), dp(24), 0);
        TextView reason = new TextView(this);
        reason.setText(r.describe() + (r.isCrash()
                ? "\n\nPlease copy the log and report it: the lines starting with "
                + "\"qemu: fatal signal\" show where it crashed."
                : ""));
        reason.setTypeface(Typeface.DEFAULT_BOLD);
        reason.setPadding(0, 0, 0, dp(8));
        box.addView(reason);
        TextView log = new TextView(this);
        log.setText(r.log.isEmpty() ? "(no output)" : r.log);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        log.setTextIsSelectable(true);
        ScrollView sv = new ScrollView(this);
        sv.addView(log);
        int h = Math.round(getResources().getDisplayMetrics().heightPixels * 0.5f);
        box.addView(sv, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h));
        sv.post(() -> sv.fullScroll(View.FOCUS_DOWN));

        String full = r.describe() + "\n\n" + r.log;
        new AlertDialog.Builder(this)
                .setTitle(r.exitCode == 0 ? "VM stopped" : r.isCrash() ? "QEMU crashed" : "QEMU stopped")
                .setView(box)
                .setPositiveButton("Close", null)
                .setNeutralButton("Copy log", (d, w) -> {
                    ClipboardManager cm = getSystemService(ClipboardManager.class);
                    cm.setPrimaryClip(ClipData.newPlainText("QEMU log", full));
                    toast("Log copied");
                })
                .setNegativeButton("Share", (d, w) -> {
                    Intent send = new Intent(Intent.ACTION_SEND)
                            .setType("text/plain")
                            .putExtra(Intent.EXTRA_SUBJECT, "QEMU log")
                            .putExtra(Intent.EXTRA_TEXT, full);
                    startActivity(Intent.createChooser(send, "Share QEMU log"));
                })
                .show();
    }

    private static String displayName(String d) {
        if ("std".equals(d)) {
            return "Standard VGA (fixed size)";
        }
        if ("cirrus".equals(d)) {
            return "Cirrus (Windows XP / old systems)";
        }
        return "virtio-vga (follows rotation)";
    }

    private static String name(String path) {
        return path == null ? "none" : new File(path).getName();
    }

    private static String sizeString(int[] s) {
        return s[0] + "×" + s[1];
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }
}
