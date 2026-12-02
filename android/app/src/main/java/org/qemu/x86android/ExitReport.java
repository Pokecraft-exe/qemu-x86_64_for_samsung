package org.qemu.x86android;

import android.content.Context;
import android.content.SharedPreferences;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;

/**
 * Remembers why and how QEMU last stopped (exit code + log), so the app can
 * show it even if it was in the background when the VM stopped.
 */
final class ExitReport {
    private static final String PREFS = "vm_exit";
    private static final String FILE = "last-exit.log";

    final int exitCode;
    final String log;

    private ExitReport(int exitCode, String log) {
        this.exitCode = exitCode;
        this.log = log;
    }

    /** Stores a report; marks it as not yet shown. Call off the UI thread. */
    static void save(Context c, int exitCode, String log) {
        StringBuilder sb = new StringBuilder(log);
        if (exitCode > 128) {
            String lc = ownLogcat();
            if (!lc.isEmpty()) {
                sb.append("\n--- logcat (this app) ---\n").append(lc);
            }
        }
        try (OutputStream out = new FileOutputStream(new File(c.getFilesDir(), FILE))) {
            out.write(sb.toString().getBytes(StandardCharsets.UTF_8));
        } catch (IOException ignored) {
            // report is best effort
        }
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putInt("code", exitCode).putBoolean("unseen", true).commit();
    }

    /** Returns the unseen report (and marks it seen), or null. */
    static ExitReport takeUnseen(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!p.getBoolean("unseen", false)) {
            return null;
        }
        p.edit().putBoolean("unseen", false).apply();
        return load(c, p.getInt("code", 0));
    }

    /** The last report, seen or not, or null. */
    static ExitReport last(Context c) {
        SharedPreferences p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        if (!p.contains("code")) {
            return null;
        }
        return load(c, p.getInt("code", 0));
    }

    private static ExitReport load(Context c, int code) {
        StringBuilder sb = new StringBuilder();
        try (InputStream in = new FileInputStream(new File(c.getFilesDir(), FILE))) {
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) {
                sb.append(new String(buf, 0, n, StandardCharsets.UTF_8));
            }
        } catch (IOException ignored) {
            // no log
        }
        return new ExitReport(code, sb.toString());
    }

    boolean isCrash() {
        return exitCode > 128 && exitCode != 128 + 9 && exitCode != 128 + 15;
    }

    /** Human readable reason for the exit code. */
    String describe() {
        if (exitCode == 0) {
            return "The VM was shut down normally.";
        }
        if (exitCode == 1) {
            return "QEMU stopped with an error (exit code 1). The reason is in the log below.";
        }
        if (exitCode < 0) {
            return "QEMU could not be started.";
        }
        if (exitCode > 128) {
            int sig = exitCode - 128;
            String name;
            switch (sig) {
                case 4: name = "SIGILL: illegal instruction"; break;
                case 6: name = "SIGABRT: internal error (abort)"; break;
                case 7: name = "SIGBUS: bus error"; break;
                case 8: name = "SIGFPE: arithmetic exception"; break;
                case 9: name = "SIGKILL: killed (force stop, or Android ran out of memory)"; break;
                case 11: name = "SIGSEGV: segmentation fault"; break;
                case 15: name = "SIGTERM: terminated"; break;
                default: name = "signal " + sig; break;
            }
            return "QEMU stopped because of " + name + " (exit code " + exitCode + ").";
        }
        return "QEMU exited with code " + exitCode + ".";
    }

    /** This app's own logcat lines related to the crash (apps may read their own logs). */
    private static String ownLogcat() {
        ArrayDeque<String> keep = new ArrayDeque<>();
        try {
            Process p = new ProcessBuilder("logcat", "-d", "-t", "500", "-v", "time")
                    .redirectErrorStream(true).start();
            try (BufferedReader r = new BufferedReader(
                    new InputStreamReader(p.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = r.readLine()) != null) {
                    String l = line.toLowerCase();
                    if (l.contains("fatal signal") || l.contains("qemu") || l.contains(" libc ")
                            || l.contains("libc  ") || l.contains("crash")) {
                        keep.addLast(line);
                        if (keep.size() > 80) {
                            keep.removeFirst();
                        }
                    }
                }
            }
            p.waitFor();
        } catch (Exception ignored) {
            // logcat not available
        }
        return String.join("\n", keep);
    }
}
