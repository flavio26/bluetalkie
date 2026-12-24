package com.flavio26.bluetalkie;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/** Mantiene la radio viva con la pantalla apagada (servicio en primer plano + notificación). */
public class RadioService extends Service {
    static final String CH = "radio";
    static final int ID = 7;
    private PowerManager.WakeLock lock;
    private String lastText = "";

    @Override public IBinder onBind(Intent i) { return null; }

    @Override
    public void onCreate() {
        super.onCreate();
        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        NotificationChannel c = new NotificationChannel(CH, "Radio encendida", NotificationManager.IMPORTANCE_LOW);
        c.setDescription("Aviso fijo mientras BlueTalkie escucha el canal");
        c.setShowBadge(false);
        nm.createNotificationChannel(c);
        Notification n = build("Escuchando el canal…");
        try {
            if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE);
            else startForeground(ID, n);
        } catch (Throwable e) {
            stopSelf();
            return;
        }
        PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
        lock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "BlueTalkie:radio");
        lock.setReferenceCounted(false);
        lock.acquire(8 * 60 * 60 * 1000L);
        Radio.get(this).notifier = new Radio.Notifier() {
            public void update(String text) {
                if (text.equals(lastText)) return;
                lastText = text;
                try { ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(ID, build(text)); } catch (Throwable ignored) {}
            }
        };
    }

    private Notification build(String text) {
        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CH)
                .setSmallIcon(R.drawable.ic_stat_radio)
                .setContentTitle("BlueTalkie")
                .setContentText(text)
                .setContentIntent(pi)
                .setOngoing(true)
                .setCategory(Notification.CATEGORY_SERVICE)
                .build();
    }

    @Override public int onStartCommand(Intent i, int f, int id) { return START_NOT_STICKY; }

    @Override
    public void onDestroy() {
        Radio.get(this).notifier = null;
        if (lock != null && lock.isHeld()) lock.release();
        super.onDestroy();
    }
}
