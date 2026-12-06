package com.muyu.wfdsink;

import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;

/**
 * Lightweight synchronous HTTP client for WfdSinkDaemon (127.0.0.1:49236).
 */
public final class DaemonClient {
    private static final String BASE = "http://127.0.0.1:49236";

    public static final class Status {
        public boolean daemonReachable;
        public boolean enabled;
        public boolean discoverable;
        public boolean autoAccept;
        public boolean approverAttached;
        public String deviceName = "Xiaomi Pad 7 Pro";
        public String p2pState = "IDLE";
        public boolean groupFormed;
        public boolean isGroupOwner;
        public String peerName = "";
        public String peerMac = "";
        public String peerIp = "";
        public int rtspPort = 7236;
        public String pendingPeerName = "";
        public String pendingPeerMac = "";
        public String lastError = "";
        public long seq;
    }

    public static Status getStatus() {
        return request("/status");
    }

    public static Status start(String name, boolean autoAccept) {
        return request("/start?name=" + enc(name) + "&autoAccept=" + (autoAccept ? "1" : "0"));
    }

    public static Status stop() {
        return request("/stop");
    }

    public static Status disconnectPeer() {
        return request("/disconnect");
    }

    public static Status rename(String name) {
        return request("/rename?name=" + enc(name));
    }

    public static Status setAutoAccept(boolean enabled) {
        return request("/autoaccept?enabled=" + (enabled ? "1" : "0"));
    }

    public static Status approve(String mac, boolean accept) {
        return request("/approve?mac=" + enc(mac) + "&accept=" + (accept ? "1" : "0"));
    }

    private static String enc(String s) {
        try {
            return URLEncoder.encode(s != null ? s : "", "UTF-8");
        } catch (Exception e) {
            return "";
        }
    }

    private static Status request(String path) {
        Status st = new Status();
        HttpURLConnection conn = null;
        try {
            URL url = new URL(BASE + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(1200);
            conn.setReadTimeout(2000);
            conn.setRequestMethod("GET");
            int code = conn.getResponseCode();
            if (code == 200) {
                InputStream in = conn.getInputStream();
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                byte[] buf = new byte[1024];
                int r;
                while ((r = in.read(buf)) > 0) bos.write(buf, 0, r);
                JSONObject j = new JSONObject(bos.toString("UTF-8"));
                st.daemonReachable = true;
                st.enabled = j.optBoolean("enabled", false);
                st.discoverable = j.optBoolean("discoverable", false);
                st.autoAccept = j.optBoolean("autoAccept", true);
                st.approverAttached = j.optBoolean("approverAttached", false);
                st.deviceName = j.optString("deviceName", "Xiaomi Pad 7 Pro");
                st.p2pState = j.optString("p2pState", "IDLE");
                st.groupFormed = j.optBoolean("groupFormed", false);
                st.isGroupOwner = j.optBoolean("isGroupOwner", false);
                st.peerName = j.optString("peerName", "");
                st.peerMac = j.optString("peerMac", "");
                st.peerIp = j.optString("peerIp", "");
                st.rtspPort = j.optInt("rtspPort", 7236);
                st.pendingPeerName = j.optString("pendingPeerName", "");
                st.pendingPeerMac = j.optString("pendingPeerMac", "");
                st.lastError = j.optString("lastError", "");
                st.seq = j.optLong("seq", 0);
            }
        } catch (Exception e) {
            st.daemonReachable = false;
            st.lastError = e.getMessage() != null ? e.getMessage() : "Daemon unreachable";
        } finally {
            if (conn != null) conn.disconnect();
        }
        return st;
    }
}
