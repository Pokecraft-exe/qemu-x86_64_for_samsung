package org.qemu.x86android;

import android.content.Context;
import android.content.res.AssetManager;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * Runs the natively compiled QEMU executables shipped in the APK.
 *
 * <p>The executables are packaged as {@code libqemu-system-x86_64.so} and
 * {@code libqemu-img.so} under {@code jniLibs/<abi>/}. With legacy (extracted)
 * native library packaging, Android installs them into
 * {@link android.content.pm.ApplicationInfo#nativeLibraryDir}, which is the
 * only app-owned location from which exec() is allowed on API 29+.
 */
public final class QemuLauncher {

    public interface LogListener {
        void onLine(String line);
    }

    private static final String SYSTEM_BIN = "libqemu-system-x86_64.so";
    private static final String IMG_BIN = "libqemu-img.so";
    private static final String FIRMWARE_ASSET_DIR = "pc-bios";

    private final Context context;
    private Process vmProcess;
    private Writer monitor;

    public QemuLauncher(Context context) {
        this.context = context.getApplicationContext();
    }

    // ------------------------------------------------------------------
    // Paths
    // ------------------------------------------------------------------

    public File systemBinary() {
        return new File(context.getApplicationInfo().nativeLibraryDir, SYSTEM_BIN);
    }

    public File imgBinary() {
        return new File(context.getApplicationInfo().nativeLibraryDir, IMG_BIN);
    }

    public File firmwareDir() {
        return new File(context.getFilesDir(), FIRMWARE_ASSET_DIR);
    }

    /** Default location for VM disk images. */
    public File imagesDir() {
        File d = new File(context.getFilesDir(), "images");
        //noinspection ResultOfMethodCallIgnored
        d.mkdirs();
        return d;
    }

    // ------------------------------------------------------------------
    // Firmware
    // ------------------------------------------------------------------

    /**
     * Copies the BIOS / option ROM files from the APK assets to internal
     * storage so QEMU can open them by path. Cheap if already done.
     */
    public void installFirmware() throws IOException {
        copyAssetDir(context.getAssets(), FIRMWARE_ASSET_DIR, firmwareDir());
    }

    private static void copyAssetDir(AssetManager am, String assetPath, File dest)
            throws IOException {
        String[] children = am.list(assetPath);
        if (children == null || children.length == 0) {
            // A file (or an empty directory, which we skip).
            if (dest.exists()) {
                return;
            }
            File tmp = new File(dest.getPath() + ".tmp");
            try (InputStream in = am.open(assetPath);
                 OutputStream out = new FileOutputStream(tmp)) {
                byte[] buf = new byte[64 * 1024];
                int n;
                while ((n = in.read(buf)) > 0) {
                    out.write(buf, 0, n);
                }
            }
            if (!tmp.renameTo(dest)) {
                throw new IOException("cannot create " + dest);
            }
            return;
        }
        if (!dest.isDirectory() && !dest.mkdirs()) {
            throw new IOException("cannot create " + dest);
        }
        for (String child : children) {
            copyAssetDir(am, assetPath + "/" + child, new File(dest, child));
        }
    }

    // ------------------------------------------------------------------
    // qemu-img
    // ------------------------------------------------------------------

    /**
     * Creates a new qcow2 image with {@code qemu-img create -f qcow2}.
     *
     * @param image destination file (must not exist)
     * @param size  size in qemu-img syntax, e.g. "16G" or "512M"
     * @return qemu-img's combined output
     */
    public String createQcow2(File image, String size) throws IOException, InterruptedException {
        if (image.exists()) {
            throw new IOException(image + " already exists");
        }
        if (!size.matches("[0-9]+[KMGT]?")) {
            throw new IllegalArgumentException("bad size: " + size);
        }
        return runTool(imgBinary(), "create", "-f", "qcow2", image.getAbsolutePath(), size);
    }

    /** Runs {@code qemu-img info} on an image. */
    public String imageInfo(File image) throws IOException, InterruptedException {
        return runTool(imgBinary(), "info", image.getAbsolutePath());
    }

    private String runTool(File exe, String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add(exe.getAbsolutePath());
        for (String s : args) {
            cmd.add(s);
        }
        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        setupEnv(pb.environment());
        Process p = pb.start();
        StringBuilder out = new StringBuilder();
        try (BufferedReader r = new BufferedReader(
                new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) {
                out.append(line).append('\n');
            }
        }
        int rc = p.waitFor();
        if (rc != 0) {
            throw new IOException(exe.getName() + " exited with " + rc + ":\n" + out);
        }
        return out.toString();
    }

    // ------------------------------------------------------------------
    // qemu-system-x86_64
    // ------------------------------------------------------------------

    public synchronized boolean isRunning() {
        return vmProcess != null && vmProcess.isAlive();
    }

    /** Full command line that {@link #start} will execute. */
    public List<String> commandLine(VmConfig cfg) {
        List<String> cmd = new ArrayList<>();
        cmd.add(systemBinary().getAbsolutePath());
        cmd.addAll(cfg.toArgs(firmwareDir().getAbsolutePath()));
        return cmd;
    }

    /**
     * Starts the VM. Output (including the HMP monitor) is streamed to
     * {@code log} from a background thread; {@code onExit} runs when QEMU
     * terminates.
     */
    public synchronized void start(VmConfig cfg, LogListener log, Runnable onExit)
            throws IOException {
        if (isRunning()) {
            throw new IllegalStateException("VM already running");
        }
        installFirmware();
        List<String> cmd = commandLine(cfg);
        log.onLine("$ " + String.join(" ", cmd));

        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        setupEnv(pb.environment());
        pb.directory(context.getFilesDir());
        final Process p = pb.start();
        vmProcess = p;
        monitor = new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8);

        Thread reader = new Thread(() -> {
            try (InputStream in = p.getInputStream()) {
                // The monitor prompt "(qemu) " has no trailing newline, so
                // read raw bytes instead of whole lines.
                StringBuilder sb = new StringBuilder();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) {
                    sb.append(stripAnsi(new String(buf, 0, n, StandardCharsets.UTF_8)));
                    int nl;
                    while ((nl = sb.indexOf("\n")) >= 0) {
                        log.onLine(sb.substring(0, nl));
                        sb.delete(0, nl + 1);
                    }
                    if (sb.toString().endsWith("(qemu) ")) {
                        log.onLine(sb.toString());
                        sb.setLength(0);
                    }
                }
                if (sb.length() > 0) {
                    log.onLine(sb.toString());
                }
            } catch (IOException ignored) {
                // stream closed
            }
            int rc;
            try {
                rc = p.waitFor();
            } catch (InterruptedException e) {
                rc = -1;
            }
            log.onLine("QEMU exited with code " + rc);
            synchronized (QemuLauncher.this) {
                if (vmProcess == p) {
                    vmProcess = null;
                    monitor = null;
                }
            }
            if (onExit != null) {
                onExit.run();
            }
        }, "qemu-output");
        reader.setDaemon(true);
        reader.start();
    }

    /** Sends a human-monitor command, e.g. "system_powerdown" or "info status". */
    public synchronized void sendMonitorCommand(String command) throws IOException {
        if (!isRunning() || monitor == null) {
            throw new IllegalStateException("VM not running");
        }
        monitor.write(command + "\n");
        monitor.flush();
    }

    /** Asks the guest to shut down via ACPI. */
    public void powerDown() throws IOException {
        sendMonitorCommand("system_powerdown");
    }

    /**
     * Stops QEMU: first "quit" on the monitor, then SIGTERM, then SIGKILL.
     * Blocks for up to ~5 seconds.
     */
    public void stop() {
        Process p;
        synchronized (this) {
            p = vmProcess;
        }
        if (p == null) {
            return;
        }
        try {
            sendMonitorCommand("quit");
            if (p.waitFor(3, TimeUnit.SECONDS)) {
                return;
            }
        } catch (Exception ignored) {
            // fall through
        }
        p.destroy();
        try {
            if (!p.waitFor(2, TimeUnit.SECONDS)) {
                p.destroyForcibly();
            }
        } catch (InterruptedException e) {
            p.destroyForcibly();
            Thread.currentThread().interrupt();
        }
    }

    private void setupEnv(Map<String, String> env) {
        // Android has no /tmp; glib and QEMU use TMPDIR for temp files.
        String cache = context.getCacheDir().getAbsolutePath();
        env.put("TMPDIR", cache);
        env.put("HOME", context.getFilesDir().getAbsolutePath());
        env.put("LD_LIBRARY_PATH", context.getApplicationInfo().nativeLibraryDir);
    }

    private static String stripAnsi(String s) {
        return s.replaceAll("\u001B\\[[0-9;?]*[A-Za-z]", "");
    }
}
