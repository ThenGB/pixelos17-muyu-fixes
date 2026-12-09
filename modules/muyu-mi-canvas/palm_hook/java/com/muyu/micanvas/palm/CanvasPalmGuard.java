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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-Zygisk Pro-Grade Smart Palm Rejection & Two-Finger Undo Guard (v2.0)
 * for Official Xiaomi Mi Canvas (com.miui.creation).
 *
 * Architecture (4-State Buffered Intent Classifier):
 *   1. UI-Widget Aware Pass-Through (0 ms latency):
 *      Detects real clickable/scrollable UI controls (toolbars, floating brush dock,
 *      color wheel, layer drawer, undo/redo buttons) via view-tree hit-testing and
 *      lets fingertip taps pass immediately while still rejecting obvious palm blobs.
 *   2. Deferred Evaluation Buffer (65 ms max) on Drawing Canvas:
 *      Buffers initial single-finger ACTION_DOWN on the drawing surface before
 *      dispatching to Mi Canvas so resting palm/pinky/heel landing BEFORE the stylus
 *      enters hover range is silently discarded with ZERO stray dots or zoom jumps.
 *   3. Instant Multi-Finger Tap-to-Undo / Redo / Pinch-Zoom Fast-Path:
 *      The exact millisecond a clean 2nd/3rd fingertip arrives (ACTION_POINTER_DOWN,
 *      passing fingertip geometry & minimum inter-finger separation), all buffered
 *      events flush intact into Mi Canvas — even right after lifting the Focus Pen
 *      (eliminating the 1200ms lockout that broke 2-finger tap-to-undo!).
 *   4. Active Stylus Session & Hover-Cone Protection:
 *      During active Focus Pen drawing (within 2.8s of stylus contact or when
 *      isOnlyPenWrite=true), lingering single-finger canvas contacts (resting palm,
 *      knuckle, wrist) are cleanly suppressed, while distant 2-finger Undo/Redo/Zoom
 *      and UI widget taps remain 100% responsive.
 */
public final class CanvasPalmGuard {
    private static final String TAG = "MuyuMiCanvasPalm";
    private static final int TOOL_TYPE_PALM = 5; // MotionEvent.TOOL_TYPE_PALM (@hide)

    // Calibrated for Xiaomi Pad 7 Pro NVTCapacitiveTouchScreen (3200x2136, ~15.09 px/raw)
    private static final float IMMEDIATE_PALM_MAJOR_PX = 245.0f;
    private static final float IMMEDIATE_PALM_MINOR_PX = 195.0f;
    private static final float EVAL_PALM_MAJOR_PX      = 235.0f;
    private static final float EVAL_PALM_MINOR_PX      = 185.0f;
    private static final float MULTITOUCH_PALM_MAJOR   = 315.0f;
    private static final float MULTITOUCH_PALM_MINOR   = 235.0f;
    private static final float UI_HUGE_PALM_MAJOR_PX   = 390.0f;
    private static final float MIN_FINGER_PAIR_DIST_PX = 62.0f;
    private static final float HOVER_PALM_CONE_PX      = 540.0f;

    private static final long EVAL_BUFFER_MS           = 110L;
    private static final long LATE_MULTI_RESCUE_MS     = 220L;
    private static final long ACTIVE_STYLUS_SESSION_MS = 2800L;
    private static final long QUICK_TAP_REJECT_MS      = 280L;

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
                    Log.i(TAG, "CanvasPalmGuard v2.0 installed in " + app.getPackageName());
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
        Log.i(TAG, "Attached CanvasPalmGuard v2.0 to " + cn);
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
            if (ev.getToolType(i) == TOOL_TYPE_PALM) return true;
        }
        return false;
    }

    private static boolean hasPalmGeometry(MotionEvent ev, float maxMajor, float maxMinor) {
        int n = ev.getPointerCount();
        for (int i = 0; i < n; i++) {
            int tt = ev.getToolType(i);
            if (tt == MotionEvent.TOOL_TYPE_STYLUS || tt == MotionEvent.TOOL_TYPE_ERASER) continue;
            float maj = ev.getTouchMajor(i);
            float min = ev.getTouchMinor(i);
            if (maj >= maxMajor || min >= maxMinor) return true;
            // Broad flat contact (both axes wide simultaneously)
            if (maj >= (maxMajor * 0.86f) && min >= (maxMinor * 0.80f)) return true;
        }
        return false;
    }

    private static boolean isCleanMultitouchFingertips(MotionEvent ev) {
        int n = ev.getPointerCount();
        if (n < 2 || n > 3) return false;
        if (hasPalmToolType(ev)) return false;
        if (hasPalmGeometry(ev, IMMEDIATE_PALM_MAJOR_PX, IMMEDIATE_PALM_MINOR_PX)) return false;

        // Reject split single-palm blobs that appear unrealistically close (< 62 px apart)
        for (int i = 0; i < n; i++) {
            for (int j = i + 1; j < n; j++) {
                float dx = ev.getX(i) - ev.getX(j);
                float dy = ev.getY(i) - ev.getY(j);
                if (dx * dx + dy * dy < MIN_FINGER_PAIR_DIST_PX * MIN_FINGER_PAIR_DIST_PX) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * Hit-test whether (rawX, rawY) lands on a real interactive UI control (toolbar button,
     * floating brush dock, slider, color swatch, layer drawer) rather than the full-screen canvas.
     */
    private static boolean isOverInteractiveUi(View decor, float x, float y) {
        if (decor == null) return false;
        int dw = decor.getWidth();
        int dh = decor.getHeight();
        if (dw <= 0 || dh <= 0) return false;

        // Top / bottom toolbar strips always treated as UI chrome
        if (y <= 155.0f || y >= (dh - 155.0f)) return true;

        long screenArea = (long) dw * (long) dh;
        int[] loc = new int[2];
        return hitSmallInteractiveChild(decor, x, y, screenArea, loc, 0);
    }

    private static boolean hitSmallInteractiveChild(View v, float x, float y, long screenArea, int[] loc, int depth) {
        if (v == null || v.getVisibility() != View.VISIBLE || v.getAlpha() < 0.05f || depth > 14) {
            return false;
        }
        int w = v.getWidth();
        int h = v.getHeight();
        if (w <= 0 || h <= 0) return false;
        v.getLocationInWindow(loc);
        if (x < loc[0] || x > loc[0] + w || y < loc[1] || y > loc[1] + h) {
            return false;
        }

        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = vg.getChildCount() - 1; i >= 0; i--) {
                if (hitSmallInteractiveChild(vg.getChildAt(i), x, y, screenArea, loc, depth + 1)) {
                    return true;
                }
            }
        }

        // Ignore full-screen canvas containers (> 45% screen area)
        long area = (long) w * (long) h;
        if (area >= (screenArea * 45L / 100L)) return false;

        // Small visible clickable/focusable/scrollable view = genuine UI control
        return v.isClickable() || v.isLongClickable() || v.isFocusable()
                || v.canScrollHorizontally(1) || v.canScrollHorizontally(-1)
                || v.canScrollVertically(1) || v.canScrollVertically(-1);
    }

    private static final class PalmWindowCallback implements Window.Callback {
        private static final int ST_IDLE = 0;
        private static final int ST_EVALUATING = 1;
        private static final int ST_PASS_UI = 2;
        private static final int ST_PASS_SINGLE = 3;
        private static final int ST_PASS_MULTI = 4;
        private static final int ST_SUPPRESSED = 5;

        private final Activity mAct;
        private final Window.Callback mBase;
        private final List<MotionEvent> mBuffer = new ArrayList<>(12);

        private int mState = ST_IDLE;
        private boolean mStylusTouching = false;
        private boolean mStylusHovering = false;
        private long mLastStylusTouchMs = 0L;
        private long mLastStylusHoverMs = 0L;
        private float mLastStylusX = -1f;
        private float mLastStylusY = -1f;

        private float mDownX = 0f;
        private float mDownY = 0f;
        private float mMaxMoveSq = 0f;
        private float mMaxEvalMajor = 0f;
        private long mEvalStartMs = 0L;
        private boolean mSuppressedOnlyForSession = false;

        private boolean mOnlyPenWrite = true;
        private long mLastPrefReadMs = 0L;

        private long mRejectedCount = 0L;
        private long mMultiPassCount = 0L;
        private long mLastLogMs = 0L;

        private final Runnable mEvalTimeout = new Runnable() {
            @Override
            public void run() {
                if (mState != ST_EVALUATING) return;
                finalizeSingleEvaluation(false);
            }
        };

        PalmWindowCallback(Activity act, Window.Callback base) {
            mAct = act;
            mBase = base;
            refreshPenOnlyPref();
        }

        private void refreshPenOnlyPref() {
            long now = SystemClock.uptimeMillis();
            if (now - mLastPrefReadMs < 2000L) return;
            mLastPrefReadMs = now;
            try {
                SharedPreferences sp = mAct.getSharedPreferences("creation_shpref", Context.MODE_PRIVATE);
                if (sp != null) {
                    mOnlyPenWrite = sp.getBoolean("isOnlyPenWrite", true);
                }
            } catch (Throwable ignored) {}
        }

        private void logReject(String reason, MotionEvent ev) {
            mRejectedCount++;
            long now = SystemClock.uptimeMillis();
            if (now - mLastLogMs >= 2000L) {
                mLastLogMs = now;
                float maj = (ev != null && ev.getPointerCount() > 0) ? ev.getTouchMajor(0) : mMaxEvalMajor;
                Log.i(TAG, "Rejected palm (" + reason + ") rej=" + mRejectedCount
                        + " multiPass=" + mMultiPassCount
                        + " major=" + Math.round(maj)
                        + " onlyPen=" + mOnlyPenWrite);
            }
        }

        private void clearBuffer() {
            sMain.removeCallbacks(mEvalTimeout);
            for (int i = 0; i < mBuffer.size(); i++) {
                mBuffer.get(i).recycle();
            }
            mBuffer.clear();
        }

        private void flushBufferTo(int nextState) {
            sMain.removeCallbacks(mEvalTimeout);
            mState = nextState;
            List<MotionEvent> copy = new ArrayList<>(mBuffer);
            mBuffer.clear();
            for (int i = 0; i < copy.size(); i++) {
                MotionEvent e = copy.get(i);
                try {
                    mBase.dispatchTouchEvent(e);
                } finally {
                    e.recycle();
                }
            }
        }

        private void cancelActiveToSuppressed(MotionEvent ref, String reason) {
            if (mState == ST_EVALUATING) {
                clearBuffer();
                mState = ST_SUPPRESSED;
                logReject("buf-" + reason, ref);
                return;
            }
            if (mState == ST_PASS_SINGLE || mState == ST_PASS_MULTI || mState == ST_PASS_UI) {
                mState = ST_SUPPRESSED;
                MotionEvent cancel = MotionEvent.obtain(ref);
                cancel.setAction(MotionEvent.ACTION_CANCEL);
                try {
                    mBase.dispatchTouchEvent(cancel);
                } finally {
                    cancel.recycle();
                }
                logReject("cancel-" + reason, ref);
            }
        }

        private boolean isInsideHoverPalmCone(MotionEvent ev) {
            if (!mStylusHovering || mLastStylusX < 0f) return false;
            long now = SystemClock.uptimeMillis();
            if (now - mLastStylusHoverMs > 400L) {
                mStylusHovering = false;
                return false;
            }
            int n = ev.getPointerCount();
            for (int i = 0; i < n; i++) {
                float dx = ev.getX(i) - mLastStylusX;
                float dy = ev.getY(i) - mLastStylusY;
                if (dx * dx + dy * dy <= HOVER_PALM_CONE_PX * HOVER_PALM_CONE_PX) {
                    return true;
                }
            }
            return false;
        }

        private void finalizeSingleEvaluation(boolean onUp) {
            long now = SystemClock.uptimeMillis();
            boolean activeSession = mStylusTouching || mStylusHovering
                    || (mLastStylusTouchMs > 0L && (now - mLastStylusTouchMs) < ACTIVE_STYLUS_SESSION_MS);

            // 1. Always suppress if stylus is touching, hovering near touch, or palm size appeared
            if (mStylusTouching || mMaxEvalMajor >= EVAL_PALM_MAJOR_PX) {
                clearBuffer();
                mState = onUp ? ST_IDLE : ST_SUPPRESSED;
                logReject(mStylusTouching ? "eval-stylus" : "eval-palm-size", null);
                return;
            }

            // 2. If single-finger gesture persisted 65ms without a 2nd fingertip:
            if (!onUp) {
                // During active Focus Pen session (or Pen-Only mode with stationary/broad touch),
                // a single-finger touch inside the drawing canvas is almost always a resting palm/knuckle!
                boolean stationaryOrBroad = (mMaxMoveSq < 28f * 28f) || (mMaxEvalMajor >= 195.0f);
                if (activeSession || (mOnlyPenWrite && stationaryOrBroad)) {
                    clearBuffer();
                    mState = ST_SUPPRESSED;
                    mSuppressedOnlyForSession = (mMaxEvalMajor < 225.0f);
                    logReject(activeSession ? "eval-active-session-palm" : "eval-pen-only-palm", null);
                    return;
                }
                // User put pen away (> 2.8s) and is genuinely panning/drawing with a crisp single fingertip
                flushBufferTo(ST_PASS_SINGLE);
                return;
            }

            // 3. Quick single-finger tap completed (< 65ms) inside canvas area
            boolean justLiftedStylus = mLastStylusTouchMs > 0L && (now - mLastStylusTouchMs) < QUICK_TAP_REJECT_MS;
            if (justLiftedStylus || (mOnlyPenWrite && activeSession && mMaxEvalMajor >= 185.0f)) {
                clearBuffer();
                mState = ST_IDLE;
                logReject("eval-quick-bounce", null);
                return;
            }
            // Allow clean single-finger canvas tap (e.g., tapping selection/text/popup)
            flushBufferTo(ST_IDLE);
        }

        @Override
        public boolean dispatchGenericMotionEvent(MotionEvent ev) {
            if (ev != null && hasStylusPointer(ev)) {
                int act = ev.getActionMasked();
                long now = SystemClock.uptimeMillis();
                mLastStylusHoverMs = now;
                if (ev.getPointerCount() > 0) {
                    mLastStylusX = ev.getX(0);
                    mLastStylusY = ev.getY(0);
                }
                if (act == MotionEvent.ACTION_HOVER_EXIT) {
                    mStylusHovering = false;
                } else if (act == MotionEvent.ACTION_HOVER_ENTER || act == MotionEvent.ACTION_HOVER_MOVE) {
                    mStylusHovering = true;
                    // Preempt buffered or single-finger palm contact when stylus hovers in!
                    // Do NOT cancel active clean 2-finger Undo/Zoom in the user's other hand.
                    if (mState == ST_EVALUATING || mState == ST_PASS_SINGLE) {
                        cancelActiveToSuppressed(ev, "preempt-hover");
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

            // 1. Stylus / Eraser always passes through with 0 ms latency
            if (hasStylusPointer(ev)) {
                mLastStylusTouchMs = now;
                mLastStylusHoverMs = now;
                if (ev.getPointerCount() > 0) {
                    mLastStylusX = ev.getX(0);
                    mLastStylusY = ev.getY(0);
                }
                mStylusTouching = (action != MotionEvent.ACTION_UP && action != MotionEvent.ACTION_CANCEL);
                if (!mStylusTouching) mStylusHovering = false;

                // Physical stylus touchdown preempts ANY lingering finger/palm gesture
                if (mState == ST_EVALUATING || mState == ST_PASS_SINGLE || mState == ST_PASS_MULTI) {
                    cancelActiveToSuppressed(ev, "preempt-stylus-down");
                }
                return mBase.dispatchTouchEvent(ev);
            }

            // 2. Non-stylus event (FINGER / PALM / UNKNOWN)
            refreshPenOnlyPref();

            if (action == MotionEvent.ACTION_DOWN) {
                clearBuffer();
                mState = ST_IDLE;
                mSuppressedOnlyForSession = false;
                mDownX = ev.getX(0);
                mDownY = ev.getY(0);
                mMaxMoveSq = 0f;
                mMaxEvalMajor = ev.getTouchMajor(0);
                mEvalStartMs = now;

                boolean isPalmType = hasPalmToolType(ev);
                if (isPalmType || mStylusTouching) {
                    mState = ST_SUPPRESSED;
                    logReject(isPalmType ? "down-tool-palm" : "down-stylus-active", ev);
                    return true;
                }

                // UI Controls (toolbars, brush dock, color picker, undo/redo buttons) pass immediately!
                View decor = mAct.getWindow() != null ? mAct.getWindow().getDecorView() : null;
                if (isOverInteractiveUi(decor, mDownX, mDownY)) {
                    if (ev.getTouchMajor(0) >= UI_HUGE_PALM_MAJOR_PX) {
                        mState = ST_SUPPRESSED;
                        logReject("down-ui-huge-palm", ev);
                        return true;
                    }
                    mState = ST_PASS_UI;
                    return mBase.dispatchTouchEvent(ev);
                }

                // Immediate reject obvious palm blobs or hand resting directly under hovering pen tip
                if (hasPalmGeometry(ev, IMMEDIATE_PALM_MAJOR_PX, IMMEDIATE_PALM_MINOR_PX)
                        || isInsideHoverPalmCone(ev)) {
                    mState = ST_SUPPRESSED;
                    logReject(isInsideHoverPalmCone(ev) ? "down-hover-cone" : "down-palm-geom", ev);
                    return true;
                }

                // Enter 65ms Smart Deferred Evaluation Buffer on the drawing canvas:
                // - If 2nd fingertip lands -> INSTANT flush for flawless 2-finger Undo / Zoom!
                // - If palm settles or stylus arrives -> silent drop with ZERO stray marks!
                mState = ST_EVALUATING;
                mBuffer.add(MotionEvent.obtain(ev));
                sMain.postDelayed(mEvalTimeout, EVAL_BUFFER_MS);
                return true;
            }

            // Handle already-suppressed sequence cleanly until all fingers lift,
            // with rescue for slightly staggered intentional 2-finger tap-to-undo (< 220ms)
            if (mState == ST_SUPPRESSED) {
                if (mSuppressedOnlyForSession
                        && action == MotionEvent.ACTION_POINTER_DOWN
                        && !mStylusTouching
                        && (now - mEvalStartMs) <= LATE_MULTI_RESCUE_MS
                        && isCleanMultitouchFingertips(ev)) {
                    mSuppressedOnlyForSession = false;
                    mState = ST_PASS_MULTI;
                    mMultiPassCount++;
                    // Synthesize clean ACTION_DOWN for pointer 0 before forwarding ACTION_POINTER_DOWN
                    MotionEvent.PointerProperties[] p0Props = new MotionEvent.PointerProperties[]{new MotionEvent.PointerProperties()};
                    MotionEvent.PointerCoords[] p0Coords = new MotionEvent.PointerCoords[]{new MotionEvent.PointerCoords()};
                    ev.getPointerProperties(0, p0Props[0]);
                    ev.getPointerCoords(0, p0Coords[0]);
                    MotionEvent synDown = MotionEvent.obtain(
                            ev.getDownTime(), ev.getEventTime(), MotionEvent.ACTION_DOWN,
                            1, p0Props, p0Coords, ev.getMetaState(), ev.getButtonState(),
                            ev.getXPrecision(), ev.getYPrecision(), ev.getDeviceId(),
                            ev.getEdgeFlags(), ev.getSource(), ev.getFlags());
                    try {
                        mBase.dispatchTouchEvent(synDown);
                    } finally {
                        synDown.recycle();
                    }
                    return mBase.dispatchTouchEvent(ev);
                }
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    mState = ST_IDLE;
                    mSuppressedOnlyForSession = false;
                }
                return true;
            }

            // Handle active UI control press (toolbar / slider / palette)
            if (mState == ST_PASS_UI) {
                if (hasPalmToolType(ev) || hasPalmGeometry(ev, UI_HUGE_PALM_MAJOR_PX, 280.0f)) {
                    cancelActiveToSuppressed(ev, "ui-palm");
                    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) mState = ST_IDLE;
                    return true;
                }
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    mState = ST_IDLE;
                }
                return mBase.dispatchTouchEvent(ev);
            }

            // Handle buffered EVALUATING state (0..65ms)
            if (mState == ST_EVALUATING) {
                // Track peak contact size & movement during evaluation
                for (int i = 0; i < ev.getPointerCount(); i++) {
                    float maj = ev.getTouchMajor(i);
                    if (maj > mMaxEvalMajor) mMaxEvalMajor = maj;
                }
                float dx = ev.getX(0) - mDownX;
                float dy = ev.getY(0) - mDownY;
                float d2 = dx * dx + dy * dy;
                if (d2 > mMaxMoveSq) mMaxMoveSq = d2;

                // Instant silent drop if palm escalates or 4+ palm-cluster blobs appear
                if (hasPalmToolType(ev) || ev.getPointerCount() >= 4
                        || hasPalmGeometry(ev, EVAL_PALM_MAJOR_PX, EVAL_PALM_MINOR_PX)
                        || mStylusTouching) {
                    clearBuffer();
                    mState = (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL)
                            ? ST_IDLE : ST_SUPPRESSED;
                    logReject("eval-escalated-palm", ev);
                    return true;
                }

                // INSTANT MULTI-FINGER FAST-PATH (2-Finger Tap to Undo / 3-Finger Redo / Pinch-Zoom!)
                if (action == MotionEvent.ACTION_POINTER_DOWN) {
                    if (isCleanMultitouchFingertips(ev)) {
                        mBuffer.add(MotionEvent.obtain(ev));
                        mMultiPassCount++;
                        flushBufferTo(ST_PASS_MULTI);
                        return true;
                    } else {
                        // Split palm cluster masquerading as 2 touches -> silently drop!
                        clearBuffer();
                        mState = ST_SUPPRESSED;
                        logReject("eval-split-palm", ev);
                        return true;
                    }
                }

                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    mBuffer.add(MotionEvent.obtain(ev));
                    if (action == MotionEvent.ACTION_CANCEL) {
                        clearBuffer();
                        mState = ST_IDLE;
                    } else {
                        finalizeSingleEvaluation(true);
                    }
                    return true;
                }

                // Buffer MOVE events while waiting (cap buffer size for safety)
                if (mBuffer.size() < 16) {
                    mBuffer.add(MotionEvent.obtain(ev));
                }
                if (now - mEvalStartMs >= EVAL_BUFFER_MS) {
                    finalizeSingleEvaluation(false);
                }
                return true;
            }

            // Handle PASS_MULTI (2-finger Undo / 3-finger Redo / Pinch-Zoom)
            if (mState == ST_PASS_MULTI) {
                if (hasPalmToolType(ev) || ev.getPointerCount() >= 4
                        || hasPalmGeometry(ev, MULTITOUCH_PALM_MAJOR, MULTITOUCH_PALM_MINOR)
                        || mStylusTouching) {
                    cancelActiveToSuppressed(ev, "multi-palm");
                    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) mState = ST_IDLE;
                    return true;
                }
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    mState = ST_IDLE;
                }
                return mBase.dispatchTouchEvent(ev);
            }

            // Handle PASS_SINGLE (intentional single-finger gesture outside active stylus window)
            if (mState == ST_PASS_SINGLE) {
                if (action == MotionEvent.ACTION_POINTER_DOWN && isCleanMultitouchFingertips(ev)) {
                    mState = ST_PASS_MULTI;
                    mMultiPassCount++;
                    return mBase.dispatchTouchEvent(ev);
                }
                if (hasPalmToolType(ev) || mStylusTouching || isInsideHoverPalmCone(ev)
                        || hasPalmGeometry(ev, IMMEDIATE_PALM_MAJOR_PX, IMMEDIATE_PALM_MINOR_PX)) {
                    cancelActiveToSuppressed(ev, "single-palm");
                    if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) mState = ST_IDLE;
                    return true;
                }
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    mState = ST_IDLE;
                }
                return mBase.dispatchTouchEvent(ev);
            }

            // Fallback (ST_IDLE with non-DOWN event)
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
