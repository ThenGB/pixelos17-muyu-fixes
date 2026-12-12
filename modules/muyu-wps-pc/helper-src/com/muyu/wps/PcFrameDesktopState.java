package com.muyu.wps;

import android.app.Activity;
import android.graphics.Rect;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/** Follows PC Frame's window identity and semantic state while an Android workspace is visible. */
final class PcFrameDesktopState implements Runnable {
    private static final String TAG = "MuyuPcFrameDesktop";
    private static final long SAMPLE_INTERVAL_MS = 120;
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
    private final Field maximized;
    private final Field railLeft;
    private final Field railTop;
    private final Field railWidth;
    private final Field railHeight;

    private long activeSession;
    private int activeWindow;
    private String acknowledged;
    private long nextRefreshAt;
    private long generation;
    private boolean inFlight;
    private boolean started;
    private boolean ownsViewport;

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
        maximized = info.getField("k");
        railLeft = info.getField("c");
        railTop = info.getField("d");
        railWidth = info.getField("e");
        railHeight = info.getField("f");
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

    void stop() {
        if (!started) return;
        started = false;
        main.removeCallbacks(this);
        unregister();
    }

    boolean isIndependentWindow(int candidateId) {
        if (candidateId <= 0) return false;
        try {
            Object owner = surfaceInfo.get(activity);
            if (owner != null && windowId.getInt(owner) == candidateId) return false;

            // WpsLauncher 505 keeps the Binder-supplied metadata even when it picks DialogActivity
            // based on the surface width. Use the original PC Frame classification instead.
            Class<?> manager = activity.getClassLoader().loadClass("b2.h");
            Object instance = manager.getMethod("M").invoke(null);
            if (instance == null) return false;
            Object candidate = manager.getMethod("V", int.class).invoke(instance, candidateId);
            if (candidate == null || windowId.getInt(candidate) != candidateId) return false;
            long session = sessionId.getLong(candidate);
            if (session == 0) return false;
            if (owner != null) {
                long ownerSession = sessionId.getLong(owner);
                if (ownerSession != 0 && session != ownerSession) return false;
            }

            Class<?> info = surfaceInfo.getType();
            boolean isPopWindow = info.getField("g").getBoolean(candidate);
            boolean isModal = info.getField("j").getBoolean(candidate);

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

    boolean ownsViewport() {
        return ownsViewport;
    }

    private final Object moveLock = new Object();
    private int pendingMoveDx;
    private int pendingMoveDy;
    private boolean moveScheduled;

    boolean isModalWindow() {
        try {
            Object info = surfaceInfo.get(activity);
            if (info == null) return false;
            return surfaceInfo.getType().getField("j").getBoolean(info);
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
            }
        }
    }

    @Override
    public void run() {
        if (!started) return;
        if (activity.isFinishing() || activity.isDestroyed()) {
            stop();
            return;
        }
        Rect desktop = host.getWindowVisibility() == View.VISIBLE
                ? MuyuWpsMwHelper.getDesktopBounds(activity) : null;
        if (desktop != null) {
            sample(desktop);
        } else {
            unregister();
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
            }
            int width = host.getWidth() & ~1;
            int height = host.getHeight() & ~1;
            String state = maximized.getBoolean(info) ? "max" : "restore";
            // Keep Weston RAIL surface anchored at (0, 0) within each Android task so
            // touch input coordinates in SessionView map 1:1 without desktop offset drift.
            boolean fits = railLeft.getInt(info) == 0 && railTop.getInt(info) == 0
                    && railWidth.getInt(info) == width && railHeight.getInt(info) == height;
            String viewport = width >= 320 && width <= 8192 && height >= 240 && height <= 8192
                    ? " " + width + " " + height + (fits ? " 0 " : " 1 ")
                            + desktop.width() + " " + desktop.height() : "";
            String command = command(state + viewport);
            if (inFlight || (command.equals(acknowledged)
                    && SystemClock.uptimeMillis() < nextRefreshAt)) return;
            long expectedGeneration = generation;
            inFlight = true;
            IO.execute(() -> {
                String result = exchange(command);
                main.post(() -> {
                    if (generation == expectedGeneration) {
                        if ("SNAP".equals(result) || "OK".equals(result)) {
                            boolean previouslyOwned = ownsViewport;
                            ownsViewport = "SNAP".equals(result);
                            acknowledged = command;
                            nextRefreshAt = SystemClock.uptimeMillis() + REGISTRATION_REFRESH_MS;
                            if (previouslyOwned && !ownsViewport) {
                                MuyuWpsMwHelper.scheduleResize(width, height);
                            }
                        } else if ("DEFER".equals(result)) {
                            // Wait for WMShell to lay out the new dimensions.
                            acknowledged = command;
                            nextRefreshAt = SystemClock.uptimeMillis() + 500;
                        }
                    }
                    inFlight = false;
                });
            });
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "PC Frame window state could not be read", e);
            stop();
        }
    }

    private void unregister() {
        if (activeWindow == 0) return;
        String command = command("off");
        activeWindow = 0;
        activeSession = 0;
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
        } catch (IOException ignored) {
            return null;
        }
    }
}
