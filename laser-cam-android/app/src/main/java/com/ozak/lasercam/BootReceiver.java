package com.ozak.lasercam;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.provider.Settings;

/**
 * Brings the photo screen back after a restart of the phone or an app update.
 * Android sends BOOT_COMPLETED only after the first unlock, so the phone's PIN is still needed once after a restart.
 * Opening a screen from the background needs "Appear on top"; without it a notification asks for a tap instead.
 */
public final class BootReceiver extends BroadcastReceiver {
    static final int NOTE = 1;

    @Override public void onReceive(Context c, Intent i) {
        String a = i.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) return;
        Intent open = new Intent(c, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        if (Settings.canDrawOverlays(c)) { c.startActivity(open); return; }
        NotificationManager nm = c.getSystemService(NotificationManager.class);
        nm.createNotificationChannel(new NotificationChannel("open", "Open the photo app", NotificationManager.IMPORTANCE_HIGH));
        nm.notify(NOTE, new Notification.Builder(c, "open").setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Laser photo app is not running").setContentText("Tap to open it, so the laser PC can take photos.")
            .setContentIntent(PendingIntent.getActivity(c, 0, open, PendingIntent.FLAG_IMMUTABLE)).setAutoCancel(true).build());
    }
}
