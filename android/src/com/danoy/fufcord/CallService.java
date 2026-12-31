package com.danoy.fufcord;

import android.Manifest;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

/**
 * Runs while you're in a lobby. Android only lets an app keep using the mic and
 * playing audio in the background if it shows an ongoing notification, so this
 * is what keeps the call alive when the screen is off or you switch apps.
 */
public class CallService extends Service {
    private static final String CHANNEL = "call";
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;

    @Override
    public IBinder onBind(Intent i) { return null; }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        NotificationManager nm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        nm.createNotificationChannel(new NotificationChannel(CHANNEL, "In a lobby", NotificationManager.IMPORTANCE_LOW));

        Intent open = new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent tap = PendingIntent.getActivity(this, 0, open, PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification n = new Notification.Builder(this, CHANNEL)
                .setContentTitle("Fufcord")
                .setContentText("You're in a lobby. Tap to come back.")
                .setSmallIcon(android.R.drawable.stat_sys_phone_call)
                .setContentIntent(tap)
                .setOngoing(true)
                .build();

        boolean mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
                if (mic) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                startForeground(1, n, type);
            } else {
                startForeground(1, n);
            }
        } catch (Exception first) {
            try {                                   // mic type refused: at least keep the audio playing
                if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK);
                else startForeground(1, n);
            } catch (Exception second) { stopSelf(); return START_NOT_STICKY; }
        }

        try {
            if (wake == null) {
                wake = ((PowerManager) getSystemService(Context.POWER_SERVICE)).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "fufcord:call");
                wake.setReferenceCounted(false);
            }
            wake.acquire(8 * 60 * 60 * 1000L);       // 8 hours at most, in case leaving never gets reported
            if (wifi == null) {
                wifi = ((WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE))
                        .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "fufcord:call");
                wifi.setReferenceCounted(false);
            }
            wifi.acquire();
        } catch (Exception e) { /* locks are a nicety */ }
        return START_NOT_STICKY;
    }

    @Override
    public void onTaskRemoved(Intent rootIntent) {  // swiped away from recents: hang up
        stopSelf();
        super.onTaskRemoved(rootIntent);
    }

    @Override
    public void onDestroy() {
        try { if (wake != null && wake.isHeld()) wake.release(); } catch (Exception e) { /* fine */ }
        try { if (wifi != null && wifi.isHeld()) wifi.release(); } catch (Exception e) { /* fine */ }
        super.onDestroy();
    }
}
