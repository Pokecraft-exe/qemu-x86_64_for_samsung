package org.qemu.x86android;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/** Settings for one x86_64 virtual machine. Independent of Android APIs. */
public class VmConfig implements Serializable {
    private static final long serialVersionUID = 2L;

    /** Guest RAM in MiB. */
    public int memoryMb = 1024;
    /** Number of virtual CPUs (TCG runs them on separate host threads). */
    public int cpus = 2;
    /** Machine type, "q35" or "pc". */
    public String machine = "q35";
    /**
     * ACPI tables for the guest. Off for Windows XP / 2003 x64, which stop
     * with 0xA5 "BIOS not fully ACPI compliant" on current QEMU tables.
     */
    public boolean acpi = true;
    /**
     * ACPI compatible with Windows XP / Server 2003 (x64 included): don't
     * reserve a 64-bit PCI MMIO window. Current QEMU describes that window
     * in the ACPI tables with a QWord descriptor above 4 GiB, which those
     * Windows versions reject with STOP 0xA5 (0x14, ..., 0x8A, ...).
     * Same as QEMU <= 2.10 (x-pci-hole64-fix=off).
     */
    public boolean xpAcpiCompat = false;
    /** CPU model. "max" exposes everything TCG can emulate. */
    public String cpuModel = "max";
    /** Absolute path to a qcow2 disk image, or null. */
    public String diskPath;
    /** "ide" (IDE/SATA, works without drivers) or "virtio" (faster). */
    public String diskInterface = "ide";
    /** Absolute path to an ISO image, or null (empty CD drive). */
    public String isoPath;
    /**
     * Folder of the phone shown to the guest as an extra FAT disk (label
     * PHONE), or null. Read from the phone only: guest writes go to a
     * temporary overlay and are discarded when QEMU stops.
     */
    public String sharePath;
    /** Add a virtual multi-touch screen: fingers act as touches in the VM. */
    public boolean touchscreen = true;
    /** Unix socket of the touchscreen (set by QemuLauncher). */
    public String touchSocket;
    /** Add the virtual pen tablet for the S Pen (hw/usb/dev-pen.c). */
    public boolean spen = false;
    /** Unix socket of the pen tablet (set by QemuLauncher). */
    public String penSocket;
    /** Boot from the CD first. */
    public boolean bootFromCd = true;
    /**
     * Display adapter: "virtio" (virtio-vga: follows phone size/rotation at
     * runtime with a guest driver), "std" (standard VGA, size set at boot)
     * or "cirrus" (Cirrus Logic, for Windows XP and older).
     */
    public String display = "virtio";
    /** Initial guest display size (taken from the phone screen). */
    public int displayWidth = 1024;
    public int displayHeight = 768;
    /** Unix socket the app's display connects to. */
    public String vncSocket;
    /** Enable user-mode (slirp) networking with an e1000 NIC. */
    public boolean network = true;
    /**
     * JIT mode: "default" (multi-threaded TCG), "single" (one host thread
     * for all vCPUs), "splitwx" (separate writable/executable JIT mappings)
     * or "bti" (also map JIT code with BTI protection).
     */
    public String jitMode = "default";
    /** Extra raw QEMU arguments, whitespace separated. */
    public String extraArgs = "";

    /** Builds the QEMU argument list (without the executable itself). */
    public List<String> toArgs(String firmwareDir) {
        List<String> a = new ArrayList<>();
        add(a, "-L", firmwareDir);
        add(a, "-machine", acpi ? machine : machine + ",acpi=off");
        // No KVM for an x86 guest on an arm64 phone: TCG JIT with a large
        // translation cache.
        if ("single".equals(jitMode)) {
            add(a, "-accel", "tcg,thread=single,tb-size=256");
        } else if ("splitwx".equals(jitMode)) {
            add(a, "-accel", "tcg,thread=multi,split-wx=on,tb-size=256");
        } else {
            add(a, "-accel", "tcg,thread=multi,tb-size=256");
        }
        if (xpAcpiCompat) {
            add(a, "-global", ("q35".equals(machine) ? "q35-pcihost" : "i440FX-pcihost")
                    + ".x-pci-hole64-fix=off");
        }
        add(a, "-cpu", cpuModel);
        add(a, "-smp", Integer.toString(cpus));
        add(a, "-m", Integer.toString(memoryMb));

        if (diskPath != null) {
            if ("virtio".equals(diskInterface)) {
                add(a, "-drive", "file=" + escape(diskPath)
                        + ",format=qcow2,if=virtio,cache=writeback,id=hd0");
            } else {
                add(a, "-drive", "file=" + escape(diskPath)
                        + ",format=qcow2,if=ide,index=0,media=disk,cache=writeback,id=hd0");
            }
        }
        if (sharePath != null) {
            // Second IDE disk (primary slave). vvfat builds a FAT16 view of
            // the folder (up to ~4 GiB; what does not fit is left out and
            // reported in the log).
            add(a, "-drive", "if=ide,index=1,id=phone,driver=vvfat,dir=" + escape(sharePath)
                    + ",fat-type=16,x-large-fat16=on,label=PHONE,snapshot=on");
        }
        // Always create the CD drive so an ISO can be inserted/ejected later
        // with the monitor ("change cd0 <file>", "eject -f cd0").
        add(a, "-drive", "if=ide,index=2,media=cdrom,id=cd0"
                + (isoPath != null ? ",readonly=on,file=" + escape(isoPath) : ""));
        add(a, "-boot", (bootFromCd && isoPath != null) ? "order=dc,menu=on" : "order=cd,menu=on");

        if (network) {
            add(a, "-netdev", "user,id=net0");
            add(a, "-device", "e1000,netdev=net0");
        } else {
            add(a, "-nic", "none");
        }

        int w = Math.max(320, displayWidth);
        int h = Math.max(240, displayHeight);
        add(a, "-vga", "none");
        if ("std".equals(display)) {
            add(a, "-device", "VGA,edid=on,xres=" + w + ",yres=" + h);
        } else if ("cirrus".equals(display)) {
            // Windows XP and older have a built-in driver for this card.
            add(a, "-device", "cirrus-vga");
        } else {
            add(a, "-device", "virtio-vga,edid=on,xres=" + w + ",yres=" + h);
        }
        // The machine's standard USB controller (UHCI on "pc", EHCI+UHCI on
        // "q35"): every guest has drivers for it, Windows XP included.
        a.add("-usb");
        add(a, "-device", "usb-tablet");
        if (touchSocket != null) {
            // Generic USB HID multi-touch screen (5 contacts).
            add(a, "-chardev", "socket,id=touch,path=" + escape(touchSocket)
                    + ",server=on,wait=off");
            add(a, "-device", "usb-touchscreen,chardev=touch");
        }
        if (penSocket != null) {
            // Generic USB HID pen tablet (pressure, tilt, eraser, side
            // button); the app writes S Pen samples to this socket.
            add(a, "-chardev", "socket,id=spen,path=" + escape(penSocket)
                    + ",server=on,wait=off");
            add(a, "-device", "usb-pen-tablet,chardev=spen");
        }

        add(a, "-display", "none");
        if (vncSocket != null) {
            add(a, "-vnc", "unix:" + vncSocket);
        }
        // Human monitor on stdin/stdout so the app can send commands.
        add(a, "-monitor", "stdio");
        add(a, "-serial", "none");
        add(a, "-parallel", "none");

        for (String s : extraArgs.trim().split("\\s+")) {
            if (!s.isEmpty()) {
                a.add(s);
            }
        }
        return a;
    }

    private static void add(List<String> a, String opt, String val) {
        a.add(opt);
        a.add(val);
    }

    /** QEMU option values use ',' as separator; a literal comma is ",,". */
    static String escape(String path) {
        return path.replace(",", ",,");
    }
}
