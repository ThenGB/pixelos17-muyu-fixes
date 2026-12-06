package com.muyu.wfdsink;

import android.util.Log;
import java.util.Arrays;

/**
 * Zero-allocation RTP + MPEG-TS Demuxer for Wi-Fi Display (Miracast).
 *
 * Dynamically parses PAT (PID 0x0000) and PMT to detect Video PID (H.264 0x1B / H.265 0x24)
 * and Audio PID (AAC ADTS 0x0F / WFD LPCM 0x83), falling back to standard WFD PIDs (0x1011 / 0x1100)
 * if stream arrives mid-GOP. Tracks RTP sequence numbers for instant M13 IDR glitch recovery.
 */
public final class MpegTsDemuxer {
    private static final String TAG = "WfdTsDemux";

    public static final int STREAM_H264 = 0x1B;
    public static final int STREAM_H265 = 0x24;
    public static final int STREAM_AAC_ADTS = 0x0F;
    public static final int STREAM_WFD_LPCM = 0x83;

    public interface OutputCallback {
        void onVideoAccessUnit(byte[] data, int offset, int length, long ptsUs, boolean isHevc);
        void onAudioLpcm(byte[] data, int offset, int length, long ptsUs);
        void onAudioAacAdts(byte[] data, int offset, int length, long ptsUs);
        void onPacketLossDetected(int lostPackets);
    }

    private final OutputCallback mCb;

    // Discovered PIDs & stream types (defaults match WFD spec: PMT=0x0100, Video=0x1011, Audio=0x1100)
    private int mPmtPid = 0x0100;
    private int mVideoPid = 0x1011;
    private int mVideoStreamType = STREAM_H264;
    private int mAudioPid = 0x1100;
    private int mAudioStreamType = STREAM_AAC_ADTS;
    private boolean mPmtParsed = false;

    // Reusable PES reassembly buffers (zero GC churn!)
    private byte[] mVideoBuf = new byte[512 * 1024];
    private int mVideoLen = 0;
    private boolean mVideoActive = false;

    private byte[] mAudioBuf = new byte[64 * 1024];
    private int mAudioLen = 0;
    private boolean mAudioActive = false;

    // RTP sequence tracking
    private int mLastRtpSeq = -1;
    private long mLastIdrReqMs = 0;

    public MpegTsDemuxer(OutputCallback cb) {
        mCb = cb;
    }

    public void setHintAudioCodec(boolean isLpcm) {
        if (!mPmtParsed) {
            mAudioStreamType = isLpcm ? STREAM_WFD_LPCM : STREAM_AAC_ADTS;
        }
    }

    public boolean isHevc() {
        return mVideoStreamType == STREAM_H265;
    }

    public void feedRtpPacket(byte[] pkt, int len) {
        if (len < 12) return;
        int v = (pkt[0] >> 6) & 0x03;
        if (v != 2) return;

        boolean hasPad = (pkt[0] & 0x20) != 0;
        boolean hasExt = (pkt[0] & 0x10) != 0;
        int csrcCount = pkt[0] & 0x0F;
        int seq = ((pkt[2] & 0xFF) << 8) | (pkt[3] & 0xFF);

        if (mLastRtpSeq != -1) {
            int expected = (mLastRtpSeq + 1) & 0xFFFF;
            if (seq != expected) {
                int diff = (seq - expected) & 0xFFFF;
                if (diff > 0 && diff < 200) {
                    long now = System.currentTimeMillis();
                    if (now - mLastIdrReqMs > 800) {
                        mLastIdrReqMs = now;
                        mCb.onPacketLossDetected(diff);
                    }
                }
            }
        }
        mLastRtpSeq = seq;

        int off = 12 + (csrcCount * 4);
        if (hasExt && off + 4 <= len) {
            int extWords = ((pkt[off + 2] & 0xFF) << 8) | (pkt[off + 3] & 0xFF);
            off += 4 + (extWords * 4);
        }
        int end = len;
        if (hasPad && end > off) {
            int pad = pkt[end - 1] & 0xFF;
            if (pad > 0 && pad < (end - off)) end -= pad;
        }

        // Process 188-byte MPEG-TS packets inside RTP payload
        while (off + 188 <= end) {
            if ((pkt[off] & 0xFF) != 0x47) {
                off++;
                continue;
            }
            parseTsPacket(pkt, off);
            off += 188;
        }
    }

    private void parseTsPacket(byte[] buf, int off) {
        boolean pusi = (buf[off + 1] & 0x40) != 0;
        int pid = ((buf[off + 1] & 0x1F) << 8) | (buf[off + 2] & 0xFF);
        int afc = (buf[off + 3] >> 4) & 0x03;
        if ((afc & 0x01) == 0) return; // no payload

        int payloadOff = off + 4;
        if ((afc & 0x02) != 0) {
            int adaptLen = buf[off + 4] & 0xFF;
            payloadOff = off + 5 + adaptLen;
        }
        int payloadLen = (off + 188) - payloadOff;
        if (payloadLen <= 0) return;

        if (pid == 0x0000) {
            parsePat(buf, payloadOff, payloadLen, pusi);
        } else if (pid == mPmtPid) {
            parsePmt(buf, payloadOff, payloadLen, pusi);
        } else if (pid == mVideoPid) {
            if (pusi) {
                flushVideoPes();
                mVideoLen = 0;
                mVideoActive = true;
            }
            if (mVideoActive) {
                if (mVideoLen + payloadLen > mVideoBuf.length) {
                    int newCap = Math.max(mVideoBuf.length * 2, mVideoLen + payloadLen);
                    if (newCap <= 4 * 1024 * 1024) {
                        mVideoBuf = Arrays.copyOf(mVideoBuf, newCap);
                    } else {
                        mVideoActive = false;
                        mVideoLen = 0;
                        return;
                    }
                }
                System.arraycopy(buf, payloadOff, mVideoBuf, mVideoLen, payloadLen);
                mVideoLen += payloadLen;
            }
        } else if (pid == mAudioPid) {
            if (pusi) {
                flushAudioPes();
                mAudioLen = 0;
                mAudioActive = true;
            }
            if (mAudioActive) {
                if (mAudioLen + payloadLen > mAudioBuf.length) {
                    int newCap = Math.max(mAudioBuf.length * 2, mAudioLen + payloadLen);
                    if (newCap <= 512 * 1024) {
                        mAudioBuf = Arrays.copyOf(mAudioBuf, newCap);
                    } else {
                        mAudioActive = false;
                        mAudioLen = 0;
                        return;
                    }
                }
                System.arraycopy(buf, payloadOff, mAudioBuf, mAudioLen, payloadLen);
                mAudioLen += payloadLen;
            }
        }
    }

    private void parsePat(byte[] buf, int off, int len, boolean pusi) {
        if (!pusi || len < 12) return;
        int ptr = buf[off] & 0xFF;
        int sec = off + 1 + ptr;
        if (sec + 12 > off + len) return;
        if ((buf[sec] & 0xFF) != 0x00) return; // table_id PAT = 0
        int secLen = ((buf[sec + 1] & 0x0F) << 8) | (buf[sec + 2] & 0xFF);
        int end = Math.min(sec + 3 + secLen - 4, off + len);
        int p = sec + 8;
        while (p + 4 <= end) {
            int progNum = ((buf[p] & 0xFF) << 8) | (buf[p + 1] & 0xFF);
            int pmt = ((buf[p + 2] & 0x1F) << 8) | (buf[p + 3] & 0xFF);
            if (progNum != 0 && pmt > 0) {
                mPmtPid = pmt;
                break;
            }
            p += 4;
        }
    }

    private void parsePmt(byte[] buf, int off, int len, boolean pusi) {
        if (!pusi || len < 16) return;
        int ptr = buf[off] & 0xFF;
        int sec = off + 1 + ptr;
        if (sec + 12 > off + len) return;
        if ((buf[sec] & 0xFF) != 0x02) return; // table_id PMT = 2
        int secLen = ((buf[sec + 1] & 0x0F) << 8) | (buf[sec + 2] & 0xFF);
        int progInfoLen = ((buf[sec + 10] & 0x0F) << 8) | (buf[sec + 11] & 0xFF);
        int p = sec + 12 + progInfoLen;
        int end = Math.min(sec + 3 + secLen - 4, off + len);
        while (p + 5 <= end) {
            int stype = buf[p] & 0xFF;
            int epId = ((buf[p + 1] & 0x1F) << 8) | (buf[p + 2] & 0xFF);
            int esInfoLen = ((buf[p + 3] & 0x0F) << 8) | (buf[p + 4] & 0xFF);
            if (stype == STREAM_H264 || stype == STREAM_H265) {
                if (!mPmtParsed || mVideoPid != epId || mVideoStreamType != stype) {
                    Log.i(TAG, String.format("PMT Video PID=0x%04x type=0x%02x", epId, stype));
                }
                mVideoPid = epId;
                mVideoStreamType = stype;
            } else if (stype == STREAM_AAC_ADTS || stype == STREAM_WFD_LPCM || stype == 0x11) {
                if (!mPmtParsed || mAudioPid != epId || mAudioStreamType != stype) {
                    Log.i(TAG, String.format("PMT Audio PID=0x%04x type=0x%02x", epId, stype));
                }
                mAudioPid = epId;
                mAudioStreamType = stype;
            }
            p += 5 + esInfoLen;
        }
        mPmtParsed = true;
    }

    private void flushVideoPes() {
        if (!mVideoActive || mVideoLen < 9) return;
        // PES start code: 00 00 01
        if (mVideoBuf[0] != 0 || mVideoBuf[1] != 0 || mVideoBuf[2] != 1) return;
        int flags = mVideoBuf[7] & 0xFF;
        int hdrDataLen = mVideoBuf[8] & 0xFF;
        int esOff = 9 + hdrDataLen;
        if (esOff >= mVideoLen) return;
        long ptsUs = ((flags & 0x80) != 0 && hdrDataLen >= 5) ? parsePtsUs(mVideoBuf, 9) : (System.nanoTime() / 1000L);
        mCb.onVideoAccessUnit(mVideoBuf, esOff, mVideoLen - esOff, ptsUs, mVideoStreamType == STREAM_H265);
    }

    private void flushAudioPes() {
        if (!mAudioActive || mAudioLen < 9) return;
        if (mAudioBuf[0] != 0 || mAudioBuf[1] != 0 || mAudioBuf[2] != 1) return;
        int flags = mAudioBuf[7] & 0xFF;
        int hdrDataLen = mAudioBuf[8] & 0xFF;
        int esOff = 9 + hdrDataLen;
        if (esOff >= mAudioLen) return;
        long ptsUs = ((flags & 0x80) != 0 && hdrDataLen >= 5) ? parsePtsUs(mAudioBuf, 9) : (System.nanoTime() / 1000L);
        int esLen = mAudioLen - esOff;
        if (mAudioStreamType == STREAM_WFD_LPCM) {
            mCb.onAudioLpcm(mAudioBuf, esOff, esLen, ptsUs);
        } else {
            mCb.onAudioAacAdts(mAudioBuf, esOff, esLen, ptsUs);
        }
    }

    private static long parsePtsUs(byte[] b, int off) {
        long p0 = (b[off] & 0x0E) >> 1;
        long p1 = ((b[off + 1] & 0xFF) << 7) | ((b[off + 2] & 0xFE) >> 1);
        long p2 = ((b[off + 3] & 0xFF) << 7) | ((b[off + 4] & 0xFE) >> 1);
        long pts90k = (p0 << 30) | (p1 << 15) | p2;
        return (pts90k * 1000L) / 90L;
    }

    public void reset() {
        mVideoLen = 0;
        mVideoActive = false;
        mAudioLen = 0;
        mAudioActive = false;
        mLastRtpSeq = -1;
        mPmtParsed = false;
    }
}
