package com.muyu.wfdsink;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.Build;
import android.os.IBinder;

/**
 * Lightweight Foreground Service active only while Miracast Receiver stays discoverable
 * in background or during an active Cast session.
 */
public final class WfdSinkService extends Service {
    private static final String CHANNEL_ID = "muyu_wfd_sink_status";
    private static final int NOTIF_ID = 49236;

    public static final String ACTION_START = "com.muyu.wfdsink.START";
    public static final String ACTION_STOP = "com.muyu.wfdsink.STOP";
    public static final String EXTRA_TEXT = "text";

    public static void update(Context ctx, boolean active, String text) {
        Intent i = new Intent(ctx, WfdSinkService.class);
        i.setAction(active ? ACTION_START : ACTION_STOP);
        i.putExtra(EXTRA_TEXT, text != null ? text : "Discoverable for Miracast");
        try {
            if (active) {
                ctx.startForegroundService(i);
            } else {
                ctx.stopService(i);
            }
        } catch (Throwable ignored) {}
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && ACTION_STOP.equals(intent.getAction())) {
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return START_NOT_STICKY;
        }
        String text = intent != null ? intent.getStringExtra(EXTRA_TEXT) : "Discoverable for Miracast";
        if (text == null) text = "Discoverable for Miracast";

        NotificationManager nm = (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
        if (nm != null) {
            NotificationChannel ch = new NotificationChannel(CHANNEL_ID, "Wireless Display Receiver", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            nm.createNotificationChannel(ch);
        }

        Intent openIntent = new Intent(this, MainActivity.class);
        openIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pi = PendingIntent.getActivity(this, 0, openIntent,
            PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification notif = new Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("Wireless Display Receiver")
            .setContentText(text)
            .setSmallIcon(R.drawable.ic_cast_connected)
            .setOngoing(true)
            .setContentIntent(pi)
            .build();

        try {
            if (Build.VERSION.SDK_INT >= 29) {
                Service.class.getMethod("startForeground", int.class, Notification.class, int.class)
                    .invoke(this, NOTIF_ID, notif, 2 /* FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK */);
            } else {
                startForeground(NOTIF_ID, notif);
            }
        } catch (Throwable t) {
            startForeground(NOTIF_ID, notif);
        }
        return START_NOT_STICKY;
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }
}
