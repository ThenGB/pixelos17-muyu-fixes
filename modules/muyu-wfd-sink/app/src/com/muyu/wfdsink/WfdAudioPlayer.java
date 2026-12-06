package com.muyu.wfdsink;

import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioTrack;
import android.media.MediaCodec;
import android.media.MediaCodecInfo;
import android.media.MediaFormat;
import android.os.Process;
import android.util.Log;

import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Ultra-low-latency Miracast Audio Engine supporting BOTH:
 *  - WFD LPCM (MPEG-TS stream_type 0x83, 4-byte subheader + 16-bit Big-Endian PCM -> direct byte-swap to AudioTrack)
 *  - AAC-LC ADTS (MPEG-TS stream_type 0x0F -> MediaCodec AAC decoder -> low-latency AudioTrack)
 */
public final class WfdAudioPlayer {
    private static final String TAG = "WfdAudio";

    public static final int CODEC_NONE = 0;
    public static final int CODEC_LPCM = 1;
    public static final int CODEC_AAC_ADTS = 2;

    private static final int[] ADTS_SAMPLE_RATES = {
        96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050, 16000, 12000, 11025, 8000, 7350
    };

    private AudioTrack mTrack;
    private MediaCodec mAacDecoder;
    private Thread mAacOutThread;
    private volatile boolean mRunning = false;
    private volatile boolean mMuted = false;
    private int mCodecType = CODEC_NONE;
    private int mSampleRate = 48000;
    private int mChannels = 2;

    private byte[] mSwapBuf = new byte[16384];
    private final AtomicLong mAudioFrames = new AtomicLong(0);
    private long mLastAudioWriteMs = 0;

    private void checkAudioGapFlush() {
        long now = System.currentTimeMillis();
        if (mLastAudioWriteMs > 0 && (now - mLastAudioWriteMs) > 450) {
            AudioTrack t = mTrack;
            if (t != null) {
                try { t.pause(); t.flush(); t.play(); } catch (Throwable ignored) {}
            }
        }
        mLastAudioWriteMs = now;
    }

    public synchronized void start() {
        mRunning = true;
    }

    public void setMuted(boolean muted) {
        mMuted = muted;
        AudioTrack t = mTrack;
        if (t != null) {
            try { t.setVolume(muted ? 0f : 1f); } catch (Throwable ignored) {}
        }
    }

    public boolean isMuted() { return mMuted; }
    public long getAudioFrames() { return mAudioFrames.get(); }
    public String getAudioLabel() {
        if (mCodecType == CODEC_LPCM) return "LPCM " + (mSampleRate / 1000) + "k";
        if (mCodecType == CODEC_AAC_ADTS) return "AAC " + (mSampleRate / 1000) + "k";
        return "Audio";
    }

    private synchronized void ensureAudioTrack(int sampleRate, int channels) {
        if (mTrack != null && mSampleRate == sampleRate && mChannels == channels) return;
        releaseTrack();
        mSampleRate = sampleRate;
        mChannels = channels;
        int chMask = (channels == 1) ? AudioFormat.CHANNEL_OUT_MONO : AudioFormat.CHANNEL_OUT_STEREO;
        int minBuf = AudioTrack.getMinBufferSize(sampleRate, chMask, AudioFormat.ENCODING_PCM_16BIT);
        int bufBytes = Math.max(minBuf * 2, 8192);
        AudioAttributes attrs = new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MOVIE)
            .build();
        AudioFormat af = new AudioFormat.Builder()
            .setSampleRate(sampleRate)
            .setChannelMask(chMask)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .build();
        mTrack = new AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(af)
            .setBufferSizeInBytes(bufBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build();
        mTrack.setVolume(mMuted ? 0f : 1f);
        mTrack.play();
        Log.i(TAG, "Opened LOW_LATENCY AudioTrack " + sampleRate + "Hz ch=" + channels + " buf=" + bufBytes);
    }

    public void feedLpcm(byte[] pesPayload, int offset, int length) {
        if (!mRunning || length <= 4) return;
        mCodecType = CODEC_LPCM;
        // WFD LPCM private stream has a 4-byte sub-header (byte 0 = 0xA0, byte 2 bits[5:3] = freq, bits[2:0] = ch)
        int hdrSkip = 0;
        int sr = 48000;
        int ch = 2;
        if ((pesPayload[offset] & 0xFF) == 0xA0 && length > 4) {
            int b2 = pesPayload[offset + 2] & 0xFF;
            int freqCode = (b2 >> 3) & 0x07;
            if (freqCode == 1) sr = 44100;
            else sr = 48000;
            hdrSkip = 4;
        }
        int pcmLen = (length - hdrSkip) & ~1;
        if (pcmLen <= 0) return;

        ensureAudioTrack(sr, ch);
        if (mSwapBuf.length < pcmLen) mSwapBuf = new byte[pcmLen];
        int src = offset + hdrSkip;
        // Big-endian -> Little-endian 16-bit PCM byte swap
        for (int i = 0; i < pcmLen; i += 2) {
            mSwapBuf[i] = pesPayload[src + i + 1];
            mSwapBuf[i + 1] = pesPayload[src + i];
        }
        AudioTrack t = mTrack;
        if (t != null) {
            checkAudioGapFlush();
            t.write(mSwapBuf, 0, pcmLen, AudioTrack.WRITE_NON_BLOCKING);
            mAudioFrames.incrementAndGet();
        }
    }

    public void feedAacAdts(byte[] data, int offset, int length, long ptsUs) {
        if (!mRunning || length < 7) return;
        mCodecType = CODEC_AAC_ADTS;
        int pos = offset;
        int end = offset + length;
        while (pos + 7 <= end) {
            // Find ADTS syncword 0xFFF
            if ((data[pos] & 0xFF) != 0xFF || (data[pos + 1] & 0xF0) != 0xF0) {
                pos++;
                continue;
            }
            int protectionAbsent = data[pos + 1] & 0x01;
            int headerLen = (protectionAbsent == 1) ? 7 : 9;
            int frameLen = ((data[pos + 3] & 0x03) << 11)
                         | ((data[pos + 4] & 0xFF) << 3)
                         | ((data[pos + 5] & 0xE0) >> 5);
            if (frameLen <= headerLen || pos + frameLen > end) break;

            int profile = ((data[pos + 2] & 0xC0) >> 6) + 1; // 2 = AAC-LC
            int srIdx = (data[pos + 2] & 0x3C) >> 2;
            int chCfg = ((data[pos + 2] & 0x01) << 2) | ((data[pos + 3] & 0xC0) >> 6);
            int sr = (srIdx >= 0 && srIdx < ADTS_SAMPLE_RATES.length) ? ADTS_SAMPLE_RATES[srIdx] : 48000;
            int ch = (chCfg > 0 && chCfg <= 2) ? chCfg : 2;

            ensureAacDecoder(profile, srIdx, chCfg, sr, ch);
            queueAacPayload(data, pos + headerLen, frameLen - headerLen, ptsUs);
            pos += frameLen;
        }
    }

    private synchronized void ensureAacDecoder(int profile, int srIdx, int chCfg, int sr, int ch) {
        if (mAacDecoder != null) return;
        try {
            ensureAudioTrack(sr, ch);
            MediaCodec dec = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC);
            MediaFormat fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, sr, ch);
            fmt.setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC);
            fmt.setInteger(MediaFormat.KEY_IS_ADTS, 0);
            // 2-byte AudioSpecificConfig (ASC): 5-bit profile | 4-bit srIdx | 4-bit chCfg | 3-bit 0
            byte[] asc = new byte[2];
            asc[0] = (byte) (((profile & 0x1F) << 3) | ((srIdx & 0x0E) >> 1));
            asc[1] = (byte) (((srIdx & 0x01) << 7) | ((chCfg & 0x0F) << 3));
            fmt.setByteBuffer("csd-0", ByteBuffer.wrap(asc));
            dec.configure(fmt, null, null, 0);
            dec.start();
            mAacDecoder = dec;
            Log.i(TAG, "Started AAC decoder sr=" + sr + " ch=" + ch + " profile=" + profile);

            mAacOutThread = new Thread(this::drainAacLoop, "WfdAudioOut");
            mAacOutThread.start();
        } catch (Throwable t) {
            Log.e(TAG, "ensureAacDecoder failed: " + t.getMessage());
        }
    }

    private void queueAacPayload(byte[] data, int off, int len, long ptsUs) {
        MediaCodec dec = mAacDecoder;
        if (dec == null || len <= 0) return;
        try {
            int inIdx = dec.dequeueInputBuffer(5000);
            if (inIdx >= 0) {
                ByteBuffer buf = dec.getInputBuffer(inIdx);
                if (buf != null) {
                    buf.clear();
                    buf.put(data, off, Math.min(len, buf.capacity()));
                    dec.queueInputBuffer(inIdx, 0, Math.min(len, buf.capacity()), ptsUs, 0);
                }
            }
        } catch (Throwable ignored) {}
    }

    private void drainAacLoop() {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO);
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        byte[] pcmTmp = new byte[8192];
        while (mRunning && mAacDecoder != null) {
            try {
                int outIdx = mAacDecoder.dequeueOutputBuffer(info, 10000);
                if (outIdx >= 0) {
                    ByteBuffer outBuf = mAacDecoder.getOutputBuffer(outIdx);
                    if (outBuf != null && info.size > 0) {
                        if (pcmTmp.length < info.size) pcmTmp = new byte[info.size];
                        outBuf.position(info.offset);
                        outBuf.limit(info.offset + info.size);
                        outBuf.get(pcmTmp, 0, info.size);
                        AudioTrack t = mTrack;
                        if (t != null) {
                            checkAudioGapFlush();
                            t.write(pcmTmp, 0, info.size, AudioTrack.WRITE_NON_BLOCKING);
                            mAudioFrames.incrementAndGet();
                        }
                    }
                    mAacDecoder.releaseOutputBuffer(outIdx, false);
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat f = mAacDecoder.getOutputFormat();
                    int sr = f.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    int ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
                    ensureAudioTrack(sr, ch);
                }
            } catch (IllegalStateException e) {
                break;
            } catch (Throwable ignored) {}
        }
    }

    private void releaseTrack() {
        if (mTrack != null) {
            try { mTrack.pause(); mTrack.flush(); mTrack.release(); } catch (Throwable ignored) {}
            mTrack = null;
        }
    }

    public synchronized void stop() {
        mRunning = false;
        if (mAacOutThread != null) {
            mAacOutThread.interrupt();
            try { mAacOutThread.join(300); } catch (InterruptedException ignored) {}
            mAacOutThread = null;
        }
        if (mAacDecoder != null) {
            try { mAacDecoder.stop(); } catch (Throwable ignored) {}
            try { mAacDecoder.release(); } catch (Throwable ignored) {}
            mAacDecoder = null;
        }
        releaseTrack();
        mCodecType = CODEC_NONE;
    }
}
