package org.qemu.x86android;

import android.content.Context;
import android.content.pm.PackageManager;
import android.os.Build;
import android.view.InputDevice;
import android.view.MotionEvent;

/** Samsung S Pen detection (the pen tablet is offered on Samsung devices only). */
final class SPen {
    private SPen() {
    }

    static boolean isSamsung() {
        return "samsung".equalsIgnoreCase(Build.MANUFACTURER);
    }

    /** Samsung device with an S Pen (built-in, or S Pen Pro / Fold edition). */
    static boolean supported(Context c, VmPrefs prefs) {
        if (!isSamsung()) {
            return false;
        }
        if (prefs.spenSeen()) {
            return true;
        }
        PackageManager pm = c.getPackageManager();
        if (pm.hasSystemFeature("com.sec.feature.spen_usp")
                || pm.hasSystemFeature("com.sec.feature.spen")) {
            return true;
        }
        for (int id : InputDevice.getDeviceIds()) {
            InputDevice d = InputDevice.getDevice(id);
            if (d != null && d.supportsSource(InputDevice.SOURCE_STYLUS)) {
                return true;
            }
        }
        return false;
    }

    static boolean isPen(MotionEvent e) {
        if (e.getPointerCount() < 1) {
            return false;
        }
        int t = e.getToolType(0);
        return t == MotionEvent.TOOL_TYPE_STYLUS || t == MotionEvent.TOOL_TYPE_ERASER;
    }
}
