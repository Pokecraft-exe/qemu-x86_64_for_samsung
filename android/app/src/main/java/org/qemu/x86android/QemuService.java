package org.qemu.x86android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;

/**
 * Foreground service that owns the QEMU process, so the VM keeps running
 * when the activity is in the background.
 */
public class QemuService extends Service {

    public static final String EXTRA_CONFIG = "config";
    private static final String CHANNEL_ID = "qemu";
    private static final int NOTIFICATION_ID = 1;
    private static final int MAX_LOG_LINES = 2000;

    public class LocalBinder extends Binder {
        public QemuService getService() {
            return QemuService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final ArrayDeque<String> logLines = new ArrayDeque<>();
    private final List<QemuLauncher.LogListener> listeners = new ArrayList<>();
    private QemuLauncher launcher;
    private PowerManager.WakeLock wakeLock;

    @Override
    public void onCreate() {
        super.onCreate();
        launcher = new QemuLauncher(this);
        NotificationManager nm = getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel(
                CHANNEL_ID, "Virtual machine", NotificationManager.IMPORTANCE_LOW));
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = buildNotification("Starting VM...");
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n,
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }

        VmConfig cfg = intent == null ? null
                : (VmConfig) intent.getSerializableExtra(EXTRA_CONFIG);
        if (cfg == null) {
            stopSelf();
            return START_NOT_STICKY;
        }
        if (!launcher.isRunning()) {
            try {
                acquireWakeLock();
                launcher.start(cfg, this::log, this::onVmExit);
                updateNotification("VM running — VNC on 127.0.0.1:" + (5900 + cfg.vncDisplay));
            } catch (IOException | RuntimeException e) {
                log("Failed to start QEMU: " + e);
                onVmExit();
            }
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return binder;
    }

    @Override
    public void onDestroy() {
        // stop() blocks; don't do it on the main thread.
        new Thread(launcher::stop, "qemu-stop").start();
        releaseWakeLock();
        super.onDestroy();
    }

    // ------------------------------------------------------------------
    // API for the activity
    // ------------------------------------------------------------------

    public QemuLauncher launcher() {
        return launcher;
    }

    public boolean isRunning() {
        return launcher.isRunning();
    }

    public void stopVm() {
        new Thread(() -> {
            launcher.stop();
            stopSelf();
        }, "qemu-stop").start();
    }

    /** Registers a listener and replays the existing log to it. */
    public void addLogListener(QemuLauncher.LogListener l) {
        List<String> snapshot;
        synchronized (logLines) {
            listeners.add(l);
            snapshot = new ArrayList<>(logLines);
        }
        for (String s : snapshot) {
            l.onLine(s);
        }
    }

    public void removeLogListener(QemuLauncher.LogListener l) {
        synchronized (logLines) {
            listeners.remove(l);
        }
    }

    // ------------------------------------------------------------------

    private void log(String line) {
        List<QemuLauncher.LogListener> ls;
        synchronized (logLines) {
            logLines.addLast(line);
            while (logLines.size() > MAX_LOG_LINES) {
                logLines.removeFirst();
            }
            ls = new ArrayList<>(listeners);
        }
        for (QemuLauncher.LogListener l : ls) {
            l.onLine(line);
        }
    }

    private void onVmExit() {
        releaseWakeLock();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
    }

    private void acquireWakeLock() {
        if (wakeLock == null) {
            PowerManager pm = getSystemService(PowerManager.class);
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "qemu:vm");
            wakeLock.acquire();
        }
    }

    private void releaseWakeLock() {
        if (wakeLock != null && wakeLock.isHeld()) {
            wakeLock.release();
        }
        wakeLock = null;
    }

    private Notification buildNotification(String text) {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("QEMU x86_64")
                .setContentText(text)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setContentIntent(pi)
                .setOngoing(true)
                .build();
    }

    private void updateNotification(String text) {
        getSystemService(NotificationManager.class)
                .notify(NOTIFICATION_ID, buildNotification(text));
    }
}
