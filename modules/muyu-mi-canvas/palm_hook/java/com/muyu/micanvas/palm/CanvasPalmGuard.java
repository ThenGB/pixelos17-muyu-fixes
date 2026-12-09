package com.muyu.micanvas.palm;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.SharedPreferences;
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
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityEvent;

import java.lang.reflect.Field;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Filters direct touch on the drawing window before Canvas mutates the document or viewport. */
public final class CanvasPalmGuard {
    private static final String TAG = "MuyuMiCanvasPalm";
    private static final int TOOL_TYPE_PALM = 5;
    private static final int FLAG_CANCELED = 0x20; // MotionEvent.FLAG_CANCELED
    private static final float PALM_MAJOR = 235f;
    private static final float PALM_MINOR = 185f;
    private static final float MIN_PAIR_DISTANCE = 40f;
    private static final long SINGLE_DELAY_MS = 140;
    private static final long CHORD_WINDOW_MS = 220;
    private static final long POST_STROKE_MS = 850;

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
                        @Override public void onActivityCreated(Activity a, Bundle b) {}
                        @Override public void onActivityStarted(Activity a) {}
                        @Override public void onActivityResumed(Activity a) {}
                        // Wait until AppCompat has installed its own Window.Callback.
                        public void onActivityPostResumed(Activity a) { attachIfCanvas(a); }
                        @Override public void onActivityPaused(Activity a) {}
                        @Override public void onActivityStopped(Activity a) {}
                        @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
                        @Override public void onActivityDestroyed(Activity a) {}
                    });
                    attachExistingActivities();
                    Log.i(TAG, "CanvasPalmGuard v3.0 installed in " + app.getPackageName());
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
                    if (act instanceof Activity && ((Activity) act).hasWindowFocus()) {
                        attachIfCanvas((Activity) act);
                    }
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
        SharedPreferences prefs = act.getSharedPreferences("creation_shpref", Context.MODE_PRIVATE);
        win.setCallback(new PalmWindowCallback(cur, () -> prefs.getBoolean("isOnlyPenWrite", true),
                win::getDecorView));
        Log.i(TAG, "Attached CanvasPalmGuard v3.0 to " + cn);
    }

    private static boolean isPen(MotionEvent event, int index) {
        int tool = event.getToolType(index);
        return tool == MotionEvent.TOOL_TYPE_STYLUS || tool == MotionEvent.TOOL_TYPE_ERASER;
    }

    private static boolean isPalm(MotionEvent event) {
        for (int i = 0; i < event.getPointerCount(); i++) {
            if (event.getToolType(i) == TOOL_TYPE_PALM) return true;
            float major = event.getTouchMajor(i);
            float minor = event.getTouchMinor(i);
            if (major >= PALM_MAJOR || minor >= PALM_MINOR
                    || (major >= PALM_MAJOR * 0.86f && minor >= PALM_MINOR * 0.8f)) return true;
        }
        return false;
    }

    private static boolean isFingerChord(MotionEvent event) {
        int count = event.getPointerCount();
        if (count < 2 || count > 3) return false;
        for (int i = 0; i < count; i++) {
            if (event.getToolType(i) != MotionEvent.TOOL_TYPE_FINGER) return false;
            for (int j = 0; j < i; j++) {
                float dx = event.getX(i) - event.getX(j);
                float dy = event.getY(i) - event.getY(j);
                if (dx * dx + dy * dy < MIN_PAIR_DISTANCE * MIN_PAIR_DISTANCE) return false;
            }
        }
        return true;
    }

    private static boolean hitsControl(View view, float x, float y, long windowArea, int[] location) {
        if (view.getVisibility() != View.VISIBLE || view.getAlpha() < 0.05f) return false;
        view.getLocationInWindow(location);
        int width = view.getWidth();
        int height = view.getHeight();
        if (x < location[0] || x >= location[0] + width
                || y < location[1] || y >= location[1] + height) return false;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = group.getChildCount() - 1; i >= 0; i--) {
                if (hitsControl(group.getChildAt(i), x, y, windowArea, location)) return true;
            }
        }
        return (long) width * height < windowArea * 0.45
                && view.isEnabled() && (view.isClickable() || view.isLongClickable());
    }

    // A mixed-device stream can contain a finger and a stylus at once. Normalize the
    // stylus pointer to its own stream so Canvas never sees the palm as its primary pointer.
    private static MotionEvent penEvent(MotionEvent event, int index, int action, long downTime) {
        MotionEvent.PointerProperties properties = new MotionEvent.PointerProperties();
        MotionEvent.PointerCoords coords = new MotionEvent.PointerCoords();
        event.getPointerProperties(index, properties);
        event.getPointerCoords(index, coords);
        return MotionEvent.obtain(downTime, event.getEventTime(), action, 1,
                new MotionEvent.PointerProperties[]{properties}, new MotionEvent.PointerCoords[]{coords},
                event.getMetaState(), event.getButtonState(), event.getXPrecision(), event.getYPrecision(),
                event.getDeviceId(), event.getEdgeFlags(), event.getSource(), event.getFlags());
    }

    static final class PalmWindowCallback implements Window.Callback {
        private enum Touch { IDLE, PENDING, SINGLE, CHORD, CONTROL, DROP }

        private final Window.Callback base;
        private final BooleanSupplier penOnly;
        private final Supplier<View> decor;
        private Touch touch = Touch.IDLE;
        private MotionEvent firstFinger;
        private MotionEvent lastForwarded;
        private boolean penDown;
        private boolean penHovering;
        private int penDevice;
        private int penPointer;
        private long penDownTime;
        private long protectUntil;

        private final Runnable forwardSingle = this::forwardSingleIfAllowed;

        private void forwardSingleIfAllowed() {
            if (touch == Touch.PENDING && !blocksSingle(SystemClock.uptimeMillis()) && !penOnly.getAsBoolean()) {
                forwardFirst(Touch.SINGLE);
            }
        }

        PalmWindowCallback(Window.Callback base, BooleanSupplier penOnly, Supplier<View> decor) {
            this.base = base;
            this.penOnly = penOnly;
            this.decor = decor;
        }

        private boolean blocksSingle(long time) {
            return penDown || penHovering || time < protectUntil;
        }

        private void resetTouch(Touch next) {
            sMain.removeCallbacks(forwardSingle);
            if (firstFinger != null) {
                firstFinger.recycle();
                firstFinger = null;
            }
            if (lastForwarded != null) {
                lastForwarded.recycle();
                lastForwarded = null;
            }
            touch = next;
        }

        private void cancelTouch() {
            if (lastForwarded != null) {
                lastForwarded.setAction(MotionEvent.ACTION_CANCEL);
                base.dispatchTouchEvent(lastForwarded);
            }
            resetTouch(Touch.DROP);
        }

        private void forwardTouch(MotionEvent event) {
            if (lastForwarded != null) lastForwarded.recycle();
            lastForwarded = MotionEvent.obtainNoHistory(event);
            base.dispatchTouchEvent(event);
        }

        private void forwardFirst(Touch next) {
            sMain.removeCallbacks(forwardSingle);
            MotionEvent down = firstFinger;
            firstFinger = null;
            touch = next;
            try {
                forwardTouch(down);
            } finally {
                down.recycle();
            }
        }

        @Override
        public boolean dispatchGenericMotionEvent(MotionEvent event) {
            if (isPen(event, 0)) {
                int action = event.getActionMasked();
                if (action == MotionEvent.ACTION_HOVER_ENTER || action == MotionEvent.ACTION_HOVER_MOVE) {
                    penHovering = true;
                    if (touch == Touch.SINGLE) cancelTouch();
                } else if (action == MotionEvent.ACTION_HOVER_EXIT) {
                    penHovering = false;
                    protectUntil = event.getEventTime() + POST_STROKE_MS;
                }
            }
            return base.dispatchGenericMotionEvent(event);
        }

        private boolean dispatchPen(MotionEvent event) {
            int action = event.getActionMasked();
            int index = penDown && event.getDeviceId() == penDevice
                    ? event.findPointerIndex(penPointer) : event.getActionIndex();
            if (index < 0 || !isPen(event, index)) return false;
            if (!penDown && (action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN)) {
                cancelTouch();
                penDown = true;
                penDevice = event.getDeviceId();
                penPointer = event.getPointerId(index);
                penDownTime = event.getEventTime();
            }
            if (!penDown || event.getDeviceId() != penDevice || event.getPointerId(index) != penPointer) {
                return true;
            }

            int penAction = MotionEvent.ACTION_MOVE;
            if (action == MotionEvent.ACTION_CANCEL) {
                penAction = MotionEvent.ACTION_CANCEL;
            } else if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_POINTER_UP)
                    && index == event.getActionIndex()) {
                penAction = (event.getFlags() & FLAG_CANCELED) != 0
                        ? MotionEvent.ACTION_CANCEL : MotionEvent.ACTION_UP;
            } else if ((action == MotionEvent.ACTION_DOWN || action == MotionEvent.ACTION_POINTER_DOWN)
                    && index == event.getActionIndex()) {
                penAction = MotionEvent.ACTION_DOWN;
            }
            if (penAction == MotionEvent.ACTION_UP || penAction == MotionEvent.ACTION_CANCEL) {
                penDown = false;
                protectUntil = event.getEventTime() + POST_STROKE_MS;
            }
            if (event.getPointerCount() == 1 && action == penAction && event.getDownTime() == penDownTime) {
                base.dispatchTouchEvent(event);
            } else {
                MotionEvent pen = penEvent(event, index, penAction, penDownTime);
                try {
                    base.dispatchTouchEvent(pen);
                } finally {
                    pen.recycle();
                }
            }
            return true;
        }

        @Override
        public boolean dispatchTouchEvent(MotionEvent event) {
            if (dispatchPen(event)) return true;
            if (event.getToolType(0) == MotionEvent.TOOL_TYPE_MOUSE) {
                return base.dispatchTouchEvent(event);
            }

            int action = event.getActionMasked();
            boolean ended = action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL;
            if (action == MotionEvent.ACTION_DOWN) {
                resetTouch(Touch.DROP);
                if (penDown || isPalm(event) || (event.getFlags() & FLAG_CANCELED) != 0) return true;

                View root = decor.get();
                if (root != null && hitsControl(root, event.getX(), event.getY(),
                        (long) root.getWidth() * root.getHeight(), new int[2])) {
                    touch = Touch.CONTROL;
                    forwardTouch(event);
                } else {
                    touch = Touch.PENDING;
                    firstFinger = MotionEvent.obtainNoHistory(event);
                    sMain.postDelayed(forwardSingle, SINGLE_DELAY_MS);
                }
                return true;
            }

            if (touch == Touch.IDLE || touch == Touch.DROP) {
                if (ended) resetTouch(Touch.IDLE);
                return true;
            }
            if (penDown || isPalm(event) || (event.getFlags() & FLAG_CANCELED) != 0
                    || action == MotionEvent.ACTION_CANCEL || event.getPointerCount() > 3) {
                cancelTouch();
                if (ended) resetTouch(Touch.IDLE);
                return true;
            }
            if ((touch == Touch.SINGLE || touch == Touch.CHORD)
                    && action == MotionEvent.ACTION_POINTER_DOWN && !isFingerChord(event)) {
                cancelTouch();
                return true;
            }

            if (touch == Touch.PENDING) {
                long elapsed = event.getEventTime() - firstFinger.getEventTime();
                if (action == MotionEvent.ACTION_POINTER_DOWN) {
                    if (elapsed > CHORD_WINDOW_MS || !isFingerChord(event)) {
                        resetTouch(Touch.DROP);
                        return true;
                    }
                    // No pre-chord MOVE reaches Canvas. It would pan or ink before undo.
                    forwardFirst(Touch.CHORD);
                } else if (action == MotionEvent.ACTION_UP) {
                    float dx = event.getX() - firstFinger.getX();
                    float dy = event.getY() - firstFinger.getY();
                    if (!blocksSingle(event.getEventTime()) && elapsed <= SINGLE_DELAY_MS
                            && dx * dx + dy * dy <= 24f * 24f) {
                        forwardFirst(Touch.SINGLE);
                    } else {
                        resetTouch(Touch.IDLE);
                        return true;
                    }
                } else {
                    return true;
                }
            } else if (touch == Touch.SINGLE && action == MotionEvent.ACTION_POINTER_DOWN
                    && isFingerChord(event)) {
                touch = Touch.CHORD;
            }

            forwardTouch(event);
            if (ended) resetTouch(Touch.IDLE);
            return true;
        }

        // Delegate all remaining Window.Callback methods unchanged
        @Override public boolean dispatchKeyEvent(KeyEvent event) { return base.dispatchKeyEvent(event); }
        @Override public boolean dispatchKeyShortcutEvent(KeyEvent event) { return base.dispatchKeyShortcutEvent(event); }
        @Override public boolean dispatchTrackballEvent(MotionEvent event) { return base.dispatchTrackballEvent(event); }
        @Override public boolean dispatchPopulateAccessibilityEvent(AccessibilityEvent event) { return base.dispatchPopulateAccessibilityEvent(event); }
        @Override public View onCreatePanelView(int featureId) { return base.onCreatePanelView(featureId); }
        @Override public boolean onCreatePanelMenu(int featureId, Menu menu) { return base.onCreatePanelMenu(featureId, menu); }
        @Override public boolean onPreparePanel(int featureId, View view, Menu menu) { return base.onPreparePanel(featureId, view, menu); }
        @Override public boolean onMenuOpened(int featureId, Menu menu) { return base.onMenuOpened(featureId, menu); }
        @Override public boolean onMenuItemSelected(int featureId, MenuItem item) { return base.onMenuItemSelected(featureId, item); }
        @Override public void onWindowAttributesChanged(WindowManager.LayoutParams attrs) { base.onWindowAttributesChanged(attrs); }
        @Override public void onContentChanged() { base.onContentChanged(); }
        @Override public void onWindowFocusChanged(boolean hasFocus) {
            if (!hasFocus) {
                resetTouch(Touch.IDLE);
                penDown = false;
                penHovering = false;
            }
            base.onWindowFocusChanged(hasFocus);
        }
        @Override public void onAttachedToWindow() { base.onAttachedToWindow(); }
        @Override public void onDetachedFromWindow() { base.onDetachedFromWindow(); }
        @Override public void onPanelClosed(int featureId, Menu menu) { base.onPanelClosed(featureId, menu); }
        @Override public boolean onSearchRequested() { return base.onSearchRequested(); }
        @Override public boolean onSearchRequested(SearchEvent searchEvent) { return base.onSearchRequested(searchEvent); }
        @Override public ActionMode onWindowStartingActionMode(ActionMode.Callback callback) { return base.onWindowStartingActionMode(callback); }
        @Override public ActionMode onWindowStartingActionMode(ActionMode.Callback callback, int type) { return base.onWindowStartingActionMode(callback, type); }
        @Override public void onActionModeStarted(ActionMode mode) { base.onActionModeStarted(mode); }
        @Override public void onActionModeFinished(ActionMode mode) { base.onActionModeFinished(mode); }
    }
}
