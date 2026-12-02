package org.qemu.x86android;

import android.net.LocalSocket;
import android.net.LocalSocketAddress;

import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;

/**
 * Sends S Pen samples to QEMU's usb-pen-tablet device (hw/usb/dev-pen.c)
 * through its chardev unix socket: 10-byte little-endian packets.
 */
final class PenClient {
    static final int IN_RANGE = 16;
    static final int TIP = 1;
    static final int BARREL = 2;
    static final int INVERT = 4;
    static final int ERASER = 8;

    private final LocalSocket socket;
    private final OutputStream out;
    private final ExecutorService tx = Executors.newSingleThreadExecutor();
    private volatile boolean closed;

    private PenClient(LocalSocket s) throws IOException {
        socket = s;
        out = s.getOutputStream();
    }

    /** Connects to the socket. Blocks; call off the UI thread. */
    static PenClient connect(String path) throws IOException {
        LocalSocket s = new LocalSocket();
        try {
            s.connect(new LocalSocketAddress(path, LocalSocketAddress.Namespace.FILESYSTEM));
        } catch (IOException e) {
            s.close();
            throw e;
        }
        return new PenClient(s);
    }

    /**
     * @param x,y       0..32767 across the guest screen
     * @param pressure  0..4095
     * @param tiltX,tiltY degrees, -90..90
     */
    void send(int flags, int x, int y, int pressure, int tiltX, int tiltY) {
        if (closed) {
            return;
        }
        final byte[] p = {
                0x50, (byte) flags,
                (byte) x, (byte) (x >> 8),
                (byte) y, (byte) (y >> 8),
                (byte) pressure, (byte) (pressure >> 8),
                (byte) tiltX, (byte) tiltY,
        };
        try {
            tx.execute(() -> {
                try {
                    out.write(p);
                } catch (IOException e) {
                    close();
                }
            });
        } catch (RejectedExecutionException ignored) {
            // closed
        }
    }

    boolean isClosed() {
        return closed;
    }

    void close() {
        if (closed) {
            return;
        }
        closed = true;
        tx.shutdown();
        try {
            socket.close();
        } catch (IOException ignored) {
            // already closed
        }
    }
}
