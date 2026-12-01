package org.qemu.x86android;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Minimal RFB (VNC) 3.8 client for QEMU's built-in VNC server, used only as
 * a local transport between the QEMU process and the app's native display
 * view (over a unix socket, no network involved).
 *
 * <p>Supported: Raw and CopyRect encodings, DesktopSize and
 * ExtendedDesktopSize pseudo-encodings (so the guest resolution can follow
 * the phone's screen size and rotation), key and pointer events.
 *
 * <p>The framebuffer is kept as ARGB ints ({@link #framebuffer()}), ready for
 * {@code Bitmap.setPixels}. This class has no Android dependencies.
 */
public final class RfbClient {

    public interface Listener {
        /** The framebuffer was (re)allocated with a new size. */
        void onFramebufferResized(int width, int height);

        /** A rectangle of the framebuffer changed. Called on the reader thread. */
        void onFramebufferUpdated(int x, int y, int w, int h);

        /** One complete FramebufferUpdate message was processed. */
        void onUpdateComplete();

        /** The server accepted / rejected (status != 0) a desktop size change. */
        void onDesktopSizeReply(int reason, int status, int width, int height);

        /** The connection ended (error is null on a clean close). */
        void onDisconnected(Exception error);
    }

    private static final int ENC_RAW = 0;
    private static final int ENC_COPYRECT = 1;
    private static final int ENC_DESKTOP_SIZE = -223;
    private static final int ENC_EXT_DESKTOP_SIZE = -308;

    public static final int BUTTON_LEFT = 1;
    public static final int BUTTON_MIDDLE = 2;
    public static final int BUTTON_RIGHT = 4;
    public static final int WHEEL_UP = 8;
    public static final int WHEEL_DOWN = 16;

    private final DataInputStream in;
    private final OutputStream out;
    private final Listener listener;
    private final Object fbLock = new Object();
    /** All input events are written from one thread, in order. */
    private final ExecutorService tx = Executors.newSingleThreadExecutor();

    private int[] fb = new int[0];
    private int fbWidth, fbHeight;
    private byte[] rowBuf = new byte[0];
    private String desktopName = "";
    private volatile boolean extDesktopSizeSupported;
    private volatile boolean closed;
    private Runnable onClose;

    public RfbClient(InputStream in, OutputStream out, Listener listener) {
        this.in = new DataInputStream(new BufferedInputStream(in, 256 * 1024));
        this.out = new BufferedOutputStream(out, 8192);
        this.listener = listener;
    }

    /** Optional hook run by {@link #close()} to close the underlying socket. */
    public void setOnClose(Runnable r) {
        onClose = r;
    }

    // ------------------------------------------------------------------
    // Framebuffer access (lock {@link #lock()} while reading pixels)
    // ------------------------------------------------------------------

    public Object lock() {
        return fbLock;
    }

    public int[] framebuffer() {
        return fb;
    }

    public int width() {
        return fbWidth;
    }

    public int height() {
        return fbHeight;
    }

    public String desktopName() {
        return desktopName;
    }

    /** True once the server announced ExtendedDesktopSize support. */
    public boolean canResizeDesktop() {
        return extDesktopSizeSupported;
    }

    // ------------------------------------------------------------------
    // Connection
    // ------------------------------------------------------------------

    /** Performs the RFB handshake. Must be called before {@link #run()}. */
    public void handshake() throws IOException {
        byte[] ver = new byte[12];
        in.readFully(ver);
        String v = new String(ver, StandardCharsets.US_ASCII);
        if (!v.startsWith("RFB ")) {
            throw new IOException("not an RFB server: " + v.trim());
        }
        out.write("RFB 003.008\n".getBytes(StandardCharsets.US_ASCII));
        out.flush();

        int n = in.readUnsignedByte();
        if (n == 0) {
            throw new IOException("server refused connection: " + readString());
        }
        boolean hasNone = false;
        for (int i = 0; i < n; i++) {
            if (in.readUnsignedByte() == 1) {
                hasNone = true;
            }
        }
        if (!hasNone) {
            throw new IOException("server requires authentication");
        }
        out.write(1); // security type None
        out.flush();
        if (in.readInt() != 0) {
            throw new IOException("security handshake failed: " + readString());
        }

        out.write(1); // ClientInit: shared
        out.flush();

        int w = in.readUnsignedShort();
        int h = in.readUnsignedShort();
        in.skipBytes(16); // server pixel format; we set our own below
        desktopName = readString();
        resize(w, h);

        // SetPixelFormat: 32bpp little-endian true colour, 0x00RRGGBB
        synchronized (out) {
            out.write(new byte[]{0, 0, 0, 0,
                    32, 24, 0, 1,
                    0, (byte) 255, 0, (byte) 255, 0, (byte) 255,
                    16, 8, 0,
                    0, 0, 0});
            int[] enc = {ENC_COPYRECT, ENC_RAW, ENC_EXT_DESKTOP_SIZE, ENC_DESKTOP_SIZE};
            out.write(2);
            out.write(0);
            writeU16(enc.length);
            for (int e : enc) {
                writeS32(e);
            }
            out.flush();
        }
        requestUpdate(false);
    }

    /** Reads server messages until the connection closes. Blocks. */
    public void run() {
        Exception error = null;
        try {
            while (!closed) {
                int type = in.readUnsignedByte();
                switch (type) {
                    case 0:
                        boolean resized = readFramebufferUpdate();
                        listener.onUpdateComplete();
                        requestUpdate(!resized);
                        break;
                    case 1: // SetColourMapEntries (not used with true colour)
                        in.skipBytes(3);
                        in.skipBytes(in.readUnsignedShort() * 6);
                        break;
                    case 2: // Bell
                        break;
                    case 3: // ServerCutText
                        in.skipBytes(3);
                        in.skipBytes(in.readInt());
                        break;
                    default:
                        throw new IOException("unknown server message " + type);
                }
            }
        } catch (EOFException e) {
            // server closed the connection
        } catch (IOException e) {
            if (!closed) {
                error = e;
            }
        }
        close();
        listener.onDisconnected(error);
    }

    public void close() {
        if (closed) {
            return;
        }
        closed = true;
        tx.shutdownNow();
        if (onClose != null) {
            onClose.run();
        }
    }

    // ------------------------------------------------------------------
    // Client -> server
    // ------------------------------------------------------------------

    /** Sends a key press or release. {@code keysym} is an X11 keysym. */
    public void sendKey(int keysym, boolean down) {
        if (closed) {
            return;
        }
        send(() -> {
            out.write(4);
            out.write(down ? 1 : 0);
            writeU16(0);
            writeS32(keysym);
        });
    }

    /** Sends pointer position (framebuffer pixels) and button mask. */
    public void sendPointer(int buttonMask, int x, int y) {
        if (closed) {
            return;
        }
        final int px = Math.max(0, Math.min(x, Math.max(0, fbWidth - 1)));
        final int py = Math.max(0, Math.min(y, Math.max(0, fbHeight - 1)));
        send(() -> {
            out.write(5);
            out.write(buttonMask);
            writeU16(px);
            writeU16(py);
        });
    }

    /**
     * Asks QEMU to change the guest display size (SetDesktopSize). QEMU
     * forwards it to the display adapter (virtio-vga); the guest driver then
     * switches mode and the new size arrives as a DesktopSize update.
     */
    public void requestDesktopSize(int w, int h) {
        if (closed || w <= 0 || h <= 0) {
            return;
        }
        send(() -> {
            out.write(251);
            out.write(0);
            writeU16(w);
            writeU16(h);
            out.write(1); // one screen
            out.write(0);
            writeS32(0);  // screen id
            writeU16(0);  // x
            writeU16(0);  // y
            writeU16(w);
            writeU16(h);
            writeS32(0);  // flags
        });
    }

    private interface Writer {
        void write() throws IOException;
    }

    private void send(Writer w) {
        try {
            tx.execute(() -> {
                try {
                    synchronized (out) {
                        w.write();
                        out.flush();
                    }
                } catch (IOException ignored) {
                    // the reader thread will notice the disconnect
                }
            });
        } catch (RejectedExecutionException ignored) {
            // closed
        }
    }

    private void requestUpdate(boolean incremental) throws IOException {
        synchronized (out) {
            out.write(3);
            out.write(incremental ? 1 : 0);
            writeU16(0);
            writeU16(0);
            writeU16(fbWidth);
            writeU16(fbHeight);
            out.flush();
        }
    }

    // ------------------------------------------------------------------
    // Server -> client
    // ------------------------------------------------------------------

    /** @return true if the framebuffer size changed */
    private boolean readFramebufferUpdate() throws IOException {
        in.skipBytes(1);
        int rects = in.readUnsignedShort();
        boolean resized = false;
        for (int i = 0; i < rects; i++) {
            int x = in.readUnsignedShort();
            int y = in.readUnsignedShort();
            int w = in.readUnsignedShort();
            int h = in.readUnsignedShort();
            int enc = in.readInt();
            switch (enc) {
                case ENC_RAW:
                    readRaw(x, y, w, h);
                    break;
                case ENC_COPYRECT:
                    copyRect(in.readUnsignedShort(), in.readUnsignedShort(), x, y, w, h);
                    break;
                case ENC_DESKTOP_SIZE:
                    resized |= resize(w, h);
                    break;
                case ENC_EXT_DESKTOP_SIZE: {
                    int screens = in.readUnsignedByte();
                    in.skipBytes(3 + screens * 16);
                    extDesktopSizeSupported = true;
                    // x = reason (0 server, 1 this client, 2 other client)
                    // y = status (0 ok, 1 prohibited, 2 out of resources,
                    //             3 invalid layout, 4 forwarded to guest)
                    if (y == 0) {
                        resized |= resize(w, h);
                    }
                    listener.onDesktopSizeReply(x, y, w, h);
                    break;
                }
                default:
                    throw new IOException("unsupported encoding " + enc);
            }
        }
        return resized;
    }

    private boolean resize(int w, int h) {
        if (w == fbWidth && h == fbHeight && fb.length == w * h) {
            return false;
        }
        synchronized (fbLock) {
            fb = new int[w * h];
            fbWidth = w;
            fbHeight = h;
        }
        listener.onFramebufferResized(w, h);
        return true;
    }

    private void readRaw(int x, int y, int w, int h) throws IOException {
        int rowBytes = w * 4;
        if (rowBuf.length < rowBytes) {
            rowBuf = new byte[rowBytes];
        }
        boolean inside = x + w <= fbWidth && y + h <= fbHeight;
        for (int row = 0; row < h; row++) {
            in.readFully(rowBuf, 0, rowBytes);
            if (!inside) {
                continue;
            }
            synchronized (fbLock) {
                int dst = (y + row) * fbWidth + x;
                for (int i = 0, b = 0; i < w; i++, b += 4) {
                    // bytes are B, G, R, X (little endian 0x00RRGGBB)
                    fb[dst + i] = 0xFF000000
                            | (rowBuf[b + 2] & 0xFF) << 16
                            | (rowBuf[b + 1] & 0xFF) << 8
                            | (rowBuf[b] & 0xFF);
                }
            }
        }
        if (inside) {
            listener.onFramebufferUpdated(x, y, w, h);
        }
    }

    private void copyRect(int sx, int sy, int dx, int dy, int w, int h) {
        if (sx + w > fbWidth || sy + h > fbHeight || dx + w > fbWidth || dy + h > fbHeight) {
            return;
        }
        synchronized (fbLock) {
            if (sy < dy) {
                for (int r = h - 1; r >= 0; r--) {
                    System.arraycopy(fb, (sy + r) * fbWidth + sx, fb, (dy + r) * fbWidth + dx, w);
                }
            } else {
                for (int r = 0; r < h; r++) {
                    System.arraycopy(fb, (sy + r) * fbWidth + sx, fb, (dy + r) * fbWidth + dx, w);
                }
            }
        }
        listener.onFramebufferUpdated(dx, dy, w, h);
    }

    // ------------------------------------------------------------------

    private String readString() throws IOException {
        int len = in.readInt();
        if (len < 0 || len > 1 << 20) {
            throw new IOException("bad string length " + len);
        }
        byte[] b = new byte[len];
        in.readFully(b);
        return new String(b, StandardCharsets.UTF_8);
    }

    private void writeU16(int v) throws IOException {
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }

    private void writeS32(int v) throws IOException {
        out.write((v >> 24) & 0xFF);
        out.write((v >> 16) & 0xFF);
        out.write((v >> 8) & 0xFF);
        out.write(v & 0xFF);
    }
}
