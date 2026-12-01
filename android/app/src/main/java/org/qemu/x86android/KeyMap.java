package org.qemu.x86android;

import android.util.SparseIntArray;
import android.view.KeyEvent;

/** Android key codes / characters to X11 keysyms (what VNC/QEMU expects). */
final class KeyMap {

    static final int XK_BackSpace = 0xff08;
    static final int XK_Tab = 0xff09;
    static final int XK_Return = 0xff0d;
    static final int XK_Escape = 0xff1b;
    static final int XK_Delete = 0xffff;
    static final int XK_Shift_L = 0xffe1;
    static final int XK_Control_L = 0xffe3;
    static final int XK_Alt_L = 0xffe9;
    static final int XK_Super_L = 0xffeb;
    static final int XK_F1 = 0xffbe;

    private static final SparseIntArray MAP = new SparseIntArray();

    static {
        MAP.put(KeyEvent.KEYCODE_DEL, XK_BackSpace);
        MAP.put(KeyEvent.KEYCODE_FORWARD_DEL, XK_Delete);
        MAP.put(KeyEvent.KEYCODE_TAB, XK_Tab);
        MAP.put(KeyEvent.KEYCODE_ENTER, XK_Return);
        MAP.put(KeyEvent.KEYCODE_NUMPAD_ENTER, 0xff8d);
        MAP.put(KeyEvent.KEYCODE_ESCAPE, XK_Escape);
        MAP.put(KeyEvent.KEYCODE_SPACE, 0x20);
        MAP.put(KeyEvent.KEYCODE_DPAD_LEFT, 0xff51);
        MAP.put(KeyEvent.KEYCODE_DPAD_UP, 0xff52);
        MAP.put(KeyEvent.KEYCODE_DPAD_RIGHT, 0xff53);
        MAP.put(KeyEvent.KEYCODE_DPAD_DOWN, 0xff54);
        MAP.put(KeyEvent.KEYCODE_DPAD_CENTER, XK_Return);
        MAP.put(KeyEvent.KEYCODE_MOVE_HOME, 0xff50);
        MAP.put(KeyEvent.KEYCODE_MOVE_END, 0xff57);
        MAP.put(KeyEvent.KEYCODE_PAGE_UP, 0xff55);
        MAP.put(KeyEvent.KEYCODE_PAGE_DOWN, 0xff56);
        MAP.put(KeyEvent.KEYCODE_INSERT, 0xff63);
        MAP.put(KeyEvent.KEYCODE_SHIFT_LEFT, XK_Shift_L);
        MAP.put(KeyEvent.KEYCODE_SHIFT_RIGHT, 0xffe2);
        MAP.put(KeyEvent.KEYCODE_CTRL_LEFT, XK_Control_L);
        MAP.put(KeyEvent.KEYCODE_CTRL_RIGHT, 0xffe4);
        MAP.put(KeyEvent.KEYCODE_ALT_LEFT, XK_Alt_L);
        MAP.put(KeyEvent.KEYCODE_ALT_RIGHT, 0xffea);
        MAP.put(KeyEvent.KEYCODE_META_LEFT, XK_Super_L);
        MAP.put(KeyEvent.KEYCODE_META_RIGHT, 0xffec);
        MAP.put(KeyEvent.KEYCODE_CAPS_LOCK, 0xffe5);
        MAP.put(KeyEvent.KEYCODE_NUM_LOCK, 0xff7f);
        MAP.put(KeyEvent.KEYCODE_SCROLL_LOCK, 0xff14);
        MAP.put(KeyEvent.KEYCODE_BREAK, 0xff13);
        MAP.put(KeyEvent.KEYCODE_SYSRQ, 0xff61);
        MAP.put(KeyEvent.KEYCODE_MENU, 0xff67);
        for (int i = 0; i < 12; i++) {
            MAP.put(KeyEvent.KEYCODE_F1 + i, XK_F1 + i);
        }
    }

    private KeyMap() {
    }

    /** Keysym for a key event, or 0 if it cannot be mapped. */
    static int fromKeyEvent(KeyEvent e) {
        int ks = MAP.get(e.getKeyCode(), 0);
        if (ks != 0) {
            return ks;
        }
        // Printable keys: use the character without Ctrl/Alt applied so that
        // e.g. Ctrl+C sends Control_L + 'c'.
        int meta = e.getMetaState() & (KeyEvent.META_SHIFT_MASK | KeyEvent.META_CAPS_LOCK_ON);
        int c = e.getUnicodeChar(meta);
        if (c == 0) {
            c = e.getUnicodeChar(0);
        }
        return c > 0 ? fromChar(c) : 0;
    }

    /** Keysym for a Unicode code point. */
    static int fromChar(int cp) {
        if (cp == '\n' || cp == '\r') {
            return XK_Return;
        }
        if (cp == '\t') {
            return XK_Tab;
        }
        if (cp == '\b') {
            return XK_BackSpace;
        }
        if ((cp >= 0x20 && cp <= 0x7e) || (cp >= 0xa0 && cp <= 0xff)) {
            return cp;
        }
        return 0x01000000 | cp;
    }
}
