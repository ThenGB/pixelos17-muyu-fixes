package com.muyu.micanvas.palm;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.ActionMode;
import android.view.KeyEvent;
import android.view.Menu;
import android.view.MenuItem;
import android.view.MotionEvent;
import android.view.SearchEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewConfiguration;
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
    private static final long CHORD_WINDOW_MS = 220;
    private static final long FINGER_SETTLE_MS = 64;
    private static final long TAP_DURATION_MS = 300;
    private static final long PEN_SETTLE_MS = 160;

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
                    Log.i(TAG, "CanvasPalmGuard v3.2 installed in " + app.getPackageName());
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
        int undoId = act.getResources().getIdentifier("note_undo_container", "id", act.getPackageName());
        float touchSlop = ViewConfiguration.get(act).getScaledTouchSlop();
        win.setCallback(new PalmWindowCallback(cur, win::getDecorView,
                () -> undoId != 0 && invokeUndo(win.findViewById(undoId)), touchSlop));
        Log.i(TAG, "Attached CanvasPalmGuard v3.2 to " + cn);
    }

    private static boolean invokeUndo(View view) {
        if (view == null || view.getVisibility() != View.VISIBLE || !view.isEnabled()) {
            return false;
        }
        if (view.isClickable() && view.performClick()) return true;
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                if (invokeUndo(group.getChildAt(i))) return true;
            }
        }
        return false;
    }

    private static boolean moved(MotionEvent start, MotionEvent current, float slop) {
        float limit = slop * slop;
        for (int i = 0; i < current.getPointerCount(); i++) {
            int old = start.findPointerIndex(current.getPointerId(i));
            if (old < 0) continue;
            float x = start.getX(old);
            float y = start.getY(old);
            for (int h = 0; h < current.getHistorySize(); h++) {
                if (distanceSquared(x, y, current.getHistoricalX(i, h),
                        current.getHistoricalY(i, h)) > limit) return true;
            }
            if (distanceSquared(x, y, current.getX(i), current.getY(i)) > limit) return true;
        }
        return false;
    }

    private static float distanceSquared(float x1, float y1, float x2, float y2) {
        float dx = x1 - x2;
        float dy = y1 - y2;
        return dx * dx + dy * dy;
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
        int history = action == MotionEvent.ACTION_MOVE ? event.getHistorySize() : 0;
        readPenCoords(event, index, 0, history, coords);
        MotionEvent.PointerCoords[] sample = {coords};
        long firstTime = history == 0 ? event.getEventTime() : event.getHistoricalEventTime(0);
        MotionEvent pen = MotionEvent.obtain(downTime, firstTime, action, 1,
                new MotionEvent.PointerProperties[]{properties}, sample,
                event.getMetaState(), event.getButtonState(), event.getXPrecision(), event.getYPrecision(),
                event.getDeviceId(), event.getEdgeFlags(), event.getSource(), event.getFlags());
        for (int h = 1; h <= history; h++) {
            readPenCoords(event, index, h, history, coords);
            long time = h == history ? event.getEventTime() : event.getHistoricalEventTime(h);
            pen.addBatch(time, sample, event.getMetaState());
        }
        return pen;
    }

    private static void readPenCoords(MotionEvent event, int index, int sample, int history,
            MotionEvent.PointerCoords coords) {
        if (sample < history) {
            event.getHistoricalPointerCoords(index, sample, coords);
        } else {
            event.getPointerCoords(index, coords);
        }
    }

    static final class PalmWindowCallback implements Window.Callback {
        private enum Touch { IDLE, PENDING, TWO_FINGER_TAP, SINGLE, CHORD, CONTROL, DROP }

        private final Window.Callback base;
        private final Supplier<View> decor;
        private final BooleanSupplier undo;
        private final float panSlop;
        private final float tapSlop;
        private Touch touch = Touch.IDLE;
        private MotionEvent firstFinger;
        private MotionEvent twoFingerDown;
        private MotionEvent twoFingerLift;
        private MotionEvent lastForwarded;
        private boolean firstFingerMoved;
        private boolean penPriorityAtDown;
        private boolean penDown;
        private boolean penHovering;
        private int penDevice;
        private int penPointer;
        private long penDownTime;
        private long protectUntil;

        PalmWindowCallback(Window.Callback base, Supplier<View> decor, BooleanSupplier undo,
                float touchSlop) {
            this.base = base;
            this.decor = decor;
            this.undo = undo;
            panSlop = touchSlop;
            tapSlop = touchSlop * 2f;
        }

        private boolean penHasPriority(long time) {
            return penDown || penHovering || time < protectUntil;
        }

        private void resetTouch(Touch next) {
            if (firstFinger != null) {
                firstFinger.recycle();
                firstFinger = null;
            }
            recycleChord();
            if (lastForwarded != null) {
                lastForwarded.recycle();
                lastForwarded = null;
            }
            firstFingerMoved = false;
            penPriorityAtDown = false;
            touch = next;
        }

        private void recycleChord() {
            if (twoFingerDown != null) {
                twoFingerDown.recycle();
                twoFingerDown = null;
            }
            if (twoFingerLift != null) {
                twoFingerLift.recycle();
                twoFingerLift = null;
            }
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
            MotionEvent down = firstFinger;
            firstFinger = null;
            touch = next;
            try {
                forwardTouch(down);
            } finally {
                down.recycle();
            }
        }

        private void resumeNativeChord() {
            forwardFirst(Touch.CHORD);
            forwardTouch(twoFingerDown);
            if (twoFingerLift != null) forwardTouch(twoFingerLift);
            recycleChord();
        }

        private boolean routeTwoFingerTap(MotionEvent event) {
            switch (event.getActionMasked()) {
                case MotionEvent.ACTION_POINTER_UP:
                    if (!moved(twoFingerDown, event, tapSlop)
                            && event.getEventTime() - firstFinger.getEventTime() <= TAP_DURATION_MS) {
                        twoFingerLift = MotionEvent.obtainNoHistory(event);
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_UP:
                    if (twoFingerLift != null && !moved(twoFingerDown, event, tapSlop)
                            && event.getEventTime() - firstFinger.getEventTime() <= TAP_DURATION_MS
                            && undo.getAsBoolean()) {
                        resetTouch(Touch.IDLE);
                        return true;
                    }
                    break;
                case MotionEvent.ACTION_MOVE:
                    if (!moved(twoFingerDown, event, tapSlop)
                            && event.getEventTime() - firstFinger.getEventTime() <= TAP_DURATION_MS) {
                        return true;
                    }
                    break;
                default:
                    break;
            }
            if (penPriorityAtDown || penHasPriority(event.getEventTime())) {
                resetTouch(event.getActionMasked() == MotionEvent.ACTION_UP ? Touch.IDLE : Touch.DROP);
                return true;
            }
            resumeNativeChord();
            return false;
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
                    protectUntil = event.getEventTime() + PEN_SETTLE_MS;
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
                penHovering = false;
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
                protectUntil = event.getEventTime() + PEN_SETTLE_MS;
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
                    penPriorityAtDown = penHasPriority(event.getEventTime());
                    firstFinger = MotionEvent.obtainNoHistory(event);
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
            if (action == MotionEvent.ACTION_POINTER_DOWN
                    && touch != Touch.CONTROL && !isFingerChord(event)) {
                cancelTouch();
                return true;
            }

            if (touch == Touch.TWO_FINGER_TAP && routeTwoFingerTap(event)) return true;

            if (touch == Touch.PENDING) {
                long elapsed = event.getEventTime() - firstFinger.getEventTime();
                boolean stylusPriority = penPriorityAtDown || penHasPriority(event.getEventTime());
                if (action == MotionEvent.ACTION_POINTER_DOWN) {
                    if (elapsed <= CHORD_WINDOW_MS && !firstFingerMoved && !moved(firstFinger, event, tapSlop)
                            && distanceSquared(event.getX(0), event.getY(0), event.getX(1), event.getY(1))
                                    >= panSlop * panSlop) {
                        twoFingerDown = MotionEvent.obtainNoHistory(event);
                        touch = Touch.TWO_FINGER_TAP;
                        return true;
                    }
                    if (stylusPriority) {
                        resetTouch(Touch.DROP);
                        return true;
                    }
                    forwardFirst(Touch.CHORD);
                } else if (action == MotionEvent.ACTION_MOVE) {
                    firstFingerMoved |= moved(firstFinger, event, tapSlop);
                    if (stylusPriority) return true;
                    // A fingertip can shift slightly as it settles before the second lands.
                    // A decisive swipe still starts on its first movement.
                    if (!firstFingerMoved
                            && (elapsed < FINGER_SETTLE_MS || !moved(firstFinger, event, panSlop))) {
                        return true;
                    }
                    forwardFirst(Touch.SINGLE);
                } else if (action == MotionEvent.ACTION_UP) {
                    if (stylusPriority || elapsed > TAP_DURATION_MS
                            || firstFingerMoved || moved(firstFinger, event, tapSlop)) {
                        resetTouch(Touch.IDLE);
                        return true;
                    }
                    forwardFirst(Touch.SINGLE);
                } else {
                    return true;
                }
            } else if (touch == Touch.SINGLE && action == MotionEvent.ACTION_POINTER_DOWN) {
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
                cancelTouch();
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
