package com.muyu.sunshine.daemon;

import java.io.ByteArrayOutputStream;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.Enumeration;

/**
 * Lightweight zero-dependency mDNS responder advertising `_nvstream._tcp.local.`
 * on 224.0.0.251:5353 so Moonlight PC/Android/iOS auto-discovers this tablet on LAN.
 */
public final class MdnsAdvertiser {
    private static final String MDNS_GROUP = "224.0.0.251";
    private static final int MDNS_PORT = 5353;
    private static final String SERVICE_TYPE = "_nvstream._tcp.local";

    private volatile boolean mRunning = false;
    private volatile String mHostName;
    private final int mHttpPort;
    private MulticastSocket mSock;
    private volatile String mBoundIfName = null;
    private Thread mThread;

    public MdnsAdvertiser(String hostName, int httpPort) {
        mHostName = sanitizeLabel(hostName);
        mHttpPort = httpPort;
    }

    public void setHostName(String hostName) {
        mHostName = sanitizeLabel(hostName);
        if (mRunning) sendAnnouncement(120);
    }

    public synchronized void start() {
        if (mRunning) return;
        mRunning = true;
        mThread = new Thread(this::runLoop, "MuyuSunshineMdns");
        mThread.setDaemon(true);
        mThread.start();
    }

    public synchronized void stop() {
        if (!mRunning) return;
        mRunning = false;
        try { sendAnnouncement(0); } catch (Throwable ignored) {}
        try { if (mSock != null) mSock.close(); } catch (Throwable ignored) {}
        mSock = null;
        if (mThread != null) { mThread.interrupt(); mThread = null; }
    }

    private void runLoop() {
        try {
            mSock = new MulticastSocket(MDNS_PORT);
            mSock.setReuseAddress(true);
            mSock.setTimeToLive(255);
            mSock.setSoTimeout(3000);
            InetAddress group = InetAddress.getByName(MDNS_GROUP);
            rebindWifiMulticast(group);

            // Initial burst announcement for instant Moonlight discovery
            sendAnnouncement(120);
            long lastAnnounce = System.currentTimeMillis();
            byte[] buf = new byte[1500];
            DatagramPacket pkt = new DatagramPacket(buf, buf.length);

            while (mRunning) {
                try {
                    mSock.receive(pkt);
                    if (pkt.getLength() > 12 && isNvstreamQuery(buf, pkt.getLength())) {
                        sendAnnouncement(120);
                    }
                } catch (SocketTimeoutException ignored) {
                } catch (Throwable t) {
                    if (!mRunning) break;
                }
                long now = System.currentTimeMillis();
                if (now - lastAnnounce >= 18000L) {
                    rebindWifiMulticast(group);
                    sendAnnouncement(120);
                    lastAnnounce = now;
                }
            }
        } catch (Throwable t) {
            System.err.println("[MdnsAdvertiser] warn: " + t.getMessage());
        }
    }

    private void rebindWifiMulticast(InetAddress group) {
        try {
            if (mSock == null) return;
            NetworkInterface wlan = findBestWifiInterface();
            if (wlan != null) {
                String ifName = wlan.getName();
                if (!ifName.equals(mBoundIfName)) {
                    mSock.setNetworkInterface(wlan);
                    try { mSock.joinGroup(new InetSocketAddress(group, MDNS_PORT), wlan); } catch (Throwable ignored) {}
                    mBoundIfName = ifName;
                }
            } else if (mBoundIfName == null) {
                try { mSock.joinGroup(group); } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private boolean isNvstreamQuery(byte[] buf, int len) {
        // Flags QR bit == 0 means Query
        if ((buf[2] & 0x80) != 0) return false;
        String ascii = new String(buf, 12, Math.min(len - 12, 256), StandardCharsets.ISO_8859_1);
        return ascii.contains("_nvstream") || ascii.contains("_services");
    }

    private void sendAnnouncement(int ttlSec) {
        try {
            if (mSock == null) return;
            byte[] ipv4 = getLocalIpv4Bytes();
            if (ipv4 == null) return;
            String inst = mHostName + "." + SERVICE_TYPE;
            String target = mHostName + ".local";

            ByteArrayOutputStream o = new ByteArrayOutputStream();
            // DNS Header: ID=0, Flags=0x8400 (Response+AA), QD=0, AN=4, NS=0, AR=0
            write16(o, 0);
            write16(o, 0x8400);
            write16(o, 0);
            write16(o, 4);
            write16(o, 0);
            write16(o, 0);

            // 1. PTR: _nvstream._tcp.local -> <name>._nvstream._tcp.local
            byte[] ptrData = encodeName(inst);
            writeRecord(o, SERVICE_TYPE, 12, 0x0001, ttlSec, ptrData);

            // 2. SRV: <name>._nvstream._tcp.local -> priority=0, weight=0, port=47989, target=<name>.local
            ByteArrayOutputStream srv = new ByteArrayOutputStream();
            write16(srv, 0);
            write16(srv, 0);
            write16(srv, mHttpPort);
            byte[] tgt = encodeName(target);
            srv.write(tgt, 0, tgt.length);
            writeRecord(o, inst, 33, 0x8001, ttlSec, srv.toByteArray());

            // 3. TXT: empty
            writeRecord(o, inst, 16, 0x8001, ttlSec, new byte[]{0});

            // 4. A: <name>.local -> IPv4
            writeRecord(o, target, 1, 0x8001, ttlSec, ipv4);

            byte[] msg = o.toByteArray();
            DatagramPacket p = new DatagramPacket(msg, msg.length, InetAddress.getByName(MDNS_GROUP), MDNS_PORT);
            mSock.send(p);
        } catch (Throwable ignored) {}
    }

    private static void writeRecord(ByteArrayOutputStream o, String name, int type, int cls, int ttl, byte[] rdata) {
        byte[] n = encodeName(name);
        o.write(n, 0, n.length);
        write16(o, type);
        write16(o, cls);
        write32(o, ttl);
        write16(o, rdata.length);
        o.write(rdata, 0, rdata.length);
    }

    private static byte[] encodeName(String fqdn) {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        for (String label : fqdn.split("\\.")) {
            if (label.isEmpty()) continue;
            byte[] b = label.getBytes(StandardCharsets.UTF_8);
            int l = Math.min(63, b.length);
            o.write(l);
            o.write(b, 0, l);
        }
        o.write(0);
        return o.toByteArray();
    }

    private static void write16(ByteArrayOutputStream o, int v) {
        o.write((v >> 8) & 0xFF);
        o.write(v & 0xFF);
    }

    private static void write32(ByteArrayOutputStream o, int v) {
        o.write((v >> 24) & 0xFF);
        o.write((v >> 16) & 0xFF);
        o.write((v >> 8) & 0xFF);
        o.write(v & 0xFF);
    }

    private static String sanitizeLabel(String s) {
        if (s == null || s.trim().isEmpty()) return "Xiaomi-Pad-7-Pro";
        String clean = s.trim().replaceAll("[^A-Za-z0-9\\-_ ]", "");
        return clean.isEmpty() ? "Xiaomi-Pad-7-Pro" : clean;
    }

    public static NetworkInterface findBestWifiInterface() {
        try {
            NetworkInterface wlan = NetworkInterface.getByName("wlan0");
            if (wlan != null && wlan.isUp() && !wlan.isLoopback()) return wlan;
            Enumeration<NetworkInterface> ifaces = NetworkInterface.getNetworkInterfaces();
            while (ifaces != null && ifaces.hasMoreElements()) {
                NetworkInterface ni = ifaces.nextElement();
                if (!ni.isUp() || ni.isLoopback() || !ni.supportsMulticast()) continue;
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) return ni;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static byte[] getLocalIpv4Bytes() {
        try {
            NetworkInterface ni = findBestWifiInterface();
            if (ni != null) {
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) return a.getAddress();
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    public static String getLocalIpv4String() {
        byte[] b = getLocalIpv4Bytes();
        if (b == null || b.length != 4) return "127.0.0.1";
        return (b[0] & 0xFF) + "." + (b[1] & 0xFF) + "." + (b[2] & 0xFF) + "." + (b[3] & 0xFF);
    }
}
