package com.muyu.sunshine.daemon;

import java.nio.ByteBuffer;

/**
 * JNI bridge to libmuyu_sunshine.so (ARM64 NEON NanoRS FEC + Moonlight ENet +
 * ARMv8 Crypto AES-128-GCM/CBC + NEON Opus 5ms + /dev/uinput virtual hardware input).
 */
public final class NativeStreamEngine {
    public interface Callback {
        void onIdrRequested();
        void onClientConnected(String clientIp);
        void onClientDisconnected();
    }

    private static volatile boolean sLoaded = false;
    private final Callback mCallback;

    public static synchronized boolean load(String libPath) {
        if (sLoaded) return true;
        try {
            System.load(libPath);
            sLoaded = true;
            return true;
        } catch (Throwable t) {
            System.err.println("[NativeStreamEngine] load failed (" + libPath + "): " + t);
            return false;
        }
    }

    public NativeStreamEngine(Callback cb) {
        mCallback = cb;
    }

    public boolean startSession(
            int videoPort, int audioPort, int controlPort,
            byte[] aesKey, int avRiKeyId,
            byte[] pingPayload, int connectData,
            int packetSize, int fecPct, int encFlags, int audioBitrate) {
        if (!sLoaded) return false;
        return nativeStartSession(videoPort, audioPort, controlPort,
                aesKey, avRiKeyId, pingPayload, connectData,
                packetSize, fecPct, encFlags, audioBitrate);
    }

    public void stopSession() {
        if (!sLoaded) return;
        nativeStopSession();
    }

    public int sendVideoFrame(ByteBuffer directBuf, int offset, int length, boolean isIdr, int encLatencyTenthsMs) {
        if (!sLoaded) return 0;
        return nativeSendVideoFrame(directBuf, offset, length, isIdr, encLatencyTenthsMs);
    }

    public void setTouchResolution(int w, int h) {
        if (!sLoaded) return;
        nativeSetTouchResolution(w, h);
    }

    public int sendAudioDirect(ByteBuffer directPcmBuf, int byteLen) {
        if (!sLoaded) return 0;
        return nativeSendAudioDirect(directPcmBuf, byteLen);
    }

    public int sendAudioPcm(byte[] pcm, int offset, int byteLen) {
        if (!sLoaded) return 0;
        return nativeSendAudioPcm(pcm, offset, byteLen);
    }

    public long[] getStats() {
        if (!sLoaded) return new long[]{0, 0, 0, 0, 0, 0};
        return nativeGetStats();
    }

    // Called from native C++ threads
    @SuppressWarnings("unused")
    private void onNativeIdrRequested() {
        if (mCallback != null) mCallback.onIdrRequested();
    }

    @SuppressWarnings("unused")
    private void onNativeClientConnected(String ip) {
        if (mCallback != null) mCallback.onClientConnected(ip);
    }

    @SuppressWarnings("unused")
    private void onNativeClientDisconnected() {
        if (mCallback != null) mCallback.onClientDisconnected();
    }

    private native boolean nativeStartSession(
            int videoPort, int audioPort, int controlPort,
            byte[] aesKey, int avRiKeyId,
            byte[] pingPayload, int connectData,
            int packetSize, int fecPct, int encFlags, int audioBitrate);

    private native void nativeStopSession();

    private native int nativeSendVideoFrame(
            ByteBuffer directBuf, int offset, int length, boolean isIdr, int encLatencyTenthsMs);

    private native void nativeSetTouchResolution(int w, int h);

    private native int nativeSendAudioDirect(ByteBuffer directBuf, int byteLen);

    private native int nativeSendAudioPcm(byte[] pcm, int offset, int byteLen);

    private native long[] nativeGetStats();
}
