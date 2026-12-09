package com.muyu.wps;

import android.app.Activity;
import android.app.Application;
import android.content.pm.ActivityInfo;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;

import java.lang.reflect.Method;
import java.util.WeakHashMap;

/**
 * Lightweight Android 17 Multi-Window helper loaded inside com.xiaomi.wpslauncher
 * by MuyuWpsZygisk. Tracks real Activity/SessionView dimensions across Fullscreen,
 * Split-Screen, Desktop Windowing (Freeform), and Portrait/Landscape transitions,
 * and publishes them via sys.mslg.mw_size (intercepted by MuyuWpsZygisk -> muyu_mslgd
 * -> MSLgRdp -> Weston RAIL SPI_SETWORKAREA).
 */
public final class MuyuWpsMwHelper {
    private static final String TAG = "MuyuWpsMwHelper";
    private static final long DRAG_DEBOUNCE_MS = 55L;
    private static final long IDLE_INSTANT_MS = 220L;

    private static volatile boolean sInstalled = false;
    private static final Handler sHandler = new Handler(Looper.getMainLooper());
    private static final WeakHashMap<Activity, View.OnLayoutChangeListener> sListeners = new WeakHashMap<>();
    private static Method sSysPropSet = null;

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

            sInstalled = true;
            app.registerActivityLifecycleCallbacks(new LifecycleCallbacks());
            Log.i(TAG, "Installed Android 17 multi-window lifecycle bridge on " + app.getPackageName());
            return true;
        } catch (Throwable t) {
            Log.w(TAG, "install() deferred/failed: " + t);
            return false;
        }
    }

    private static boolean isLinuxVirtualActivity(Activity a) {
        return a != null && a.getClass().getName().endsWith(".LinuxVirtualActivity");
    }

    private static boolean isWpsDialogActivity(Activity a) {
        return a != null && a.getClass().getName().endsWith(".WPSDialogActivity");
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

    private static void scheduleResize(int rawW, int rawH, boolean force) {
        int w = rawW & ~1;
        int h = rawH & ~1;
        if (w < 320 || h < 240) return;
        if (!force && w == sLastSentW && h == sLastSentH) return;

        sPendingW = w;
        sPendingH = h;
        sHandler.removeCallbacks(sFlushRunnable);

        long now = SystemClock.uptimeMillis();
        if (force || sLastSentW == 0 || (now - sLastWriteMs) >= IDLE_INSTANT_MS) {
            publishSize(w, h);
        } else {
            sHandler.postDelayed(sFlushRunnable, DRAG_DEBOUNCE_MS);
        }
    }

    private static void publishSize(int w, int h) {
        sLastSentW = w;
        sLastSentH = h;
        sLastWriteMs = SystemClock.uptimeMillis();
        String val = w + "x" + h;
        try {
            if (sSysPropSet != null) {
                sSysPropSet.invoke(null, "sys.mslg.mw_size", val);
                Log.i(TAG, "Published multi-window size: " + val);
            }
        } catch (Throwable t) {
            Log.w(TAG, "Failed publishing sys.mslg.mw_size=" + val + ": " + t.getMessage());
        }
    }

    private static void attachToActivity(final Activity activity) {
        if (activity == null) return;
        final boolean isMain = isLinuxVirtualActivity(activity);
        final boolean isDlg = isWpsDialogActivity(activity);
        if (!isMain && !isDlg) {
            try {
                activity.setRequestedOrientation(ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED);
            } catch (Throwable ignored) {}
            return;
        }

        adjustChromeForMultiWindow(activity);

        if (sListeners.containsKey(activity)) {
            View target = findTargetView(activity);
            if (isMain && target != null && target.getWidth() >= 320 && target.getHeight() >= 240) {
                scheduleResize(target.getWidth(), target.getHeight(), false);
            }
            return;
        }

        final View target = findTargetView(activity);
        if (target == null) return;

        View.OnLayoutChangeListener listener = new View.OnLayoutChangeListener() {
            @Override
            public void onLayoutChange(View v, int left, int top, int right, int bottom,
                                       int oldLeft, int oldTop, int oldRight, int oldBottom) {
                int w = right - left;
                int h = bottom - top;
                if (w < 320 || h < 240) return;
                adjustChromeForMultiWindow(activity);
                if (isMain) {
                    scheduleResize(w, h, false);
                } else if (isDlg) {
                    clampDialogSurfaceIfNeeded(activity, v);
                }
            }
        };
        target.addOnLayoutChangeListener(listener);
        sListeners.put(activity, listener);

        if (isMain && target.getWidth() >= 320 && target.getHeight() >= 240) {
            scheduleResize(target.getWidth(), target.getHeight(), false);
        } else if (isMain) {
            target.post(new Runnable() {
                @Override
                public void run() {
                    if (target.getWidth() >= 320 && target.getHeight() >= 240) {
                        scheduleResize(target.getWidth(), target.getHeight(), false);
                    }
                }
            });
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
        }

        @Override
        public void onActivityResumed(Activity activity) {
            attachToActivity(activity);
        }

        @Override
        public void onActivityPaused(Activity activity) {}

        @Override
        public void onActivityStopped(Activity activity) {}

        @Override
        public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}

        @Override
        public void onActivityDestroyed(Activity activity) {
            sListeners.remove(activity);
        }
    }
}
