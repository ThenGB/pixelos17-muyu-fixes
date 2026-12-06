package com.muyu.wfdsink.daemon;

import java.io.*;
import java.lang.reflect.*;
import java.lang.reflect.Proxy;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

/**
 * Muyu Wireless Display (Miracast Primary Sink) UID-1000 P2P Controller Daemon.
 *
 * Runs as system (uid 1000) via app_process so it holds android.permission.CONFIGURE_WIFI_DISPLAY
 * and NETWORK_SETTINGS natively without modifying framework signatures.
 *
 * Idle overhead: 0.00% CPU (blocked on loopback ServerSocket.accept()).
 * HTTP/JSON control API on 127.0.0.1:49236.
 */
public class WfdSinkDaemon {
    private static final int PORT = 49236;
    private static final int WFD_DEVICE_TYPE_SOURCE = 0;
    private static final int WFD_DEVICE_TYPE_PRIMARY_SINK = 1;
    private static final int MIRACAST_DISABLED = 0;
    private static final int MIRACAST_SINK = 2;
    private static final int CONNECTION_REQUEST_ACCEPT = 0;
    private static final int CONNECTION_REQUEST_REJECT = 1;

    // Android framework objects (via reflection so zero private stub jars are needed)
    private static Object sCtx;
    private static Object sLooper;
    private static Object sHandler;
    private static Object sP2pMgr;
    private static Object sChannel;

    private static Class<?> sMgrCls;
    private static Class<?> sChanCls;
    private static Class<?> sActLstCls;
    private static Class<?> sWfdInfoCls;
    private static Class<?> sMacCls;
    private static Class<?> sExtAppCls;
    private static Class<?> sConnInfoLstCls;
    private static Class<?> sGroupInfoLstCls;
    private static Class<?> sDevInfoLstCls;

    private static Object sApproverProxy;
    private static boolean sApproverAttached = false;

    // Synchronized state
    private static final Object LOCK = new Object();
    private static volatile boolean sEnabled = false;
    private static volatile boolean sDiscoverable = false;
    private static volatile boolean sAutoAccept = true;
    private static volatile String sDeviceName = "Xiaomi Pad 7 Pro";
    private static volatile String sP2pState = "IDLE";
    private static volatile boolean sGroupFormed = false;
    private static volatile boolean sIsGroupOwner = false;
    private static volatile String sPeerName = "";
    private static volatile String sPeerMac = "";
    private static volatile String sPeerIp = "";
    private static volatile int sPeerRtspPort = 7236;
    private static volatile String sPendingPeerName = "";
    private static volatile String sPendingPeerMac = "";
    private static volatile String sLastError = "";
    private static volatile boolean sSinkArmed = false;
    private static volatile boolean sApproverPending = false;
    private static volatile long sLastGuardMs = 0L;
    private static volatile long sStateSeq = 1;

    private static final ExecutorService sIpResolverExec = Executors.newSingleThreadExecutor();
    private static volatile Future<?> sIpResolveTask = null;

    public static void main(String[] args) {
        try {
            log("Starting WfdSinkDaemon on 127.0.0.1:" + PORT);
            Class<?> looperCls = Class.forName("android.os.Looper");
            looperCls.getMethod("prepareMainLooper").invoke(null);
            sLooper = looperCls.getMethod("getMainLooper").invoke(null);
            Class<?> handlerCls = Class.forName("android.os.Handler");
            sHandler = handlerCls.getConstructor(looperCls).newInstance(sLooper);

            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object at = atCls.getMethod("systemMain").invoke(null);
            sCtx = atCls.getMethod("getSystemContext").invoke(at);

            initWifiP2pReflection();
            registerP2pBroadcastReceiver();

            // Start HTTP control server on daemon background thread
            Thread httpThread = new Thread(WfdSinkDaemon::runHttpServer, "WfdSinkHttp");
            httpThread.setDaemon(true);
            httpThread.start();

            log("WfdSinkDaemon ready.");
            looperCls.getMethod("loop").invoke(null);
        } catch (Throwable t) {
            log("FATAL: " + t);
            t.printStackTrace(System.err);
            System.exit(1);
        }
    }

    private static void initWifiP2pReflection() throws Exception {
        sP2pMgr = sCtx.getClass().getMethod("getSystemService", String.class).invoke(sCtx, "wifip2p");
        sMgrCls = sP2pMgr.getClass();
        sChanCls = Class.forName("android.net.wifi.p2p.WifiP2pManager$Channel");
        Class<?> chanLstCls = Class.forName("android.net.wifi.p2p.WifiP2pManager$ChannelListener");
        sActLstCls = Class.forName("android.net.wifi.p2p.WifiP2pManager$ActionListener");
        sWfdInfoCls = Class.forName("android.net.wifi.p2p.WifiP2pWfdInfo");
        sMacCls = Class.forName("android.net.MacAddress");
        sExtAppCls = Class.forName("android.net.wifi.p2p.WifiP2pManager$ExternalApproverRequestListener");
        sConnInfoLstCls = Class.forName("android.net.wifi.p2p.WifiP2pManager$ConnectionInfoListener");
        sGroupInfoLstCls = Class.forName("android.net.wifi.p2p.WifiP2pManager$GroupInfoListener");
        sDevInfoLstCls = Class.forName("android.net.wifi.p2p.WifiP2pManager$DeviceInfoListener");

        Object chanLst = Proxy.newProxyInstance(
            WfdSinkDaemon.class.getClassLoader(), new Class<?>[]{chanLstCls},
            (p, m, a) -> {
                log("WifiP2p Channel disconnected — reinitializing on next command");
                sChannel = null;
                sApproverAttached = false;
                return null;
            }
        );
        sChannel = sMgrCls.getMethod("initialize", Class.forName("android.content.Context"),
                Class.forName("android.os.Looper"), chanLstCls)
            .invoke(sP2pMgr, sCtx, sLooper, chanLst);

        sApproverProxy = Proxy.newProxyInstance(
            WfdSinkDaemon.class.getClassLoader(), new Class<?>[]{sExtAppCls},
            (p, m, a) -> {
                String name = m.getName();
                if ("onAttached".equals(name)) {
                    sApproverAttached = true;
                    sApproverPending = false;
                    log("ExternalApprover attached: " + (a != null && a.length > 0 ? a[0] : ""));
                } else if ("onDetached".equals(name)) {
                    sApproverPending = false;
                    int reason = (a != null && a.length >= 2 && a[1] instanceof Integer) ? (Integer) a[1] : -1;
                    if (reason != 2) sApproverAttached = false;
                    log("ExternalApprover detached: " + Arrays.toString(a));
                } else if ("onConnectionRequested".equals(name) && a != null && a.length >= 3) {
                    handleConnectionRequested((Integer) a[0], a[1], a[2]);
                } else if ("onPinGenerated".equals(name)) {
                    log("ExternalApprover PIN generated: " + Arrays.toString(a));
                }
                return null;
            }
        );
    }

    private static void ensureChannel() throws Exception {
        if (sChannel == null) {
            initWifiP2pReflection();
        }
    }

    private static Object makeActionListener(final String tag, final Runnable onOk) {
        return Proxy.newProxyInstance(
            WfdSinkDaemon.class.getClassLoader(), new Class<?>[]{sActLstCls},
            (p, m, a) -> {
                if ("onSuccess".equals(m.getName())) {
                    log("[P2P OK] " + tag);
                    if (onOk != null) onOk.run();
                } else if ("onFailure".equals(m.getName())) {
                    int reason = (a != null && a.length > 0 && a[0] instanceof Integer) ? (Integer) a[0] : -1;
                    log("[P2P FAIL] " + tag + " reason=" + reason);
                    sLastError = tag + " failed (" + reason + ")";
                }
                return null;
            }
        );
    }

    private static void handleConnectionRequested(int reqType, Object p2pConfig, Object p2pDevice) {
        try {
            String dName = (String) p2pDevice.getClass().getField("deviceName").get(p2pDevice);
            String dMac = (String) p2pDevice.getClass().getField("deviceAddress").get(p2pDevice);
            int port = extractWfdPort(p2pDevice);
            log("Incoming P2P connection request type=" + reqType + " from name=" + dName + " mac=" + dMac + " port=" + port);

            synchronized (LOCK) {
                if (dName != null && !dName.isEmpty()) sPeerName = dName;
                if (dMac != null && !dMac.isEmpty()) sPeerMac = dMac;
                if (port > 0) sPeerRtspPort = port;
                sP2pState = "CONNECTING";
                sStateSeq++;
            }

            if (sAutoAccept && dMac != null && !dMac.isEmpty()) {
                approvePeer(dMac, true);
                scheduleConnectionWatchdog();
            } else {
                synchronized (LOCK) {
                    sPendingPeerName = dName != null ? dName : "Miracast Device";
                    sPendingPeerMac = dMac != null ? dMac : "";
                    sP2pState = "AWAITING_APPROVAL";
                    sStateSeq++;
                }
            }
        } catch (Throwable t) {
            log("handleConnectionRequested err: " + t);
        }
    }

    private static void scheduleConnectionWatchdog() {
        // Backup poll for group info in case a vendor P2P stack completes group formation without firing listener
        for (int delayMs : new int[]{1200, 2600, 4500, 7000}) {
            postMainDelayed(() -> {
                if (!sEnabled || sGroupFormed) return;
                if (!"CONNECTING".equals(sP2pState)) return;
                requestGroupAndConnSnapshot();
            }, delayMs);
        }
    }

    private static void requestGroupAndConnSnapshot() {
        try {
            ensureChannel();
            Object connLst = Proxy.newProxyInstance(
                WfdSinkDaemon.class.getClassLoader(), new Class<?>[]{sConnInfoLstCls},
                (p, m, a) -> {
                    if ("onConnectionInfoAvailable".equals(m.getName()) && a != null && a.length > 0 && a[0] != null) {
                        Object info = a[0];
                        try {
                            boolean formed = (Boolean) info.getClass().getField("groupFormed").get(info);
                            if (formed && !sGroupFormed) {
                                Object grpLst = Proxy.newProxyInstance(
                                    WfdSinkDaemon.class.getClassLoader(), new Class<?>[]{sGroupInfoLstCls},
                                    (gp, gm, ga) -> {
                                        if ("onGroupInfoAvailable".equals(gm.getName())) {
                                            handleGroupFormed(info, ga != null && ga.length > 0 ? ga[0] : null);
                                        }
                                        return null;
                                    }
                                );
                                sMgrCls.getMethod("requestGroupInfo", sChanCls, sGroupInfoLstCls).invoke(sP2pMgr, sChannel, grpLst);
                            }
                        } catch (Throwable ignored) {}
                    }
                    return null;
                }
            );
            sMgrCls.getMethod("requestConnectionInfo", sChanCls, sConnInfoLstCls).invoke(sP2pMgr, sChannel, connLst);
        } catch (Throwable ignored) {}
    }

    private static void approvePeer(String macStr, boolean accept) {
        postMain(() -> {
            try {
                ensureChannel();
                Object mac = sMacCls.getMethod("fromString", String.class).invoke(null, macStr);
                int result = accept ? CONNECTION_REQUEST_ACCEPT : CONNECTION_REQUEST_REJECT;
                sMgrCls.getMethod("setConnectionRequestResult", sChanCls, sMacCls, int.class, sActLstCls)
                    .invoke(sP2pMgr, sChannel, mac, result, makeActionListener(accept ? "acceptPeer" : "rejectPeer", null));
                synchronized (LOCK) {
                    sPendingPeerName = "";
                    sPendingPeerMac = "";
                    if (!accept) sP2pState = sDiscoverable ? "LISTENING" : "IDLE";
                    sStateSeq++;
                }
            } catch (Throwable t) {
                log("approvePeer err: " + t);
            }
        });
    }

    private static int extractWfdPort(Object p2pDevice) {
        if (p2pDevice == null) return 7236;
        try {
            Method m = p2pDevice.getClass().getMethod("getWfdInfo");
            Object info = m.invoke(p2pDevice);
            if (info != null) {
                int port = (Integer) info.getClass().getMethod("getControlPort").invoke(info);
                if (port > 1024 && port < 65535) return port;
            }
        } catch (Throwable ignored) {}
        return 7236;
    }

    private static void registerP2pBroadcastReceiver() throws Exception {
        // Use WifiP2pManager.registerWifiP2pListener (Android 16/17) AND BroadcastReceiver fallback!
        // Note: BroadcastReceiver subclass requires android.content.BroadcastReceiver;
        // we can register via WifiP2pManager.registerWifiP2pListener (pure interface -> Dynamic Proxy!)
        try {
            Class<?> lstCls = Class.forName("android.net.wifi.p2p.WifiP2pManager$WifiP2pListener");
            Object listener = Proxy.newProxyInstance(
                WfdSinkDaemon.class.getClassLoader(), new Class<?>[]{lstCls},
                (p, m, a) -> {
                    handleP2pListenerEvent(m.getName(), a);
                    return null;
                }
            );
            Executor directExec = Runnable::run;
            sMgrCls.getMethod("registerWifiP2pListener", Executor.class, lstCls)
                .invoke(sP2pMgr, directExec, listener);
            log("Registered native Android 17 WifiP2pListener cleanly!");
        } catch (Throwable t) {
            log("registerWifiP2pListener fallback note: " + t);
        }
    }

    private static void handleP2pListenerEvent(String method, Object[] args) {
        log("[P2P EVENT] " + method + " " + (args != null ? Arrays.toString(args) : ""));
        try {
            if ("onListenStateChanged".equals(method) && args != null && args.length > 0) {
                int state = (Integer) args[0]; // 1 = STOPPED, 2 = STARTED
                boolean started = (state == 2);
                synchronized (LOCK) {
                    sDiscoverable = started;
                    if (started && !sGroupFormed) sP2pState = "LISTENING";
                    sStateSeq++;
                }
                // Keep discoverable continuously while enabled & not yet connected
                if (!started && sEnabled && !sGroupFormed) {
                    postMainDelayed(WfdSinkDaemon::rearmListenIfNeeded, 500);
                }
            } else if ("onGroupCreated".equals(method) && args != null && args.length >= 2) {
                // onGroupCreated(WifiP2pInfo info, WifiP2pGroup group)
                handleGroupFormed(args[0], args[1]);
            } else if ("onGroupJoined".equals(method) && args != null && args.length >= 2) {
                handleGroupFormed(args[0], args[1]);
            } else if ("onGroupRemoved".equals(method)) {
                handleGroupRemoved();
            } else if ("onGroupNegotiationRejectedByUser".equals(method)) {
                synchronized (LOCK) {
                    sP2pState = sEnabled ? "LISTENING" : "IDLE";
                    sLastError = "Connection rejected";
                    sStateSeq++;
                }
            } else if ("onPeerClientJoined".equals(method) && args != null && args.length >= 2) {
                handleGroupFormed(args[0], args[1]);
            } else if ("onPeerClientDisconnected".equals(method)) {
                handleGroupRemoved();
            } else if ("onP2pStateChanged".equals(method) && args != null && args.length > 0) {
                int st = (Integer) args[0]; // 2 = ENABLED
                if (st == 2 && sEnabled && !sGroupFormed) {
                    postMainDelayed(WfdSinkDaemon::applySinkAdvertising, 250);
                }
            } else if ("onDeviceConfigurationChanged".equals(method) && args != null && args.length > 0 && args[0] != null) {
                // Auto-Guard: only once initial PRIMARY_SINK is armed, if anything drifts WFD IE away, re-assert (debounced)!
                if (sEnabled && sSinkArmed && !sGroupFormed) {
                    try {
                        Object wfd = args[0].getClass().getMethod("getWfdInfo").invoke(args[0]);
                        int devType = (wfd != null) ? (Integer) wfd.getClass().getMethod("getDeviceType").invoke(wfd) : -1;
                        boolean wfdEn = (wfd != null) && (Boolean) wfd.getClass().getMethod("isEnabled").invoke(wfd);
                        long now = System.currentTimeMillis();
                        if ((!wfdEn || devType != WFD_DEVICE_TYPE_PRIMARY_SINK) && (now - sLastGuardMs) > 1500L) {
                            sLastGuardMs = now;
                            log("WFD IE drift detected (enabled=" + wfdEn + " type=" + devType + ") -> re-asserting PRIMARY_SINK");
                            postMainDelayed(WfdSinkDaemon::applySinkAdvertising, 250);
                        }
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable t) {
            log("handleP2pListenerEvent err: " + t);
        }
    }

    private static void handleGroupFormed(Object p2pInfo, Object p2pGroup) {
        try {
            boolean formed = (Boolean) p2pInfo.getClass().getField("groupFormed").get(p2pInfo);
            boolean isGo = (Boolean) p2pInfo.getClass().getField("isGroupOwner").get(p2pInfo);
            InetAddress goAddr = (InetAddress) p2pInfo.getClass().getField("groupOwnerAddress").get(p2pInfo);
            String goIp = goAddr != null ? goAddr.getHostAddress() : "";

            String peerName = sPeerName;
            String peerMac = sPeerMac;
            int rtspPort = sPeerRtspPort > 0 ? sPeerRtspPort : 7236;
            String iface = "p2p0";

            if (p2pGroup != null) {
                try {
                    String ifn = (String) p2pGroup.getClass().getMethod("getInterface").invoke(p2pGroup);
                    if (ifn != null && !ifn.isEmpty()) iface = ifn;
                } catch (Throwable ignored) {}

                if (isGo) {
                    @SuppressWarnings("unchecked")
                    Collection<Object> clients = (Collection<Object>) p2pGroup.getClass().getMethod("getClientList").invoke(p2pGroup);
                    if (clients != null && !clients.isEmpty()) {
                        Object client = clients.iterator().next();
                        String n = (String) client.getClass().getField("deviceName").get(client);
                        String m = (String) client.getClass().getField("deviceAddress").get(client);
                        if (n != null && !n.isEmpty()) peerName = n;
                        if (m != null && !m.isEmpty()) peerMac = m;
                        int cp = extractWfdPort(client);
                        if (cp > 0) rtspPort = cp;
                    }
                } else {
                    Object owner = p2pGroup.getClass().getMethod("getOwner").invoke(p2pGroup);
                    if (owner != null) {
                        String n = (String) owner.getClass().getField("deviceName").get(owner);
                        String m = (String) owner.getClass().getField("deviceAddress").get(owner);
                        if (n != null && !n.isEmpty()) peerName = n;
                        if (m != null && !m.isEmpty()) peerMac = m;
                        int cp = extractWfdPort(owner);
                        if (cp > 0) rtspPort = cp;
                    }
                }
            }

            log("P2P Group Formed: formed=" + formed + " isGo=" + isGo + " goIp=" + goIp +
                " iface=" + iface + " peer=" + peerName + " (" + peerMac + ") port=" + rtspPort);

            if (!formed) return;

            synchronized (LOCK) {
                sGroupFormed = true;
                sIsGroupOwner = isGo;
                sPeerName = peerName != null && !peerName.isEmpty() ? peerName : "Miracast Source";
                sPeerMac = peerMac != null ? peerMac : "";
                sPeerRtspPort = rtspPort;
                sPendingPeerName = "";
                sPendingPeerMac = "";
                if (!isGo && !goIp.isEmpty()) {
                    sPeerIp = goIp;
                    sP2pState = "CONNECTED";
                } else {
                    sPeerIp = "";
                    sP2pState = "RESOLVING_IP";
                }
                sStateSeq++;
            }

            if (isGo) {
                final String targetMac = peerMac;
                final String targetIface = iface;
                if (sIpResolveTask != null) sIpResolveTask.cancel(true);
                sIpResolveTask = sIpResolverExec.submit(() -> resolveClientIpLoop(targetMac, targetIface));
            }
        } catch (Throwable t) {
            log("handleGroupFormed err: " + t);
        }
    }

    private static void resolveClientIpLoop(String targetMac, String iface) {
        String normMac = targetMac != null ? targetMac.toLowerCase(Locale.US) : "";
        for (int i = 0; i < 60 && sGroupFormed && sEnabled; i++) {
            String ip = lookupIpFromNeighbors(normMac, iface);
            if (ip != null && !ip.isEmpty() && !ip.equals("192.168.49.1")) {
                log("Resolved P2P client IP=" + ip + " for mac=" + normMac + " iface=" + iface);
                synchronized (LOCK) {
                    if (sGroupFormed) {
                        sPeerIp = ip;
                        sP2pState = "CONNECTED";
                        sStateSeq++;
                    }
                }
                return;
            }
            try { Thread.sleep(150); } catch (InterruptedException e) { return; }
        }
        log("Timed out resolving P2P client IP for mac=" + normMac);
        synchronized (LOCK) {
            if (sGroupFormed && sPeerIp.isEmpty()) {
                sLastError = "Peer DHCP IP timeout";
                sStateSeq++;
            }
        }
    }

    private static String getLocalIpv4(String iface) {
        try {
            NetworkInterface ni = NetworkInterface.getByName(iface);
            if (ni != null) {
                Enumeration<InetAddress> addrs = ni.getInetAddresses();
                while (addrs.hasMoreElements()) {
                    InetAddress a = addrs.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
                        return a.getHostAddress();
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "192.168.49.1";
    }

    private static String lookupIpFromNeighbors(String normMac, String iface) {
        String myIp = getLocalIpv4(iface);
        // 1. Try `ip -4 neigh show` across ANY P2P subnet (not hardcoded to 192.168.49.x!)
        try {
            Process p = Runtime.getRuntime().exec(new String[]{"ip", "-4", "neigh", "show"});
            BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()));
            String fallbackIp = null;
            String line;
            while ((line = br.readLine()) != null) {
                String lower = line.toLowerCase(Locale.US);
                if (!lower.contains("p2p") && (iface == null || !lower.contains(iface.toLowerCase(Locale.US)))) continue;
                if (lower.contains("failed")) continue;
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 1 && !parts[0].equals(myIp) && parts[0].indexOf('.') > 0) {
                    if (!normMac.isEmpty() && lower.contains(normMac)) {
                        br.close();
                        p.waitFor();
                        return parts[0];
                    }
                    if (fallbackIp == null) fallbackIp = parts[0];
                }
            }
            br.close();
            p.waitFor();
            if (fallbackIp != null) return fallbackIp;
        } catch (Throwable ignored) {}

        // 2. Try /proc/net/arp
        try (BufferedReader br = new BufferedReader(new FileReader("/proc/net/arp"))) {
            String line = br.readLine();
            String fallbackIp = null;
            while ((line = br.readLine()) != null) {
                String[] parts = line.trim().split("\\s+");
                if (parts.length >= 6 && !parts[0].equals(myIp) && parts[5].toLowerCase(Locale.US).contains("p2p")) {
                    if (!normMac.isEmpty() && parts[3].equalsIgnoreCase(normMac)) return parts[0];
                    if (fallbackIp == null && !parts[3].equals("00:00:00:00:00:00")) fallbackIp = parts[0];
                }
            }
            if (fallbackIp != null) return fallbackIp;
        } catch (Throwable ignored) {}
        return null;
    }

    private static void handleGroupRemoved() {
        log("P2P Group removed");
        if (sIpResolveTask != null) sIpResolveTask.cancel(true);
        synchronized (LOCK) {
            sGroupFormed = false;
            sIsGroupOwner = false;
            sPeerIp = "";
            sPeerName = "";
            sPeerMac = "";
            sPeerRtspPort = 7236;
            sPendingPeerName = "";
            sPendingPeerMac = "";
            sP2pState = sEnabled ? "LISTENING" : "IDLE";
            sStateSeq++;
        }
        if (sEnabled) {
            postMainDelayed(WfdSinkDaemon::applySinkAdvertising, 400);
        }
    }

    private static void startSink(String name, boolean autoAccept) {
        synchronized (LOCK) {
            if (name != null && !name.trim().isEmpty()) sDeviceName = name.trim();
            sAutoAccept = autoAccept;
            sEnabled = true;
            sSinkArmed = false;
            sLastError = "";
            sP2pState = "STARTING";
            sStateSeq++;
        }

        postMain(() -> {
            try {
                ensureChannel();
                // Wake P2P into InactiveState first
                sMgrCls.getMethod("startListening", sChanCls, sActLstCls)
                    .invoke(sP2pMgr, sChannel, makeActionListener("startListenWake", () ->
                        postMainDelayed(WfdSinkDaemon::applySinkAdvertising, 200)
                    ));
            } catch (Throwable t) {
                log("startSink err: " + t);
                sLastError = "startSink: " + t.getMessage();
            }
        });
    }

    private static void applySinkAdvertising() {
        if (!sEnabled || sGroupFormed) return;
        try {
            ensureChannel();
            // 1. Set Miracast Sink mode (tells Wi-Fi driver/firmware to optimize P2P for Sink reception)
            try {
                sMgrCls.getMethod("setMiracastMode", int.class).invoke(sP2pMgr, MIRACAST_SINK);
            } catch (Throwable t) {
                log("setMiracastMode(SINK) warn: " + t);
            }

            // 2. Set friendly discoverable name
            sMgrCls.getMethod("setDeviceName", sChanCls, String.class, sActLstCls)
                .invoke(sP2pMgr, sChannel, sDeviceName, makeActionListener("setDeviceName(" + sDeviceName + ")", null));

            // 3. Advertise WFD Primary Sink IE (DeviceInfo=0x0011: PRIMARY_SINK | SESSION_AVAILABLE, port=7236, 300 Mbps)
            Object wfd = sWfdInfoCls.getConstructor().newInstance();
            sWfdInfoCls.getMethod("setEnabled", boolean.class).invoke(wfd, true);
            sWfdInfoCls.getMethod("setDeviceType", int.class).invoke(wfd, WFD_DEVICE_TYPE_PRIMARY_SINK);
            sWfdInfoCls.getMethod("setSessionAvailable", boolean.class).invoke(wfd, true);
            sWfdInfoCls.getMethod("setControlPort", int.class).invoke(wfd, 7236);
            sWfdInfoCls.getMethod("setMaxThroughput", int.class).invoke(wfd, 300);
            sMgrCls.getMethod("setWfdInfo", sChanCls, sWfdInfoCls, sActLstCls)
                .invoke(sP2pMgr, sChannel, wfd, makeActionListener("setWfdInfo(PRIMARY_SINK)", () -> {
                    sSinkArmed = true;
                }));

            // 4. Attach wildcard ExternalApprover for seamless incoming P2P connection handling
            if (!sApproverAttached && !sApproverPending) {
                try {
                    sApproverPending = true;
                    Object bcast = sMacCls.getField("BROADCAST_ADDRESS").get(null);
                    sMgrCls.getMethod("addExternalApprover", sChanCls, sMacCls, sExtAppCls)
                        .invoke(sP2pMgr, sChannel, bcast, sApproverProxy);
                } catch (Throwable t) {
                    sApproverPending = false;
                    log("addExternalApprover warn: " + t);
                }
            }

            // 5. Enter continuous P2P Listen mode so phones discover us immediately
            sMgrCls.getMethod("startListening", sChanCls, sActLstCls)
                .invoke(sP2pMgr, sChannel, makeActionListener("startListening", () -> {
                    synchronized (LOCK) {
                        sDiscoverable = true;
                        if (!sGroupFormed) sP2pState = "LISTENING";
                        sStateSeq++;
                    }
                }));
        } catch (Throwable t) {
            log("applySinkAdvertising err: " + t);
            sLastError = "advertise: " + t.getMessage();
        }
    }

    private static void rearmListenIfNeeded() {
        if (!sEnabled || sGroupFormed) return;
        applySinkAdvertising();
    }

    private static void disconnectGroupOnly() {
        postMain(() -> {
            try {
                ensureChannel();
                sMgrCls.getMethod("removeGroup", sChanCls, sActLstCls)
                    .invoke(sP2pMgr, sChannel, makeActionListener("removeGroup", null));
            } catch (Throwable t) {
                log("disconnectGroupOnly err: " + t);
            }
            handleGroupRemoved();
        });
    }

    private static void stopSink() {
        final boolean hadGroup;
        synchronized (LOCK) {
            hadGroup = sGroupFormed;
            sEnabled = false;
            sDiscoverable = false;
            sGroupFormed = false;
            sIsGroupOwner = false;
            sPeerIp = "";
            sPeerName = "";
            sPeerMac = "";
            sPendingPeerName = "";
            sPendingPeerMac = "";
            sP2pState = "IDLE";
            sLastError = "";
            sStateSeq++;
        }
        if (sIpResolveTask != null) sIpResolveTask.cancel(true);

        postMain(() -> {
            sSinkArmed = false;
            try {
                ensureChannel();
                if (sApproverAttached || sApproverPending) {
                    try {
                        Object bcast = sMacCls.getField("BROADCAST_ADDRESS").get(null);
                        sMgrCls.getMethod("removeExternalApprover", sChanCls, sMacCls, sActLstCls)
                            .invoke(sP2pMgr, sChannel, bcast, makeActionListener("removeApprover", null));
                    } catch (Throwable ignored) {}
                    sApproverAttached = false;
                    sApproverPending = false;
                }
                sMgrCls.getMethod("stopListening", sChanCls, sActLstCls)
                    .invoke(sP2pMgr, sChannel, makeActionListener("stopListening", null));
                if (hadGroup) {
                    sMgrCls.getMethod("removeGroup", sChanCls, sActLstCls)
                        .invoke(sP2pMgr, sChannel, makeActionListener("removeGroup", null));
                }
                try {
                    sMgrCls.getMethod("setMiracastMode", int.class).invoke(sP2pMgr, MIRACAST_DISABLED);
                } catch (Throwable ignored) {}

                // Restore WFD info back to Source so tablet's Cast-OUT works immediately
                Object wfd = sWfdInfoCls.getConstructor().newInstance();
                sWfdInfoCls.getMethod("setEnabled", boolean.class).invoke(wfd, true);
                sWfdInfoCls.getMethod("setDeviceType", int.class).invoke(wfd, WFD_DEVICE_TYPE_SOURCE);
                sWfdInfoCls.getMethod("setSessionAvailable", boolean.class).invoke(wfd, true);
                sWfdInfoCls.getMethod("setControlPort", int.class).invoke(wfd, 7236);
                sWfdInfoCls.getMethod("setMaxThroughput", int.class).invoke(wfd, 50);
                sMgrCls.getMethod("setWfdInfo", sChanCls, sWfdInfoCls, sActLstCls)
                    .invoke(sP2pMgr, sChannel, wfd, makeActionListener("restoreSourceWfdInfo", null));
            } catch (Throwable t) {
                log("stopSink err: " + t);
            }
        });
    }

    private static void postMain(Runnable r) {
        try {
            sHandler.getClass().getMethod("post", Runnable.class).invoke(sHandler, r);
        } catch (Throwable t) {
            log("postMain err: " + t);
        }
    }

    private static void postMainDelayed(Runnable r, long delayMs) {
        try {
            sHandler.getClass().getMethod("postDelayed", Runnable.class, long.class).invoke(sHandler, r, delayMs);
        } catch (Throwable t) {
            log("postMainDelayed err: " + t);
        }
    }

    private static String readSetting(String ns, String key) {
        try {
            Object cr = sCtx.getClass().getMethod("getContentResolver").invoke(sCtx);
            Class<?> globalCls = Class.forName("android.provider.Settings$Global");
            Class<?> crCls = Class.forName("android.content.ContentResolver");
            String val = (String) globalCls.getMethod("getString", crCls, String.class).invoke(null, cr, key);
            return val != null ? val.trim() : null;
        } catch (Throwable t) {
            log("readSetting(" + key + ") err: " + t);
            return null;
        }
    }

    private static void writeSetting(String ns, String key, String val) {
        try {
            Object cr = sCtx.getClass().getMethod("getContentResolver").invoke(sCtx);
            Class<?> globalCls = Class.forName("android.provider.Settings$Global");
            Class<?> crCls = Class.forName("android.content.ContentResolver");
            boolean ok = (Boolean) globalCls.getMethod("putString", crCls, String.class, String.class).invoke(null, cr, key, val);
            log("Settings.Global.putString(" + key + "=" + val + ") -> " + ok);
        } catch (Throwable t) {
            log("writeSetting(" + key + "=" + val + ") err: " + t);
        }
    }

    // ==================== Lightweight Loopback HTTP/JSON Control Server ====================

    private static void runHttpServer() {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        while (true) {
            try (ServerSocket ss = new ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"))) {
                log("HTTP server bound to 127.0.0.1:" + PORT);
                while (true) {
                    Socket s = ss.accept();
                    pool.submit(() -> handleClient(s));
                }
            } catch (Throwable t) {
                log("HTTP server err: " + t);
                try { Thread.sleep(1000); } catch (InterruptedException ignored) {}
            }
        }
    }

    private static void handleClient(Socket sock) {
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
                String name = q.getOrDefault("name", sDeviceName);
                boolean auto = !"0".equals(q.getOrDefault("autoAccept", sAutoAccept ? "1" : "0"));
                startSink(name, auto);
            } else if ("/stop".equals(path)) {
                stopSink();
            } else if ("/disconnect".equals(path)) {
                disconnectGroupOnly();
            } else if ("/rename".equals(path)) {
                String name = q.get("name");
                if (name != null && !name.trim().isEmpty()) {
                    synchronized (LOCK) { sDeviceName = name.trim(); sStateSeq++; }
                    if (sEnabled && !sGroupFormed) postMain(WfdSinkDaemon::applySinkAdvertising);
                }
            } else if ("/autoaccept".equals(path)) {
                boolean auto = !"0".equals(q.getOrDefault("enabled", "1"));
                synchronized (LOCK) { sAutoAccept = auto; sStateSeq++; }
            } else if ("/approve".equals(path)) {
                String mac = q.getOrDefault("mac", sPendingPeerMac);
                boolean accept = !"0".equals(q.getOrDefault("accept", "1"));
                if (mac != null && !mac.isEmpty()) approvePeer(mac, accept);
            }

            String json = buildStatusJson();
            byte[] body = json.getBytes(StandardCharsets.UTF_8);
            OutputStream out = s.getOutputStream();
            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: " + body.length + "\r\nConnection: close\r\n\r\n";
            out.write(hdr.getBytes(StandardCharsets.US_ASCII));
            out.write(body);
            out.flush();
        } catch (Throwable ignored) {}
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", "");
    }

    private static String buildStatusJson() {
        synchronized (LOCK) {
            return "{" +
                "\"enabled\":" + sEnabled + "," +
                "\"discoverable\":" + sDiscoverable + "," +
                "\"autoAccept\":" + sAutoAccept + "," +
                "\"approverAttached\":" + sApproverAttached + "," +
                "\"deviceName\":\"" + esc(sDeviceName) + "\"," +
                "\"p2pState\":\"" + esc(sP2pState) + "\"," +
                "\"groupFormed\":" + sGroupFormed + "," +
                "\"isGroupOwner\":" + sIsGroupOwner + "," +
                "\"peerName\":\"" + esc(sPeerName) + "\"," +
                "\"peerMac\":\"" + esc(sPeerMac) + "\"," +
                "\"peerIp\":\"" + esc(sPeerIp) + "\"," +
                "\"rtspPort\":" + sPeerRtspPort + "," +
                "\"pendingPeerName\":\"" + esc(sPendingPeerName) + "\"," +
                "\"pendingPeerMac\":\"" + esc(sPendingPeerMac) + "\"," +
                "\"lastError\":\"" + esc(sLastError) + "\"," +
                "\"seq\":" + sStateSeq +
                "}";
        }
    }

    private static void log(String msg) {
        System.out.println("[WfdSinkDaemon] " + msg);
        System.out.flush();
    }
}
