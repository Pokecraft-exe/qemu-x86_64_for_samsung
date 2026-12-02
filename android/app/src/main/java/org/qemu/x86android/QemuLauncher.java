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
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

/**
 * Runs the natively compiled QEMU executables shipped in the APK.
 *
 * <p>The executables are packaged as {@code lib/arm64-v8a/libqemu-system-x86_64.so}
 * and {@code libqemu-img.so}. Android extracts them on install into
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
    private boolean paused;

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

    /** Unix socket on which QEMU's touchscreen receives finger frames. */
    public File touchSocket() {
        return new File(context.getFilesDir(), "touch.sock");
    }

    /** Unix socket on which QEMU's pen tablet receives S Pen samples. */
    public File penSocket() {
        return new File(context.getFilesDir(), "pen.sock");
    }

    /** Unix socket on which QEMU serves the display to {@link DisplayView}. */
    public File vncSocket() {
        return new File(context.getFilesDir(), "display.sock");
    }

    // ------------------------------------------------------------------
    // Firmware
    // ------------------------------------------------------------------

    /** Copies BIOS / option ROMs / keymaps from the APK to internal storage. */
    public void installFirmware() throws IOException {
        copyAssetDir(context.getAssets(), FIRMWARE_ASSET_DIR, firmwareDir());
    }

    private static void copyAssetDir(AssetManager am, String assetPath, File dest)
            throws IOException {
        String[] children = am.list(assetPath);
        if (children == null || children.length == 0) {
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
    // qemu-img tools
    // ------------------------------------------------------------------

    /**
     * Creates a new qcow2 image ({@code qemu-img create -f qcow2}).
     * An existing empty file (e.g. made by the system file picker) is replaced.
     */
    public String createQcow2(File image, String size) throws IOException, InterruptedException {
        checkSize(size);
        if (image.exists() && image.length() > 0) {
            throw new IOException(image + " already exists");
        }
        File parent = image.getParentFile();
        if (parent != null) {
            //noinspection ResultOfMethodCallIgnored
            parent.mkdirs();
        }
        return runTool("create", "-f", "qcow2", image.getAbsolutePath(), size);
    }

    /** {@code qemu-img info}. */
    public String imageInfo(File image) throws IOException, InterruptedException {
        return runTool("info", image.getAbsolutePath());
    }

    /** {@code qemu-img resize}; size may be absolute ("40G") or relative ("+10G"). */
    public String resizeImage(File image, String size) throws IOException, InterruptedException {
        String s = size.startsWith("+") || size.startsWith("-") ? size.substring(1) : size;
        checkSize(s);
        return runTool("resize", "-f", "qcow2", image.getAbsolutePath(), size);
    }

    /** Converts any image QEMU understands (raw, vmdk, vdi, vhdx...) to qcow2. */
    public String convertToQcow2(File src, File dst) throws IOException, InterruptedException {
        if (dst.exists() && dst.length() > 0) {
            throw new IOException(dst + " already exists");
        }
        return runTool("convert", "-p", "-O", "qcow2", src.getAbsolutePath(), dst.getAbsolutePath());
    }

    /** {@code qemu-img check}. */
    public String checkImage(File image) throws IOException, InterruptedException {
        return runTool("check", image.getAbsolutePath());
    }

    private static void checkSize(String size) {
        if (!size.matches("[0-9]+[KMGT]?")) {
            throw new IllegalArgumentException("bad size: " + size + " (use e.g. 512M or 32G)");
        }
    }

    private String runTool(String... args) throws IOException, InterruptedException {
        List<String> cmd = new ArrayList<>();
        cmd.add(imgBinary().getAbsolutePath());
        cmd.addAll(Arrays.asList(args));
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
            throw new IOException("qemu-img exited with " + rc + ":\n" + out);
        }
        return out.toString();
    }

    // ------------------------------------------------------------------
    // qemu-system-x86_64
    // ------------------------------------------------------------------

    public synchronized boolean isRunning() {
        return vmProcess != null && vmProcess.isAlive();
    }

    public synchronized boolean isPaused() {
        return isRunning() && paused;
    }

    /** Full command line that {@link #start} will execute. */
    public List<String> commandLine(VmConfig cfg) {
        List<String> cmd = new ArrayList<>();
        cmd.add(systemBinary().getAbsolutePath());
        cmd.addAll(cfg.toArgs(firmwareDir().getAbsolutePath()));
        return cmd;
    }

    /**
     * Starts the VM. Output (including the monitor) is streamed to
     * {@code log}; {@code onExit} gets QEMU's exit code when it terminates
     * (128 + signal number if it was killed by a signal).
     */
    public synchronized void start(VmConfig cfg, LogListener log, IntConsumer onExit)
            throws IOException {
        if (isRunning()) {
            throw new IllegalStateException("VM already running");
        }
        if (!systemBinary().exists()) {
            throw new IOException("QEMU binary missing: " + systemBinary());
        }
        installFirmware();
        File sock = vncSocket();
        //noinspection ResultOfMethodCallIgnored
        sock.delete();
        cfg.vncSocket = sock.getAbsolutePath();
        //noinspection ResultOfMethodCallIgnored
        penSocket().delete();
        cfg.penSocket = cfg.spen ? penSocket().getAbsolutePath() : null;
        //noinspection ResultOfMethodCallIgnored
        touchSocket().delete();
        cfg.touchSocket = cfg.touchscreen ? touchSocket().getAbsolutePath() : null;

        List<String> cmd = commandLine(cfg);
        log.onLine("$ " + String.join(" ", cmd));

        ProcessBuilder pb = new ProcessBuilder(cmd).redirectErrorStream(true);
        setupEnv(pb.environment());
        if ("bti".equals(cfg.jitMode)) {
            pb.environment().put("QEMU_ANDROID_JIT_BTI", "1");
        }
        pb.directory(context.getFilesDir());
        final Process p = pb.start();
        vmProcess = p;
        paused = false;
        monitor = new OutputStreamWriter(p.getOutputStream(), StandardCharsets.UTF_8);

        Thread reader = new Thread(() -> {
            try (InputStream in = p.getInputStream()) {
                // The monitor prompt "(qemu) " has no newline: read raw bytes.
                StringBuilder sb = new StringBuilder();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) > 0) {
                    sb.append(stripAnsi(new String(buf, 0, n, StandardCharsets.UTF_8)));
                    int nl;
                    while ((nl = sb.indexOf("\n")) >= 0) {
                        emit(log, sb.substring(0, nl));
                        sb.delete(0, nl + 1);
                    }
                }
                if (sb.length() > 0) {
                    emit(log, sb.toString());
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
            final int exitCode = rc;
            synchronized (QemuLauncher.this) {
                if (vmProcess == p) {
                    vmProcess = null;
                    monitor = null;
                }
            }
            if (onExit != null) {
                onExit.accept(exitCode);
            }
        }, "qemu-output");
        reader.setDaemon(true);
        reader.start();
    }

    private static void emit(LogListener log, String line) {
        // Drop the monitor's echo of our own commands (it redraws the line
        // for every character typed).
        String t = line.replace("\r", "").trim();
        if (t.isEmpty() || t.startsWith("(qemu)")) {
            return;
        }
        log.onLine(t);
    }

    /** Sends a human-monitor command, e.g. "system_powerdown" or "info status". */
    public synchronized void sendMonitorCommand(String command) throws IOException {
        if (!isRunning() || monitor == null) {
            throw new IllegalStateException("VM not running");
        }
        monitor.write(command + "\n");
        monitor.flush();
    }

    /** ACPI power button. */
    public void powerDown() throws IOException {
        sendMonitorCommand("system_powerdown");
    }

    public void reset() throws IOException {
        sendMonitorCommand("system_reset");
    }

    public synchronized void setPaused(boolean pause) throws IOException {
        sendMonitorCommand(pause ? "stop" : "cont");
        paused = pause;
    }

    /** Inserts an ISO into the running VM's CD drive. */
    public void changeCd(String isoPath) throws IOException {
        sendMonitorCommand("change cd0 " + hmpQuote(isoPath) + " raw read-only");
    }

    public void ejectCd() throws IOException {
        sendMonitorCommand("eject -f cd0");
    }

    /** Stops QEMU: "quit" on the monitor, then SIGTERM, then SIGKILL. Blocks. */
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
        env.put("TMPDIR", context.getCacheDir().getAbsolutePath());
        env.put("HOME", context.getFilesDir().getAbsolutePath());
        env.put("LD_LIBRARY_PATH", context.getApplicationInfo().nativeLibraryDir);
    }

    private static String hmpQuote(String s) {
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\"";
    }

    private static String stripAnsi(String s) {
        return s.replaceAll("\u001B\\[[0-9;?]*[A-Za-z]", "");
    }
}
