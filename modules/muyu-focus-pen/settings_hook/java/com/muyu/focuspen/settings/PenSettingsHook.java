package com.muyu.focuspen.settings;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.Intent;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-Zygisk Android Settings -> Connected devices Integration for Xiaomi Focus Pen.
 * Injects a dedicated "Xiaomi Focus Pen" category with live battery/charging/mode status,
 * 1-tap Seamless 120 Hz Instant Pen toggle, and full Control Center launcher.
 */
public final class PenSettingsHook {
    private static final String TAG = "MuyuFocusPenSettings";
    private static final String BASE_URL = "http://127.0.0.1:47624";

    private static final String KEY_CAT = "muyu_focus_pen_category";
    private static final String KEY_ENTRY = "muyu_focus_pen_entry";
    private static final String KEY_SMART_CHG = "muyu_focus_pen_smart_charging";

    private static final AtomicBoolean sInstalled = new AtomicBoolean(false);
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static final ExecutorService sIo = Executors.newSingleThreadExecutor();
    private static final Set<Activity> sResumed =
            Collections.newSetFromMap(new WeakHashMap<Activity, Boolean>());

    private static volatile JSONObject sStatus = null;
    private static volatile boolean sHasConnectedFrag = false;

    private static final Runnable sPoll = new Runnable() {
        @Override
        public void run() {
            try {
                sHasConnectedFrag = refreshVisibleFragments();
                if (sHasConnectedFrag) fetchAsync();
            } catch (Throwable ignored) {}
            if (!sResumed.isEmpty()) {
                sMain.postDelayed(this, sHasConnectedFrag ? 1400L : 2600L);
            }
        }
    };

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
                        @Override
                        public void onActivityResumed(Activity a) {
                            sResumed.add(a);
                            sHasConnectedFrag = refreshVisibleFragments();
                            if (sHasConnectedFrag) fetchAsync();
                            sMain.removeCallbacks(sPoll);
                            sMain.postDelayed(sPoll, 450L);
                        }
                        @Override
                        public void onActivityPaused(Activity a) {
                            sResumed.remove(a);
                            if (sResumed.isEmpty()) sMain.removeCallbacks(sPoll);
                        }
                        @Override public void onActivityStopped(Activity a) {}
                        @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
                        @Override public void onActivityDestroyed(Activity a) { sResumed.remove(a); }
                    });
                    collectExistingResumed();
                    if (!sResumed.isEmpty()) sMain.postDelayed(sPoll, 350L);
                    Log.i(TAG, "PenSettingsHook installed in " + app.getPackageName());
                } catch (Throwable t) {
                    Log.e(TAG, "PenSettingsHook install failed", t);
                }
            }
        });
    }

    private static void fetchAsync() {
        sIo.execute(new Runnable() {
            @Override
            public void run() {
                JSONObject st = httpJson("GET", "/status", null);
                if (st != null && st.optBoolean("ok", false)) {
                    sStatus = st;
                    sMain.post(new Runnable() {
                        @Override public void run() { refreshVisibleFragments(); }
                    });
                }
            }
        });
    }

    private static boolean refreshVisibleFragments() {
        boolean found = false;
        for (Activity act : new ArrayList<>(sResumed)) {
            if (act == null || act.isFinishing() || act.isDestroyed()) continue;
            try {
                List<Object> frags = collectFragments(act);
                for (Object frag : frags) {
                    if (frag == null) continue;
                    Boolean added = (Boolean) callNoArg(frag, "isAdded");
                    Boolean vis = (Boolean) callNoArg(frag, "isVisible");
                    if (added == null || !added || vis == null || !vis) continue;
                    String cn = frag.getClass().getName();
                    if (cn.contains("ConnectedDeviceDashboardFragment")
                            || cn.contains("AdvancedConnectedDeviceDashboardFragment")
                            || cn.contains("TopLevelSettings")) {
                        found = true;
                        injectIntoFragment(act, frag, cn.contains("TopLevelSettings"));
                    }
                }
            } catch (Throwable ignored) {}
        }
        return found;
    }

    private static void injectIntoFragment(final Activity act, final Object frag, boolean isTopLevel) {
        try {
            ClassLoader cl = act.getClassLoader();
            Object screen = callNoArg(frag, "getPreferenceScreen");
            if (screen == null) return;
            Context prefCtx = (Context) callNoArg(screen, "getContext");
            if (prefCtx == null) prefCtx = act;

            JSONObject st = sStatus;
            JSONObject cfg = st != null ? st.optJSONObject("config") : null;
            String summary = buildSummary(st, cfg);

            if (isTopLevel) {
                Object entry = callOneArg(screen, "findPreference", CharSequence.class, KEY_ENTRY);
                if (entry == null) {
                    Class<?> prefCls = cl.loadClass("androidx.preference.Preference");
                    entry = newPref(prefCls, prefCtx);
                    callOneArg(entry, "setKey", String.class, KEY_ENTRY);
                    callOneArg(entry, "setTitle", CharSequence.class, "Xiaomi Focus Pen");
                    callOneArg(entry, "setOrder", int.class, -55);
                    callOneArg(entry, "setIconSpaceReserved", boolean.class, true);
                    attachLaunchClick(cl, act, entry);
                    Method add = findMethodByArity(screen.getClass(), "addPreference", 1);
                    if (add != null) add.invoke(screen, entry);
                    Log.i(TAG, "Injected Xiaomi Focus Pen entry into TopLevelSettings");
                }
                callOneArg(entry, "setSummary", CharSequence.class, summary);
                return;
            }

            Object cat = callOneArg(screen, "findPreference", CharSequence.class, KEY_CAT);
            if (cat == null) {
                Class<?> catCls = cl.loadClass("androidx.preference.PreferenceCategory");
                cat = newPref(catCls, prefCtx);
                callOneArg(cat, "setKey", String.class, KEY_CAT);
                callOneArg(cat, "setTitle", CharSequence.class, "Xiaomi Focus Pen");
                callOneArg(cat, "setOrder", int.class, 1);
                callOneArg(cat, "setIconSpaceReserved", boolean.class, false);
                Method add = findMethodByArity(screen.getClass(), "addPreference", 1);
                if (add != null) add.invoke(screen, cat);
                Log.i(TAG, "Injected Xiaomi Focus Pen category into Connected devices");
            }

            Object entry = callOneArg(cat, "findPreference", CharSequence.class, KEY_ENTRY);
            if (entry == null) {
                Class<?> prefCls = cl.loadClass("androidx.preference.Preference");
                entry = newPref(prefCls, prefCtx);
                callOneArg(entry, "setKey", String.class, KEY_ENTRY);
                callOneArg(entry, "setTitle", CharSequence.class, "Xiaomi Focus Pen Settings");
                callOneArg(entry, "setOrder", int.class, 1);
                callOneArg(entry, "setIconSpaceReserved", boolean.class, false);
                attachLaunchClick(cl, act, entry);
                Method add = findMethodByArity(cat.getClass(), "addPreference", 1);
                if (add != null) add.invoke(cat, entry);
            }
            callOneArg(entry, "setSummary", CharSequence.class, summary);

            Object sw = callOneArg(cat, "findPreference", CharSequence.class, KEY_SMART_CHG);
            int stopPct = cfg != null ? cfg.optInt("chargeStopPct", 80) : 80;
            int startPct = cfg != null ? cfg.optInt("chargeStartPct", 50) : 50;
            if (sw == null) {
                Class<?> swCls = loadSwitchClass(cl);
                sw = newPref(swCls, prefCtx);
                callOneArg(sw, "setKey", String.class, KEY_SMART_CHG);
                callOneArg(sw, "setTitle", CharSequence.class, "Smart Charging Protection");
                callOneArg(sw, "setOrder", int.class, 2);
                callOneArg(sw, "setIconSpaceReserved", boolean.class, false);
                callOneArg(sw, "setPersistent", boolean.class, false);

                Class<?> lCls = cl.loadClass("androidx.preference.Preference$OnPreferenceChangeListener");
                Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{lCls}, new InvocationHandler() {
                    @Override
                    public Object invoke(Object p, Method m, Object[] args) {
                        if ("onPreferenceChange".equals(m.getName()) && args != null && args.length >= 2) {
                            final boolean nv = Boolean.TRUE.equals(args[1]);
                            sIo.execute(new Runnable() {
                                @Override public void run() {
                                    try {
                                        JSONObject req = new JSONObject();
                                        req.put("smartCharging", nv);
                                        JSONObject res = httpJson("POST", "/config", req);
                                        if (res != null && res.optBoolean("ok", false)) sStatus = res;
                                    } catch (Throwable ignored) {}
                                }
                            });
                            return Boolean.TRUE;
                        }
                        return Boolean.FALSE;
                    }
                });
                Method setL = findMethodByArity(sw.getClass(), "setOnPreferenceChangeListener", 1);
                if (setL != null) setL.invoke(sw, proxy);
                Method add = findMethodByArity(cat.getClass(), "addPreference", 1);
                if (add != null) add.invoke(cat, sw);
            }
            callOneArg(sw, "setSummary", CharSequence.class,
                    "Stop at " + stopPct + "% • Resume below " + startPct + "% to prevent overcharge");
            boolean curSmart = cfg == null || cfg.optBoolean("smartCharging", true);
            Boolean checked = (Boolean) callNoArg(sw, "isChecked");
            if (checked == null || checked != curSmart) {
                callOneArg(sw, "setChecked", boolean.class, curSmart);
            }
        } catch (Throwable t) {
            Log.w(TAG, "injectIntoFragment error", t);
        }
    }

    private static void attachLaunchClick(ClassLoader cl, final Activity act, Object pref) throws Exception {
        Class<?> clickCls = cl.loadClass("androidx.preference.Preference$OnPreferenceClickListener");
        Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{clickCls}, new InvocationHandler() {
            @Override
            public Object invoke(Object p, Method m, Object[] args) {
                if ("onPreferenceClick".equals(m.getName())) {
                    try {
                        Intent it = new Intent();
                        it.setClassName("com.muyu.focuspen", "com.muyu.focuspen.MainActivity");
                        it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        act.startActivity(it);
                    } catch (Throwable ignored) {}
                    return Boolean.TRUE;
                }
                return Boolean.FALSE;
            }
        });
        Method setC = findMethodByArity(pref.getClass(), "setOnPreferenceClickListener", 1);
        if (setC != null) setC.invoke(pref, proxy);
    }

    private static String buildSummary(JSONObject st, JSONObject cfg) {
        if (st == null || !st.optBoolean("ok", false)) {
            return "Laser Pointer, Spotlight, Partial Screenshot, Smart Charging & Firmware";
        }
        int soc = st.optInt("soc", -1);
        boolean docked = st.optBoolean("docked", false);
        boolean charging = st.optBoolean("charging", false);
        boolean paused = st.optBoolean("smartChargePaused", false);
        String mode = cfg != null ? cfg.optString("holdMode", "laser") : "laser";
        String mLbl = "laser".equals(mode) ? "Laser Pointer"
                : ("spotlight".equals(mode) ? "Spotlight"
                   : ("highlighter".equals(mode) ? "Highlighter" : "Air Mouse"));
        String pct = (soc >= 0 && soc <= 100) ? (soc + "%") : "";
        String state = paused ? "Smart Charge Paused" : (charging ? "Charging" : (docked ? "Docked" : "Ready"));
        return (pct.isEmpty() ? state : (pct + " • " + state)) + " • " + mLbl;
    }

    private static JSONObject httpJson(String method, String path, JSONObject body) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(BASE_URL + path).openConnection();
            c.setRequestMethod(method);
            c.setConnectTimeout(1000);
            c.setReadTimeout(1500);
            if (body != null) {
                c.setDoOutput(true);
                byte[] b = body.toString().getBytes(StandardCharsets.UTF_8);
                c.setRequestProperty("Content-Type", "application/json");
                c.setFixedLengthStreamingMode(b.length);
                try (OutputStream os = c.getOutputStream()) { os.write(b); }
            }
            StringBuilder sb = new StringBuilder();
            try (BufferedReader br = new BufferedReader(new InputStreamReader(c.getInputStream(), StandardCharsets.UTF_8))) {
                String line;
                while ((line = br.readLine()) != null) sb.append(line);
            }
            return new JSONObject(sb.toString());
        } catch (Throwable ignored) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    private static void collectExistingResumed() {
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
                    Field pf = rec.getClass().getDeclaredField("paused");
                    pf.setAccessible(true);
                    if (act instanceof Activity && !Boolean.TRUE.equals(pf.get(rec))) {
                        sResumed.add((Activity) act);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static List<Object> collectFragments(Activity act) {
        List<Object> out = new ArrayList<>();
        try {
            Object fm = callNoArg(act, "getSupportFragmentManager");
            if (fm != null) collectFragsRec(fm, out, 0);
        } catch (Throwable ignored) {}
        return out;
    }

    private static void collectFragsRec(Object fm, List<Object> out, int depth) {
        if (fm == null || depth > 4) return;
        Object list = callNoArg(fm, "getFragments");
        if (!(list instanceof List)) return;
        for (Object f : (List<?>) list) {
            if (f == null) continue;
            out.add(f);
            Object cfm = callNoArg(f, "getChildFragmentManager");
            if (cfm != null) collectFragsRec(cfm, out, depth + 1);
        }
    }

    private static Class<?> loadSwitchClass(ClassLoader cl) throws Exception {
        try { return cl.loadClass("androidx.preference.SwitchPreferenceCompat"); }
        catch (Throwable ignored) { return cl.loadClass("androidx.preference.SwitchPreference"); }
    }

    private static Object newPref(Class<?> cls, Context ctx) throws Exception {
        Constructor<?> c = cls.getConstructor(Context.class);
        return c.newInstance(ctx);
    }

    private static Object callNoArg(Object obj, String name) {
        if (obj == null) return null;
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                return m.invoke(obj);
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable t) { return null; }
            c = c.getSuperclass();
        }
        return null;
    }

    private static Object callOneArg(Object obj, String name, Class<?> pType, Object arg) {
        if (obj == null) return null;
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                Method m = c.getDeclaredMethod(name, pType);
                m.setAccessible(true);
                return m.invoke(obj, arg);
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable t) { return null; }
            c = c.getSuperclass();
        }
        return null;
    }

    private static Method findMethodByArity(Class<?> cls, String name, int arity) {
        Class<?> c = cls;
        while (c != null) {
            for (Method m : c.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterTypes().length == arity) {
                    m.setAccessible(true);
                    return m;
                }
            }
            c = c.getSuperclass();
        }
        return null;
    }
}
