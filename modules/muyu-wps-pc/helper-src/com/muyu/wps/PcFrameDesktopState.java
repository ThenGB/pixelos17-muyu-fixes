package com.muyu.wps;

import android.app.Activity;
import android.graphics.Rect;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** Follows PC Frame's window identity and semantic state while an Android workspace is visible. */
final class PcFrameDesktopState implements Runnable {
    private static final String TAG = "MuyuPcFrameDesktop";
    private static final long SAMPLE_INTERVAL_MS = 80;
    private static final long MISMATCH_RETRY_MS = 140;
    private static final long REGISTRATION_REFRESH_MS = 3000;
    private static final int REPLY_TIMEOUT_MS = 500;
    private static final String CONTROL_SOCKET = "/dev/msl/rdp/.propctl";
    private static final Executor IO = Executors.newSingleThreadExecutor();
    private static final Executor DRAG_IO = Executors.newSingleThreadExecutor();

    private final Activity activity;
    private final View host;
    private final int taskId;
    private final Handler main;
    private final Field surfaceInfo;
    private final Field sessionId;
    private final Field windowId;
    private final Field popWindow;
    private final Field modal;
    private final Field maximized;
    private final Field railLeft;
    private final Field railTop;
    private final Field railWidth;
    private final Field railHeight;
    private final Field activeWinField;
    private final Method sendWinFocusMethod;

    private long activeSession;
    private int activeWindow;
    private boolean knownPopupOrModal;
    private int lastAutoFitWindow;
    private int lastAutoFitRailW;
    private int lastAutoFitRailH;
    private long lastResizeReqMs;
    private int lastHostW;
    private int lastHostH;
    private boolean userResizedPopup;
    private String acknowledged;
    private long nextRefreshAt;
    private long generation;
    private boolean inFlight;
    private boolean started;
    private boolean ownsViewport;
    private int pendingSnapW;
    private int pendingSnapH;
    private long lastSizeChangeMs;
    private long suppressSnapUntilMs;
    private long firstWindowSeenMs;
    private int popupAnchorAttempts;
    private int popupAnchorW;
    private int popupAnchorH;

    private PcFrameDesktopState(Activity activity, View host, Handler main)
            throws ReflectiveOperationException {
        this.activity = activity;
        this.host = host;
        taskId = activity.getTaskId();
        this.main = main;
        // WpsLauncher 505 passes this object from its Binder callback to each workspace.
        Class<?> surfaceOwner = activity.getClassLoader().loadClass("c2.a");
        surfaceInfo = surfaceOwner.getDeclaredField("J");
        surfaceInfo.setAccessible(true);
        Class<?> info = surfaceInfo.getType();
        sessionId = info.getField("a");
        windowId = info.getField("b");
        popWindow = info.getField("g");
        modal = info.getField("j");
        maximized = info.getField("k");
        railLeft = info.getField("c");
        railTop = info.getField("d");
        railWidth = info.getField("e");
        railHeight = info.getField("f");

        Field awf = null;
        Method swfm = null;
        try {
            Class<?> libRdpCls = activity.getClassLoader().loadClass("a2.a");
            awf = libRdpCls.getField("c");
            swfm = libRdpCls.getMethod("f", long.class, int.class, boolean.class);
        } catch (Throwable t) {
            Log.w(TAG, "LibFreeRDP focus bridge unavailable", t);
        }
        activeWinField = awf;
        sendWinFocusMethod = swfm;
    }

    static PcFrameDesktopState attach(Activity activity, View host, Handler main) {
        try {
            return new PcFrameDesktopState(activity, host, main);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "PC Frame window metadata unavailable", e);
            return null;
        }
    }

    void start() {
        if (started) return;
        started = true;
        main.post(this);
    }

    void onHostSizeChanged() {
        if (!started) return;
        pendingSnapW = host.getWidth() & ~1;
        pendingSnapH = host.getHeight() & ~1;
        lastSizeChangeMs = SystemClock.uptimeMillis();
        acknowledged = null;
        nextRefreshAt = 0L;
        main.removeCallbacks(this);
        main.postDelayed(this, 35L);
    }

    void pause() {
        if (!started) return;
        started = false;
        main.removeCallbacks(this);
    }

    void stop() {
        stop(false);
    }

    void stop(boolean destroyed) {
        if (!started) {
            unregister(destroyed);
            return;
        }
        started = false;
        main.removeCallbacks(this);
        unregister(destroyed);
    }

    private Object lookupCandidateSurface(int candidateId) throws ReflectiveOperationException {
        Class<?> manager = activity.getClassLoader().loadClass("b2.h");
        Object instance = manager.getMethod("M").invoke(null);
        if (instance == null) return null;
        Object candidate = manager.getMethod("V", int.class).invoke(instance, candidateId);
        if (candidate == null || windowId.getInt(candidate) != candidateId) return null;
        return candidate;
    }

    boolean isIndependentWindow(int candidateId) {
        if (candidateId <= 0) return false;
        try {
            Object owner = surfaceInfo.get(activity);
            if (owner != null && windowId.getInt(owner) == candidateId) return false;

            Object candidate = lookupCandidateSurface(candidateId);
            if (candidate == null) return false;
            long session = sessionId.getLong(candidate);
            if (session == 0) return false;
            if (owner != null) {
                long ownerSession = sessionId.getLong(owner);
                if (ownerSession != 0 && session != ownerSession) return false;
            }

            boolean isPopWindow = popWindow.getBoolean(candidate);
            boolean isModal = modal.getBoolean(candidate);
            int w = railWidth.getInt(candidate);
            int h = railHeight.getInt(candidate);
            // Separate all top-level windows and pop-ups (including modal dialogs like Login/Settings
            // and early-launch 0x0 metadata or compact >= 160x120 pop-ups) into their own Android
            // freeform task so they never stack inside the parent task.
            boolean result = (w == 0 && h == 0) || (w >= 160 && h >= 120);
            Log.i(TAG, "isIndependentWindow(" + candidateId + "): pop=" + isPopWindow
                    + " modal=" + isModal + " size=" + w + "x" + h + " -> " + result);
            return result;
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "PC Frame launch metadata unavailable", e);
            return false;
        }
    }

    /**
     * Returns centered freeform launch bounds matching the natural X11 size for pop-up / modal
     * windows so WMShell does not stretch them to the wide default desktop window size.
     */
    Rect getPopupLaunchBounds(int candidateId, Activity source) {
        if (candidateId <= 0 || source == null) return null;
        try {
            Object candidate = lookupCandidateSurface(candidateId);
            if (candidate == null) return null;
            boolean isPop = popWindow.getBoolean(candidate);
            boolean isMod = modal.getBoolean(candidate);
            int w = railWidth.getInt(candidate);
            int h = railHeight.getInt(candidate);
            if ((!isPop && !isMod) || w < 160 || h < 120) return null;

            Rect workArea = computeWorkArea(source);
            int tw = Math.min(w, Math.max(160, workArea.width() - 32)) & ~1;
            int th = Math.min(h, Math.max(120, workArea.height() - 32)) & ~1;
            Rect parentBounds = MuyuWpsMwHelper.getDesktopBounds(source);
            int cx = parentBounds != null ? parentBounds.centerX() : workArea.centerX();
            int cy = parentBounds != null ? parentBounds.centerY() : workArea.centerY();
            int minLeft = workArea.left + 16;
            int maxLeft = Math.max(minLeft, workArea.right - 16 - tw);
            int minTop = workArea.top + 16;
            int maxTop = Math.max(minTop, workArea.bottom - 16 - th);
            int left = Math.max(minLeft, Math.min(maxLeft, cx - tw / 2));
            int top = Math.max(minTop, Math.min(maxTop, cy - th / 2));
            Rect r = new Rect(left, top, left + tw, top + th);
            Log.i(TAG, "getPopupLaunchBounds(" + candidateId + "): natural=" + w + "x" + h + " -> " + r);
            return r;
        } catch (Throwable e) {
            Log.w(TAG, "getPopupLaunchBounds failed", e);
            return null;
        }
    }

    static String queryWpsTitles() {
        try (LocalSocket sock = new LocalSocket()) {
            sock.connect(new LocalSocketAddress(CONTROL_SOCKET, LocalSocketAddress.Namespace.FILESYSTEM));
            sock.setSoTimeout(300);
            OutputStream out = sock.getOutputStream();
            out.write("GET_WPS_TITLES\n".getBytes(StandardCharsets.US_ASCII));
            out.flush();
            BufferedReader br = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            String line = br.readLine();
            if (line != null && line.startsWith("TITLES=")) {
                return line.substring("TITLES=".length());
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static Rect computeWorkArea(Activity act) {
        try {
            Object metrics = WindowManager.class.getMethod("getMaximumWindowMetrics")
                    .invoke(act.getWindowManager());
            Rect full = (Rect) metrics.getClass().getMethod("getBounds").invoke(metrics);
            int top = Math.max(64, Math.min(120, full.height() / 24));
            int bottom = Math.max(top + 400, full.height() - 128);
            return new Rect(full.left, full.top + top, full.right, bottom);
        } catch (Throwable ignored) {
            return new Rect(0, 72, 3200, 2008);
        }
    }

    /**
     * Ensures Weston's active/topmost X11 window matches this Android task's PC Frame window
     * synchronously before pointer/touch events are dispatched to SessionView.
     */
    boolean ensureWindowActivated(boolean force) {
        if (activeWinField == null || sendWinFocusMethod == null) return false;
        try {
            long session = activeSession;
            int win = activeWindow;
            Object info = surfaceInfo.get(activity);
            if (info != null) {
                long s = sessionId.getLong(info);
                int w = windowId.getInt(info);
                if (s != 0 && w > 0) {
                    session = s;
                    win = w;
                }
            }
            if (session == 0 || win <= 0) return false;
            int curActive = activeWinField.getInt(null);
            boolean switched = (curActive != win);
            if (force || switched) {
                sendWinFocusMethod.invoke(null, session, win, Boolean.TRUE);
                if (switched) {
                    Log.i(TAG, "Activated PC Frame window " + win + " (was " + curActive + ") on task " + taskId);
                }
            }
            return switched;
        } catch (Throwable ignored) {
            return false;
        }
    }

    Object getSurfaceInfo() {
        try {
            return surfaceInfo.get(activity);
        } catch (Throwable ignored) {
            return null;
        }
    }

    Field getModalField() {
        return modal;
    }

    boolean ownsViewport() {
        return ownsViewport;
    }

    int getActiveWindow() {
        if (activeWindow > 0) return activeWindow;
        try {
            Object info = surfaceInfo.get(activity);
            if (info != null) return windowId.getInt(info);
        } catch (Throwable ignored) {}
        return 0;
    }

    void setTaskBounds(android.graphics.Rect bounds) {
        setTaskBounds(bounds, false);
    }

    void setTaskBoundsImmediate(android.graphics.Rect bounds) {
        setTaskBounds(bounds, true);
    }

    private void setTaskBounds(android.graphics.Rect bounds, boolean immediate) {
        if (bounds == null || taskId <= 0 || bounds.width() < 160 || bounds.height() < 120) return;
        final String cmd = (immediate ? "SET_BOUNDS_NOW " : "SET_BOUNDS ") + taskId + " "
                + bounds.left + " " + bounds.top + " " + bounds.right + " " + bounds.bottom + "\n";
        Log.i(TAG, "Preserving merge target bounds: " + cmd.trim());
        IO.execute(() -> exchange(cmd));
    }

    void suppressSnap(long durationMs) {
        suppressSnapUntilMs = Math.max(suppressSnapUntilMs, SystemClock.uptimeMillis() + durationMs);
        acknowledged = null;
    }

    void sendMergeTab(int srcX, int srcY, int dstTaskId, int dstWinId, int dstX, int dstY) {
        int srcWin = getActiveWindow();
        long sess = activeSession;
        if (sess == 0) {
            try {
                Object info = surfaceInfo.get(activity);
                if (info != null) sess = sessionId.getLong(info);
            } catch (Throwable ignored) {}
        }
        if (sess == 0 || srcWin <= 0 || dstWinId <= 0 || srcWin == dstWinId) return;
        suppressSnapUntilMs = SystemClock.uptimeMillis() + 1200L;
        acknowledged = null;
        final String cmd = "MERGE_TAB " + taskId + " " + sess + " " + srcWin + " "
                + srcX + " " + srcY + " " + dstTaskId + " " + dstWinId + " "
                + dstX + " " + dstY + "\n";
        Log.i(TAG, "Requesting cross-window tab merge: " + cmd.trim());
        IO.execute(() -> exchange(cmd));
    }

    private final Object moveLock = new Object();
    private int pendingMoveDx;
    private int pendingMoveDy;
    private boolean moveScheduled;

    boolean isModalWindow() {
        if (knownPopupOrModal) return true;
        try {
            Object info = surfaceInfo.get(activity);
            if (info == null) return false;
            boolean res = modal.getBoolean(info) || popWindow.getBoolean(info);
            if (res) knownPopupOrModal = true;
            return res;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private final Object dragLock = new Object();
    private boolean hasPendingDragMove;
    private int pendingDragDx;
    private int pendingDragDy;
    private boolean dragDrainScheduled;

    void sendDragStart(final int dx, final int dy) {
        synchronized (dragLock) {
            hasPendingDragMove = false;
        }
        final String cmd = "DRAG_START " + taskId + " " + dx + " " + dy + "\n";
        DRAG_IO.execute(() -> exchange(cmd));
    }

    void sendDragMove(final int dx, final int dy) {
        boolean schedule = false;
        synchronized (dragLock) {
            pendingDragDx = dx;
            pendingDragDy = dy;
            hasPendingDragMove = true;
            if (!dragDrainScheduled) {
                dragDrainScheduled = true;
                schedule = true;
            }
        }
        if (schedule) {
            DRAG_IO.execute(this::drainDragMoves);
        }
    }

    private void drainDragMoves() {
        while (true) {
            int dx;
            int dy;
            synchronized (dragLock) {
                if (!hasPendingDragMove) {
                    dragDrainScheduled = false;
                    return;
                }
                dx = pendingDragDx;
                dy = pendingDragDy;
                hasPendingDragMove = false;
            }
            exchange("DRAG_MOVE " + taskId + " " + dx + " " + dy + "\n");
        }
    }

    void sendDragEnd(final int dx, final int dy) {
        synchronized (dragLock) {
            hasPendingDragMove = false;
        }
        final String cmd = "DRAG_END " + taskId + " " + dx + " " + dy + "\n";
        DRAG_IO.execute(() -> exchange(cmd));
    }

    void requestResizeTask(final int targetW, final int targetH) {
        if (targetW < 160 || targetH < 120) return;
        final String cmd = "RESIZE_TASK " + taskId + " " + targetW + " " + targetH + "\n";
        IO.execute(() -> exchange(cmd));
    }

    void requestMoveBy(final int dx, final int dy) {
        if (dx == 0 && dy == 0) return;
        boolean startNow = false;
        synchronized (moveLock) {
            pendingMoveDx += dx;
            pendingMoveDy += dy;
            if (!moveScheduled) {
                moveScheduled = true;
                startNow = true;
            }
        }
        if (startNow) {
            IO.execute(this::drainMoves);
        }
    }

    private void drainMoves() {
        int busyRetries = 0;
        while (true) {
            int dx;
            int dy;
            synchronized (moveLock) {
                dx = pendingMoveDx;
                dy = pendingMoveDy;
                if (dx == 0 && dy == 0) {
                    moveScheduled = false;
                    return;
                }
                pendingMoveDx = 0;
                pendingMoveDy = 0;
            }
            String reply = exchange("MOVE " + taskId + " " + dx + " " + dy + "\n");
            if ("BUSY".equals(reply)) {
                if (++busyRetries > 12) {
                    synchronized (moveLock) {
                        moveScheduled = false;
                    }
                    return;
                }
                synchronized (moveLock) {
                    pendingMoveDx += dx;
                    pendingMoveDy += dy;
                }
                try {
                    Thread.sleep(25L);
                } catch (InterruptedException ignored) {
                    synchronized (moveLock) {
                        moveScheduled = false;
                    }
                    return;
                }
            } else {
                busyRetries = 0;
            }
        }
    }

    @Override
    public void run() {
        if (!started) return;
        if (activity.isFinishing() || activity.isDestroyed()) {
            stop(true);
            return;
        }
        Rect desktop = host.getWindowVisibility() == View.VISIBLE
                ? MuyuWpsMwHelper.getDesktopBounds(activity) : null;
        if (desktop != null) {
            sample(desktop);
        }
        if (started) main.postDelayed(this, SAMPLE_INTERVAL_MS);
    }

    private void sample(Rect desktop) {
        try {
            Object info = surfaceInfo.get(activity);
            if (info == null) return;
            long session = sessionId.getLong(info);
            int window = windowId.getInt(info);
            if (session == 0 || window <= 0) return;

            if (session != activeSession || window != activeWindow) {
                unregister();
                activeSession = session;
                activeWindow = window;
                knownPopupOrModal = false;
                userResizedPopup = false;
                lastAutoFitWindow = 0;
                lastAutoFitRailW = 0;
                lastAutoFitRailH = 0;
                lastHostW = 0;
                lastHostH = 0;
                popupAnchorAttempts = 0;
                popupAnchorW = 0;
                popupAnchorH = 0;
                firstWindowSeenMs = SystemClock.uptimeMillis();
            }
            if (popWindow.getBoolean(info) || modal.getBoolean(info)) {
                knownPopupOrModal = true;
            }

            int width = host.getWidth() & ~1;
            int height = host.getHeight() & ~1;
            // While SystemUI's duplicate caption bar inset (~104px) is still clearing, host height
            // is transiently shorter than desktop bounds; skip snapping so dialogs (e.g. Sign In)
            // are never shrunk by 104px vertically and clipped.
            if (desktop.height() - height >= 40
                    && (SystemClock.uptimeMillis() - firstWindowSeenMs < 800L)) {
                return;
            }
            int rl = railLeft.getInt(info);
            int rt = railTop.getInt(info);
            int rw = railWidth.getInt(info);
            int rh = railHeight.getInt(info);
            String state = maximized.getBoolean(info) ? "max" : "restore";

            // Detect user manual resize of a pop-up after initial auto-fit settles
            if (knownPopupOrModal && lastAutoFitWindow == window
                    && lastHostW > 0 && lastHostH > 0
                    && (Math.abs(width - lastHostW) > 8 || Math.abs(height - lastHostH) > 8)
                    && (SystemClock.uptimeMillis() - lastResizeReqMs > 1200L)) {
                userResizedPopup = true;
            }

            boolean deferSnapForPopup = false;
            if (knownPopupOrModal && !userResizedPopup && rw >= 160 && rh >= 120) {
                Rect workArea = computeWorkArea(activity);
                int targetW = Math.min(rw, Math.max(160, workArea.width() - 32)) & ~1;
                int targetH = Math.min(rh, Math.max(120, workArea.height() - 32)) & ~1;
                boolean sizeMismatch = Math.abs(width - targetW) > 6 || Math.abs(height - targetH) > 6;
                if (sizeMismatch && (lastAutoFitWindow != window
                        || rw != lastAutoFitRailW || rh != lastAutoFitRailH)) {
                    lastAutoFitWindow = window;
                    lastAutoFitRailW = rw;
                    lastAutoFitRailH = rh;
                    lastResizeReqMs = SystemClock.uptimeMillis();
                    Log.i(TAG, "Auto-fitting popup task " + taskId + " (win=" + window
                            + ") from " + width + "x" + height + " to natural " + targetW + "x" + targetH);
                    requestResizeTask(targetW, targetH);
                    deferSnapForPopup = true;
                } else if (rl == 0 && rt == 0 && (rw < width - 6 || rh < height - 6)) {
                    // Never stretch a fixed-size popup wider/taller than its natural X11 size.
                    deferSnapForPopup = true;
                }
            }
            int prevHostW = lastHostW;
            int prevHostH = lastHostH;
            lastHostW = width;
            lastHostH = height;

            // On 1st launch from Desktop Freeform, WMShell transiently opens the unmaximized
            // workspace at full display size (e.g. Rect(0, 60 - 3200, 2196)) before MuyuWpsSysUi
            // clamps it to 72% (2304x1406). Avoid snapping Weston up to 3200x2136 during that brief
            // window so the X11 surface never gets stuck squeezed inside the 2304x1406 SurfaceView.
            boolean deferOversizedLaunchSnap = false;
            if (!knownPopupOrModal && "restore".equals(state)
                    && (SystemClock.uptimeMillis() - firstWindowSeenMs < 700L)) {
                Rect workArea = computeWorkArea(activity);
                boolean transientOversized = (desktop.bottom > workArea.bottom + 24)
                        || (width >= workArea.width() - 24 && height >= workArea.height() - 24);
                if (transientOversized && rw >= 320 && rh >= 240
                        && (rw < width - 120 || rh < height - 120)) {
                    deferOversizedLaunchSnap = true;
                }
            }

            // Keep Weston RAIL surface anchored at (0, 0) within EVERY Android task (including
            // popups/modals like Sign-In) so MslSurfaceView and touch coordinates map 1:1.
            // Cap origin-only retries at 4 per (window, width, height) in case Weston refuses
            // to move an immovable dialog, avoiding infinite 160ms RAIL snap spam.
            boolean mergeInProgress = SystemClock.uptimeMillis() < suppressSnapUntilMs;
            boolean originFit = Math.abs(rl) <= 4 && Math.abs(rt) <= 4;
            boolean sizeFit = Math.abs(rw - width) <= 4 && Math.abs(rh - height) <= 4;
            if (!knownPopupOrModal || width != popupAnchorW || height != popupAnchorH) {
                popupAnchorAttempts = 0;
                popupAnchorW = width;
                popupAnchorH = height;
            }
            final boolean isPopupOriginRetry = !(originFit && sizeFit) && knownPopupOrModal && sizeFit;
            final boolean exactFit = (originFit && sizeFit) || (isPopupOriginRetry && popupAnchorAttempts >= 4);
            boolean debounceResize = false;
            boolean largeJump = (prevHostW > 0 && prevHostH > 0)
                    && (Math.abs(width - prevHostW) > 150 || Math.abs(height - prevHostH) > 150);
            if (!deferSnapForPopup && !deferOversizedLaunchSnap && !mergeInProgress && !exactFit) {
                if (!largeJump && (width != pendingSnapW || height != pendingSnapH)) {
                    pendingSnapW = width;
                    pendingSnapH = height;
                    debounceResize = true;
                } else {
                    pendingSnapW = width;
                    pendingSnapH = height;
                }
            } else {
                pendingSnapW = width;
                pendingSnapH = height;
            }
            boolean fits = deferSnapForPopup || deferOversizedLaunchSnap || mergeInProgress || exactFit || debounceResize;
            String viewport = width >= 160 && width <= 8192 && height >= 120 && height <= 8192
                    ? " " + width + " " + height + (fits ? " 0 " : " 1 ")
                            + desktop.width() + " " + desktop.height() : "";
            String command = command(state + viewport);
            if (inFlight || (command.equals(acknowledged)
                    && SystemClock.uptimeMillis() < nextRefreshAt)) return;
            long expectedGeneration = generation;
            inFlight = true;
            IO.execute(() -> {
                String result = null;
                try {
                    result = exchange(command);
                } finally {
                    final String finalResult = result;
                    main.post(() -> {
                        try {
                            if (generation == expectedGeneration) {
                        if ("SNAP".equals(finalResult) || "OK".equals(finalResult)) {
                            boolean previouslyOwned = ownsViewport;
                            ownsViewport = "SNAP".equals(finalResult);
                            if (ownsViewport && isPopupOriginRetry) {
                                popupAnchorAttempts++;
                            }
                            acknowledged = command;
                            // Retry quickly while X11 rail size still mismatches host size so corner/edge
                            // resizes settle automatically without requiring an extra tap inside the window.
                            nextRefreshAt = SystemClock.uptimeMillis()
                                    + (exactFit ? REGISTRATION_REFRESH_MS : MISMATCH_RETRY_MS);
                            if (ownsViewport && !exactFit
                                    && host.getWindowVisibility() == View.VISIBLE
                                    && !activity.isFinishing()
                                    && (activity.hasWindowFocus()
                                        || (SystemClock.uptimeMillis() - lastSizeChangeMs < 600L))) {
                                // Only re-activate Weston's X11 window when this task is focused or actively
                                // being resized so background WPS windows never steal X11 focus every 3s.
                                ensureWindowActivated(true);
                            }
                            if (previouslyOwned && !ownsViewport) {
                                MuyuWpsMwHelper.scheduleResize(width, height);
                            }
                        } else if ("DEFER".equals(finalResult)) {
                            // Wait for WMShell to lay out the new dimensions.
                            acknowledged = command;
                            nextRefreshAt = SystemClock.uptimeMillis() + 180;
                        }
                            }
                        } finally {
                            inFlight = false;
                        }
                    });
                }
            });
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "PC Frame window state could not be read", e);
            stop();
        }
    }

    private void unregister() {
        unregister(false);
    }

    private void unregister(boolean destroyed) {
        if (activeWindow == 0) return;
        String command = command(destroyed && knownPopupOrModal ? "close" : "off");
        activeWindow = 0;
        activeSession = 0;
        knownPopupOrModal = false;
        userResizedPopup = false;
        generation++;
        acknowledged = null;
        ownsViewport = false;
        IO.execute(() -> exchange(command));
    }

    private String command(String state) {
        return "DESKTOP " + taskId + " " + activeSession + " " + activeWindow + " " + state + "\n";
    }

    private static String exchange(String command) {
        try (LocalSocket socket = new LocalSocket()) {
            socket.connect(new LocalSocketAddress(CONTROL_SOCKET, LocalSocketAddress.Namespace.FILESYSTEM));
            socket.setSoTimeout(REPLY_TIMEOUT_MS);
            socket.getOutputStream().write(command.getBytes(StandardCharsets.US_ASCII));
            return new BufferedReader(new InputStreamReader(socket.getInputStream(),
                    StandardCharsets.US_ASCII)).readLine();
        } catch (Throwable ignored) {
            return null;
        }
    }
}
