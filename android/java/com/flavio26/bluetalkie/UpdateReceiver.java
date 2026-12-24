package com.flavio26.bluetalkie;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.os.Build;

/** Resultado del instalador del sistema y aviso "BlueTalkie actualizado" tras la actualización. */
public class UpdateReceiver extends BroadcastReceiver {
    private static final String CH = "updates";

    @Override
    @SuppressWarnings("deprecation")
    public void onReceive(Context c, Intent i) {
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(i.getAction())) { notifyUpdated(c); return; }
        int st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE);
        if (st == PackageInstaller.STATUS_PENDING_USER_ACTION) {
            Intent confirm = Build.VERSION.SDK_INT >= 34 ? i.getParcelableExtra(Intent.EXTRA_INTENT, Intent.class)
                                                         : (Intent) i.getParcelableExtra(Intent.EXTRA_INTENT);
            if (confirm != null) Updater.get(c).confirm(confirm);
            else Updater.get(c).installResult(PackageInstaller.STATUS_FAILURE, "sin pantalla de confirmación");
            return;
        }
        Updater.get(c).installResult(st, i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE));
    }

    private static void notifyUpdated(Context c) {
        try {
            NotificationManager nm = (NotificationManager) c.getSystemService(Context.NOTIFICATION_SERVICE);
            nm.createNotificationChannel(new NotificationChannel(CH, "Actualizaciones", NotificationManager.IMPORTANCE_DEFAULT));
            String v = c.getPackageManager().getPackageInfo(c.getPackageName(), 0).versionName;
            PendingIntent open = PendingIntent.getActivity(c, 0, new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
            nm.notify(7, new Notification.Builder(c, CH).setSmallIcon(R.drawable.ic_stat_radio)
                    .setContentTitle("BlueTalkie actualizado a " + v).setContentText("Toca para encender el walkie")
                    .setContentIntent(open).setAutoCancel(true).build());
        } catch (Throwable ignored) {}
    }
}
