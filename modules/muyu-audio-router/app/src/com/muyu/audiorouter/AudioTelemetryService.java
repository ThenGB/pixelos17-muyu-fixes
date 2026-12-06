package com.muyu.audiorouter;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.Icon;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Playing-only live status-bar sample rate, codec & Bit-Perfect notification service.
 * Launched exclusively by MuyuAudioRouterd when audio is actively playing, and stops
 * itself cleanly (zero lingering idle notification) as soon as playback stops.
 */
public final class AudioTelemetryService extends Service {
    private static final String DAEMON_URL = "http://127.0.0.1:47621/telemetry";
    private static final String CH_LIVE = "muyu_audio_live_rate_v2";
    private static final int NOTIF_ID_LIVE = 4702;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mPollExec = Executors.newSingleThreadExecutor();
    private final AtomicBoolean mPolling = new AtomicBoolean(false);
    private NotificationManager mNm;
    private volatile boolean mRunning = false;
    private String mLastLiveSig = "";
    private int mIdleTicks = 0;

    private final Runnable mPollTask = new Runnable() {
        @Override
        public void run() {
            if (!mRunning) return;
            if (mPolling.compareAndSet(false, true)) {
                mPollExec.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            pollOnce();
                        } finally {
                            mPolling.set(false);
                        }
                    }
                });
            }
            mHandler.postDelayed(this, 1200);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        mNm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        ensureChannel();
        mRunning = true;
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "STOP".equals(intent.getAction())) {
            stopAndDismiss();
            return START_NOT_STICKY;
        }
        mIdleTicks = 0;
        int sr = intent != null ? intent.getIntExtra("sr", 48000) : 48000;
        int trackSr = intent != null ? intent.getIntExtra("trackSr", 0) : 0;
        int bits = intent != null ? intent.getIntExtra("bits", 24) : 24;
        String srcLabel = intent != null ? intent.getStringExtra("srcLabel") : "";
        String dev = intent != null ? intent.getStringExtra("dev") : "Audio Output";
        String codec = intent != null ? intent.getStringExtra("codec") : "PCM";
        String pipeline = intent != null ? intent.getStringExtra("pipeline") : "Audio";
        boolean bpAct = intent != null && intent.getBooleanExtra("bpAct", false);
        String bpStatus = intent != null ? intent.getStringExtra("bpStatus") : (bpAct ? "ON" : "OFF");
        String activeFx = intent != null ? intent.getStringExtra("activeEffect") : "";
        int latMs = intent != null ? intent.getIntExtra("latMs", 0) : 0;
        boolean gameMode = intent != null && intent.getBooleanExtra("gameMode", false);

        if (dev == null || dev.isEmpty()) dev = "Audio Output";
        if (codec == null || codec.isEmpty()) codec = "PCM";
        if (pipeline == null || pipeline.isEmpty()) pipeline = "Audio";
        if (bpStatus == null || bpStatus.isEmpty()) bpStatus = bpAct ? "ON" : "OFF";
        if (activeFx == null) activeFx = "";

        Notification initial = buildLiveNotification(sr, trackSr, srcLabel, bits, dev, codec,
                pipeline, bpAct, bpStatus, activeFx, latMs, gameMode);
        startForeground(NOTIF_ID_LIVE, initial);
        mLastLiveSig = sr + "|" + trackSr + "|" + (srcLabel != null ? srcLabel : "") + "|" + bits
                + "|" + dev + "|" + codec + "|" + bpStatus + "|" + activeFx + "|" + latMs + "|" + gameMode;

        mHandler.removeCallbacks(mPollTask);
        mHandler.postDelayed(mPollTask, 450);
        return START_NOT_STICKY;
    }

    private void stopAndDismiss() {
        mRunning = false;
        mHandler.removeCallbacks(mPollTask);
        mLastLiveSig = "";
        try { stopForeground(true); } catch (Throwable ignored) {}
        if (mNm != null) {
            try { mNm.cancel(NOTIF_ID_LIVE); } catch (Throwable ignored) {}
        }
        stopSelf();
    }

    @Override
    public void onDestroy() {
        mRunning = false;
        mHandler.removeCallbacks(mPollTask);
        if (mNm != null) {
            try { mNm.cancel(NOTIF_ID_LIVE); } catch (Throwable ignored) {}
        }
        try { mPollExec.shutdownNow(); } catch (Throwable ignored) {}
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void ensureChannel() {
        if (mNm == null) return;
        // Remove obsolete idle / legacy channels so shade stays 100% clean when idle
        try { mNm.deleteNotificationChannel("muyu_audio_idle"); } catch (Throwable ignored) {}
        try { mNm.deleteNotificationChannel("muyu_audio_live_rate"); } catch (Throwable ignored) {}

        NotificationChannel live = new NotificationChannel(
                CH_LIVE, "Live Sample Rate, Codec & Bit-Perfect", NotificationManager.IMPORTANCE_DEFAULT);
        live.setDescription("Shows live sample rate icon, active codec & Bit-Perfect status only while playing");
        live.setShowBadge(false);
        live.setSound(null, null);
        live.enableVibration(false);
        live.enableLights(false);
        mNm.createNotificationChannel(live);
    }

    private void pollOnce() {
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(DAEMON_URL).openConnection();
            conn.setConnectTimeout(1200);
            conn.setReadTimeout(1500);
            InputStream is = conn.getInputStream();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            is.close();
            JSONObject json = new JSONObject(new String(baos.toByteArray(), StandardCharsets.UTF_8));
            if (!json.optBoolean("ok", false)) return;

            JSONObject tel = json.optJSONObject("telemetry");
            if (tel == null) return;

            boolean enabled = tel.optBoolean("statusBarRateNotif", true);
            boolean playing = tel.optBoolean("isPlaying", false);
            if (!enabled) {
                mHandler.post(new Runnable() {
                    @Override public void run() { stopAndDismiss(); }
                });
                return;
            }
            if (!playing) {
                mIdleTicks++;
                // ~2.25s grace period so quick song changes don't flicker, then disappear completely!
                if (mIdleTicks >= 3) {
                    mHandler.post(new Runnable() {
                        @Override public void run() { stopAndDismiss(); }
                    });
                }
                return;
            }
            mIdleTicks = 0;

            final int sr = tel.optInt("sampleRateHz", 48000);
            final int trackSr = tel.optInt("trackSampleRateHz", 0);
            final String srcLabel = tel.optString("sourceAppLabel", "");
            final int bits = tel.optInt("bitDepth", 24);
            final String dev = tel.optString("activeDeviceName", "Output");
            final String codec = tel.optString("codecName", "PCM");
            final String pipeline = tel.optString("pipelineMode", "Mixer");
            final boolean bpAct = tel.optBoolean("bitPerfectActive", false);
            final String bpStatus = tel.optString("bitPerfectStatus", bpAct ? "ON" : "OFF");
            final String activeFx = tel.optString("activeEffect", "");
            final int latMs = tel.optInt("latencyMs", 0);
            final boolean gameMode = tel.optBoolean("gameModeEngaged", false);

            final String sig = sr + "|" + trackSr + "|" + srcLabel + "|" + bits + "|" + dev
                    + "|" + codec + "|" + bpStatus + "|" + activeFx + "|" + latMs + "|" + gameMode;
            if (sig.equals(mLastLiveSig)) return;
            mLastLiveSig = sig;

            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    if (!mRunning || mNm == null) return;
                    mNm.notify(NOTIF_ID_LIVE, buildLiveNotification(sr, trackSr, srcLabel, bits,
                            dev, codec, pipeline, bpAct, bpStatus, activeFx, latMs, gameMode));
                }
            });
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private Notification buildLiveNotification(int sr, int trackSr, String srcLabel, int bits, String dev,
                                               String codec, String pipeline, boolean bpAct, String bpStatus,
                                               String activeFx, int latMs, boolean gameMode) {
        String badgeText;
        if (sr == 44100) badgeText = "44.1";
        else if (sr == 88200) badgeText = "88.2";
        else if (sr == 176400) badgeText = "176";
        else if (sr >= 1000) badgeText = String.valueOf(sr / 1000);
        else badgeText = "Hz";

        String srFull = (sr % 1000 == 0) ? (sr / 1000) + " kHz"
                : String.format(Locale.US, "%.1f kHz", sr / 1000.0);
        String srcPart = (srcLabel != null && !srcLabel.isEmpty()) ? (" • " + srcLabel) : "";
        String title = srFull + " • " + bits + "-bit • " + codec + srcPart;
        String chainPart = (trackSr > 0 && trackSr != sr)
                ? ("Source " + ((trackSr % 1000 == 0) ? (trackSr / 1000) + "k"
                : String.format(Locale.US, "%.1fk", trackSr / 1000.0)) + " → " + srFull + " • ")
                : "";
        String fxPart = (activeFx != null && !activeFx.isEmpty()) ? (" • ✦ " + activeFx) : "";
        String text = dev + " • " + chainPart + bpStatus
                + " • " + pipeline
                + fxPart
                + (latMs > 0 ? (" • ~" + latMs + "ms") : "")
                + (gameMode ? " • Game LL" : "");

        PendingIntent pi = PendingIntent.getActivity(this, 1,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        return new Notification.Builder(this, CH_LIVE)
                .setSmallIcon(Icon.createWithBitmap(renderBadgeBitmap(badgeText, bpAct)))
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(pi)
                .build();
    }

    private static Bitmap renderBadgeBitmap(String text, boolean bitPerfect) {
        int size = 72;
        Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(bmp);
        Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
        p.setColor(Color.WHITE);
        p.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
        p.setTextAlign(Paint.Align.CENTER);
        float ts = text.length() >= 4 ? 32f : (text.length() == 3 ? 36f : 44f);
        p.setTextSize(ts);
        Paint.FontMetrics fm = p.getFontMetrics();
        float cy = (bitPerfect ? 28f : 36f) - (fm.ascent + fm.descent) / 2f;
        c.drawText(text, size / 2f, cy, p);
        p.setTextSize(18f);
        c.drawText(bitPerfect ? "BP" : "kHz", size / 2f, 64f, p);
        return bmp;
    }
}
