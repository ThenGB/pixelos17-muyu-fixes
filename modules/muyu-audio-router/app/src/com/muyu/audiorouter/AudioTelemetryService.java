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

/**
 * Background audio telemetry & status-bar sample rate + codec + Bit-Perfect indicator service.
 * Uses a silent IMPORTANCE_DEFAULT channel (no sound, no vibration) so Android 15-17
 * renders the live sample-rate icon right in the status bar while audio is playing,
 * plus rich codec + Bit-Perfect ON/OFF details in the notification shade.
 */
public final class AudioTelemetryService extends Service {
    private static final String DAEMON_URL = "http://127.0.0.1:47621/mixer";
    private static final String CH_IDLE = "muyu_audio_idle";
    private static final String CH_LIVE = "muyu_audio_live_rate_v2";
    private static final int NOTIF_ID_FG = 4701;
    private static final int NOTIF_ID_LIVE = 4702;

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private NotificationManager mNm;
    private volatile boolean mRunning = false;
    private String mLastLiveSig = "";

    private final Runnable mPollTask = new Runnable() {
        @Override
        public void run() {
            if (!mRunning) return;
            new Thread(new Runnable() {
                @Override
                public void run() {
                    pollOnce();
                }
            }).start();
            mHandler.postDelayed(this, 1800);
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        mNm = (NotificationManager) getSystemService(Context.NOTIFICATION_SERVICE);
        ensureChannels();
        startForeground(NOTIF_ID_FG, buildIdleNotification());
        mRunning = true;
        mHandler.post(mPollTask);
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && "STOP".equals(intent.getAction())) {
            mRunning = false;
            mHandler.removeCallbacks(mPollTask);
            if (mNm != null) mNm.cancel(NOTIF_ID_LIVE);
            stopForeground(true);
            stopSelf();
            return START_NOT_STICKY;
        }
        return START_STICKY;
    }

    @Override
    public void onDestroy() {
        mRunning = false;
        mHandler.removeCallbacks(mPollTask);
        if (mNm != null) mNm.cancel(NOTIF_ID_LIVE);
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) {
        return null;
    }

    private void ensureChannels() {
        if (mNm == null) return;
        // Remove legacy LOW-importance channel that hid status bar icons on Android 17
        try { mNm.deleteNotificationChannel("muyu_audio_live_rate"); } catch (Throwable ignored) {}

        NotificationChannel idle = new NotificationChannel(
                CH_IDLE, "Audio Telemetry Background", NotificationManager.IMPORTANCE_MIN);
        idle.setDescription("Silent background monitor for live audio telemetry");
        idle.setShowBadge(false);
        idle.setSound(null, null);
        idle.enableVibration(false);
        mNm.createNotificationChannel(idle);

        // IMPORTANCE_DEFAULT + silent (no sound, no vibration) = REAL status bar icon on Android 15-17!
        NotificationChannel live = new NotificationChannel(
                CH_LIVE, "Live Sample Rate, Codec & Bit-Perfect", NotificationManager.IMPORTANCE_DEFAULT);
        live.setDescription("Shows live sample rate icon, active codec & Bit-Perfect ON/OFF in status bar");
        live.setShowBadge(false);
        live.setSound(null, null);
        live.enableVibration(false);
        live.enableLights(false);
        mNm.createNotificationChannel(live);
    }

    private Notification buildIdleNotification() {
        PendingIntent pi = PendingIntent.getActivity(this, 0,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        return new Notification.Builder(this, CH_IDLE)
                .setSmallIcon(Icon.createWithBitmap(renderBadgeBitmap("Hz", false)))
                .setContentTitle("Audio Router Monitor")
                .setContentText("Waiting for active audio playback...")
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setContentIntent(pi)
                .build();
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
            if (!enabled) {
                mHandler.post(new Runnable() {
                    @Override public void run() {
                        if (mNm != null) mNm.cancel(NOTIF_ID_LIVE);
                        mLastLiveSig = "";
                    }
                });
                return;
            }

            boolean playing = tel.optBoolean("isPlaying", false);
            if (!playing) {
                if (!mLastLiveSig.isEmpty()) {
                    mLastLiveSig = "";
                    mHandler.post(new Runnable() {
                        @Override public void run() {
                            if (mNm != null) mNm.cancel(NOTIF_ID_LIVE);
                        }
                    });
                }
                return;
            }

            final int sr = tel.optInt("sampleRateHz", 48000);
            final int trackSr = tel.optInt("trackSampleRateHz", 0);
            final String srcLabel = tel.optString("sourceAppLabel", "");
            final int bits = tel.optInt("bitDepth", 24);
            final String dev = tel.optString("activeDeviceName", "Output");
            final String codec = tel.optString("codecName", "PCM");
            final String pipeline = tel.optString("pipelineMode", "Mixer");
            final boolean bpAct = tel.optBoolean("bitPerfectActive", false);
            final String bpStatus = tel.optString("bitPerfectStatus", bpAct ? "ON" : "OFF");
            final int latMs = tel.optInt("latencyMs", 0);
            final boolean gameMode = tel.optBoolean("gameModeEngaged", false);

            final String sig = sr + "|" + trackSr + "|" + srcLabel + "|" + bits + "|" + dev + "|" + codec + "|" + bpStatus + "|" + latMs + "|" + gameMode;
            if (sig.equals(mLastLiveSig)) return;
            mLastLiveSig = sig;

            mHandler.post(new Runnable() {
                @Override
                public void run() {
                    postLiveSampleRateNotification(sr, trackSr, srcLabel, bits, dev, codec, pipeline, bpAct, bpStatus, latMs, gameMode);
                }
            });
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private void postLiveSampleRateNotification(int sr, int trackSr, String srcLabel, int bits, String dev, String codec,
                                                String pipeline, boolean bpAct, String bpStatus,
                                                int latMs, boolean gameMode) {
        if (mNm == null) return;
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
                ? ("Source " + ((trackSr % 1000 == 0) ? (trackSr / 1000) + "k" : String.format(Locale.US, "%.1fk", trackSr / 1000.0)) + " → " + srFull + " • ")
                : "";
        String text = dev + " • " + chainPart + "Bit-Perfect: " + bpStatus
                + " • " + pipeline
                + (latMs > 0 ? (" • ~" + latMs + "ms") : "")
                + (gameMode ? " • Game LL" : "");

        PendingIntent pi = PendingIntent.getActivity(this, 1,
                new Intent(this, MainActivity.class),
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        Notification n = new Notification.Builder(this, CH_LIVE)
                .setSmallIcon(Icon.createWithBitmap(renderBadgeBitmap(badgeText, bpAct)))
                .setContentTitle(title)
                .setContentText(text)
                .setStyle(new Notification.BigTextStyle().bigText(text))
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setShowWhen(false)
                .setContentIntent(pi)
                .build();
        mNm.notify(NOTIF_ID_LIVE, n);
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
