package com.muyu.sunshine.daemon;

import android.content.Context;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.drawable.Drawable;
import android.os.Looper;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.security.cert.Certificate;
import java.security.cert.CertificateFactory;
import java.security.cert.X509Certificate;
import java.util.*;
import java.util.concurrent.*;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;
import javax.net.ssl.*;

/**
 * Muyu Sunshine GameStream Host Daemon (root app_process) for Xiaomi Pad 7 Pro (muyu, SM8635).
 *
 * Ports:
 *  - HTTP  47989: Moonlight GameStream discovery, /serverinfo, 5-phase /pair
 *  - HTTPS 47984: Mutual-TLS /serverinfo, /applist, /appasset, /launch, /resume, /cancel, /unpair
 *  - RTSP  48010: Moonlight RTSP/1.0 TCP negotiation
 *  - UDP   47998: Hardware HEVC/H.264 RTP + ARM64 NEON Reed-Solomon FEC + AES-GCM video
 *  - UDP   47999: Official Moonlight ENet Control V2 + /dev/uinput Xbox 360 / Mouse / Touch / Keyboard
 *  - UDP   48000: Internal 48kHz AudioPolicy capture + NEON Opus 5ms + AES-CBC + Audio RS-FEC
 *  - HTTP  127.0.0.1:47991: Local Control API for MuyuSunshineHost Material 3 app & QS Tile
 */
public final class SunshineHostDaemon {
    public static final int PORT_HTTP    = 47989;
    public static final int PORT_HTTPS   = 47984;
    public static final int PORT_RTSP    = 48010;
    public static final int PORT_VIDEO   = 47998;
    public static final int PORT_CONTROL = 47999;
    public static final int PORT_AUDIO   = 48000;
    public static final int PORT_LOCAL   = 47991;

    private static final File DATA_DIR = new File("/data/adb/muyu_sunshine");
    private static final File CONFIG_FILE = new File(DATA_DIR, "config.json");
    private static final String NATIVE_LIB_PATH = "/data/local/tmp/libmuyu_sunshine.so";

    public static final class LaunchSession {
        public final int appId;
        public final byte[] aesKey;
        public final int avRiKeyId;
        public final byte[] avPingPayload;
        public final String avPingPayloadStr;
        public final int controlConnectData;
        public final CapturePipeline.StreamParams params;

        public LaunchSession(int appId, byte[] aesKey, int avRiKeyId, CapturePipeline.StreamParams params) {
            this.appId = appId;
            this.aesKey = aesKey;
            this.avRiKeyId = avRiKeyId;
            this.params = params;
            SecureRandom rnd = new SecureRandom();
            this.avPingPayload = new byte[16];
            String chars = "ABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789";
            StringBuilder sb = new StringBuilder(16);
            for (int i = 0; i < 16; i++) {
                char c = chars.charAt(rnd.nextInt(chars.length()));
                sb.append(c);
                this.avPingPayload[i] = (byte) c;
            }
            this.avPingPayloadStr = sb.toString();
            this.controlConnectData = 100000 + rnd.nextInt(900000000);
        }
    }

    private static final class PairingState {
        String clientUid;
        String clientName;
        String clientIp;
        X509Certificate clientCert;
        String clientCertPem;
        byte[] salt;
        byte[] aesKey;
        byte[] serverSecret;
        byte[] serverChallenge;
        byte[] clientHash;
        CountDownLatch pinLatch = new CountDownLatch(1);
        volatile String submittedPin = null;
        volatile boolean cancelled = false;
    }

    private static final class AppEntry {
        final int id;
        final String title;
        final String pkg; // empty for Tablet Desktop
        AppEntry(int id, String title, String pkg) { this.id = id; this.title = title; this.pkg = pkg; }
    }

    private static Context sCtx;
    private static CertStore sCerts;
    private static NativeStreamEngine sNative;
    private static CapturePipeline sCapture;
    private static MdnsAdvertiser sMdns;
    private static RtspServer sRtsp;

    private static ServerSocket sHttpServer;
    private static SSLServerSocket sHttpsServer;
    private static Thread sHttpThread;
    private static Thread sHttpsThread;
    private static final ExecutorService sPool = Executors.newCachedThreadPool();

    // Runtime state & user config
    private static volatile boolean sHostEnabled = false;
    private static volatile String sHostName = "Xiaomi Pad 7 Pro";
    private static volatile int sMaxFps = 120;
    private static volatile int sFecPct = 20;
    private static volatile boolean sMuteLocalAudio = true;
    private static volatile boolean sTurnOffScreen = false;
    private static volatile boolean sAutoStartOnBoot = true;
    private static volatile boolean sAutoPairEnabled = false;
    private static volatile String sFixedAutoPin = "1234";
    private static volatile boolean sGamesOnVirtualDisplay = true; // Launch Moonlight games on exact-aspect 2nd Virtual Display!
    private static volatile String sVdResolution = "auto";         // "auto" or "WxH" (e.g. "2560x1440")
    private static volatile int sVdRefreshRate = 0;                // 0=Auto (client), or 60/90/120/144
    private static volatile String sVdColorMode = "auto";          // "auto", "sdr_709", "sdr_full", "vivid_p3", "hdr10"
    private static volatile int sVdDpi = 0;                        // 0=Auto, or 160..480

    private static volatile PairingState sActivePair = null;
    private static volatile LaunchSession sActiveSession = null;
    private static volatile int sCurrentAppId = 0;
    private static volatile String sConnectedClientIp = "";
    private static volatile String sLastStatusNote = "Ready";

    private static final Object sStateLock = new Object();

    public static void main(String[] args) {
        try {
            System.out.println("=== MuyuSunshineHostDaemon v1.2.0 starting (SM8635 Ultra-Low-Latency + External 2nd Screen VD) ===");
            Looper.prepareMainLooper();

            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object at = atCls.getMethod("systemMain").invoke(null);
            sCtx = (Context) atCls.getMethod("getSystemContext").invoke(at);

            if (!DATA_DIR.exists()) DATA_DIR.mkdirs();
            loadConfig();

            boolean jniOk = NativeStreamEngine.load(NATIVE_LIB_PATH);
            System.out.println("Native libmuyu_sunshine.so loaded=" + jniOk);

            sCerts = new CertStore(new File(DATA_DIR, "certs"));
            sCerts.init();

            sNative = new NativeStreamEngine(new NativeStreamEngine.Callback() {
                @Override public void onIdrRequested() {
                    if (sCapture != null) sCapture.requestIdrNow();
                }
                @Override public void onClientConnected(String clientIp) {
                    sConnectedClientIp = clientIp != null ? clientIp : "";
                    sLastStatusNote = "Streaming to " + sConnectedClientIp;
                }
                @Override public void onClientDisconnected() {
                    sConnectedClientIp = "";
                    sLastStatusNote = "Client disconnected";
                    // Stop asynchronously off ENet control thread so pthread_join never self-joins!
                    sPool.submit(SunshineHostDaemon::stopActiveStream);
                }
            });
            sCapture = new CapturePipeline(sCtx, sNative);

            if (sAutoStartOnBoot) {
                startHostServers();
            }

            // Local Control Server on 127.0.0.1:47991 (0% idle CPU blocking accept)
            Thread localThr = new Thread(SunshineHostDaemon::runLocalControlServer, "SunshineLocalApi");
            localThr.setDaemon(true);
            localThr.start();

            System.out.println("MuyuSunshineHostDaemon ready (enabled=" + sHostEnabled + ", ip=" + MdnsAdvertiser.getLocalIpv4String() + ")");
            Looper.loop();
        } catch (Throwable t) {
            System.err.println("[SunshineHostDaemon] FATAL: " + t);
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    // ==================== Host Server Lifecycle ====================

    private static synchronized void startHostServers() {
        if (sHostEnabled) return;
        try {
            sHttpServer = new ServerSocket();
            sHttpServer.setReuseAddress(true);
            sHttpServer.bind(new InetSocketAddress(PORT_HTTP));

            SSLServerSocketFactory ssf = sCerts.getSslContext().getServerSocketFactory();
            sHttpsServer = (SSLServerSocket) ssf.createServerSocket();
            sHttpsServer.setReuseAddress(true);
            sHttpsServer.setWantClientAuth(true);
            sHttpsServer.bind(new InetSocketAddress(PORT_HTTPS));

            sRtsp = new RtspServer(PORT_RTSP, PORT_VIDEO, PORT_AUDIO, PORT_CONTROL, new RtspServer.SessionProvider() {
                @Override public LaunchSession getPendingSession() { return sActiveSession; }
                @Override public void onRtspPlay(LaunchSession sess, CapturePipeline.StreamParams params) {
                    startStreamingNow(sess, params);
                }
            });
            sRtsp.start();

            sMdns = new MdnsAdvertiser(sHostName, PORT_HTTP);
            sMdns.start();

            sHostEnabled = true;
            sLastStatusNote = "Waiting for Moonlight (" + MdnsAdvertiser.getLocalIpv4String() + ")";

            sHttpThread = new Thread(() -> acceptHttpLoop(sHttpServer, false), "SunshineHttp");
            sHttpThread.setDaemon(true);
            sHttpThread.start();

            sHttpsThread = new Thread(() -> acceptHttpLoop(sHttpsServer, true), "SunshineHttps");
            sHttpsThread.setDaemon(true);
            sHttpsThread.start();

            System.out.println("[SunshineHost] Servers UP on HTTP:" + PORT_HTTP + " HTTPS:" + PORT_HTTPS + " RTSP:" + PORT_RTSP);
        } catch (Throwable t) {
            System.err.println("[SunshineHost] startHostServers err: " + t);
            sLastStatusNote = "Start failed: " + t.getMessage();
            stopHostServers();
        }
    }

    private static synchronized void stopHostServers() {
        sHostEnabled = false;
        stopActiveStream();
        if (sActivePair != null) {
            sActivePair.cancelled = true;
            sActivePair.pinLatch.countDown();
            sActivePair = null;
        }
        if (sMdns != null) { sMdns.stop(); sMdns = null; }
        if (sRtsp != null) { sRtsp.stop(); sRtsp = null; }
        try { if (sHttpServer != null) sHttpServer.close(); } catch (Throwable ignored) {}
        try { if (sHttpsServer != null) sHttpsServer.close(); } catch (Throwable ignored) {}
        sHttpServer = null;
        sHttpsServer = null;
        sLastStatusNote = "Host stopped";
        System.out.println("[SunshineHost] Servers stopped cleanly (0% idle)");
    }

    private static void startStreamingNow(LaunchSession sess, CapturePipeline.StreamParams p) {
        synchronized (sStateLock) {
            p.fps = Math.max(30, Math.min(sMaxFps, p.fps));
            p.fecPercentage = sFecPct;
            p.muteLocalAudio = sMuteLocalAudio && p.muteLocalAudio;
            p.turnOffLocalScreen = sTurnOffScreen;

            // Decide Mirror (Display 0) vs Independent 2nd Screen Virtual Display!
            //   ID 1 = Always Mirror Display 0
            //   ID 2 = Always Independent 2nd Screen Virtual Display
            //   ID 100+ (Games) = Respects sGamesOnVirtualDisplay setting!
            p.useVirtualDisplay = (sess.appId == 2) || (sess.appId >= 100 && sGamesOnVirtualDisplay);
            applyVdConfigToParams(p);

            boolean nativeOk = sNative.startSession(
                    PORT_VIDEO, PORT_AUDIO, PORT_CONTROL,
                    sess.aesKey, sess.avRiKeyId,
                    sess.avPingPayload, sess.controlConnectData,
                    p.packetSize, p.fecPercentage, p.encFlags, p.audioBitrate);
            if (!nativeOk) {
                System.err.println("[SunshineHost] NativeStreamEngine failed to start!");
                return;
            }
            if (!sCapture.start(p)) {
                System.err.println("[SunshineHost] CapturePipeline failed to start!");
                sNative.stopSession();
                return;
            }

            // Now that the VirtualDisplay exists (displayId > 0 if 2nd Screen!), launch Desktop/Game directly onto it!
            int targetDisplayId = sCapture.getActiveDisplayId();
            launchAppOnDisplay(sess.appId, targetDisplayId);

            sLastStatusNote = sCapture.getActiveDisplayLabel() + " • " + sCapture.getEffectiveFps() + "fps "
                    + (p.useHevc || "hdr10".equals(p.vdColorMode) || "vivid_p3".equals(p.vdColorMode)
                        ? ("HEVC " + sCapture.getEffectiveColorLabel()) : ("H.264 " + sCapture.getEffectiveColorLabel()));
        }
    }

    private static void stopActiveStream() {
        synchronized (sStateLock) {
            if (sCapture != null) sCapture.stop();
            if (sNative != null) sNative.stopSession();
            sActiveSession = null;
            sCurrentAppId = 0;
            sConnectedClientIp = "";
            if (sHostEnabled) sLastStatusNote = "Waiting for Moonlight (" + MdnsAdvertiser.getLocalIpv4String() + ")";
        }
    }

    // ==================== GameStream HTTP (47989) & HTTPS (47984) ====================

    private static void acceptHttpLoop(ServerSocket srv, boolean isHttps) {
        while (sHostEnabled && srv != null && !srv.isClosed()) {
            try {
                Socket s = srv.accept();
                sPool.submit(() -> handleNvHttpClient(s, isHttps));
            } catch (Throwable t) {
                if (sHostEnabled) System.err.println("[NvHttp] accept err (" + (isHttps ? "HTTPS" : "HTTP") + "): " + t.getMessage());
            }
        }
    }

    private static void handleNvHttpClient(Socket sock, boolean isHttps) {
        try (Socket s = sock) {
            s.setTcpNoDelay(true);
            s.setSoTimeout(120000); // Allow time for user to enter 4-digit pairing PIN!

            X509Certificate peerCert = null;
            if (isHttps && s instanceof SSLSocket) {
                SSLSocket ssl = (SSLSocket) s;
                ssl.startHandshake();
                try {
                    Certificate[] chain = ssl.getSession().getPeerCertificates();
                    if (chain != null && chain.length > 0 && chain[0] instanceof X509Certificate) {
                        peerCert = (X509Certificate) chain[0];
                    }
                } catch (SSLPeerUnverifiedException ignored) {}
            }

            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.ISO_8859_1));
            String reqLine = in.readLine();
            if (reqLine == null || reqLine.isEmpty()) return;
            String hdr;
            while ((hdr = in.readLine()) != null && !hdr.isEmpty()) {}

            String[] parts = reqLine.split(" ");
            String rawTarget = parts.length >= 2 ? parts[1] : "/";
            String path = rawTarget;
            Map<String, String> q = new HashMap<>();
            int qi = rawTarget.indexOf('?');
            if (qi >= 0) {
                path = rawTarget.substring(0, qi);
                for (String kv : rawTarget.substring(qi + 1).split("&")) {
                    int eq = kv.indexOf('=');
                    if (eq > 0) {
                        q.put(URLDecoder.decode(kv.substring(0, eq), "UTF-8"),
                              URLDecoder.decode(kv.substring(eq + 1), "UTF-8"));
                    }
                }
            }

            String clientIp = s.getInetAddress() != null ? s.getInetAddress().getHostAddress() : "";
            OutputStream out = s.getOutputStream();

            if ("/serverinfo".equals(path)) {
                boolean paired = isHttps && sCerts.isClientCertPaired(peerCert);
                sendXml(out, buildServerInfoXml(paired, isHttps));
            } else if ("/pair".equals(path)) {
                sendXml(out, handlePairRequest(q, isHttps, peerCert, clientIp));
            } else if ("/unpair".equals(path)) {
                String uid = q.get("uniqueid");
                if (uid != null) sCerts.removePairedClientByUid(uid);
                sendXml(out, "<root status_code=\"200\"/>");
            } else if (!isHttps || !sCerts.isClientCertPaired(peerCert)) {
                sendXml(out, "<root status_code=\"401\" status_message=\"Unauthorized\"/>");
            } else if ("/applist".equals(path)) {
                sendXml(out, buildAppListXml());
            } else if ("/appasset".equals(path)) {
                int appId = parseInt(q.get("appid"), 1);
                byte[] png = renderAppIconPng(appId);
                sendRawHttp(out, "200 OK", "image/png", png);
            } else if ("/launch".equals(path) || "/resume".equals(path)) {
                sendXml(out, handleLaunchOrResume(q, "/resume".equals(path)));
            } else if ("/cancel".equals(path)) {
                stopActiveStream();
                sendXml(out, "<root status_code=\"200\"><cancel>1</cancel></root>");
            } else {
                sendXml(out, "<root status_code=\"404\"/>");
            }
        } catch (Throwable t) {
            // Normal socket close / handshake probe
        }
    }

    private static String buildServerInfoXml(boolean paired, boolean isHttps) {
        String ip = MdnsAdvertiser.getLocalIpv4String();
        String mac = isHttps ? getWlanMacAddress() : "00:00:00:00:00:00";
        // ServerCodecModeSupport: H264 (0x1) | HEVC (0x100) | HEVC_MAIN10 (0x200) = 0x301 (769)
        int codecModes = 0x00000301;
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?>");
        sb.append("<root status_code=\"200\">");
        sb.append("<hostname>").append(xmlEsc(sHostName)).append("</hostname>");
        sb.append("<appversion>7.1.431.-1</appversion>");
        sb.append("<GfeVersion>3.23.0.74</GfeVersion>");
        sb.append("<uniqueid>").append(sCerts.getUniqueId()).append("</uniqueid>");
        sb.append("<HttpsPort>").append(PORT_HTTPS).append("</HttpsPort>");
        sb.append("<ExternalPort>").append(PORT_HTTP).append("</ExternalPort>");
        sb.append("<MaxLumaPixelsHEVC>1869449984</MaxLumaPixelsHEVC>");
        sb.append("<mac>").append(mac).append("</mac>");
        sb.append("<LocalIP>").append(ip).append("</LocalIP>");
        sb.append("<ServerCodecModeSupport>").append(codecModes).append("</ServerCodecModeSupport>");
        sb.append("<SupportedDisplayMode>");
        appendMode(sb, 1920, 1080, 60);
        appendMode(sb, 1920, 1080, 90);
        appendMode(sb, 1920, 1080, 120);
        appendMode(sb, 1920, 1080, 144);
        appendMode(sb, 2560, 1440, 60);
        appendMode(sb, 2560, 1440, 90);
        appendMode(sb, 2560, 1440, 120);
        appendMode(sb, 2560, 1440, 144);
        appendMode(sb, 2560, 1600, 60);
        appendMode(sb, 2560, 1600, 90);
        appendMode(sb, 2560, 1600, 120);
        appendMode(sb, 3200, 2136, 60);
        appendMode(sb, 3200, 2136, 90);
        appendMode(sb, 3200, 2136, 120);
        appendMode(sb, 3200, 2136, 144);
        appendMode(sb, 3840, 2160, 60);
        appendMode(sb, 3840, 2160, 90);
        appendMode(sb, 3840, 2160, 120);
        int[] customWh = parseResolution(sVdResolution);
        if (customWh != null) {
            int hz = sVdRefreshRate >= 30 ? Math.min(sMaxFps, sVdRefreshRate) : Math.min(sMaxFps, 120);
            appendMode(sb, customWh[0], customWh[1], hz);
        }
        sb.append("</SupportedDisplayMode>");
        sb.append("<PairStatus>").append(paired ? "1" : "0").append("</PairStatus>");
        sb.append("<currentgame>").append(sCurrentAppId).append("</currentgame>");
        sb.append("<state>").append(sCurrentAppId > 0 ? "SUNSHINE_SERVER_BUSY" : "SUNSHINE_SERVER_FREE").append("</state>");
        sb.append("</root>");
        return sb.toString();
    }

    private static void appendMode(StringBuilder sb, int w, int h, int hz) {
        if (hz > sMaxFps) return;
        sb.append("<DisplayMode><Width>").append(w).append("</Width><Height>").append(h)
          .append("</Height><RefreshRate>").append(hz).append("</RefreshRate></DisplayMode>");
    }

    // ==================== 5-Phase Moonlight Cryptographic PIN Pairing ====================

    private static String handlePairRequest(Map<String, String> q, boolean isHttps, X509Certificate peerCert, String clientIp) {
        try {
            String phrase = q.get("phrase");
            String uid = q.getOrDefault("uniqueid", "moonlight");

            // Phase 5: pairchallenge over HTTPS (verifies client TLS cert!)
            if ("pairchallenge".equals(phrase)) {
                boolean ok = isHttps && sCerts.isClientCertPaired(peerCert);
                return "<root status_code=\"200\"><paired>" + (ok ? "1" : "0") + "</paired></root>";
            }

            // Phase 1: getservercert (blocks until user submits PIN in Sunshine Host app or Auto-Pair)
            if ("getservercert".equals(phrase)) {
                String saltHex = q.get("salt");
                String certHex = q.get("clientcert");
                if (saltHex == null || certHex == null) return "<root status_code=\"200\"><paired>0</paired></root>";

                byte[] salt = hexToBytes(saltHex);
                byte[] certPemBytes = hexToBytes(certHex);
                CertificateFactory cf = CertificateFactory.getInstance("X.509");
                X509Certificate clientCert = (X509Certificate) cf.generateCertificate(new ByteArrayInputStream(certPemBytes));

                PairingState ps = new PairingState();
                ps.clientUid = uid;
                ps.clientIp = clientIp;
                ps.clientName = q.getOrDefault("devicename", "Moonlight (" + clientIp + ")");
                ps.clientCert = clientCert;
                ps.clientCertPem = new String(certPemBytes, StandardCharsets.US_ASCII);
                ps.salt = salt;
                sActivePair = ps;

                String pin;
                if (sAutoPairEnabled && sFixedAutoPin != null && sFixedAutoPin.length() == 4) {
                    pin = sFixedAutoPin;
                } else {
                    sLastStatusNote = "Pairing requested by " + clientIp + " — enter PIN!";
                    boolean gotPin = ps.pinLatch.await(90, TimeUnit.SECONDS);
                    if (!gotPin || ps.cancelled || ps.submittedPin == null) {
                        sActivePair = null;
                        return "<root status_code=\"200\"><paired>0</paired></root>";
                    }
                    pin = ps.submittedPin;
                }

                // Gen 7+ AES key = first 16 bytes of SHA-256(salt || ascii(pin))
                byte[] pinBytes = pin.getBytes(StandardCharsets.US_ASCII);
                byte[] saltPin = concat(salt, pinBytes);
                byte[] hash = MessageDigest.getInstance("SHA-256").digest(saltPin);
                ps.aesKey = Arrays.copyOf(hash, 16);

                String plainCertHex = bytesToHex(sCerts.getServerCertPemBytes());
                return "<root status_code=\"200\"><paired>1</paired><plaincert>" + plainCertHex + "</plaincert></root>";
            }

            PairingState ps = sActivePair;
            if (ps == null || ps.aesKey == null) {
                return "<root status_code=\"200\"><paired>0</paired></root>";
            }

            // Phase 2: clientchallenge
            if (q.containsKey("clientchallenge")) {
                byte[] encChall = hexToBytes(q.get("clientchallenge"));
                byte[] clientChall = aesEcb(Cipher.DECRYPT_MODE, ps.aesKey, encChall);

                SecureRandom rnd = new SecureRandom();
                ps.serverSecret = new byte[16];
                ps.serverChallenge = new byte[16];
                rnd.nextBytes(ps.serverSecret);
                rnd.nextBytes(ps.serverChallenge);

                byte[] serverRespHash = MessageDigest.getInstance("SHA-256")
                        .digest(concat(clientChall, sCerts.getServerCert().getSignature(), ps.serverSecret));
                byte[] plainResp = concat(serverRespHash, ps.serverChallenge); // 32 + 16 = 48 bytes (exact 16B multiple!)
                byte[] encResp = aesEcb(Cipher.ENCRYPT_MODE, ps.aesKey, plainResp);

                return "<root status_code=\"200\"><paired>1</paired><challengeresponse>" + bytesToHex(encResp) + "</challengeresponse></root>";
            }

            // Phase 3: serverchallengeresp
            if (q.containsKey("serverchallengeresp")) {
                byte[] encHash = hexToBytes(q.get("serverchallengeresp"));
                ps.clientHash = aesEcb(Cipher.DECRYPT_MODE, ps.aesKey, encHash);

                byte[] sig = sCerts.signSha256Rsa(ps.serverSecret);
                byte[] pairingSecret = concat(ps.serverSecret, sig);
                return "<root status_code=\"200\"><paired>1</paired><pairingsecret>" + bytesToHex(pairingSecret) + "</pairingsecret></root>";
            }

            // Phase 4: clientpairingsecret
            if (q.containsKey("clientpairingsecret")) {
                byte[] clientSecretResp = hexToBytes(q.get("clientpairingsecret"));
                if (clientSecretResp.length <= 16) return "<root status_code=\"200\"><paired>0</paired></root>";
                byte[] clientSecret = Arrays.copyOfRange(clientSecretResp, 0, 16);
                byte[] clientSig = Arrays.copyOfRange(clientSecretResp, 16, clientSecretResp.length);

                byte[] expectedHash = MessageDigest.getInstance("SHA-256")
                        .digest(concat(ps.serverChallenge, ps.clientCert.getSignature(), clientSecret));
                boolean hashOk = Arrays.equals(expectedHash, ps.clientHash);
                boolean sigOk = CertStore.verifySha256Rsa(ps.clientCert, clientSecret, clientSig);
                if (hashOk && sigOk) {
                    sCerts.addPairedClient(ps.clientUid, ps.clientName, ps.clientCert, ps.clientCertPem);
                    sActivePair = null;
                    sLastStatusNote = "Paired with " + ps.clientName;
                    System.out.println("[SunshineHost] Successfully paired client: " + ps.clientName + " (" + ps.clientUid + ")");
                    return "<root status_code=\"200\"><paired>1</paired></root>";
                } else {
                    sActivePair = null;
                    return "<root status_code=\"200\"><paired>0</paired></root>";
                }
            }
        } catch (Throwable t) {
            System.err.println("[SunshineHost] pair err: " + t);
            sActivePair = null;
        }
        return "<root status_code=\"200\"><paired>0</paired></root>";
    }

    // ==================== App List (Tablet Desktop + Installed Android Games) ====================

    private static List<AppEntry> getAppLibrary() {
        List<AppEntry> list = new ArrayList<>();
        list.add(new AppEntry(1, "Xiaomi Pad 7 Pro (Mirror Display)", ""));
        list.add(new AppEntry(2, "2nd Screen Virtual Display (Independent)", "__VD_HOME__"));
        try {
            PackageManager pm = sCtx.getPackageManager();
            List<ApplicationInfo> apps = pm.getInstalledApplications(0);
            List<ApplicationInfo> games = new ArrayList<>();
            for (ApplicationInfo ai : apps) {
                if ((ai.flags & ApplicationInfo.FLAG_SYSTEM) != 0) continue;
                boolean isGame = (ai.category == ApplicationInfo.CATEGORY_GAME)
                        || ((ai.flags & ApplicationInfo.FLAG_IS_GAME) != 0);
                if (isGame && pm.getLaunchIntentForPackage(ai.packageName) != null) {
                    games.add(ai);
                }
            }
            games.sort((a, b) -> String.valueOf(pm.getApplicationLabel(a))
                    .compareToIgnoreCase(String.valueOf(pm.getApplicationLabel(b))));
            int id = 100;
            for (ApplicationInfo g : games) {
                String label = String.valueOf(pm.getApplicationLabel(g)).trim();
                if (!label.isEmpty()) list.add(new AppEntry(id++, label, g.packageName));
                if (list.size() >= 32) break;
            }
        } catch (Throwable ignored) {}
        return list;
    }

    private static String buildAppListXml() {
        StringBuilder sb = new StringBuilder();
        sb.append("<?xml version=\"1.0\" encoding=\"utf-8\"?><root status_code=\"200\">");
        for (AppEntry e : getAppLibrary()) {
            sb.append("<App><IsHdrSupported>1</IsHdrSupported><AppTitle>")
              .append(xmlEsc(e.title))
              .append("</AppTitle><ID>").append(e.id).append("</ID></App>");
        }
        sb.append("</root>");
        return sb.toString();
    }

    private static byte[] renderAppIconPng(int appId) {
        try {
            Bitmap bmp = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            c.drawColor(0xFF141B2D);
            String pkg = "";
            for (AppEntry e : getAppLibrary()) {
                if (e.id == appId) { pkg = e.pkg; break; }
            }
            if (!pkg.isEmpty() && !"__VD_HOME__".equals(pkg)) {
                Drawable d = sCtx.getPackageManager().getApplicationIcon(pkg);
                d.setBounds(24, 24, 232, 232);
                d.draw(c);
            } else if ("__VD_HOME__".equals(pkg)) {
                // Crisp dual-monitor emerald+amber icon for 2nd Screen Virtual Display
                android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                p.setColor(0xFF60A5FA);
                p.setStyle(android.graphics.Paint.Style.STROKE);
                p.setStrokeWidth(12f);
                c.drawRoundRect(26, 52, 168, 160, 18, 18, p);
                p.setColor(0xFFFBBF24);
                c.drawRoundRect(88, 96, 230, 204, 18, 18, p);
            } else {
                android.graphics.Paint p = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
                p.setColor(0xFF34D399);
                p.setStyle(android.graphics.Paint.Style.STROKE);
                p.setStrokeWidth(14f);
                c.drawRoundRect(42, 64, 214, 192, 22, 22, p);
                p.setStyle(android.graphics.Paint.Style.FILL);
                c.drawCircle(128, 128, 22, p);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.PNG, 90, out);
            bmp.recycle();
            return out.toByteArray();
        } catch (Throwable t) {
            return new byte[0];
        }
    }

    // ==================== /launch & /resume ====================

    private static String handleLaunchOrResume(Map<String, String> q, boolean isResume) {
        try {
            int appId = parseInt(q.get("appid"), 1);
            String riKeyHex = q.get("rikey");
            int riKeyId = parseInt(q.get("rikeyid"), 0);
            int localAudio = parseInt(q.get("localAudioPlayMode"), 0);
            String mode = q.getOrDefault("mode", "1920x1080x60");

            byte[] aesKey = (riKeyHex != null && riKeyHex.length() >= 32)
                    ? hexToBytes(riKeyHex.substring(0, 32)) : new byte[16];

            CapturePipeline.StreamParams params = new CapturePipeline.StreamParams();
            String[] mp = mode.split("x");
            if (mp.length >= 3) {
                params.width = parseInt(mp[0], 1920);
                params.height = parseInt(mp[1], 1080);
                params.fps = Math.min(sMaxFps, parseInt(mp[2], 60));
            }
            params.muteLocalAudio = (localAudio == 0);
            params.fecPercentage = sFecPct;

            // Wake tablet screen in Mirror mode; actual game/2nd-screen launch happens on target display in onRtspPlay()
            if (appId == 1) {
                try { Runtime.getRuntime().exec(new String[]{"/system/bin/input", "keyevent", "KEYCODE_WAKEUP"}); }
                catch (Throwable ignored) {}
            }

            if (sCapture.isRunning()) stopActiveStream();

            LaunchSession sess = new LaunchSession(appId, aesKey, riKeyId, params);
            sActiveSession = sess;
            sCurrentAppId = appId;

            String ip = MdnsAdvertiser.getLocalIpv4String();
            String url = "rtsp://" + ip + ":" + PORT_RTSP;
            String tag = isResume ? "resume" : "gamesession";
            return "<?xml version=\"1.0\" encoding=\"utf-8\"?>"
                    + "<root status_code=\"200\">"
                    + "<" + tag + ">1</" + tag + ">"
                    + "<sessionUrl0>" + url + "</sessionUrl0>"
                    + "</root>";
        } catch (Throwable t) {
            System.err.println("[SunshineHost] launch err: " + t);
            return "<root status_code=\"500\"/>";
        }
    }

    private static void launchAppOnDisplay(int appId, int displayId) {
        try {
            if (displayId <= 0) {
                execDetached("/system/bin/input", "keyevent", "KEYCODE_WAKEUP");
            }
            if (appId == 2 && displayId > 0) {
                // Launch secondary/home launcher directly onto our independent 2nd Screen Virtual Display!
                execDetached("/system/bin/am", "start", "--display", String.valueOf(displayId),
                        "-a", "android.intent.action.MAIN", "-c", "android.intent.category.SECONDARY_HOME");
                System.out.println("[SunshineHost] Launched 2nd Screen Desktop on displayId=" + displayId);
                return;
            }
            if (appId >= 100) {
                for (AppEntry e : getAppLibrary()) {
                    if (e.id == appId && !e.pkg.isEmpty()) {
                        Intent li = sCtx.getPackageManager().getLaunchIntentForPackage(e.pkg);
                        if (li != null && li.getComponent() != null) {
                            String cmp = li.getComponent().flattenToShortString();
                            execDetached("/system/bin/am", "start", "--display", String.valueOf(displayId), "-n", cmp);
                            System.out.println("[SunshineHost] Launched game " + cmp + " on displayId=" + displayId);
                        }
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            System.err.println("[SunshineHost] launchAppOnDisplay warn: " + t);
        }
    }

    // ==================== Local Control API (127.0.0.1:47991) ====================

    private static void runLocalControlServer() {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        while (true) {
            try (ServerSocket ss = new ServerSocket(PORT_LOCAL, 16, InetAddress.getByName("127.0.0.1"))) {
                while (true) {
                    Socket s = ss.accept();
                    pool.submit(() -> handleLocalApi(s));
                }
            } catch (Throwable t) {
                try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
            }
        }
    }

    private static void handleLocalApi(Socket sock) {
        try (Socket s = sock) {
            s.setSoTimeout(3000);
            BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8));
            String reqLine = in.readLine();
            if (reqLine == null) return;
            String line;
            while ((line = in.readLine()) != null && !line.isEmpty()) {}

            String[] parts = reqLine.split(" ");
            String target = parts.length >= 2 ? parts[1] : "/status";
            String path = target;
            Map<String, String> q = new HashMap<>();
            int qi = target.indexOf('?');
            if (qi >= 0) {
                path = target.substring(0, qi);
                for (String kv : target.substring(qi + 1).split("&")) {
                    int eq = kv.indexOf('=');
                    if (eq > 0) {
                        q.put(URLDecoder.decode(kv.substring(0, eq), "UTF-8"),
                              URLDecoder.decode(kv.substring(eq + 1), "UTF-8"));
                    }
                }
            }

            if ("/start".equals(path)) {
                startHostServers();
            } else if ("/stop".equals(path)) {
                stopHostServers();
            } else if ("/stop_stream".equals(path)) {
                stopActiveStream();
            } else if ("/pair_pin".equals(path)) {
                String pin = q.get("pin");
                PairingState ps = sActivePair;
                if (ps != null && pin != null && pin.trim().length() == 4) {
                    ps.submittedPin = pin.trim();
                    ps.pinLatch.countDown();
                }
            } else if ("/cancel_pair".equals(path)) {
                PairingState ps = sActivePair;
                if (ps != null) {
                    ps.cancelled = true;
                    ps.pinLatch.countDown();
                    sActivePair = null;
                }
            } else if ("/unpair_all".equals(path)) {
                sCerts.clearAllPairedClients();
            } else if ("/config".equals(path)) {
                if (q.containsKey("name") && !q.get("name").trim().isEmpty()) {
                    sHostName = q.get("name").trim();
                    if (sMdns != null) sMdns.setHostName(sHostName);
                }
                if (q.containsKey("maxFps")) sMaxFps = Math.max(60, Math.min(144, parseInt(q.get("maxFps"), sMaxFps)));
                if (q.containsKey("fecPct")) sFecPct = Math.max(0, Math.min(40, parseInt(q.get("fecPct"), sFecPct)));
                if (q.containsKey("muteLocal")) sMuteLocalAudio = !"0".equals(q.get("muteLocal"));
                if (q.containsKey("screenOff")) sTurnOffScreen = "1".equals(q.get("screenOff"));
                if (q.containsKey("autoBoot")) sAutoStartOnBoot = !"0".equals(q.get("autoBoot"));
                if (q.containsKey("autoPair")) sAutoPairEnabled = "1".equals(q.get("autoPair"));
                if (q.containsKey("autoPin") && q.get("autoPin").length() == 4) sFixedAutoPin = q.get("autoPin");
                if (q.containsKey("gamesOnVd")) sGamesOnVirtualDisplay = !"0".equals(q.get("gamesOnVd"));
                boolean vdChanged = false;
                if (q.containsKey("vdRes")) {
                    String nv = sanitizeResolution(q.get("vdRes"));
                    if (!nv.equals(sVdResolution)) { sVdResolution = nv; vdChanged = true; }
                }
                if (q.containsKey("vdFps")) {
                    int nf = parseInt(q.get("vdFps"), sVdRefreshRate);
                    nf = (nf == 0) ? 0 : Math.max(30, Math.min(144, nf));
                    if (nf != sVdRefreshRate) { sVdRefreshRate = nf; vdChanged = true; }
                }
                if (q.containsKey("vdColor")) {
                    String nc = sanitizeColorMode(q.get("vdColor"));
                    if (!nc.equals(sVdColorMode)) { sVdColorMode = nc; vdChanged = true; }
                }
                if (q.containsKey("vdDpi")) {
                    int nd = parseInt(q.get("vdDpi"), sVdDpi);
                    nd = (nd == 0) ? 0 : Math.max(120, Math.min(480, nd));
                    if (nd != sVdDpi) { sVdDpi = nd; vdChanged = true; }
                }
                saveConfig();
                if (vdChanged && sCapture != null && sCapture.isRunning() && sCapture.isVirtualDisplayActive()) {
                    int[] wh = parseResolution(sVdResolution);
                    int rw = wh != null ? wh[0] : 0;
                    int rh = wh != null ? wh[1] : 0;
                    if (sCapture.reconfigureVirtualDisplay(rw, rh, sVdRefreshRate, sVdDpi, sVdColorMode)) {
                        sLastStatusNote = sCapture.getActiveDisplayLabel() + " • " + sCapture.getEffectiveFps()
                                + "fps " + sCapture.getEffectiveColorLabel();
                    }
                }
            } else if ("/preview_vd".equals(path)) {
                boolean on = !"0".equals(q.get("on"));
                synchronized (sStateLock) {
                    if (on) {
                        CapturePipeline.StreamParams pp = new CapturePipeline.StreamParams();
                        pp.useVirtualDisplay = true;
                        pp.width = 1920;
                        pp.height = 1080;
                        pp.fps = Math.min(sMaxFps, sVdRefreshRate >= 30 ? sVdRefreshRate : 120);
                        pp.muteLocalAudio = false;
                        applyVdConfigToParams(pp);
                        if (sCapture != null && sCapture.start(pp)) {
                            launchAppOnDisplay(2, sCapture.getActiveDisplayId());
                            sLastStatusNote = sCapture.getActiveDisplayLabel() + " (Preview)";
                        }
                    } else {
                        stopActiveStream();
                    }
                }
            }

            byte[] json = buildLocalStatusJson().getBytes(StandardCharsets.UTF_8);
            sendRawHttp(s.getOutputStream(), "200 OK", "application/json", json);
        } catch (Throwable ignored) {}
    }

    private static String buildLocalStatusJson() {
        try {
            JSONObject o = new JSONObject();
            o.put("ok", true);
            o.put("enabled", sHostEnabled);
            o.put("streaming", sCapture != null && sCapture.isRunning());
            o.put("hostName", sHostName);
            o.put("localIp", MdnsAdvertiser.getLocalIpv4String());
            o.put("httpPort", PORT_HTTP);
            o.put("clientIp", sConnectedClientIp);
            o.put("statusNote", sLastStatusNote);
            o.put("maxFps", sMaxFps);
            o.put("fecPct", sFecPct);
            o.put("muteLocalAudio", sMuteLocalAudio);
            o.put("turnOffScreen", sTurnOffScreen);
            o.put("autoStartOnBoot", sAutoStartOnBoot);
            o.put("autoPairEnabled", sAutoPairEnabled);
            o.put("autoPin", sFixedAutoPin);
            o.put("gamesOnVirtualDisplay", sGamesOnVirtualDisplay);
            o.put("vdResolution", sVdResolution);
            o.put("vdRefreshRate", sVdRefreshRate);
            o.put("vdColorMode", sVdColorMode);
            o.put("vdDpi", sVdDpi);
            o.put("vdResolution", sVdResolution);
            o.put("vdRefreshRate", sVdRefreshRate);
            o.put("vdColorMode", sVdColorMode);
            o.put("vdDpi", sVdDpi);

            PairingState ps = sActivePair;
            o.put("pairPending", ps != null && ps.submittedPin == null && !ps.cancelled);
            o.put("pairClientIp", ps != null ? ps.clientIp : "");
            o.put("pairClientName", ps != null ? ps.clientName : "");

            long[] ns = sNative != null ? sNative.getStats() : new long[]{0, 0, 0, 0, 0, 0};
            o.put("videoFrames", ns[0]);
            o.put("videoBytes", ns[1]);
            o.put("audioFrames", ns[2]);
            o.put("avgPacketizeUs", ns.length >= 5 ? ns[4] : 0);
            o.put("rsCacheHits", ns.length >= 6 ? ns[5] : 0);
            o.put("liveFps", sCapture != null ? Math.round(sCapture.getLastFps() * 10f) / 10f : 0f);
            o.put("liveMbps", sCapture != null ? Math.round(sCapture.getLastMbps() * 10f) / 10f : 0f);
            o.put("encodeMs", sCapture != null ? Math.round(sCapture.getLastEncodeMs() * 10f) / 10f : 0f);
            o.put("codecName", sCapture != null ? sCapture.getActiveCodecName() : "");
            o.put("displayLabel", sCapture != null ? sCapture.getActiveDisplayLabel() : "");
            o.put("virtualDisplayActive", sCapture != null && sCapture.isVirtualDisplayActive());
            o.put("virtualDisplayId", sCapture != null ? sCapture.getActiveDisplayId() : 0);

            JSONArray paired = new JSONArray();
            for (CertStore.PairedClient pc : sCerts.getPairedClients()) {
                JSONObject po = new JSONObject();
                po.put("uid", pc.uniqueId);
                po.put("name", pc.name);
                paired.put(po);
            }
            o.put("pairedClients", paired);
            o.put("gameCount", Math.max(0, getAppLibrary().size() - 2));
            return o.toString();
        } catch (Throwable t) {
            return "{\"ok\":false}";
        }
    }

    // ==================== Config Persistence & Crypto Helpers ====================

    private static void loadConfig() {
        if (!CONFIG_FILE.exists()) return;
        try {
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (FileInputStream in = new FileInputStream(CONFIG_FILE)) {
                byte[] b = new byte[2048];
                int r;
                while ((r = in.read(b)) > 0) baos.write(b, 0, r);
            }
            JSONObject o = new JSONObject(baos.toString("UTF-8"));
            sHostName = o.optString("hostName", sHostName);
            sMaxFps = o.optInt("maxFps", sMaxFps);
            sFecPct = o.optInt("fecPct", sFecPct);
            sMuteLocalAudio = o.optBoolean("muteLocalAudio", sMuteLocalAudio);
            sTurnOffScreen = o.optBoolean("turnOffScreen", sTurnOffScreen);
            sAutoStartOnBoot = o.optBoolean("autoStartOnBoot", sAutoStartOnBoot);
            sAutoPairEnabled = o.optBoolean("autoPairEnabled", sAutoPairEnabled);
            sFixedAutoPin = o.optString("autoPin", sFixedAutoPin);
            sGamesOnVirtualDisplay = o.optBoolean("gamesOnVirtualDisplay", sGamesOnVirtualDisplay);
            sVdResolution = sanitizeResolution(o.optString("vdResolution", sVdResolution));
            sVdRefreshRate = o.optInt("vdRefreshRate", sVdRefreshRate);
            sVdColorMode = sanitizeColorMode(o.optString("vdColorMode", sVdColorMode));
            sVdDpi = o.optInt("vdDpi", sVdDpi);
        } catch (Throwable ignored) {}
    }

    private static void saveConfig() {
        try {
            JSONObject o = new JSONObject();
            o.put("hostName", sHostName);
            o.put("maxFps", sMaxFps);
            o.put("fecPct", sFecPct);
            o.put("muteLocalAudio", sMuteLocalAudio);
            o.put("turnOffScreen", sTurnOffScreen);
            o.put("autoStartOnBoot", sAutoStartOnBoot);
            o.put("autoPairEnabled", sAutoPairEnabled);
            o.put("autoPin", sFixedAutoPin);
            o.put("gamesOnVirtualDisplay", sGamesOnVirtualDisplay);
            try (FileOutputStream out = new FileOutputStream(CONFIG_FILE)) {
                out.write(o.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable ignored) {}
    }

    private static void applyVdConfigToParams(CapturePipeline.StreamParams p) {
        int[] wh = parseResolution(sVdResolution);
        if (wh != null) {
            p.vdWidth = wh[0];
            p.vdHeight = wh[1];
        } else {
            p.vdWidth = 0;
            p.vdHeight = 0;
        }
        p.vdRefreshRate = sVdRefreshRate;
        p.virtualDisplayDpi = sVdDpi;
        p.vdColorMode = sVdColorMode;
    }

    private static String sanitizeResolution(String v) {
        if (v == null) return "auto";
        String s = v.trim().toLowerCase(Locale.US);
        if (s.isEmpty() || "auto".equals(s)) return "auto";
        int[] wh = parseResolution(s);
        return wh != null ? (wh[0] + "x" + wh[1]) : "auto";
    }

    private static int[] parseResolution(String s) {
        if (s == null || s.isEmpty() || "auto".equalsIgnoreCase(s)) return null;
        String[] parts = s.toLowerCase(Locale.US).split("x");
        if (parts.length != 2) return null;
        int w = parseInt(parts[0].trim(), 0);
        int h = parseInt(parts[1].trim(), 0);
        if (w < 640 || w > 4096 || h < 480 || h > 4096) return null;
        return new int[]{(w + 1) & ~1, (h + 1) & ~1};
    }

    private static String sanitizeColorMode(String v) {
        if (v == null) return "auto";
        String s = v.trim().toLowerCase(Locale.US);
        if ("sdr_709".equals(s) || "sdr_full".equals(s) || "vivid_p3".equals(s) || "hdr10".equals(s)) return s;
        return "auto";
    }

    private static void execDetached(String... cmd) {
        try {
            ProcessBuilder pb = new ProcessBuilder(cmd);
            pb.redirectOutput(ProcessBuilder.Redirect.DISCARD);
            pb.redirectError(ProcessBuilder.Redirect.DISCARD);
            pb.start();
        } catch (Throwable ignored) {}
    }

    private static byte[] aesEcb(int mode, byte[] key16, byte[] input) throws Exception {
        Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
        c.init(mode, new SecretKeySpec(key16, "AES"));
        int padLen = ((input.length + 15) / 16) * 16;
        byte[] padded = Arrays.copyOf(input, padLen);
        return c.doFinal(padded);
    }

    private static void sendXml(OutputStream out, String xml) throws IOException {
        sendRawHttp(out, "200 OK", "application/xml", xml.getBytes(StandardCharsets.UTF_8));
    }

    private static void sendRawHttp(OutputStream out, String status, String mime, byte[] body) throws IOException {
        String hdr = "HTTP/1.1 " + status + "\r\n"
                + "Content-Type: " + mime + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(hdr.getBytes(StandardCharsets.US_ASCII));
        out.write(body);
        out.flush();
    }

    private static String getWlanMacAddress() {
        try {
            NetworkInterface ni = MdnsAdvertiser.findBestWifiInterface();
            if (ni != null) {
                byte[] hw = ni.getHardwareAddress();
                if (hw != null && hw.length == 6) {
                    return String.format(Locale.US, "%02X:%02X:%02X:%02X:%02X:%02X",
                            hw[0], hw[1], hw[2], hw[3], hw[4], hw[5]);
                }
            }
        } catch (Throwable ignored) {}
        return "02:00:00:00:00:00";
    }

    private static byte[] concat(byte[]... arrays) {
        int len = 0;
        for (byte[] a : arrays) len += a.length;
        byte[] res = new byte[len];
        int pos = 0;
        for (byte[] a : arrays) { System.arraycopy(a, 0, res, pos, a.length); pos += a.length; }
        return res;
    }

    private static byte[] hexToBytes(String hex) {
        int n = hex.length() / 2;
        byte[] out = new byte[n];
        for (int i = 0; i < n; i++) {
            out[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        }
        return out;
    }

    private static String bytesToHex(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2);
        for (byte x : b) sb.append(String.format(Locale.US, "%02X", x & 0xFF));
        return sb.toString();
    }

    private static int parseInt(String s, int def) {
        if (s == null) return def;
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return def; }
    }

    private static String xmlEsc(String s) {
        if (s == null) return "";
        return s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }
}
