package com.muyu.sunshine.daemon;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Full Moonlight / Sunshine RTSP/1.0 TCP Server (Port 48010).
 * Implements OPTIONS, DESCRIBE, SETUP (audio/video/control), ANNOUNCE, and PLAY.
 */
public final class RtspServer {
    public interface SessionProvider {
        SunshineHostDaemon.LaunchSession getPendingSession();
        void onRtspPlay(SunshineHostDaemon.LaunchSession session, CapturePipeline.StreamParams params);
    }

    private final int mRtspPort;
    private final int mVideoPort;
    private final int mAudioPort;
    private final int mControlPort;
    private final SessionProvider mProvider;

    private volatile boolean mRunning = false;
    private ServerSocket mServer;
    private Thread mAcceptThread;

    public RtspServer(int rtspPort, int videoPort, int audioPort, int controlPort, SessionProvider provider) {
        mRtspPort = rtspPort;
        mVideoPort = videoPort;
        mAudioPort = audioPort;
        mControlPort = controlPort;
        mProvider = provider;
    }

    public synchronized void start() throws IOException {
        if (mRunning) return;
        mServer = new ServerSocket();
        mServer.setReuseAddress(true);
        mServer.bind(new InetSocketAddress(mRtspPort));
        mRunning = true;
        mAcceptThread = new Thread(this::acceptLoop, "MuyuSunshineRtsp");
        mAcceptThread.setDaemon(true);
        mAcceptThread.start();
    }

    public synchronized void stop() {
        mRunning = false;
        try { if (mServer != null) mServer.close(); } catch (Throwable ignored) {}
        mServer = null;
        if (mAcceptThread != null) { mAcceptThread.interrupt(); mAcceptThread = null; }
    }

    private void acceptLoop() {
        while (mRunning) {
            try {
                Socket s = mServer.accept();
                Thread t = new Thread(() -> handleClient(s), "RtspClient");
                t.setDaemon(true);
                t.start();
            } catch (Throwable t) {
                if (mRunning) System.err.println("[RtspServer] accept warn: " + t.getMessage());
            }
        }
    }

    private void handleClient(Socket sock) {
        try (Socket s = sock) {
            s.setTcpNoDelay(true);
            s.setSoTimeout(15000);
            InputStream in = s.getInputStream();
            OutputStream out = s.getOutputStream();

            String msg = readRtspMessage(in);
            if (msg == null) return;
            handleOneRequest(msg, out);
        } catch (Throwable t) {
            System.err.println("[RtspServer] client err: " + t.getMessage());
        }
    }

    private void handleOneRequest(String msg, OutputStream out) throws IOException {
        int lineEnd = msg.indexOf("\r\n");
        if (lineEnd <= 0) return;
        String first = msg.substring(0, lineEnd).trim();
        String[] parts = first.split("\\s+");
        if (parts.length < 2) return;
        String method = parts[0].toUpperCase(Locale.US);
        String target = parts[1];
        String cseq = getHeader(msg, "CSeq");
        if (cseq == null) cseq = "1";

        SunshineHostDaemon.LaunchSession sess = mProvider.getPendingSession();
        if (sess == null) {
            sendResponse(out, 404, "Not Found", cseq, Collections.emptyMap(), "");
            return;
        }

        Map<String, String> extraHdrs = new LinkedHashMap<>();
        String body = "";

        if ("OPTIONS".equals(method)) {
            // Simple 200 OK
        } else if ("DESCRIBE".equals(method)) {
            StringBuilder sdp = new StringBuilder();
            // Feature flags: ML_FF_FEC_STATUS (0x01) | ML_FF_SESSION_ID_V1 (0x02) = 3
            sdp.append("a=x-ss-general.featureFlags:3\r\n");
            // Support Control V2 (1) + Video (2) + Audio (4) = 7; request Control V2 (1) by default
            sdp.append("a=x-ss-general.encryptionSupported:7\r\n");
            sdp.append("a=x-ss-general.encryptionRequested:1\r\n");
            // Advertise HEVC support (Moonlight checks exact string `sprop-parameter-sets=AAAAAU`)
            sdp.append("sprop-parameter-sets=AAAAAU\r\n");
            sdp.append("a=fmtp:97 surround-params=21101\r\n");
            body = sdp.toString();
        } else if ("SETUP".equals(method)) {
            extraHdrs.put("Session", "DEADBEEFCAFE;timeout = 90");
            if (target.contains("audio")) {
                extraHdrs.put("Transport", "server_port=" + mAudioPort);
                extraHdrs.put("X-SS-Ping-Payload", sess.avPingPayloadStr);
            } else if (target.contains("video")) {
                extraHdrs.put("Transport", "server_port=" + mVideoPort);
                extraHdrs.put("X-SS-Ping-Payload", sess.avPingPayloadStr);
            } else if (target.contains("control")) {
                extraHdrs.put("Transport", "server_port=" + mControlPort);
                extraHdrs.put("X-SS-Connect-Data", String.valueOf(sess.controlConnectData));
            } else {
                sendResponse(out, 404, "Not Found", cseq, Collections.emptyMap(), "");
                return;
            }
        } else if ("ANNOUNCE".equals(method)) {
            int bStart = msg.indexOf("\r\n\r\n");
            String reqBody = bStart >= 0 ? msg.substring(bStart + 4) : "";
            parseAnnounceSdp(reqBody, sess.params);
        } else if ("PLAY".equals(method)) {
            mProvider.onRtspPlay(sess, sess.params);
        } else {
            sendResponse(out, 404, "Not Found", cseq, Collections.emptyMap(), "");
            return;
        }

        sendResponse(out, 200, "OK", cseq, extraHdrs, body);
    }

    private static void parseAnnounceSdp(String sdp, CapturePipeline.StreamParams p) {
        Map<String, String> kv = new HashMap<>();
        for (String line : sdp.split("\r?\n")) {
            String l = line.trim();
            if (l.startsWith("a=")) {
                int c = l.indexOf(':');
                if (c > 2) kv.put(l.substring(2, c).trim(), l.substring(c + 1).trim());
            }
        }
        int w = parseInt(kv.get("x-nv-video[0].clientViewportWd"), p.width);
        int h = parseInt(kv.get("x-nv-video[0].clientViewportHt"), p.height);
        int fps = parseInt(kv.get("x-nv-video[0].maxFPS"), p.fps);
        int pkt = parseInt(kv.get("x-nv-video[0].packetSize"), p.packetSize);
        int br = parseInt(kv.get("x-nv-vqos[0].bw.maximumBitrateKbps"),
                parseInt(kv.get("x-nv-video[0].initialBitrateKbps"), p.bitrateKbps));
        int bitStreamFmt = parseInt(kv.get("x-nv-vqos[0].bitStreamFormat"), 0); // 0=H264, 1=HEVC, 2=AV1
        int dynRange = parseInt(kv.get("x-nv-video[0].dynamicRangeMode"), 0);   // 1=HDR10
        int cscMode = parseInt(kv.get("x-nv-video[0].encoderCscMode"), -1);     // 0/1=601, 2/3=709, 4/5=2020
        int encEnabled = parseInt(kv.get("x-ss-general.encryptionEnabled"), 1);
        int hqAudio = parseInt(kv.get("x-nv-aqos.packetDuration"), 5);

        if (w >= 640 && w <= 4096) p.width = w;
        if (h >= 480 && h <= 4096) p.height = h;
        if (fps >= 24 && fps <= 144) p.fps = fps;
        if (pkt >= 512 && pkt <= 1392) p.packetSize = pkt;
        if (br >= 1000 && br <= 100000) p.bitrateKbps = br;
        p.useHevc = (bitStreamFmt == 1);
        p.useHdr10 = (bitStreamFmt == 1 && dynRange == 1);
        p.clientCscMode = cscMode;
        p.encFlags = encEnabled;
        p.audioBitrate = (p.bitrateKbps >= 15000 && hqAudio <= 5) ? 192000 : 128000;

        System.out.println("[RtspServer] ANNOUNCE negotiated: " + p.width + "x" + p.height + "@" + p.fps
                + "fps br=" + p.bitrateKbps + "kbps codec=" + (p.useHevc ? (p.useHdr10 ? "HEVC-HDR10" : "HEVC") : "H264")
                + " pkt=" + p.packetSize + " enc=0x" + Integer.toHexString(p.encFlags));
    }

    private static void sendResponse(OutputStream out, int code, String reason, String cseq,
                                     Map<String, String> headers, String body) throws IOException {
        byte[] bodyBytes = body != null ? body.getBytes(StandardCharsets.UTF_8) : new byte[0];
        StringBuilder sb = new StringBuilder();
        sb.append("RTSP/1.0 ").append(code).append(' ').append(reason).append("\r\n");
        sb.append("CSeq: ").append(cseq).append("\r\n");
        for (Map.Entry<String, String> e : headers.entrySet()) {
            sb.append(e.getKey()).append(": ").append(e.getValue()).append("\r\n");
        }
        if (bodyBytes.length > 0) {
            sb.append("Content-Length: ").append(bodyBytes.length).append("\r\n");
        }
        sb.append("\r\n");
        out.write(sb.toString().getBytes(StandardCharsets.US_ASCII));
        if (bodyBytes.length > 0) out.write(bodyBytes);
        out.flush();
    }

    private static String getHeader(String msg, String name) {
        for (String line : msg.split("\r\n")) {
            int i = line.indexOf(':');
            if (i > 0 && line.substring(0, i).trim().equalsIgnoreCase(name)) {
                return line.substring(i + 1).trim();
            }
        }
        return null;
    }

    private static int parseInt(String s, int def) {
        if (s == null) return def;
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    private static String readRtspMessage(InputStream in) throws IOException {
        ByteArrayOutputStream hdr = new ByteArrayOutputStream();
        byte[] sep = {'\r', '\n', '\r', '\n'};
        int m = 0;
        while (true) {
            int b = in.read();
            if (b < 0) return hdr.size() > 0 ? hdr.toString("US-ASCII") : null;
            hdr.write(b);
            if (b == sep[m]) {
                if (++m == 4) break;
            } else {
                m = (b == sep[0]) ? 1 : 0;
            }
            if (hdr.size() > 16384) throw new IOException("RTSP header overflow");
        }
        String h = hdr.toString("US-ASCII");
        String cl = getHeader(h, "Content-Length");
        if (cl != null) {
            int len = parseInt(cl, 0);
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
