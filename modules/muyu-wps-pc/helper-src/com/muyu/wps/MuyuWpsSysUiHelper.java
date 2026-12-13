package com.muyu.wps;

import android.app.ActivityManager;
import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ComponentName;
import android.graphics.Rect;
import android.graphics.Region;
import android.view.View;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import android.os.Handler;
import android.os.SystemClock;
import android.view.Choreographer;
import android.os.Looper;
import android.util.Log;
import android.util.SparseArray;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.WeakHashMap;
import java.lang.reflect.Modifier;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lightweight SystemUI helper loaded inside com.android.systemui by MuyuWpsZygisk.
 * Suppresses Android's duplicate freeform caption bar ONLY for WPS PC workspace tasks
 * (com.xiaomi.wpslauncher) while keeping DefaultWindowDecoration and its edge-resize
 * listeners intact. Other Android apps keep their normal system header untouched.
 */
public final class MuyuWpsSysUiHelper {
    private static final String TAG = "MuyuWpsSysUi";
    private static final String WPS_PACKAGE = "com.xiaomi.wpslauncher";
    private static final String WPS_WELCOME = "com.xiaomi.wpslauncher.Welcome";
    private static final String WPS_WORKSPACE =
            "com.xiaomi.mslglibrary.presentation.LinuxVirtualActivity";
    private static final String WPS_DIALOG =
            "com.xiaomi.mslg.wpspad.multiwindow.WPSDialogActivity";
    private static final String DECOR_VM_CLASS =
            "com.android.wm.shell.windowdecor.DesktopModeWindowDecorViewModel";
    private static final int WINDOWING_MODE_FULLSCREEN = 1;
    private static final int WINDOWING_MODE_FREEFORM = 5;
    private static final long AUTO_MOVE_COOLDOWN_MS = 900L;
    private static volatile int sLastActivateDeskId = -1;
    private static volatile long sLastActivateDeskMs = 0L;
    private static final ConcurrentHashMap<Integer, Long> sLastAutoMoveMs = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, Object> sLastRemoveInsetsWct = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, Long> sLastReapplyMs = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<Integer, Object> sLastRemovedInsetsObj = new ConcurrentHashMap<>();
    private static volatile Method sCachedTxHide;
    private static volatile Method sCachedTxSetAlpha;
    private static volatile Method sCachedInsetsRemove;
    private static final ConcurrentHashMap<Integer, Long> sLastClampMs = new ConcurrentHashMap<>();
    private static final Set<Object> sNeuteredDecors = Collections.newSetFromMap(new WeakHashMap<>());
    private static volatile Object sUnsafeInstance;
    private static volatile Method sAllocateInstanceMethod;
    private static final int MAX_BFS_NODES = 15000;
    private static final int MAX_BFS_DEPTH = 14;

    private static final AtomicBoolean sStarted = new AtomicBoolean(false);
    private static final AtomicBoolean sHooked = new AtomicBoolean(false);

    private MuyuWpsSysUiHelper() {}

    public static boolean install() {
        if (!sStarted.compareAndSet(false, true)) {
            return true;
        }
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Method curAppMid = atCls.getDeclaredMethod("currentApplication");
            curAppMid.setAccessible(true);
            final Application app = (Application) curAppMid.invoke(null);
            if (app == null) {
                sStarted.set(false);
                return false;
            }
            Thread t = new Thread(() -> attachWithRetry(app), "muyu-wps-sysui");
            t.setDaemon(true);
            t.start();
            Log.i(TAG, "Scheduled SystemUI WPS caption policy on " + app.getPackageName());
            return true;
        } catch (Throwable e) {
            sStarted.set(false);
            Log.w(TAG, "install() failed: " + e);
            return false;
        }
    }

    private static void attachWithRetry(Application app) {
        for (int attempt = 0; attempt < 25 && !sHooked.get(); attempt++) {
            try {
                if (attempt > 0) {
                    Thread.sleep(attempt < 5 ? 1000L : 2000L);
                }
                Object decorVm = findDecorViewModel(app);
                if (decorVm != null && installDecorInterceptor(decorVm)) {
                    registerTaskbarActionReceiver(decorVm);
        sHooked.set(true);
                    Log.i(TAG, "Attached WPS single-header policy to DesktopModeWindowDecorViewModel");
                    return;
                }
            } catch (Throwable e) {
                Log.w(TAG, "Attach attempt " + attempt + " failed: " + e);
            }
        }
        if (!sHooked.get()) {
            Log.w(TAG, "DesktopModeWindowDecorViewModel not found after retries; keeping system caption");
        }
    }

    private static Object unwrapPossibleOptional(Object obj) {
        if (obj == null) return null;
        if (obj.getClass().getName().startsWith("java.util.Optional")) {
            try {
                Method isPresent = obj.getClass().getMethod("isPresent");
                if (Boolean.TRUE.equals(isPresent.invoke(obj))) {
                    return obj.getClass().getMethod("get").invoke(obj);
                }
                return null;
            } catch (Throwable ignored) {
                return null;
            }
        }
        return obj;
    }

    private static Object findDecorViewModelDirect(Application app) {
        try {
            Object init = null;
            Field initField = findField(app.getClass(), "mInitializer");
            if (initField != null) {
                initField.setAccessible(true);
                init = initField.get(app);
            }
            if (init == null) {
                try {
                    Class<?> factoryCls = Class.forName(
                            "com.android.systemui.SystemUIAppComponentFactoryBase");
                    Field staticInit = findField(factoryCls, "systemUIInitializer");
                    if (staticInit != null) {
                        staticInit.setAccessible(true);
                        init = staticInit.get(null);
                    }
                } catch (Throwable ignored) {}
            }
            if (init == null) {
                return null;
            }
            Object wm = null;
            Field wmField = findField(init.getClass(), "mWMComponent");
            if (wmField != null) {
                wmField.setAccessible(true);
                wm = wmField.get(init);
            }
            if (wm == null) {
                try {
                    Method getWm = init.getClass().getMethod("getWMComponent");
                    wm = getWm.invoke(init);
                } catch (Throwable ignored) {}
            }
            if (wm == null) {
                return null;
            }
            Field provField = findField(wm.getClass(), "provideWindowDecorViewModelProvider");
            if (provField != null) {
                provField.setAccessible(true);
                Object provider = provField.get(wm);
                if (provider != null) {
                    Field instField = findField(provider.getClass(), "instance");
                    if (instField != null) {
                        instField.setAccessible(true);
                        Object inst = unwrapPossibleOptional(instField.get(provider));
                        if (inst != null && DECOR_VM_CLASS.equals(inst.getClass().getName())) {
                            return inst;
                        }
                    }
                    try {
                        Method getMid = provider.getClass().getMethod("get");
                        Object val = unwrapPossibleOptional(getMid.invoke(provider));
                        if (val != null && DECOR_VM_CLASS.equals(val.getClass().getName())) {
                            return val;
                        }
                    } catch (Throwable ignored) {}
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "Direct WMComponent lookup failed: " + e);
        }
        return null;
    }

    private static Object findDecorViewModel(Application app) {
        Object direct = findDecorViewModelDirect(app);
        if (direct != null) {
            return direct;
        }
        Set<Object> visited = Collections.newSetFromMap(new IdentityHashMap<>());
        ArrayDeque<Object> queue = new ArrayDeque<>();
        ArrayDeque<Integer> depths = new ArrayDeque<>();
        Object root = app;
        try {
            Field initField = findField(app.getClass(), "mInitializer");
            if (initField != null) {
                initField.setAccessible(true);
                Object init = initField.get(app);
                if (init != null) {
                    Field wmField = findField(init.getClass(), "mWMComponent");
                    if (wmField != null) {
                        wmField.setAccessible(true);
                        Object wm = wmField.get(init);
                        if (wm != null) {
                            root = wm;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        visited.add(root);
        queue.add(root);
        depths.add(0);

        int inspected = 0;
        while (!queue.isEmpty() && inspected < MAX_BFS_NODES) {
            Object cur = queue.poll();
            int depth = depths.poll();
            if (cur == null) continue;
            inspected++;

            String clsName = cur.getClass().getName();
            if (DECOR_VM_CLASS.equals(clsName)) {
                return cur;
            }
            if (depth >= MAX_BFS_DEPTH) continue;

            if (cur instanceof Object[]) {
                for (Object elem : (Object[]) cur) {
                    enqueue(elem, depth + 1, visited, queue, depths);
                }
                continue;
            }
            if (cur instanceof Map<?, ?>) {
                for (Object val : ((Map<?, ?>) cur).values()) {
                    enqueue(val, depth + 1, visited, queue, depths);
                }
                continue;
            }
            if (cur instanceof Iterable<?>) {
                for (Object elem : (Iterable<?>) cur) {
                    enqueue(elem, depth + 1, visited, queue, depths);
                }
                continue;
            }
            if (cur instanceof SparseArray<?>) {
                SparseArray<?> sa = (SparseArray<?>) cur;
                int size = sa.size();
                for (int i = 0; i < size; i++) {
                    enqueue(sa.valueAt(i), depth + 1, visited, queue, depths);
                }
                continue;
            }

            Class<?> c = cur.getClass();
            while (c != null && c != Object.class) {
                String pkg = c.getName();
                if (!isRelevantClass(pkg)) break;
                for (Field f : c.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
                    try {
                        f.setAccessible(true);
                        Object val = f.get(cur);
                        enqueue(val, depth + 1, visited, queue, depths);
                    } catch (Throwable ignored) {}
                }
                c = c.getSuperclass();
            }
        }
        return null;
    }

    private static boolean isRelevantClass(String name) {
        return name.startsWith("com.android.systemui.")
                || name.startsWith("com.google.android.systemui.")
                || name.startsWith("com.android.wm.shell.")
                || name.startsWith("dagger.")
                || name.startsWith("javax.inject.")
                || name.startsWith("kotlin.");
    }

    private static void enqueue(Object obj, int depth, Set<Object> visited,
                                ArrayDeque<Object> queue, ArrayDeque<Integer> depths) {
        if (obj == null) return;
        if (obj instanceof String || obj instanceof Number || obj instanceof Boolean
                || obj instanceof Class<?> || obj instanceof Enum<?>) {
            return;
        }
        String name = obj.getClass().getName();
        boolean ok = isRelevantClass(name)
                || DECOR_VM_CLASS.equals(name)
                || obj instanceof Object[]
                || obj instanceof Map<?, ?>
                || obj instanceof Iterable<?>
                || obj instanceof SparseArray<?>
                || name.startsWith("java.util.Optional");
        if (!ok) return;
        if (name.startsWith("java.util.Optional")) {
            try {
                Method isPresent = obj.getClass().getMethod("isPresent");
                if (Boolean.TRUE.equals(isPresent.invoke(obj))) {
                    obj = obj.getClass().getMethod("get").invoke(obj);
                    if (obj == null) return;
                } else {
                    return;
                }
            } catch (Throwable ignored) {
                return;
            }
        }
        if (visited.add(obj)) {
            String cn = obj.getClass().getName();
            if (cn.startsWith("com.android.wm.shell.") || cn.contains("WMShell")
                    || cn.contains("DesktopMode") || cn.contains("WindowDecor")) {
                queue.addFirst(obj);
                depths.addFirst(depth);
            } else {
                queue.addLast(obj);
                depths.addLast(depth);
            }
        }
    }

    @SuppressWarnings("unchecked")
    private static boolean installDecorInterceptor(final Object decorVm) throws Exception {
        final Field mapField = findField(decorVm.getClass(), "mWindowDecorByTaskId");
        final Field organizerField = findField(decorVm.getClass(), "mTaskOrganizer");
        if (mapField == null || organizerField == null) {
            Log.w(TAG, "Missing mWindowDecorByTaskId or mTaskOrganizer on " + decorVm.getClass().getName());
            return false;
        }
        mapField.setAccessible(true);
        organizerField.setAccessible(true);
        final Object taskOrganizer = organizerField.get(decorVm);
        if (taskOrganizer == null) return false;

        Object dtc = null;
        Field dtcField = findField(decorVm.getClass(), "mDesktopTasksController");
        if (dtcField != null) {
            try {
                dtcField.setAccessible(true);
                dtc = dtcField.get(decorVm);
            } catch (Throwable ignored) {}
        }
        final Object desktopTasksController = dtc;

        final Handler shellHandler = findShellHandler(decorVm);
        final Runnable installTask = () -> {
            try {
                Object raw = mapField.get(decorVm);
                if (!(raw instanceof SparseArray) || raw instanceof WpsCaptionSparseArray) {
                    return;
                }
                SparseArray<Object> existing = (SparseArray<Object>) raw;
                WpsCaptionSparseArray wrapped = new WpsCaptionSparseArray(
                        taskOrganizer, desktopTasksController, shellHandler);
                for (int i = 0; i < existing.size(); i++) {
                    int taskId = existing.keyAt(i);
                    Object decor = existing.valueAt(i);
                    wrapped.putRaw(taskId, decor);
                    wrapped.handleWpsDecor(taskId, decor);
                }
                mapField.set(decorVm, wrapped);
                startSysUiDragBridge(wrapped, taskOrganizer,
                        shellHandler != null ? shellHandler : new Handler(Looper.getMainLooper()));
                Log.i(TAG, "Wrapped mWindowDecorByTaskId (" + existing.size()
                        + " existing tasks, desktopCtrl=" + (desktopTasksController != null) + ")");
            } catch (Throwable e) {
                Log.w(TAG, "Failed wrapping mWindowDecorByTaskId: " + e);
            }
        };

        if (shellHandler != null) {
            shellHandler.post(installTask);
        } else {
            new Handler(Looper.getMainLooper()).post(installTask);
        }
        return true;
    }

    private static Handler findShellHandler(Object decorVm) {
        for (String name : new String[]{"mMainHandler", "mainHandler", "mHandler", "handler"}) {
            Field f = findField(decorVm.getClass(), name);
            if (f != null) {
                try {
                    f.setAccessible(true);
                    Object v = f.get(decorVm);
                    if (v instanceof Handler) return (Handler) v;
                } catch (Throwable ignored) {}
            }
        }
        return new Handler(Looper.getMainLooper());
    }

    private static Field findField(Class<?> cls, String name) {
        Class<?> c = cls;
        while (c != null && c != Object.class) {
            try {
                return c.getDeclaredField(name);
            } catch (NoSuchFieldException ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    private static final class WpsCaptionSparseArray extends SparseArray<Object> {
        private final Object taskOrganizer;
        private final Object desktopTasksController;
        private final Handler fallbackHandler;

        WpsCaptionSparseArray(Object taskOrganizer, Object desktopTasksController, Handler fallbackHandler) {
            super();
            this.taskOrganizer = taskOrganizer;
            this.desktopTasksController = desktopTasksController;
            this.fallbackHandler = fallbackHandler;
        }

        void putRaw(int key, Object value) {
            super.put(key, value);
        }

        Object getRaw(int key) {
            return super.get(key);
        }

        Object valueAtRaw(int index) {
            return super.valueAt(index);
        }

        @Override
        public Object valueAt(int index) {
            Object value = super.valueAt(index);
            if (value != null) {
                handleWpsDecor(keyAt(index), value);
            }
            return value;
        }

        private void onTaskRemoved(int key) {
            sLastRemoveInsetsWct.remove(key);
            sLastReapplyMs.remove(key);
            sLastRemovedInsetsObj.remove(key);
            sLastAutoMoveMs.remove(key);
            sLastClampMs.remove(key);
            sBoundsAnimGen.remove(key);
            if (sDragTaskId == key) {
                sDragTaskId = -1;
                sDragLeash = null;
                sDragToken = null;
                sDragDefaultDecor = null;
                sDragStartBounds = null;
                sDragWorkArea = null;
            }
            // If closing a WPS popup caused a remaining WPS window to drop out of freeform,
            // sweep promptly to pull it straight back into Desktop Mode.
            fallbackHandler.postDelayed(guardRunnable, 80L);
            fallbackHandler.postDelayed(guardRunnable, 300L);
        }

        @Override
        public void delete(int key) {
            super.delete(key);
            onTaskRemoved(key);
        }

        @Override
        public void removeAt(int index) {
            int key = (index >= 0 && index < size()) ? keyAt(index) : -1;
            super.removeAt(index);
            if (key >= 0) {
                onTaskRemoved(key);
            }
        }


        @Override
        public void put(int key, Object value) {
            super.put(key, value);
            handleWpsDecor(key, value);
        }

        @Override
        public Object get(int key) {
            Object value = super.get(key);
            if (value != null) {
                handleWpsDecor(key, value);
            }
            return value;
        }

        @Override
        public Object get(int key, Object valueIfKeyNotFound) {
            Object value = super.get(key, valueIfKeyNotFound);
            if (value != null && value != valueIfKeyNotFound) {
                handleWpsDecor(key, value);
            }
            return value;
        }

        private boolean guardScheduled = false;

        private final Runnable guardRunnable = new Runnable() {
            @Override
            public void run() {
                guardScheduled = false;
                boolean hasWps = false;
                boolean hasFullscreenWps = false;
                try {
                    int n = size();
                    for (int i = 0; i < n; i++) {
                        final int taskId = keyAt(i);
                        Object wrapper = valueAtRaw(i);
                        if (wrapper == null) continue;
                        Object defaultDecor = unwrapDefaultDecoration(wrapper);
                        if (defaultDecor == null) continue;
                        ActivityManager.RunningTaskInfo info = getDecorTaskInfo(defaultDecor);
                        if (info == null) continue;
                        ComponentName comp = info.topActivity != null ? info.topActivity : info.baseActivity;
                        if (comp == null || !WPS_PACKAGE.equals(comp.getPackageName())) continue;
                        hasWps = true;
                        int mode = getTaskWindowingMode(info);
                        if (mode == WINDOWING_MODE_FULLSCREEN) {
                            hasFullscreenWps = true;
                            int parentId = getTaskParentId(info);
                            if (parentId > 0 && repairDeskRootTaskIfCorrupted(taskOrganizer, parentId)) {
                                // Repaired corrupted parent Desk root task back to FREEFORM.
                            } else {
                                maybeAutoMoveToDesktop(desktopTasksController, fallbackHandler, taskId, info, comp.getClassName());
                            }
                        } else if (mode == WINDOWING_MODE_FREEFORM) {
                            int parentId = getTaskParentId(info);
                            if (parentId <= 0) {
                                // Orphaned freeform task floating over Home after Desktop Mode exited
                                // (e.g., 2nd launch of WPS): pull it back into a real Desk immediately.
                                hasFullscreenWps = true;
                                maybeAutoMoveToDesktop(desktopTasksController, fallbackHandler, taskId, info, comp.getClassName());
                                continue;
                            }
                            sLastAutoMoveMs.remove(taskId);
                            clampOversizedFreeformTask(defaultDecor, taskOrganizer, taskId, info);
                            trimDragResizeTopRightCorner(defaultDecor);
                            if (hasActiveCaptionController(defaultDecor)) {
                                Handler h = getDecorHandler(defaultDecor);
                                if (h == null) h = fallbackHandler;
                                final Object decorRef = defaultDecor;
                                final Handler targetH = h; targetH.post(() -> suppressCaption(taskId, decorRef, taskOrganizer, targetH));
                            }
                        }
                    }
                } catch (Throwable ignored) {}
                if (hasWps) {
                    ensureDesktopModeActiveForVisibleWps(taskOrganizer, desktopTasksController, fallbackHandler);
                    ensureGuardScheduled(hasFullscreenWps ? 150L : 400L);
                }
            }
        };

        private void ensureGuardScheduled() {
            ensureGuardScheduled(200L);
        }

        private void ensureGuardScheduled(long delayMs) {
            if (guardScheduled) return;
            guardScheduled = true;
            fallbackHandler.postDelayed(guardRunnable, delayMs);
        }

        void handleWpsDecor(final int taskId, final Object wrapper) {
            if (wrapper == null) return;
            try {
                final Object defaultDecor = unwrapDefaultDecoration(wrapper);
                if (defaultDecor == null) return;
                ActivityManager.RunningTaskInfo info = getDecorTaskInfo(defaultDecor);
                if (info == null) return;

                ComponentName comp = info.topActivity != null ? info.topActivity : info.baseActivity;
                if (comp == null || !WPS_PACKAGE.equals(comp.getPackageName())) {
                    return;
                }
                ensureGuardScheduled();
                // Neuter CaptionVisibilityHelper on this WPS DefaultWindowDecoration BEFORE relayout()
                // runs, so DefaultWindowDecoration NEVER creates or flashes an Android header bar
                // during Notification Shade swipes, Start menu, or focus changes (0-frame prevention).
                neuterCaptionVisibilityHelper(taskId, defaultDecor);
                int mode = getTaskWindowingMode(info);
                if (mode == WINDOWING_MODE_FULLSCREEN) {
                    int parentId = getTaskParentId(info);
                    if (parentId > 0 && repairDeskRootTaskIfCorrupted(taskOrganizer, parentId)) {
                        // Repaired corrupted parent Desk root task back to FREEFORM.
                    } else {
                        maybeAutoMoveToDesktop(desktopTasksController, fallbackHandler, taskId, info, comp.getClassName());
                    }
                    return;
                }
                if (mode == WINDOWING_MODE_FREEFORM) {
                    int parentId = getTaskParentId(info);
                    if (parentId <= 0) {
                        maybeAutoMoveToDesktop(desktopTasksController, fallbackHandler, taskId, info, comp.getClassName());
                        return;
                    }
                    sLastAutoMoveMs.remove(taskId);
                    clampOversizedFreeformTask(defaultDecor, taskOrganizer, taskId, info);
                    Handler h = getDecorHandler(defaultDecor);
                    if (h == null) h = fallbackHandler;
                    final Handler targetHandler = h;
                    final Runnable postRelayoutCheck = () -> {
                        // Also catch immediate freeform -> fullscreen escapes right after relayout()
                        // updates defaultDecor.taskInfo (e.g., when closing a sibling popup).
                        ActivityManager.RunningTaskInfo latest = getDecorTaskInfo(defaultDecor);
                        if (latest != null && getTaskWindowingMode(latest) == WINDOWING_MODE_FULLSCREEN) {
                            ComponentName lc = latest.topActivity != null ? latest.topActivity : latest.baseActivity;
                            if (lc != null && WPS_PACKAGE.equals(lc.getPackageName())) {
                                maybeAutoMoveToDesktop(desktopTasksController, fallbackHandler, taskId, latest, lc.getClassName());
                                return;
                            }
                        }
                        suppressCaption(taskId, defaultDecor, taskOrganizer, targetHandler);
                    };
                    targetHandler.post(postRelayoutCheck);
                    if (hasActiveCaptionController(defaultDecor)) {
                        targetHandler.postDelayed(postRelayoutCheck, 32L);
                    }
                    scheduleRemoveInsetsReapply(taskId, taskOrganizer, targetHandler, 120L);
                }
            } catch (Throwable ignored) {}
        }
    }

    // Cached reflection handles to avoid hot-path class hierarchy scans in SystemUI
    private static volatile Class<?> sCachedWrapperCls;
    private static volatile Field sCachedDefaultDecorField;
    private static volatile Class<?> sCachedDecorCls;
    private static volatile Field sCachedHandlerField;
    private static volatile Field sCachedTaskInfoField;
    private static volatile Field sCachedCaptionCtrlField;
    private static volatile Method sCachedReleaseCaptionMethod;
    private static volatile Method sCachedGetWindowingModeMethod;
    private static volatile Class<?> sCachedOrgCls;
    private static volatile Method sCachedApplyTransactionMethod;
    private static volatile Class<?> sCachedWctCls;
    private static volatile Constructor<?> sCachedWctCtor;
    private static volatile Constructor<?> sCachedTxCtor;
    private static volatile Method sCachedTxApply;
    private static volatile Method sCachedTxClose;
    private static volatile Method sCachedMoveToDeskMethod;
    private static volatile Object sCachedTransitionSource;
    private static volatile Method sCachedGetRunningTasksMethod;
    private static volatile Method sCachedGetRunningTaskInfoMethod;
    private static volatile Method sCachedWctSetWindowingMode;
    private static volatile long sLastDeskRepairMs = 0L;

    private static boolean repairDeskRootTaskIfCorrupted(Object taskOrganizer, int deskId) {
        if (taskOrganizer == null || deskId <= 0) return false;
        try {
            Method getInfo = sCachedGetRunningTaskInfoMethod;
            if (getInfo == null) {
                getInfo = findMethod(taskOrganizer.getClass(), "getRunningTaskInfo", int.class);
                if (getInfo != null) {
                    getInfo.setAccessible(true);
                    sCachedGetRunningTaskInfoMethod = getInfo;
                }
            }
            if (getInfo == null) return false;
            Object raw = getInfo.invoke(taskOrganizer, deskId);
            if (!(raw instanceof ActivityManager.RunningTaskInfo)) return false;
            ActivityManager.RunningTaskInfo deskInfo = (ActivityManager.RunningTaskInfo) raw;
            int mode = getTaskWindowingMode(deskInfo);
            Rect[] bm = getTaskBoundsAndMax(deskInfo);
            boolean badBounds = bm != null && !bm[0].isEmpty() && !bm[1].isEmpty()
                    && (bm[0].width() < bm[1].width() - 8 || bm[0].height() < bm[1].height() - 8);
            if (mode == WINDOWING_MODE_FREEFORM && !badBounds) return false;

            long now = android.os.SystemClock.uptimeMillis();
            if (now - sLastDeskRepairMs < 800L) return true;
            sLastDeskRepairMs = now;

            Object token = getTaskToken(deskInfo);
            if (token == null) return false;
            ensureDragReflectionCached(taskOrganizer);
            Method setMode = sCachedWctSetWindowingMode;
            if (setMode == null) {
                setMode = sCachedWctCtor.getDeclaringClass().getMethod(
                        "setWindowingMode", token.getClass().getSuperclass() != null
                                && token.getClass().getSuperclass().getName().equals("android.window.WindowContainerToken")
                                ? token.getClass().getSuperclass()
                                : Class.forName("android.window.WindowContainerToken"),
                        int.class);
                setMode.setAccessible(true);
                sCachedWctSetWindowingMode = setMode;
            }
            Object wct = sCachedWctCtor.newInstance();
            setMode.invoke(wct, token, WINDOWING_MODE_FREEFORM);
            sCachedWctSetBounds.invoke(wct, token, new Rect());
            sCachedApplyTransactionMethod.invoke(taskOrganizer, wct);
            Log.i(TAG, "Repaired corrupted Desk root task " + deskId
                    + " (was mode=" + mode + ", bounds=" + (bm != null ? bm[0] : "null")
                    + ") back to FREEFORM full display");
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "repairDeskRootTaskIfCorrupted failed for desk " + deskId + ": " + e);
            return false;
        }
    }
    private static volatile Method sCachedActivateDeskMethod;
    private static volatile Object sCachedEnterReason;
    private static volatile long sLastDeskReactivateMs = 0L;

    private static void ensureDecorFieldsCached(Class<?> decorCls) {
        if (sCachedDecorCls == decorCls) return;
        Field hf = findField(decorCls, "handler");
        if (hf != null) hf.setAccessible(true);
        Field tf = findField(decorCls, "taskInfo");
        if (tf != null) tf.setAccessible(true);
        Field cf = findField(decorCls, "captionController");
        if (cf != null) cf.setAccessible(true);
        sCachedHandlerField = hf;
        sCachedTaskInfoField = tf;
        sCachedCaptionCtrlField = cf;
        sCachedReleaseCaptionMethod = null;
        sCachedDecorCls = decorCls;
    }

    private static boolean hasActiveCaptionController(Object defaultDecor) {
        try {
            ensureDecorFieldsCached(defaultDecor.getClass());
            Field cf = sCachedCaptionCtrlField;
            return cf != null && cf.get(defaultDecor) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Object unwrapDefaultDecoration(Object wrapper) {
        Class<?> cls = wrapper.getClass();
        if (cls.getName().endsWith(".DefaultWindowDecoration")) {
            return wrapper;
        }
        if (sCachedWrapperCls != cls) {
            Field f = findField(cls, "defaultWindowDecor");
            if (f != null) f.setAccessible(true);
            sCachedDefaultDecorField = f;
            sCachedWrapperCls = cls;
        }
        Field f = sCachedDefaultDecorField;
        if (f != null) {
            try {
                return f.get(wrapper);
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static Handler getDecorHandler(Object defaultDecor) {
        ensureDecorFieldsCached(defaultDecor.getClass());
        Field f = sCachedHandlerField;
        if (f != null) {
            try {
                Object h = f.get(defaultDecor);
                if (h instanceof Handler) return (Handler) h;
            } catch (Throwable ignored) {}
        }
        return null;
    }

    private static ActivityManager.RunningTaskInfo getDecorTaskInfo(Object defaultDecor) {
        try {
            ensureDecorFieldsCached(defaultDecor.getClass());
            Field taskInfoField = sCachedTaskInfoField;
            if (taskInfoField == null) return null;
            Object raw = taskInfoField.get(defaultDecor);
            return (raw instanceof ActivityManager.RunningTaskInfo)
                    ? (ActivityManager.RunningTaskInfo) raw : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int getTaskWindowingMode(ActivityManager.RunningTaskInfo info) {
        try {
            Method getWindowingMode = sCachedGetWindowingModeMethod;
            if (getWindowingMode == null) {
                getWindowingMode = info.getClass().getMethod("getWindowingMode");
                sCachedGetWindowingModeMethod = getWindowingMode;
            }
            return (Integer) getWindowingMode.invoke(info);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static boolean isWpsFreeformDecoration(Object defaultDecor) {
        ActivityManager.RunningTaskInfo info = getDecorTaskInfo(defaultDecor);
        if (info == null) return false;
        ComponentName comp = info.topActivity != null ? info.topActivity : info.baseActivity;
        if (comp == null || !WPS_PACKAGE.equals(comp.getPackageName())) return false;
        return getTaskWindowingMode(info) == WINDOWING_MODE_FREEFORM;
    }

    private static boolean moveTaskToDesktop(Object dtc, int taskId, String clsName) {
        return moveTaskToDesktop(dtc, taskId, null, clsName);
    }

    private static boolean moveTaskToDesktop(Object dtc, int taskId,
                                             ActivityManager.RunningTaskInfo info, String clsName) {
        try {
            ensureTxHandlesCached();
            Method moveMid = sCachedMoveToDeskMethod;
            if (moveMid == null) {
                for (Method m : dtc.getClass().getDeclaredMethods()) {
                    if ("moveTaskToDefaultDeskAndActivate".equals(m.getName())
                            && m.getParameterTypes().length == 6) {
                        m.setAccessible(true);
                        moveMid = m;
                        sCachedMoveToDeskMethod = m;
                        break;
                    }
                }
            }
            if (moveMid == null) {
                Log.w(TAG, "moveTaskToDefaultDeskAndActivate not found on " + dtc.getClass().getName());
                return false;
            }
            Object source = sCachedTransitionSource;
            if (source == null) {
                Class<?> srcCls = moveMid.getParameterTypes()[2];
                for (String enumName : new String[]{"APP_HANDLE_MENU_BUTTON", "UNKNOWN"}) {
                    try {
                        Field f = srcCls.getField(enumName);
                        source = f.get(null);
                        if (source != null) break;
                    } catch (Throwable ignored) {}
                }
                sCachedTransitionSource = source;
            }
            if (sCachedWctSetBounds == null && sCachedWctCls != null) {
                try {
                    Class<?> tokenCls = Class.forName("android.window.WindowContainerToken");
                    Method sb = sCachedWctCls.getMethod("setBounds", tokenCls, Rect.class);
                    sb.setAccessible(true);
                    sCachedWctSetBounds = sb;
                } catch (Throwable ignored) {}
            }
            Object wct = sCachedWctCtor.newInstance();
            if (info != null && sCachedWctSetBounds != null) {
                try {
                    Rect[] bm = getTaskBoundsAndMax(info);
                    Rect maxB = (bm != null && bm.length > 1) ? bm[1] : null;
                    Object token = getTaskToken(info);
                    if (maxB != null && maxB.width() >= 800 && maxB.height() >= 600 && token != null) {
                        int statusH = 60;
                        int navH = 121;
                        int workW = maxB.width();
                        int workH = Math.max(400, maxB.height() - statusH - navH);
                        int w = ((int) (workW * 0.72f)) & ~1;
                        int h = ((int) (workH * 0.72f)) & ~1;
                        int left = (workW - w) / 2;
                        int top = statusH + Math.max(0, (workH - h) / 2);
                        Rect initBounds = new Rect(left, top, left + w, top + h);
                        sCachedWctSetBounds.invoke(wct, token, initBounds);
                        Log.i(TAG, "Pre-setting 72% freeform bounds " + initBounds + " in moveTaskToDesktop for task " + taskId);
                    }
                } catch (Throwable ignored) {}
            }
            Object res = moveMid.invoke(dtc, taskId, wct, source, null, null, null);
            Log.i(TAG, "Auto-moved WPS task " + taskId + " (" + clsName + ") into Desktop freeform -> " + res);
            return Boolean.TRUE.equals(res);
        } catch (Throwable e) {
            Log.w(TAG, "moveTaskToDesktop failed for task " + taskId + ": " + e);
        }
            return false;
    }
    private static boolean isTaskVisible(ActivityManager.RunningTaskInfo info) {
        if (info == null) return false;
        try {
            Field f = findField(info.getClass(), "isVisible");
            if (f != null) {
                f.setAccessible(true);
                return Boolean.TRUE.equals(f.get(info));
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static volatile Field sCachedTaskIdField;

    private static int getTaskId(ActivityManager.RunningTaskInfo info) {
        if (info == null) return -1;
        try {
            Field f = sCachedTaskIdField;
            if (f == null) {
                f = findField(info.getClass(), "taskId");
                if (f != null) {
                    f.setAccessible(true);
                    sCachedTaskIdField = f;
                }
            }
            if (f != null) {
                int tid = f.getInt(info);
                if (tid > 0) return tid;
            }
        } catch (Throwable ignored) {}
        return info.id;
    }

    private static int getTaskParentId(ActivityManager.RunningTaskInfo info) {
        if (info == null) return -1;
        try {
            Field f = findField(info.getClass(), "parentTaskId");
            if (f != null) {
                f.setAccessible(true);
                return f.getInt(info);
            }
        } catch (Throwable ignored) {}
        return -1;
    }

    private static void ensureDesktopModeActiveForVisibleWps(Object taskOrganizer,
                                                             Object desktopTasksController,
                                                             Handler fallbackHandler) {
        if (taskOrganizer == null || desktopTasksController == null) return;
        try {
            Method getTasks = sCachedGetRunningTasksMethod;
            if (getTasks == null) {
                getTasks = findMethod(taskOrganizer.getClass(), "getRunningTasks", int.class);
                if (getTasks != null) {
                    getTasks.setAccessible(true);
                    sCachedGetRunningTasksMethod = getTasks;
                }
            }
            if (getTasks == null) return;
            Object raw = getTasks.invoke(taskOrganizer, 0);
            if (!(raw instanceof java.util.List<?>)) return;
            java.util.List<?> tasks = (java.util.List<?>) raw;

            java.util.HashSet<Integer> containerTaskIds = new java.util.HashSet<>();
            java.util.HashSet<Integer> minimizedDeskIds = new java.util.HashSet<>();
            for (Object item : tasks) {
                if (!(item instanceof ActivityManager.RunningTaskInfo)) continue;
                ActivityManager.RunningTaskInfo ti = (ActivityManager.RunningTaskInfo) item;
                int pid = getTaskParentId(ti);
                if (pid > 0) containerTaskIds.add(pid);
                String ts = ti.toString();
                if (ts != null && ts.contains("MinimizedDesk")) {
                    minimizedDeskIds.add(getTaskId(ti));
                }
            }

            int visibleWpsFreeformId = -1;
            int visibleWpsDeskId = -1;
            String visibleWpsCls = null;
            ActivityManager.RunningTaskInfo visibleWpsInfo = null;
            int visibleWpsFullscreenId = -1;
            String visibleWpsFullscreenCls = null;
            ActivityManager.RunningTaskInfo visibleWpsFullscreenInfo = null;
            boolean desktopWallpaperVisible = false;
            boolean homeVisible = false;

            for (Object item : tasks) {
                if (!(item instanceof ActivityManager.RunningTaskInfo)) continue;
                ActivityManager.RunningTaskInfo ti = (ActivityManager.RunningTaskInfo) item;
                if (!isTaskVisible(ti)) continue;
                int tid = getTaskId(ti);
                if (containerTaskIds.contains(tid)) continue; // Never treat Desk/SplitRoot container as leaf WPS task
                ComponentName c = ti.topActivity != null ? ti.topActivity : ti.baseActivity;
                if (c == null) continue;
                String pkg = c.getPackageName();
                String cls = c.getClassName();
                if ("com.android.wm.shell.desktopmode.DesktopWallpaperActivity".equals(cls)) {
                    desktopWallpaperVisible = true;
                } else if (cls != null && (cls.contains("Launcher") || cls.contains("HomeActivity"))) {
                    homeVisible = true;
                } else if (WPS_PACKAGE.equals(pkg)
                        && (WPS_WORKSPACE.equals(cls) || WPS_DIALOG.equals(cls))) {
                    int mode = getTaskWindowingMode(ti);
                    int pDesk = getTaskParentId(ti);
                    if (mode == WINDOWING_MODE_FREEFORM) {
                        // getRunningTasks is bottom-to-top; keep overwriting so we activate the
                        // TOP-MOST WPS task (preserving any open Sign-In / Proxy modal on top).
                        // Match both parented (pDesk > 0) and orphaned (pDesk <= 0) freeform tasks.
                        visibleWpsFreeformId = tid;
                        visibleWpsDeskId = minimizedDeskIds.contains(pDesk) ? -1 : pDesk;
                        visibleWpsCls = cls;
                        visibleWpsInfo = ti;
                    } else if (mode == WINDOWING_MODE_FULLSCREEN) {
                        visibleWpsFullscreenId = tid;
                        visibleWpsFullscreenCls = cls;
                        visibleWpsFullscreenInfo = ti;
                    }
                }
            }

            if (visibleWpsFullscreenId > 0 && visibleWpsFullscreenInfo != null) {
                maybeAutoMoveToDesktop(desktopTasksController, fallbackHandler,
                        visibleWpsFullscreenId, visibleWpsFullscreenInfo, visibleWpsFullscreenCls);
                return;
            }

            boolean needsDesktopRecovery = visibleWpsFreeformId > 0
                    && (!desktopWallpaperVisible || visibleWpsDeskId <= 0);
            if (needsDesktopRecovery) {
                long now = android.os.SystemClock.uptimeMillis();
                if (now - sLastDeskReactivateMs < 900L) return;
                sLastDeskReactivateMs = now;
                final int wpsId = visibleWpsFreeformId;
                final int deskId = visibleWpsDeskId;
                final String wpsCls = visibleWpsCls;
                final ActivityManager.RunningTaskInfo wpsInfo = visibleWpsInfo;
                // If activateDesk was already attempted for this deskId within 6s and Desktop
                // Mode is STILL inactive (e.g., deskId is actually a MinimizedDesk container),
                // bypass activateDesk and call moveTaskToDesktop directly.
                final boolean skipActivate = deskId <= 0
                        || (deskId == sLastActivateDeskId && now - sLastActivateDeskMs < 6000L);
                Log.i(TAG, "Desktop Mode inactive or task orphaned for visible WPS task " + wpsId
                        + " (deskId=" + deskId + ", wallpaperVis=" + desktopWallpaperVisible
                        + ", homeVis=" + homeVisible + ", skipActivate=" + skipActivate + "); recovering Desk");
                fallbackHandler.postAtFrontOfQueue(() -> {
                    boolean ok = false;
                    if (!skipActivate) {
                        sLastActivateDeskId = deskId;
                        sLastActivateDeskMs = android.os.SystemClock.uptimeMillis();
                        ok = activateDesk(desktopTasksController, deskId, wpsId);
                    }
                    if (!ok) {
                        moveTaskToDesktop(desktopTasksController, wpsId, wpsInfo, wpsCls);
                    }
                });
            } else if (desktopWallpaperVisible) {
                sLastActivateDeskId = -1;
            }
        } catch (Throwable e) {
            Log.w(TAG, "ensureDesktopModeActiveForVisibleWps failed: " + e);
        }
    }

    private static boolean activateDesk(Object dtc, int deskId, int wpsTaskId) {
        try {
            Method m = sCachedActivateDeskMethod;
            if (m == null) {
                for (Method cand : dtc.getClass().getDeclaredMethods()) {
                    if ("activateDesk".equals(cand.getName()) && cand.getParameterTypes().length == 5) {
                        cand.setAccessible(true);
                        m = cand;
                        sCachedActivateDeskMethod = cand;
                        break;
                    }
                }
            }
            if (m == null) return false;
            Object reason = sCachedEnterReason;
            if (reason == null) {
                Class<?> reasonCls = m.getParameterTypes()[4];
                Object[] constants = reasonCls.getEnumConstants();
                if (constants != null && constants.length > 0) {
                    reason = constants[0];
                    for (Object c : constants) {
                        String n = c.toString();
                        if ("APP_FREEFORM_INTENT".equals(n) || "UNKNOWN_ENTER".equals(n) || "UNKNOWN".equals(n)) {
                            reason = c;
                            break;
                        }
                    }
                    sCachedEnterReason = reason;
                }
            }
            m.invoke(dtc, deskId, 0, null, Integer.valueOf(wpsTaskId), reason);
            Log.i(TAG, "Reactivated Desktop desk " + deskId + " for WPS task " + wpsTaskId);
            return true;
        } catch (Throwable e) {
            Log.w(TAG, "activateDesk failed for desk " + deskId + ": " + e);
            return false;
        }
    }

    private static void ensureTxHandlesCached() throws Exception {
        if (sCachedWctCtor != null && sCachedTxCtor != null) return;
        Class<?> wctCls = Class.forName("android.window.WindowContainerTransaction");
        Constructor<?> wctCtor = wctCls.getDeclaredConstructor();
        wctCtor.setAccessible(true);
        Class<?> txCls = Class.forName("android.view.SurfaceControl$Transaction");
        Constructor<?> txCtor = txCls.getDeclaredConstructor();
        txCtor.setAccessible(true);
        sCachedWctCls = wctCls;
        sCachedWctCtor = wctCtor;
        sCachedTxCtor = txCtor;
        sCachedTxApply = txCls.getMethod("apply");
        sCachedTxClose = txCls.getMethod("close");
    }

    private static Object allocateInstance(Class<?> cls) throws Exception {
        if (sUnsafeInstance == null || sAllocateInstanceMethod == null) {
            Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
            Field f = unsafeCls.getDeclaredField("theUnsafe");
            f.setAccessible(true);
            sUnsafeInstance = f.get(null);
            sAllocateInstanceMethod = unsafeCls.getMethod("allocateInstance", Class.class);
        }
        return sAllocateInstanceMethod.invoke(sUnsafeInstance, cls);
    }

    private static void copyAllInstanceFields(Object srcObj, Object dstObj) {
        Class<?> c = srcObj.getClass();
        while (c != null && c != Object.class) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                try {
                    f.setAccessible(true);
                    f.set(dstObj, f.get(srcObj));
                } catch (Throwable ignored) {}
            }
            c = c.getSuperclass();
        }
    }

    /**
     * Replaces captionVisibilityHelper on this WPS-only DefaultWindowDecoration with a per-task
     * clone whose DesktopState returns false and LockTaskChangeListener reports locked=true.
     * CaptionVisibilityHelper.shouldCreateCaption() then always returns false for this WPS task,
     * preventing AppHeaderController creation/flashing at the source without affecting other apps.
     */
    private static void neuterCaptionVisibilityHelper(int taskId, Object defaultDecor) {
        if (defaultDecor == null) return;
        synchronized (sNeuteredDecors) {
            if (sNeuteredDecors.contains(defaultDecor)) return;
        }
        try {
            Field cvhField = findField(defaultDecor.getClass(), "captionVisibilityHelper");
            if (cvhField == null) return;
            cvhField.setAccessible(true);
            Object origHelper = cvhField.get(defaultDecor);
            if (origHelper == null) return;

            Object clonedHelper = allocateInstance(origHelper.getClass());
            copyAllInstanceFields(origHelper, clonedHelper);

            boolean patchedAny = false;
            Field dsField = findField(origHelper.getClass(), "desktopState");
            if (dsField != null) {
                dsField.setAccessible(true);
                Class<?> dsType = dsField.getType();
                if (dsType.isInterface()) {
                    Object falseDesktopState = Proxy.newProxyInstance(
                            dsType.getClassLoader(),
                            new Class<?>[]{dsType},
                            (proxy, method, args) -> {
                                Class<?> rt = method.getReturnType();
                                if (rt == boolean.class || rt == Boolean.class) return Boolean.FALSE;
                                if (rt == int.class || rt == Integer.class) return 0;
                                if (rt == long.class || rt == Long.class) return 0L;
                                if (rt == float.class || rt == Float.class) return 0f;
                                if (rt == double.class || rt == Double.class) return 0d;
                                if ("toString".equals(method.getName())) return "MuyuWpsDisabledDesktopState";
                                if ("hashCode".equals(method.getName())) return System.identityHashCode(proxy);
                                if ("equals".equals(method.getName())) return args != null && args.length == 1 && args[0] == proxy;
                                return null;
                            });
                    dsField.set(clonedHelper, falseDesktopState);
                    patchedAny = true;
                }
            }

            Field ltField = findField(origHelper.getClass(), "lockTaskChangeListener");
            if (ltField != null) {
                ltField.setAccessible(true);
                Object origLt = ltField.get(origHelper);
                if (origLt != null) {
                    Object clonedLt = allocateInstance(origLt.getClass());
                    copyAllInstanceFields(origLt, clonedLt);
                    Field modeField = findField(origLt.getClass(), "lockTaskMode");
                    if (modeField != null) {
                        modeField.setAccessible(true);
                        modeField.setInt(clonedLt, 1); // LOCK_TASK_MODE_LOCKED
                        ltField.set(clonedHelper, clonedLt);
                        patchedAny = true;
                    }
                }
            }

            // Also neuter defaultDecor.lockTaskChangeListener directly so DefaultWindowDecoration
            // .getRelayoutParams() sees isTaskLocked() == true and NEVER creates AppHeaderController
            // or 104px captionBar insets on drag-end, focus change, or relayout.
            Field decorLtField = findField(defaultDecor.getClass(), "lockTaskChangeListener");
            if (decorLtField != null) {
                decorLtField.setAccessible(true);
                Object origDecorLt = decorLtField.get(defaultDecor);
                if (origDecorLt != null) {
                    Object clonedDecorLt = allocateInstance(origDecorLt.getClass());
                    copyAllInstanceFields(origDecorLt, clonedDecorLt);
                    Field modeField = findField(origDecorLt.getClass(), "lockTaskMode");
                    if (modeField != null) {
                        modeField.setAccessible(true);
                        modeField.setInt(clonedDecorLt, 1); // LOCK_TASK_MODE_LOCKED
                        decorLtField.set(defaultDecor, clonedDecorLt);
                        patchedAny = true;
                    }
                }
            }

            // Wrap windowDecorViewHostSupplier on this WPS DefaultWindowDecoration so any
            // WindowDecorViewHost acquired for WPS hides its SurfaceControl in the exact same
            // atomic SurfaceControl.Transaction (0-frame header suppression).
            try {
                Field supField = findField(defaultDecor.getClass(), "windowDecorViewHostSupplier");
                if (supField != null) {
                    supField.setAccessible(true);
                    final Object origSup = supField.get(defaultDecor);
                    Class<?> supIface = supField.getType();
                    if (origSup != null && supIface.isInterface()) {
                        Object proxySup = Proxy.newProxyInstance(
                                supIface.getClassLoader(),
                                new Class<?>[]{supIface},
                                (proxy, method, args) -> {
                                    Object res = method.invoke(origSup, args);
                                    if ("acquire".equals(method.getName()) && res != null) {
                                        return wrapHiddenViewHost(res);
                                    }
                                    return res;
                                });
                        supField.set(defaultDecor, proxySup);
                        patchedAny = true;
                    }
                }
            } catch (Throwable ignored) {}

            if (patchedAny) {
                cvhField.set(defaultDecor, clonedHelper);
                synchronized (sNeuteredDecors) {
                    sNeuteredDecors.add(defaultDecor);
                }
                Log.i(TAG, "Neutered CaptionVisibilityHelper + ViewHostSupplier on WPS task " + taskId);
            }
        } catch (Throwable e) {
            Log.w(TAG, "neuterCaptionVisibilityHelper failed for task " + taskId + ": " + e);
        }
    }

    private static void applyWct(Object taskOrganizer, Object wct) {
        if (taskOrganizer == null || wct == null) return;
        try {
            Class<?> orgCls = taskOrganizer.getClass();
            if (sCachedOrgCls != orgCls) {
                Method applyWct = findMethod(orgCls, "applyTransaction", sCachedWctCls);
                if (applyWct != null) applyWct.setAccessible(true);
                sCachedApplyTransactionMethod = applyWct;
                sCachedOrgCls = orgCls;
            }
            if (sCachedApplyTransactionMethod != null) {
                sCachedApplyTransactionMethod.invoke(taskOrganizer, wct);
            }
        } catch (Throwable ignored) {}
    }

    private static void scheduleRemoveInsetsReapply(final int taskId, final Object taskOrganizer,
                                                    final Handler handler, final long delayMs) {
        final Object savedWct = sLastRemoveInsetsWct.get(taskId);
        if (savedWct == null || handler == null) return;
        long now = SystemClock.uptimeMillis();
        Long prev = sLastReapplyMs.get(taskId);
        if (prev != null && now - prev < 100L) return;
        sLastReapplyMs.put(taskId, now);
        handler.postDelayed(() -> applyWct(taskOrganizer, savedWct), delayMs);
    }

    private static void suppressCaption(Object defaultDecor, Object taskOrganizer) {
        ActivityManager.RunningTaskInfo info = getDecorTaskInfo(defaultDecor);
        int taskId = getTaskId(info);
        Handler h = getDecorHandler(defaultDecor);
        suppressCaption(taskId, defaultDecor, taskOrganizer, h);
        if (taskId >= 0) {
            scheduleRemoveInsetsReapply(taskId, taskOrganizer, h, 120L);
        }
    }

    private static void ensureSurfaceHideCached() {
        if (sCachedTxHide != null && sCachedTxSetAlpha != null) return;
        try {
            ensureTxHandlesCached();
            Class<?> txCls = sCachedTxCtor.getDeclaringClass();
            Class<?> scCls = Class.forName("android.view.SurfaceControl");
            Method hide = txCls.getMethod("hide", scCls);
            hide.setAccessible(true);
            Method alpha = txCls.getMethod("setAlpha", scCls, float.class);
            alpha.setAccessible(true);
            sCachedTxHide = hide;
            sCachedTxSetAlpha = alpha;
        } catch (Throwable ignored) {}
    }

    private static void hideSurfaceOnTx(Object tx, Object sc) {
        if (tx == null || sc == null || !isSurfaceValid(sc)) return;
        try {
            ensureSurfaceHideCached();
            if (sCachedTxSetAlpha != null) sCachedTxSetAlpha.invoke(tx, sc, 0f);
            if (sCachedTxHide != null) sCachedTxHide.invoke(tx, sc);
        } catch (Throwable ignored) {}
    }

    private static void neuterCaptionViewAndLp(Object[] args) {
        if (args == null) return;
        if (args.length > 0 && args[0] instanceof View) {
            View v = (View) args[0];
            v.setVisibility(View.GONE);
            v.setAlpha(0f);
            v.setClickable(false);
            v.setFocusable(false);
        }
        if (args.length > 1 && args[1] instanceof android.view.WindowManager.LayoutParams) {
            android.view.WindowManager.LayoutParams lp = (android.view.WindowManager.LayoutParams) args[1];
            lp.flags |= android.view.WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE;
            lp.width = 0;
            lp.height = 0;
        }
        if (args.length > 3) {
            args[3] = new Region();
        }
    }

    private static Object wrapHiddenViewHost(final Object realHost) {
        if (realHost == null || Proxy.isProxyClass(realHost.getClass())) return realHost;
        try {
            ClassLoader cl = realHost.getClass().getClassLoader();
            Class<?> hostIface = cl.loadClass("com.android.wm.shell.windowdecor.common.viewhost.WindowDecorViewHost");
            return Proxy.newProxyInstance(
                    cl,
                    new Class<?>[]{hostIface},
                    (proxy, method, args) -> {
                        String name = method.getName();
                        if ("updateView".equals(name) && args != null && args.length == 5) {
                            neuterCaptionViewAndLp(args);
                            Object res = method.invoke(realHost, args);
                            Object sc = hostIface.getMethod("getSurfaceControl").invoke(realHost);
                            hideSurfaceOnTx(args[4], sc);
                            return res;
                        }
                        if ("updateViewAsync".equals(name) && args != null && args.length == 4) {
                            neuterCaptionViewAndLp(args);
                            Object res = method.invoke(realHost, args);
                            return res;
                        }
                        return method.invoke(realHost, args);
                    });
        } catch (Throwable e) {
            Log.w(TAG, "wrapHiddenViewHost failed: " + e);
            return realHost;
        }
    }

    private static final java.util.concurrent.ConcurrentHashMap<Integer, String> sTrimDiagLogged =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static void logTrimDiagOnce(int taskId, String msg) {
        if (!msg.equals(sTrimDiagLogged.put(taskId, msg))) {
            Log.i(TAG, "trimDragResize[task=" + taskId + "]: " + msg);
        }
    }

    private static void trimDragResizeTopRightCorner(Object defaultDecor) {
        try {
            ActivityManager.RunningTaskInfo info = getDecorTaskInfo(defaultDecor);
            int taskId = info != null ? getTaskId(info) : -1;
            Field drField = findField(defaultDecor.getClass(), "dragResizeListener");
            if (drField == null) drField = findField(defaultDecor.getClass(), "mDragResizeListener");
            if (drField == null) {
                logTrimDiagOnce(taskId, "no dragResizeListener field on " + defaultDecor.getClass().getName());
                return;
            }
            drField.setAccessible(true);
            Object dr = drField.get(defaultDecor);
            if (dr == null) {
                logTrimDiagOnce(taskId, "dragResizeListener is null on " + defaultDecor.getClass().getSimpleName());
                return;
            }

            if (info == null) return;
            Rect[] bm = getTaskBoundsAndMax(info);
            Rect bounds = (bm != null && bm.length > 0) ? bm[0] : null;
            if (bounds == null || bounds.width() < 160 || bounds.height() < 160) {
                logTrimDiagOnce(taskId, "invalid bounds=" + bounds);
                return;
            }
            int taskW = bounds.width();

            Field trField = findField(dr.getClass(), "mTouchRegion");
            if (trField == null) {
                logTrimDiagOnce(taskId, "no mTouchRegion field on " + dr.getClass().getName());
                return;
            }
            trField.setAccessible(true);
            Region touchRegion = (Region) trField.get(dr);
            if (touchRegion == null || touchRegion.isEmpty()) {
                logTrimDiagOnce(taskId, "mTouchRegion empty/null");
                return;
            }

            // Check if mTouchRegion intersects the interior top-right 96x64 WPS window control zone
            // (X / Maximize / Minimize buttons). Outer corner outside task bounds stays resizable.
            Rect cutout = new Rect(Math.max(0, taskW - 96), 0, taskW, 64);
            Region overlap = new Region(touchRegion);
            if (!overlap.op(cutout, Region.Op.INTERSECT) || overlap.isEmpty()) {
                logTrimDiagOnce(taskId, "no overlap: taskW=" + taskW + " trBounds=" + touchRegion.getBounds());
                return;
            }
            {
                // Mutate mTouchRegion in place (final field shared with mInputEventReceiver.mTouchRegion)
                touchRegion.op(cutout, Region.Op.DIFFERENCE);

                Field wsField = findField(dr.getClass(), "mWindowSession");
                Field ierField = findField(dr.getClass(), "mInputEventReceiver");
                Field ctField = findField(dr.getClass(), "mClientToken");
                Field didField = findField(dr.getClass(), "mDisplayId");
                Field dsField = findField(dr.getClass(), "mDecorationSurface");
                if (wsField != null && didField != null && dsField != null) {
                    wsField.setAccessible(true);
                    didField.setAccessible(true);
                    dsField.setAccessible(true);
                    Object ws = wsField.get(dr);
                    int did = didField.getInt(dr);
                    Object ds = dsField.get(dr);
                    Object token = null;
                    if (ierField != null) {
                        ierField.setAccessible(true);
                        Object ier = ierField.get(dr);
                        if (ier != null) {
                            Method getTok = findMethod(ier.getClass(), "getToken");
                            if (getTok != null) {
                                getTok.setAccessible(true);
                                token = getTok.invoke(ier);
                            }
                        }
                    }
                    if (token == null && ctField != null) {
                        ctField.setAccessible(true);
                        token = ctField.get(dr);
                    }
                    if (ws == null || token == null || ds == null) {
                        logTrimDiagOnce(taskId, "null handle: ws=" + (ws != null)
                                + " token=" + (token != null) + " ds=" + (ds != null));
                    } else {
                        boolean updated = false;
                        try {
                            Class<?> paramsCls = Class.forName("android.view.WindowInputChannelParams");
                            Object p = paramsCls.getConstructor().newInstance();
                            paramsCls.getField("channelToken").set(p, token);
                            paramsCls.getField("displayId").set(p, did);
                            paramsCls.getField("surface").set(p, ds);
                            paramsCls.getField("flags").set(p, android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
                            paramsCls.getField("privateFlags").set(p, 0x20000000); // PRIVATE_FLAG_TRUSTED_OVERLAY
                            paramsCls.getField("inputFeatures").set(p, 0);
                            paramsCls.getField("region").set(p, touchRegion);
                            Method upd = ws.getClass().getMethod("updateInputChannel", paramsCls);
                            upd.invoke(ws, p);
                            updated = true;
                        } catch (Throwable t) {
                            Log.w(TAG, "updateInputChannel(Params) failed: " + t);
                        }
                        if (!updated) {
                            for (Method m : ws.getClass().getMethods()) {
                                if ("updateInputChannel".equals(m.getName()) && m.getParameterCount() == 7) {
                                    m.invoke(ws, token, did, ds,
                                            android.view.WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
                                            0x20000000,
                                            0, touchRegion);
                                    updated = true;
                                    break;
                                }
                            }
                        }
                        if (updated) {
                            Log.i(TAG, "Trimmed DragResizeInputListener top-right X zone for WPS taskW=" + taskW);
                        }
                    }
                }
                Method updSink = findMethod(dr.getClass(), "updateSinkInputChannel", Region.class);
                if (updSink != null) {
                    updSink.setAccessible(true);
                    updSink.invoke(dr, touchRegion);
                }
            }
        } catch (Throwable e) {
            Log.w(TAG, "trimDragResizeTopRightCorner failed: " + e);
        }
    }

    private static void suppressCaption(int taskId, Object defaultDecor, Object taskOrganizer, Handler handler) {
        try {
            if (!isWpsFreeformDecoration(defaultDecor)) return;
            ensureDecorFieldsCached(defaultDecor.getClass());
            if (sCachedCaptionCtrlField == null) return;
            Object cc = sCachedCaptionCtrlField.get(defaultDecor);
            if (cc == null) return;

            ensureTxHandlesCached();
            ensureSurfaceHideCached();

            // 0. Carve out top-right interior 64x64 corner from DragResizeInputListener so
            //    WPS modal/main X close buttons are never stolen by Android's corner resize hitbox.
            trimDragResizeTopRightCorner(defaultDecor);
            if (handler != null) {
                final Object decorRefForTrim = defaultDecor;
                handler.postDelayed(() -> trimDragResizeTopRightCorner(decorRefForTrim), 80L);
                handler.postDelayed(() -> trimDragResizeTopRightCorner(decorRefForTrim), 250L);
            }

            // 1. Wrap CaptionController.windowDecorViewHostSupplier & captionViewHost and hide surface
            // (destroying captionController triggers an infinite 12ms onInsetsChanged -> relayout loop!).
            try {
                Field ccSupField = findField(cc.getClass(), "windowDecorViewHostSupplier");
                if (ccSupField != null) {
                    ccSupField.setAccessible(true);
                    final Object origCcSup = ccSupField.get(cc);
                    Class<?> supIface = ccSupField.getType();
                    if (origCcSup != null && supIface.isInterface() && !Proxy.isProxyClass(origCcSup.getClass())) {
                        Object proxySup = Proxy.newProxyInstance(
                                supIface.getClassLoader(),
                                new Class<?>[]{supIface},
                                (proxy, method, args) -> {
                                    Object res = method.invoke(origCcSup, args);
                                    if ("acquire".equals(method.getName()) && res != null) {
                                        return wrapHiddenViewHost(res);
                                    }
                                    return res;
                                });
                        ccSupField.set(cc, proxySup);
                    }
                }
            } catch (Throwable ignored) {}
            try {
                Field vhField = findField(cc.getClass(), "captionViewHost");
                if (vhField != null) {
                    vhField.setAccessible(true);
                    Object vh = vhField.get(cc);
                    if (vh != null) {
                        if (!Proxy.isProxyClass(vh.getClass())) {
                            Object wrappedVh = wrapHiddenViewHost(vh);
                            if (wrappedVh != vh) {
                                vhField.set(cc, wrappedVh);
                                vh = wrappedVh;
                            }
                        }
                        // Also make any already-attached root view non-clickable & GONE
                        try {
                            Field rvField = findField(cc.getClass(), "captionView");
                            if (rvField == null) rvField = findField(cc.getClass(), "rootView");
                            if (rvField != null) {
                                rvField.setAccessible(true);
                                Object rv = rvField.get(cc);
                                if (rv instanceof View) {
                                    View v = (View) rv;
                                    v.setVisibility(View.GONE);
                                    v.setAlpha(0f);
                                    v.setClickable(false);
                                }
                            }
                        } catch (Throwable ignored) {}
                        Method getSc = findMethod(vh.getClass(), "getSurfaceControl");
                        if (getSc != null) {
                            getSc.setAccessible(true);
                            Object sc = getSc.invoke(vh);
                            if (isSurfaceValid(sc)) {
                                Object tx = sCachedTxCtor.newInstance();
                                try {
                                    hideSurfaceOnTx(tx, sc);
                                    sCachedTxApply.invoke(tx);
                                } finally {
                                    try { sCachedTxClose.invoke(tx); } catch (Throwable ignored2) {}
                                }
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}

            // 2. Remove WindowDecorationInsets from WindowManager ONCE per new insets instance
            // while keeping cc.windowDecorationInsets intact so relayout() sees equals() == true
            // and never re-adds the 104px captionBar inset!
            Object insetsObj = null;
            for (String fname : new String[]{"windowDecorationInsets", "captionInsets"}) {
                Field f = findField(cc.getClass(), fname);
                if (f != null) {
                    f.setAccessible(true);
                    insetsObj = f.get(cc);
                    if (insetsObj != null) break;
                }
            }
            if (insetsObj == null) return;
            if (taskId > 0 && insetsObj == sLastRemovedInsetsObj.get(taskId)) {
                return;
            }
            Method removeMid = sCachedInsetsRemove;
            if (removeMid == null) {
                removeMid = findMethod(insetsObj.getClass(), "remove", sCachedWctCls);
                if (removeMid != null) {
                    removeMid.setAccessible(true);
                    sCachedInsetsRemove = removeMid;
                }
            }
            if (removeMid == null) return;

            Object wct = sCachedWctCtor.newInstance();
            removeMid.invoke(insetsObj, wct);
            if (taskId > 0) {
                sLastRemovedInsetsObj.put(taskId, insetsObj);
                sLastRemoveInsetsWct.put(taskId, wct);
            }
            applyWct(taskOrganizer, wct);
            if (handler != null) {
                handler.postDelayed(() -> applyWct(taskOrganizer, wct), 120L);
                handler.postDelayed(() -> applyWct(taskOrganizer, wct), 350L);
            }
            Log.i(TAG, "Silenced SystemUI caption insets (non-destructive) for WPS freeform task " + taskId);
        } catch (Throwable e) {
            Log.w(TAG, "suppressCaption failed: " + e);
        }
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        Class<?> c = cls;
        while (c != null && c != Object.class) {
            try {
                return c.getDeclaredMethod(name, params);
            } catch (NoSuchMethodException ignored) {
                c = c.getSuperclass();
            }
        }
        return null;
    }

    // --- Native 120fps SurfaceControl drag bridge (zero WM relayout / zero flicker) ---
    private static final String CONTROL_SOCKET = "/dev/msl/rdp/.propctl";
    private static final AtomicBoolean sDragBridgeStarted = new AtomicBoolean(false);
    private static volatile Method sCachedTxSetPosition;
    private static volatile Method sCachedWctSetBounds;
    private static volatile Field sCachedTaskSurfaceField;
    private static volatile Method sCachedGetTaskSurfaceMethod;
    private static volatile Field sCachedTokenField;

    private static volatile int sDragTaskId = -1;
    private static Object sDragLeash = null;
    private static Object sDragToken = null;
    private static Object sDragDefaultDecor = null;
    private static Rect sDragStartBounds = null;
    private static Rect sDragWorkArea = null;

    private static void startSysUiDragBridge(final WpsCaptionSparseArray wrapped,
                                             final Object taskOrganizer,
                                             final Handler shellHandler) {
        if (!sDragBridgeStarted.compareAndSet(false, true)) return;
        Thread t = new Thread(() -> runDragSocketLoop(wrapped, taskOrganizer, shellHandler),
                "muyu-wps-sysui-drag");
        t.setDaemon(true);
        t.start();
    }

    private static boolean isEligibleForDesktopAutoMove(ActivityManager.RunningTaskInfo info, String clsName) {
        if (!WPS_WORKSPACE.equals(clsName) && !WPS_DIALOG.equals(clsName)) {
            return false;
        }
        try {
            Field visField = findField(info.getClass(), "isVisible");
            if (visField != null) {
                visField.setAccessible(true);
                if (Boolean.FALSE.equals(visField.get(info))) {
                    return false;
                }
            }
        } catch (Throwable ignored) {}
        try {
            Field transField = findField(info.getClass(), "isTopActivityTransparent");
            if (transField != null) {
                transField.setAccessible(true);
                if (Boolean.TRUE.equals(transField.get(info))) {
                    return false;
                }
            }
        } catch (Throwable ignored) {}
        return true;
    }

    private static void maybeAutoMoveToDesktop(final Object desktopTasksController,
                                               final Handler fallbackHandler,
                                               final int taskId,
                                               final ActivityManager.RunningTaskInfo info,
                                               final String clsName) {
        if (taskId <= 0 || desktopTasksController == null) return;
        if (!isEligibleForDesktopAutoMove(info, clsName)) return;
        long now = android.os.SystemClock.uptimeMillis();
        Long prev = sLastAutoMoveMs.get(taskId);
        if (prev != null && now - prev < AUTO_MOVE_COOLDOWN_MS) return;
        if (sLastAutoMoveMs.size() > 64) {
            sLastAutoMoveMs.clear();
        }
        sLastAutoMoveMs.put(taskId, now);
        fallbackHandler.postAtFrontOfQueue(() -> {
            boolean ok = moveTaskToDesktop(desktopTasksController, taskId, info, clsName);
            if (!ok) {
                // Allow rapid retry (150ms) when WMShell was mid-transition instead of waiting 2s.
                sLastAutoMoveMs.put(taskId, android.os.SystemClock.uptimeMillis() - AUTO_MOVE_COOLDOWN_MS + 150L);
            }
        });
    }

    private static void clampOversizedFreeformTask(Object defaultDecor, Object taskOrganizer,
                                                   int taskId, ActivityManager.RunningTaskInfo info) {
        if (taskId <= 0 || taskId == sDragTaskId || taskOrganizer == null || info == null) return;
        try {
            Rect[] bm = getTaskBoundsAndMax(info);
            if (bm == null) return;
            Rect bounds = bm[0];
            Rect maxBounds = bm[1];
            if (bounds.isEmpty() || maxBounds.isEmpty()) return;
            int statusH = Math.max(60, Math.min(120, bounds.top > 0 && bounds.top <= 120 ? bounds.top : 60));
            int navH = 121;
            Rect workArea = new Rect(0, statusH, maxBounds.width(), Math.max(statusH + 400, maxBounds.height() - navH));
            boolean overflow = bounds.bottom > workArea.bottom + 4
                    || bounds.right > workArea.right + 4
                    || bounds.left < workArea.left - 4
                    || bounds.top < workArea.top - 4;
            if (!overflow) return;

            long now = android.os.SystemClock.uptimeMillis();
            Long prev = sLastClampMs.get(taskId);
            if (prev != null && now - prev < 600L) return;
            if (sLastClampMs.size() > 64) sLastClampMs.clear();
            sLastClampMs.put(taskId, now);

            Object token = getTaskToken(info);
            if (token == null) return;
            ensureDragReflectionCached(taskOrganizer);

            Rect clamped;
            if (bounds.bottom > maxBounds.height() && bounds.width() >= workArea.width() - 8) {
                // PixelOS moveTaskToDefaultDeskAndActivate initially places cold-launched WPS at
                // full display height shifted by status bar (e.g. 0,60-3200,2196). Place it directly
                // into clean centered windowed freeform bounds so it never flashes huge then shrinks.
                int w = ((workArea.width() * 72) / 100) & ~1;
                int h = ((workArea.height() * 72) / 100) & ~1;
                int left = workArea.left + ((workArea.width() - w) / 2);
                int top = workArea.top + ((workArea.height() - h) / 2);
                clamped = new Rect(left, top, left + w, top + h);
            } else {
                int w = Math.min(bounds.width(), workArea.width()) & ~1;
                int h = Math.min(bounds.height(), workArea.height()) & ~1;
                int left = clampInt(bounds.left, workArea.left, Math.max(workArea.left, workArea.right - w));
                int top = clampInt(bounds.top, workArea.top, Math.max(workArea.top, workArea.bottom - h));
                clamped = new Rect(left, top, left + w, top + h);
            }
            if (clamped.equals(bounds)) return;

            Object leash = getDecorTaskSurface(null, defaultDecor);
            applySurfaceBounds(leash, clamped);
            Object wct = sCachedWctCtor.newInstance();
            sCachedWctSetBounds.invoke(wct, token, clamped);
            sCachedApplyTransactionMethod.invoke(taskOrganizer, wct);
            Log.i(TAG, "Clamped oversized WPS freeform task " + taskId + " from " + bounds + " to " + clamped);
        } catch (Throwable ignored) {}
    }

    private static volatile Method sCachedTxSetScale;
    private static volatile Method sCachedTxSetCornerRadius;
    private static final java.util.concurrent.atomic.AtomicLong sBoundsAnimSeq =
            new java.util.concurrent.atomic.AtomicLong(0L);
    private static final java.util.concurrent.ConcurrentHashMap<Integer, Long> sBoundsAnimGen =
            new java.util.concurrent.ConcurrentHashMap<>();

    private static void applySurfaceTransform(Object leash, float x, float y,
                                              float sx, float sy, int cropW, int cropH, float cornerRadius) {
        if (!isSurfaceValid(leash) || cropW <= 0 || cropH <= 0) return;
        Object tx = null;
        try {
            tx = sCachedTxCtor.newInstance();
            Class<?> scCls = Class.forName("android.view.SurfaceControl");
            sCachedTxSetPosition.invoke(tx, leash, x, y);
            Method scaleMid = sCachedTxSetScale;
            if (scaleMid == null) {
                scaleMid = tx.getClass().getMethod("setScale", scCls, float.class, float.class);
                scaleMid.setAccessible(true);
                sCachedTxSetScale = scaleMid;
            }
            scaleMid.invoke(tx, leash, sx, sy);
            Method cropMid = sCachedTxSetWindowCrop;
            if (cropMid == null) {
                cropMid = tx.getClass().getMethod("setWindowCrop", scCls, int.class, int.class);
                cropMid.setAccessible(true);
                sCachedTxSetWindowCrop = cropMid;
            }
            cropMid.invoke(tx, leash, cropW, cropH);
            if (cornerRadius >= 0f) {
                try {
                    Method crMid = sCachedTxSetCornerRadius;
                    if (crMid == null) {
                        crMid = tx.getClass().getMethod("setCornerRadius", scCls, float.class);
                        crMid.setAccessible(true);
                        sCachedTxSetCornerRadius = crMid;
                    }
                    crMid.invoke(tx, leash, cornerRadius);
                } catch (Throwable ignored) {}
            }
            sCachedTxApply.invoke(tx);
        } catch (Throwable ignored) {
        } finally {
            if (tx != null && sCachedTxClose != null) {
                try { sCachedTxClose.invoke(tx); } catch (Throwable ignored) {}
            }
        }
    }

    private static void animateTaskBounds(final Object taskOrganizer, final Handler shellHandler,
                                          final int taskId, final Object token, final Object leash,
                                          final Rect start, final Rect target, final Rect maxBounds) {
        if (token == null || target == null || target.isEmpty()) return;
        final boolean canAnimate = shellHandler != null
                && isSurfaceValid(leash)
                && start != null && !start.isEmpty()
                && (Math.abs(start.width() - target.width()) > 24
                    || Math.abs(start.height() - target.height()) > 24
                    || Math.abs(start.left - target.left) > 24
                    || Math.abs(start.top - target.top) > 24);

        final long gen = sBoundsAnimSeq.incrementAndGet();
        sBoundsAnimGen.put(taskId, gen);

        if (!canAnimate) {
            try {
                if (isSurfaceValid(leash)) {
                    applySurfaceTransform(leash, target.left, target.top, 1f, 1f,
                            target.width(), target.height(), -1f);
                }
                Object wct = sCachedWctCtor.newInstance();
                sCachedWctSetBounds.invoke(wct, token, target);
                sCachedApplyTransactionMethod.invoke(taskOrganizer, wct);
            } catch (Throwable e) {
                Log.w(TAG, "animateTaskBounds immediate commit failed for task " + taskId + ": " + e);
            }
            return;
        }

        final boolean toMaximized = maxBounds != null
                && target.width() >= maxBounds.width() - 32
                && target.height() >= maxBounds.height() - 220;
        final boolean growing = target.width() > start.width() || target.height() > start.height();
        final float startCorner = toMaximized ? 28f : 0f;
        final float endCorner = toMaximized ? 0f : 28f;
        final long durationMs = 180L;
        final long startNs = System.nanoTime();
        final float sw = (float) start.width();
        final float sh = (float) start.height();

        // When expanding (e.g. Maximize), commit target bounds at t=0 so the Android task and
        // WPS RAIL SurfaceView expand immediately to crisp 1:1 target pixels while the leash
        // smoothly animates position + crop (scale=1.0) from start -> target with zero stretch/pop.
        if (growing) {
            try {
                applySurfaceTransform(leash, start.left, start.top, 1f, 1f,
                        start.width(), start.height(), startCorner);
                Object wct = sCachedWctCtor.newInstance();
                sCachedWctSetBounds.invoke(wct, token, target);
                sCachedApplyTransactionMethod.invoke(taskOrganizer, wct);
            } catch (Throwable e) {
                Log.w(TAG, "animateTaskBounds upfront commit failed for task " + taskId + ": " + e);
            }
        }

        final Choreographer choreographer;
        Choreographer chTmp = null;
        try {
            chTmp = Choreographer.getInstance();
        } catch (Throwable ignored) {}
        choreographer = chTmp;

        final Runnable finishCommit = new Runnable() {
            @Override
            public void run() {
                Long cur = sBoundsAnimGen.get(taskId);
                if (cur == null || cur != gen) return;
                try {
                    if (isSurfaceValid(leash)) {
                        applySurfaceTransform(leash, target.left, target.top, 1f, 1f,
                                target.width(), target.height(), endCorner);
                    }
                    if (!growing) {
                        Object wct = sCachedWctCtor.newInstance();
                        sCachedWctSetBounds.invoke(wct, token, target);
                        sCachedApplyTransactionMethod.invoke(taskOrganizer, wct);
                    }
                    shellHandler.postDelayed(() -> {
                        Long c2 = sBoundsAnimGen.get(taskId);
                        if (c2 != null && c2 == gen && isSurfaceValid(leash)) {
                            applySurfaceTransform(leash, target.left, target.top, 1f, 1f,
                                    target.width(), target.height(), endCorner);
                        }
                    }, 32L);
                } catch (Throwable e) {
                    Log.w(TAG, "animateTaskBounds commit failed for task " + taskId + ": " + e);
                }
            }
        };

        final Runnable stepRunner = new Runnable() {
            @Override
            public void run() {
                Long cur = sBoundsAnimGen.get(taskId);
                if (cur == null || cur != gen || !isSurfaceValid(leash)) return;
                float elapsedMs = (System.nanoTime() - startNs) / 1_000_000f;
                float rawT = Math.min(1f, Math.max(0f, elapsedMs / (float) durationMs));
                // Material 3 emphasized decelerate curve: fast takeoff, silky landing
                float inv = 1f - rawT;
                float p = 1f - inv * inv * inv * (float) Math.sqrt(Math.max(0f, inv));
                float curL = start.left + (target.left - start.left) * p;
                float curT = start.top + (target.top - start.top) * p;
                int curW = Math.max(160, Math.round(sw + (target.width() - sw) * p));
                int curH = Math.max(120, Math.round(sh + (target.height() - sh) * p));
                float cr = startCorner + (endCorner - startCorner) * p;
                // Keep 1:1 pixel scale (sx=1, sy=1) and animate crop + position so WPS's
                // native X11 UI never stretches/blurs or snaps back at animation end.
                applySurfaceTransform(leash, curL, curT, 1f, 1f, curW, curH, cr);

                if (rawT >= 1f) {
                    finishCommit.run();
                } else if (choreographer != null) {
                    choreographer.postFrameCallback(frameTimeNanos -> this.run());
                } else {
                    shellHandler.postDelayed(this, 8L);
                }
            }
        };

        if (choreographer != null) {
            choreographer.postFrameCallback(frameTimeNanos -> stepRunner.run());
        } else {
            shellHandler.post(stepRunner);
        }
        Log.i(TAG, "Animating WPS task " + taskId + " bounds " + start + " -> " + target
                + " (" + durationMs + "ms, 120Hz)");
    }

    private static void handleSetBounds(WpsCaptionSparseArray wrapped, Object taskOrganizer,
                                        Handler shellHandler, int taskId, int l, int t, int r, int b,
                                        boolean immediate) {
        if (r - l < 160 || b - t < 120) return;
        try {
            Object wrapper = wrapped.getRaw(taskId);
            if (wrapper == null) return;
            Object defaultDecor = unwrapDefaultDecoration(wrapper);
            if (defaultDecor == null) return;
            ActivityManager.RunningTaskInfo info = getDecorTaskInfo(defaultDecor);
            if (info == null || getTaskWindowingMode(info) != WINDOWING_MODE_FREEFORM) return;
            Object token = getTaskToken(info);
            if (token == null) return;
            ensureDragReflectionCached(taskOrganizer);
            final Rect target = new Rect(l, t, r, b);
            final Object leash = getDecorTaskSurface(wrapper, defaultDecor);
            Rect[] bm = getTaskBoundsAndMax(info);
            Rect start = bm != null ? bm[0] : null;
            Rect maxBounds = bm != null ? bm[1] : null;
            animateTaskBounds(taskOrganizer, shellHandler, taskId, token, leash,
                    immediate ? null : start, target, maxBounds);
        } catch (Throwable e) {
            Log.w(TAG, "handleSetBounds failed for task " + taskId + ": " + e);
        }
    }

    private static void handleResizeTask(WpsCaptionSparseArray wrapped, Object taskOrganizer,
                                         int taskId, int targetW, int targetH) {
        if (targetW < 160 || targetH < 120) return;
        try {
            Object wrapper = wrapped.getRaw(taskId);
            if (wrapper == null) return;
            Object defaultDecor = unwrapDefaultDecoration(wrapper);
            if (defaultDecor == null) return;
            ActivityManager.RunningTaskInfo info = getDecorTaskInfo(defaultDecor);
            if (info == null || getTaskWindowingMode(info) != WINDOWING_MODE_FREEFORM) return;
            Object token = getTaskToken(info);
            Rect[] bm = getTaskBoundsAndMax(info);
            if (token == null || bm == null) return;

            ensureDragReflectionCached(taskOrganizer);
            Rect bounds = bm[0];
            Rect maxBounds = bm[1];
            int statusH = Math.max(60, Math.min(120, bounds.top > 0 && bounds.top <= 120 ? bounds.top : 60));
            int navH = 121;
            Rect workArea = new Rect(0, statusH, maxBounds.width(), Math.max(statusH + 400, maxBounds.height() - navH));

            int w = Math.min(targetW, Math.max(160, workArea.width() - 32)) & ~1;
            int h = Math.min(targetH, Math.max(120, workArea.height() - 32)) & ~1;
            if (Math.abs(bounds.width() - w) <= 4 && Math.abs(bounds.height() - h) <= 4) {
                return;
            }
            int cx = bounds.centerX();
            int cy = bounds.centerY();
            int left = clampInt(cx - w / 2, workArea.left + 16, Math.max(workArea.left + 16, workArea.right - 16 - w));
            int top = clampInt(cy - h / 2, workArea.top + 16, Math.max(workArea.top + 16, workArea.bottom - 16 - h));
            Rect newBounds = new Rect(left, top, left + w, top + h);

            Object leash = getDecorTaskSurface(wrapper, defaultDecor);
            applySurfaceBounds(leash, newBounds);
            Object wct = sCachedWctCtor.newInstance();
            sCachedWctSetBounds.invoke(wct, token, newBounds);
            sCachedApplyTransactionMethod.invoke(taskOrganizer, wct);
            Log.i(TAG, "Resized WPS freeform popup task " + taskId + " to " + newBounds
                    + " (requested " + targetW + "x" + targetH + ")");
        } catch (Throwable e) {
            Log.w(TAG, "handleResizeTask failed for task " + taskId + ": " + e);
        }
    }

    private static void runDragSocketLoop(final WpsCaptionSparseArray wrapped,
                                          final Object taskOrganizer,
                                          final Handler shellHandler) {
        while (true) {
            try (LocalSocket sock = new LocalSocket()) {
                sock.connect(new LocalSocketAddress(CONTROL_SOCKET, LocalSocketAddress.Namespace.FILESYSTEM));
                sock.getOutputStream().write("SUB_SYSUI\n".getBytes(StandardCharsets.US_ASCII));
                sock.getOutputStream().flush();
                Log.i(TAG, "Connected SystemUI native SurfaceControl drag bridge");
                BufferedReader reader = new BufferedReader(
                        new InputStreamReader(sock.getInputStream(), StandardCharsets.US_ASCII));
                String line;
                while ((line = reader.readLine()) != null) {
                    final String[] parts = line.trim().split(" ");
                    if (parts.length == 6 && ("SET_BOUNDS".equals(parts[0]) || "SET_BOUNDS_NOW".equals(parts[0]))) {
                        final boolean immediate = "SET_BOUNDS_NOW".equals(parts[0]);
                        try {
                            final int tid = Integer.parseInt(parts[1]);
                            final int l = Integer.parseInt(parts[2]);
                            final int t = Integer.parseInt(parts[3]);
                            final int r = Integer.parseInt(parts[4]);
                            final int b = Integer.parseInt(parts[5]);
                            shellHandler.post(() -> handleSetBounds(wrapped, taskOrganizer, shellHandler, tid, l, t, r, b, immediate));
                        } catch (NumberFormatException ignored) {}
                        continue;
                    }
                    if (parts.length != 4) continue;
                    final String verb = parts[0];
                    final int taskId;
                    final int dx;
                    final int dy;
                    try {
                        taskId = Integer.parseInt(parts[1]);
                        dx = Integer.parseInt(parts[2]);
                        dy = Integer.parseInt(parts[3]);
                    } catch (NumberFormatException ignored) {
                        continue;
                    }
                    shellHandler.post(() -> {
                        if ("DRAG_START".equals(verb)) {
                            handleDragStart(wrapped, taskOrganizer, shellHandler, taskId, dx, dy);
                        } else if ("DRAG_MOVE".equals(verb)) {
                            handleDragMove(taskId, dx, dy);
                        } else if ("DRAG_END".equals(verb)) {
                            handleDragEnd(taskOrganizer, shellHandler, taskId, dx, dy);
                        } else if ("RESIZE_TASK".equals(verb)) {
                            handleResizeTask(wrapped, taskOrganizer, taskId, dx, dy);
                        }
                    });
                }
            } catch (Throwable e) {
                try {
                    Thread.sleep(1500L);
                } catch (InterruptedException ignored) {
                    return;
                }
            }
        }
    }

    private static void ensureDragReflectionCached(Object taskOrganizer) throws Exception {
        ensureTxHandlesCached();
        if (sCachedTxSetPosition == null) {
            Class<?> txCls = sCachedTxCtor.getDeclaringClass();
            Class<?> scCls = Class.forName("android.view.SurfaceControl");
            Method sp = txCls.getMethod("setPosition", scCls, float.class, float.class);
            sp.setAccessible(true);
            sCachedTxSetPosition = sp;
        }
        if (sCachedWctSetBounds == null) {
            Class<?> tokenCls = Class.forName("android.window.WindowContainerToken");
            Method sb = sCachedWctCls.getMethod("setBounds", tokenCls, Rect.class);
            sb.setAccessible(true);
            sCachedWctSetBounds = sb;
        }
        Class<?> orgCls = taskOrganizer.getClass();
        if (sCachedOrgCls != orgCls || sCachedApplyTransactionMethod == null) {
            Method applyWct = findMethod(orgCls, "applyTransaction", sCachedWctCls);
            if (applyWct != null) applyWct.setAccessible(true);
            sCachedApplyTransactionMethod = applyWct;
            sCachedOrgCls = orgCls;
        }
    }

    private static Object getDecorTaskSurface(Object wrapper, Object defaultDecor) {
        try {
            if (sCachedGetTaskSurfaceMethod == null) {
                Method m = findMethod(wrapper.getClass(), "getTaskSurface");
                if (m != null) {
                    m.setAccessible(true);
                    sCachedGetTaskSurfaceMethod = m;
                }
            }
            if (sCachedGetTaskSurfaceMethod != null) {
                Object res = sCachedGetTaskSurfaceMethod.invoke(wrapper);
                if (res != null) return res;
            }
        } catch (Throwable ignored) {}
        try {
            if (sCachedTaskSurfaceField == null) {
                Field f = findField(defaultDecor.getClass(), "taskSurface");
                if (f != null) {
                    f.setAccessible(true);
                    sCachedTaskSurfaceField = f;
                }
            }
            if (sCachedTaskSurfaceField != null) {
                Object res = sCachedTaskSurfaceField.get(defaultDecor);
                if (res != null) return res;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Object getTaskToken(ActivityManager.RunningTaskInfo info) {
        try {
            if (sCachedTokenField == null) {
                Field f = findField(info.getClass(), "token");
                if (f != null) {
                    f.setAccessible(true);
                    sCachedTokenField = f;
                }
            }
            return sCachedTokenField != null ? sCachedTokenField.get(info) : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Rect[] getTaskBoundsAndMax(ActivityManager.RunningTaskInfo info) {
        try {
            Field cfgField = findField(info.getClass(), "configuration");
            if (cfgField == null) return null;
            cfgField.setAccessible(true);
            Object cfg = cfgField.get(info);
            if (cfg == null) return null;
            Object winCfg = cfg.getClass().getField("windowConfiguration").get(cfg);
            Rect bounds = (Rect) winCfg.getClass().getMethod("getBounds").invoke(winCfg);
            Rect maxBounds = (Rect) winCfg.getClass().getMethod("getMaxBounds").invoke(winCfg);
            return new Rect[]{new Rect(bounds), new Rect(maxBounds)};
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int clampInt(int v, int lo, int hi) {
        if (hi < lo) return lo;
        return Math.max(lo, Math.min(hi, v));
    }

    private static volatile Method sCachedScIsValid;

    private static boolean isSurfaceValid(Object leash) {
        if (leash == null) return false;
        try {
            if (sCachedScIsValid == null) {
                Method m = leash.getClass().getMethod("isValid");
                m.setAccessible(true);
                sCachedScIsValid = m;
            }
            return Boolean.TRUE.equals(sCachedScIsValid.invoke(leash));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static volatile Method sCachedTxSetWindowCrop;

    private static void applySurfacePosition(Object leash, int x, int y) {
        if (!isSurfaceValid(leash)) return;
        Object tx = null;
        try {
            tx = sCachedTxCtor.newInstance();
            sCachedTxSetPosition.invoke(tx, leash, (float) x, (float) y);
            sCachedTxApply.invoke(tx);
        } catch (Throwable ignored) {
        } finally {
            if (tx != null && sCachedTxClose != null) {
                try { sCachedTxClose.invoke(tx); } catch (Throwable ignored) {}
            }
        }
    }

    private static void applySurfaceBounds(Object leash, Rect bounds) {
        if (!isSurfaceValid(leash) || bounds == null || bounds.isEmpty()) return;
        applySurfaceTransform(leash, bounds.left, bounds.top, 1f, 1f, bounds.width(), bounds.height(), 28f);
    }

    private static void handleDragStart(WpsCaptionSparseArray wrapped, Object taskOrganizer,
                                        Handler shellHandler, int taskId, int dx, int dy) {
        sBoundsAnimGen.remove(taskId);
        try {
            Object wrapper = wrapped.getRaw(taskId);
            if (wrapper == null) return;
            Object defaultDecor = unwrapDefaultDecoration(wrapper);
            if (defaultDecor == null) return;
            ActivityManager.RunningTaskInfo info = getDecorTaskInfo(defaultDecor);
            if (info == null) return;
            Object leash = getDecorTaskSurface(wrapper, defaultDecor);
            Object token = getTaskToken(info);
            Rect[] bm = getTaskBoundsAndMax(info);
            if (!isSurfaceValid(leash) || token == null || bm == null) return;

            ensureDragReflectionCached(taskOrganizer);
            Rect bounds = bm[0];
            Rect maxBounds = bm[1];
            int statusH = Math.max(60, Math.min(120, bounds.top > 0 && bounds.top <= 120 ? bounds.top : 60));
            int navH = 121;
            Rect workArea = new Rect(0, statusH, maxBounds.width(), Math.max(statusH + 400, maxBounds.height() - navH));

            // If window is currently maximized (filling work area), unmaximize ONCE to 75% floating size
            if (bounds.width() >= workArea.width() - 32 && bounds.height() >= workArea.height() - 64) {
                int rw = ((workArea.width() * 3) / 4) & ~1;
                int rh = ((workArea.height() * 3) / 4) & ~1;
                int nx = clampInt(workArea.left + (workArea.width() - rw) / 2 + dx,
                        workArea.left, workArea.right - rw);
                int ny = clampInt(workArea.top + Math.max(0, dy),
                        workArea.top, workArea.bottom - rh);
                Rect restored = new Rect(nx, ny, nx + rw, ny + rh);
                Object wct = sCachedWctCtor.newInstance();
                sCachedWctSetBounds.invoke(wct, token, restored);
                if (sCachedApplyTransactionMethod != null) {
                    sCachedApplyTransactionMethod.invoke(taskOrganizer, wct);
                }
                applySurfaceBounds(leash, restored);
                bounds = new Rect(nx - dx, ny - dy, nx - dx + rw, ny - dy + rh);
                final Object decorRef = defaultDecor;
                shellHandler.postDelayed(() -> suppressCaption(taskId, decorRef, taskOrganizer, shellHandler), 60L);
            } else {
                int w = bounds.width();
                int h = bounds.height();
                int nx = clampInt(bounds.left + dx, workArea.left, workArea.right - w);
                int ny = clampInt(bounds.top + dy, workArea.top, workArea.bottom - h);
                applySurfacePosition(leash, nx, ny);
            }

            sDragTaskId = taskId;
            sDragLeash = leash;
            sDragToken = token;
            sDragDefaultDecor = defaultDecor;
            sDragStartBounds = bounds;
            sDragWorkArea = workArea;
        } catch (Throwable e) {
            Log.w(TAG, "handleDragStart failed for task " + taskId + ": " + e);
        }
    }

    private static void handleDragMove(int taskId, int dx, int dy) {
        if (taskId != sDragTaskId || sDragLeash == null || sDragStartBounds == null || sDragWorkArea == null) {
            return;
        }
        int w = sDragStartBounds.width();
        int h = sDragStartBounds.height();
        int nx = clampInt(sDragStartBounds.left + dx, sDragWorkArea.left, sDragWorkArea.right - w);
        int ny = clampInt(sDragStartBounds.top + dy, sDragWorkArea.top, sDragWorkArea.bottom - h);
        applySurfacePosition(sDragLeash, nx, ny);
    }

    private static void handleDragEnd(Object taskOrganizer, Handler shellHandler,
                                      int taskId, int dx, int dy) {
        if (taskId != sDragTaskId || sDragToken == null || sDragStartBounds == null || sDragWorkArea == null) {
            return;
        }
        try {
            int w = sDragStartBounds.width();
            int h = sDragStartBounds.height();
            int nx = clampInt(sDragStartBounds.left + dx, sDragWorkArea.left, sDragWorkArea.right - w);
            int ny = clampInt(sDragStartBounds.top + dy, sDragWorkArea.top, sDragWorkArea.bottom - h);
            Rect finalRect = new Rect(nx, ny, nx + w, ny + h);
            applySurfacePosition(sDragLeash, nx, ny);
            Object wct = sCachedWctCtor.newInstance();
            sCachedWctSetBounds.invoke(wct, sDragToken, finalRect);
            if (sCachedApplyTransactionMethod != null) {
                sCachedApplyTransactionMethod.invoke(taskOrganizer, wct);
            }
            final Object decorRef = sDragDefaultDecor;
            if (decorRef != null) {
                Runnable sup = () -> suppressCaption(taskId, decorRef, taskOrganizer, shellHandler);
                shellHandler.post(sup);
                shellHandler.postDelayed(sup, 80L);
                shellHandler.postDelayed(sup, 220L);
            }
        } catch (Throwable e) {
            Log.w(TAG, "handleDragEnd failed for task " + taskId + ": " + e);
        } finally {
            sDragTaskId = -1;
            sDragLeash = null;
            sDragToken = null;
            sDragDefaultDecor = null;
            sDragStartBounds = null;
            sDragWorkArea = null;
        }
    }

    private static volatile boolean sTaskbarReceiverRegistered = false;

    private static void registerTaskbarActionReceiver(final Object decorVm) {
        if (sTaskbarReceiverRegistered) return;
        sTaskbarReceiverRegistered = true;
        try {
            Class<?> atCls = Class.forName("android.app.ActivityThread");
            Application app = (Application) atCls.getMethod("currentApplication").invoke(null);
            if (app == null) return;
            final Handler shellHandler = findShellHandler(decorVm);
            Field dtcField = findField(decorVm.getClass(), "mDesktopTasksController");
            final Object dtc = dtcField != null ? dtcField.get(decorVm) : null;
            Field orgField = findField(decorVm.getClass(), "mTaskOrganizer");
            final Object taskOrg = orgField != null ? orgField.get(decorVm) : null;
            IntentFilter filter = new IntentFilter(WpsDocIcons.ACTION_TASKBAR_WINDOW_ACTION);
            BroadcastReceiver rx = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    if (intent == null) return;
                    final int taskId = intent.getIntExtra(WpsDocIcons.EXTRA_TASK_ID, -1);
                    final String action = intent.getStringExtra(WpsDocIcons.EXTRA_ACTION);
                    if (taskId <= 0 || action == null) return;
                    Runnable task = new Runnable() {
                        @Override
                        public void run() {
                            handleTaskbarWindowAction(app, decorVm, dtc, taskOrg, shellHandler, taskId, action);
                        }
                    };
                    if (shellHandler != null) shellHandler.post(task);
                    else task.run();
                }
            };
            try {
                Method reg3 = Context.class.getMethod("registerReceiver",
                        BroadcastReceiver.class, IntentFilter.class, int.class);
                reg3.invoke(app, rx, filter, 2); // Context.RECEIVER_EXPORTED
            } catch (Throwable ignored) {
                app.registerReceiver(rx, filter);
            }
            Log.i(TAG, "Registered Taskbar window action receiver");
        } catch (Throwable e) {
            Log.w(TAG, "Failed to register Taskbar window action receiver: " + e);
        }
    }

    private static void handleTaskbarWindowAction(Application app, Object decorVm, Object dtc,
                                                  Object taskOrg, Handler shellHandler,
                                                  int taskId, String action) {
        try {
            Log.i(TAG, "Taskbar action=" + action + " for WPS task " + taskId);
            if (dtc != null) {
                moveTaskToDesktop(dtc, taskId, WPS_WORKSPACE);
            }
            if (!"maximize".equals(action) && !"restore".equals(action)) {
                return;
            }
            if (taskOrg == null) return;
            Method getInfo = findMethod(taskOrg.getClass(), "getRunningTaskInfo", int.class);
            if (getInfo == null) return;
            Object info = getInfo.invoke(taskOrg, taskId);
            if (info == null) return;
            Field tokField = findField(info.getClass(), "token");
            Object token = tokField != null ? tokField.get(info) : null;
            if (token == null) return;

            android.util.DisplayMetrics dm = app.getResources().getDisplayMetrics();
            int dw = dm.widthPixels;
            int dh = dm.heightPixels;
            Rect startBounds = null;
            Rect maxBounds = new Rect(0, 0, dw, dh);
            try {
                if (info instanceof ActivityManager.RunningTaskInfo) {
                    Rect[] bm = getTaskBoundsAndMax((ActivityManager.RunningTaskInfo) info);
                    if (bm != null) {
                        startBounds = bm[0];
                        if (bm[1] != null && bm[1].width() >= 600 && bm[1].height() >= 600) {
                            maxBounds = bm[1];
                            dw = maxBounds.width();
                            dh = maxBounds.height();
                        }
                    }
                }
            } catch (Throwable ignored) {}
            Rect target;
            if ("maximize".equals(action)) {
                target = new Rect(0, 60, dw, Math.max(dh - 121, dh * 90 / 100));
            } else {
                int w = Math.round(dw * 0.72f);
                int h = Math.round(dh * 0.66f);
                int left = (dw - w) / 2;
                int top = Math.max(80, (dh - 121 - h) / 2 + 40);
                target = new Rect(left, top, left + w, top + h);
            }
            ensureDragReflectionCached(taskOrg);
            Object leash = null;
            try {
                Field mapField = findField(decorVm.getClass(), "mWindowDecorByTaskId");
                Object mapObj = mapField != null ? mapField.get(decorVm) : null;
                if (mapObj instanceof WpsCaptionSparseArray) {
                    Object wrapper = ((WpsCaptionSparseArray) mapObj).getRaw(taskId);
                    if (wrapper != null) {
                        Object defaultDecor = unwrapDefaultDecoration(wrapper);
                        leash = getDecorTaskSurface(wrapper, defaultDecor);
                    }
                }
            } catch (Throwable ignored) {}
            animateTaskBounds(taskOrg, shellHandler, taskId, token, leash, startBounds, target, maxBounds);
            Log.i(TAG, "Animated Taskbar " + action + " bounds " + target + " to task " + taskId);
        } catch (Throwable e) {
            Log.w(TAG, "handleTaskbarWindowAction failed for task " + taskId + ": " + e);
        }
    }
}
