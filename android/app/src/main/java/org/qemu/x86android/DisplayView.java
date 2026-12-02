package org.qemu.x86android;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.text.InputType;
import android.view.GestureDetector;
import android.view.HapticFeedbackConstants;
import android.view.InputDevice;
import android.view.KeyEvent;
import android.view.PointerIcon;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.inputmethod.BaseInputConnection;
import android.view.inputmethod.EditorInfo;
import android.view.inputmethod.InputConnection;
import android.view.inputmethod.InputMethodManager;

/**
 * Native Android view that shows the VM screen and forwards touch, mouse and
 * keyboard input to it.
 *
 * <p>The guest display size follows this view: whenever the view size changes
 * (first layout, rotation, split screen, DeX window resize) the new size,
 * multiplied by the configured scale, is sent to QEMU, which passes it on to
 * the guest's display driver (virtio-vga).
 *
 * <p>Touch: tap = left click, long press = right click, drag = left-button
 * drag, two-finger drag = scroll wheel. A hardware mouse is passed through.
 */
public class DisplayView extends View implements RfbClient.Listener {

    public interface Callback {
        /** Guest display size changed (runs on the UI thread). */
        void onGuestResolution(int width, int height);

        /** The display connection closed (runs on the UI thread). */
        void onDisplayDisconnected(Exception error);
    }

    private final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
    private final Paint textPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Rect dst = new Rect();
    private final Rect dirty = new Rect();
    private final GestureDetector gestures;
    private final int touchSlop;

    private RfbClient client;
    private Callback callback;
    /** S Pen -> virtual pen tablet; null when not in use. */
    private PenClient pen;
    /** Fingers -> virtual touchscreen; null = fingers act as a mouse. */
    private PenClient touch;
    private Runnable onPenSeen;
    private Bitmap bitmap;
    private float scale = 0.5f;
    private int fixedW, fixedH;
    private String message = "VM not running";

    private int lastRequestW, lastRequestH;
    private boolean dragging, multiTouch, longPressed;
    private float downX, downY, scrollAccum, lastScrollY;
    private int mouseButtons;
    private String composing = "";

    private final Runnable sendSize = this::requestGuestSize;

    public DisplayView(Context context) {
        super(context);
        setFocusable(true);
        setFocusableInTouchMode(true);
        setBackgroundColor(Color.BLACK);
        textPaint.setColor(Color.LTGRAY);
        textPaint.setTextAlign(Paint.Align.CENTER);
        textPaint.setTextSize(16 * getResources().getDisplayMetrics().scaledDensity);
        touchSlop = ViewConfiguration.get(context).getScaledTouchSlop();
        gestures = new GestureDetector(context, new GestureDetector.SimpleOnGestureListener() {
            @Override
            public boolean onDown(MotionEvent e) {
                return true;
            }

            @Override
            public boolean onSingleTapUp(MotionEvent e) {
                if (!dragging && !multiTouch && !longPressed) {
                    click(e.getX(), e.getY(), RfbClient.BUTTON_LEFT);
                }
                return true;
            }

            @Override
            public void onLongPress(MotionEvent e) {
                if (!dragging && !multiTouch) {
                    longPressed = true;
                    performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
                    click(e.getX(), e.getY(), RfbClient.BUTTON_RIGHT);
                }
            }
        });
        gestures.setIsLongpressEnabled(true);
    }

    // ------------------------------------------------------------------
    // Public API
    // ------------------------------------------------------------------

    public void setCallback(Callback cb) {
        callback = cb;
    }

    /** Routes S Pen input to the VM's pen tablet (null = S Pen acts as a mouse). */
    public void setPen(PenClient p) {
        pen = p;
    }

    /** Routes finger input to the VM's touchscreen (null = fingers act as a mouse). */
    public void setTouch(PenClient t) {
        touch = t;
    }

    /** Called (once per event) when an S Pen event is seen. */
    public void setOnPenSeen(Runnable r) {
        onPenSeen = r;
    }

    /** Guest pixels per phone pixel (1.0 = native resolution). */
    public void setScale(float s) {
        scale = Math.max(0.25f, Math.min(1f, s));
        fixedW = fixedH = 0;
        lastRequestW = lastRequestH = 0;
        scheduleSizeUpdate();
    }

    /**
     * Fixed guest resolution (0, 0 = follow the screen). Applied at once
     * while the VM runs, like plugging in another monitor (needs the
     * virtio-vga adapter and a virtio-gpu driver in the guest).
     */
    public void setFixedResolution(int w, int h) {
        fixedW = w;
        fixedH = h;
        lastRequestW = lastRequestH = 0;
        scheduleSizeUpdate();
    }

    /** Guest display size that matches this view and the scale. */
    public int[] desiredGuestSize() {
        if (fixedW > 0 && fixedH > 0) {
            return new int[]{fixedW, fixedH};
        }
        int w = getWidth() > 0 ? getWidth() : getResources().getDisplayMetrics().widthPixels;
        int h = getHeight() > 0 ? getHeight() : getResources().getDisplayMetrics().heightPixels;
        int gw = Math.max(320, Math.round(w * scale)) & ~7;
        int gh = Math.max(240, Math.round(h * scale)) & ~1;
        return new int[]{gw, gh};
    }

    public void attach(RfbClient c) {
        client = c;
        lastRequestW = lastRequestH = 0;
        message = null;
        invalidate();
    }

    public void detach(String msg) {
        client = null;
        message = msg;
        bitmap = null;
        invalidate();
    }

    /** Re-sends the screen size to the guest (e.g. after its driver loaded). */
    public void fitGuestToScreen() {
        lastRequestW = lastRequestH = 0;
        requestGuestSize();
    }

    /** Presses the keys in order and releases them in reverse order. */
    public void sendKeyCombo(int... keysyms) {
        RfbClient c = client;
        if (c == null) {
            return;
        }
        for (int k : keysyms) {
            c.sendKey(k, true);
        }
        for (int i = keysyms.length - 1; i >= 0; i--) {
            c.sendKey(keysyms[i], false);
        }
    }

    public void showKeyboard() {
        requestFocus();
        InputMethodManager imm = getContext().getSystemService(InputMethodManager.class);
        imm.showSoftInput(this, InputMethodManager.SHOW_IMPLICIT);
    }

    // ------------------------------------------------------------------
    // RfbClient.Listener (reader thread)
    // ------------------------------------------------------------------

    @Override
    public void onFramebufferResized(int width, int height) {
        post(() -> {
            if (callback != null) {
                callback.onGuestResolution(width, height);
            }
            scheduleSizeUpdate();
        });
    }

    @Override
    public void onFramebufferUpdated(int x, int y, int w, int h) {
        RfbClient c = client;
        if (c == null) {
            return;
        }
        synchronized (c.lock()) {
            dirty.union(x, y, x + w, y + h);
        }
    }

    @Override
    public void onUpdateComplete() {
        postInvalidateOnAnimation();
    }

    @Override
    public void onDesktopSizeReply(int reason, int status, int width, int height) {
        // First announcement tells us resizing is possible: match the screen.
        if (reason == 0) {
            post(this::scheduleSizeUpdate);
        }
    }

    @Override
    public void onDisconnected(Exception error) {
        post(() -> {
            detach("VM display disconnected");
            if (callback != null) {
                callback.onDisplayDisconnected(error);
            }
        });
    }

    // ------------------------------------------------------------------
    // Size handling
    // ------------------------------------------------------------------

    @Override
    protected void onSizeChanged(int w, int h, int oldw, int oldh) {
        super.onSizeChanged(w, h, oldw, oldh);
        scheduleSizeUpdate();
    }

    private void scheduleSizeUpdate() {
        removeCallbacks(sendSize);
        // Debounce: rotation can deliver several intermediate sizes.
        postDelayed(sendSize, 300);
    }

    private void requestGuestSize() {
        RfbClient c = client;
        if (c == null || !c.canResizeDesktop() || getWidth() == 0) {
            return;
        }
        int[] s = desiredGuestSize();
        if (s[0] == c.width() && s[1] == c.height()) {
            return;
        }
        if (s[0] == lastRequestW && s[1] == lastRequestH) {
            return;
        }
        lastRequestW = s[0];
        lastRequestH = s[1];
        c.requestDesktopSize(s[0], s[1]);
    }

    // ------------------------------------------------------------------
    // Drawing
    // ------------------------------------------------------------------

    @Override
    protected void onDraw(Canvas canvas) {
        RfbClient c = client;
        if (c == null) {
            drawMessage(canvas);
            return;
        }
        synchronized (c.lock()) {
            int fw = c.width();
            int fh = c.height();
            if (fw <= 0 || fh <= 0) {
                return;
            }
            if (bitmap == null || bitmap.getWidth() != fw || bitmap.getHeight() != fh) {
                bitmap = Bitmap.createBitmap(fw, fh, Bitmap.Config.ARGB_8888);
                dirty.set(0, 0, fw, fh);
            }
            if (!dirty.isEmpty() && dirty.intersect(0, 0, fw, fh)) {
                bitmap.setPixels(c.framebuffer(), dirty.top * fw + dirty.left, fw,
                        dirty.left, dirty.top, dirty.width(), dirty.height());
            }
            dirty.setEmpty();
        }
        computeDst();
        canvas.drawBitmap(bitmap, null, dst, paint);
    }

    private void drawMessage(Canvas canvas) {
        if (message != null) {
            canvas.drawText(message, getWidth() / 2f, getHeight() / 2f, textPaint);
        }
    }

    /** Fit the framebuffer into the view, keeping its aspect ratio. */
    private void computeDst() {
        int vw = getWidth(), vh = getHeight();
        int fw = bitmap.getWidth(), fh = bitmap.getHeight();
        float s = Math.min((float) vw / fw, (float) vh / fh);
        int w = Math.round(fw * s), h = Math.round(fh * s);
        int l = (vw - w) / 2, t = (vh - h) / 2;
        dst.set(l, t, l + w, t + h);
    }

    // ------------------------------------------------------------------
    // Pointer input
    // ------------------------------------------------------------------

    // ------------------------------------------------------------------
    // Fingers -> HID multi-touch screen
    // ------------------------------------------------------------------

    private static final int MAX_CONTACTS = 5;

    /** @return true if the event was sent to the touchscreen */
    private boolean handleTouch(MotionEvent e) {
        PenClient t = touch;
        if (t == null || t.isClosed() || dst.width() == 0) {
            return false;   // no touchscreen: fingers act as a mouse
        }
        int action = e.getActionMasked();
        if (action == MotionEvent.ACTION_DOWN) {
            requestFocus();
        }
        // Batched older samples first, for smooth moves.
        if (action == MotionEvent.ACTION_MOVE) {
            for (int h = 0; h < e.getHistorySize(); h++) {
                touchFrame(t, e, h, -1, false);
            }
        }
        boolean allUp = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL;
        int liftedIndex = action == MotionEvent.ACTION_POINTER_UP ? e.getActionIndex() : -1;
        touchFrame(t, e, -1, liftedIndex, allUp);
        return true;
    }

    /** One frame with all contacts; h = history index, or -1 for current. */
    private void touchFrame(PenClient t, MotionEvent e, int h, int liftedIndex, boolean allUp) {
        int n = Math.min(e.getPointerCount(), MAX_CONTACTS);
        byte[] p = new byte[2 + MAX_CONTACTS * 6];
        p[0] = 0x54;
        p[1] = (byte) n;
        for (int i = 0; i < n; i++) {
            float vx = h < 0 ? e.getX(i) : e.getHistoricalX(i, h);
            float vy = h < 0 ? e.getY(i) : e.getHistoricalY(i, h);
            int x = Math.round(Math.max(0f, Math.min(1f, (vx - dst.left) / dst.width())) * 32767);
            int y = Math.round(Math.max(0f, Math.min(1f, (vy - dst.top) / dst.height())) * 32767);
            boolean tip = !allUp && i != liftedIndex;
            int o = 2 + i * 6;
            p[o] = (byte) (e.getPointerId(i) & 0x7f);
            p[o + 1] = (byte) (tip ? 1 : 0);
            p[o + 2] = (byte) x;
            p[o + 3] = (byte) (x >> 8);
            p[o + 4] = (byte) y;
            p[o + 5] = (byte) (y >> 8);
        }
        t.sendRaw(p);
    }

    // ------------------------------------------------------------------
    // S Pen -> HID pen tablet
    // ------------------------------------------------------------------

    /** @return true if the event was sent to the pen tablet */
    private boolean handlePen(MotionEvent e) {
        if (onPenSeen != null) {
            onPenSeen.run();
        }
        PenClient p = pen;
        if (p == null || p.isClosed() || dst.width() == 0) {
            return false;   // no pen tablet: the S Pen works as a mouse
        }
        int action = e.getActionMasked();
        boolean eraser = e.getToolType(0) == MotionEvent.TOOL_TYPE_ERASER;
        boolean barrel = (e.getButtonState()
                & (MotionEvent.BUTTON_STYLUS_PRIMARY | MotionEvent.BUTTON_SECONDARY)) != 0;

        if (action == MotionEvent.ACTION_HOVER_EXIT || action == MotionEvent.ACTION_CANCEL) {
            penSample(p, 0, e.getX(), e.getY(), 0, 0, 0);
            return true;
        }
        boolean touching = action == MotionEvent.ACTION_DOWN
                || action == MotionEvent.ACTION_MOVE
                || action == MotionEvent.ACTION_POINTER_DOWN;
        int flags = PenClient.IN_RANGE
                | (barrel ? PenClient.BARREL : 0)
                | (eraser ? PenClient.INVERT : 0)
                | (touching ? (eraser ? PenClient.ERASER : PenClient.TIP) : 0);

        // Older samples batched into this event give smooth strokes.
        for (int h = 0; h < e.getHistorySize(); h++) {
            penSample(p, flags, e.getHistoricalX(h), e.getHistoricalY(h),
                    touching ? e.getHistoricalPressure(h) : 0,
                    e.getHistoricalAxisValue(MotionEvent.AXIS_TILT, h),
                    e.getHistoricalAxisValue(MotionEvent.AXIS_ORIENTATION, h));
        }
        penSample(p, flags, e.getX(), e.getY(), touching ? e.getPressure() : 0,
                e.getAxisValue(MotionEvent.AXIS_TILT),
                e.getAxisValue(MotionEvent.AXIS_ORIENTATION));
        return true;
    }

    private void penSample(PenClient p, int flags, float vx, float vy, float pressure,
                           float tilt, float orientation) {
        float nx = (vx - dst.left) / dst.width();
        float ny = (vy - dst.top) / dst.height();
        int x = Math.round(Math.max(0f, Math.min(1f, nx)) * 32767);
        int y = Math.round(Math.max(0f, Math.min(1f, ny)) * 32767);
        int z = Math.round(Math.max(0f, Math.min(1f, pressure)) * 4095);
        if ((flags & (PenClient.TIP | PenClient.ERASER)) != 0 && z == 0) {
            z = 1;   // touching with zero pressure would read as hovering
        }
        // Android: tilt = angle from the screen normal, orientation = direction
        // the pen leans (0 = towards the top, +pi/2 = right). HID: X tilt
        // positive to the right, Y tilt positive towards the bottom.
        double t = Math.tan(Math.min(tilt, 1.55f));
        int tiltX = (int) Math.round(Math.toDegrees(Math.atan(Math.sin(orientation) * t)));
        int tiltY = (int) Math.round(Math.toDegrees(Math.atan(-Math.cos(orientation) * t)));
        p.send(flags, x, y, z, clampTilt(tiltX), clampTilt(tiltY));
    }

    private static int clampTilt(int v) {
        return Math.max(-90, Math.min(90, v));
    }

    private int fbX(float x) {
        RfbClient c = client;
        if (c == null || dst.width() == 0) {
            return 0;
        }
        return Math.round((x - dst.left) * c.width() / dst.width());
    }

    private int fbY(float y) {
        RfbClient c = client;
        if (c == null || dst.height() == 0) {
            return 0;
        }
        return Math.round((y - dst.top) * c.height() / dst.height());
    }

    private void pointer(int mask, float x, float y) {
        RfbClient c = client;
        if (c != null) {
            c.sendPointer(mask, fbX(x), fbY(y));
        }
    }

    private void click(float x, float y, int button) {
        pointer(0, x, y);
        pointer(button, x, y);
        pointer(0, x, y);
    }

    private void wheel(float x, float y, int button) {
        pointer(button, x, y);
        pointer(0, x, y);
    }

    @Override
    public boolean onTouchEvent(MotionEvent e) {
        if (client == null) {
            return super.onTouchEvent(e);
        }
        if (SPen.isPen(e) && handlePen(e)) {
            return true;
        }
        if (!e.isFromSource(InputDevice.SOURCE_MOUSE) && !SPen.isPen(e) && handleTouch(e)) {
            return true;
        }
        if (e.isFromSource(InputDevice.SOURCE_MOUSE)) {
            return onMouseEvent(e);
        }
        gestures.onTouchEvent(e);
        switch (e.getActionMasked()) {
            case MotionEvent.ACTION_DOWN:
                requestFocus();
                dragging = multiTouch = longPressed = false;
                downX = e.getX();
                downY = e.getY();
                pointer(0, downX, downY);
                break;
            case MotionEvent.ACTION_POINTER_DOWN:
                if (dragging) {
                    pointer(0, e.getX(0), e.getY(0));
                    dragging = false;
                }
                multiTouch = true;
                scrollAccum = 0;
                lastScrollY = avgY(e);
                break;
            case MotionEvent.ACTION_MOVE:
                if (multiTouch) {
                    if (e.getPointerCount() >= 2) {
                        float y = avgY(e);
                        scrollAccum += y - lastScrollY;
                        lastScrollY = y;
                        float step = 40 * getResources().getDisplayMetrics().density;
                        while (scrollAccum > step) {
                            wheel(e.getX(0), e.getY(0), RfbClient.WHEEL_UP);
                            scrollAccum -= step;
                        }
                        while (scrollAccum < -step) {
                            wheel(e.getX(0), e.getY(0), RfbClient.WHEEL_DOWN);
                            scrollAccum += step;
                        }
                    }
                } else if (!longPressed) {
                    if (!dragging && Math.hypot(e.getX() - downX, e.getY() - downY) > touchSlop) {
                        dragging = true;
                        pointer(RfbClient.BUTTON_LEFT, downX, downY);
                    }
                    if (dragging) {
                        pointer(RfbClient.BUTTON_LEFT, e.getX(), e.getY());
                    }
                }
                break;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                if (dragging) {
                    pointer(0, e.getX(), e.getY());
                }
                dragging = false;
                break;
            default:
                break;
        }
        return true;
    }

    private static float avgY(MotionEvent e) {
        float s = 0;
        for (int i = 0; i < e.getPointerCount(); i++) {
            s += e.getY(i);
        }
        return s / e.getPointerCount();
    }

    /**
     * Hide Android's own mouse cursor over the VM screen: the guest draws its
     * cursor, so a connected mouse would otherwise show two.
     */
    @Override
    public PointerIcon onResolvePointerIcon(MotionEvent e, int pointerIndex) {
        if (client != null && e.isFromSource(InputDevice.SOURCE_MOUSE)) {
            return PointerIcon.getSystemIcon(getContext(), PointerIcon.TYPE_NULL);
        }
        return super.onResolvePointerIcon(e, pointerIndex);
    }

    /** Hardware mouse (USB/Bluetooth/DeX): pass buttons straight through. */
    private boolean onMouseEvent(MotionEvent e) {
        int bs = e.getButtonState();
        int mask = 0;
        if ((bs & MotionEvent.BUTTON_PRIMARY) != 0) {
            mask |= RfbClient.BUTTON_LEFT;
        }
        if ((bs & MotionEvent.BUTTON_SECONDARY) != 0) {
            mask |= RfbClient.BUTTON_RIGHT;
        }
        if ((bs & MotionEvent.BUTTON_TERTIARY) != 0) {
            mask |= RfbClient.BUTTON_MIDDLE;
        }
        mouseButtons = mask;
        pointer(mask, e.getX(), e.getY());
        return true;
    }

    @Override
    public boolean onGenericMotionEvent(MotionEvent e) {
        if (client != null && SPen.isPen(e) && handlePen(e)) {
            return true;
        }
        if (client != null && e.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_HOVER_MOVE:
                    pointer(mouseButtons, e.getX(), e.getY());
                    return true;
                case MotionEvent.ACTION_SCROLL:
                    float v = e.getAxisValue(MotionEvent.AXIS_VSCROLL);
                    if (v != 0) {
                        wheel(e.getX(), e.getY(), v > 0 ? RfbClient.WHEEL_UP : RfbClient.WHEEL_DOWN);
                    }
                    return true;
                case MotionEvent.ACTION_BUTTON_PRESS:
                case MotionEvent.ACTION_BUTTON_RELEASE:
                    return onMouseEvent(e);
                default:
                    break;
            }
        }
        return super.onGenericMotionEvent(e);
    }

    // ------------------------------------------------------------------
    // Keyboard input
    // ------------------------------------------------------------------

    private static boolean isSystemKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_BACK
                || keyCode == KeyEvent.KEYCODE_VOLUME_UP
                || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN
                || keyCode == KeyEvent.KEYCODE_HOME
                || keyCode == KeyEvent.KEYCODE_POWER;
    }

    @Override
    public boolean onKeyDown(int keyCode, KeyEvent event) {
        return handleKey(event, true) || super.onKeyDown(keyCode, event);
    }

    @Override
    public boolean onKeyUp(int keyCode, KeyEvent event) {
        return handleKey(event, false) || super.onKeyUp(keyCode, event);
    }

    @Override
    public boolean onKeyMultiple(int keyCode, int count, KeyEvent event) {
        if (client != null && event.getCharacters() != null) {
            typeText(event.getCharacters());
            return true;
        }
        return super.onKeyMultiple(keyCode, count, event);
    }

    private boolean handleKey(KeyEvent e, boolean down) {
        RfbClient c = client;
        if (c == null || isSystemKey(e.getKeyCode())) {
            return false;
        }
        int ks = KeyMap.fromKeyEvent(e);
        if (ks == 0) {
            return false;
        }
        c.sendKey(ks, down);
        return true;
    }

    private void typeText(CharSequence text) {
        RfbClient c = client;
        if (c == null) {
            return;
        }
        String s = text.toString();
        for (int i = 0; i < s.length(); ) {
            int cp = s.codePointAt(i);
            i += Character.charCount(cp);
            int ks = KeyMap.fromChar(cp);
            c.sendKey(ks, true);
            c.sendKey(ks, false);
        }
    }

    private void backspace(int n) {
        for (int i = 0; i < n; i++) {
            sendKeyCombo(KeyMap.XK_BackSpace);
        }
    }

    @Override
    public boolean onCheckIsTextEditor() {
        return true;
    }

    @Override
    public InputConnection onCreateInputConnection(EditorInfo outAttrs) {
        // "Visible password" stops most keyboards from autocorrecting and
        // composing, so each typed character goes straight to the VM.
        outAttrs.inputType = InputType.TYPE_CLASS_TEXT
                | InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
                | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS;
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI
                | EditorInfo.IME_FLAG_NO_FULLSCREEN
                | EditorInfo.IME_ACTION_NONE;
        composing = "";
        return new BaseInputConnection(this, false) {
            @Override
            public boolean commitText(CharSequence text, int newCursorPosition) {
                backspace(composing.length());
                composing = "";
                typeText(text);
                return true;
            }

            @Override
            public boolean setComposingText(CharSequence text, int newCursorPosition) {
                backspace(composing.length());
                composing = text.toString();
                typeText(text);
                return true;
            }

            @Override
            public boolean finishComposingText() {
                composing = "";
                return true;
            }

            @Override
            public boolean deleteSurroundingText(int beforeLength, int afterLength) {
                backspace(beforeLength);
                for (int i = 0; i < afterLength; i++) {
                    sendKeyCombo(KeyMap.XK_Delete);
                }
                return true;
            }
        };
    }
}
