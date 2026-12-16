package com.jadxmobile.app;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;

public class JadxServerService extends Service {
    public static final String ACTION_START = "com.jadxmobile.app.START_SERVER";
    public static final String ACTION_STOP = "com.jadxmobile.app.STOP_SERVER";
    private static final String CHANNEL_ID = "jadx_engine_channel";
    private static final int NOTIF_ID = 8765;

    private static volatile EmbeddedJadxServer serverInstance;
    private static volatile String lastStartError = null;

    public static EmbeddedJadxServer getServer() {
        return serverInstance;
    }

    public static String getLastStartError() {
        return lastStartError;
    }

    public static synchronized int ensureStarted(android.content.Context ctx) throws IOException {
        if (serverInstance == null) {
            serverInstance = new EmbeddedJadxServer(ctx.getApplicationContext());
        }
        int port;
        if (!serverInstance.isRunning()) {
            lastStartError = null;
            port = serverInstance.start(8766);
        } else {
            port = serverInstance.getPort();
        }
        writePortFile(ctx, port);
        return port;
    }

    private static void writePortFile(android.content.Context ctx, int port) {
        try {
            File f = new File(ctx.getFilesDir(), "server_port.txt");
            try (FileOutputStream fos = new FileOutputStream(f)) {
                fos.write(String.valueOf(port).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {
        }
    }

    @Override
    public void onCreate() {
        super.onCreate();
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler(new Thread.UncaughtExceptionHandler() {
            @Override
            public void uncaughtException(Thread t, Throwable e) {
                JadxEngine.saveCrashLog(JadxServerService.this, "EngineProcess/" + t.getName(), e);
                if (prev != null) {
                    prev.uncaughtException(t, e);
                }
            }
        });
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopServerAndSelf();
            return START_NOT_STICKY;
        }

        int port = 8765;
        try {
            port = ensureStarted(this);
        } catch (IOException e) {
            lastStartError = e.getMessage();
            JadxEngine.saveCrashLog(this, "ServerStart", e);
        }

        Notification notif = buildNotification(port);
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Throwable ignored) {
            try {
                startForeground(NOTIF_ID, notif);
            } catch (Throwable ignored2) {
            }
        }
        return START_STICKY;
    }

    private Notification buildNotification(int port) {
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
            if (nm != null && nm.getNotificationChannel(CHANNEL_ID) == null) {
                NotificationChannel ch = new NotificationChannel(
                        CHANNEL_ID, "JADX Engine", NotificationManager.IMPORTANCE_LOW);
                ch.setDescription("Локальный движок декомпиляции JADX Mobile");
                nm.createNotificationChannel(ch);
            }
        }

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.setFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        int piFlags = Build.VERSION.SDK_INT >= 23
                ? (PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE)
                : PendingIntent.FLAG_UPDATE_CURRENT;
        PendingIntent openPi = PendingIntent.getActivity(this, 0, openIntent, piFlags);

        Intent stopIntent = new Intent(this, JadxServerService.class);
        stopIntent.setAction(ACTION_STOP);
        PendingIntent stopPi = PendingIntent.getService(this, 1, stopIntent, piFlags);

        Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, CHANNEL_ID)
                : new Notification.Builder(this);
        b.setContentTitle("JADX Mobile активен")
                .setContentText("Встроенный движок JADX " + JadxEngine.getVersion() + " (127.0.0.1:" + port + ")")
                .setSmallIcon(R.drawable.ic_launcher)
                .setOngoing(true)
                .setContentIntent(openPi)
                .addAction(new Notification.Action.Builder(0, "Остановить", stopPi).build());
        return b.build();
    }

    private void stopServerAndSelf() {
        EmbeddedJadxServer s = serverInstance;
        if (s != null) {
            s.stop();
        }
        try {
            stopForeground(true);
        } catch (Throwable ignored) {
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        EmbeddedJadxServer s = serverInstance;
        if (s != null) {
            s.stop();
        }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
