package com.muyu.sunshine.daemon;

import android.content.Context;
import android.hardware.display.VirtualDisplay;
import android.media.*;
import android.net.wifi.WifiManager;
import android.os.Bundle;
import android.os.Process;
import android.view.Surface;

import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * SM8635 (Snapdragon 8s Gen 3) Ultra-Low-Latency Zero-Copy Capture & Encode Pipeline:
 *  - Video: Android 17 DisplayManager.createVirtualDisplay(mirror=0) -> Surface -> c2.qti.hevc/avc.encoder
 *    with KEY_LOW_LATENCY=1, KEY_MAX_B_FRAMES=0, KEY_PRIORITY=0, KEY_OPERATING_RATE=fps,
 *    vendor.qti-ext-enc-low-latency.enable=1, zero-copy Direct ByteBuffer -> libmuyu_sunshine.so
 *  - Audio: Privileged AudioPolicy ROUTE_FLAG_LOOP_BACK(_RENDER) 48kHz Stereo PCM16 -> 5ms frames -> NEON Opus
 *  - Network/Display Optimizer: WIFI_MODE_FULL_LOW_LATENCY lock + optional physical display power off while streaming
 */
public final class CapturePipeline {
    public static final class StreamParams {
        public int width = 1920;
        public int height = 1080;
        public int fps = 60;
        public int bitrateKbps = 25000;
        public boolean useHevc = true;
        public boolean useHdr10 = false;
        public boolean muteLocalAudio = true;
        public boolean turnOffLocalScreen = false;
        public int packetSize = 1392;
        public int fecPercentage = 20;
        public int encFlags = 1;
        public int audioBitrate = 128000;
    }

    private final Context mCtx;
    private final NativeStreamEngine mNative;
    private final AtomicBoolean mRunning = new AtomicBoolean(false);

    private MediaCodec mVideoCodec;
    private Surface mInputSurface;
    private VirtualDisplay mVirtualDisplay;
    private Thread mVideoThread;

    private AudioRecord mAudioRecord;
    private Object mAudioPolicy;
    private Thread mAudioThread;

    private WifiManager.WifiLock mWifiLock;
    private boolean mTurnedOffScreen = false;

    private volatile byte[] mCachedCsd = null;
    private volatile ByteBuffer mStagingBuf = null;
    private volatile float mLastEncodeMs = 0f;
    private volatile float mLastFps = 0f;
    private volatile String mActiveCodecName = "";

    public CapturePipeline(Context ctx, NativeStreamEngine nativeEng) {
        mCtx = ctx;
        mNative = nativeEng;
    }

    public float getLastEncodeMs() { return mLastEncodeMs; }
    public float getLastFps() { return mLastFps; }
    public String getActiveCodecName() { return mActiveCodecName; }
    public boolean isRunning() { return mRunning.get(); }

    public synchronized boolean start(StreamParams p) {
        if (mRunning.get()) stop();
        mRunning.set(true);
        mCachedCsd = null;

        // SM8635 c2.qti.hevc/avc.encoder requires 2x2 alignment (keeps exact 1920x1080 without 1088 pad!)
        int w = Math.max(640, (p.width + 1) & ~1);
        int h = Math.max(480, (p.height + 1) & ~1);
        int fps = Math.max(30, Math.min(144, p.fps));
        int bitrateBps = Math.max(2_000_000, Math.min(100_000_000, p.bitrateKbps * 1000));

        acquireWifiLowLatencyLock();

        if (!startVideoEncoder(w, h, fps, bitrateBps, p.useHevc, p.useHdr10)) {
            stop();
            return false;
        }

        startAudioCapture(p.muteLocalAudio);

        if (p.turnOffLocalScreen) {
            setPhysicalDisplayPower(false);
            mTurnedOffScreen = true;
        }

        return true;
    }

    public void requestIdrNow() {
        MediaCodec c = mVideoCodec;
        if (c == null || !mRunning.get()) return;
        try {
            Bundle b = new Bundle();
            b.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            c.setParameters(b);
        } catch (Throwable ignored) {}
    }

    public synchronized void stop() {
        mRunning.set(false);

        if (mTurnedOffScreen) {
            setPhysicalDisplayPower(true);
            mTurnedOffScreen = false;
        }

        if (mVideoThread != null) {
            mVideoThread.interrupt();
            try { mVideoThread.join(400); } catch (InterruptedException ignored) {}
            mVideoThread = null;
        }
        if (mAudioThread != null) {
            mAudioThread.interrupt();
            try { mAudioThread.join(400); } catch (InterruptedException ignored) {}
            mAudioThread = null;
        }

        if (mVirtualDisplay != null) {
            try { mVirtualDisplay.release(); } catch (Throwable ignored) {}
            mVirtualDisplay = null;
        }
        if (mVideoCodec != null) {
            try { mVideoCodec.stop(); } catch (Throwable ignored) {}
            try { mVideoCodec.release(); } catch (Throwable ignored) {}
            mVideoCodec = null;
        }
        if (mInputSurface != null) {
            try { mInputSurface.release(); } catch (Throwable ignored) {}
            mInputSurface = null;
        }

        stopAudioCapture();
        releaseWifiLowLatencyLock();
        mLastFps = 0f;
        mLastEncodeMs = 0f;
    }

    // ==================== Hardware SM8635 Video Capture & Encode ====================

    private boolean startVideoEncoder(int w, int h, int fps, int bitrateBps, boolean useHevc, boolean useHdr10) {
        String mime = useHevc ? "video/hevc" : "video/avc";
        String[] candidates = useHevc
                ? (useHdr10
                    ? new String[]{"c2.qti.hevc.encoder.hdr", "c2.qti.hevc.encoder"}
                    : new String[]{"c2.qti.hevc.encoder"})
                : new String[]{"c2.qti.avc.encoder"};

        MediaCodec codec = null;
        for (String name : candidates) {
            try {
                codec = MediaCodec.createByCodecName(name);
                mActiveCodecName = name;
                break;
            } catch (Throwable ignored) {}
        }
        if (codec == null) {
            try {
                codec = MediaCodec.createEncoderByType(mime);
                mActiveCodecName = codec.getName();
            } catch (Throwable t) {
                System.err.println("[CapturePipeline] Failed to create encoder for " + mime + ": " + t);
                return false;
            }
        }

        try {
            MediaFormat fmt = MediaFormat.createVideoFormat(mime, w, h);
            fmt.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
            fmt.setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps);
            fmt.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
            fmt.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 60); // Long GOP + instant on-demand IDR!
            fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);          // Realtime
            fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, Math.max(fps, 120)); // Peak SM8635 VPU clocks!
            fmt.setInteger("low-latency", 1);                     // KEY_LOW_LATENCY (API 30+)
            fmt.setInteger("max-bframes", 0);                     // Zero B-frame reorder latency!
            fmt.setInteger("latency", 1);                         // 1-frame encoder queue depth
            fmt.setInteger("prepend-sps-pps-to-idr-frames", 1);   // Always prepend VPS/SPS/PPS to IDR!
            fmt.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_VBR);
            // Smooth static frame heartbeat (1 frame per vsync interval so Moonlight stays locked at target FPS)
            fmt.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, Math.max(6944L, 1_000_000L / fps));
            // Qualcomm SM8635 C2 hardware low-latency + ultra-crisp QP range hints
            fmt.setInteger("vendor.qti-ext-enc-low-latency.enable", 1);
            fmt.setInteger("vendor.qti-ext-enc-qp-range.qp-i-min", 14);
            fmt.setInteger("vendor.qti-ext-enc-qp-range.qp-i-max", 34);
            fmt.setInteger("vendor.qti-ext-enc-qp-range.qp-p-min", 16);
            fmt.setInteger("vendor.qti-ext-enc-qp-range.qp-p-max", 38);

            if (useHevc && useHdr10) {
                fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10);
                fmt.setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020);
                fmt.setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_ST2084);
                fmt.setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED);
            } else if (!useHevc) {
                fmt.setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh);
                fmt.setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel51);
            }

            try {
                codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            } catch (Throwable t) {
                // Retry without vendor key / profile if ROM rejects an optional hint
                MediaFormat fallback = MediaFormat.createVideoFormat(mime, w, h);
                fallback.setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface);
                fallback.setInteger(MediaFormat.KEY_BIT_RATE, bitrateBps);
                fallback.setInteger(MediaFormat.KEY_FRAME_RATE, fps);
                fallback.setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 60);
                fallback.setInteger(MediaFormat.KEY_PRIORITY, 0);
                fallback.setInteger("low-latency", 1);
                fallback.setInteger("max-bframes", 0);
                fallback.setInteger("prepend-sps-pps-to-idr-frames", 1);
                fallback.setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, Math.max(6944L, 1_000_000L / fps));
                codec.configure(fallback, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
            }

            Surface surface = codec.createInputSurface();
            VirtualDisplay vd = createMirrorVirtualDisplay("MuyuSunshine", w, h, 0, surface);
            if (vd == null) {
                System.err.println("[CapturePipeline] createMirrorVirtualDisplay returned null!");
                surface.release();
                codec.release();
                return false;
            }

            codec.start();
            mVideoCodec = codec;
            mInputSurface = surface;
            mVirtualDisplay = vd;

            mVideoThread = new Thread(this::videoDrainLoop, "MuyuSunshineVideo");
            mVideoThread.start();

            System.out.println("[CapturePipeline] Video started: " + mActiveCodecName + " " + w + "x" + h
                    + "@" + fps + "fps " + (bitrateBps / 1000) + "kbps HDR=" + useHdr10);
            return true;
        } catch (Throwable t) {
            System.err.println("[CapturePipeline] startVideoEncoder err: " + t);
            try { codec.release(); } catch (Throwable ignored) {}
            return false;
        }
    }

    private VirtualDisplay createMirrorVirtualDisplay(String name, int w, int h, int mirrorDisplayId, Surface surface) {
        try {
            // Android 14/15/16/17 privileged static mirror VirtualDisplay (exact scrcpy zero-copy path!)
            Method m = android.hardware.display.DisplayManager.class.getMethod(
                    "createVirtualDisplay", String.class, int.class, int.class, int.class, Surface.class);
            return (VirtualDisplay) m.invoke(null, name, w, h, mirrorDisplayId, surface);
        } catch (Throwable t) {
            System.err.println("[CapturePipeline] Static DisplayManager.createVirtualDisplay failed: " + t);
            return null;
        }
    }

    private void videoDrainLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long fpsWindowStart = System.nanoTime();
        long prevPtsUs = -1L;
        int fpsFrames = 0;

        while (mRunning.get()) {
            MediaCodec c = mVideoCodec;
            if (c == null) break;
            try {
                int outIdx = c.dequeueOutputBuffer(info, 10_000);
                if (outIdx >= 0) {
                    long nowNs = System.nanoTime();
                    ByteBuffer outBuf = c.getOutputBuffer(outIdx);
                    if (outBuf != null && info.size > 0) {
                        boolean isConfig = (info.flags & MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0;
                        boolean isKey = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                        if (isConfig) {
                            byte[] csd = new byte[info.size];
                            outBuf.position(info.offset);
                            outBuf.limit(info.offset + info.size);
                            outBuf.get(csd);
                            mCachedCsd = csd;
                        } else {
                            // Sunshine spec: report 0 for repeated static frames, else real HW encode latency
                            int latTenths = 0;
                            long ptsUs = info.presentationTimeUs;
                            if (ptsUs != prevPtsUs) {
                                prevPtsUs = ptsUs;
                                long monoUs = nowNs / 1000L;
                                long diffUs = monoUs - ptsUs;
                                if (diffUs > 300 && diffUs < 35_000) {
                                    latTenths = (int) ((diffUs + 50) / 100);
                                    mLastEncodeMs = diffUs / 1000f;
                                } else {
                                    latTenths = 35; // 3.5ms nominal SM8635 HW encode
                                    if (mLastEncodeMs <= 0f) mLastEncodeMs = 3.5f;
                                }
                            }

                            byte[] csd = isKey ? mCachedCsd : null;
                            if (csd != null && !startsWithCsd(outBuf, info.offset, info.size, csd)) {
                                int total = csd.length + info.size;
                                ByteBuffer stg = ensureStagingBuffer(total);
                                stg.clear();
                                stg.put(csd);
                                outBuf.position(info.offset);
                                outBuf.limit(info.offset + info.size);
                                stg.put(outBuf);
                                mNative.sendVideoFrame(stg, 0, total, true, latTenths);
                            } else if (outBuf.isDirect()) {
                                mNative.sendVideoFrame(outBuf, info.offset, info.size, isKey, latTenths);
                            } else {
                                ByteBuffer stg = ensureStagingBuffer(info.size);
                                stg.clear();
                                outBuf.position(info.offset);
                                outBuf.limit(info.offset + info.size);
                                stg.put(outBuf);
                                mNative.sendVideoFrame(stg, 0, info.size, isKey, latTenths);
                            }

                            fpsFrames++;
                            long dtNs = nowNs - fpsWindowStart;
                            if (dtNs >= 1_000_000_000L) {
                                mLastFps = (fpsFrames * 1_000_000_000f) / dtNs;
                                fpsFrames = 0;
                                fpsWindowStart = nowNs;
                            }
                        }
                    }
                    c.releaseOutputBuffer(outIdx, false);
                }
            } catch (Throwable t) {
                if (mRunning.get()) System.err.println("[CapturePipeline] videoDrainLoop err: " + t.getMessage());
                break;
            }
        }
    }

    private ByteBuffer ensureStagingBuffer(int cap) {
        ByteBuffer b = mStagingBuf;
        if (b == null || b.capacity() < cap) {
            b = ByteBuffer.allocateDirect(Math.max(cap, 512 * 1024));
            mStagingBuf = b;
        }
        return b;
    }

    private static boolean startsWithCsd(ByteBuffer buf, int off, int size, byte[] csd) {
        if (size < csd.length) return false;
        for (int i = 0; i < Math.min(csd.length, 8); i++) {
            if (buf.get(off + i) != csd[i]) return false;
        }
        return true;
    }

    // ==================== Privileged Internal Game Audio Capture ====================

    private void startAudioCapture(boolean muteLocal) {
        AudioRecord rec = createAudioPolicyLoopback(!muteLocal);
        if (rec == null) {
            // Fallback to REMOTE_SUBMIX (source=8)
            try {
                AudioFormat fmt = new AudioFormat.Builder()
                        .setSampleRate(48000)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                        .build();
                int minBuf = AudioRecord.getMinBufferSize(48000, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                rec = new AudioRecord.Builder()
                        .setAudioSource(8 /* REMOTE_SUBMIX */)
                        .setAudioFormat(fmt)
                        .setBufferSizeInBytes(Math.max(minBuf * 2, 7680))
                        .build();
            } catch (Throwable t) {
                System.err.println("[CapturePipeline] AudioRecord fallback err: " + t);
                rec = null;
            }
        }
        if (rec == null || rec.getState() != AudioRecord.STATE_INITIALIZED) {
            System.err.println("[CapturePipeline] Audio capture unavailable — continuing video-only");
            return;
        }
        try {
            rec.startRecording();
            mAudioRecord = rec;
            mAudioThread = new Thread(this::audioReadLoop, "MuyuSunshineAudio");
            mAudioThread.start();
            System.out.println("[CapturePipeline] Internal 48kHz Stereo Audio capture started (muteLocal=" + muteLocal + ")");
        } catch (Throwable t) {
            System.err.println("[CapturePipeline] startRecording err: " + t);
            try { rec.release(); } catch (Throwable ignored) {}
        }
    }

    private AudioRecord createAudioPolicyLoopback(boolean keepPlayingOnDevice) {
        try {
            Class<?> ruleCls = Class.forName("android.media.audiopolicy.AudioMixingRule");
            Class<?> ruleBldCls = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
            Object ruleBld = ruleBldCls.getConstructor().newInstance();
            int rolePlayers = ruleCls.getField("MIX_ROLE_PLAYERS").getInt(null);
            ruleBldCls.getMethod("setTargetMixRole", int.class).invoke(ruleBld, rolePlayers);

            int[] usages = {
                AudioAttributes.USAGE_GAME,
                AudioAttributes.USAGE_MEDIA,
                AudioAttributes.USAGE_UNKNOWN,
                AudioAttributes.USAGE_ASSISTANT,
                AudioAttributes.USAGE_ASSISTANCE_SONIFICATION,
                AudioAttributes.USAGE_VOICE_COMMUNICATION
            };
            int matchUsage = ruleCls.getField("RULE_MATCH_ATTRIBUTE_USAGE").getInt(null);
            Method addRule = ruleBldCls.getMethod("addMixRule", int.class, Object.class);
            for (int u : usages) {
                addRule.invoke(ruleBld, matchUsage, new AudioAttributes.Builder().setUsage(u).build());
            }
            Object rule = ruleBldCls.getMethod("build").invoke(ruleBld);

            AudioFormat fmt = new AudioFormat.Builder()
                    .setSampleRate(48000)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                    .build();

            Class<?> mixCls = Class.forName("android.media.audiopolicy.AudioMix");
            Class<?> mixBldCls = Class.forName("android.media.audiopolicy.AudioMix$Builder");
            Object mixBld = mixBldCls.getConstructor(ruleCls).newInstance(rule);
            mixBldCls.getMethod("setFormat", AudioFormat.class).invoke(mixBld, fmt);
            int routeFlags = mixCls.getField(keepPlayingOnDevice ? "ROUTE_FLAG_LOOP_BACK_RENDER" : "ROUTE_FLAG_LOOP_BACK").getInt(null);
            mixBldCls.getMethod("setRouteFlags", int.class).invoke(mixBld, routeFlags);
            Object mix = mixBldCls.getMethod("build").invoke(mixBld);

            Class<?> polCls = Class.forName("android.media.audiopolicy.AudioPolicy");
            Class<?> polBldCls = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
            Object polBld = polBldCls.getConstructor(Context.class).newInstance(mCtx);
            polBldCls.getMethod("addMix", mixCls).invoke(polBld, mix);
            Object policy = polBldCls.getMethod("build").invoke(polBld);

            Method reg = AudioManager.class.getDeclaredMethod("registerAudioPolicyStatic", polCls);
            reg.setAccessible(true);
            int rc = (Integer) reg.invoke(null, policy);
            if (rc != 0) {
                System.err.println("[CapturePipeline] registerAudioPolicyStatic returned " + rc);
                return null;
            }
            mAudioPolicy = policy;
            return (AudioRecord) polCls.getMethod("createAudioRecordSink", mixCls).invoke(policy, mix);
        } catch (Throwable t) {
            System.err.println("[CapturePipeline] AudioPolicy loopback note: " + t);
            return null;
        }
    }

    private void audioReadLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        final byte[] pcm960 = new byte[960]; // Exactly 5 ms @ 48 kHz 16-bit stereo (240 frames)
        while (mRunning.get()) {
            AudioRecord rec = mAudioRecord;
            if (rec == null) break;
            int filled = 0;
            while (filled < 960 && mRunning.get()) {
                int r = rec.read(pcm960, filled, 960 - filled, AudioRecord.READ_BLOCKING);
                if (r <= 0) {
                    try { Thread.sleep(5); } catch (InterruptedException e) { return; }
                    break;
                }
                filled += r;
            }
            if (filled == 960) {
                mNative.sendAudioPcm(pcm960, 0, 960);
            }
        }
    }

    private void stopAudioCapture() {
        if (mAudioRecord != null) {
            try { mAudioRecord.stop(); } catch (Throwable ignored) {}
            try { mAudioRecord.release(); } catch (Throwable ignored) {}
            mAudioRecord = null;
        }
        if (mAudioPolicy != null) {
            try {
                Class<?> polCls = Class.forName("android.media.audiopolicy.AudioPolicy");
                Method unreg = AudioManager.class.getDeclaredMethod("unregisterAudioPolicyAsync", polCls);
                unreg.setAccessible(true);
                AudioManager am = (AudioManager) mCtx.getSystemService(Context.AUDIO_SERVICE);
                if (am != null) unreg.invoke(am, mAudioPolicy);
            } catch (Throwable ignored) {}
            mAudioPolicy = null;
        }
    }

    // ==================== SM8635 Wi-Fi Low-Latency & Display Power Helpers ====================

    private void acquireWifiLowLatencyLock() {
        try {
            WifiManager wm = (WifiManager) mCtx.getSystemService(Context.WIFI_SERVICE);
            if (wm != null) {
                // WIFI_MODE_FULL_LOW_LATENCY = 4 (API 29+)
                mWifiLock = wm.createWifiLock(4, "MuyuSunshineLowLatency");
                mWifiLock.setReferenceCounted(false);
                mWifiLock.acquire();
            }
        } catch (Throwable ignored) {}
    }

    private void releaseWifiLowLatencyLock() {
        try {
            if (mWifiLock != null && mWifiLock.isHeld()) mWifiLock.release();
        } catch (Throwable ignored) {}
        mWifiLock = null;
    }

    private void setPhysicalDisplayPower(boolean on) {
        try {
            Class<?> dmgCls = Class.forName("android.hardware.display.DisplayManagerGlobal");
            Object dmg = dmgCls.getDeclaredMethod("getInstance").invoke(null);
            dmgCls.getMethod("requestDisplayPower", int.class, boolean.class).invoke(dmg, 0, on);
        } catch (Throwable ignored) {}
    }
}
