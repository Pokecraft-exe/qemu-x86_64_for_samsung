package org.qemu.x86android;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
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
 * while the activity is in the background or being re-created.
 */
public class QemuService extends Service {

    public interface StateListener {
        /** Called on an arbitrary thread when the VM starts or stops. */
        void onVmStateChanged(boolean running);
    }

    public static final String EXTRA_CONFIG = "config";
    public static final String ACTION_STOP = "org.qemu.x86android.STOP";

    private static final String CHANNEL_ID = "qemu";
    private static final int NOTIFICATION_ID = 1;
    private static final int MAX_LOG_LINES = 2000;
    // ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE (API 34)
    private static final int FGS_TYPE_SPECIAL_USE = 0x40000000;

    public class LocalBinder extends Binder {
        public QemuService getService() {
            return QemuService.this;
        }
    }

    private final IBinder binder = new LocalBinder();
    private final ArrayDeque<String> logLines = new ArrayDeque<>();
    private final List<QemuLauncher.LogListener> logListeners = new ArrayList<>();
    private final List<StateListener> stateListeners = new ArrayList<>();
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
            startForeground(NOTIFICATION_ID, n, FGS_TYPE_SPECIAL_USE);
        } else {
            startForeground(NOTIFICATION_ID, n);
        }

        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopVm();
            return START_NOT_STICKY;
        }
        VmConfig cfg = intent == null ? null
                : (VmConfig) intent.getSerializableExtra(EXTRA_CONFIG);
        if (cfg == null) {
            if (!launcher.isRunning()) {
                stopForeground(STOP_FOREGROUND_REMOVE);
                stopSelf();
            }
            return START_NOT_STICKY;
        }
        if (!launcher.isRunning()) {
            try {
                acquireWakeLock();
                launcher.start(cfg, this::log, this::onVmExit);
                updateNotification("VM running (" + cfg.memoryMb + " MiB, "
                        + cfg.cpus + " CPUs)");
                notifyState(true);
            } catch (IOException | RuntimeException e) {
                log("Failed to start QEMU: " + e.getMessage());
                onVmExit(-1);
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

    /** Hard stop (monitor "quit", then kill). */
    public void stopVm() {
        new Thread(launcher::stop, "qemu-stop").start();
    }

    public void addStateListener(StateListener l) {
        synchronized (stateListeners) {
            stateListeners.add(l);
        }
    }

    public void removeStateListener(StateListener l) {
        synchronized (stateListeners) {
            stateListeners.remove(l);
        }
    }

    /** Registers a log listener and replays the existing log to it. */
    public void addLogListener(QemuLauncher.LogListener l) {
        List<String> snapshot;
        synchronized (logLines) {
            logListeners.add(l);
            snapshot = new ArrayList<>(logLines);
        }
        for (String s : snapshot) {
            l.onLine(s);
        }
    }

    public void removeLogListener(QemuLauncher.LogListener l) {
        synchronized (logLines) {
            logListeners.remove(l);
        }
    }

    public void clearLog() {
        synchronized (logLines) {
            logLines.clear();
        }
    }

    // ------------------------------------------------------------------

    void log(String line) {
        List<QemuLauncher.LogListener> ls;
        synchronized (logLines) {
            logLines.addLast(line);
            while (logLines.size() > MAX_LOG_LINES) {
                logLines.removeFirst();
            }
            ls = new ArrayList<>(logListeners);
        }
        for (QemuLauncher.LogListener l : ls) {
            l.onLine(line);
        }
    }

    private void notifyState(boolean running) {
        List<StateListener> ls;
        synchronized (stateListeners) {
            ls = new ArrayList<>(stateListeners);
        }
        for (StateListener l : ls) {
            l.onVmStateChanged(running);
        }
    }

    private void onVmExit(int exitCode) {
        // Keep the log and the reason so the activity can show them.
        StringBuilder sb = new StringBuilder();
        synchronized (logLines) {
            for (String l : logLines) {
                sb.append(l).append('\n');
            }
        }
        ExitReport.save(this, exitCode, sb.toString());
        releaseWakeLock();
        stopForeground(STOP_FOREGROUND_REMOVE);
        stopSelf();
        notifyState(false);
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
        PendingIntent open = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        PendingIntent stop = PendingIntent.getService(this, 1,
                new Intent(this, QemuService.class).setAction(ACTION_STOP),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CHANNEL_ID)
                .setContentTitle("QEMU x86_64")
                .setContentText(text)
                .setSmallIcon(notificationIcon())
                .setContentIntent(open)
                .addAction(new Notification.Action.Builder(null, "Force stop", stop).build())
                .setOngoing(true)
                .build();
    }

    /** QEMU silhouette (res/drawable-xxx/ic_notification.png), looked up by name
     *  because the Termux build does not generate an R class. */
    private int notificationIcon() {
        int id = getResources().getIdentifier("ic_notification", "drawable", getPackageName());
        return id != 0 ? id : android.R.drawable.ic_media_play;
    }

        private void updateNotification(String text) {
        getSystemService(NotificationManager.class)
                .notify(NOTIFICATION_ID, buildNotification(text));
    }
}
