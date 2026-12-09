package com.muyu.wps;

import android.app.Activity;
import android.graphics.Rect;
import android.os.Handler;
import android.util.Log;
import android.view.WindowInsets;
import android.view.WindowManager;


/** Maps WPS's RAIL maximize state to the bounds of its existing Android freeform task. */
final class WpsDesktopWindow implements Runnable {
    private static final String TAG = "MuyuWpsDesktopWindow";
    private static final long INTERVAL_MS = 150;

    final Activity activity;
    private final Handler handler;

    private Boolean maximized;
    private Rect restoreBounds;
    private boolean tracking;

    static WpsDesktopWindow watch(Activity activity, Handler handler) {
        WpsDesktopWindow watch = new WpsDesktopWindow(activity, handler);
        handler.post(watch);
        return watch;
    }

    private WpsDesktopWindow(Activity activity, Handler handler) {
        this.activity = activity;
        this.handler = handler;
    }

    void stop() {
        handler.removeCallbacks(this);
    }

    @Override
    public void run() {
        try {
            update();
            handler.postDelayed(this, INTERVAL_MS);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "WPS desktop controls stopped", e);
        }
    }

    private void update() throws ReflectiveOperationException {
        if (!activity.hasWindowFocus()) return;
        if (!activity.isInMultiWindowMode()) {
            reset();
            return;
        }
        String state = MuyuWpsMwHelper.readWindowProperty("sys.mslg.desktop_state");
        if (!state.equals("maximized") && !state.equals("restored")) return;
        boolean next = state.equals("maximized");
        if (tracking && maximized != null && maximized == next) return;

        // Older app targets can receive a force-consumed caption inset. The daemon
        // verifies actual Android freeform mode before applying any resize.
        Object metrics = WindowManager.class.getMethod("getCurrentWindowMetrics")
                .invoke(activity.getWindowManager());
        Rect current = (Rect) metrics.getClass().getMethod("getBounds").invoke(metrics);
        if (!tracking || maximized == null) {
            tracking = true;
            maximized = next;
            Log.i(TAG, "WPS joined Android desktop task " + activity.getTaskId()
                    + " (maximized=" + next + ")");
            return;
        }

        Rect workArea = desktopWorkArea();
        if (workArea.isEmpty()) {
            Log.w(TAG, "Cannot apply WPS maximize state without desktop work area");
            maximized = next;
            return;
        }
        Rect bounds;
        if (next) {
            if (!current.equals(workArea)) restoreBounds = new Rect(current);
            bounds = workArea;
        } else {
            bounds = restoreBounds == null ? new Rect(workArea) : new Rect(restoreBounds);
            if (restoreBounds == null || !bounds.intersect(workArea)) {
                bounds.set(workArea);
                bounds.inset(workArea.width() / 8, workArea.height() / 8);
            }
        }
        maximized = next;
        if (bounds.equals(current)) return;

        String value = activity.getTaskId() + "," + bounds.left + "," + bounds.top + ","
                + bounds.right + "," + bounds.bottom;
        MuyuWpsMwHelper.publishWindowProperty("sys.mslg.desktop_bounds", value);
        Log.i(TAG, (next ? "Maximize" : "Restore") + " Android desktop task to " + bounds);
    }

    private void reset() {
        tracking = false;
        maximized = null;
        restoreBounds = null;
    }

    private Rect desktopWorkArea() throws ReflectiveOperationException {
        Object metrics = WindowManager.class.getMethod("getMaximumWindowMetrics")
                .invoke(activity.getWindowManager());
        Rect bounds = new Rect((Rect) metrics.getClass().getMethod("getBounds").invoke(metrics));
        Object insets = metrics.getClass().getMethod("getWindowInsets").invoke(metrics);
        Class<?> types = Class.forName("android.view.WindowInsets$Type");
        int systemBars = (int) types.getMethod("systemBars").invoke(null);
        int caption = (int) types.getMethod("captionBar").invoke(null);
        Object margins = WindowInsets.class.getMethod("getInsetsIgnoringVisibility", int.class)
                .invoke(insets, systemBars & ~caption);
        Class<?> shape = margins.getClass();
        bounds.left += shape.getField("left").getInt(margins);
        bounds.top += shape.getField("top").getInt(margins);
        bounds.right -= shape.getField("right").getInt(margins);
        bounds.bottom -= shape.getField("bottom").getInt(margins);
        return bounds;
    }
}
