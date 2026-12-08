package com.muyu.micanvas.palm;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.ActionMode;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.SearchEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-Zygisk Smart Palm Rejection Guard for Mi Canvas (com.miui.creation).
 *
 * Works alongside Android InputFlinger's ML PalmRejector (mEnablePalmRejection=1)
 * and ROM XiaomiPenService to eliminate every palm-rejection gap while drawing:
 *   1. Instant hover/stroke tracking via Window.Callback (both GenericMotionEvent
 *      and TouchEvent) with 1200ms post-stroke grace window.
 *   2. Preemptive ACTION_CANCEL: if your palm lands BEFORE the stylus hovers in,
 *      the moment the Focus Pen enters hover/contact range, any active finger/palm
 *      gesture is cleanly canceled before the stroke begins.
 *   3. TOOL_TYPE_PALM and large-contact palm-area rejection (calibrated for Pad 7 Pro
 *      NVTCapacitiveTouchScreen GEOMETRIC touchMajor) inside the canvas drawing area,
 *      while keeping toolbar buttons and intentional 2-finger pinch/undo responsive
 *      whenever the pen is lifted away.
 */
public final class CanvasPalmGuard {
    private static final String TAG = "MuyuMiCanvasPalm";
    private static final int TOOL_TYPE_PALM = 5; // MotionEvent.TOOL_TYPE_PALM (@hide)
    private static final long STYLUS_GRACE_MS = 1200L;
    // On Pad 7 Pro (2136x3200, GEOMETRIC touchMajor scale ~15.09 px/raw),
    // fingertip touchMajor is ~90-210 px; palm/wrist heel is >= 285 px.
    private static final float PALM_TOUCH_MAJOR_PX = 285.0f;
    private static final float TOOLBAR_SAFE_MARGIN_PX = 140.0f;

    private static final AtomicBoolean sInstalled = new AtomicBoolean(false);
    private static final Handler sMain = new Handler(Looper.getMainLooper());

    public static void install(final Application app) {
        if (app == null) return;
        if (!sInstalled.compareAndSet(false, true)) return;
        sMain.post(new Runnable() {
            @Override
            public void run() {
                try {
                    app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                        @Override public void onActivityCreated(Activity a, Bundle b) { attachIfCanvas(a); }
                        @Override public void onActivityStarted(Activity a) { attachIfCanvas(a); }
                        @Override public void onActivityResumed(Activity a) { attachIfCanvas(a); }
                        @Override public void onActivityPaused(Activity a) {}
                        @Override public void onActivityStopped(Activity a) {}
                        @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
                        @Override public void onActivityDestroyed(Activity a) {}
                    });
                    attachExistingActivities();
                    Log.i(TAG, "CanvasPalmGuard installed in " + app.getPackageName());
                } catch (Throwable t) {
                    Log.e(TAG, "CanvasPalmGuard install failed", t);
                }
            }
        });
    }

    private static void attachExistingActivities() {
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Object at = atCls.getDeclaredMethod("currentActivityThread").invoke(null);
            Field f = atCls.getDeclaredField("mActivities");
            f.setAccessible(true);
            Object mapObj = f.get(at);
            if (mapObj instanceof Map) {
                for (Object rec : ((Map<?, ?>) mapObj).values()) {
                    if (rec == null) continue;
                    Field af = rec.getClass().getDeclaredField("activity");
                    af.setAccessible(true);
                    Object act = af.get(rec);
                    if (act instanceof Activity) attachIfCanvas((Activity) act);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void attachIfCanvas(Activity act) {
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        String cn = act.getClass().getName();
        if (!cn.contains("CreationEdit") && !cn.contains("EditActivity") && !cn.contains("Canvas")) {
            return;
        }
        Window win = act.getWindow();
        if (win == null) return;
        Window.Callback cur = win.getCallback();
        if (cur == null || cur instanceof PalmWindowCallback) return;
        win.setCallback(new PalmWindowCallback(act, cur));
        Log.i(TAG, "Attached smart palm guard to " + cn);
    }

    private static boolean hasStylusPointer(MotionEvent ev) {
        int n = ev.getPointerCount();
        for (int i = 0; i < n; i++) {
            int tt = ev.getToolType(i);
            if (tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasPalmToolType(MotionEvent ev) {
        int n = ev.getPointerCount();
        for (int i = 0; i < n; i++) {
            if (ev.getToolType(i) == TOOL_TYPE_PALM) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasLargePalmContact(MotionEvent ev, int viewHeight) {
        int n = ev.getPointerCount();
        for (int i = 0; i < n; i++) {
            int tt = ev.getToolType(i);
            if (tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER) {
                continue;
            }
            float major = ev.getTouchMajor(i);
            if (major >= PALM_TOUCH_MAJOR_PX) {
                float y = ev.getY(i);
                // Avoid blocking deliberate edge UI presses if huge finger hits very top/bottom edge
                if (viewHeight <= 0 || (y > TOOLBAR_SAFE_MARGIN_PX && y < (viewHeight - TOOLBAR_SAFE_MARGIN_PX))) {
                    return true;
                }
                // Very large palm blob (>= 420px) is always a palm even near edges
                if (major >= 420.0f) {
                    return true;
                }
            }
        }
        return false;
    }

    private static final class PalmWindowCallback implements Window.Callback {
        private final Activity mAct;
        private final Window.Callback mBase;
        private boolean mStylusInRange = false;
        private long mLastStylusMs = 0L;
        private boolean mFingerGestureActive = false;
        private boolean mFingerGestureSuppressed = false;
        private long mRejectedCount = 0L;
        private long mLastLogMs = 0L;

        PalmWindowCallback(Activity act, Window.Callback base) {
            mAct = act;
            mBase = base;
        }

        private void logReject(String reason, MotionEvent ev) {
            mRejectedCount++;
            long now = SystemClock.uptimeMillis();
            if (now - mLastLogMs >= 2000L) {
                mLastLogMs = now;
                float maj = ev.getPointerCount() > 0 ? ev.getTouchMajor(0) : 0f;
                Log.i(TAG, "Rejected palm (" + reason + ") total=" + mRejectedCount
                        + " action=" + ev.getActionMasked()
                        + " ptrs=" + ev.getPointerCount()
                        + " major=" + Math.round(maj));
            }
        }

        private void cancelActiveFingerGesture(MotionEvent ref) {
            if (!mFingerGestureActive) return;
            mFingerGestureActive = false;
            mFingerGestureSuppressed = true;
            MotionEvent cancel = MotionEvent.obtain(ref);
            cancel.setAction(MotionEvent.ACTION_CANCEL);
            try {
                mBase.dispatchTouchEvent(cancel);
            } finally {
                cancel.recycle();
            }
        }

        @Override
        public boolean dispatchGenericMotionEvent(MotionEvent ev) {
            if (ev != null && hasStylusPointer(ev)) {
                int act = ev.getActionMasked();
                long now = SystemClock.uptimeMillis();
                mLastStylusMs = now;
                if (act == MotionEvent.ACTION_HOVER_EXIT) {
                    mStylusInRange = false;
                } else if (act == MotionEvent.ACTION_HOVER_ENTER || act == MotionEvent.ACTION_HOVER_MOVE) {
                    mStylusInRange = true;
                    if (mFingerGestureActive) {
                        cancelActiveFingerGesture(ev);
                        logReject("preempt-hover", ev);
                    }
                }
            }
            return mBase.dispatchGenericMotionEvent(ev);
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent ev) {
            if (ev == null) return mBase.dispatchTouchEvent(null);

            final int action = ev.getActionMasked();
            final long now = SystemClock.uptimeMillis();

            // 1. Stylus / Eraser events always pass through immediately and preempt any stray palm touch
            if (hasStylusPointer(ev)) {
                mLastStylusMs = now;
                mStylusInRange = (action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL);
                if (mFingerGestureActive) {
                    cancelActiveFingerGesture(ev);
                    logReject("preempt-stylus", ev);
                }
                return mBase.dispatchTouchEvent(ev);
            }

            // 2. Non-stylus event (FINGER / PALM / UNKNOWN)
            int viewH = 0;
            View decor = mAct.getWindow() != null ? mAct.getWindow().getDecorView() : null;
            if (decor != null) viewH = decor.getHeight();

            boolean stylusRecent = mStylusInRange || (mLastStylusMs > 0 && (now - mLastStylusMs) < STYLUS_GRACE_MS);
            boolean isPalmType = hasPalmToolType(ev);
            boolean isLargePalm = hasLargePalmContact(ev, viewH);

            if (action == MotionEvent.ACTION_DOWN) {
                mFingerGestureSuppressed = false;
                if (isPalmType || stylusRecent || isLargePalm) {
                    mFingerGestureSuppressed = true;
                    mFingerGestureActive = false;
                    logReject(isPalmType ? "tool-palm" : (stylusRecent ? "stylus-window" : "large-area"), ev);
                    return true;
                }
                mFingerGestureActive = true;
                return mBase.dispatchTouchEvent(ev);
            }

            // If this non-stylus gesture was already suppressed, swallow the remainder cleanly
            if (mFingerGestureSuppressed) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    mFingerGestureSuppressed = false;
                    mFingerGestureActive = false;
                }
                return true;
            }

            // Mid-gesture palm escalation: palm settled down or stylus entered mid-touch -> cancel cleanly
            if (isPalmType || stylusRecent || isLargePalm) {
                cancelActiveFingerGesture(ev);
                logReject(isPalmType ? "mid-tool-palm" : (stylusRecent ? "mid-stylus-window" : "mid-large-area"), ev);
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    mFingerGestureSuppressed = false;
                }
                return true;
            }

            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                mFingerGestureActive = false;
            }
            return mBase.dispatchTouchEvent(ev);
        }

        // Delegate all remaining Window.Callback methods unchanged
        @Override public boolean dispatchKeyEvent(KeyEvent event) { return mBase.dispatchKeyEvent(event); }
        @Override public boolean dispatchKeyShortcutEvent(KeyEvent event) { return mBase.dispatchKeyShortcutEvent(event); }
        @Override public boolean dispatchTrackballEvent(MotionEvent event) { return mBase.dispatchTrackballEvent(event); }
        @Override public boolean dispatchPopulateAccessibilityEvent(AccessibilityEvent event) { return mBase.dispatchPopulateAccessibilityEvent(event); }
        @Override public View onCreatePanelView(int featureId) { return mBase.onCreatePanelView(featureId); }
        @Override public boolean onCreatePanelMenu(int featureId, Menu menu) { return mBase.onCreatePanelMenu(featureId, menu); }
        @Override public boolean onPreparePanel(int featureId, View view, Menu menu) { return mBase.onPreparePanel(featureId, view, menu); }
        @Override public boolean onMenuOpened(int featureId, Menu menu) { return mBase.onMenuOpened(featureId, menu); }
        @Override public boolean onMenuItemSelected(int featureId, MenuItem item) { return mBase.onMenuItemSelected(featureId, item); }
        @Override public void onWindowAttributesChanged(WindowManager.LayoutParams attrs) { mBase.onWindowAttributesChanged(attrs); }
        @Override public void onContentChanged() { mBase.onContentChanged(); }
        @Override public void onWindowFocusChanged(boolean hasFocus) { mBase.onWindowFocusChanged(hasFocus); }
        @Override public void onAttachedToWindow() { mBase.onAttachedToWindow(); }
        @Override public void onDetachedFromWindow() { mBase.onDetachedFromWindow(); }
        @Override public void onPanelClosed(int featureId, Menu menu) { mBase.onPanelClosed(featureId, menu); }
        @Override public boolean onSearchRequested() { return mBase.onSearchRequested(); }
        @Override public boolean onSearchRequested(SearchEvent searchEvent) { return mBase.onSearchRequested(searchEvent); }
        @Override public ActionMode onWindowStartingActionMode(ActionMode.Callback callback) { return mBase.onWindowStartingActionMode(callback); }
        @Override public ActionMode onWindowStartingActionMode(ActionMode.Callback callback, int type) { return mBase.onWindowStartingActionMode(callback, type); }
        @Override public void onActionModeStarted(ActionMode mode) { mBase.onActionModeStarted(mode); }
        @Override public void onActionModeFinished(ActionMode mode) { mBase.onActionModeFinished(mode); }
    }
}
