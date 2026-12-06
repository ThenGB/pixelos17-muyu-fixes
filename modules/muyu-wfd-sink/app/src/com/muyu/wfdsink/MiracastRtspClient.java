package com.muyu.wfdsink;

import android.util.Log;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Locale;

/**
 * Complete Wi-Fi Display (Miracast R1 + R2-compatible) RTSP Primary Sink Client.
 *
 * Implements M1/M2 OPTIONS, M3 GET_PARAMETER capability advertisement (up to 1080p60 + LPCM/AAC + UIBC),
 * M4 SET_PARAMETER negotiation, M5 SETUP trigger, M6 SETUP, M7 PLAY, M8 TEARDOWN,
 * M13 IDR keyframe recovery, and M16 Keep-Alive.
 */
public final class MiracastRtspClient {
    private static final String TAG = "WfdRtspSink";

    public interface RtspListener {
        void onState(String state);
        void onNegotiated(int width, int height, int fps, boolean isLpcmAudio, int uibcPort);
        void onPlaying(String sessionId);
        void onClosed(String reason);
    }

    private final String mHost;
    private final int mPort;
    private final int mRtpPort;
    private final int mQualityPreset;
    private final boolean mEnableUibc;
    private final RtspListener mListener;

    private Socket mSocket;
    private OutputStream mOut;
    private Thread mThread;
    private volatile boolean mRunning = false;
    private volatile String mSessionUrl;
    private volatile String mSessionId;
    private int mMyCseq = 1;
    private final Object mWriteLock = new Object();

    public MiracastRtspClient(String host, int port, int rtpPort, int qualityPreset, boolean enableUibc, RtspListener listener) {
        mHost = host;
        mPort = port > 0 ? port : 7236;
        mRtpPort = rtpPort;
        mQualityPreset = qualityPreset;
        mEnableUibc = enableUibc;
        mListener = listener;
        mSessionUrl = "rtsp://" + host + "/wfd1.0/streamid=0";
    }

    public void start() {
        mRunning = true;
        mThread = new Thread(this::runLoop, "WfdRtspClient");
        mThread.start();
    }

    public void requestIdrKeyframe() {
        if (!mRunning || mOut == null || mSessionId == null) return;
        new Thread(() -> {
            try {
                String body = "wfd_idr_request\r\n";
                String req = "SET_PARAMETER rtsp://localhost/wfd1.0 RTSP/1.0\r\n" +
                    "CSeq: " + nextCseq() + "\r\n" +
                    "Session: " + mSessionId + "\r\n" +
                    "Content-Type: text/parameters\r\n" +
                    "Content-Length: " + body.length() + "\r\n\r\n" + body;
                sendRaw(req);
                Log.d(TAG, "Sent M13 wfd_idr_request");
            } catch (Throwable ignored) {}
        }, "WfdIdrReq").start();
    }

    public void stop() {
        mRunning = false;
        try {
            if (mOut != null && mSessionId != null) {
                String td = "TEARDOWN " + mSessionUrl + " RTSP/1.0\r\n" +
                    "CSeq: " + nextCseq() + "\r\n" +
                    "Session: " + mSessionId + "\r\n\r\n";
                sendRaw(td);
            }
        } catch (Throwable ignored) {}
        try { if (mSocket != null) mSocket.close(); } catch (Throwable ignored) {}
        if (mThread != null) {
            mThread.interrupt();
            mThread = null;
        }
    }

    private synchronized int nextCseq() {
        return mMyCseq++;
    }

    private void sendRaw(String s) throws IOException {
        synchronized (mWriteLock) {
            if (mOut != null) {
                mOut.write(s.getBytes(StandardCharsets.US_ASCII));
                mOut.flush();
            }
        }
    }

    private void runLoop() {
        String closeReason = "Disconnected";
        try {
            mListener.onState("Connecting RTSP " + mHost + ":" + mPort + "...");
            Socket sock = connectWithRetry();
            if (sock == null || !mRunning) {
                mListener.onClosed("Unable to reach Source RTSP (" + mHost + ":" + mPort + ")");
                return;
            }
            mSocket = sock;
            mSocket.setTcpNoDelay(true);
            mSocket.setSoTimeout(65000); // Allow generous keep-alive interval
            InputStream in = mSocket.getInputStream();
            mOut = mSocket.getOutputStream();

            mListener.onState("Negotiating Miracast (M1-M7)...");
            while (mRunning) {
                String msg = readRtspMessage(in);
                if (msg == null) {
                    closeReason = "Source closed connection";
                    break;
                }
                handleMessage(msg);
            }
        } catch (SocketTimeoutException e) {
            closeReason = "RTSP timeout";
        } catch (Throwable t) {
            if (mRunning) {
                Log.w(TAG, "RTSP loop error: " + t.getMessage());
                closeReason = "RTSP error: " + t.getMessage();
            }
        } finally {
            mRunning = false;
            try { if (mSocket != null) mSocket.close(); } catch (Throwable ignored) {}
            mListener.onClosed(closeReason);
        }
    }

    private Socket connectWithRetry() {
        int[] ports = (mPort == 7236) ? new int[]{7236} : new int[]{mPort, 7236};
        long deadline = System.currentTimeMillis() + 12000;
        while (mRunning && System.currentTimeMillis() < deadline) {
            for (int p : ports) {
                if (!mRunning) return null;
                try {
                    Socket s = new Socket();
                    s.connect(new InetSocketAddress(mHost, p), 1200);
                    Log.i(TAG, "Connected RTSP TCP to " + mHost + ":" + p);
                    return s;
                } catch (IOException ignored) {}
            }
            try { Thread.sleep(250); } catch (InterruptedException e) { return null; }
        }
        return null;
    }

    private void handleMessage(String msg) throws IOException {
        int crlf = msg.indexOf("\r\n");
        if (crlf <= 0) return;
        String firstLine = msg.substring(0, crlf).trim();
        String cseq = getHeader(msg, "CSeq");
        if (cseq == null) cseq = "1";

        if (firstLine.startsWith("OPTIONS ")) {
            // M1 from Source -> reply 200 OK, then send M2 OPTIONS
            String r1 = "RTSP/1.0 200 OK\r\n" +
                "CSeq: " + cseq + "\r\n" +
                "Public: org.wfa.wfd1.0, GET_PARAMETER, SET_PARAMETER\r\n\r\n";
            sendRaw(r1);
            String m2 = "OPTIONS * RTSP/1.0\r\n" +
                "CSeq: " + nextCseq() + "\r\n" +
                "Require: org.wfa.wfd1.0\r\n\r\n";
            sendRaw(m2);
        } else if (firstLine.startsWith("GET_PARAMETER ")) {
            // Either M3 capability query OR M16 empty-body keep-alive!
            int bodyStart = msg.indexOf("\r\n\r\n");
            String reqBody = bodyStart >= 0 ? msg.substring(bodyStart + 4).trim() : "";
            if (reqBody.isEmpty()) {
                // M16 Keep-Alive!
                sendRaw("RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\n\r\n");
                return;
            }
            String respBody = buildM3ResponseBody(reqBody);
            String r3 = "RTSP/1.0 200 OK\r\n" +
                "CSeq: " + cseq + "\r\n" +
                "Content-Type: text/parameters\r\n" +
                "Content-Length: " + respBody.length() + "\r\n\r\n" + respBody;
            sendRaw(r3);
        } else if (firstLine.startsWith("SET_PARAMETER ")) {
            int bodyStart = msg.indexOf("\r\n\r\n");
            String body = bodyStart >= 0 ? msg.substring(bodyStart + 4) : "";
            parseM4OrTrigger(body);
            sendRaw("RTSP/1.0 200 OK\r\nCSeq: " + cseq + "\r\n\r\n");

            if (body.contains("wfd_trigger_method")) {
                String lower = body.toLowerCase(Locale.US);
                if (lower.contains("setup")) {
                    String m6 = "SETUP " + mSessionUrl + " RTSP/1.0\r\n" +
                        "CSeq: " + nextCseq() + "\r\n" +
                        "Transport: RTP/AVP/UDP;unicast;client_port=" + mRtpPort + "\r\n\r\n";
                    sendRaw(m6);
                } else if (lower.contains("teardown")) {
                    mRunning = false;
                } else if (lower.contains("play") && mSessionId != null) {
                    sendPlay();
                }
            }
        } else if (firstLine.startsWith("RTSP/1.0 200")) {
            String sess = getHeader(msg, "Session");
            if (sess != null && mSessionId == null) {
                int semi = sess.indexOf(';');
                mSessionId = (semi > 0 ? sess.substring(0, semi) : sess).trim();
                sendPlay();
                mListener.onPlaying(mSessionId);
            }
        }
    }

    private void sendPlay() throws IOException {
        String m7 = "PLAY " + mSessionUrl + " RTSP/1.0\r\n" +
            "CSeq: " + nextCseq() + "\r\n" +
            "Session: " + mSessionId + "\r\n\r\n";
        sendRaw(m7);
    }

    private String buildM3ResponseBody(String reqBody) {
        StringBuilder sb = new StringBuilder();
        String lower = reqBody.toLowerCase(Locale.US);

        // Video format bitmap based on quality preset:
        // CEA bits: bit0=640x480p60, bit5=720p30, bit6=720p60, bit7=1080p30, bit8=1080p60
        // 0001DFFF = all CEA up to 1080p60 (bit 8 = 0x100 included!)
        // 0001DEFF = all CEA up to 1080p30 (bit 7 = 0x80)
        // 00000061 = 720p60 + 720p30 + 480p60
        String ceaMask, vesaMask, hhMask, profileMask, levelMask;
        if (mQualityPreset == SinkPrefs.QUALITY_720P60) {
            ceaMask = "00000061";
            vesaMask = "0000000F";
            hhMask = "00000FFF";
            profileMask = "02"; // Constrained High
            levelMask = "04";   // Level 4.1
        } else if (mQualityPreset == SinkPrefs.QUALITY_1080P30) {
            ceaMask = "0001DEFF";
            vesaMask = "053C7FFF";
            hhMask = "00000FFF";
            profileMask = "02";
            levelMask = "04";
        } else {
            // QUALITY_1080P60 (Best): H.264 Constrained Baseline + High, Level 4.2 (0x08), up to 1080p60!
            ceaMask = "0001DFFF";
            vesaMask = "053C7FFF";
            hhMask = "00000FFF";
            profileMask = "03"; // CBP + CHP
            levelMask = "08";   // Level 4.2 (supports 1080p60 cleanly!)
        }

        if (lower.contains("wfd_video_formats")) {
            sb.append("wfd_video_formats: 00 00 ")
              .append(profileMask).append(' ').append(levelMask).append(' ')
              .append(ceaMask).append(' ').append(vesaMask).append(' ').append(hhMask)
              .append(" 00 0000 0000 00 none none\r\n");
        }
        if (lower.contains("wfd2_video_formats")) {
            // Wi-Fi Display R2: advertise H.264 (01) + H.265/HEVC Main (02) up to 1080p60
            sb.append("wfd2_video_formats: 00 00 01 ")
              .append(profileMask).append(' ').append(levelMask).append(' ')
              .append(ceaMask).append(' ').append(vesaMask).append(' ').append(hhMask)
              .append(" 00 0000 0000 00 none none, 02 01 04 ")
              .append(ceaMask).append(' ').append(vesaMask).append(' ').append(hhMask)
              .append(" 00 0000 0000 00 none none\r\n");
        }
        if (lower.contains("wfd_audio_codecs")) {
            sb.append("wfd_audio_codecs: LPCM 00000003 00, AAC 00000001 00\r\n");
        }
        if (lower.contains("wfd_client_rtp_ports")) {
            sb.append("wfd_client_rtp_ports: RTP/AVP/UDP;unicast ").append(mRtpPort).append(" 0 mode=play\r\n");
        }
        if (lower.contains("wfd_content_protection")) {
            sb.append("wfd_content_protection: none\r\n");
        }
        if (lower.contains("wfd_coupled_sink")) {
            sb.append("wfd_coupled_sink: 00 none\r\n");
        }
        if (lower.contains("wfd_uibc_capability")) {
            if (mEnableUibc) {
                sb.append("wfd_uibc_capability: input_category_list=GENERIC; generic_cap_list=Mouse, Keyboard, SingleTouch, MultiTouch; hidc_cap_list=none; port=none\r\n");
            } else {
                sb.append("wfd_uibc_capability: none\r\n");
            }
        }
        if (lower.contains("wfd_standby_resume_capability")) {
            sb.append("wfd_standby_resume_capability: supported\r\n");
        }
        if (lower.contains("wfd_3d_video_formats")) {
            sb.append("wfd_3d_video_formats: none\r\n");
        }
        if (lower.contains("wfd_display_edid")) {
            sb.append("wfd_display_edid: none\r\n");
        }
        if (lower.contains("wfd_connector_type")) {
            sb.append("wfd_connector_type: 05\r\n");
        }
        if (lower.contains("wfd_i2c")) {
            sb.append("wfd_I2C: none\r\n");
        }
        return sb.toString();
    }

    private void parseM4OrTrigger(String body) {
        int width = 1920, height = 1080, fps = 60;
        boolean isLpcm = false;
        int uibcPort = 0;
        boolean sawFormats = false;

        for (String rawLine : body.split("\r\n")) {
            String line = rawLine.trim();
            String low = line.toLowerCase(Locale.US);
            if (low.startsWith("wfd_presentation_url:")) {
                String[] parts = line.substring(21).trim().split("\\s+");
                if (parts.length > 0 && !parts[0].equalsIgnoreCase("none") && parts[0].startsWith("rtsp://")) {
                    mSessionUrl = parts[0];
                }
            } else if (low.startsWith("wfd_audio_codecs:")) {
                isLpcm = low.contains("lpcm");
                sawFormats = true;
            } else if (low.startsWith("wfd_video_formats:") || low.startsWith("wfd2_video_formats:")) {
                sawFormats = true;
                int colon = line.indexOf(':');
                String[] parts = line.substring(colon + 1).trim().split("\\s+");
                int ceaIdx = low.startsWith("wfd2_") ? 5 : 4;
                if (parts.length > ceaIdx + 1) {
                    long cea = parseHex(parts[ceaIdx]);
                    long vesa = parseHex(parts[ceaIdx + 1]);
                    if ((cea & 0x0100L) != 0) { width = 1920; height = 1080; fps = 60; }
                    else if ((cea & 0x0080L) != 0) { width = 1920; height = 1080; fps = 30; }
                    else if ((cea & 0x0040L) != 0) { width = 1280; height = 720; fps = 60; }
                    else if ((cea & 0x0020L) != 0) { width = 1280; height = 720; fps = 30; }
                    else if ((cea & 0x0001L) != 0) { width = 640; height = 480; fps = 60; }
                    else if (vesa != 0) { width = 1920; height = 1080; fps = 60; }
                }
            } else if (low.startsWith("wfd_uibc_capability:")) {
                int pi = low.indexOf("port=");
                if (pi >= 0) {
                    String pStr = line.substring(pi + 5).trim().split("[;\\s]+")[0];
                    try { uibcPort = Integer.parseInt(pStr); } catch (Exception ignored) {}
                }
            }
        }
        if (sawFormats) {
            Log.i(TAG, "Negotiated M4: " + width + "x" + height + "@" + fps + " audio=" + (isLpcm ? "LPCM" : "AAC") + " uibcPort=" + uibcPort);
            mListener.onNegotiated(width, height, fps, isLpcm, uibcPort);
        }
    }

    private static long parseHex(String s) {
        try { return Long.parseLong(s.trim(), 16); } catch (Exception e) { return 0L; }
    }

    private static String getHeader(String msg, String name) {
        for (String line : msg.split("\r\n")) {
            int idx = line.indexOf(':');
            if (idx > 0 && line.substring(0, idx).trim().equalsIgnoreCase(name)) {
                return line.substring(idx + 1).trim();
            }
        }
        return null;
    }

    private static String readRtspMessage(InputStream in) throws IOException {
        ByteArrayOutputStream hdr = new ByteArrayOutputStream();
        byte[] sep = {'\r', '\n', '\r', '\n'};
        int matched = 0;
        while (true) {
            int b = in.read();
            if (b < 0) return hdr.size() > 0 ? hdr.toString("US-ASCII") : null;
            hdr.write(b);
            if (b == sep[matched]) {
                if (++matched == 4) break;
            } else {
                matched = (b == sep[0]) ? 1 : 0;
            }
            if (hdr.size() > 16384) throw new IOException("RTSP header too large");
        }
        String h = hdr.toString("US-ASCII");
        String cl = getHeader(h, "Content-Length");
        if (cl != null) {
            int len = 0;
            try { len = Integer.parseInt(cl.trim()); } catch (Exception ignored) {}
            if (len > 0 && len < 65536) {
                byte[] body = new byte[len];
                int off = 0;
                while (off < len) {
                    int r = in.read(body, off, len - off);
                    if (r < 0) break;
                    off += r;
                }
                return h + new String(body, 0, off, StandardCharsets.US_ASCII);
            }
        }
        return h;
    }
}
