package com.muyu.sunshine;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.*;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Local loopback HTTP client for MuyuSunshineHostDaemon (127.0.0.1:47991).
 */
public final class HostClient {
    private static final String BASE = "http://127.0.0.1:47991";

    public static final class Status {
        public boolean daemonReachable = false;
        public boolean enabled = false;
        public boolean streaming = false;
        public String hostName = "Xiaomi Pad 7 Pro";
        public String localIp = "127.0.0.1";
        public int httpPort = 47989;
        public String clientIp = "";
        public String statusNote = "";
        public int maxFps = 120;
        public int fecPct = 20;
        public boolean muteLocalAudio = true;
        public boolean turnOffScreen = false;
        public boolean autoStartOnBoot = true;
        public boolean autoPairEnabled = false;
        public boolean gamesOnVirtualDisplay = true;
        public String vdResolution = "auto";
        public int vdRefreshRate = 0;
        public String vdColorMode = "auto";
        public int vdDpi = 0;
        public String autoPin = "1234";
        public boolean pairPending = false;
        public String pairClientIp = "";
        public String pairClientName = "";
        public long videoFrames = 0;
        public long videoBytes = 0;
        public long audioFrames = 0;
        public long avgPacketizeUs = 0;
        public long rsCacheHits = 0;
        public float liveFps = 0f;
        public float liveMbps = 0f;
        public float encodeMs = 0f;
        public String codecName = "";
        public String displayLabel = "";
        public boolean virtualDisplayActive = false;
        public int virtualDisplayId = 0;
        public int gameCount = 0;
        public final List<String> pairedNames = new ArrayList<>();
    }

    public static Status getStatus() { return call("/status"); }
    public static Status startHost() { return call("/start"); }
    public static Status stopHost() { return call("/stop"); }
    public static Status stopStream() { return call("/stop_stream"); }
    public static Status submitPin(String pin) { return call("/pair_pin?pin=" + enc(pin)); }
    public static Status cancelPair() { return call("/cancel_pair"); }
    public static Status unpairAll() { return call("/unpair_all"); }
    public static Status setConfig(String query) { return call("/config?" + query); }

    public static String enc(String s) {
        try { return URLEncoder.encode(s != null ? s : "", "UTF-8"); }
        catch (Exception e) { return ""; }
    }

    private static Status call(String path) {
        Status st = new Status();
        HttpURLConnection conn = null;
        try {
            conn = (HttpURLConnection) new URL(BASE + path).openConnection();
            conn.setConnectTimeout(800);
            conn.setReadTimeout(1500);
            conn.setRequestMethod("GET");
            if (conn.getResponseCode() != 200) return st;

            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            try (InputStream in = conn.getInputStream()) {
                byte[] buf = new byte[2048];
                int r;
                while ((r = in.read(buf)) > 0) baos.write(buf, 0, r);
            }
            JSONObject o = new JSONObject(baos.toString("UTF-8"));
            st.daemonReachable = o.optBoolean("ok", false);
            st.enabled = o.optBoolean("enabled", false);
            st.streaming = o.optBoolean("streaming", false);
            st.hostName = o.optString("hostName", st.hostName);
            st.localIp = o.optString("localIp", st.localIp);
            st.httpPort = o.optInt("httpPort", 47989);
            st.clientIp = o.optString("clientIp", "");
            st.statusNote = o.optString("statusNote", "");
            st.maxFps = o.optInt("maxFps", 120);
            st.fecPct = o.optInt("fecPct", 20);
            st.muteLocalAudio = o.optBoolean("muteLocalAudio", true);
            st.turnOffScreen = o.optBoolean("turnOffScreen", false);
            st.autoStartOnBoot = o.optBoolean("autoStartOnBoot", true);
            st.autoPairEnabled = o.optBoolean("autoPairEnabled", false);
            st.gamesOnVirtualDisplay = o.optBoolean("gamesOnVirtualDisplay", true);
            st.vdResolution = o.optString("vdResolution", "auto");
            st.vdRefreshRate = o.optInt("vdRefreshRate", 0);
            st.vdColorMode = o.optString("vdColorMode", "auto");
            st.vdDpi = o.optInt("vdDpi", 0);
            st.autoPin = o.optString("autoPin", "1234");
            st.pairPending = o.optBoolean("pairPending", false);
            st.pairClientIp = o.optString("pairClientIp", "");
            st.pairClientName = o.optString("pairClientName", "");
            st.videoFrames = o.optLong("videoFrames", 0);
            st.videoBytes = o.optLong("videoBytes", 0);
            st.audioFrames = o.optLong("audioFrames", 0);
            st.avgPacketizeUs = o.optLong("avgPacketizeUs", 0);
            st.rsCacheHits = o.optLong("rsCacheHits", 0);
            st.liveFps = (float) o.optDouble("liveFps", 0.0);
            st.liveMbps = (float) o.optDouble("liveMbps", 0.0);
            st.encodeMs = (float) o.optDouble("encodeMs", 0.0);
            st.codecName = o.optString("codecName", "");
            st.displayLabel = o.optString("displayLabel", "");
            st.virtualDisplayActive = o.optBoolean("virtualDisplayActive", false);
            st.virtualDisplayId = o.optInt("virtualDisplayId", 0);
            st.gameCount = o.optInt("gameCount", 0);
            JSONArray arr = o.optJSONArray("pairedClients");
            if (arr != null) {
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject p = arr.optJSONObject(i);
                    if (p != null) st.pairedNames.add(p.optString("name", "Moonlight"));
                }
            }
        } catch (Throwable ignored) {
        } finally {
            if (conn != null) conn.disconnect();
        }
        return st;
    }
}
