package org.qemu.x86android;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;

import java.io.File;

/** Persistent VM settings. */
final class VmPrefs {
    private final SharedPreferences p;
    private final Context context;

    VmPrefs(Context c) {
        context = c.getApplicationContext();
        p = c.getSharedPreferences("vm", Context.MODE_PRIVATE);
    }

    String diskPath() {
        return existing(p.getString("disk", null));
    }

    void setDiskPath(String s) {
        p.edit().putString("disk", s).apply();
    }

    String isoPath() {
        return existing(p.getString("iso", null));
    }

    void setIsoPath(String s) {
        p.edit().putString("iso", s).apply();
    }

    int memoryMb() {
        return p.getInt("ram", defaultRam());
    }

    void setMemoryMb(int v) {
        p.edit().putInt("ram", v).apply();
    }

    int cpus() {
        return p.getInt("cpus", Math.max(1, Math.min(4, Runtime.getRuntime().availableProcessors() / 2)));
    }

    void setCpus(int v) {
        p.edit().putInt("cpus", v).apply();
    }

    String machine() {
        return p.getString("machine", "q35");
    }

    void setMachine(String v) {
        p.edit().putString("machine", v).apply();
    }

    String diskInterface() {
        return p.getString("diskif", "ide");
    }

    void setDiskInterface(String v) {
        p.edit().putString("diskif", v).apply();
    }

    String display() {
        return p.getString("display", "virtio");
    }

    void setDisplay(String v) {
        p.edit().putString("display", v).apply();
    }

    boolean network() {
        return p.getBoolean("net", true);
    }

    void setNetwork(boolean v) {
        p.edit().putBoolean("net", v).apply();
    }

    boolean bootFromCd() {
        return p.getBoolean("bootcd", true);
    }

    void setBootFromCd(boolean v) {
        p.edit().putBoolean("bootcd", v).apply();
    }

    /** Fixed guest resolution, or {0, 0} to follow the phone screen. */
    int[] fixedResolution() {
        return new int[]{p.getInt("resw", 0), p.getInt("resh", 0)};
    }

    void setFixedResolution(int w, int h) {
        p.edit().putInt("resw", w).putInt("resh", h).apply();
    }

    float scale() {
        return p.getFloat("scale", 0.5f);
    }

    void setScale(float v) {
        p.edit().putFloat("scale", v).apply();
    }

    boolean acpi() {
        return p.getBoolean("acpi", true);
    }

    void setAcpi(boolean v) {
        p.edit().putBoolean("acpi", v).apply();
    }

    boolean xpAcpiCompat() {
        return p.getBoolean("xpacpi", false);
    }

    void setXpAcpiCompat(boolean v) {
        p.edit().putBoolean("xpacpi", v).apply();
    }

    boolean shareEnabled() {
        return p.getBoolean("share", false);
    }

    void setShareEnabled(boolean v) {
        p.edit().putBoolean("share", v).apply();
    }

    /** Folder shown as the PHONE disk (default: whole internal storage). */
    String sharePath() {
        return p.getString("sharepath",
                android.os.Environment.getExternalStorageDirectory().getAbsolutePath());
    }

    void setSharePath(String v) {
        p.edit().putString("sharepath", v).apply();
    }

    /** Fingers drive a virtual touchscreen (true) or the mouse (false). */
    boolean touchscreen() {
        return p.getBoolean("touchscreen", true);
    }

    void setTouchscreen(boolean v) {
        p.edit().putBoolean("touchscreen", v).apply();
    }

    boolean spenEnabled() {
        return p.getBoolean("spen", true);
    }

    void setSpenEnabled(boolean v) {
        p.edit().putBoolean("spen", v).apply();
    }

    /** An S Pen event was seen on this (Samsung) device. */
    boolean spenSeen() {
        return p.getBoolean("spenseen", false);
    }

    void setSpenSeen() {
        p.edit().putBoolean("spenseen", true).apply();
    }

    String jitMode() {
        return p.getString("jit", "default");
    }

    void setJitMode(String v) {
        p.edit().putString("jit", v).apply();
    }

    String extraArgs() {
        return p.getString("extra", "");
    }

    void setExtraArgs(String v) {
        p.edit().putString("extra", v).apply();
    }

    boolean firstRun() {
        return p.getBoolean("first", true);
    }

    void setFirstRunDone() {
        p.edit().putBoolean("first", false).apply();
    }

    VmConfig toConfig(int displayW, int displayH) {
        VmConfig c = new VmConfig();
        c.memoryMb = memoryMb();
        c.cpus = cpus();
        c.machine = machine();
        c.diskPath = diskPath();
        c.diskInterface = diskInterface();
        c.isoPath = isoPath();
        c.bootFromCd = bootFromCd();
        c.display = display();
        c.network = network();
        c.extraArgs = extraArgs();
        c.jitMode = jitMode();
        c.acpi = acpi();
        c.xpAcpiCompat = xpAcpiCompat();
        c.sharePath = shareEnabled() ? sharePath() : null;
        c.touchscreen = touchscreen();
        c.displayWidth = displayW;
        c.displayHeight = displayH;
        return c;
    }

    private int defaultRam() {
        ActivityManager am = context.getSystemService(ActivityManager.class);
        ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
        am.getMemoryInfo(mi);
        long quarterMb = mi.totalMem / 4 / (1024 * 1024);
        return (int) Math.max(512, Math.min(4096, quarterMb / 256 * 256));
    }

    private static String existing(String path) {
        return path != null && new File(path).exists() ? path : null;
    }
}
