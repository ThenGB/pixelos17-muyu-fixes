package com.muyu.wps;

import android.app.Activity;
import android.app.ActivityManager;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import android.view.PixelCopy;
import java.net.URLDecoder;
import android.app.Application;
import android.app.ActivityOptions;
import android.app.Instrumentation;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ActivityInfo;
import android.content.res.Configuration;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.WeakHashMap;

/**
 * Lightweight Android 17 Multi-Window helper loaded inside com.xiaomi.wpslauncher
 * by MuyuWpsZygisk. Tracks real Activity/SessionView dimensions across Fullscreen,
 * Split-Screen, Desktop Windowing (Freeform), and Portrait/Landscape transitions,
 * bridges MslDragLayout title-bar drags to Android freeform task movement,
 * and publishes geometry via sys.mslg.mw_size / muyu_mslgd -> MSLgRdp -> Weston RAIL.
 */
public final class MuyuWpsMwHelper {
    private static final String TAG = "MuyuWpsMwHelper";
    private static final long RESIZE_INTERVAL_MS = 55L;
    private static final long DRAG_MOVE_INTERVAL_MS = 45L;
    private static final int WINDOWING_MODE_FREEFORM = WpsDesktopLaunch.FREEFORM;

    private static volatile boolean sInstalled = false;
    private static volatile boolean sEnteredDesktopMode = false;
    private static final Handler sHandler = new Handler(Looper.getMainLooper());
    private static final WeakHashMap<Activity, View.OnLayoutChangeListener> sListeners = new WeakHashMap<>();
    private static final WeakHashMap<Activity, PcFrameDesktopState> sDesktopStates = new WeakHashMap<>();
    private static final WeakHashMap<Activity, Long> sLastDragMoveMs = new WeakHashMap<>();
    private static final WeakHashMap<Activity, Boolean> sDragCallbacks = new WeakHashMap<>();
    private static final WeakHashMap<Activity, String> sLastTaskDescKey = new WeakHashMap<>();
    private static volatile boolean sSurfaceFieldResolved = false;
    private static Field sFieldSurfaceView = null;
    private static final WeakHashMap<Activity, Long> sLastBroadcastMs = new WeakHashMap<>();
    private static volatile long sLastTearOffMs = 0L;
    private static volatile Rect sLastTearOffParentBounds = null;
    private static final WeakHashMap<Activity, Runnable> sRevealRunnables = new WeakHashMap<>();
    private static final WeakHashMap<Activity, Rect> sCachedDesktopBounds = new WeakHashMap<>();
    private static volatile WeakReference<Activity> sLastResumedActivity = new WeakReference<>(null);
    private static Method sSysPropSet;
    private static volatile Method sGetCurWinMetrics;
    private static volatile Method sGetMaxWinMetrics;
    private static volatile Method sWinMetricsGetBounds;
    private static volatile Field sWinConfigField;
    private static volatile Method sGetWindowingMode;
    private static volatile Field sFieldDragLayout;
    private static volatile Field sFieldDragSurfaceInfo;
    private static volatile Field sFieldDragFullScreen;
    private static volatile Field sFieldDragActive;
    private static volatile Field sFieldRailLeft;
    private static volatile Field sFieldRailTop;
    private static volatile boolean sDragFieldsResolved = false;

    private static int sLastSentW = 0;
    private static int sLastSentH = 0;
    private static int sPendingW = 0;
    private static int sPendingH = 0;
    private static long sLastWriteMs = 0L;

    private static final Runnable sFlushRunnable = new Runnable() {
        @Override
        public void run() {
            int w = sPendingW;
            int h = sPendingH;
            if (w >= 320 && h >= 240) {
                publishSize(w, h);
            }
        }
    };

    private MuyuWpsMwHelper() {}

    public static boolean install() {
        if (sInstalled) return true;
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Method curAppMid = atCls.getDeclaredMethod("currentApplication");
            curAppMid.setAccessible(true);
            Application app = (Application) curAppMid.invoke(null);
            if (app == null) {
                return false;
            }
            Class<?> spCls = Class.forName("android.os.SystemProperties");
            sSysPropSet = spCls.getDeclaredMethod("set", String.class, String.class);
            sSysPropSet.setAccessible(true);

            app.registerActivityLifecycleCallbacks(new LifecycleCallbacks());
            installLaunchMonitor(atCls);
            sInstalled = true;
            Log.i(TAG, "Installed Android 17 multi-window lifecycle bridge on " + app.getPackageName());
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "install() deferred/failed: " + t);
            return false;
        }
    }

    private static void installLaunchMonitor(Class<?> activityThread) {
        try {
            Object thread = activityThread.getMethod("currentActivityThread").invoke(null);
            Instrumentation instrumentation = (Instrumentation) activityThread
                    .getMethod("getInstrumentation").invoke(thread);
            instrumentation.addMonitor(new Instrumentation.ActivityMonitor() {
                public Instrumentation.ActivityResult onStartActivity(
                        Context context, Intent intent, Bundle options) {
                    if (intent == null || intent.getComponent() == null
                            || !WpsDesktopLaunch.PACKAGE.equals(intent.getComponent().getPackageName())) {
                        return null;
                    }
                    Activity source = (context instanceof Activity)
                            ? (Activity) context
                            : sLastResumedActivity.get();
                    if (source == null) return null;

                    String sourceClass = source.getClass().getName();
                    String targetClass = intent.getComponent().getClassName();
                    if (!WpsDesktopLaunch.WORKSPACE.equals(targetClass)
                            && !WpsDesktopLaunch.DIALOG.equals(targetClass)) return null;

                    Rect bounds = getDesktopBounds(source);
                    if (bounds == null && WpsDesktopLaunch.WELCOME.equals(sourceClass)
                            && WpsDesktopLaunch.WORKSPACE.equals(targetClass)) {
                        // Launching from Home (outside Desktop Mode): pre-seed 72% floating bounds
                        // without forcing windowingMode so MuyuWpsSysUiHelper activates Desktop Mode
                        // directly into 72% freeform (zero initial maximized flash).
                        if (options != null) {
                            ActivityOptions ao = ActivityOptions.makeCustomAnimation(source, 0, 0);
                            ao.setLaunchBounds(defaultFreeformBounds(source));
                            options.putAll(ao.toBundle());
                        }
                        Log.i(TAG, "Deferring Welcome -> Workspace desktop entry with pre-seeded 72% bounds");
                        return null;
                    }
                    if (bounds == null) {
                        bounds = defaultFreeformBounds(source);
                    }
                    PcFrameDesktopState desktop = findDesktopState(source);
                    int winId = intent.getIntExtra("window_id", -1);
                    boolean independent = false;
                    if (winId > 0) {
                        if (desktop != null) {
                            independent = desktop.isIndependentWindow(winId);
                        } else if (WpsDesktopLaunch.DIALOG.equals(targetClass)) {
                            independent = true;
                        }
                    }
                    Rect popupBounds = (desktop != null && winId > 0)
                            ? desktop.getPopupLaunchBounds(winId, source) : null;
                    boolean forceBounds = popupBounds != null;
                    Rect launchBounds = forceBounds ? popupBounds : bounds;
                    if (!forceBounds && independent && (SystemClock.uptimeMillis() - sLastTearOffMs) < 3000L
                            && sLastTearOffParentBounds != null) {
                        Rect base = new Rect(sLastTearOffParentBounds);
                        base.offset(96, 72);
                        Rect full = defaultFreeformBounds(source);
                        if (base.right > full.right + 120) base.offsetTo(Math.max(48, full.left), base.top);
                        if (base.bottom > full.bottom + 100) base.offsetTo(base.left, Math.max(80, full.top));
                        launchBounds = base;
                        forceBounds = true;
                        sLastTearOffMs = 0L;
                    }
                    int origFlags = intent.getFlags();
                    if (WpsDesktopLaunch.prepare(sourceClass, intent, launchBounds, options, independent, forceBounds)) {
                        if (options != null) {
                            options.putAll(ActivityOptions.makeCustomAnimation(source, 0, 0).toBundle());
                        }
                        Log.i(TAG, "Prepared PC Frame desktop launch: " + sourceClass + " -> "
                                + intent.getComponent().getClassName()
                                + " winId=" + winId + " independent=" + independent
                                + " flags=0x" + Integer.toHexString(origFlags)
                                + "->0x" + Integer.toHexString(intent.getFlags())
                                + " opts=" + (options != null));
                    }
                    return null;
                }
            });
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Desktop launch handoff unavailable", e);
        }
    }

    private static PcFrameDesktopState findDesktopState(Activity source) {
        PcFrameDesktopState state = sDesktopStates.get(source);
        if (state != null) return state;
        for (PcFrameDesktopState candidate : sDesktopStates.values()) {
            if (candidate != null) return candidate;
        }
        return null;
    }

    private static Rect defaultFreeformBounds(Activity activity) {
        try {
            Object metrics = WindowManager.class.getMethod("getMaximumWindowMetrics")
                    .invoke(activity.getWindowManager());
            Rect full = (Rect) metrics.getClass().getMethod("getBounds").invoke(metrics);
            int mx = Math.max(48, full.width() / 16);
            int my = Math.max(48, full.height() / 14);
            return new Rect(full.left + mx, full.top + my, full.right - mx, full.bottom - my);
        } catch (Throwable ignored) {
            return new Rect(160, 120, 2880, 1840);
        }
    }

    static Rect getDesktopBounds(Activity activity) {
        if (!activity.isInMultiWindowMode()) {
            sCachedDesktopBounds.remove(activity);
            return null;
        }
        try {
            Method curMetrics = sGetCurWinMetrics;
            if (curMetrics == null) {
                curMetrics = WindowManager.class.getMethod("getCurrentWindowMetrics");
                sGetCurWinMetrics = curMetrics;
            }
            Object metrics = curMetrics.invoke(activity.getWindowManager());
            Method getBounds = sWinMetricsGetBounds;
            if (getBounds == null) {
                getBounds = metrics.getClass().getMethod("getBounds");
                sWinMetricsGetBounds = getBounds;
            }
            Rect bounds = (Rect) getBounds.invoke(metrics);
            try {
                Field wcField = sWinConfigField;
                if (wcField == null) {
                    wcField = Configuration.class.getField("windowConfiguration");
                    sWinConfigField = wcField;
                }
                Object config = wcField.get(activity.getResources().getConfiguration());
                Method getMode = sGetWindowingMode;
                if (getMode == null) {
                    getMode = config.getClass().getMethod("getWindowingMode");
                    sGetWindowingMode = getMode;
                }
                int mode = (int) getMode.invoke(config);
                Rect res = mode == WINDOWING_MODE_FREEFORM ? bounds : null;
                if (res != null) sCachedDesktopBounds.put(activity, res);
                else sCachedDesktopBounds.remove(activity);
                return res;
            } catch (ReflectiveOperationException ignored) {
                // The caption is a fallback on ROMs that hide WindowConfiguration.
            }
            Object insets = metrics.getClass().getMethod("getWindowInsets").invoke(metrics);
            Class<?> types = Class.forName("android.view.WindowInsets$Type");
            int caption = (int) types.getMethod("captionBar").invoke(null);
            Object inset = WindowInsets.class.getMethod("getInsetsIgnoringVisibility", int.class)
                    .invoke(insets, caption);
            if (inset.getClass().getField("top").getInt(inset) == 0) {
                sCachedDesktopBounds.remove(activity);
                return null;
            }
            sCachedDesktopBounds.put(activity, bounds);
            return bounds;
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Cannot read the desktop bounds", e);
            return null;
        }
    }

    private static Rect getCachedDesktopBounds(Activity activity) {
        Rect cached = sCachedDesktopBounds.get(activity);
        if (cached != null) return cached;
        return getDesktopBounds(activity);
    }

    private static Rect getMaxDisplayBounds(Activity activity) {
        try {
            Method maxMetrics = sGetMaxWinMetrics;
            if (maxMetrics == null) {
                maxMetrics = WindowManager.class.getMethod("getMaximumWindowMetrics");
                sGetMaxWinMetrics = maxMetrics;
            }
            Object metrics = maxMetrics.invoke(activity.getWindowManager());
            Method getBounds = sWinMetricsGetBounds;
            if (getBounds == null) {
                getBounds = metrics.getClass().getMethod("getBounds");
                sWinMetricsGetBounds = getBounds;
            }
            return (Rect) getBounds.invoke(metrics);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isLinuxVirtualActivity(Activity activity) {
        return WpsDesktopLaunch.WORKSPACE.equals(activity.getClass().getName());
    }

    private static boolean isWpsDialogActivity(Activity a) {
        return a != null && WpsDesktopLaunch.DIALOG.equals(a.getClass().getName());
    }

    private static View findTargetView(Activity activity) {
        int resId = activity.getResources().getIdentifier("sessionView", "id", activity.getPackageName());
        if (resId != 0) {
            View v = activity.findViewById(resId);
            if (v != null) return v;
        }
        resId = activity.getResources().getIdentifier("drag_view", "id", activity.getPackageName());
        if (resId != 0) {
            View v = activity.findViewById(resId);
            if (v != null) return v;
        }
        return activity.findViewById(android.R.id.content);
    }

    /**
     * Suppresses the transient fullscreen/maximized first frame during cold launch from Home
     * while MuyuWpsSysUiHelper moves the task into PixelOS Desktop freeform, then reveals it
     * immediately once freeform bounds arrive (with a 650ms safety timeout).
     */
    private static void syncFreeformReveal(final Activity activity) {
        try {
            Window w = activity.getWindow();
            if (w == null) return;
            final View decor = w.getDecorView();
            if (decor == null) return;
            Rect desk = getDesktopBounds(activity);
            boolean transientOversized = false;
            if (desk != null && decor.getAlpha() < 1f) {
                Rect maxB = getMaxDisplayBounds(activity);
                if (maxB != null && desk.bottom > maxB.height()) {
                    transientOversized = true;
                }
            }
            if (desk != null && !transientOversized) {
                Runnable pending = sRevealRunnables.remove(activity);
                if (pending != null) sHandler.removeCallbacks(pending);
                if (decor.getAlpha() < 1f) {
                    decor.setAlpha(1f);
                }
            } else if (!sRevealRunnables.containsKey(activity) && isLinuxVirtualActivity(activity)) {
                decor.setAlpha(0f);
                Runnable fallback = new Runnable() {
                    @Override
                    public void run() {
                        sRevealRunnables.remove(activity);
                        try {
                            if (decor.getAlpha() < 1f) decor.setAlpha(1f);
                        } catch (Throwable ignored) {}
                    }
                };
                sRevealRunnables.put(activity, fallback);
                sHandler.postDelayed(fallback, 650L);
            }
        } catch (Throwable ignored) {}
    }

    private static void adjustChromeForMultiWindow(Activity activity) {
        try {
            if (activity.getRequestedOrientation() != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
                activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            }
        } catch (Throwable ignored) {}

        try {
            int navCoverId = activity.getResources().getIdentifier("navigation_bar_cover", "id", activity.getPackageName());
            if (navCoverId != 0) {
                View navCover = activity.findViewById(navCoverId);
                if (navCover != null) {
                    navCover.setVisibility(View.GONE);
                }
            }
        } catch (Throwable ignored) {}
    }

    /**
     * When MslDragLayout intercepts a WPS title-bar drag inside a freeform workspace,
     * it shifts the child's leftMargin/topMargin rather than moving the Android task.
     * Forward that delta to muyu_mslgd (MOVE) and keep the surface pinned at (0, 0).
     */
    private static void forwardTitleDragToTask(Activity activity, View target) {
        if (getDesktopBounds(activity) == null) return;
        PcFrameDesktopState desktop = sDesktopStates.get(activity);
        if (desktop == null) return;
        try {
            ViewGroup.LayoutParams rawLp = target.getLayoutParams();
            if (!(rawLp instanceof ViewGroup.MarginLayoutParams)) return;
            ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) rawLp;
            int dx = lp.leftMargin;
            int dy = lp.topMargin;
            if (dx == 0 && dy == 0) return;

            lp.leftMargin = 0;
            lp.topMargin = 0;
            target.setLayoutParams(lp);

            long now = SystemClock.uptimeMillis();
            Long prev = sLastDragMoveMs.get(activity);
            if (prev == null || now - prev >= DRAG_MOVE_INTERVAL_MS || Math.abs(dx) >= 24 || Math.abs(dy) >= 24) {
                sLastDragMoveMs.put(activity, now);
                desktop.requestMoveBy(dx, dy);
            }
        } catch (Throwable ignored) {}
    }

    private static void clampDialogSurfaceIfNeeded(Activity activity, View container) {
        try {
            int ivId = activity.getResources().getIdentifier("iv_content", "id", activity.getPackageName());
            if (ivId == 0) return;
            View iv = activity.findViewById(ivId);
            if (iv == null) return;
            ViewGroup.LayoutParams rawLp = iv.getLayoutParams();
            if (!(rawLp instanceof FrameLayout.LayoutParams)) return;
            FrameLayout.LayoutParams lp = (FrameLayout.LayoutParams) rawLp;
            int cw = container.getWidth();
            int ch = container.getHeight();
            if (cw <= 0 || ch <= 0 || lp.width <= 0 || lp.height <= 0) return;

            int newLeft = lp.leftMargin;
            int newTop = lp.topMargin;
            if (lp.width < cw) {
                if (newLeft < 0) newLeft = 0;
                else if (newLeft + lp.width > cw) newLeft = Math.max(0, cw - lp.width);
            } else {
                newLeft = 0;
            }
            if (lp.height < ch) {
                if (newTop < 0) newTop = 0;
                else if (newTop + lp.height > ch) newTop = Math.max(0, ch - lp.height);
            } else {
                newTop = 0;
            }
            if (newLeft != lp.leftMargin || newTop != lp.topMargin) {
                lp.leftMargin = newLeft;
                lp.topMargin = newTop;
                iv.setLayoutParams(lp);
            }
        } catch (Throwable ignored) {}
    }

    static void scheduleResize(int rawW, int rawH) {
        int w = rawW & ~1;
        int h = rawH & ~1;
        sHandler.removeCallbacks(sFlushRunnable);
        if (w < 320 || h < 240 || (w == sLastSentW && h == sLastSentH)) return;

        sPendingW = w;
        sPendingH = h;
        long next = sLastWriteMs + RESIZE_INTERVAL_MS;
        if (SystemClock.uptimeMillis() >= next) {
            publishSize(w, h);
        } else {
            sHandler.postAtTime(sFlushRunnable, next);
        }
    }

    static void resetFreeformSurfaceMargins(Activity activity) {
        if (getDesktopBounds(activity) == null) return;
        try {
            // Zero LinuxVirtualActivity's cached internal surface offsets (b0, c0) so E0()
            // never re-applies stale X11 screen coordinates inside an independent freeform task.
            Class<?> cls = activity.getClass();
            while (cls != null && cls != Object.class) {
                if (WpsDesktopLaunch.WORKSPACE.equals(cls.getName())) {
                    try {
                        Field fb = cls.getDeclaredField("b0");
                        fb.setAccessible(true);
                        if (fb.getInt(activity) != 0) fb.setInt(activity, 0);
                        Field fc = cls.getDeclaredField("c0");
                        fc.setAccessible(true);
                        if (fc.getInt(activity) != 0) fc.setInt(activity, 0);
                    } catch (Throwable ignored) {}
                    break;
                }
                cls = cls.getSuperclass();
            }
            int ivId = activity.getResources().getIdentifier("iv_content", "id", activity.getPackageName());
            if (ivId != 0) {
                View iv = activity.findViewById(ivId);
                if (iv != null && iv.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
                    ViewGroup.MarginLayoutParams lp = (ViewGroup.MarginLayoutParams) iv.getLayoutParams();
                    if (lp.leftMargin != 0 || lp.topMargin != 0) {
                        lp.leftMargin = 0;
                        lp.topMargin = 0;
                        iv.setLayoutParams(lp);
                    }
                }
            }
            PcFrameDesktopState desktop = sDesktopStates.get(activity);
            syncFreeformDragLayout(activity, desktop != null ? desktop.getSurfaceInfo() : null);
        } catch (Throwable ignored) {}
    }

    private static void syncFreeformDragLayout(Activity activity, Object liveSurfaceInfo) {
        if (activity == null) return;
        try {
            if (!sDragFieldsResolved) {
                sDragFieldsResolved = true;
                Class<?> cls = activity.getClass();
                while (cls != null && cls != Object.class) {
                    try {
                        Field fw = cls.getDeclaredField("w");
                        if ("com.xiaomi.mslglibrary.views.MslDragLayout".equals(fw.getType().getName())) {
                            fw.setAccessible(true);
                            sFieldDragLayout = fw;
                            Class<?> dragCls = fw.getType();
                            Field fh = dragCls.getDeclaredField("h");
                            fh.setAccessible(true);
                            sFieldDragSurfaceInfo = fh;
                            Field fg = dragCls.getDeclaredField("g");
                            fg.setAccessible(true);
                            sFieldDragFullScreen = fg;
                            Field fk = dragCls.getDeclaredField("k");
                            fk.setAccessible(true);
                            sFieldDragActive = fk;
                            break;
                        }
                    } catch (NoSuchFieldException ignored) {}
                    cls = cls.getSuperclass();
                }
            }
            if (sFieldDragLayout == null) return;
            Object dragLayout = sFieldDragLayout.get(activity);
            if (dragLayout == null) return;

            int rl = 0;
            int rt = 0;
            if (liveSurfaceInfo != null) {
                if (sFieldRailLeft == null) {
                    Field fc = liveSurfaceInfo.getClass().getField("c");
                    fc.setAccessible(true);
                    sFieldRailLeft = fc;
                }
                if (sFieldRailTop == null) {
                    Field fd = liveSurfaceInfo.getClass().getField("d");
                    fd.setAccessible(true);
                    sFieldRailTop = fd;
                }
                rl = sFieldRailLeft.getInt(liveSurfaceInfo);
                rt = sFieldRailTop.getInt(liveSurfaceInfo);
                // Fix Xiaomi MslDragLayout.d() bug: it only updates this.h when (m, e, f)
                // change, leaving stale (c, d) railLeft/railTop after RAIL SNAP moves the
                // X11 window to (0, 0) at the same width/height.
                if (sFieldDragSurfaceInfo != null && sFieldDragSurfaceInfo.get(dragLayout) != liveSurfaceInfo) {
                    sFieldDragSurfaceInfo.set(dragLayout, liveSurfaceInfo);
                }
            }
            boolean snappedToOrigin = (rl == 0 && rt == 0);
            if (sFieldDragFullScreen != null) {
                sFieldDragFullScreen.setBoolean(dragLayout, snappedToOrigin);
            }
            if (sFieldDragActive != null) {
                sFieldDragActive.setBoolean(dragLayout, !snappedToOrigin);
            }
        } catch (Throwable ignored) {}
    }

    private static void scheduleWorkspaceResize(Activity activity, View host) {
        // In Android Desktop Mode (freeform), each window's PcFrameDesktopState manages its own
        // individual RAIL SNAP viewport; never pollute global sys.mslg.mw_size across windows.
        if (getDesktopBounds(activity) != null) {
            sEnteredDesktopMode = true;
            resetFreeformSurfaceMargins(activity);
            return;
        }
        if (sEnteredDesktopMode) {
            // Avoid global WORKAREA resize flicker during Home/Desktop transitions.
            return;
        }
        PcFrameDesktopState desktop = sDesktopStates.get(activity);
        if (desktop == null || !desktop.ownsViewport()) {
            scheduleResize(host.getWidth(), host.getHeight());
        }
    }

    private static void publishSize(int w, int h) {
        String size = w + "x" + h;
        try {
            sSysPropSet.invoke(null, "sys.mslg.mw_size", size);
            sLastSentW = w;
            sLastSentH = h;
            sLastWriteMs = SystemClock.uptimeMillis();
            Log.i(TAG, "Published multi-window size: " + size);
        } catch (ReflectiveOperationException | RuntimeException e) {
            Log.w(TAG, "Failed publishing multi-window size " + size, e);
        }
    }

    private static void attachToActivity(final Activity activity) {
        if (activity == null) return;
        final boolean isMain = isLinuxVirtualActivity(activity);
        final boolean isDlg = isWpsDialogActivity(activity);
        final boolean isWorkspace = isMain || isDlg;
        if (!isWorkspace) {
            try {
                activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            } catch (Throwable ignored) {}
            return;
        }

        adjustChromeForMultiWindow(activity);

        if (sListeners.containsKey(activity)) {
            PcFrameDesktopState existing = sDesktopStates.get(activity);
            if (existing != null) existing.start();
            View target = findTargetView(activity);
            if (target != null && target.getWidth() >= 320 && target.getHeight() >= 240) {
                scheduleWorkspaceResize(activity, target);
            }
            return;
        }

        final View target = findTargetView(activity);
        if (target == null) return;

        View.OnLayoutChangeListener listener = new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                       int oldLeft, int oldTop, int oldRight, int oldBottom) {
                adjustChromeForMultiWindow(activity);
                syncFreeformReveal(activity);
                PcFrameDesktopState desk = sDesktopStates.get(activity);
                if (desk != null) {
                    desk.start();
                    if ((right - left) != (oldRight - oldLeft) || (bottom - top) != (oldBottom - oldTop)) {
                        desk.onHostSizeChanged();
                    }
                }
                forwardTitleDragToTask(activity, v);
                scheduleWorkspaceResize(activity, v);
                if (isDlg && getDesktopBounds(activity) == null) {
                    clampDialogSurfaceIfNeeded(activity, v);
                }
            }
        };
        target.addOnLayoutChangeListener(listener);
        sListeners.put(activity, listener);
        PcFrameDesktopState desktop = PcFrameDesktopState.attach(activity, target, sHandler);
        if (desktop != null) {
            sDesktopStates.put(activity, desktop);
            desktop.start();
        }
        installTitleBarDragProxy(activity);
        if (isMain) startTaskDescriptionPoller(activity);
        syncFreeformReveal(activity);

        if (target.getWidth() >= 320 && target.getHeight() >= 240) {
            scheduleWorkspaceResize(activity, target);
        } else {
            target.post(new Runnable() {
                @Override
                public void run() {
                    if (target.getWidth() >= 320 && target.getHeight() >= 240) {
                        scheduleWorkspaceResize(activity, target);
                    }
                }
            });
        }
    }

    private static void installTitleBarDragProxy(final Activity activity) {
        if (sDragCallbacks.containsKey(activity)) return;
        try {
            final Window window = activity.getWindow();
            if (window == null) return;
            final Window.Callback orig = window.getCallback();
            if (orig == null) return;
            final float density = activity.getResources().getDisplayMetrics().density;
            final int touchSlop = Math.max(12, ViewConfiguration.get(activity).getScaledTouchSlop());

            InvocationHandler handler = new InvocationHandler() {
                private boolean tracking = false;
                private boolean dragging = false;
                private boolean downInTabStrip = false;
                private boolean tabTearCandidate = false;
                private boolean tabTearTriggered = false;
                private float downRawX = 0f;
                private float downRawY = 0f;
                private float downLocalX = 0f;
                private float downLocalY = 0f;
                private long lastFlushMs = 0L;

                private boolean isInDragZone(MotionEvent ev, int viewW, boolean modal) {
                    float x = ev.getX();
                    float y = ev.getY();
                    float topRim = 8f * density;
                    float barHeight = modal ? 46f * density : 34f * density;
                    if (y < 0f || y > barHeight) return false;
                    if (modal) {
                        return x >= 16f * density && x <= viewW - 72f * density;
                    }
                    float leftKeep = 60f * density;
                    float rightKeep = 155f * density;
                    if (x < leftKeep || x > viewW - rightKeep) return false;
                    // Intercept the top 8dp header rim or the empty right portion of the tab header
                    // to drag the window, while leaving file tabs free for click, reorder, & tear-off.
                    if (y <= topRim) return true;
                    return x >= viewW * 0.45f;
                }

                @Override
                public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                    String mName = method.getName();
                    if ("onWindowFocusChanged".equals(mName)
                            && args != null && args.length == 1 && args[0] instanceof Boolean) {
                        if (Boolean.TRUE.equals(args[0])) {
                            PcFrameDesktopState desktop = sDesktopStates.get(activity);
                            if (desktop != null && getDesktopBounds(activity) != null) {
                                desktop.ensureWindowActivated(true);
                                desktop.onHostSizeChanged();
                            }
                            scheduleTaskDescriptionSync(activity);
                        } else {
                            // Refresh background window docType shortly after losing focus (e.g. tab tear-off)
                            final Activity actRef = activity;
                            sHandler.postDelayed(new Runnable() {
                                @Override
                                public void run() {
                                    scheduleTaskDescriptionSync(actRef, true);
                                }
                            }, 450L);
                        }
                        return method.invoke(orig, args);
                    }
                    if ("dispatchTouchEvent".equals(mName)
                            && args != null && args.length == 1 && args[0] instanceof MotionEvent) {
                        MotionEvent ev = (MotionEvent) args[0];
                        int action = ev.getActionMasked();
                        // Avoid per-frame reflection/IPC on ACTION_MOVE for smooth 120Hz drag-and-drop.
                        Rect deskBounds = (action == MotionEvent.ACTION_DOWN)
                                ? getDesktopBounds(activity)
                                : getCachedDesktopBounds(activity);
                        PcFrameDesktopState desktop = sDesktopStates.get(activity);
                        if (deskBounds != null && desktop != null) {
                            if (action == MotionEvent.ACTION_UP && ev.getY() <= 96f * density) {
                                final Activity actRef = activity;
                                sHandler.postDelayed(new Runnable() {
                                    @Override
                                    public void run() {
                                        scheduleTaskDescriptionSync(actRef);
                                    }
                                }, 320L);
                            }
                            if (action == MotionEvent.ACTION_DOWN) {
                                // Always send RAIL ACTIVATE before SessionView dispatches pointer events
                                // so Weston raises this X11 window even if SC_RESTORE/SNAP lowered it.
                                boolean switched = desktop.ensureWindowActivated(true);
                                resetFreeformSurfaceMargins(activity);
                                if (switched) {
                                    // Give Weston/Xwayland ~30ms to finish raising the target X11 window
                                    // before SessionView sends the mouse-down packet, preventing lost first taps.
                                    SystemClock.sleep(30L);
                                }
                            }
                            if (action == MotionEvent.ACTION_DOWN && ev.getPointerCount() == 1) {
                                View decor = window.getDecorView();
                                int vw = decor != null ? decor.getWidth() : deskBounds.width();
                                boolean modal = desktop.isModalWindow();
                                if (isInDragZone(ev, vw, modal)) {
                                    tracking = true;
                                    dragging = false;
                                    downInTabStrip = !modal && ev.getY() > 8f * density;
                                    downRawX = ev.getRawX();
                                    downRawY = ev.getRawY();
                                    downLocalX = ev.getX();
                                    downLocalY = ev.getY();
                                    lastFlushMs = SystemClock.uptimeMillis();
                                    tabTearCandidate = downInTabStrip;
                                    tabTearTriggered = false;
                                } else {
                                    tracking = false;
                                    dragging = false;
                                    downInTabStrip = false;
                                    // Track left/center tab strip drags for straight-down tab tear-off.
                                    float ex = ev.getX();
                                    float ey = ev.getY();
                                    tabTearCandidate = !modal
                                            && ey >= 8f * density && ey <= 46f * density
                                            && ex >= 56f * density && ex <= vw - 155f * density;
                                    tabTearTriggered = false;
                                    if (tabTearCandidate) {
                                        downRawX = ev.getRawX();
                                        downRawY = ev.getRawY();
                                        downLocalX = ex;
                                        downLocalY = ey;
                                    }
                                }
                            } else if (tracking && action == MotionEvent.ACTION_MOVE) {
                                float rx = ev.getRawX();
                                float ry = ev.getRawY();
                                int totalDx = Math.round(rx - downRawX);
                                int totalDy = Math.round(ry - downRawY);
                                if (!dragging) {
                                    if (totalDx * totalDx + totalDy * totalDy >= touchSlop * touchSlop) {
                                        // If the user drags a tab steeply downward out of the tab strip,
                                        // yield to WPS so tab tear-off creates a new independent window.
                                        if (downInTabStrip && totalDy > 0 && totalDy > Math.abs(totalDx) * 1.35f) {
                                            tracking = false;
                                            downInTabStrip = false;
                                            return method.invoke(orig, args);
                                        }
                                        dragging = true;
                                        MotionEvent cancel = MotionEvent.obtain(ev);
                                        cancel.setAction(MotionEvent.ACTION_CANCEL);
                                        try {
                                            method.invoke(orig, cancel);
                                        } finally {
                                            cancel.recycle();
                                        }
                                        desktop.sendDragStart(totalDx, totalDy);
                                        lastFlushMs = SystemClock.uptimeMillis();
                                        return Boolean.TRUE;
                                    }
                                } else {
                                    long now = SystemClock.uptimeMillis();
                                    if (now - lastFlushMs >= 8L) {
                                        desktop.sendDragMove(totalDx, totalDy);
                                        lastFlushMs = now;
                                    }
                                    return Boolean.TRUE;
                                }
                            } else if (tabTearCandidate && !tracking && !tabTearTriggered
                                    && (action == MotionEvent.ACTION_MOVE || action == MotionEvent.ACTION_UP)) {
                                int totalDx = Math.round(ev.getRawX() - downRawX);
                                int totalDy = Math.round(ev.getRawY() - downRawY);
                                if (totalDy >= Math.round(92f * density)
                                        && totalDy > Math.abs(totalDx) * 1.15f
                                        && hasActiveTabDragPopup()
                                        && !isPointOverOtherWpsTabBar(activity, ev.getRawX(), ev.getRawY(), density)) {
                                    tabTearTriggered = true;
                                    tabTearCandidate = false;
                                    sLastTearOffMs = SystemClock.uptimeMillis();
                                    sLastTearOffParentBounds = new Rect(deskBounds);
                                    Log.i(TAG, "Triggering straight-down WPS tab tear-off (dy=" + totalDy + ")");
                                    float localY = Math.max(180f, ev.getY());
                                    MotionEvent m1 = MotionEvent.obtain(ev);
                                    m1.setAction(MotionEvent.ACTION_MOVE);
                                    m1.setLocation(-180f, localY);
                                    MotionEvent m2 = MotionEvent.obtain(ev);
                                    m2.setAction(MotionEvent.ACTION_MOVE);
                                    m2.setLocation(-210f, localY + 12f);
                                    try {
                                        method.invoke(orig, m1);
                                        method.invoke(orig, m2);
                                    } finally {
                                        m1.recycle();
                                        m2.recycle();
                                    }
                                }
                                if (action == MotionEvent.ACTION_UP) {
                                    boolean shouldCheckMerge = !tabTearTriggered
                                            && (totalDx * totalDx + totalDy * totalDy >= Math.round(44f * density) * Math.round(44f * density));
                                    tabTearCandidate = false;
                                    tabTearTriggered = false;
                                    if (shouldCheckMerge) {
                                        Activity targetAct = findOtherWpsTabBarTarget(activity, ev.getRawX(), ev.getRawY(), density);
                                        if (targetAct != null) {
                                            PcFrameDesktopState targetDesk = sDesktopStates.get(targetAct);
                                            Rect targetRect = getDesktopBounds(targetAct);
                                            if (targetDesk != null && targetRect != null && targetDesk.getActiveWindow() > 0) {
                                                int srcX = Math.max(90, Math.round(downLocalX));
                                                int srcY = Math.max(36, Math.min(58, Math.round(downLocalY)));
                                                int dstX = Math.max(140, Math.min(Math.max(200, targetRect.width() - 180),
                                                        Math.round(ev.getRawX() - targetRect.left)));
                                                int dstY = 46;
                                                // Cleanly release X11 button 1 at original tab position so WPS cancels
                                                // its in-progress drag without tearing off before XTest merge runs.
                                                MotionEvent release = MotionEvent.obtain(ev);
                                                release.setAction(MotionEvent.ACTION_UP);
                                                release.setLocation(downLocalX, downLocalY);
                                                try {
                                                    method.invoke(orig, release);
                                                } finally {
                                                    release.recycle();
                                                }
                                                desktop.suppressSnap(1600L);
                                                targetDesk.suppressSnap(1600L);
                                                desktop.sendMergeTab(srcX, srcY, targetAct.getTaskId(),
                                                        targetDesk.getActiveWindow(), dstX, dstY);
                                                final Activity tgtRef = targetAct;
                                                final Activity srcRef = activity;
                                                sHandler.postDelayed(new Runnable() {
                                                    @Override
                                                    public void run() {
                                                        scheduleTaskDescriptionSync(tgtRef, true);
                                                        scheduleTaskDescriptionSync(srcRef, true);
                                                    }
                                                }, 950L);
                                                return Boolean.TRUE;
                                            }
                                        }
                                    }
                                }
                            } else if (tracking && (action == MotionEvent.ACTION_UP
                                    || action == MotionEvent.ACTION_CANCEL
                                    || action == MotionEvent.ACTION_POINTER_DOWN)) {
                                boolean wasDragging = dragging;
                                tracking = false;
                                dragging = false;
                                tabTearCandidate = false;
                                tabTearTriggered = false;
                                if (wasDragging) {
                                    int totalDx = Math.round(ev.getRawX() - downRawX);
                                    int totalDy = Math.round(ev.getRawY() - downRawY);
                                    desktop.sendDragEnd(totalDx, totalDy);
                                    if (action == MotionEvent.ACTION_UP
                                            && totalDx * totalDx + totalDy * totalDy >= Math.round(44f * density) * Math.round(44f * density)) {
                                        Activity targetAct = findOtherWpsTabBarTarget(activity, ev.getRawX(), ev.getRawY(), density);
                                        if (targetAct != null) {
                                            PcFrameDesktopState targetDesk = sDesktopStates.get(targetAct);
                                            Rect targetRect = getDesktopBounds(targetAct);
                                            if (targetDesk != null && targetRect != null && targetDesk.getActiveWindow() > 0) {
                                                int srcX = Math.max(90, Math.round(downLocalX));
                                                int srcY = Math.max(36, Math.min(58, Math.round(downLocalY)));
                                                int dstX = Math.max(140, Math.min(Math.max(200, targetRect.width() - 180),
                                                        Math.round(ev.getRawX() - targetRect.left)));
                                                int dstY = 46;
                                                desktop.suppressSnap(1600L);
                                                targetDesk.suppressSnap(1600L);
                                                desktop.sendMergeTab(srcX, srcY, targetAct.getTaskId(),
                                                        targetDesk.getActiveWindow(), dstX, dstY);
                                                final Activity tgtRef = targetAct;
                                                final Activity srcRef = activity;
                                                sHandler.postDelayed(new Runnable() {
                                                    @Override
                                                    public void run() {
                                                        scheduleTaskDescriptionSync(tgtRef, true);
                                                        scheduleTaskDescriptionSync(srcRef, true);
                                                    }
                                                }, 950L);
                                            }
                                        }
                                    }
                                    return Boolean.TRUE;
                                }
                            }
                        } else if (dragging) {
                            tracking = false;
                            dragging = false;
                        }
                        if (deskBounds != null && desktop != null) {
                            Object sInfo = desktop.getSurfaceInfo();
                            syncFreeformDragLayout(activity, sInfo);
                            Field modalField = desktop.getModalField();
                            if (sInfo != null && modalField != null) {
                                boolean wasModal = false;
                                try {
                                    wasModal = modalField.getBoolean(sInfo);
                                    if (wasModal) {
                                        // Cache modal status in PcFrameDesktopState before masking from MslDragLayout
                                        desktop.isModalWindow();
                                        modalField.setBoolean(sInfo, false);
                                    }
                                    return method.invoke(orig, args);
                                } finally {
                                    if (wasModal) {
                                        try {
                                            modalField.setBoolean(sInfo, true);
                                        } catch (Throwable ignored) {}
                                    }
                                }
                            }
                        }
                    }
                    return method.invoke(orig, args);
                }
            };
            Window.Callback proxy = (Window.Callback) Proxy.newProxyInstance(
                    Window.Callback.class.getClassLoader(),
                    new Class<?>[]{Window.Callback.class},
                    handler);
            window.setCallback(proxy);
            sDragCallbacks.put(activity, Boolean.TRUE);
            Log.i(TAG, "Installed title-bar drag proxy on task " + activity.getTaskId());
        } catch (Throwable e) {
            Log.w(TAG, "installTitleBarDragProxy failed: " + e);
        }
    }

    private static final class LifecycleCallbacks implements Application.ActivityLifecycleCallbacks {
        @Override
        public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
            // IMPORTANT: Do NOT call findViewById() here! It runs inside super.onCreate()
            // before BaseActivity calls getWindow().requestFeature().
        }

        public void onActivityPostCreated(Activity activity, Bundle savedInstanceState) {
            attachToActivity(activity);
        }

        @Override
        public void onActivityStarted(Activity activity) {
            attachToActivity(activity);
            PcFrameDesktopState desktop = sDesktopStates.get(activity);
            if (desktop != null) desktop.start();
        }

        @Override
        public void onActivityResumed(Activity activity) {
            sLastResumedActivity = new WeakReference<>(activity);
            attachToActivity(activity);
            PcFrameDesktopState desktop = sDesktopStates.get(activity);
            if (desktop != null && getDesktopBounds(activity) != null) {
                sEnteredDesktopMode = true;
                desktop.ensureWindowActivated(true);
            }
        }

        @Override
        public void onActivityPaused(Activity activity) {}

        @Override
        public void onActivityStopped(Activity activity) {
            PcFrameDesktopState desktop = sDesktopStates.get(activity);
            if (desktop != null) {
                if (activity.isFinishing()) desktop.stop(true);
                else desktop.pause();
            }
        }

        @Override
        public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

        @Override
        public void onActivityDestroyed(Activity activity) {
            View target = findTargetView(activity);
            View.OnLayoutChangeListener listener = sListeners.remove(activity);
            if (target != null && listener != null) target.removeOnLayoutChangeListener(listener);
            PcFrameDesktopState desktop = sDesktopStates.remove(activity);
            if (desktop != null) desktop.stop(true);
            sLastDragMoveMs.remove(activity);
            sDragCallbacks.remove(activity);
            sCachedDesktopBounds.remove(activity);
            Runnable rev = sRevealRunnables.remove(activity);
            if (rev != null) sHandler.removeCallbacks(rev);
            if (isLinuxVirtualActivity(activity)) sHandler.removeCallbacks(sFlushRunnable);
        }
    }

    private static boolean hasActiveTabDragPopup() {
        try {
            Class<?> wmgCls = Class.forName("android.view.WindowManagerGlobal");
            Object wmg = wmgCls.getMethod("getInstance").invoke(null);
            Field viewsField = wmgCls.getDeclaredField("mViews");
            viewsField.setAccessible(true);
            @SuppressWarnings("unchecked")
            java.util.List<View> views = (java.util.List<View>) viewsField.get(wmg);
            if (views == null) return false;
            for (int i = 0; i < views.size(); i++) {
                View v = views.get(i);
                if (v == null || v.getVisibility() != View.VISIBLE) continue;
                String clsName = v.getClass().getName();
                int w = v.getWidth();
                int h = v.getHeight();
                if ((clsName.contains("PopupDecorView") || clsName.contains("PopupWindow"))
                        && w >= 120 && w <= 800 && h >= 30 && h <= 160) {
                    return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void startTaskDescriptionPoller(final Activity activity) {
        final View decor = activity.getWindow() != null ? activity.getWindow().getDecorView() : null;
        if (decor == null) return;
        Runnable r = new Runnable() {
            @Override
            public void run() {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                scheduleTaskDescriptionSync(activity);
                decor.postDelayed(this, 1000L);
            }
        };
        decor.postDelayed(r, 600L);
    }

    private static final java.util.WeakHashMap<Activity, Long> sLastBgPixelCopyMs = new java.util.WeakHashMap<>();

    private static Activity findOtherWpsTabBarTarget(Activity source, float rawX, float rawY, float density) {
        try {
            for (java.util.Map.Entry<Activity, PcFrameDesktopState> e : sDesktopStates.entrySet()) {
                Activity other = e.getKey();
                PcFrameDesktopState st = e.getValue();
                if (other == null || other == source || other.isFinishing() || other.isDestroyed()) continue;
                if (st != null && st.isModalWindow()) continue;
                Window w = other.getWindow();
                View decor = w != null ? w.getDecorView() : null;
                if (decor == null || decor.getWindowVisibility() != View.VISIBLE) continue;
                Rect r = getDesktopBounds(other);
                if (r == null) continue;
                if (rawX >= r.left - 24f * density && rawX <= r.right + 24f * density
                        && rawY >= r.top - 32f * density && rawY <= r.top + 76f * density) {
                    return other;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean isPointOverOtherWpsTabBar(Activity source, float rawX, float rawY, float density) {
        return findOtherWpsTabBarTarget(source, rawX, rawY, density) != null;
    }

    private static void scheduleTaskDescriptionSync(final Activity activity) {
        scheduleTaskDescriptionSync(activity, false);
    }

    private static void scheduleTaskDescriptionSync(final Activity activity, boolean forceBgRefresh) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        if (!isLinuxVirtualActivity(activity)) return;
        final boolean hasKey;
        synchronized (sLastTaskDescKey) {
            hasKey = sLastTaskDescKey.containsKey(activity);
        }
        boolean bgDue = false;
        if (!activity.hasWindowFocus() && hasKey) {
            Window w = activity.getWindow();
            View decor = w != null ? w.getDecorView() : null;
            if (decor != null && decor.getWindowVisibility() == View.VISIBLE) {
                long now = SystemClock.uptimeMillis();
                Long prev = sLastBgPixelCopyMs.get(activity);
                if (forceBgRefresh || prev == null || (now - prev) >= 3000L) {
                    sLastBgPixelCopyMs.put(activity, now);
                    bgDue = true;
                }
            }
        }
        if (activity.hasWindowFocus() || !hasKey || bgDue) {
            detectDocTypeFromSurface(activity);
        } else {
            // Re-broadcast cached docType periodically so Launcher stays synced after restarts
            final String cached;
            synchronized (sLastTaskDescKey) {
                cached = sLastTaskDescKey.get(activity);
            }
            if (cached != null) {
                int sep = cached.indexOf('|');
                if (sep > 0) {
                    maybeBroadcastDocType(activity, cached.substring(0, sep), cached.substring(sep + 1), false);
                }
            }
        }
    }

    private static SurfaceView findWpsSurfaceView(Activity activity) {
        try {
            if (!sSurfaceFieldResolved) {
                sSurfaceFieldResolved = true;
                Class<?> cls = activity.getClass();
                while (cls != null && cls != Object.class) {
                    try {
                        Field fu = cls.getDeclaredField("u");
                        if (SurfaceView.class.isAssignableFrom(fu.getType())) {
                            fu.setAccessible(true);
                            sFieldSurfaceView = fu;
                            break;
                        }
                    } catch (NoSuchFieldException ignored) {}
                    cls = cls.getSuperclass();
                }
            }
            if (sFieldSurfaceView != null) {
                Object v = sFieldSurfaceView.get(activity);
                if (v instanceof SurfaceView) return (SurfaceView) v;
            }
            Window w = activity.getWindow();
            if (w != null && w.getDecorView() != null) {
                return findFirstSurfaceView(w.getDecorView());
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static SurfaceView findFirstSurfaceView(View v) {
        if (v instanceof SurfaceView) return (SurfaceView) v;
        if (v instanceof ViewGroup) {
            ViewGroup vg = (ViewGroup) v;
            for (int i = 0; i < vg.getChildCount(); i++) {
                SurfaceView found = findFirstSurfaceView(vg.getChildAt(i));
                if (found != null) return found;
            }
        }
        return null;
    }

    private static void detectDocTypeFromSurface(final Activity activity) {
        PcFrameDesktopState desk = sDesktopStates.get(activity);
        if (desk != null && desk.isModalWindow()) {
            applyDetectedDocType(activity, WpsDocIcons.TYPE_HOME, "WPS Office");
            return;
        }
        final SurfaceView sv = findWpsSurfaceView(activity);
        if (sv == null) {
            fallbackTitleSync(activity);
            return;
        }
        SurfaceHolder holder = sv.getHolder();
        if (holder == null || holder.getSurface() == null || !holder.getSurface().isValid()) {
            fallbackTitleSync(activity);
            return;
        }
        final int sw = sv.getWidth();
        final int sh = sv.getHeight();
        if (sw < 300 || sh < 200) {
            return;
        }
        final int capW = Math.min(sw, 640);
        final int capH = Math.min(sh, 130);
        try {
            final Bitmap bmp = Bitmap.createBitmap(capW, capH, Bitmap.Config.ARGB_8888);
            final Rect srcRect = new Rect(0, 0, capW, capH);
            PixelCopy.request(sv, srcRect, bmp, new PixelCopy.OnPixelCopyFinishedListener() {
                @Override
                public void onPixelCopyFinished(int copyResult) {
                    try {
                        if (copyResult == PixelCopy.SUCCESS) {
                            String docType = classifyWpsHeaderBitmap(bmp);
                            applyDetectedDocType(activity, docType, WpsDocIcons.displayGroupName(docType));
                        } else {
                            fallbackTitleSync(activity);
                        }
                    } finally {
                        bmp.recycle();
                    }
                }
            }, sHandler);
        } catch (Throwable e) {
            fallbackTitleSync(activity);
        }
    }

    private static String classifyWpsHeaderBitmap(Bitmap bmp) {
        int w = bmp.getWidth();
        int h = bmp.getHeight();
        // Band A: Active ribbon tab text + underline (y = 64..102, x = 75..480).
        // Stops cleanly above the ribbon toolbar icons (y >= 106) so blue toolbar icons in
        // Spreadsheets/Presentation never pollute the document-type accent signal.
        int[] bandA = countAccentPixels(bmp, Math.min(75, w), Math.min(w, 480), Math.min(64, h), Math.min(102, h));
        String winA = pickAccentWinner(bandA, 4);
        if (winA != null) return winA;

        // Band B: Active tab icon strip (y = 14..46, x = 75..480, skipping red WPS Home logo at x < 75).
        int[] bandB = countAccentPixels(bmp, Math.min(75, w), Math.min(w, 480), Math.min(14, h), Math.min(46, h));
        String winB = pickAccentWinner(bandB, 4);
        if (winB != null) return winB;

        return WpsDocIcons.TYPE_HOME;
    }

    private static int[] countAccentPixels(Bitmap bmp, int x0, int x1, int y0, int y1) {
        // [0]=writer(blue), [1]=sheet(green), [2]=slide(orange), [3]=pdf(red)
        int[] counts = new int[4];
        for (int y = y0; y < y1; y += 2) {
            for (int x = x0; x < x1; x += 2) {
                int px = bmp.getPixel(x, y);
                int r = Color.red(px);
                int g = Color.green(px);
                int b = Color.blue(px);
                if (b >= 135 && b > r + 35 && b > g + 15) {
                    counts[0]++;
                } else if (g >= 95 && g > r + 25 && g > b + 12) {
                    counts[1]++;
                } else if (r >= 165 && g >= 55 && g <= 165 && b <= 95 && r > g + 30) {
                    counts[2]++;
                } else if (r >= 165 && g <= 65 && b <= 65 && r > g + 90) {
                    counts[3]++;
                }
            }
        }
        return counts;
    }

    private static String pickAccentWinner(int[] counts, int minPixels) {
        int bestIdx = -1;
        int bestVal = minPixels - 1;
        for (int i = 0; i < counts.length; i++) {
            if (counts[i] > bestVal) {
                bestVal = counts[i];
                bestIdx = i;
            }
        }
        if (bestIdx == 0) return WpsDocIcons.TYPE_WRITER;
        if (bestIdx == 1) return WpsDocIcons.TYPE_SHEET;
        if (bestIdx == 2) return WpsDocIcons.TYPE_SLIDE;
        if (bestIdx == 3) return WpsDocIcons.TYPE_PDF;
        return null;
    }

    private static void fallbackTitleSync(final Activity activity) {
        new Thread(new Runnable() {
            @Override
            public void run() {
                syncTaskDescriptionFromTitles(activity);
            }
        }, "MuyuWpsTitleSync").start();
    }

    private static void syncTaskDescriptionFromTitles(final Activity activity) {
        try {
            String raw = PcFrameDesktopState.queryWpsTitles();
            if (raw == null || raw.isEmpty()) return;
            String[] entries = raw.split("\\|");
            Rect b = getDesktopBounds(activity);
            int curW = b != null ? b.width() : 0;
            int curH = b != null ? b.height() : 0;
            boolean focused = activity.hasWindowFocus();

            String bestTitle = null;
            int bestScore = -1;
            for (String entry : entries) {
                String[] parts = entry.split(":", 4);
                if (parts.length < 4) continue;
                String[] wh = parts[1].split("x");
                if (wh.length != 2) continue;
                int w = Integer.parseInt(wh[0]);
                int h = Integer.parseInt(wh[1]);
                boolean isActive = "1".equals(parts[2]);
                String decoded = URLDecoder.decode(parts[3], "UTF-8");
                if (decoded == null || decoded.isEmpty()) continue;

                int score = 0;
                if (focused && isActive) score += 100;
                if (!focused && !isActive) score += 20;
                if (curW > 0 && curH > 0 && Math.abs(w - curW) <= 16 && Math.abs(h - curH) <= 16) {
                    score += 50;
                }
                if (score > bestScore) {
                    bestScore = score;
                    bestTitle = decoded;
                }
            }
            if (bestTitle == null) return;
            final String clean = WpsDocIcons.cleanTitle(bestTitle);
            final String docType = WpsDocIcons.classifyDocType(clean);
            applyDetectedDocType(activity, docType, clean);
        } catch (Throwable ignored) {}
    }

    private static void applyDetectedDocType(final Activity activity, final String docType, final String cleanTitle) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        final String key = docType + "|" + cleanTitle;
        boolean changed;
        synchronized (sLastTaskDescKey) {
            changed = !key.equals(sLastTaskDescKey.get(activity));
            if (changed) {
                sLastTaskDescKey.put(activity, key);
            }
        }
        maybeBroadcastDocType(activity, docType, cleanTitle, changed);
        if (!changed) return;

        final Bitmap icon = WpsDocIcons.createIconBitmap(docType, 128, 1);
        activity.runOnUiThread(new Runnable() {
            @Override
            public void run() {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                try {
                    activity.setTaskDescription(new ActivityManager.TaskDescription(cleanTitle, icon));
                    Log.i(TAG, "Updated TaskDescription for task " + activity.getTaskId()
                            + ": [" + docType + "] " + cleanTitle);
                } catch (Throwable ignored) {}
            }
        });
    }

    private static void maybeBroadcastDocType(Activity activity, String docType, String title, boolean force) {
        try {
            long now = SystemClock.uptimeMillis();
            synchronized (sLastBroadcastMs) {
                Long last = sLastBroadcastMs.get(activity);
                if (!force && last != null && (now - last) < 4000L) {
                    return;
                }
                sLastBroadcastMs.put(activity, now);
            }
            Intent intent = new Intent(WpsDocIcons.ACTION_DOC_TYPE_CHANGED);
            intent.setPackage("com.google.android.apps.nexuslauncher");
            intent.putExtra(WpsDocIcons.EXTRA_TASK_ID, activity.getTaskId());
            intent.putExtra(WpsDocIcons.EXTRA_DOC_TYPE, docType);
            intent.putExtra(WpsDocIcons.EXTRA_TITLE, title);
            activity.sendBroadcast(intent);
        } catch (Throwable ignored) {}
    }
}
