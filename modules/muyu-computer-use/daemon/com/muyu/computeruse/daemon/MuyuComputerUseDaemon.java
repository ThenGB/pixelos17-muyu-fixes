package com.muyu.computeruse.daemon;

import android.content.Context;
import android.os.Looper;

import java.io.BufferedReader;
import java.io.BufferedWriter;
import java.io.DataOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Muyu Computer Use Daemon (v1.0.0)
 * - Idle 0% CPU until START is invoked via muyu-cu CLI or TCP 127.0.0.1:47899
 * - Creates an isolated VirtualDisplay (OWN_DISPLAY_GROUP + OWN_FOCUS + External Display Settings)
 * - Launches the expandable/collapsible SidebarOverlayService on Display 0
 * - Streams live preview frames (FRAME) and injects isolated touch/swipe/key/text input.
 */
public final class MuyuComputerUseDaemon {
    public static final int PORT = 47899;

    private static Context sCtx;
    private static VirtualDisplayController sVd;
    private static VirtualInputInjector sInput;
    private static final ExecutorService sPool = Executors.newCachedThreadPool();

    private static volatile String sLastAction = "Ready";
    private static volatile float sRippleX = -1f;
    private static volatile float sRippleY = -1f;
    private static final AtomicLong sRippleSeq = new AtomicLong(0);

    public static void main(String[] args) {
        try {
            System.out.println("=== MuyuComputerUseDaemon v1.0.0 starting ===");
            Looper.prepareMainLooper();

            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object at = atCls.getMethod("systemMain").invoke(null);
            sCtx = (Context) atCls.getMethod("getSystemContext").invoke(at);

            sInput = new VirtualInputInjector();
            sVd = new VirtualDisplayController(sCtx);

            Thread serverThread = new Thread(MuyuComputerUseDaemon::runServer, "muyu-cu-ctl");
            serverThread.setDaemon(false);
            serverThread.start();

            System.out.println("[ComputerUse] Ready on 127.0.0.1:" + PORT + " (idle 0% CPU)");
            Looper.loop();
        } catch (Throwable t) {
            t.printStackTrace();
            System.exit(1);
        }
    }

    private static void runServer() {
        try (ServerSocket srv = new ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"))) {
            while (true) {
                Socket cli = srv.accept();
                sPool.execute(() -> handleClient(cli));
            }
        } catch (Throwable t) {
            System.err.println("[ComputerUse] Control server error: " + t);
            System.exit(2);
        }
    }

    private static void handleClient(Socket cli) {
        try (Socket s = cli;
             BufferedReader in = new BufferedReader(new InputStreamReader(s.getInputStream(), StandardCharsets.UTF_8))) {
            s.setSoTimeout(15000);
            String line = in.readLine();
            String trimmed = (line == null ? "" : line.trim());
            if ("FRAME".equalsIgnoreCase(trimmed)) {
                byte[] jpg = sVd.isRunning() ? sVd.encodeLatestFrameJpeg(72) : null;
                DataOutputStream dos = new DataOutputStream(s.getOutputStream());
                if (jpg == null) {
                    dos.writeInt(0);
                } else {
                    dos.writeInt(jpg.length);
                    dos.write(jpg);
                }
                dos.flush();
                return;
            }
            String resp = dispatch(trimmed);
            BufferedWriter out = new BufferedWriter(new OutputStreamWriter(s.getOutputStream(), StandardCharsets.UTF_8));
            out.write(resp);
            out.write('\n');
            out.flush();
        } catch (Throwable t) {
            System.err.println("[ComputerUse] Client error: " + t);
        }
    }

    private static void recordAction(String label, float rx, float ry) {
        sLastAction = label;
        if (rx >= 0 && ry >= 0) {
            sRippleX = rx;
            sRippleY = ry;
            sRippleSeq.incrementAndGet();
        }
    }

    private static String dispatch(String line) {
        if (line.isEmpty()) return "{\"ok\":false,\"error\":\"empty command\"}";
        String[] parts = line.split("\\s+", 6);
        String cmd = parts[0].toUpperCase();
        try {
            switch (cmd) {
                case "STATUS":
                    return statusJson();

                case "START": {
                    int w = parts.length > 1 ? Integer.parseInt(parts[1]) : 1920;
                    int h = parts.length > 2 ? Integer.parseInt(parts[2]) : 1080;
                    int dpi = parts.length > 3 ? Integer.parseInt(parts[3]) : 240;
                    int fps = parts.length > 4 ? Integer.parseInt(parts[4]) : 60;
                    boolean expanded = parts.length > 5 && "expanded".equalsIgnoreCase(parts[5]);
                    runCmd("settings", "put", "secure", "--user", "0", "mirror_built_in_display", "0");
                    int did = sVd.start(w, h, dpi, fps);
                    recordAction("Virtual Display #" + did + " active", -1, -1);
                    notifySidebar("show", did, sVd.getWidth(), sVd.getHeight(), expanded);
                    return statusJson();
                }

                case "STOP": {
                    sVd.stop();
                    recordAction("Stopped", -1, -1);
                    notifySidebar("hide", -1, 0, 0, false);
                    return statusJson();
                }

                case "SIDEBAR": {
                    if (!sVd.isRunning()) return "{\"ok\":false,\"error\":\"computer use not running\"}";
                    String mode = parts.length > 1 ? parts[1].toLowerCase() : "toggle";
                    notifySidebar(mode, sVd.getDisplayId(), sVd.getWidth(), sVd.getHeight(), "expand".equals(mode));
                    return "{\"ok\":true,\"sidebar\":\"" + esc(mode) + "\"}";
                }

                case "TAP": {
                    int did = requireDisplay();
                    float x = Float.parseFloat(parts[1]);
                    float y = Float.parseFloat(parts[2]);
                    sInput.tap(did, x, y);
                    recordAction("Tap (" + Math.round(x) + ", " + Math.round(y) + ")", x, y);
                    return "{\"ok\":true,\"displayId\":" + did + ",\"action\":\"tap\",\"x\":" + Math.round(x) + ",\"y\":" + Math.round(y) + "}";
                }

                case "SWIPE": {
                    int did = requireDisplay();
                    float x1 = Float.parseFloat(parts[1]);
                    float y1 = Float.parseFloat(parts[2]);
                    float x2 = Float.parseFloat(parts[3]);
                    float y2 = Float.parseFloat(parts[4]);
                    int dur = parts.length > 5 ? Integer.parseInt(parts[5]) : 280;
                    sInput.swipe(did, x1, y1, x2, y2, dur);
                    recordAction("Swipe (" + Math.round(x1) + "," + Math.round(y1)
                            + ")->(" + Math.round(x2) + "," + Math.round(y2) + ")", x2, y2);
                    return "{\"ok\":true,\"displayId\":" + did + ",\"action\":\"swipe\"}";
                }

                case "KEY": {
                    int did = requireDisplay();
                    int code = Integer.parseInt(parts[1]);
                    sInput.key(did, code);
                    recordAction("Key " + code, -1, -1);
                    return "{\"ok\":true,\"displayId\":" + did + ",\"action\":\"key\",\"keyCode\":" + code + "}";
                }

                case "TEXT": {
                    int did = requireDisplay();
                    String payload = line.length() > 5 ? line.substring(5) : "";
                    sInput.text(did, payload);
                    recordAction("Text: " + (payload.length() > 24 ? payload.substring(0, 24) + "…" : payload), -1, -1);
                    return "{\"ok\":true,\"displayId\":" + did + ",\"action\":\"text\",\"length\":" + payload.length() + "}";
                }

                case "LAUNCH": {
                    int did = requireDisplay();
                    String target = parts.length > 1 ? parts[1] : "";
                    if (target.isEmpty()) return "{\"ok\":false,\"error\":\"missing package or component\"}";
                    boolean ok = launchOnDisplay(did, target);
                    recordAction("Launch " + target, -1, -1);
                    return "{\"ok\":" + ok + ",\"displayId\":" + did + ",\"target\":\"" + esc(target) + "\"}";
                }

                case "SCREENSHOT": {
                    int did = requireDisplay();
                    String path = parts.length > 1 ? parts[1] : "/data/local/tmp/muyu_cu_screen.jpg";
                    int quality = parts.length > 2 ? Integer.parseInt(parts[2]) : 85;
                    boolean ok = sVd.saveScreenshot(path, quality);
                    return "{\"ok\":" + ok + ",\"displayId\":" + did + ",\"path\":\"" + esc(path)
                            + "\",\"width\":" + sVd.getWidth() + ",\"height\":" + sVd.getHeight() + "}";
                }

                default:
                    return "{\"ok\":false,\"error\":\"unknown command: " + esc(cmd) + "\"}";
            }
        } catch (Throwable t) {
            return "{\"ok\":false,\"error\":\"" + esc(t.toString()) + "\"}";
        }
    }

    private static void notifySidebar(String cmd, int displayId, int w, int h, boolean expanded) {
        sPool.execute(() -> {
            try {
                runCmd("am", "start-foreground-service", "--user", "0",
                        "-n", "com.muyu.computeruse/.SidebarOverlayService",
                        "--es", "cmd", cmd,
                        "--ei", "displayId", String.valueOf(displayId),
                        "--ei", "width", String.valueOf(w),
                        "--ei", "height", String.valueOf(h),
                        "--ez", "expanded", String.valueOf(expanded));
            } catch (Throwable t) {
                System.err.println("[ComputerUse] notifySidebar err: " + t);
            }
        });
    }

    private static int runCmd(String... args) {
        try {
            Process p = new ProcessBuilder(args).redirectErrorStream(true).start();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
                while (br.readLine() != null) {}
            }
            return p.waitFor();
        } catch (Throwable t) {
            return -1;
        }
    }

    private static int requireDisplay() {
        int did = sVd.getDisplayId();
        if (!sVd.isRunning() || did <= 0) {
            throw new IllegalStateException("Computer Use virtual display is not running (run 'muyu-cu start' first)");
        }
        return did;
    }

    private static boolean launchOnDisplay(int displayId, String target) throws Exception {
        Process p;
        if (target.contains("/")) {
            p = new ProcessBuilder("am", "start", "--user", "0", "--display", String.valueOf(displayId), "-n", target)
                    .redirectErrorStream(true).start();
        } else {
            Process rp = new ProcessBuilder("cmd", "package", "resolve-activity", "--brief", target)
                    .redirectErrorStream(true).start();
            String comp = null;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(rp.getInputStream()))) {
                String l;
                while ((l = br.readLine()) != null) {
                    if (l.contains("/")) comp = l.trim();
                }
            }
            rp.waitFor();
            if (comp != null && !comp.isEmpty()) {
                p = new ProcessBuilder("am", "start", "--user", "0", "--display", String.valueOf(displayId), "-n", comp)
                        .redirectErrorStream(true).start();
            } else {
                p = new ProcessBuilder("am", "start", "--user", "0", "--display", String.valueOf(displayId),
                        "-a", "android.intent.action.MAIN", "-c", "android.intent.category.LAUNCHER", target)
                        .redirectErrorStream(true).start();
            }
        }
        return p.waitFor() == 0;
    }

    private static String statusJson() {
        return "{\"ok\":true,\"running\":" + sVd.isRunning()
                + ",\"displayId\":" + sVd.getDisplayId()
                + ",\"width\":" + sVd.getWidth()
                + ",\"height\":" + sVd.getHeight()
                + ",\"dpi\":" + sVd.getDpi()
                + ",\"fps\":" + sVd.getFps()
                + ",\"lastAction\":\"" + esc(sLastAction) + "\""
                + ",\"rippleX\":" + Math.round(sRippleX)
                + ",\"rippleY\":" + Math.round(sRippleY)
                + ",\"rippleSeq\":" + sRippleSeq.get() + "}";
    }

    private static String esc(String s) {
        if (s == null) return "";
        return s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ").replace("\r", "");
    }
}
