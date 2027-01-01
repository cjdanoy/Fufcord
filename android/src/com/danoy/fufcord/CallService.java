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
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.hardware.display.DisplayManager;
import android.hardware.display.VirtualDisplay;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioPlaybackCaptureConfiguration;
import android.media.AudioRecord;
import android.media.Image;
import android.media.ImageReader;
import android.media.projection.MediaProjection;
import android.media.projection.MediaProjectionManager;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.WindowManager;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;

/**
 * Runs while you're in a lobby. Android only lets an app keep using the mic and
 * playing audio in the background if it shows an ongoing notification, so this
 * is what keeps the call alive when the screen is off or you switch apps.
 */
public class CallService extends Service {
    private static final String CHANNEL = "call";
    static final String ACTION_SCREEN = "screen", ACTION_SCREEN_STOP = "screenStop";
    static final int MAX_SIDE = 1600, FRAME_GAP_MS = 75;
    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;

    // ---- screen sharing: the newest picture of the screen, as a JPEG, for the page to pick up ----
    private static final Object FRAME_LOCK = new Object();
    private static byte[] frame;
    private static long frameSeq = 0, servedSeq = 0;
    static volatile boolean projecting = false;
    private MediaProjection projection;
    private VirtualDisplay vdisplay;
    private ImageReader reader;
    private HandlerThread capThread;
    private Handler capHandler;
    private Bitmap bmp;
    private ByteBuffer pad;
    private long lastFrameAt = 0;
    private int capW = 0, capH = 0;

    /** Waits for a picture newer than the last one handed out. After the wait it repeats the newest one, so a still screen keeps flowing. */
    static byte[] nextFrame(long waitMs) {
        synchronized (FRAME_LOCK) {
            long until = SystemClock.elapsedRealtime() + waitMs;
            while (projecting && frameSeq == servedSeq) {
                long left = until - SystemClock.elapsedRealtime();
                if (left <= 0) break;
                try { FRAME_LOCK.wait(left); } catch (InterruptedException e) { break; }
            }
            if (!projecting) return null;
            servedSeq = frameSeq;
            return frame;
        }
    }

    // ---- the phone's own sound (music, games, videos) while sharing; Fufcord's call audio is left out ----
    static final int AUDIO_RATE = 48000, AUDIO_CAP = AUDIO_RATE * 4 * 2;       // at most two seconds waiting to be picked up
    private static final Object AUDIO_LOCK = new Object();
    private static final byte[] ring = new byte[AUDIO_CAP];
    private static int ringLen = 0;
    static volatile boolean audioOn = false;
    private AudioRecord rec;
    private Thread audioThread;

    /** The sound captured since the last call (16-bit stereo), waiting briefly for some to arrive. */
    static byte[] nextAudio(long waitMs) {
        synchronized (AUDIO_LOCK) {
            long until = SystemClock.elapsedRealtime() + waitMs;
            while (audioOn && ringLen < 3840) {
                long left = until - SystemClock.elapsedRealtime();
                if (left <= 0) break;
                try { AUDIO_LOCK.wait(left); } catch (InterruptedException e) { break; }
            }
            if (!audioOn || ringLen == 0) return null;
            byte[] out = new byte[ringLen & ~3];
            System.arraycopy(ring, 0, out, 0, out.length);
            ringLen = 0;
            return out;
        }
    }

    private void startAudio() {
        if (Build.VERSION.SDK_INT < 29 || projection == null) return;
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return;
        try {
            AudioPlaybackCaptureConfiguration cfg = new AudioPlaybackCaptureConfiguration.Builder(projection)
                    .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                    .addMatchingUsage(AudioAttributes.USAGE_GAME)
                    .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                    .excludeUid(getApplicationInfo().uid)            // never send the call's own voices back out
                    .build();
            AudioFormat fmt = new AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(AUDIO_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO).build();
            int min = AudioRecord.getMinBufferSize(AUDIO_RATE, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
            final AudioRecord r = new AudioRecord.Builder().setAudioFormat(fmt).setBufferSizeInBytes(Math.max(min, 3840 * 8))
                    .setAudioPlaybackCaptureConfig(cfg).build();
            r.startRecording();
            if (r.getRecordingState() != AudioRecord.RECORDSTATE_RECORDING) { r.release(); return; }
            rec = r;
            synchronized (AUDIO_LOCK) { ringLen = 0; audioOn = true; }
            audioThread = new Thread(new Runnable() { @Override public void run() {
                byte[] buf = new byte[3840];                      // 20 ms
                while (audioOn) {
                    int n;
                    try { n = r.read(buf, 0, buf.length); } catch (Throwable t) { break; }
                    if (n <= 0) { if (n < 0) break; continue; }
                    synchronized (AUDIO_LOCK) {
                        if (ringLen + n > AUDIO_CAP) ringLen = 0;   // nobody is picking it up: start over rather than send stale sound
                        System.arraycopy(buf, 0, ring, ringLen, n);
                        ringLen += n;
                        AUDIO_LOCK.notifyAll();
                    }
                }
            } }, "fufaudio");
            audioThread.start();
        } catch (Throwable t) {
            stopAudio();
        }
    }

    private void stopAudio() {
        synchronized (AUDIO_LOCK) { audioOn = false; ringLen = 0; AUDIO_LOCK.notifyAll(); }
        AudioRecord r = rec;
        rec = null;
        try { if (r != null) { r.stop(); } } catch (Exception e) { /* fine */ }
        try { if (r != null) r.release(); } catch (Exception e) { /* fine */ }
        audioThread = null;
    }

    private int[] captureSize() {
        DisplayMetrics dm = new DisplayMetrics();
        ((WindowManager) getSystemService(Context.WINDOW_SERVICE)).getDefaultDisplay().getRealMetrics(dm);
        float k = Math.min(1f, MAX_SIDE / (float) Math.max(dm.widthPixels, dm.heightPixels));
        int w = Math.max(2, Math.round(dm.widthPixels * k)) & ~1, h = Math.max(2, Math.round(dm.heightPixels * k)) & ~1;
        return new int[]{w, h, dm.densityDpi};
    }

    private final ImageReader.OnImageAvailableListener onImage = new ImageReader.OnImageAvailableListener() {
        @Override
        public void onImageAvailable(ImageReader r) {
            Image img = null;
            try {
                img = r.acquireLatestImage();
                if (img == null) return;
                long now = SystemClock.elapsedRealtime();
                if (now - lastFrameAt < FRAME_GAP_MS) return;
                Image.Plane pl = img.getPlanes()[0];
                int w = img.getWidth(), h = img.getHeight(), bw = pl.getRowStride() / pl.getPixelStride();
                if (bmp == null || bmp.getWidth() != bw || bmp.getHeight() != h) bmp = Bitmap.createBitmap(bw, h, Bitmap.Config.ARGB_8888);
                ByteBuffer buf = pl.getBuffer();
                int need = bw * 4 * h;
                if (buf.remaining() < need) {                    // the last row can come without its padding
                    if (pad == null || pad.capacity() != need) pad = ByteBuffer.allocate(need);
                    pad.clear(); pad.put(buf); pad.position(0); pad.limit(need);
                    bmp.copyPixelsFromBuffer(pad);
                } else bmp.copyPixelsFromBuffer(buf);
                Bitmap out = bw == w ? bmp : Bitmap.createBitmap(bmp, 0, 0, w, h);
                ByteArrayOutputStream bo = new ByteArrayOutputStream(256 * 1024);
                out.compress(Bitmap.CompressFormat.JPEG, 75, bo);
                if (out != bmp) out.recycle();
                synchronized (FRAME_LOCK) { frame = bo.toByteArray(); frameSeq++; FRAME_LOCK.notifyAll(); }
                lastFrameAt = now;
            } catch (Throwable t) {
                /* skip this picture */
            } finally {
                if (img != null) { try { img.close(); } catch (Exception e) { /* fine */ } }
            }
        }
    };

    private boolean startProjection(int code, Intent data) {
        stopProjection(false);
        try {
            MediaProjectionManager mpm = (MediaProjectionManager) getSystemService(Context.MEDIA_PROJECTION_SERVICE);
            projection = mpm.getMediaProjection(code, data);
            if (projection == null) return false;
            capThread = new HandlerThread("fufscreen");
            capThread.start();
            capHandler = new Handler(capThread.getLooper());
            projection.registerCallback(new MediaProjection.Callback() {
                @Override public void onStop() { stopProjection(true); restoreForeground(); }       // stopped from Android's own controls
            }, capHandler);
            int[] s = captureSize();
            capW = s[0]; capH = s[1];
            reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2);
            reader.setOnImageAvailableListener(onImage, capHandler);
            synchronized (FRAME_LOCK) { frame = null; frameSeq = 0; servedSeq = 0; projecting = true; }
            vdisplay = projection.createVirtualDisplay("fufcord", capW, capH, s[2], DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader.getSurface(), null, capHandler);
            startAudio();
            MainActivity.screenState("on", capW, capH, audioOn ? AUDIO_RATE : 0);
            return true;
        } catch (Throwable t) {
            stopProjection(false);
            return false;
        }
    }

    private void stopProjection(boolean tellPage) {
        stopAudio();
        boolean was;
        synchronized (FRAME_LOCK) { was = projecting; projecting = false; frame = null; FRAME_LOCK.notifyAll(); }
        try { if (vdisplay != null) vdisplay.release(); } catch (Exception e) { /* fine */ }
        vdisplay = null;
        try { if (reader != null) reader.close(); } catch (Exception e) { /* fine */ }
        reader = null;
        MediaProjection p = projection;
        projection = null;
        try { if (p != null) p.stop(); } catch (Exception e) { /* fine */ }
        try { if (capThread != null) capThread.quitSafely(); } catch (Exception e) { /* fine */ }
        capThread = null; capHandler = null;
        if (was && tellPage) MainActivity.screenState("off", 0, 0, 0);
    }

    @Override
    public void onConfigurationChanged(Configuration c) {       // the phone was turned: follow the new shape
        super.onConfigurationChanged(c);
        final Handler h = capHandler;
        if (!projecting || h == null) return;
        h.post(new Runnable() { @Override public void run() {
            try {
                if (vdisplay == null) return;
                int[] s = captureSize();
                if (s[0] == capW && s[1] == capH) return;
                ImageReader old = reader;
                capW = s[0]; capH = s[1];
                reader = ImageReader.newInstance(capW, capH, PixelFormat.RGBA_8888, 2);
                reader.setOnImageAvailableListener(onImage, h);
                vdisplay.resize(capW, capH, s[2]);
                vdisplay.setSurface(reader.getSurface());
                if (old != null) old.close();
            } catch (Throwable t) { /* keep the old shape */ }
        } });
    }

    private Notification note;

    /** Back to an ordinary call notification once sharing ends. */
    private void restoreForeground() {
        try {
            if (note == null) return;
            boolean mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
            if (Build.VERSION.SDK_INT >= 30) startForeground(1, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK | (mic ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE : 0));
        } catch (Exception e) { /* fine */ }
    }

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
        note = n;
        String action = intent == null ? null : intent.getAction();
        if (ACTION_SCREEN_STOP.equals(action)) { stopProjection(false); restoreForeground(); return START_NOT_STICKY; }
        boolean screen = ACTION_SCREEN.equals(action);
        int shareType = (screen || projecting) && Build.VERSION.SDK_INT >= 29 ? ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION : 0;

        boolean mic = checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED;
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                int type = ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK;
                if (mic) type |= ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE;
                startForeground(1, n, type | shareType);
            } else {
                startForeground(1, n);
            }
        } catch (Exception first) {
            try {                                   // mic type refused: at least keep the audio playing
                if (Build.VERSION.SDK_INT >= 29) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK | shareType);
                else startForeground(1, n);
            } catch (Exception second) {
                if (screen) MainActivity.screenState("denied", 0, 0, 0);
                stopSelf(); return START_NOT_STICKY;
            }
        }
        if (screen) {
            Intent data = intent.getParcelableExtra("data");
            if (data == null || !startProjection(intent.getIntExtra("code", 0), data)) MainActivity.screenState("denied", 0, 0, 0);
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
        stopProjection(true);
        try { if (wake != null && wake.isHeld()) wake.release(); } catch (Exception e) { /* fine */ }
        try { if (wifi != null && wifi.isHeld()) wifi.release(); } catch (Exception e) { /* fine */ }
        super.onDestroy();
    }
}
