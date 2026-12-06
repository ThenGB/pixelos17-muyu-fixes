package com.muyu.audiorouter.settings;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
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
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-Zygisk Android Settings -> Sound & vibration Integration for Muyu Audio Router.
 * Injects:
 *  - Native Multi Audio Focus toggle (synced 2-way with MuyuAudioRouterd & MuyuAudioRouter)
 *  - Live inline Per-App Volume SeekBarPreferences for active/configured apps
 *  - Interactive Per-App Volume & Output Device Mixer dialog
 *  - Quick shortcut to Muyu Audio Router app
 */
public final class SoundSettingsHook {
    private static final String TAG = "MuyuAudioSettings";
    private static final String DAEMON_BASE = "http://127.0.0.1:47621";

    private static final String KEY_CATEGORY = "muyu_sound_category";
    private static final String KEY_MULTI_FOCUS = "muyu_multi_audio_focus";
    private static final String KEY_AUTO_BP = "muyu_auto_bit_perfect";
    private static final String KEY_MIXER_DIALOG = "muyu_per_app_mixer_dialog";
    private static final String KEY_OPEN_ROUTER = "muyu_open_audio_router";
    private static final String KEY_APP_VOL_PREFIX = "muyu_app_vol_";

    private static final AtomicBoolean sInstalled = new AtomicBoolean(false);
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static final ExecutorService sIo = Executors.newFixedThreadPool(2);
    private static final Set<Activity> sResumedActivities =
            Collections.newSetFromMap(new WeakHashMap<Activity, Boolean>());

    private static volatile JSONObject sLatestMixer = null;
    private static volatile long sLastFetchMs = 0L;
    private static volatile boolean sFetching = false;

    private static volatile boolean sLastHadSoundFrag = false;

    private static final Runnable sPollRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                boolean hasSoundFrag = refreshVisibleSoundFragments();
                sLastHadSoundFrag = hasSoundFrag;
                if (hasSoundFrag) {
                    triggerAsyncFetchIfNeeded(false);
                }
            } catch (Throwable t) {
                Log.w(TAG, "poll error", t);
            }
            if (!sResumedActivities.isEmpty()) {
                sMain.postDelayed(this, sLastHadSoundFrag ? 950L : 2500L);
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
                    installOnMain(app);
                    Log.i(TAG, "SoundSettingsHook installed in " + app.getPackageName());
                } catch (Throwable t) {
                    Log.e(TAG, "Failed to install SoundSettingsHook", t);
                }
            }
        });
    }

    private static void installOnMain(final Application app) {
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(Activity a, Bundle b) {}
            @Override public void onActivityStarted(Activity a) {}
            @Override
            public void onActivityResumed(Activity a) {
                sResumedActivities.add(a);
                if (refreshVisibleSoundFragments()) {
                    sLastHadSoundFrag = true;
                    triggerAsyncFetchIfNeeded(true);
                    scheduleBurst();
                } else {
                    sLastHadSoundFrag = false;
                }
                sMain.removeCallbacks(sPollRunnable);
                sMain.postDelayed(sPollRunnable, sLastHadSoundFrag ? 800L : 1500L);
            }
            @Override
            public void onActivityPaused(Activity a) {
                sResumedActivities.remove(a);
                if (sResumedActivities.isEmpty()) {
                    sMain.removeCallbacks(sPollRunnable);
                }
            }
            @Override public void onActivityStopped(Activity a) {}
            @Override public void onActivitySaveInstanceState(Activity a, Bundle out) {}
            @Override
            public void onActivityDestroyed(Activity a) {
                sResumedActivities.remove(a);
            }
        });

        collectExistingResumedActivities();
        if (!sResumedActivities.isEmpty()) {
            triggerAsyncFetchIfNeeded(true);
            scheduleBurst();
            sMain.removeCallbacks(sPollRunnable);
            sMain.postDelayed(sPollRunnable, 800);
        }
    }

    private static void scheduleBurst() {
        sMain.post(new Runnable() { @Override public void run() { refreshVisibleSoundFragments(); } });
        sMain.postDelayed(new Runnable() { @Override public void run() { refreshVisibleSoundFragments(); } }, 300);
        sMain.postDelayed(new Runnable() { @Override public void run() { refreshVisibleSoundFragments(); } }, 900);
    }

    private static void triggerAsyncFetchIfNeeded(boolean force) {
        long now = System.currentTimeMillis();
        if (!force && (sFetching || (now - sLastFetchMs) < 700)) return;
        sFetching = true;
        sIo.execute(new Runnable() {
            @Override
            public void run() {
                try {
                    JSONObject res = httpRequest("GET", "/mixer", null);
                    if (res != null && res.optBoolean("ok", false)) {
                        sLatestMixer = res;
                        sLastFetchMs = System.currentTimeMillis();
                        sMain.post(new Runnable() {
                            @Override public void run() { refreshVisibleSoundFragments(); }
                        });
                    }
                } catch (Throwable ignored) {
                } finally {
                    sFetching = false;
                }
            }
        });
    }

    private static boolean refreshVisibleSoundFragments() {
        boolean foundSound = false;
        List<Activity> copy = new ArrayList<>(sResumedActivities);
        for (Activity activity : copy) {
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) continue;
            try {
                Method getSfm = findMethod(activity.getClass(), "getSupportFragmentManager");
                if (getSfm == null) continue;
                Object fm = getSfm.invoke(activity);
                if (fm == null) continue;
                List<Object> frags = new ArrayList<>();
                collectFragmentsRecursive(fm, frags);
                for (Object frag : frags) {
                    if (frag == null) continue;
                    Boolean added = (Boolean) callNoArg(frag, "isAdded");
                    Boolean vis = (Boolean) callNoArg(frag, "isVisible");
                    if (added == null || !added || vis == null || !vis) continue;
                    String cn = frag.getClass().getName();
                    if (cn.endsWith(".SoundSettings") || cn.contains("SoundSettings")) {
                        foundSound = true;
                        enhanceSoundSettingsFragment(activity, frag);
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "refreshVisibleSoundFragments error", t);
            }
        }
        return foundSound;
    }

    private static void enhanceSoundSettingsFragment(final Activity activity, final Object frag) {
        try {
            ClassLoader cl = activity.getClassLoader();
            Object screen = callNoArg(frag, "getPreferenceScreen");
            if (screen == null) return;

            Context prefCtx = (Context) callNoArg(screen, "getContext");
            if (prefCtx == null) prefCtx = activity;

            // Place immediately below volume_controls_category (right under Media/Ring/Alarm/Assistant volumes!)
            int catOrder = 1;
            try {
                Object volCat = callOneArg(screen, "findPreference", CharSequence.class, "volume_controls_category");
                Object patCat = callOneArg(screen, "findPreference", CharSequence.class, "sound_patterns_category");
                Integer vOrd = volCat != null ? (Integer) callNoArg(volCat, "getOrder") : null;
                Integer pOrd = patCat != null ? (Integer) callNoArg(patCat, "getOrder") : null;
                if (vOrd != null && vOrd >= -10000 && vOrd < 100000) {
                    catOrder = vOrd + 1;
                } else if (pOrd != null && pOrd > -10000 && pOrd < 100000) {
                    catOrder = pOrd - 1;
                }
            } catch (Throwable ignored) {}

            // 1. Ensure our PreferenceCategory exists
            Object cat = callOneArg(screen, "findPreference", CharSequence.class, KEY_CATEGORY);
            if (cat == null) {
                Class<?> catCls = cl.loadClass("androidx.preference.PreferenceCategory");
                cat = newPrefInstance(catCls, prefCtx);
                callOneArg(cat, "setKey", String.class, KEY_CATEGORY);
                callOneArg(cat, "setTitle", CharSequence.class, "Per-App Volume & Multi-Audio");
                callOneArg(cat, "setOrder", int.class, catOrder);
                callOneArg(cat, "setIconSpaceReserved", boolean.class, false);
                Method addPref = findMethodByNameAndArity(screen.getClass(), "addPreference", 1);
                if (addPref != null) addPref.invoke(screen, cat);
                Log.i(TAG, "Injected Per-App Volume & Multi-Audio category into SoundSettings at order=" + catOrder);
            }

            JSONObject mixer = sLatestMixer;
            boolean mafEnabled = mixer != null && mixer.optBoolean("multiAudioFocus", false);
            JSONArray apps = mixer != null ? mixer.optJSONArray("apps") : null;

            // 2. Multi Audio Focus SwitchPreferenceCompat
            Object mafPref = callOneArg(cat, "findPreference", CharSequence.class, KEY_MULTI_FOCUS);
            if (mafPref == null) {
                Class<?> swCls = loadSwitchPrefClass(cl);
                mafPref = newPrefInstance(swCls, prefCtx);
                callOneArg(mafPref, "setKey", String.class, KEY_MULTI_FOCUS);
                callOneArg(mafPref, "setTitle", CharSequence.class, "Multi Audio Focus");
                callOneArg(mafPref, "setSummary", CharSequence.class,
                        "Play multiple apps simultaneously without pausing each other");
                callOneArg(mafPref, "setOrder", int.class, 1);
                callOneArg(mafPref, "setIconSpaceReserved", boolean.class, false);
                callOneArg(mafPref, "setPersistent", boolean.class, false);

                Class<?> changeListenerCls = cl.loadClass("androidx.preference.Preference$OnPreferenceChangeListener");
                Object changeProxy = Proxy.newProxyInstance(cl, new Class<?>[]{changeListenerCls}, new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("onPreferenceChange".equals(method.getName()) && args != null && args.length >= 2) {
                            final boolean newVal = Boolean.TRUE.equals(args[1]);
                            sIo.execute(new Runnable() {
                                @Override
                                public void run() {
                                    try {
                                        JSONObject req = new JSONObject();
                                        req.put("enabled", newVal);
                                        httpRequest("POST", "/set_multi_audio_focus", req.toString());
                                        triggerAsyncFetchIfNeeded(true);
                                    } catch (Throwable ignored) {}
                                }
                            });
                            return Boolean.TRUE;
                        }
                        return Boolean.FALSE;
                    }
                });
                Method setChange = findMethodByNameAndArity(mafPref.getClass(), "setOnPreferenceChangeListener", 1);
                if (setChange != null) setChange.invoke(mafPref, changeProxy);

                Method addPref = findMethodByNameAndArity(cat.getClass(), "addPreference", 1);
                if (addPref != null) addPref.invoke(cat, mafPref);
            }
            Boolean curChecked = (Boolean) callNoArg(mafPref, "isChecked");
            if (curChecked == null || curChecked != mafEnabled) {
                callOneArg(mafPref, "setChecked", boolean.class, mafEnabled);
            }

            // 2b. Auto True Bit-Perfect SwitchPreferenceCompat (synced 2-way with daemon!)
            JSONObject telObj = mixer != null ? mixer.optJSONObject("telemetry") : null;
            boolean autoBpEnabled = telObj != null ? telObj.optBoolean("autoBitPerfect", true) : true;
            String bpStatus = telObj != null ? telObj.optString("bitPerfectStatus", "READY") : "READY";
            String activeFx = telObj != null ? telObj.optString("activeEffect", "") : "";
            Object bpPref = callOneArg(cat, "findPreference", CharSequence.class, KEY_AUTO_BP);
            if (bpPref == null) {
                Class<?> swCls = loadSwitchPrefClass(cl);
                bpPref = newPrefInstance(swCls, prefCtx);
                callOneArg(bpPref, "setKey", String.class, KEY_AUTO_BP);
                callOneArg(bpPref, "setTitle", CharSequence.class, "Auto True Bit-Perfect");
                callOneArg(bpPref, "setOrder", int.class, 2);
                callOneArg(bpPref, "setIconSpaceReserved", boolean.class, false);
                callOneArg(bpPref, "setPersistent", boolean.class, false);

                Class<?> changeListenerCls = cl.loadClass("androidx.preference.Preference$OnPreferenceChangeListener");
                Object bpProxy = Proxy.newProxyInstance(cl, new Class<?>[]{changeListenerCls}, new InvocationHandler() {
                    @Override
                    public Object invoke(Object proxy, Method method, Object[] args) {
                        if ("onPreferenceChange".equals(method.getName()) && args != null && args.length >= 2) {
                            final boolean newVal = Boolean.TRUE.equals(args[1]);
                            sIo.execute(new Runnable() {
                                @Override public void run() {
                                    try {
                                        JSONObject req = new JSONObject();
                                        req.put("enabled", newVal);
                                        httpRequest("POST", "/set_auto_bit_perfect", req.toString());
                                        triggerAsyncFetchIfNeeded(true);
                                    } catch (Throwable ignored) {}
                                }
                            });
                            return Boolean.TRUE;
                        }
                        return Boolean.FALSE;
                    }
                });
                Method setChange = findMethodByNameAndArity(bpPref.getClass(), "setOnPreferenceChangeListener", 1);
                if (setChange != null) setChange.invoke(bpPref, bpProxy);
                Method addPref = findMethodByNameAndArity(cat.getClass(), "addPreference", 1);
                if (addPref != null) addPref.invoke(cat, bpPref);
            }
            String bpSum = "Matches USB DAC (384 kHz) & BT (aptX/LDAC/LHDC) to each song • " + bpStatus
                    + (!activeFx.isEmpty() ? (" • ✦ " + activeFx) : "");
            callOneArg(bpPref, "setSummary", CharSequence.class, bpSum);
            Boolean curBpChecked = (Boolean) callNoArg(bpPref, "isChecked");
            if (curBpChecked == null || curBpChecked != autoBpEnabled) {
                callOneArg(bpPref, "setChecked", boolean.class, autoBpEnabled);
            }

            // 3. Inline SeekBarPreferences for active / configured apps directly inside Sound Settings!
            Set<String> activeKeys = new HashSet<>();
            int appOrder = 10;
            if (apps != null) {
                for (int i = 0; i < apps.length() && i < 6; i++) {
                    JSONObject appObj = apps.optJSONObject(i);
                    if (appObj == null) continue;
                    final String pkg = appObj.optString("pkg", "");
                    if (pkg.isEmpty()) continue;
                    String label = appObj.optString("label", pkg);
                    boolean playing = appObj.optBoolean("playing", false);
                    int volPct = appObj.optInt("volumePct", 100);
                    boolean muted = appObj.optBoolean("muted", false);
                    String outName = appObj.optString("outName", "Default");
                    String key = KEY_APP_VOL_PREFIX + pkg;
                    activeKeys.add(key);

                    String title = label + (playing ? " (Playing)" : "");
                    int shownVal = muted ? 0 : volPct;
                    String summary = (muted ? "Muted" : (shownVal + "%"))
                            + (!"Default".equals(outName) && !outName.isEmpty()
                                ? (" • Output: " + shortDevLabel(outName)) : " • Default output");

                    Object sbPref = callOneArg(cat, "findPreference", CharSequence.class, key);
                    if (sbPref == null) {
                        Class<?> sbCls = cl.loadClass("com.android.settingslib.widget.SliderPreference");
                        sbPref = newPrefInstance(sbCls, prefCtx);
                        callOneArg(sbPref, "setKey", String.class, key);
                        callOneArg(sbPref, "setOrder", int.class, appOrder);
                        callOneArg(sbPref, "setMin", int.class, 0);
                        callOneArg(sbPref, "setMax", int.class, 100);
                        callOneArg(sbPref, "setUpdatesContinuously", boolean.class, true);
                        callOneArg(sbPref, "setIconSpaceReserved", boolean.class, false);
                        callOneArg(sbPref, "setPersistent", boolean.class, false);

                        final Object finalSbPref = sbPref;
                        final String finalOutSuffix = (!"Default".equals(outName) && !outName.isEmpty())
                                ? (" • Output: " + shortDevLabel(outName)) : " • Default output";
                        Class<?> changeListenerCls = cl.loadClass("androidx.preference.Preference$OnPreferenceChangeListener");
                        Object sbProxy = Proxy.newProxyInstance(cl, new Class<?>[]{changeListenerCls}, new InvocationHandler() {
                            @Override
                            public Object invoke(Object proxy, Method method, Object[] args) {
                                if ("onPreferenceChange".equals(method.getName()) && args != null && args.length >= 2) {
                                    final int newVol = (args[1] instanceof Number) ? ((Number) args[1]).intValue() : 100;
                                    callOneArg(finalSbPref, "setSummary", CharSequence.class,
                                            (newVol == 0 ? "Muted" : (newVol + "%")) + finalOutSuffix);
                                    sIo.execute(new Runnable() {
                                        @Override
                                        public void run() {
                                            try {
                                                JSONObject req = new JSONObject();
                                                req.put("pkg", pkg);
                                                req.put("volumePct", newVol);
                                                req.put("muted", newVol == 0);
                                                httpRequest("POST", "/set_app_volume", req.toString());
                                            } catch (Throwable ignored) {}
                                        }
                                    });
                                    return Boolean.TRUE;
                                }
                                return Boolean.FALSE;
                            }
                        });
                        Method setChange = findMethodByNameAndArity(sbPref.getClass(), "setOnPreferenceChangeListener", 1);
                        if (setChange != null) setChange.invoke(sbPref, sbProxy);

                        Method addPref = findMethodByNameAndArity(cat.getClass(), "addPreference", 1);
                        if (addPref != null) addPref.invoke(cat, sbPref);
                    }
                    callOneArg(sbPref, "setTitle", CharSequence.class, title);
                    callOneArg(sbPref, "setSummary", CharSequence.class, summary);
                    callOneArg(sbPref, "setOrder", int.class, appOrder++);
                    Integer curVal = (Integer) callNoArg(sbPref, "getValue");
                    if (curVal == null || Math.abs(curVal - shownVal) >= 2) {
                        callOneArg(sbPref, "setValue", int.class, shownVal);
                    }
                }
            }

            // Remove stale app SeekBarPreferences no longer in mixer
            removeStaleAppPrefs(cat, activeKeys);

            // 4. Per-App Volume & Output Device Mixer Dialog entry
            Object mixerPref = callOneArg(cat, "findPreference", CharSequence.class, KEY_MIXER_DIALOG);
            if (mixerPref == null) {
                Class<?> prefCls = cl.loadClass("androidx.preference.Preference");
                mixerPref = newPrefInstance(prefCls, prefCtx);
                callOneArg(mixerPref, "setKey", String.class, KEY_MIXER_DIALOG);
                callOneArg(mixerPref, "setTitle", CharSequence.class, "Per-App Volume & Output Mixer");
                callOneArg(mixerPref, "setOrder", int.class, 40);
                callOneArg(mixerPref, "setIconSpaceReserved", boolean.class, false);
                bindClick(cl, mixerPref, new Runnable() {
                    @Override
                    public void run() {
                        showPerAppMixerDialog(activity);
                    }
                });
                Method addPref = findMethodByNameAndArity(cat.getClass(), "addPreference", 1);
                if (addPref != null) addPref.invoke(cat, mixerPref);
            }
            String mixerSummary = buildMixerSummary(apps);
            callOneArg(mixerPref, "setSummary", CharSequence.class, mixerSummary);

            // 5. Open Muyu Audio Router shortcut (with live pipeline & Dolby summary)
            Object routerPref = callOneArg(cat, "findPreference", CharSequence.class, KEY_OPEN_ROUTER);
            if (routerPref == null) {
                Class<?> prefCls = cl.loadClass("androidx.preference.Preference");
                routerPref = newPrefInstance(prefCls, prefCtx);
                callOneArg(routerPref, "setKey", String.class, KEY_OPEN_ROUTER);
                callOneArg(routerPref, "setTitle", CharSequence.class, "Audio Device Router");
                callOneArg(routerPref, "setOrder", int.class, 45);
                callOneArg(routerPref, "setIconSpaceReserved", boolean.class, false);
                bindClick(cl, routerPref, new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Intent i = activity.getPackageManager().getLaunchIntentForPackage("com.muyu.audiorouter");
                            if (i != null) {
                                i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                activity.startActivity(i);
                            } else {
                                Toast.makeText(activity, "Audio Router app not installed", Toast.LENGTH_SHORT).show();
                            }
                        } catch (Throwable t) {
                            Toast.makeText(activity, "Failed to open Audio Router", Toast.LENGTH_SHORT).show();
                        }
                    }
                });
                Method addPref = findMethodByNameAndArity(cat.getClass(), "addPreference", 1);
                if (addPref != null) addPref.invoke(cat, routerPref);
            }
            if (telObj != null) {
                String devN = telObj.optString("activeDeviceName", "Built-in Speaker");
                String codN = telObj.optString("codecName", "PCM");
                int srHz = telObj.optInt("sampleRateHz", 48000);
                String srS = (srHz % 1000 == 0) ? (srHz / 1000) + " kHz" : String.format(java.util.Locale.US, "%.1f kHz", srHz / 1000.0);
                String rSum = devN + " • " + codN + " (" + srS + ")"
                        + (!activeFx.isEmpty() ? (" • ✦ " + activeFx) : "");
                callOneArg(routerPref, "setSummary", CharSequence.class, rSum);
            } else {
                callOneArg(routerPref, "setSummary", CharSequence.class,
                        "Speaker & mic selector, per-app profiles, codec & mic test studio");
            }
        } catch (Throwable t) {
            Log.w(TAG, "enhanceSoundSettingsFragment error", t);
        }
    }

    private static void removeStaleAppPrefs(Object cat, Set<String> keepKeys) {
        try {
            Integer cnt = (Integer) callNoArg(cat, "getPreferenceCount");
            if (cnt == null) return;
            Method getPref = findMethod(cat.getClass(), "getPreference", int.class);
            Method remPref = findMethodByNameAndArity(cat.getClass(), "removePreference", 1);
            if (getPref == null || remPref == null) return;
            List<Object> toRemove = new ArrayList<>();
            for (int i = 0; i < cnt; i++) {
                Object p = getPref.invoke(cat, i);
                if (p == null) continue;
                String k = (String) callNoArg(p, "getKey");
                if (k != null && k.startsWith(KEY_APP_VOL_PREFIX) && !keepKeys.contains(k)) {
                    toRemove.add(p);
                }
            }
            for (Object p : toRemove) remPref.invoke(cat, p);
        } catch (Throwable ignored) {}
    }

    private static String buildMixerSummary(JSONArray apps) {
        if (apps == null || apps.length() == 0) {
            return "Set individual app volumes, mute, or separate output devices";
        }
        StringBuilder sb = new StringBuilder();
        int shown = 0;
        for (int i = 0; i < apps.length() && shown < 3; i++) {
            JSONObject a = apps.optJSONObject(i);
            if (a == null) continue;
            if (shown > 0) sb.append(" • ");
            String lbl = a.optString("label", a.optString("pkg", ""));
            int v = a.optBoolean("muted", false) ? 0 : a.optInt("volumePct", 100);
            sb.append(lbl).append(" ").append(v).append("%");
            String out = a.optString("outName", "Default");
            if (!"Default".equals(out) && !out.isEmpty()) {
                sb.append(" (").append(shortDevLabel(out)).append(")");
            }
            shown++;
        }
        return sb.toString();
    }

    // =========================================================================
    // INTERACTIVE PER-APP VOLUME & OUTPUT DIALOG INSIDE SETTINGS
    // =========================================================================

    private static void showPerAppMixerDialog(final Activity activity) {
        sIo.execute(new Runnable() {
            @Override
            public void run() {
                final JSONObject mixer = httpRequest("GET", "/mixer", null);
                sMain.post(new Runnable() {
                    @Override
                    public void run() {
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        buildAndShowMixerDialog(activity, mixer);
                    }
                });
            }
        });
    }

    private static void buildAndShowMixerDialog(final Activity activity, JSONObject mixer) {
        if (mixer == null || !mixer.optBoolean("ok", false)) {
            Toast.makeText(activity, "MuyuAudioRouterd daemon not reachable", Toast.LENGTH_SHORT).show();
            return;
        }
        sLatestMixer = mixer;
        final JSONArray outputs = mixer.optJSONArray("outputs");
        final JSONArray apps = mixer.optJSONArray("apps");
        final JSONArray savedApps = mixer.optJSONArray("savedApps");

        ScrollView scroll = new ScrollView(activity);
        LinearLayout root = new LinearLayout(activity);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = dp(activity, 20);
        root.setPadding(p, dp(activity, 12), p, dp(activity, 12));
        scroll.addView(root);

        // Multi Audio Focus toggle row
        LinearLayout mafRow = new LinearLayout(activity);
        mafRow.setOrientation(LinearLayout.HORIZONTAL);
        mafRow.setGravity(Gravity.CENTER_VERTICAL);
        mafRow.setPadding(0, dp(activity, 4), 0, dp(activity, 12));
        TextView mafTxt = new TextView(activity);
        mafTxt.setText("Multi Audio Focus (Simultaneous Apps)");
        mafTxt.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        mafTxt.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        mafRow.addView(mafTxt, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));
        final Switch mafSw = new Switch(activity);
        mafSw.setChecked(mixer.optBoolean("multiAudioFocus", false));
        mafSw.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                final boolean on = mafSw.isChecked();
                sIo.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            JSONObject r = new JSONObject();
                            r.put("enabled", on);
                            httpRequest("POST", "/set_multi_audio_focus", r.toString());
                            triggerAsyncFetchIfNeeded(true);
                        } catch (Throwable ignored) {}
                    }
                });
            }
        });
        mafRow.addView(mafSw);
        root.addView(mafRow);

        if (apps == null || apps.length() == 0) {
            TextView empty = new TextView(activity);
            empty.setText("No apps actively playing audio right now.\nLive per-app volume sliders appear automatically while playing.");
            empty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            empty.setPadding(0, dp(activity, 8), 0, dp(activity, 10));
            root.addView(empty);
        } else {
            TextView hdrPlay = new TextView(activity);
            hdrPlay.setText("NOW PLAYING");
            hdrPlay.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
            hdrPlay.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            hdrPlay.setPadding(0, dp(activity, 4), 0, dp(activity, 4));
            root.addView(hdrPlay);
            for (int i = 0; i < apps.length(); i++) {
                JSONObject a = apps.optJSONObject(i);
                if (a == null) continue;
                root.addView(buildAppRow(activity, a, outputs));
            }
        }

        if (savedApps != null && savedApps.length() > 0) {
            boolean hasNonPlayingSaved = false;
            for (int i = 0; i < savedApps.length(); i++) {
                JSONObject sa = savedApps.optJSONObject(i);
                if (sa != null && !sa.optBoolean("playing", false)) {
                    if (!hasNonPlayingSaved) {
                        TextView hdrSaved = new TextView(activity);
                        hdrSaved.setText("SAVED PROFILES (NOT PLAYING)");
                        hdrSaved.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                        hdrSaved.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                        hdrSaved.setPadding(0, dp(activity, 12), 0, dp(activity, 4));
                        root.addView(hdrSaved);
                        hasNonPlayingSaved = true;
                    }
                    root.addView(buildAppRow(activity, sa, outputs));
                }
            }
        }

        AlertDialog.Builder b = new AlertDialog.Builder(activity)
                .setTitle("Per-App Volume & Output")
                .setView(scroll)
                .setPositiveButton("Done", new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int w) { triggerAsyncFetchIfNeeded(true); }
                })
                .setNeutralButton("Add App", new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface d, int w) {
                        showPickAppToAddDialog(activity, outputs);
                    }
                });
        b.show();
    }

    private static View buildAppRow(final Activity activity, JSONObject app, final JSONArray outputs) {
        final String pkg = app.optString("pkg", "");
        final String label = app.optString("label", pkg);
        final boolean playing = app.optBoolean("playing", false);
        int volPct = app.optInt("volumePct", 100);
        final boolean[] muted = new boolean[]{app.optBoolean("muted", false)};
        final String[] curOutName = new String[]{app.optString("outName", "Default")};

        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(0, dp(activity, 8), 0, dp(activity, 10));

        // Top line: App Name + Output Device Chip
        LinearLayout top = new LinearLayout(activity);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);

        TextView nameTv = new TextView(activity);
        nameTv.setText(label + (playing ? "  ● Playing" : ""));
        nameTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        nameTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        top.addView(nameTv, new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f));

        final TextView outChip = new TextView(activity);
        outChip.setText("Out: " + shortDevLabel(curOutName[0]) + " ▾");
        outChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        outChip.setPadding(dp(activity, 10), dp(activity, 4), dp(activity, 10), dp(activity, 4));
        GradientDrawable chipBg = new GradientDrawable();
        chipBg.setColor(0x226688FF);
        chipBg.setCornerRadius(dp(activity, 12));
        outChip.setBackground(chipBg);
        outChip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                showPickOutputForAppDialog(activity, pkg, label, outputs, new OutputPickedCb() {
                    @Override
                    public void onPicked(String newName) {
                        curOutName[0] = newName;
                        outChip.setText("Out: " + shortDevLabel(newName) + " ▾");
                    }
                });
            }
        });
        top.addView(outChip);
        box.addView(top);

        // Slider row: Thick Pill Slider + 1-Tap Mute/% pill
        LinearLayout sRow = new LinearLayout(activity);
        sRow.setOrientation(LinearLayout.HORIZONTAL);
        sRow.setGravity(Gravity.CENTER_VERTICAL);
        sRow.setPadding(0, dp(activity, 5), 0, 0);

        final int[] curVol = new int[]{volPct};
        final TextView pctTv = new TextView(activity);
        pctTv.setText(muted[0] ? "Muted" : (curVol[0] + "%"));
        pctTv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
        pctTv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
        pctTv.setMinWidth(dp(activity, 48));
        pctTv.setGravity(Gravity.CENTER);
        pctTv.setPadding(dp(activity, 8), dp(activity, 4), dp(activity, 8), dp(activity, 4));
        GradientDrawable pctBg = new GradientDrawable();
        pctBg.setColor(muted[0] ? 0x44EF4444 : 0x226688FF);
        pctBg.setCornerRadius(dp(activity, 12));
        pctTv.setBackground(pctBg);

        int accentCol = 0xFF7EA6FF;
        try {
            int aid = activity.getResources().getIdentifier("system_accent1_200", "color", "android");
            if (aid != 0) accentCol = activity.getResources().getColor(aid, null);
        } catch (Throwable ignored) {}

        final ThickPillSlider sb = new ThickPillSlider(activity, accentCol, dp(activity, 16));
        sb.setMax(100);
        sb.setProgress(muted[0] ? 0 : curVol[0]);
        sb.setOnValueChangeListener(new ThickPillSlider.OnValueChangeListener() {
            @Override
            public void onValueChanged(final int progress, boolean fromUser) {
                if (!fromUser) return;
                curVol[0] = progress;
                muted[0] = (progress == 0);
                pctTv.setText(muted[0] ? "Muted" : (progress + "%"));
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(muted[0] ? 0x44EF4444 : 0x226688FF);
                bg.setCornerRadius(dp(activity, 12));
                pctTv.setBackground(bg);
                sIo.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            JSONObject r = new JSONObject();
                            r.put("pkg", pkg);
                            r.put("volumePct", progress);
                            r.put("muted", progress == 0);
                            httpRequest("POST", "/set_app_volume", r.toString());
                        } catch (Throwable ignored) {}
                    }
                });
            }
            @Override public void onStopTracking() { triggerAsyncFetchIfNeeded(true); }
        });

        pctTv.setOnClickListener(new View.OnClickListener() {
            @Override public void onClick(View v) {
                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                muted[0] = !muted[0];
                if (!muted[0] && curVol[0] == 0) curVol[0] = 80;
                sb.setProgress(muted[0] ? 0 : curVol[0]);
                pctTv.setText(muted[0] ? "Muted" : (curVol[0] + "%"));
                GradientDrawable bg = new GradientDrawable();
                bg.setColor(muted[0] ? 0x44EF4444 : 0x226688FF);
                bg.setCornerRadius(dp(activity, 12));
                pctTv.setBackground(bg);
                final int sendVol = curVol[0];
                final boolean sendMute = muted[0];
                sIo.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            JSONObject r = new JSONObject();
                            r.put("pkg", pkg);
                            r.put("volumePct", sendVol);
                            r.put("muted", sendMute);
                            httpRequest("POST", "/set_app_volume", r.toString());
                            triggerAsyncFetchIfNeeded(true);
                        } catch (Throwable ignored) {}
                    }
                });
            }
        });

        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(0, dp(activity, 34), 1f);
        sbLp.rightMargin = dp(activity, 10);
        sRow.addView(sb, sbLp);
        sRow.addView(pctTv);
        box.addView(sRow);

        return box;
    }

    private interface OutputPickedCb {
        void onPicked(String newName);
    }

    private static void showPickOutputForAppDialog(final Activity activity, final String pkg,
                                                   String appLabel, final JSONArray outputs,
                                                   final OutputPickedCb cb) {
        final List<String> names = new ArrayList<>();
        final List<Integer> types = new ArrayList<>();
        final List<String> addrs = new ArrayList<>();
        names.add("Default (Follow Global)");
        types.add(0);
        addrs.add("");

        if (outputs != null) {
            for (int i = 0; i < outputs.length(); i++) {
                JSONObject d = outputs.optJSONObject(i);
                if (d == null) continue;
                int t = d.optInt("type", 0);
                if (t == 1 /* earpiece */) continue;
                names.add(d.optString("name", "Output"));
                types.add(t);
                addrs.add(d.optString("address", ""));
            }
        }

        new AlertDialog.Builder(activity)
                .setTitle("Output Device for " + appLabel)
                .setItems(names.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, final int which) {
                        final int selType = types.get(which);
                        final String selAddr = addrs.get(which);
                        final String selName = (selType == 0) ? "Default" : names.get(which);
                        if (cb != null) cb.onPicked(selName);
                        sIo.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    JSONObject r = new JSONObject();
                                    r.put("pkg", pkg);
                                    r.put("outType", selType);
                                    r.put("outAddr", selAddr);
                                    r.put("outName", selName);
                                    httpRequest("POST", "/set_app_output", r.toString());
                                    triggerAsyncFetchIfNeeded(true);
                                } catch (Throwable ignored) {}
                            }
                        });
                    }
                })
                .show();
    }

    private static void showPickAppToAddDialog(final Activity activity, final JSONArray outputs) {
        PackageManager pm = activity.getPackageManager();
        Intent launch = new Intent(Intent.ACTION_MAIN);
        launch.addCategory(Intent.CATEGORY_LAUNCHER);
        List<android.content.pm.ResolveInfo> ris = pm.queryIntentActivities(launch, 0);
        final List<String> labels = new ArrayList<>();
        final List<String> pkgs = new ArrayList<>();
        List<String[]> pairs = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (android.content.pm.ResolveInfo ri : ris) {
            if (ri.activityInfo == null) continue;
            String pkg = ri.activityInfo.packageName;
            if (!seen.add(pkg) || "com.muyu.audiorouter".equals(pkg)) continue;
            CharSequence l = ri.loadLabel(pm);
            pairs.add(new String[]{l != null ? l.toString() : pkg, pkg});
        }
        Collections.sort(pairs, new Comparator<String[]>() {
            @Override public int compare(String[] a, String[] b) { return a[0].compareToIgnoreCase(b[0]); }
        });
        for (String[] pair : pairs) { labels.add(pair[0]); pkgs.add(pair[1]); }

        new AlertDialog.Builder(activity)
                .setTitle("Add App to Volume & Output Mixer")
                .setItems(labels.toArray(new String[0]), new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        final String pkg = pkgs.get(which);
                        final String lbl = labels.get(which);
                        sIo.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    JSONObject r = new JSONObject();
                                    r.put("pkg", pkg);
                                    r.put("volumePct", 80);
                                    r.put("muted", false);
                                    httpRequest("POST", "/set_app_volume", r.toString());
                                    showPerAppMixerDialog(activity);
                                } catch (Throwable ignored) {}
                            }
                        });
                        Toast.makeText(activity, "Added " + lbl + " (80%)", Toast.LENGTH_SHORT).show();
                    }
                })
                .show();
    }

    // =========================================================================
    // HELPERS
    // =========================================================================

    private static Object newPrefInstance(Class<?> cls, Context ctx) throws Exception {
        try {
            return cls.getConstructor(Context.class).newInstance(ctx);
        } catch (NoSuchMethodException e) {
            return cls.getConstructor(Context.class, android.util.AttributeSet.class).newInstance(ctx, null);
        }
    }

    private static Class<?> loadSwitchPrefClass(ClassLoader cl) throws ClassNotFoundException {
        try {
            return cl.loadClass("androidx.preference.SwitchPreferenceCompat");
        } catch (ClassNotFoundException e) {
            return cl.loadClass("androidx.preference.SwitchPreference");
        }
    }

    private static void bindClick(ClassLoader cl, Object pref, final Runnable action) {
        try {
            Class<?> clickCls = cl.loadClass("androidx.preference.Preference$OnPreferenceClickListener");
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{clickCls}, new InvocationHandler() {
                @Override
                public Object invoke(Object p, Method m, Object[] args) {
                    if ("onPreferenceClick".equals(m.getName())) {
                        action.run();
                        return Boolean.TRUE;
                    }
                    return Boolean.FALSE;
                }
            });
            Method setClick = findMethodByNameAndArity(pref.getClass(), "setOnPreferenceClickListener", 1);
            if (setClick != null) setClick.invoke(pref, proxy);
        } catch (Throwable ignored) {}
    }

    private static String shortDevLabel(String full) {
        if (full == null || full.isEmpty() || "Default".equalsIgnoreCase(full) || full.startsWith("Follow")) {
            return "Default";
        }
        if (full.contains("Speaker")) return "Speaker";
        if (full.contains("USB")) return "USB DAC";
        int p = full.indexOf(" (");
        if (p > 0) return full.substring(0, Math.min(p, 14));
        return full.length() > 14 ? full.substring(0, 14) : full;
    }

    private static JSONObject httpRequest(String method, String path, String body) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(DAEMON_BASE + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(1500);
            conn.setReadTimeout(2000);
            conn.setRequestMethod(method);
            if (body != null) {
                conn.setDoOutput(true);
                conn.setRequestProperty("Content-Type", "application/json");
                byte[] b = body.getBytes(StandardCharsets.UTF_8);
                conn.setFixedLengthStreamingMode(b.length);
                try (OutputStream os = conn.getOutputStream()) {
                    os.write(b);
                }
            }
            InputStream is = conn.getInputStream();
            ByteArrayOutputStream baos = new ByteArrayOutputStream();
            byte[] buf = new byte[4096];
            int n;
            while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
            is.close();
            return new JSONObject(new String(baos.toByteArray(), StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return null;
        } finally {
            if (conn != null) conn.disconnect();
        }
    }

    private static void collectExistingResumedActivities() {
        try {
            Class<?> atClass = Class.forName("android.app.ActivityThread");
            Object at = atClass.getDeclaredMethod("currentActivityThread").invoke(null);
            if (at == null) return;
            Field mActs = findField(atClass, "mActivities");
            if (mActs == null) return;
            Object mapObj = mActs.get(at);
            if (!(mapObj instanceof Map)) return;
            for (Object rec : ((Map<?, ?>) mapObj).values()) {
                if (rec == null) continue;
                Field pausedF = findField(rec.getClass(), "paused");
                Field actF = findField(rec.getClass(), "activity");
                if (pausedF != null && actF != null && !pausedF.getBoolean(rec)) {
                    Object act = actF.get(rec);
                    if (act instanceof Activity) sResumedActivities.add((Activity) act);
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void collectFragmentsRecursive(Object fm, List<Object> out) {
        try {
            Object listObj = callNoArg(fm, "getFragments");
            if (!(listObj instanceof List)) return;
            for (Object f : (List<?>) listObj) {
                if (f == null) continue;
                out.add(f);
                try {
                    Object childFm = callNoArg(f, "getChildFragmentManager");
                    if (childFm != null && childFm != fm) collectFragmentsRecursive(childFm, out);
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    private static int dp(Context ctx, int dp) {
        return Math.round(dp * ctx.getResources().getDisplayMetrics().density);
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... types) {
        Class<?> c = cls;
        while (c != null) {
            try {
                Method m = c.getDeclaredMethod(name, types);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {}
            c = c.getSuperclass();
        }
        return null;
    }

    private static Method findMethodByNameAndArity(Class<?> cls, String name, int arity) {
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

    private static Field findField(Class<?> cls, String name) {
        Class<?> c = cls;
        while (c != null) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) {}
            c = c.getSuperclass();
        }
        return null;
    }

    private static Object callNoArg(Object obj, String name) {
        if (obj == null) return null;
        Method m = findMethod(obj.getClass(), name);
        if (m == null) return null;
        try { return m.invoke(obj); } catch (Throwable ignored) { return null; }
    }

    private static Object callOneArg(Object obj, String name, Class<?> type, Object arg) {
        if (obj == null) return null;
        Method m = findMethod(obj.getClass(), name, type);
        if (m == null) return null;
        try { return m.invoke(obj, arg); } catch (Throwable ignored) { return null; }
    }

    /** High-craft thick expressive pill slider for Settings Mixer Dialog. */
    private static final class ThickPillSlider extends View {
        interface OnValueChangeListener {
            void onValueChanged(int value, boolean fromUser);
            void onStopTracking();
        }

        private final Paint mTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mGlossPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mThumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mTrackRect = new RectF();
        private final RectF mFillRect = new RectF();
        private final RectF mThumbRect = new RectF();
        private final Path mClipPath = new Path();
        private final float mDensity;
        private final float mBaseTrackH;
        private final int mAccent;
        private final int mAccentHi;

        private int mMax = 100;
        private int mProgress = 0;
        private float mVisualFrac = 0f;
        private boolean mDragging = false;
        private OnValueChangeListener mListener;

        ThickPillSlider(Context ctx, int accentColor, int trackHeightPx) {
            super(ctx);
            mDensity = ctx.getResources().getDisplayMetrics().density;
            mBaseTrackH = Math.max(12f * mDensity, trackHeightPx);
            mAccent = accentColor;
            int r = Math.min(255, Math.round(Color.red(accentColor) * 0.72f + 255f * 0.28f));
            int g = Math.min(255, Math.round(Color.green(accentColor) * 0.72f + 255f * 0.28f));
            int b = Math.min(255, Math.round(Color.blue(accentColor) * 0.72f + 255f * 0.28f));
            mAccentHi = Color.rgb(r, g, b);

            mTrackPaint.setStyle(Paint.Style.FILL);
            mTrackPaint.setColor(0x338899AA);
            mBorderPaint.setStyle(Paint.Style.STROKE);
            mBorderPaint.setStrokeWidth(Math.max(1f, 0.9f * mDensity));
            mBorderPaint.setColor(0x28FFFFFF);
            mFillPaint.setStyle(Paint.Style.FILL);
            mGlossPaint.setStyle(Paint.Style.FILL);
            mThumbPaint.setStyle(Paint.Style.FILL);
            mThumbPaint.setColor(0xEBFFFFFF);
        }

        void setMax(int max) { mMax = Math.max(1, max); invalidate(); }
        void setProgress(int p) {
            mProgress = Math.max(0, Math.min(mMax, p));
            mVisualFrac = mProgress / (float) mMax;
            invalidate();
        }
        void setOnValueChangeListener(OnValueChangeListener l) { mListener = l; }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int action = ev.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                mDragging = true;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                updateFromTouchX(ev.getX());
                return true;
            } else if (action == MotionEvent.ACTION_MOVE && mDragging) {
                updateFromTouchX(ev.getX());
                return true;
            } else if ((action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) && mDragging) {
                updateFromTouchX(ev.getX());
                mDragging = false;
                if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                invalidate();
                if (mListener != null) mListener.onStopTracking();
                return true;
            }
            return super.onTouchEvent(ev);
        }

        private void updateFromTouchX(float x) {
            float pad = 2f * mDensity;
            float w = Math.max(1f, getWidth() - pad * 2f);
            float frac = Math.max(0f, Math.min(1f, (x - pad) / w));
            mVisualFrac = frac;
            int next = Math.round(frac * mMax);
            if (next != mProgress) {
                boolean edge = (next == 0 || next == mMax);
                mProgress = next;
                if (edge) {
                    try { performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); } catch (Throwable ignored) {}
                }
                if (mListener != null) mListener.onValueChanged(mProgress, true);
            }
            invalidate();
        }

        @Override
        protected void onDraw(Canvas c) {
            int w = getWidth(), h = getHeight();
            if (w <= 4 || h <= 4) return;
            float padX = 2f * mDensity;
            float th = Math.min(mBaseTrackH + (mDragging ? 2.5f * mDensity : 0f), h - 4f * mDensity);
            float top = (h - th) * 0.5f;
            float r = th * 0.5f;

            mTrackRect.set(padX, top, w - padX, top + th);
            c.drawRoundRect(mTrackRect, r, r, mTrackPaint);

            float fillW = mTrackRect.width() * mVisualFrac;
            if (fillW > 1f) {
                c.save();
                mClipPath.reset();
                mClipPath.addRoundRect(mTrackRect, r, r, Path.Direction.CW);
                c.clipPath(mClipPath);
                float visW = Math.max(th, fillW);
                mFillRect.set(mTrackRect.left + fillW - visW, top, mTrackRect.left + fillW, top + th);
                mFillPaint.setShader(new LinearGradient(
                        mTrackRect.left, top, mTrackRect.left + Math.max(th, fillW), top + th,
                        mAccent, mAccentHi, Shader.TileMode.CLAMP));
                c.drawRoundRect(mFillRect, r, r, mFillPaint);

                mGlossPaint.setShader(new LinearGradient(
                        0f, top, 0f, top + th * 0.52f,
                        mDragging ? 0x4CFFFFFF : 0x34FFFFFF, Color.TRANSPARENT, Shader.TileMode.CLAMP));
                c.drawRect(mTrackRect.left, top, mTrackRect.left + fillW, top + th * 0.52f, mGlossPaint);

                if (fillW >= th * 0.72f) {
                    float handleW = (mDragging ? 3.8f : 3.0f) * mDensity;
                    float handleH = th * 0.54f;
                    float hx = mTrackRect.left + fillW - Math.max(handleW * 2.0f, th * 0.34f);
                    float hy = top + (th - handleH) * 0.5f;
                    mThumbRect.set(hx - handleW * 0.5f, hy, hx + handleW * 0.5f, hy + handleH);
                    c.drawRoundRect(mThumbRect, handleW * 0.5f, handleW * 0.5f, mThumbPaint);
                }
                c.restore();
            }
            c.drawRoundRect(mTrackRect, r, r, mBorderPaint);
        }
    }
}
