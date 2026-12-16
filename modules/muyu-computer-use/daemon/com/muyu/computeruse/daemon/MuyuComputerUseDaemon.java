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
 * Muyu Computer Use Daemon (v1.2.0)
 * - Strictly isolated VirtualDisplay with STEAL_TOP_FOCUS_DISABLED + OWN_DISPLAY_GROUP + OWN_FOCUS
 *   so Display 0 touch/mouse/keyboard focus NEVER leaks or bounces.
 * - Actively purges auto-spawned SecondaryDisplayLauncher / Desk / MinimizedDesk tasks on start.
 * - Auto-destroys VirtualDisplay on RETURN (unless 'keep' is passed), cleans all stacks before release,
 *   sweeps zombie displays on startup/start/stop, and registers a JVM shutdown hook.
 * - Ultra-low-bandwidth adaptive WEBP_LOSSY framing with dirty-frame sequence caching (0 bytes idle).
 */
public final class MuyuComputerUseDaemon {
    public static final int PORT = 47899;

    private static Context sCtx;
    private static VirtualDisplayController sVd;
    private static VirtualInputInjector sInput;
    private static final ExecutorService sPool = Executors.newFixedThreadPool(8);

    private static volatile String sLastAction = "Ready";
    private static volatile String sLastTarget = "";
    private static volatile float sRippleX = -1f;
    private static volatile float sRippleY = -1f;
    private static final AtomicLong sRippleSeq = new AtomicLong(0);
    private static Object sAtm;
    private static java.lang.reflect.Method sFocusTopTaskMethod;
    private static Object sWm;
    private static java.lang.reflect.Method sMoveDisplayToTopMethod;

    private static void initFocusRestorer() {
        try {
            Class<?> atmCls = Class.forName("android.app.ActivityTaskManager");
            sAtm = atmCls.getMethod("getService").invoke(null);
            if (sAtm != null) {
                try {
                    sFocusTopTaskMethod = sAtm.getClass().getMethod("focusTopTask", int.class);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
        try {
            Class<?> wmgCls = Class.forName("android.view.WindowManagerGlobal");
            sWm = wmgCls.getMethod("getWindowManagerService").invoke(null);
            if (sWm != null) {
                for (java.lang.reflect.Method m : sWm.getClass().getMethods()) {
                    if ("moveDisplayToTop".equals(m.getName()) && m.getParameterCount() == 2) {
                        sMoveDisplayToTopMethod = m;
                        break;
                    }
                }
            }
        } catch (Throwable ignored) {}
        System.out.println("[ComputerUse] FocusRestorer ready: focusTopTask="
                + (sFocusTopTaskMethod != null) + " moveDisplayToTop=" + (sMoveDisplayToTopMethod != null));
    }

    private static void restoreMainDisplayFocusNow() {
        try {
            if (sFocusTopTaskMethod != null && sAtm != null) {
                sFocusTopTaskMethod.invoke(sAtm, 0);
                return;
            }
        } catch (Throwable ignored) {}
        try {
            if (sMoveDisplayToTopMethod != null && sWm != null) {
                sMoveDisplayToTopMethod.invoke(sWm, 0, "muyu-cu-keep-main-focus");
            }
        } catch (Throwable ignored) {}
    }

    private static void restoreMainDisplayFocus() {
        restoreMainDisplayFocusNow();
        sPool.execute(() -> {
            try {
                Thread.sleep(90);
                restoreMainDisplayFocusNow();
            } catch (Throwable ignored) {}
        });
    }

    public static void main(String[] args) {
        try {
            System.out.println("=== MuyuComputerUseDaemon v1.2.0 starting ===");
            Looper.prepareMainLooper();

            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object at = atCls.getMethod("systemMain").invoke(null);
            sCtx = (Context) atCls.getMethod("getSystemContext").invoke(at);

            sInput = new VirtualInputInjector();
            sVd = new VirtualDisplayController(sCtx);
            initFocusRestorer();

            // Sweep any leftover zombie displays from prior sessions immediately on boot/restart
            sVd.cleanupZombieDisplays();

            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                try {
                    if (sVd != null) sVd.stop();
                } catch (Throwable ignored) {}
            }, "muyu-cu-shutdown"));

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
            String upper = trimmed.toUpperCase();

            // Persistent frame stream for SidebarOverlayService (1 TCP socket instead of 24 connects/s)
            if (upper.equals("FRAME_STREAM")) {
                s.setSoTimeout(30000);
                s.setTcpNoDelay(true);
                DataOutputStream dos = new DataOutputStream(s.getOutputStream());
                String reqLine;
                while ((reqLine = in.readLine()) != null) {
                    String rt = reqLine.trim();
                    String ru = rt.toUpperCase();
                    if (ru.equals("QUIT") || ru.isEmpty()) break;
                    if (ru.startsWith("NEXT")) {
                        String[] p = rt.split("\\s+");
                        int maxW = p.length > 1 ? parseIntSafe(p[1], 640) : 640;
                        int quality = p.length > 2 ? parseIntSafe(p[2], 68) : 68;
                        long lastSeq = p.length > 3 ? parseLongSafe(p[3], 0L) : 0L;
                        if (!sVd.isRunning()) {
                            dos.writeLong(-1L);
                            dos.writeInt(0);
                        } else {
                            VirtualDisplayController.EncodedFrame f =
                                    sVd.encodeFrameIfChanged(maxW, quality, lastSeq, true);
                            dos.writeLong(f.seq);
                            if (f.data == null) {
                                dos.writeInt(0);
                            } else {
                                dos.writeInt(f.data.length);
                                dos.write(f.data);
                            }
                        }
                        dos.flush();
                    }
                }
                return;
            }

            // Ultra-low-bandwidth diff frame: FRAME_DIFF [maxW] [quality] [lastSeq]
            if (upper.startsWith("FRAME_DIFF")) {
                String[] p = trimmed.split("\\s+");
                int maxW = p.length > 1 ? parseIntSafe(p[1], 640) : 640;
                int quality = p.length > 2 ? parseIntSafe(p[2], 68) : 68;
                long lastSeq = p.length > 3 ? parseLongSafe(p[3], 0L) : 0L;
                DataOutputStream dos = new DataOutputStream(s.getOutputStream());
                if (!sVd.isRunning()) {
                    dos.writeLong(-1L);
                    dos.writeInt(0);
                } else {
                    VirtualDisplayController.EncodedFrame f =
                            sVd.encodeFrameIfChanged(maxW, quality, lastSeq, true);
                    dos.writeLong(f.seq);
                    if (f.data == null) {
                        dos.writeInt(0);
                    } else {
                        dos.writeInt(f.data.length);
                        dos.write(f.data);
                    }
                }
                dos.flush();
                return;
            }

            if (upper.equals("FRAME") || upper.startsWith("FRAME ")) {
                String[] p = trimmed.split("\\s+");
                int maxW = p.length > 1 ? parseIntSafe(p[1], 1280) : 1280;
                int quality = p.length > 2 ? parseIntSafe(p[2], 74) : 74;
                DataOutputStream dos = new DataOutputStream(s.getOutputStream());
                if (!sVd.isRunning()) {
                    dos.writeInt(0);
                } else {
                    VirtualDisplayController.EncodedFrame f =
                            sVd.encodeFrameIfChanged(maxW, quality, 0L, true);
                    if (f.data == null) {
                        dos.writeInt(0);
                    } else {
                        dos.writeInt(f.data.length);
                        dos.write(f.data);
                    }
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

    private static int parseKeyCode(String token) {
        if (token == null || token.isEmpty()) throw new IllegalArgumentException("missing key");
        try { return Integer.parseInt(token); } catch (Throwable ignored) {}
        String u = token.trim().toUpperCase();
        if ("BACK".equals(u)) return android.view.KeyEvent.KEYCODE_BACK;
        if ("ENTER".equals(u) || "RETURN".equals(u)) return android.view.KeyEvent.KEYCODE_ENTER;
        if ("DEL".equals(u) || "BACKSPACE".equals(u)) return android.view.KeyEvent.KEYCODE_DEL;
        if ("TAB".equals(u)) return android.view.KeyEvent.KEYCODE_TAB;
        if ("ESC".equals(u) || "ESCAPE".equals(u)) return android.view.KeyEvent.KEYCODE_ESCAPE;
        if ("SPACE".equals(u)) return android.view.KeyEvent.KEYCODE_SPACE;
        if ("HOME".equals(u)) return android.view.KeyEvent.KEYCODE_HOME;
        if ("UP".equals(u)) return android.view.KeyEvent.KEYCODE_DPAD_UP;
        if ("DOWN".equals(u)) return android.view.KeyEvent.KEYCODE_DPAD_DOWN;
        if ("LEFT".equals(u)) return android.view.KeyEvent.KEYCODE_DPAD_LEFT;
        if ("RIGHT".equals(u)) return android.view.KeyEvent.KEYCODE_DPAD_RIGHT;
        if ("PAGEUP".equals(u)) return android.view.KeyEvent.KEYCODE_PAGE_UP;
        if ("PAGEDOWN".equals(u)) return android.view.KeyEvent.KEYCODE_PAGE_DOWN;
        String full = u.startsWith("KEYCODE_") ? u : ("KEYCODE_" + u);
        int kc = android.view.KeyEvent.keyCodeFromString(full);
        if (kc != android.view.KeyEvent.KEYCODE_UNKNOWN) return kc;
        throw new IllegalArgumentException("unknown key: " + token);
    }

    private static int parseIntSafe(String s, int def) {
        try { return Integer.parseInt(s); } catch (Throwable ignored) { return def; }
    }

    private static long parseLongSafe(String s, long def) {
        try { return Long.parseLong(s); } catch (Throwable ignored) { return def; }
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

                case "CLEANUP": {
                    int swept = sVd.cleanupZombieDisplays();
                    return "{\"ok\":true,\"sweptStacks\":" + swept + "}";
                }

                case "START": {
                    int w = parts.length > 1 ? Integer.parseInt(parts[1]) : 1920;
                    int h = parts.length > 2 ? Integer.parseInt(parts[2]) : 1080;
                    int dpi = parts.length > 3 ? Integer.parseInt(parts[3]) : 240;
                    int fps = parts.length > 4 ? Integer.parseInt(parts[4]) : 60;
                    boolean expanded = parts.length > 5 && "expanded".equalsIgnoreCase(parts[5]);
                    int did = sVd.start(w, h, dpi, fps);
                    recordAction("Virtual Display #" + did + " active", -1, -1);
                    notifySidebar("show", did, sVd.getWidth(), sVd.getHeight(), expanded);
                    restoreMainDisplayFocus();
                    return statusJson();
                }

                case "STOP": {
                    sVd.stop();
                    recordAction("Stopped", -1, -1);
                    notifySidebar("hide", -1, 0, 0, false);
                    restoreMainDisplayFocus();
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
                    int code = parseKeyCode(parts[1]);
                    sInput.key(did, code);
                    recordAction("Key " + parts[1] + " (" + code + ")", -1, -1);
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
                    sLastTarget = target;
                    sPool.execute(() -> {
                        try {
                            Thread.sleep(250);
                            sVd.purgeLauncherAndDeskTasks(did);
                            restoreMainDisplayFocusNow();
                        } catch (Throwable ignored) {}
                    });
                    recordAction("Launch " + target, -1, -1);
                    return "{\"ok\":" + ok + ",\"displayId\":" + did + ",\"target\":\"" + esc(target) + "\"}";
                }

                case "RETURN": {
                    String arg1 = parts.length > 1 ? parts[1] : "";
                    boolean keepDisplay = "keep".equalsIgnoreCase(arg1)
                            || (parts.length > 2 && "keep".equalsIgnoreCase(parts[2]));
                    String target = ("keep".equalsIgnoreCase(arg1) || arg1.isEmpty()) ? sLastTarget : arg1;
                    int curDid = sVd.getDisplayId();
                    boolean ok = (curDid > 0 && sVd.moveDisplayTasksToMain(curDid));
                    if (!ok && target != null && !target.isEmpty()) {
                        ok = launchOnDisplay(0, target);
                    }
                    if (!ok && (target == null || target.isEmpty())) {
                        return "{\"ok\":false,\"error\":\"no active target to return to Display 0\"}";
                    }
                    boolean autoStopped = false;
                    if (!keepDisplay && sVd.isRunning()) {
                        try { Thread.sleep(200); } catch (InterruptedException ignored) {}
                        sVd.stop();
                        notifySidebar("hide", -1, 0, 0, false);
                        autoStopped = true;
                    }
                    restoreMainDisplayFocus();
                    String lbl = (target != null && !target.isEmpty()) ? target : ("Display #" + curDid);
                    recordAction("Returned " + lbl + " to Main", -1, -1);
                    return "{\"ok\":" + ok + ",\"displayId\":0,\"target\":\"" + esc(lbl)
                            + "\",\"autoStopped\":" + autoStopped + "}";
                }

                case "SCREENSHOT": {
                    int did = requireDisplay();
                    String path = parts.length > 1 ? parts[1] : "/data/local/tmp/muyu_cu_screen.webp";
                    int quality = parts.length > 2 ? parseIntSafe(parts[2], 78) : 78;
                    int maxW = parts.length > 3 ? parseIntSafe(parts[3], 1280) : 1280;
                    boolean ok = sVd.saveScreenshot(path, quality, maxW);
                    long bytes = 0;
                    if (ok) {
                        java.io.File f = new java.io.File(path);
                        if (f.exists()) bytes = f.length();
                    }
                    return "{\"ok\":" + ok + ",\"displayId\":" + did + ",\"path\":\"" + esc(path)
                            + "\",\"bytes\":" + bytes + ",\"maxWidth\":" + maxW
                            + ",\"width\":" + sVd.getWidth() + ",\"height\":" + sVd.getHeight() + "}";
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
        String comp = target;
        if (!target.contains("/")) {
            Process rp = new ProcessBuilder("cmd", "package", "resolve-activity", "--brief", target)
                    .redirectErrorStream(true).start();
            String resolved = null;
            try (BufferedReader br = new BufferedReader(new InputStreamReader(rp.getInputStream()))) {
                String l;
                while ((l = br.readLine()) != null) {
                    if (l.contains("/")) resolved = l.trim();
                }
            }
            rp.waitFor();
            if (resolved != null && !resolved.isEmpty()) comp = resolved;
        }
        Process p;
        if (comp.contains("/")) {
            p = new ProcessBuilder(
                    "am", "start", "--user", "0",
                    "--display", String.valueOf(displayId),
                    "-a", "android.intent.action.MAIN",
                    "-c", "android.intent.category.LAUNCHER",
                    "-f", "0x10000000",
                    "-n", comp)
                    .redirectErrorStream(true).start();
        } else {
            p = new ProcessBuilder(
                    "am", "start", "--user", "0",
                    "--display", String.valueOf(displayId),
                    "-a", "android.intent.action.MAIN",
                    "-c", "android.intent.category.LAUNCHER",
                    "-f", "0x10000000",
                    target)
                    .redirectErrorStream(true).start();
        }
        try (BufferedReader br = new BufferedReader(new InputStreamReader(p.getInputStream()))) {
            while (br.readLine() != null) {}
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
                + ",\"frameSeq\":" + sVd.getFrameSeq()
                + ",\"lastTarget\":\"" + esc(sLastTarget) + "\""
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
