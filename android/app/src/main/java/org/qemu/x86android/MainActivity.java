package org.qemu.x86android;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.InputType;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;

/**
 * Minimal front end: create qcow2 disks, pick an ISO, start/stop the VM and
 * watch the QEMU log / monitor. The guest screen is exported over VNC on
 * 127.0.0.1:5900; open it with any VNC viewer app on the same device.
 */
public class MainActivity extends Activity {

    private static final int REQ_PICK_ISO = 1;
    private static final int MAX_LOG_CHARS = 64 * 1024;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private QemuLauncher launcher;
    private QemuService service;

    private EditText diskName, diskSize, ramMb, cpus, monitorCmd;
    private TextView diskLabel, isoLabel, log;
    private ScrollView logScroll;
    private File selectedDisk;
    private File selectedIso;

    private final QemuLauncher.LogListener logListener = line -> ui.post(() -> appendLog(line));

    private final ServiceConnection conn = new ServiceConnection() {
        @Override
        public void onServiceConnected(ComponentName name, IBinder binder) {
            service = ((QemuService.LocalBinder) binder).getService();
            service.addLogListener(logListener);
        }

        @Override
        public void onServiceDisconnected(ComponentName name) {
            service = null;
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        launcher = new QemuLauncher(this);
        setContentView(buildUi());

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(
                Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{Manifest.permission.POST_NOTIFICATIONS}, 0);
        }

        if (!launcher.systemBinary().exists()) {
            appendLog("QEMU binary not found at " + launcher.systemBinary()
                    + ". Build it with android/build-qemu-android.sh first.");
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        bindService(new Intent(this, QemuService.class), conn, Context.BIND_AUTO_CREATE);
    }

    @Override
    protected void onStop() {
        if (service != null) {
            service.removeLogListener(logListener);
        }
        unbindService(conn);
        service = null;
        super.onStop();
    }

    // ------------------------------------------------------------------
    // UI
    // ------------------------------------------------------------------

    private View buildUi() {
        int pad = dp(12);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(pad, pad, pad, pad);

        // Disk creation
        root.addView(header("Disk image (qcow2)"));
        LinearLayout row = hrow();
        diskName = edit("disk.qcow2", InputType.TYPE_CLASS_TEXT);
        diskSize = edit("16G", InputType.TYPE_CLASS_TEXT);
        row.addView(diskName, weight(2));
        row.addView(diskSize, weight(1));
        row.addView(button("Create", v -> createDisk()));
        root.addView(row);

        row = hrow();
        diskLabel = new TextView(this);
        diskLabel.setText("Disk: none");
        row.addView(diskLabel, weight(1));
        row.addView(button("Choose", v -> chooseDisk()));
        root.addView(row);

        // ISO
        row = hrow();
        isoLabel = new TextView(this);
        isoLabel.setText("ISO: none");
        row.addView(isoLabel, weight(1));
        row.addView(button("Pick ISO", v -> pickIso()));
        row.addView(button("Clear", v -> {
            selectedIso = null;
            isoLabel.setText("ISO: none");
        }));
        root.addView(row);

        // VM resources
        root.addView(header("Virtual machine"));
        row = hrow();
        ramMb = edit("1024", InputType.TYPE_CLASS_NUMBER);
        cpus = edit("2", InputType.TYPE_CLASS_NUMBER);
        row.addView(label("RAM MiB"));
        row.addView(ramMb, weight(1));
        row.addView(label("CPUs"));
        row.addView(cpus, weight(1));
        root.addView(row);

        row = hrow();
        row.addView(button("Start", v -> startVm()), weight(1));
        row.addView(button("Power off", v -> monitor("system_powerdown")), weight(1));
        row.addView(button("Kill", v -> stopVm()), weight(1));
        root.addView(row);

        TextView vncHint = new TextView(this);
        vncHint.setText("Screen: connect a VNC viewer to 127.0.0.1:5900");
        root.addView(vncHint);

        // Monitor
        row = hrow();
        monitorCmd = edit("info status", InputType.TYPE_CLASS_TEXT);
        row.addView(monitorCmd, weight(1));
        row.addView(button("Send", v -> monitor(monitorCmd.getText().toString())));
        root.addView(row);

        // Log
        log = new TextView(this);
        log.setTypeface(Typeface.MONOSPACE);
        log.setTextSize(11);
        log.setTextIsSelectable(true);
        logScroll = new ScrollView(this);
        logScroll.addView(log);
        root.addView(logScroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        return root;
    }

    // ------------------------------------------------------------------
    // Actions
    // ------------------------------------------------------------------

    private void createDisk() {
        String name = diskName.getText().toString().trim();
        String size = diskSize.getText().toString().trim().toUpperCase();
        if (!name.matches("[A-Za-z0-9._-]+")) {
            toast("Invalid file name");
            return;
        }
        if (!name.endsWith(".qcow2")) {
            name += ".qcow2";
        }
        File image = new File(launcher.imagesDir(), name);
        new Thread(() -> {
            try {
                String out = launcher.createQcow2(image, size);
                ui.post(() -> {
                    appendLog(out.trim());
                    selectDisk(image);
                });
            } catch (Exception e) {
                ui.post(() -> appendLog("qemu-img failed: " + e.getMessage()));
            }
        }, "qemu-img").start();
    }

    private void chooseDisk() {
        File[] files = launcher.imagesDir().listFiles((d, n) -> n.endsWith(".qcow2"));
        if (files == null || files.length == 0) {
            toast("No disk images yet; create one first");
            return;
        }
        Arrays.sort(files);
        String[] names = new String[files.length + 1];
        for (int i = 0; i < files.length; i++) {
            names[i] = files[i].getName() + "  (" + (files[i].length() >> 20) + " MiB used)";
        }
        names[files.length] = "(no disk)";
        new AlertDialog.Builder(this)
                .setTitle("Disk image")
                .setItems(names, (d, which) ->
                        selectDisk(which < files.length ? files[which] : null))
                .show();
    }

    private void selectDisk(File f) {
        selectedDisk = f;
        diskLabel.setText("Disk: " + (f == null ? "none" : f.getName()));
    }

    private void pickIso() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, REQ_PICK_ISO);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK_ISO || resultCode != RESULT_OK || data == null) {
            return;
        }
        Uri uri = data.getData();
        if (uri == null) {
            return;
        }
        // QEMU needs a real file path, so copy the ISO into app storage.
        String name = displayName(uri);
        File dir = new File(getFilesDir(), "iso");
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
        File dest = new File(dir, name);
        isoLabel.setText("ISO: copying " + name + "...");
        new Thread(() -> {
            try (InputStream in = getContentResolver().openInputStream(uri);
                 OutputStream out = new FileOutputStream(dest)) {
                if (in == null) {
                    throw new java.io.IOException("cannot open " + uri);
                }
                byte[] buf = new byte[1 << 20];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
                ui.post(() -> {
                    selectedIso = dest;
                    isoLabel.setText("ISO: " + name);
                });
            } catch (Exception e) {
                //noinspection ResultOfMethodCallIgnored
                dest.delete();
                ui.post(() -> {
                    isoLabel.setText("ISO: none");
                    appendLog("ISO copy failed: " + e);
                });
            }
        }, "iso-copy").start();
    }

    private void startVm() {
        if (service != null && service.isRunning()) {
            toast("VM already running");
            return;
        }
        if (selectedDisk == null && selectedIso == null) {
            toast("Select a disk image and/or an ISO first");
            return;
        }
        VmConfig cfg = new VmConfig();
        cfg.memoryMb = parseInt(ramMb, 1024);
        cfg.cpus = Math.max(1, Math.min(8, parseInt(cpus, 2)));
        cfg.diskPath = selectedDisk == null ? null : selectedDisk.getAbsolutePath();
        cfg.isoPath = selectedIso == null ? null : selectedIso.getAbsolutePath();
        log.setText("");
        Intent i = new Intent(this, QemuService.class).putExtra(QemuService.EXTRA_CONFIG, cfg);
        startForegroundService(i);
    }

    private void stopVm() {
        if (service != null) {
            service.stopVm();
        }
    }

    private void monitor(String cmd) {
        if (service == null || !service.isRunning()) {
            toast("VM not running");
            return;
        }
        try {
            service.launcher().sendMonitorCommand(cmd);
        } catch (Exception e) {
            appendLog("monitor: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------

    private void appendLog(String line) {
        log.append(line + "\n");
        CharSequence t = log.getText();
        if (t.length() > MAX_LOG_CHARS) {
            log.setText(t.subSequence(t.length() - MAX_LOG_CHARS / 2, t.length()));
        }
        logScroll.post(() -> logScroll.fullScroll(View.FOCUS_DOWN));
    }

    private String displayName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                String n = c.getString(0);
                if (n != null) {
                    return n.replaceAll("[^A-Za-z0-9._-]", "_");
                }
            }
        } catch (Exception ignored) {
            // fall through
        }
        return "boot.iso";
    }

    private static int parseInt(EditText e, int def) {
        try {
            return Integer.parseInt(e.getText().toString().trim());
        } catch (NumberFormatException ex) {
            return def;
        }
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_SHORT).show();
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private TextView header(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, dp(8), 0, dp(4));
        return t;
    }

    private TextView label(String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setPadding(dp(4), 0, dp(4), 0);
        return t;
    }

    private EditText edit(String text, int inputType) {
        EditText e = new EditText(this);
        e.setText(text);
        e.setInputType(inputType);
        e.setSingleLine(true);
        return e;
    }

    private Button button(String text, View.OnClickListener l) {
        Button b = new Button(this);
        b.setText(text);
        b.setOnClickListener(l);
        return b;
    }

    private LinearLayout hrow() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.HORIZONTAL);
        return l;
    }

    private static LinearLayout.LayoutParams weight(float w) {
        return new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, w);
    }
}
