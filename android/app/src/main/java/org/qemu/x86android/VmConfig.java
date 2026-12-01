package org.qemu.x86android;

import java.io.Serializable;
import java.util.ArrayList;
import java.util.List;

/** Settings for one x86_64 virtual machine. */
public class VmConfig implements Serializable {
    /** Guest RAM in MiB. */
    public int memoryMb = 1024;
    /** Number of virtual CPUs (TCG runs them on separate host threads). */
    public int cpus = 2;
    /** Machine type, e.g. "q35" or "pc". */
    public String machine = "q35";
    /** CPU model. "max" exposes everything TCG can emulate. */
    public String cpuModel = "max";
    /** Absolute path to a qcow2 disk image, or null. */
    public String diskPath;
    /** Absolute path to an ISO image to boot from, or null. */
    public String isoPath;
    /** VNC display number: the VM screen is on 127.0.0.1:(5900 + vncDisplay). */
    public int vncDisplay = 0;
    /** Enable user-mode (slirp) networking with an e1000 NIC. */
    public boolean network = true;
    /** Extra raw QEMU arguments appended at the end. */
    public List<String> extraArgs = new ArrayList<>();

    /** Builds the QEMU argument list (without the executable itself). */
    public List<String> toArgs(String firmwareDir) {
        List<String> a = new ArrayList<>();
        a.add("-L");
        a.add(firmwareDir);
        a.add("-machine");
        a.add(machine);
        a.add("-accel");
        // No KVM on Android phones for an x86 guest on an arm64 host: use the
        // TCG JIT. A large translation cache helps performance.
        a.add("tcg,thread=multi,tb-size=256");
        a.add("-cpu");
        a.add(cpuModel);
        a.add("-smp");
        a.add(Integer.toString(cpus));
        a.add("-m");
        a.add(Integer.toString(memoryMb));
        if (diskPath != null) {
            a.add("-drive");
            a.add("file=" + escape(diskPath) + ",format=qcow2,if=virtio,cache=writeback");
        }
        if (isoPath != null) {
            a.add("-drive");
            a.add("file=" + escape(isoPath) + ",media=cdrom,readonly=on");
            a.add("-boot");
            a.add("order=dc,menu=on");
        }
        if (network) {
            a.add("-netdev");
            a.add("user,id=net0");
            a.add("-device");
            a.add("e1000,netdev=net0");
        } else {
            a.add("-nic");
            a.add("none");
        }
        a.add("-vga");
        a.add("std");
        a.add("-usb");
        a.add("-device");
        a.add("usb-tablet");
        a.add("-display");
        a.add("none");
        a.add("-vnc");
        a.add("127.0.0.1:" + vncDisplay);
        // Human monitor on stdin/stdout so the wrapper can send commands.
        a.add("-monitor");
        a.add("stdio");
        a.add("-serial");
        a.add("none");
        a.addAll(extraArgs);
        return a;
    }

    /** QEMU option values use ',' as separator; a literal comma is ",,". */
    private static String escape(String path) {
        return path.replace(",", ",,");
    }
}
