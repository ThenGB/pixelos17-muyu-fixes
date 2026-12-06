package com.muyu.wfdsink;

import android.util.Log;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Wi-Fi Display UIBC (User Input Back Channel) TCP Generic Input Client.
 * Sends normalized touch (down/move/up), physical keyboard (key down/up),
 * and trackpad/mouse scroll packets back to a UIBC-capable Source so the user
 * can control the casted phone via touchscreen, keyboard, or trackpad.
 */
public final class UibcClient {
    private static final String TAG = "WfdUibc";
    private static final int TYPE_TOUCH_DOWN = 0;
    private static final int TYPE_TOUCH_UP = 1;
    private static final int TYPE_TOUCH_MOVE = 2;
    private static final int TYPE_KEY_DOWN = 3;
    private static final int TYPE_KEY_UP = 4;
    private static final int TYPE_SCROLL_V = 6;
    private static final int TYPE_SCROLL_H = 7;

    private final ExecutorService mExec = Executors.newSingleThreadExecutor();
    private volatile Socket mSock;
    private volatile OutputStream mOut;
    private volatile boolean mConnected = false;
    private volatile int mVideoW = 1920;
    private volatile int mVideoH = 1080;

    public void setVideoSize(int w, int h) {
        if (w > 0 && h > 0) { mVideoW = w; mVideoH = h; }
    }

    public boolean isConnected() { return mConnected; }

    public void connect(final String host, final int port) {
        if (port <= 0) return;
        mExec.submit(() -> {
            try {
                Socket s = new Socket();
                s.connect(new InetSocketAddress(host, port), 2000);
                s.setTcpNoDelay(true);
                mSock = s;
                mOut = s.getOutputStream();
                mConnected = true;
                Log.i(TAG, "UIBC connected to " + host + ":" + port);
            } catch (Throwable t) {
                Log.d(TAG, "UIBC connect skipped (" + host + ":" + port + "): " + t.getMessage());
                mConnected = false;
            }
        });
    }

    public void sendTouchEvent(MotionEvent ev, int viewWidth, int viewHeight) {
        if (!mConnected || viewWidth <= 0 || viewHeight <= 0) return;
        int action = ev.getActionMasked();
        final int uibcType;
        if (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN) {
            uibcType = TYPE_TOUCH_DOWN;
        } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP || action == MotionEvent.ACTION_CANCEL) {
            uibcType = TYPE_TOUCH_UP;
        } else if (action == MotionEvent.ACTION_MOVE) {
            uibcType = TYPE_TOUCH_MOVE;
        } else {
            return;
        }

        int count = Math.min(ev.getPointerCount(), 10);
        // WFD UIBC Generic Input Packet:
        // [0..3] UIBC header: ver(3b=0), T(1b=0), res(4b=0), cat(4b=0 Generic), res(4b=0), length(16b)
        // [4]    Generic Input Body Type (0=Down, 1=Up, 2=Move)
        // [5..6] Body Length = 1 + 5*count
        // [7]    Number of pointers
        // [8..]  Per pointer: id(1B), x(2B big-endian), y(2B big-endian)
        int bodyLen = 1 + (5 * count);
        int totalLen = 4 + 3 + bodyLen;
        final byte[] pkt = new byte[totalLen];
        pkt[0] = 0x00;
        pkt[1] = 0x00; // Input category = 0 (Generic)
        pkt[2] = (byte) ((totalLen >> 8) & 0xFF);
        pkt[3] = (byte) (totalLen & 0xFF);
        pkt[4] = (byte) uibcType;
        pkt[5] = (byte) ((bodyLen >> 8) & 0xFF);
        pkt[6] = (byte) (bodyLen & 0xFF);
        pkt[7] = (byte) count;

        int vw = mVideoW, vh = mVideoH;
        int off = 8;
        for (int i = 0; i < count; i++) {
            int pid = ev.getPointerId(i) & 0xFF;
            int x = Math.max(0, Math.min(vw - 1, Math.round((ev.getX(i) / viewWidth) * vw)));
            int y = Math.max(0, Math.min(vh - 1, Math.round((ev.getY(i) / viewHeight) * vh)));
            pkt[off++] = (byte) pid;
            pkt[off++] = (byte) ((x >> 8) & 0xFF);
            pkt[off++] = (byte) (x & 0xFF);
            pkt[off++] = (byte) ((y >> 8) & 0xFF);
            pkt[off++] = (byte) (y & 0xFF);
        }

        sendAsync(pkt);
    }

    /**
     * Sends WFD Generic Input Key Down / Key Up (Table 4-10: 5-byte body:
     * reserved(1B) + keyCode1(2B ASCII/Unicode BE) + keyCode2(2B = 0)).
     */
    public boolean sendKeyEvent(KeyEvent ev) {
        if (!mConnected || ev == null) return false;
        int action = ev.getAction();
        final int uibcType;
        if (action == KeyEvent.ACTION_DOWN) {
            uibcType = TYPE_KEY_DOWN;
        } else if (action == KeyEvent.ACTION_UP) {
            uibcType = TYPE_KEY_UP;
        } else {
            return false;
        }
        int code = mapKeyCodeToAscii(ev);
        if (code <= 0) return false;

        // Total length = 4 (UIBC header) + 3 (Generic type + bodyLen) + 5 (body) = 12
        final byte[] pkt = new byte[12];
        pkt[0] = 0x00;
        pkt[1] = 0x00;
        pkt[2] = 0x00;
        pkt[3] = 12;
        pkt[4] = (byte) uibcType;
        pkt[5] = 0x00;
        pkt[6] = 5;
        pkt[7] = 0x00; // reserved
        pkt[8] = (byte) ((code >> 8) & 0xFF);
        pkt[9] = (byte) (code & 0xFF);
        pkt[10] = 0x00;
        pkt[11] = 0x00;
        sendAsync(pkt);
        return true;
    }

    /**
     * Sends WFD Generic Input Vertical / Horizontal Scroll from trackpad or mouse wheel.
     * Table 4-12/4-13: 2-byte body with bit15=direction(0=up/right, 1=down/left),
     * bit14..12=scroll unit(0=pixel, 1=mouse notch), bit11..0=amount.
     */
    public boolean sendScrollEvent(MotionEvent ev) {
        if (!mConnected || ev == null || ev.getActionMasked() != MotionEvent.ACTION_SCROLL) return false;
        float vScroll = ev.getAxisValue(MotionEvent.AXIS_VSCROLL);
        float hScroll = ev.getAxisValue(MotionEvent.AXIS_HSCROLL);
        boolean sent = false;
        if (Math.abs(vScroll) >= 0.05f) {
            sendScrollPacket(TYPE_SCROLL_V, vScroll);
            sent = true;
        }
        if (Math.abs(hScroll) >= 0.05f) {
            sendScrollPacket(TYPE_SCROLL_H, hScroll);
            sent = true;
        }
        return sent;
    }

    private void sendScrollPacket(int type, float delta) {
        int units = Math.max(1, Math.min(4095, Math.round(Math.abs(delta) * 3f)));
        int field = (1 << 12) | (units & 0x0FFF); // unit = mouse notch (1)
        if (delta < 0f) field |= 0x8000;          // direction = down / left
        final byte[] pkt = new byte[9];
        pkt[0] = 0x00;
        pkt[1] = 0x00;
        pkt[2] = 0x00;
        pkt[3] = 9;
        pkt[4] = (byte) type;
        pkt[5] = 0x00;
        pkt[6] = 2;
        pkt[7] = (byte) ((field >> 8) & 0xFF);
        pkt[8] = (byte) (field & 0xFF);
        sendAsync(pkt);
    }

    private static int mapKeyCodeToAscii(KeyEvent ev) {
        switch (ev.getKeyCode()) {
            case KeyEvent.KEYCODE_ENTER:
            case KeyEvent.KEYCODE_NUMPAD_ENTER: return 0x000D;
            case KeyEvent.KEYCODE_DEL: return 0x0008;
            case KeyEvent.KEYCODE_TAB: return 0x0009;
            case KeyEvent.KEYCODE_ESCAPE:
            case KeyEvent.KEYCODE_BACK: return 0x001B;
            case KeyEvent.KEYCODE_FORWARD_DEL: return 0x007F;
            case KeyEvent.KEYCODE_SPACE: return 0x0020;
            default:
                int uni = ev.getUnicodeChar();
                return (uni > 0 && uni <= 0xFFFF) ? uni : 0;
        }
    }

    private void sendAsync(final byte[] pkt) {
        mExec.submit(() -> {
            try {
                OutputStream o = mOut;
                if (o != null) {
                    o.write(pkt);
                    o.flush();
                }
            } catch (Throwable t) {
                mConnected = false;
            }
        });
    }

    public void close() {
        mConnected = false;
        try { if (mSock != null) mSock.close(); } catch (Throwable ignored) {}
        mSock = null;
        mOut = null;
        mExec.shutdownNow();
    }
}
