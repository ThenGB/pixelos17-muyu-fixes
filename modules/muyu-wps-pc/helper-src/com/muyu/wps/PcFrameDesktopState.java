package com.muyu.wps;

import android.app.Activity;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;

import java.io.IOException;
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

    private final Activity activity;
    private final View host;
    private final int taskId;
    private final Handler main;
    private final Field surfaceInfo;
    private final Field sessionId;
    private final Field windowId;
    private final Field maximized;

    private long activeSession;
    private int activeWindow;
    private String acknowledged;
    private long acknowledgedAt;
    private long generation;
    private boolean inFlight;
    private boolean started;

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

    @Override
    public void run() {
        if (!started) return;
        if (activity.isFinishing() || activity.isDestroyed()) {
            stop();
            return;
        }
        if (host.getWindowVisibility() == View.VISIBLE && activity.isInMultiWindowMode()
                && MuyuWpsMwHelper.getDesktopBounds(activity) != null) {
            sample();
        } else {
            unregister();
        }
        if (started) main.postDelayed(this, SAMPLE_INTERVAL_MS);
    }

    private void sample() {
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
            String command = command(maximized.getBoolean(info) ? "max" : "restore");
            if (inFlight || (command.equals(acknowledged)
                    && SystemClock.uptimeMillis() - acknowledgedAt < REGISTRATION_REFRESH_MS)) return;
            long expectedGeneration = generation;
            inFlight = true;
            IO.execute(() -> {
                boolean accepted = exchange(command);
                main.post(() -> {
                    if (accepted && generation == expectedGeneration) {
                        acknowledged = command;
                        acknowledgedAt = SystemClock.uptimeMillis();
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
        IO.execute(() -> exchange(command));
    }

    private String command(String state) {
        return "DESKTOP " + taskId + " " + activeSession + " " + activeWindow + " " + state + "\n";
    }

    private static boolean exchange(String command) {
        try (LocalSocket socket = new LocalSocket()) {
            socket.connect(new LocalSocketAddress(CONTROL_SOCKET, LocalSocketAddress.Namespace.FILESYSTEM));
            socket.setSoTimeout(REPLY_TIMEOUT_MS);
            socket.getOutputStream().write(command.getBytes(StandardCharsets.US_ASCII));
            return socket.getInputStream().read() == 'O' && socket.getInputStream().read() == 'K';
        } catch (IOException ignored) {
            return false;
        }
    }
}
