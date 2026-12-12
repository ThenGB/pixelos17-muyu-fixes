package com.muyu.wps;

import android.app.ActivityManager;
import android.app.Application;
import android.content.ComponentName;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.SparseArray;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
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
    private static final String DECOR_VM_CLASS =
            "com.android.wm.shell.windowdecor.DesktopModeWindowDecorViewModel";
    private static final int WINDOWING_MODE_FULLSCREEN = 1;
    private static final int WINDOWING_MODE_FREEFORM = 5;
    private static final Set<Integer> sAutoMovedTaskIds =
            Collections.newSetFromMap(new ConcurrentHashMap<>());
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
                try {
                    int n = size();
                    for (int i = 0; i < n; i++) {
                        final int taskId = keyAt(i);
                        Object wrapper = valueAt(i);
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
                            String clsName = comp.getClassName();
                            if (taskId > 0 && desktopTasksController != null
                                    && !WPS_WELCOME.equals(clsName)
                                    && sAutoMovedTaskIds.add(taskId)) {
                                fallbackHandler.post(() -> moveTaskToDesktop(desktopTasksController, taskId, clsName));
                            }
                        } else if (mode == WINDOWING_MODE_FREEFORM && hasActiveCaptionController(defaultDecor)) {
                            Handler h = getDecorHandler(defaultDecor);
                            if (h == null) h = fallbackHandler;
                            final Object decorRef = defaultDecor;
                            h.post(() -> suppressCaption(decorRef, taskOrganizer));
                        }
                    }
                } catch (Throwable ignored) {}
                if (hasWps) {
                    ensureGuardScheduled();
                }
            }
        };

        private void ensureGuardScheduled() {
            if (guardScheduled) return;
            guardScheduled = true;
            fallbackHandler.postDelayed(guardRunnable, 300L);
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
                int mode = getTaskWindowingMode(info);
                if (mode == WINDOWING_MODE_FULLSCREEN) {
                    String clsName = comp.getClassName();
                    if (taskId > 0 && desktopTasksController != null
                            && !WPS_WELCOME.equals(clsName)
                            && sAutoMovedTaskIds.add(taskId)) {
                        fallbackHandler.post(() -> moveTaskToDesktop(desktopTasksController, taskId, clsName));
                    }
                    return;
                }
                if (mode == WINDOWING_MODE_FREEFORM) {
                    // Do NOT skip when captionController is currently null: get() is called
                    // right BEFORE DefaultWindowDecoration.relayout() recreates captionController!
                    Handler h = getDecorHandler(defaultDecor);
                    if (h == null) h = fallbackHandler;
                    final Runnable suppress = () -> suppressCaption(defaultDecor, taskOrganizer);
                    h.post(suppress);
                    h.postDelayed(suppress, 120L);
                    h.postDelayed(suppress, 350L);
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

    private static void moveTaskToDesktop(Object dtc, int taskId, String clsName) {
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
                return;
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
            Object wct = sCachedWctCtor.newInstance();
            Object res = moveMid.invoke(dtc, taskId, wct, source, null, null, null);
            Log.i(TAG, "Auto-moved WPS task " + taskId + " (" + clsName + ") into Desktop freeform -> " + res);
        } catch (Throwable e) {
            Log.w(TAG, "moveTaskToDesktop failed for task " + taskId + ": " + e);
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

    private static void suppressCaption(Object defaultDecor, Object taskOrganizer) {
        try {
            if (!hasActiveCaptionController(defaultDecor)) return;
            if (!isWpsFreeformDecoration(defaultDecor)) return;

            ensureTxHandlesCached();
            Object wct = sCachedWctCtor.newInstance();
            Object tx = sCachedTxCtor.newInstance();

            Method releaseMid = sCachedReleaseCaptionMethod;
            if (releaseMid == null) {
                releaseMid = findMethod(defaultDecor.getClass(), "releaseCaptionController",
                        sCachedWctCls, sCachedTxCtor.getDeclaringClass());
                if (releaseMid != null) {
                    releaseMid.setAccessible(true);
                    sCachedReleaseCaptionMethod = releaseMid;
                }
            }
            if (releaseMid == null) {
                sCachedTxClose.invoke(tx);
                return;
            }
            Object released = releaseMid.invoke(defaultDecor, wct, tx);
            if (Boolean.TRUE.equals(released)) {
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
                sCachedTxApply.invoke(tx);
                Log.i(TAG, "Suppressed duplicate SystemUI caption bar for WPS freeform task");
            }
            sCachedTxClose.invoke(tx);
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
}
