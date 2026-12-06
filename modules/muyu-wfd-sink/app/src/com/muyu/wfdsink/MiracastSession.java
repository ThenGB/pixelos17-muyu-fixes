package com.muyu.wfdsink;

import android.os.Process;
import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;

import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.SocketTimeoutException;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Coordinates a complete Miracast Primary Sink streaming session:
 *  - UDP RTP receiver socket (4 MB SO_RCVBUF, URGENT_AUDIO thread priority)
 *  - RTSP M1-M8 + M13 IDR + M16 Keep-Alive client
 *  - Zero-alloc MPEG-TS demuxer (PAT/PMT/PES)
 *  - Zero-copy Qualcomm low-latency hardware video decoder -> Surface
 *  - Ultra-low-latency LPCM/AAC AudioTrack player
 *  - UIBC touch back-channel client
 */
public final class MiracastSession {
    private static final String TAG = "WfdSession";

    public interface Callback {
        void onSessionState(String message);
        void onStreamingStarted(int width, int height, int fps);
        void onVideoSizeChanged(int width, int height);
        void onTelemetry(int width, int height, float fps, float mbps, String videoCodec, String audioCodec, boolean uibcActive);
        void onSessionEnded(String reason);
    }

    private final String mHost;
    private final int mRtspPort;
    private final Surface mSurface;
    private final int mQualityPreset;
    private final boolean mEnableUibc;
    private final Callback mCallback;

    private DatagramSocket mUdpSocket;
    private Thread mUdpThread;
    private Thread mStatsThread;
    private MiracastRtspClient mRtsp;
    private MpegTsDemuxer mDemuxer;
    private HardwareVideoDecoder mVideoDec;
    private WfdAudioPlayer mAudio;
    private UibcClient mUibc;

    private volatile boolean mRunning = false;
    private volatile int mNegWidth = 1920;
    private volatile int mNegHeight = 1080;
    private volatile int mNegFps = 60;
    private volatile boolean mDecoderStarted = false;
    private volatile boolean mIsHevc = false;
    private volatile boolean mMuted = false;

    private final AtomicLong mRxBytes = new AtomicLong(0);
    private final AtomicLong mRxPackets = new AtomicLong(0);

    public MiracastSession(String host, int rtspPort, Surface surface, int qualityPreset, boolean enableUibc, Callback cb) {
        mHost = host;
        mRtspPort = rtspPort > 0 ? rtspPort : 7236;
        mSurface = surface;
        mQualityPreset = qualityPreset;
        mEnableUibc = enableUibc;
        mCallback = cb;
    }

    public synchronized void start() {
        if (mRunning) return;
        mRunning = true;
        try {
            // Bind UDP RTP port (prefer 15550, fall back to ephemeral)
            try {
                mUdpSocket = new DatagramSocket(15550);
            } catch (Throwable t) {
                mUdpSocket = new DatagramSocket(0);
            }
            mUdpSocket.setReceiveBufferSize(4 * 1024 * 1024);
            mUdpSocket.setSoTimeout(500);
            int localRtpPort = mUdpSocket.getLocalPort();

            mAudio = new WfdAudioPlayer();
            mAudio.setMuted(mMuted);
            mAudio.start();

            mUibc = new UibcClient();

            mDemuxer = new MpegTsDemuxer(new MpegTsDemuxer.OutputCallback() {
                @Override
                public void onVideoAccessUnit(byte[] data, int offset, int length, long ptsUs, boolean isHevc) {
                    ensureVideoDecoder(isHevc);
                    HardwareVideoDecoder dec = mVideoDec;
                    if (dec != null) dec.queueAccessUnit(data, offset, length, ptsUs);
                }

                @Override
                public void onAudioLpcm(byte[] data, int offset, int length, long ptsUs) {
                    WfdAudioPlayer a = mAudio;
                    if (a != null) a.feedLpcm(data, offset, length);
                }

                @Override
                public void onAudioAacAdts(byte[] data, int offset, int length, long ptsUs) {
                    WfdAudioPlayer a = mAudio;
                    if (a != null) a.feedAacAdts(data, offset, length, ptsUs);
                }

                @Override
                public void onPacketLossDetected(int lostPackets) {
                    Log.w(TAG, "RTP loss detected (" + lostPackets + " pkts) -> requesting M13 IDR");
                    MiracastRtspClient r = mRtsp;
                    if (r != null) r.requestIdrKeyframe();
                }
            });

            // Start UDP RTP receive thread first so zero initial keyframes are lost
            mUdpThread = new Thread(this::udpReceiveLoop, "WfdUdpRtp");
            mUdpThread.start();

            // Start RTSP handshake
            mRtsp = new MiracastRtspClient(mHost, mRtspPort, localRtpPort, mQualityPreset, mEnableUibc,
                new MiracastRtspClient.RtspListener() {
                    @Override
                    public void onState(String state) {
                        mCallback.onSessionState(state);
                    }

                    @Override
                    public void onNegotiated(int width, int height, int fps, boolean isLpcmAudio, int uibcPort) {
                        mNegWidth = width;
                        mNegHeight = height;
                        mNegFps = fps;
                        if (mDemuxer != null) mDemuxer.setHintAudioCodec(isLpcmAudio);
                        if (mUibc != null) {
                            mUibc.setVideoSize(width, height);
                            if (mEnableUibc && uibcPort > 0) mUibc.connect(mHost, uibcPort);
                        }
                    }

                    @Override
                    public void onPlaying(String sessionId) {
                        mCallback.onStreamingStarted(mNegWidth, mNegHeight, mNegFps);
                        startStatsThread();
                        // Proactive fast-start IDR safeguard: if first frame hasn't arrived in 350ms, request IDR
                        new Thread(() -> {
                            try { Thread.sleep(350); } catch (InterruptedException e) { return; }
                            if (mRunning && getDecodedFrames() == 0) {
                                MiracastRtspClient r = mRtsp;
                                if (r != null) r.requestIdrKeyframe();
                            }
                        }, "WfdFastIdr").start();
                    }

                    @Override
                    public void onClosed(String reason) {
                        if (mRunning) {
                            stop();
                            mCallback.onSessionEnded(reason);
                        }
                    }
                });
            mRtsp.start();
        } catch (Throwable t) {
            Log.e(TAG, "Session start failed", t);
            stop();
            mCallback.onSessionEnded("Start failed: " + t.getMessage());
        }
    }

    private synchronized void ensureVideoDecoder(boolean isHevc) {
        if (mDecoderStarted && mIsHevc == isHevc && mVideoDec != null) return;
        if (mVideoDec != null) {
            mVideoDec.stop();
            mVideoDec = null;
        }
        mIsHevc = isHevc;
        try {
            mVideoDec = new HardwareVideoDecoder(mSurface, isHevc, mNegWidth, mNegHeight,
                new HardwareVideoDecoder.VideoEventListener() {
                    @Override
                    public void onVideoSizeChanged(int width, int height) {
                        if (mUibc != null) mUibc.setVideoSize(width, height);
                        mCallback.onVideoSizeChanged(width, height);
                    }

                    @Override
                    public void onFirstFrameRendered() {
                        mCallback.onSessionState("Streaming live");
                    }
                });
            mVideoDec.start();
            mDecoderStarted = true;
        } catch (Throwable t) {
            Log.e(TAG, "Failed to start HardwareVideoDecoder", t);
        }
    }

    private void udpReceiveLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        byte[] buf = new byte[4096];
        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
        while (mRunning) {
            try {
                mUdpSocket.receive(pkt);
                int len = pkt.getLength();
                if (len > 12) {
                    mRxPackets.incrementAndGet();
                    mRxBytes.addAndGet(len);
                    MpegTsDemuxer d = mDemuxer;
                    if (d != null) d.feedRtpPacket(buf, len);
                }
            } catch (SocketTimeoutException ignored) {
            } catch (Throwable t) {
                if (mRunning) Log.w(TAG, "UDP recv err: " + t.getMessage());
                break;
            }
        }
    }

    private void startStatsThread() {
        mStatsThread = new Thread(() -> {
            long prevFrames = 0;
            long prevBytes = 0;
            long prevTs = System.currentTimeMillis();
            while (mRunning) {
                try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
                if (!mRunning) break;
                long now = System.currentTimeMillis();
                long dt = Math.max(1, now - prevTs);
                HardwareVideoDecoder dec = mVideoDec;
                long curFrames = dec != null ? dec.getDecodedFrames() : 0;
                long curBytes = mRxBytes.get();
                float fps = ((curFrames - prevFrames) * 1000f) / dt;
                float mbps = ((curBytes - prevBytes) * 8f) / (dt * 1000f);
                prevFrames = curFrames;
                prevBytes = curBytes;
                prevTs = now;

                int w = dec != null ? dec.getWidth() : mNegWidth;
                int h = dec != null ? dec.getHeight() : mNegHeight;
                String vCodec = mIsHevc ? "H.265" : "H.264";
                String aCodec = mAudio != null ? mAudio.getAudioLabel() : "Audio";
                boolean uibcOk = mUibc != null && mUibc.isConnected();
                mCallback.onTelemetry(w, h, fps, mbps, vCodec, aCodec, uibcOk);
            }
        }, "WfdStats");
        mStatsThread.start();
    }

    public void setMuted(boolean muted) {
        mMuted = muted;
        WfdAudioPlayer a = mAudio;
        if (a != null) a.setMuted(muted);
    }

    public boolean isMuted() { return mMuted; }

    public void dispatchTouch(MotionEvent ev, int viewW, int viewH) {
        UibcClient u = mUibc;
        if (u != null && mEnableUibc) u.sendTouchEvent(ev, viewW, viewH);
    }

    public boolean dispatchKeyEvent(KeyEvent ev) {
        UibcClient u = mUibc;
        return u != null && mEnableUibc && u.sendKeyEvent(ev);
    }

    public boolean dispatchGenericMotion(MotionEvent ev) {
        UibcClient u = mUibc;
        return u != null && mEnableUibc && u.sendScrollEvent(ev);
    }

    public long getRxPackets() { return mRxPackets.get(); }
    public long getDecodedFrames() { return mVideoDec != null ? mVideoDec.getDecodedFrames() : 0; }
    public long getAudioFrames() { return mAudio != null ? mAudio.getAudioFrames() : 0; }

    public synchronized void stop() {
        mRunning = false;
        if (mStatsThread != null) { mStatsThread.interrupt(); mStatsThread = null; }
        if (mRtsp != null) { mRtsp.stop(); mRtsp = null; }
        if (mUdpSocket != null) { try { mUdpSocket.close(); } catch (Throwable ignored) {} mUdpSocket = null; }
        if (mUdpThread != null) {
            mUdpThread.interrupt();
            try { mUdpThread.join(300); } catch (InterruptedException ignored) {}
            mUdpThread = null;
        }
        if (mVideoDec != null) { mVideoDec.stop(); mVideoDec = null; }
        mDecoderStarted = false;
        if (mAudio != null) { mAudio.stop(); mAudio = null; }
        if (mUibc != null) { mUibc.close(); mUibc = null; }
    }
}
