package com.muyu.wfdsink;

import android.media.MediaCodec;
import android.media.MediaFormat;
import android.os.Process;
import android.util.Log;
import android.view.Surface;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Zero-copy Qualcomm SM8635 Hardware Low-Latency Video Decoder (H.264 / H.265 -> Surface).
 * Explicitly prefers c2.qti.avc.decoder.low_latency / c2.qti.hevc.decoder.low_latency
 * with KEY_LOW_LATENCY=1, KEY_PRIORITY=0, KEY_OPERATING_RATE=144 for sub-frame glass latency.
 */
public final class HardwareVideoDecoder {
    private static final String TAG = "WfdVideoDec";

    public interface VideoEventListener {
        void onVideoSizeChanged(int width, int height);
        void onFirstFrameRendered();
    }

    private final Surface mSurface;
    private final String mMime;
    private final int mInitWidth;
    private final int mInitHeight;
    private final VideoEventListener mListener;

    private MediaCodec mCodec;
    private Thread mOutputThread;
    private volatile boolean mRunning = false;
    private volatile boolean mFirstFrameNotified = false;

    private final AtomicLong mDecodedFrames = new AtomicLong(0);
    private final AtomicInteger mCurrentWidth = new AtomicInteger(1920);
    private final AtomicInteger mCurrentHeight = new AtomicInteger(1080);
    private volatile String mCodecName = "";

    public HardwareVideoDecoder(Surface surface, boolean isHevc, int initWidth, int initHeight, VideoEventListener listener) {
        mSurface = surface;
        mMime = isHevc ? MediaFormat.MIMETYPE_VIDEO_HEVC : MediaFormat.MIMETYPE_VIDEO_AVC;
        mInitWidth = initWidth > 0 ? initWidth : 1920;
        mInitHeight = initHeight > 0 ? initHeight : 1080;
        mCurrentWidth.set(mInitWidth);
        mCurrentHeight.set(mInitHeight);
        mListener = listener;
    }

    public synchronized void start() throws Exception {
        if (mRunning) return;
        String preferred = MediaFormat.MIMETYPE_VIDEO_HEVC.equals(mMime)
            ? "c2.qti.hevc.decoder.low_latency"
            : "c2.qti.avc.decoder.low_latency";
        try {
            mCodec = MediaCodec.createByCodecName(preferred);
            mCodecName = preferred;
        } catch (Throwable t) {
            Log.w(TAG, "Preferred low_latency codec unavailable (" + preferred + "), falling back: " + t.getMessage());
            mCodec = MediaCodec.createDecoderByType(mMime);
            mCodecName = mCodec.getName();
        }

        MediaFormat fmt = MediaFormat.createVideoFormat(mMime, mInitWidth, mInitHeight);
        fmt.setInteger("low-latency", 1);
        fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
        fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, 144);
        fmt.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 2 * 1024 * 1024);

        mCodec.configure(fmt, mSurface, null, 0);
        mCodec.start();
        mRunning = true;
        Log.i(TAG, "Started hardware video decoder: " + mCodecName + " (" + mMime + " " + mInitWidth + "x" + mInitHeight + ")");

        mOutputThread = new Thread(this::drainOutputLoop, "WfdVideoOut");
        mOutputThread.start();
    }

    public void queueAccessUnit(byte[] data, int offset, int length, long ptsUs) {
        if (!mRunning || mCodec == null || length <= 0) return;
        try {
            int inIdx = mCodec.dequeueInputBuffer(8000);
            if (inIdx < 0) return;
            ByteBuffer buf = mCodec.getInputBuffer(inIdx);
            if (buf != null) {
                buf.clear();
                if (length > buf.capacity()) {
                    Log.w(TAG, "Truncating oversized AU " + length + " > " + buf.capacity());
                    length = buf.capacity();
                }
                buf.put(data, offset, length);
                mCodec.queueInputBuffer(inIdx, 0, length, ptsUs, 0);
            }
        } catch (IllegalStateException ignored) {
        } catch (Throwable t) {
            Log.w(TAG, "queueAccessUnit err: " + t.getMessage());
        }
    }

    private void drainOutputLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_DISPLAY);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (mRunning) {
            try {
                int outIdx = mCodec.dequeueOutputBuffer(info, 12000);
                if (outIdx >= 0) {
                    // Render immediately to Surface for minimum glass-to-glass latency!
                    boolean render = info.size > 0;
                    mCodec.releaseOutputBuffer(outIdx, render);
                    if (render) {
                        mDecodedFrames.incrementAndGet();
                        if (!mFirstFrameNotified) {
                            mFirstFrameNotified = true;
                            if (mListener != null) mListener.onFirstFrameRendered();
                        }
                    }
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat outFmt = mCodec.getOutputFormat();
                    int w = outFmt.getInteger(MediaFormat.KEY_WIDTH);
                    int h = outFmt.getInteger(MediaFormat.KEY_HEIGHT);
                    if (outFmt.containsKey("crop-right") && outFmt.containsKey("crop-left")) {
                        w = outFmt.getInteger("crop-right") - outFmt.getInteger("crop-left") + 1;
                    }
                    if (outFmt.containsKey("crop-bottom") && outFmt.containsKey("crop-top")) {
                        h = outFmt.getInteger("crop-bottom") - outFmt.getInteger("crop-top") + 1;
                    }
                    mCurrentWidth.set(w);
                    mCurrentHeight.set(h);
                    Log.i(TAG, "Decoded output format changed: " + w + "x" + h);
                    if (mListener != null) mListener.onVideoSizeChanged(w, h);
                }
            } catch (IllegalStateException e) {
                break;
            } catch (Throwable t) {
                if (mRunning) Log.w(TAG, "drainOutputLoop err: " + t.getMessage());
            }
        }
    }

    public long getDecodedFrames() { return mDecodedFrames.get(); }
    public int getWidth() { return mCurrentWidth.get(); }
    public int getHeight() { return mCurrentHeight.get(); }
    public String getCodecName() { return mCodecName; }

    public synchronized void stop() {
        mRunning = false;
        if (mOutputThread != null) {
            mOutputThread.interrupt();
            try { mOutputThread.join(400); } catch (InterruptedException ignored) {}
            mOutputThread = null;
        }
        if (mCodec != null) {
            try { mCodec.stop(); } catch (Throwable ignored) {}
            try { mCodec.release(); } catch (Throwable ignored) {}
            mCodec = null;
        }
    }
}
