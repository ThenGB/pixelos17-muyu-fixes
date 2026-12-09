package com.muyu.focuspen.settings;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Log;
import android.widget.Toast;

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
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-Zygisk Native Android 17 Expressive Settings Integration for Xiaomi Focus Pen.
 *
 * 1. TopLevelSettings: Injects a pixel-aligned HomepagePreference inside
 *    top_level_connectivity_category (right under Connected devices) with a 40dp
 *    Material 3 Expressive circular stylus icon badge.
 * 2. Connected devices: Injects a Xiaomi Focus Pen category with status entry and
 *    1-tap Smart Charging toggle.
 * 3. Embedded Native Settings Page: Tapping Xiaomi Focus Pen from EITHER TopLevelSettings
 *    or Connected devices opens the complete Focus Pen control center 100% natively
 *    inside com.android.settings (right pane in tablet dual-pane mode, SubSettings in
 *    single-pane mode) using Android 17 Expressive PreferenceCategory, SwitchPreferenceCompat,
 *    SliderPreference, and native picker dialogs — never launching an external app.
 */
public final class PenSettingsHook {
    private static final String TAG = "MuyuFocusPenSettings";
    private static final String BASE_URL = "http://127.0.0.1:47624";
    private static final String EXTRA_EMBEDDED_PEN = "muyu_focus_pen_embedded";
    private static final String HOST_DEST_FRAG = "com.android.settings.LegalSettings";

    private static final String KEY_CAT = "muyu_focus_pen_category";
    private static final String KEY_ENTRY = "muyu_focus_pen_entry";
    private static final String KEY_SMART_CHG = "muyu_focus_pen_smart_charging";

    // Embedded screen preference keys
    private static final String KEY_EMB_MARKER = "muyu_pen_emb_status_cat";
    private static final String KEY_EMB_STATUS = "muyu_pen_emb_live_status";
    private static final String KEY_EMB_SMART_SW = "muyu_pen_emb_smart_sw";
    private static final String KEY_EMB_STOP_PCT = "muyu_pen_emb_stop_pct";
    private static final String KEY_EMB_START_PCT = "muyu_pen_emb_start_pct";
    private static final String KEY_EMB_HOLD_MODE = "muyu_pen_emb_hold_mode";
    private static final String KEY_EMB_LASER_COLOR = "muyu_pen_emb_laser_color";
    private static final String KEY_EMB_SPEED = "muyu_pen_emb_speed";
    private static final String KEY_EMB_SIZE = "muyu_pen_emb_size";
    private static final String KEY_EMB_SPOT_RAD = "muyu_pen_emb_spot_rad";
    private static final String KEY_EMB_PREVIEW = "muyu_pen_emb_preview";
    private static final String KEY_EMB_BTN_PREFIX = "muyu_pen_emb_btn_";
    private static final String KEY_EMB_NOTE_APP = "muyu_pen_emb_note_app";
    private static final String KEY_EMB_RESET = "muyu_pen_emb_reset";
    private static final String KEY_EMB_SHOW_OSD = "muyu_pen_emb_show_osd";
    private static final String KEY_EMB_HIDE_NOTIF = "muyu_pen_emb_hide_notif";
    private static final String KEY_EMB_FW_INFO = "muyu_pen_emb_fw_info";
    private static final String KEY_EMB_FW_CHECK = "muyu_pen_emb_fw_check";
    private static final String KEY_EMB_DFU_BOOST = "muyu_pen_emb_dfu_boost";

    private static final String[] HOLD_VALS = new String[]{"laser", "spotlight", "highlighter", "mouse"};
    private static final String[] HOLD_LABELS = new String[]{
            "Laser Pointer", "Spotlight Projector", "Highlighter Ink", "Air Mouse"
    };

    private static final String[] LASER_COLORS = new String[]{
            "#FF3B30", "#38BDF8", "#34D399", "#FBBF24", "#C084FC"
    };
    private static final String[] LASER_NAMES = new String[]{
            "HyperOS Red", "Sky Cyan", "Emerald", "Amber", "Violet"
    };

    private static final String[] ACTION_VALS = new String[]{
            "partial_screenshot", "screenshot", "quick_note", "shutter_or_pulse",
            "smart_focus", "clear_ink", "clear_or_spotlight", "toggle_mode",
            "set_highlighter", "shutter", "page_up", "page_down", "pulse", "back", "home", "none"
    };
    private static final String[] ACTION_LABELS = new String[]{
            "Partial Screenshot (HyperOS Crop)",
            "Full Screenshot",
            "Quick Note / Writing Canvas",
            "Camera Shutter / Laser Pulse (Stable)",
            "Camera Shutter / Cycle Mode",
            "Clear On-Screen Ink",
            "Clear Ink / Toggle Spotlight",
            "Cycle Laser / Spotlight / Highlighter",
            "Switch to Highlighter Ink",
            "Remote Camera Shutter",
            "Previous Slide / Switch Color",
            "Next Slide / Switch Brush",
            "Laser Ring Pulse",
            "Back",
            "Home",
            "Disabled"
    };

    private static final String[][] BTN_DEFS = new String[][]{
            {"focusShort",  "Focus Button — Short Press",        "shutter_or_pulse"},
            {"focusDouble", "Focus Button — Double Press",       "clear_ink"},
            {"upperLong",   "Secondary (Upper) — Hold",          "partial_screenshot"},
            {"upperShort",  "Secondary (Upper) — Short Press",   "page_up"},
            {"lowerLong",   "Primary (Lower) — Hold",            "quick_note"},
            {"lowerShort",  "Primary (Lower) — Short Press",     "page_down"},
    };

    // BLE GATT UUIDs for inline firmware & OTA check
    private static final UUID SVC_DIS    = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb");
    private static final UUID CHAR_FW    = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb");
    private static final UUID CHAR_HW    = UUID.fromString("00002a27-0000-1000-8000-00805f9b34fb");
    private static final UUID CHAR_SW    = UUID.fromString("00002a28-0000-1000-8000-00805f9b34fb");
    private static final UUID CHAR_MFG   = UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb");
    private static final UUID SVC_BAS    = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb");
    private static final UUID CHAR_BATT  = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb");
    private static final UUID SVC_XIAOMI = UUID.fromString("0000fe10-aa6c-462a-964a-7f2ed5b3e512");

    private static final AtomicBoolean sInstalled = new AtomicBoolean(false);
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static final ExecutorService sIo = Executors.newSingleThreadExecutor();
    private static final Set<Activity> sResumed =
            Collections.newSetFromMap(new WeakHashMap<Activity, Boolean>());

    private static volatile JSONObject sStatus = null;
    private static volatile boolean sHasRelevantFrag = false;
    private static volatile boolean sUpdatingPrefs = false;
    private static volatile long sLastSliderTouchMs = 0L;
    private static volatile boolean sCheckingFw = false;
    private static volatile String sLastOtaSummary = "Tap 'Check Firmware & Xiaomi OTA' to inspect live BLE firmware";
    private static volatile Drawable sCachedTopIconDark = null;
    private static volatile Drawable sCachedTopIconLight = null;

    private static final Runnable sPoll = new Runnable() {
        @Override
        public void run() {
            try {
                sHasRelevantFrag = refreshVisibleFragments();
                if (sHasRelevantFrag) fetchAsync();
            } catch (Throwable ignored) {}
            if (!sResumed.isEmpty()) {
                sMain.postDelayed(this, sHasRelevantFrag ? 1600L : 2600L);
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
                        @Override
                        public void onActivityStarted(Activity a) {
                            sResumed.add(a);
                            if (isEmbeddedPenActivity(a)) {
                                try { a.setTitle("Xiaomi Focus Pen"); } catch (Throwable ignored) {}
                            }
                            sHasRelevantFrag = refreshVisibleFragments();
                            if (sHasRelevantFrag) fetchAsync();
                        }
                        @Override
                        public void onActivityResumed(Activity a) {
                            sResumed.add(a);
                            if (isEmbeddedPenActivity(a)) {
                                try { a.setTitle("Xiaomi Focus Pen"); } catch (Throwable ignored) {}
                            }
                            sHasRelevantFrag = refreshVisibleFragments();
                            if (sHasRelevantFrag) fetchAsync();
                            sMain.removeCallbacks(sPoll);
                            sMain.postDelayed(sPoll, 400L);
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
                    Log.i(TAG, "PenSettingsHook v1.2.1 (Embedded Native Settings) installed in " + app.getPackageName());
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

    private static void postConfigAsync(final JSONObject req) {
        sIo.execute(new Runnable() {
            @Override
            public void run() {
                JSONObject res = httpJson("POST", "/config", req);
                if (res != null && res.optBoolean("ok", false)) {
                    sStatus = res;
                    sMain.post(new Runnable() {
                        @Override public void run() { refreshVisibleFragments(); }
                    });
                }
            }
        });
    }

    private static void postSingleConfig(String key, Object val) {
        try {
            JSONObject req = new JSONObject();
            req.put(key, val);
            postConfigAsync(req);
        } catch (Throwable ignored) {}
    }

    private static boolean isEmbeddedPenActivity(Activity act) {
        if (act == null) return false;
        try {
            Intent it = act.getIntent();
            if (it == null) return false;
            if (it.getBooleanExtra(EXTRA_EMBEDDED_PEN, false)) return true;
            Bundle args = it.getBundleExtra(":settings:show_fragment_args");
            if (args != null && args.getBoolean(EXTRA_EMBEDDED_PEN, false)) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    private static boolean isEmbeddedPenFragment(Activity act, Object frag) {
        if (isEmbeddedPenActivity(act)) return true;
        try {
            Bundle args = (Bundle) callNoArg(frag, "getArguments");
            if (args != null && args.getBoolean(EXTRA_EMBEDDED_PEN, false)) return true;
        } catch (Throwable ignored) {}
        return false;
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
                    if (added == null || !added) continue;
                    String cn = frag.getClass().getName();
                    if (cn.contains("LegalSettings") && isEmbeddedPenFragment(act, frag)) {
                        found = true;
                        renderEmbeddedPenSettings(act, frag);
                        continue;
                    }
                    Boolean vis = (Boolean) callNoArg(frag, "isVisible");
                    if (vis == null || !vis) continue;
                    if (cn.contains("TopLevelSettings")) {
                        found = true;
                        injectTopLevel(act, frag);
                    } else if (cn.contains("ConnectedDeviceDashboardFragment")
                            || cn.contains("AdvancedConnectedDeviceDashboardFragment")) {
                        found = true;
                        injectConnectedDevices(act, frag);
                    }
                }
            } catch (Throwable ignored) {}
        }
        return found;
    }

    // =========================================================================
    // 1. TopLevelSettings — Pixel-Exact Expressive Card inside Connectivity
    // =========================================================================
    private static void injectTopLevel(final Activity act, final Object frag) {
        try {
            ClassLoader cl = act.getClassLoader();
            Object screen = callNoArg(frag, "getPreferenceScreen");
            if (screen == null) return;
            Context prefCtx = (Context) callNoArg(screen, "getContext");
            if (prefCtx == null) prefCtx = act;

            JSONObject st = sStatus;
            JSONObject cfg = st != null ? st.optJSONObject("config") : null;
            String summary = buildSummary(st, cfg);

            // Clean up any legacy bare root-level entry
            Object existing = callOneArg(screen, "findPreference", CharSequence.class, KEY_ENTRY);
            if (existing != null) {
                Object parent = callNoArg(existing, "getParent");
                if (parent == screen) {
                    Method rem = findMethodByArity(screen.getClass(), "removePreference", 1);
                    if (rem != null) rem.invoke(screen, existing);
                    existing = null;
                }
            }

            // Place Focus Pen directly inside top_level_connectivity_category (right under Connected devices)
            // so it inherits the exact Android 17 Expressive card grouping, rounded corners & spacing!
            Object targetGroup = callOneArg(screen, "findPreference", CharSequence.class, "top_level_connectivity_category");
            if (targetGroup == null) {
                targetGroup = callOneArg(screen, "findPreference", CharSequence.class, KEY_CAT);
                if (targetGroup == null) {
                    Class<?> catCls = cl.loadClass("androidx.preference.PreferenceCategory");
                    targetGroup = newPref(catCls, prefCtx);
                    callOneArg(targetGroup, "setKey", String.class, KEY_CAT);
                    callOneArg(targetGroup, "setOrder", int.class, -125);
                    callOneArg(targetGroup, "setIconSpaceReserved", boolean.class, false);
                    int catLayout = resolveExpressiveUntitledCatLayout(prefCtx);
                    if (catLayout != 0) callOneArg(targetGroup, "setLayoutResource", int.class, catLayout);
                    Method add = findMethodByArity(screen.getClass(), "addPreference", 1);
                    if (add != null) add.invoke(screen, targetGroup);
                }
            }

            Object entry = callOneArg(targetGroup, "findPreference", CharSequence.class, KEY_ENTRY);
            if (entry == null) {
                Class<?> prefCls = loadHomepagePrefClass(cl);
                entry = newPref(prefCls, prefCtx);
                callOneArg(entry, "setKey", String.class, KEY_ENTRY);
                callOneArg(entry, "setTitle", CharSequence.class, "Xiaomi Focus Pen");
                callOneArg(entry, "setOrder", int.class, 0);
                int itemLayout = resolveHomepagePrefLayout(prefCtx, screen);
                if (itemLayout != 0) callOneArg(entry, "setLayoutResource", int.class, itemLayout);
                callOneArg(entry, "setIconSpaceReserved", boolean.class, true);
                Drawable icon = getFocusPenTopIcon(prefCtx);
                if (icon != null) callOneArg(entry, "setIcon", Drawable.class, icon);
                attachEmbeddedLaunchClick(cl, act, frag, entry, true);
                Method add = findMethodByArity(targetGroup.getClass(), "addPreference", 1);
                if (add != null) add.invoke(targetGroup, entry);
                Log.i(TAG, "Injected Expressive Xiaomi Focus Pen entry into TopLevelSettings connectivity card");
            } else {
                Drawable icon = getFocusPenTopIcon(prefCtx);
                if (icon != null) callOneArg(entry, "setIcon", Drawable.class, icon);
            }
            callOneArg(entry, "setSummary", CharSequence.class, summary);
        } catch (Throwable t) {
            Log.w(TAG, "injectTopLevel error", t);
        }
    }

    // =========================================================================
    // 2. Connected devices — Embedded Launcher + Quick Smart Charging Toggle
    // =========================================================================
    private static void injectConnectedDevices(final Activity act, final Object frag) {
        try {
            ClassLoader cl = act.getClassLoader();
            Object screen = callNoArg(frag, "getPreferenceScreen");
            if (screen == null) return;
            Context prefCtx = (Context) callNoArg(screen, "getContext");
            if (prefCtx == null) prefCtx = act;

            JSONObject st = sStatus;
            JSONObject cfg = st != null ? st.optJSONObject("config") : null;
            String summary = buildSummary(st, cfg);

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
            }

            Object entry = callOneArg(cat, "findPreference", CharSequence.class, KEY_ENTRY);
            if (entry == null) {
                Class<?> prefCls = cl.loadClass("androidx.preference.Preference");
                entry = newPref(prefCls, prefCtx);
                callOneArg(entry, "setKey", String.class, KEY_ENTRY);
                callOneArg(entry, "setTitle", CharSequence.class, "Xiaomi Focus Pen Settings");
                callOneArg(entry, "setOrder", int.class, 1);
                callOneArg(entry, "setIconSpaceReserved", boolean.class, false);
                attachEmbeddedLaunchClick(cl, act, frag, entry, false);
                Method add = findMethodByArity(cat.getClass(), "addPreference", 1);
                if (add != null) add.invoke(cat, entry);
            }
            callOneArg(entry, "setSummary", CharSequence.class, summary);

            Object sw = callOneArg(cat, "findPreference", CharSequence.class, KEY_SMART_CHG);
            int stopPct = cfg != null ? cfg.optInt("chargeStopPct", 80) : 80;
            int startPct = cfg != null ? cfg.optInt("chargeStartPct", 50) : 50;
            if (sw == null) {
                sw = makeSwitchPref(cl, prefCtx, KEY_SMART_CHG, "Smart Charging Protection", 2,
                        new BoolChangeCallback() {
                            @Override public void onChanged(boolean nv) { postSingleConfig("smartCharging", nv); }
                        });
                Method add = findMethodByArity(cat.getClass(), "addPreference", 1);
                if (add != null) add.invoke(cat, sw);
            }
            callOneArg(sw, "setSummary", CharSequence.class,
                    "Stop at " + stopPct + "% • Resume below " + startPct + "% to prevent overcharge");
            syncSwitchChecked(sw, cfg == null || cfg.optBoolean("smartCharging", true));
        } catch (Throwable t) {
            Log.w(TAG, "injectConnectedDevices error", t);
        }
    }

    // =========================================================================
    // 3. Embedded Native Settings Page (100% Inside com.android.settings!)
    // =========================================================================
    private static void openEmbeddedFocusPenSettings(Activity act, Object topLevelFrag, boolean fromTopLevel) {
        try {
            if (fromTopLevel && topLevelFrag != null) {
                try {
                    callOneArg(topLevelFrag, "setHighlightPreferenceKey", String.class, KEY_ENTRY);
                } catch (Throwable ignored) {}
            }
            ClassLoader cl = act.getClassLoader();
            Class<?> launcherCls = cl.loadClass("com.android.settings.core.SubSettingLauncher");
            Object launcher = launcherCls.getConstructor(Context.class).newInstance(act);

            Bundle args = new Bundle();
            args.putBoolean(EXTRA_EMBEDDED_PEN, true);

            callOneArg(launcher, "setDestination", String.class, HOST_DEST_FRAG);
            callOneArg(launcher, "setTitleText", CharSequence.class, "Xiaomi Focus Pen");
            callOneArg(launcher, "setArguments", Bundle.class, args);
            callOneArg(launcher, "setExtras", Bundle.class, args);
            callOneArg(launcher, "setSourceMetricsCategory", int.class, 1);
            callOneArg(launcher, "setIsSecondLayerPage", boolean.class, fromTopLevel);
            callNoArg(launcher, "launch");
        } catch (Throwable t) {
            Log.e(TAG, "Failed launching embedded SubSettingLauncher", t);
        }
    }

    private static void renderEmbeddedPenSettings(final Activity act, final Object frag) {
        try {
            act.setTitle("Xiaomi Focus Pen");
            ClassLoader cl = act.getClassLoader();
            Object screen = callNoArg(frag, "getPreferenceScreen");
            if (screen == null) return;
            Context prefCtx = (Context) callNoArg(screen, "getContext");
            if (prefCtx == null) prefCtx = act;

            boolean alreadyBuilt = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_MARKER) != null;
            if (!alreadyBuilt) {
                callNoArg(screen, "removeAll");
                buildEmbeddedPreferences(cl, act, prefCtx, screen);
            } else {
                // Purge any stray host-fragment preference added asynchronously by host controllers
                try {
                    Integer cnt = (Integer) callNoArg(screen, "getPreferenceCount");
                    if (cnt != null) {
                        Method rem = findMethodByArity(screen.getClass(), "removePreference", 1);
                        for (int i = cnt - 1; i >= 0; i--) {
                            Object child = callOneArg(screen, "getPreference", int.class, i);
                            if (child == null) continue;
                            String k = (String) callNoArg(child, "getKey");
                            if (k == null || !k.startsWith("muyu_pen_emb_")) {
                                if (rem != null) rem.invoke(screen, child);
                            }
                        }
                    }
                } catch (Throwable ignored) {}
            }
            syncEmbeddedValues(act, prefCtx, screen);
        } catch (Throwable t) {
            Log.e(TAG, "renderEmbeddedPenSettings error", t);
        }
    }

    private static void buildEmbeddedPreferences(final ClassLoader cl, final Activity act,
                                                 final Context prefCtx, final Object screen) throws Exception {
        Class<?> catCls = cl.loadClass("androidx.preference.PreferenceCategory");
        Class<?> prefCls = cl.loadClass("androidx.preference.Preference");
        Method addScreen = findMethodByArity(screen.getClass(), "addPreference", 1);

        // --- Category 1: Live Pen Status ---
        Object catStatus = makeCategory(catCls, prefCtx, KEY_EMB_MARKER, "Live Status", 10);
        addScreen.invoke(screen, catStatus);
        Object statusPref = makeActionPref(cl, prefCls, prefCtx, KEY_EMB_STATUS, "Xiaomi Focus Pen", 1, true,
                new Runnable() {
                    @Override public void run() {
                        fetchAsync();
                        Toast.makeText(act, "Refreshing Focus Pen status...", Toast.LENGTH_SHORT).show();
                    }
                });
        addPref(catStatus, statusPref);

        // --- Category 2: Smart Charging Protection ---
        Object catChg = makeCategory(catCls, prefCtx, "muyu_pen_emb_chg_cat", "Smart Charging Protection", 20);
        addScreen.invoke(screen, catChg);

        Object swSmart = makeSwitchPref(cl, prefCtx, KEY_EMB_SMART_SW, "Smart Pen Charging", 1,
                new BoolChangeCallback() {
                    @Override public void onChanged(boolean nv) { postSingleConfig("smartCharging", nv); }
                });
        addPref(catChg, swSmart);

        Object slStop = makeSliderPref(cl, prefCtx, KEY_EMB_STOP_PCT, "Stop Charging At (Max)", 60, 95, 5, 80, 2,
                new IntChangeCallback() {
                    @Override public void onChanged(int val) {
                        JSONObject cfg = sStatus != null ? sStatus.optJSONObject("config") : null;
                        int curStart = cfg != null ? cfg.optInt("chargeStartPct", 50) : 50;
                        try {
                            JSONObject req = new JSONObject();
                            req.put("chargeStopPct", val);
                            if (curStart >= val) req.put("chargeStartPct", Math.max(20, val - 10));
                            postConfigAsync(req);
                        } catch (Throwable ignored) {}
                    }
                });
        addPref(catChg, slStop);

        Object slStart = makeSliderPref(cl, prefCtx, KEY_EMB_START_PCT, "Start Charging Below (Resume)", 20, 90, 5, 50, 3,
                new IntChangeCallback() {
                    @Override public void onChanged(int val) {
                        JSONObject cfg = sStatus != null ? sStatus.optJSONObject("config") : null;
                        int stop = cfg != null ? cfg.optInt("chargeStopPct", 80) : 80;
                        int clamped = Math.min(val, Math.max(20, stop - 5));
                        postSingleConfig("chargeStartPct", clamped);
                    }
                });
        addPref(catChg, slStart);

        // --- Category 3: Focus / Spotlight Button (Press & Hold) ---
        Object catMode = makeCategory(catCls, prefCtx, "muyu_pen_emb_mode_cat", "Focus / Spotlight Button (Press & Hold)", 30);
        addScreen.invoke(screen, catMode);

        addPref(catMode, makeActionPref(cl, prefCls, prefCtx, KEY_EMB_HOLD_MODE, "Hold Behavior", 1, false,
                new Runnable() {
                    @Override public void run() { showHoldModeDialog(act); }
                }));

        addPref(catMode, makeActionPref(cl, prefCls, prefCtx, KEY_EMB_LASER_COLOR, "Beam & Ink Color", 2, false,
                new Runnable() {
                    @Override public void run() { showLaserColorDialog(act); }
                }));

        addPref(catMode, makeSliderPref(cl, prefCtx, KEY_EMB_SPEED, "Pointer Sensitivity", 50, 250, 5, 135, 3,
                new IntChangeCallback() {
                    @Override public void onChanged(int val) { postSingleConfig("pointerSpeed", val / 100.0); }
                }));

        addPref(catMode, makeSliderPref(cl, prefCtx, KEY_EMB_SIZE, "Dot / Ink Size", 60, 180, 5, 100, 4,
                new IntChangeCallback() {
                    @Override public void onChanged(int val) { postSingleConfig("pointerSize", val / 100.0); }
                }));

        addPref(catMode, makeSliderPref(cl, prefCtx, KEY_EMB_SPOT_RAD, "Spotlight Beam Radius", 80, 220, 5, 135, 5,
                new IntChangeCallback() {
                    @Override public void onChanged(int val) { postSingleConfig("spotlightRadius", val); }
                }));

        addPref(catMode, makeActionPref(cl, prefCls, prefCtx, KEY_EMB_PREVIEW, "Live Preview & Crop Test", 6, false,
                new Runnable() {
                    @Override public void run() { showPreviewDialog(act); }
                }));

        // --- Category 4: Button Actions (HyperOS Defaults) ---
        Object catBtns = makeCategory(catCls, prefCtx, "muyu_pen_emb_btn_cat", "Button Actions (HyperOS Defaults)", 40);
        addScreen.invoke(screen, catBtns);
        int ord = 1;
        for (final String[] def : BTN_DEFS) {
            final String cfgKey = def[0];
            final String title = def[1];
            final String defVal = def[2];
            addPref(catBtns, makeActionPref(cl, prefCls, prefCtx, KEY_EMB_BTN_PREFIX + cfgKey, title, ord++, false,
                    new Runnable() {
                        @Override public void run() { showButtonActionDialog(act, title, cfgKey, defVal); }
                    }));
        }
        addPref(catBtns, makeActionPref(cl, prefCls, prefCtx, KEY_EMB_NOTE_APP, "Quick Note Target App", ord++, false,
                new Runnable() {
                    @Override public void run() { showQuickNoteAppDialog(act); }
                }));
        addPref(catBtns, makeActionPref(cl, prefCls, prefCtx, KEY_EMB_RESET, "Reset to HyperOS Defaults", ord++, false,
                new Runnable() {
                    @Override public void run() { resetToHyperOsDefaults(act); }
                }));

        // --- Category 5: System UI & OSD Integration ---
        Object catSys = makeCategory(catCls, prefCtx, "muyu_pen_emb_sys_cat", "System UI & OSD Integration", 50);
        addScreen.invoke(screen, catSys);

        addPref(catSys, makeSwitchPref(cl, prefCtx, KEY_EMB_SHOW_OSD, "Xiaomi Focus Pen OSD", 1,
                new BoolChangeCallback() {
                    @Override public void onChanged(boolean nv) { postSingleConfig("showPenOsd", nv); }
                }));
        addPref(catSys, makeSwitchPref(cl, prefCtx, KEY_EMB_HIDE_NOTIF, "Hide Status Bar Battery Notification", 2,
                new BoolChangeCallback() {
                    @Override public void onChanged(boolean nv) { postSingleConfig("hideStatusBarNotif", nv); }
                }));

        // --- Category 6: Xiaomi Firmware & OTA Update ---
        Object catFw = makeCategory(catCls, prefCtx, "muyu_pen_emb_fw_cat", "Xiaomi Firmware & OTA Update", 60);
        addScreen.invoke(screen, catFw);

        Object fwInfo = makeActionPref(cl, prefCls, prefCtx, KEY_EMB_FW_INFO, "Installed Firmware", 1, false,
                new Runnable() {
                    @Override public void run() { runEmbeddedFirmwareCheck(act); }
                });
        addPref(catFw, fwInfo);

        Object fwCheck = makeActionPref(cl, prefCls, prefCtx, KEY_EMB_FW_CHECK, "Check Firmware & Xiaomi OTA", 2, false,
                new Runnable() {
                    @Override public void run() { runEmbeddedFirmwareCheck(act); }
                });
        addPref(catFw, fwCheck);

        addPref(catFw, makeSwitchPref(cl, prefCtx, KEY_EMB_DFU_BOOST, "DFU Update Power Mode", 3,
                new BoolChangeCallback() {
                    @Override public void onChanged(boolean nv) { setDfuPowerBoost(nv); }
                }));
    }

    private static void syncEmbeddedValues(Activity act, Context prefCtx, Object screen) {
        sUpdatingPrefs = true;
        try {
            JSONObject st = sStatus;
            JSONObject cfg = st != null ? st.optJSONObject("config") : null;
            boolean ok = st != null && st.optBoolean("ok", false);
            boolean allowSliderSync = (SystemClock.uptimeMillis() - sLastSliderTouchMs) > 2500L;

            // Live status hero preference
            Object statusPref = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_STATUS);
            if (statusPref != null) {
                if (!ok) {
                    callOneArg(statusPref, "setTitle", CharSequence.class, "Xiaomi Focus Pen • Daemon Offline");
                    callOneArg(statusPref, "setSummary", CharSequence.class, "Reboot after KernelSU install to activate MuyuFocusPen daemon");
                } else {
                    int soc = st.optInt("soc", -1);
                    boolean docked = st.optBoolean("docked", false);
                    boolean charging = st.optBoolean("charging", false);
                    boolean smartPaused = st.optBoolean("smartChargePaused", false);
                    boolean bt = st.optBoolean("btConnected", false);
                    int placeErr = st.optInt("placeErr", 0);
                    String fw = st.optString("fwVersion", "");
                    String mac = st.optString("mac", "");
                    String pct = (soc >= 0 && soc <= 100) ? (soc + "%") : "--%";
                    String badge = placeErr == 1 ? "Align Pen"
                            : (smartPaused ? "Smart Charge Paused"
                            : (charging ? "Charging"
                            : (docked ? "Docked" : "Ready")));
                    callOneArg(statusPref, "setTitle", CharSequence.class, "Xiaomi Focus Pen • " + pct + " (" + badge + ")");
                    StringBuilder sb = new StringBuilder();
                    sb.append(bt ? "Bluetooth Connected" : "Bluetooth Idle");
                    sb.append(" • ").append(holdModeLabel(cfg != null ? cfg.optString("holdMode", "laser") : "laser"));
                    sb.append(" • 144 Hz Adaptive VRR");
                    if (!fw.isEmpty()) sb.append(" • FW ").append(fw);
                    else if (!mac.isEmpty()) sb.append(" • ").append(mac.toUpperCase(Locale.US));
                    callOneArg(statusPref, "setSummary", CharSequence.class, sb.toString());
                }
                Drawable icon = getFocusPenTopIcon(prefCtx);
                if (icon != null) callOneArg(statusPref, "setIcon", Drawable.class, icon);
            }

            // Smart Charging
            boolean smartChg = cfg == null || cfg.optBoolean("smartCharging", true);
            int stopPct = cfg != null ? cfg.optInt("chargeStopPct", 80) : 80;
            int startPct = cfg != null ? cfg.optInt("chargeStartPct", 50) : 50;
            boolean pausedNow = st != null && st.optBoolean("smartChargePaused", false);

            Object swSmart = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_SMART_SW);
            if (swSmart != null) {
                callOneArg(swSmart, "setSummary", CharSequence.class, pausedNow
                        ? ("Active • Paused at " + st.optInt("soc", stopPct) + "% (resumes ≤ " + startPct + "%)")
                        : "Stop charging at max threshold and only resume below lower threshold");
                syncSwitchChecked(swSmart, smartChg);
            }
            Object slStop = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_STOP_PCT);
            if (slStop != null) {
                callOneArg(slStop, "setSummary", CharSequence.class, stopPct + "%");
                if (allowSliderSync) syncSliderValue(slStop, stopPct);
            }
            Object slStart = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_START_PCT);
            if (slStart != null) {
                callOneArg(slStart, "setSummary", CharSequence.class, startPct + "%");
                if (allowSliderSync) syncSliderValue(slStart, startPct);
            }

            // Focus / Spotlight Button
            String holdMode = cfg != null ? cfg.optString("holdMode", "laser") : "laser";
            Object pHold = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_HOLD_MODE);
            if (pHold != null) callOneArg(pHold, "setSummary", CharSequence.class, holdModeLabel(holdMode));

            String hex = cfg != null ? cfg.optString("laserColor", "#FF3B30") : "#FF3B30";
            Object pColor = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_LASER_COLOR);
            if (pColor != null) callOneArg(pColor, "setSummary", CharSequence.class, laserColorLabel(hex) + " (" + hex + ")");

            double speed = cfg != null ? cfg.optDouble("pointerSpeed", 1.35) : 1.35;
            int speedInt = Math.max(50, Math.min(250, (int) Math.round(speed * 100.0)));
            Object slSpeed = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_SPEED);
            if (slSpeed != null) {
                callOneArg(slSpeed, "setSummary", CharSequence.class, String.format(Locale.US, "%.2fx", speed));
                if (allowSliderSync) syncSliderValue(slSpeed, speedInt);
            }

            double size = cfg != null ? cfg.optDouble("pointerSize", 1.0) : 1.0;
            int sizeInt = Math.max(60, Math.min(180, (int) Math.round(size * 100.0)));
            Object slSize = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_SIZE);
            if (slSize != null) {
                callOneArg(slSize, "setSummary", CharSequence.class, String.format(Locale.US, "%.2fx", size));
                if (allowSliderSync) syncSliderValue(slSize, sizeInt);
            }

            int spotRad = cfg != null ? cfg.optInt("spotlightRadius", 135) : 135;
            Object slSpot = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_SPOT_RAD);
            if (slSpot != null) {
                callOneArg(slSpot, "setSummary", CharSequence.class, spotRad + " dp");
                if (allowSliderSync) syncSliderValue(slSpot, Math.max(80, Math.min(220, spotRad)));
            }

            Object pPrev = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_PREVIEW);
            if (pPrev != null) {
                callOneArg(pPrev, "setSummary", CharSequence.class, "Test Pen OSD, Laser Pointer, Spotlight & Partial Screenshot");
            }

            // Button Actions
            for (String[] def : BTN_DEFS) {
                Object bp = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_BTN_PREFIX + def[0]);
                if (bp != null) {
                    String val = cfg != null ? cfg.optString(def[0], def[2]) : def[2];
                    callOneArg(bp, "setSummary", CharSequence.class, actionLabel(val));
                }
            }
            Object pNote = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_NOTE_APP);
            if (pNote != null) {
                String pkg = cfg != null ? cfg.optString("quickNotePkg", "") : "";
                callOneArg(pNote, "setSummary", CharSequence.class,
                        pkg.isEmpty() ? "Auto-detect (System Notes / Mi Canvas / Google Keep)" : resolveAppLabel(act, pkg));
            }
            Object pReset = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_RESET);
            if (pReset != null) {
                callOneArg(pReset, "setSummary", CharSequence.class, "Restore official Xiaomi HyperOS button & pointer defaults");
            }

            // System UI & OSD
            Object swOsd = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_SHOW_OSD);
            if (swOsd != null) {
                callOneArg(swOsd, "setSummary", CharSequence.class, "Show Material You pill on attach, charging, smart charge pause & detach");
                syncSwitchChecked(swOsd, cfg == null || cfg.optBoolean("showPenOsd", true));
            }
            Object swNotif = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_HIDE_NOTIF);
            if (swNotif != null) {
                callOneArg(swNotif, "setSummary", CharSequence.class, "Silence noisy 100% status bar icon (battery stays in OSD, QS Tile & Sidebar)");
                syncSwitchChecked(swNotif, cfg == null || cfg.optBoolean("hideStatusBarNotif", true));
            }

            // Firmware & OTA
            Object pFwInfo = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_FW_INFO);
            if (pFwInfo != null) {
                String fwVer = st != null ? st.optString("fwVersion", "") : "";
                String hwVer = st != null ? st.optString("hwVersion", "") : "";
                String mac = st != null ? st.optString("mac", "") : "";
                String line = (fwVer.isEmpty() ? "Tap below to read BLE GATT" : ("FW " + fwVer))
                        + (hwVer.isEmpty() ? "" : (" • HW " + hwVer))
                        + (mac.isEmpty() ? "" : (" • " + mac.toUpperCase(Locale.US)));
                callOneArg(pFwInfo, "setSummary", CharSequence.class, line);
            }
            Object pFwCheck = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_FW_CHECK);
            if (pFwCheck != null) {
                callOneArg(pFwCheck, "setTitle", CharSequence.class,
                        sCheckingFw ? "Inspecting BLE GATT..." : "Check Firmware & Xiaomi OTA");
                callOneArg(pFwCheck, "setSummary", CharSequence.class, sLastOtaSummary);
            }
            Object swDfu = callOneArg(screen, "findPreference", CharSequence.class, KEY_EMB_DFU_BOOST);
            if (swDfu != null) {
                callOneArg(swDfu, "setSummary", CharSequence.class,
                        "Temporarily bypass Smart Charging limit so wireless power stays steady during firmware updates");
                syncSwitchChecked(swDfu, st != null && st.optBoolean("dfuPowerBoost", false));
            }
        } catch (Throwable t) {
            Log.w(TAG, "syncEmbeddedValues error", t);
        } finally {
            sUpdatingPrefs = false;
        }
    }

    // =========================================================================
    // Native Settings Dialog Pickers & Actions
    // =========================================================================
    private static void showHoldModeDialog(final Activity act) {
        JSONObject cfg = sStatus != null ? sStatus.optJSONObject("config") : null;
        String cur = cfg != null ? cfg.optString("holdMode", "laser") : "laser";
        int idx = 0;
        for (int i = 0; i < HOLD_VALS.length; i++) if (HOLD_VALS[i].equals(cur)) { idx = i; break; }
        new AlertDialog.Builder(act)
                .setTitle("Focus / Spotlight Hold Behavior")
                .setSingleChoiceItems(HOLD_LABELS, idx, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        postSingleConfig("holdMode", HOLD_VALS[which]);
                        d.dismiss();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static void showLaserColorDialog(final Activity act) {
        JSONObject cfg = sStatus != null ? sStatus.optJSONObject("config") : null;
        String cur = cfg != null ? cfg.optString("laserColor", "#FF3B30") : "#FF3B30";
        int idx = 0;
        String[] labels = new String[LASER_NAMES.length];
        for (int i = 0; i < LASER_COLORS.length; i++) {
            labels[i] = LASER_NAMES[i] + "  (" + LASER_COLORS[i] + ")";
            if (LASER_COLORS[i].equalsIgnoreCase(cur)) idx = i;
        }
        new AlertDialog.Builder(act)
                .setTitle("Beam & Ink Color")
                .setSingleChoiceItems(labels, idx, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        postSingleConfig("laserColor", LASER_COLORS[which]);
                        d.dismiss();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static void showPreviewDialog(final Activity act) {
        final String[] labels = new String[]{
                "Preview Pen Attach OSD",
                "Preview Laser Pointer",
                "Preview Spotlight Beam",
                "Trigger Partial Screenshot Crop"
        };
        final String[] kinds = new String[]{"attach", "laser", "spotlight", "partial_screenshot"};
        new AlertDialog.Builder(act)
                .setTitle("Live Preview")
                .setItems(labels, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, final int which) {
                        sIo.execute(new Runnable() {
                            @Override public void run() {
                                try {
                                    if ("partial_screenshot".equals(kinds[which])) {
                                        httpJson("POST", "/partial_screenshot", new JSONObject());
                                    } else {
                                        JSONObject req = new JSONObject();
                                        req.put("kind", kinds[which]);
                                        httpJson("POST", "/preview", req);
                                    }
                                } catch (Throwable ignored) {}
                            }
                        });
                    }
                })
                .setNegativeButton("Close", null)
                .show();
    }

    private static void showButtonActionDialog(final Activity act, String title, final String cfgKey, String defVal) {
        JSONObject cfg = sStatus != null ? sStatus.optJSONObject("config") : null;
        String cur = cfg != null ? cfg.optString(cfgKey, defVal) : defVal;
        int idx = 0;
        for (int i = 0; i < ACTION_VALS.length; i++) if (ACTION_VALS[i].equals(cur)) { idx = i; break; }
        new AlertDialog.Builder(act)
                .setTitle(title)
                .setSingleChoiceItems(ACTION_LABELS, idx, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        postSingleConfig(cfgKey, ACTION_VALS[which]);
                        d.dismiss();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static void showQuickNoteAppDialog(final Activity act) {
        JSONObject cfg = sStatus != null ? sStatus.optJSONObject("config") : null;
        String curPkg = cfg != null ? cfg.optString("quickNotePkg", "") : "";

        final List<String> pkgs = new ArrayList<>();
        final List<String> labels = new ArrayList<>();
        pkgs.add("");
        labels.add("Auto-detect (System Notes / Mi Canvas / Keep)");
        try {
            PackageManager pm = act.getPackageManager();
            Intent it = new Intent(Intent.ACTION_MAIN);
            it.addCategory(Intent.CATEGORY_LAUNCHER);
            List<ResolveInfo> apps = pm.queryIntentActivities(it, 0);
            for (ResolveInfo ri : apps) {
                String p = ri.activityInfo.packageName;
                String lbl = ri.loadLabel(pm).toString();
                String low = (p + " " + lbl).toLowerCase(Locale.US);
                if (low.contains("note") || low.contains("keep") || low.contains("canvas")
                        || low.contains("creation") || low.contains("draw") || low.contains("sketch")
                        || low.contains("paint") || low.contains("obsidian") || low.contains("notion")
                        || low.contains("memo") || p.equals(curPkg)) {
                    if (!pkgs.contains(p)) {
                        pkgs.add(p);
                        labels.add(lbl + " (" + p + ")");
                    }
                }
            }
        } catch (Throwable ignored) {}

        int idx = Math.max(0, pkgs.indexOf(curPkg));
        new AlertDialog.Builder(act)
                .setTitle("Quick Note Target App")
                .setSingleChoiceItems(labels.toArray(new String[0]), idx, new DialogInterface.OnClickListener() {
                    @Override public void onClick(DialogInterface d, int which) {
                        postSingleConfig("quickNotePkg", pkgs.get(which));
                        d.dismiss();
                    }
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private static void resetToHyperOsDefaults(final Activity act) {
        sIo.execute(new Runnable() {
            @Override public void run() {
                final JSONObject res = httpJson("POST", "/reset_defaults", new JSONObject());
                sMain.post(new Runnable() {
                    @Override public void run() {
                        if (res != null && res.optBoolean("ok", false)) {
                            sStatus = res;
                            refreshVisibleFragments();
                            Toast.makeText(act, "Restored official Xiaomi HyperOS defaults", Toast.LENGTH_SHORT).show();
                        }
                    }
                });
            }
        });
    }

    private static void setDfuPowerBoost(final boolean enable) {
        sIo.execute(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject req = new JSONObject();
                    req.put("enable", enable);
                    JSONObject res = httpJson("POST", "/dfu_power", req);
                    if (res != null && res.optBoolean("ok", false)) {
                        sStatus = res;
                        sMain.post(new Runnable() {
                            @Override public void run() { refreshVisibleFragments(); }
                        });
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    // Inline BLE GATT Firmware & Xiaomi OTA Check directly from Settings (UID 1000)
    private static void runEmbeddedFirmwareCheck(final Activity act) {
        if (sCheckingFw) return;
        sCheckingFw = true;
        sLastOtaSummary = "Reading Xiaomi Focus Pen BLE GATT & checking Xiaomi OTA...";
        refreshVisibleFragments();

        final Context appCtx = act.getApplicationContext();
        final String hintMac = sStatus != null ? sStatus.optString("mac", "") : "";
        try {
            BluetoothManager bm = (BluetoothManager) appCtx.getSystemService(Context.BLUETOOTH_SERVICE);
            BluetoothAdapter adapter = bm != null ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                finishFwCheck(act, "Bluetooth is off");
                return;
            }
            BluetoothDevice target = null;
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    String n = d.getName();
                    String addr = d.getAddress();
                    if (n != null && (n.contains("Focus Pen") || n.contains("Xiaomi Pen") || n.contains("DFU"))) {
                        target = d;
                        break;
                    }
                    if (!hintMac.isEmpty() && addr != null &&
                            addr.replace(":", "").equalsIgnoreCase(hintMac.replace(":", ""))) {
                        target = d;
                        break;
                    }
                }
            }
            if (target == null) {
                finishFwCheck(act, "Xiaomi Focus Pen not paired in Bluetooth");
                return;
            }
            final boolean dfuMode = target.getName() != null && target.getName().toUpperCase(Locale.US).contains("DFU");
            final String[] fw = {""}, hw = {""}, sw = {""}, mfg = {"Xiaomi"};
            final int[] bleBatt = {-1};
            final boolean[] hasXm = {false};
            final boolean[] done = {false};
            final BluetoothGatt[] gattRef = {null};
            final Queue<BluetoothGattCharacteristic> q = new ArrayDeque<>();

            final Runnable onTimeout = new Runnable() {
                @Override public void run() {
                    if (done[0]) return;
                    done[0] = true;
                    try { if (gattRef[0] != null) { gattRef[0].disconnect(); gattRef[0].close(); } } catch (Throwable ignored) {}
                    if (fw[0].isEmpty() && bleBatt[0] < 0) {
                        finishFwCheck(act, "Pen GATT timeout — attach or tap pen to wake BLE");
                    } else {
                        syncFwResult(act, fw[0], hw[0], sw[0], mfg[0], bleBatt[0], hasXm[0], dfuMode);
                    }
                }
            };
            sMain.postDelayed(onTimeout, 7500L);

            gattRef[0] = target.connectGatt(appCtx, false, new BluetoothGattCallback() {
                private void readNext(BluetoothGatt g) {
                    BluetoothGattCharacteristic next = q.poll();
                    if (next == null) {
                        if (done[0]) return;
                        done[0] = true;
                        sMain.removeCallbacks(onTimeout);
                        try { g.disconnect(); g.close(); } catch (Throwable ignored) {}
                        syncFwResult(act, fw[0], hw[0], sw[0], mfg[0], bleBatt[0], hasXm[0], dfuMode);
                        return;
                    }
                    if (!g.readCharacteristic(next)) readNext(g);
                }

                @Override
                public void onConnectionStateChange(BluetoothGatt g, int status, int newState) {
                    if (newState == BluetoothProfile.STATE_CONNECTED) {
                        g.discoverServices();
                    } else if (newState == BluetoothProfile.STATE_DISCONNECTED && !done[0]) {
                        done[0] = true;
                        sMain.removeCallbacks(onTimeout);
                        try { g.close(); } catch (Throwable ignored) {}
                        if (fw[0].isEmpty() && bleBatt[0] < 0) {
                            finishFwCheck(act, "Pen disconnected (status=" + status + ") — wake pen & retry");
                        } else {
                            syncFwResult(act, fw[0], hw[0], sw[0], mfg[0], bleBatt[0], hasXm[0], dfuMode);
                        }
                    }
                }

                @Override
                public void onServicesDiscovered(BluetoothGatt g, int status) {
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        if (!done[0]) {
                            done[0] = true;
                            sMain.removeCallbacks(onTimeout);
                            try { g.disconnect(); g.close(); } catch (Throwable ignored) {}
                            finishFwCheck(act, "GATT discovery failed (" + status + ")");
                        }
                        return;
                    }
                    hasXm[0] = g.getService(SVC_XIAOMI) != null;
                    BluetoothGattService dis = g.getService(SVC_DIS);
                    if (dis != null) {
                        addIfNotNull(q, dis.getCharacteristic(CHAR_FW));
                        addIfNotNull(q, dis.getCharacteristic(CHAR_HW));
                        addIfNotNull(q, dis.getCharacteristic(CHAR_SW));
                        addIfNotNull(q, dis.getCharacteristic(CHAR_MFG));
                    }
                    BluetoothGattService bas = g.getService(SVC_BAS);
                    if (bas != null) addIfNotNull(q, bas.getCharacteristic(CHAR_BATT));
                    readNext(g);
                }

                @Override
                @SuppressWarnings("deprecation")
                public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic ch, int status) {
                    if (status == BluetoothGatt.GATT_SUCCESS && ch.getValue() != null) {
                        parseGattChar(ch.getUuid(), ch.getValue(), fw, hw, sw, mfg, bleBatt);
                    }
                    readNext(g);
                }

                public void onCharacteristicRead(BluetoothGatt g, BluetoothGattCharacteristic ch, byte[] value, int status) {
                    if (status == BluetoothGatt.GATT_SUCCESS && value != null) {
                        parseGattChar(ch.getUuid(), value, fw, hw, sw, mfg, bleBatt);
                    }
                    readNext(g);
                }
            }, BluetoothDevice.TRANSPORT_LE);
        } catch (Throwable t) {
            finishFwCheck(act, "BLE check error: " + t.getMessage());
        }
    }

    private static void addIfNotNull(Queue<BluetoothGattCharacteristic> q, BluetoothGattCharacteristic c) {
        if (c != null) q.add(c);
    }

    private static void parseGattChar(UUID u, byte[] val, String[] fw, String[] hw, String[] sw, String[] mfg, int[] batt) {
        if (val == null || val.length == 0) return;
        if (CHAR_BATT.equals(u)) {
            int p = val[0] & 0xFF;
            if (p <= 100) batt[0] = p;
        } else {
            String s = new String(val, StandardCharsets.UTF_8).replace("\0", "").trim();
            if (CHAR_FW.equals(u)) fw[0] = s;
            else if (CHAR_HW.equals(u)) hw[0] = s;
            else if (CHAR_SW.equals(u)) sw[0] = s;
            else if (CHAR_MFG.equals(u)) mfg[0] = s;
        }
    }

    private static void syncFwResult(final Activity act, final String fw, final String hw, final String sw,
                                     final String mfg, final int bleBatt, final boolean hasXm, final boolean dfuMode) {
        sIo.execute(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject body = new JSONObject();
                    if (bleBatt >= 0) body.put("bleSoc", bleBatt);
                    if (!fw.isEmpty()) body.put("fwVersion", fw);
                    if (!hw.isEmpty()) body.put("hwVersion", hw);
                    if (!mfg.isEmpty()) body.put("manufacturer", mfg);
                    body.put("dfuMode", dfuMode);
                    httpJson("POST", "/ble_info", body);
                } catch (Throwable ignored) {}

                String netNote = "Offline — local BLE check only";
                try {
                    HttpURLConnection c = (HttpURLConnection) new URL("https://update.intl.miui.com/").openConnection();
                    c.setRequestMethod("HEAD");
                    c.setConnectTimeout(3000);
                    c.setReadTimeout(3000);
                    int code = c.getResponseCode();
                    c.disconnect();
                    if (code >= 200 && code < 500) netNote = "Xiaomi OTA server reachable";
                } catch (Throwable ignored) {}

                String ver = !fw.isEmpty() ? fw : (!sw.isEmpty() ? sw : "Detected via GATT");
                String msg = dfuMode
                        ? "DFU Bootloader Mode detected — attach pen & enable DFU Power Boost."
                        : ("FW " + ver + (hasXm ? " • Xiaomi GATT 0xFE10 OK" : "")
                           + (bleBatt >= 0 ? (" • BLE " + bleBatt + "%") : "")
                           + " (" + netNote + ")");
                finishFwCheck(act, msg);
                fetchAsync();
            }
        });
    }

    private static void finishFwCheck(final Activity act, final String summary) {
        sMain.post(new Runnable() {
            @Override public void run() {
                sCheckingFw = false;
                sLastOtaSummary = summary;
                refreshVisibleFragments();
                try { Toast.makeText(act, summary, Toast.LENGTH_SHORT).show(); } catch (Throwable ignored) {}
            }
        });
    }

    // =========================================================================
    // Preference Builders & Helpers
    // =========================================================================
    private interface BoolChangeCallback { void onChanged(boolean val); }
    private interface IntChangeCallback { void onChanged(int val); }

    private static Object makeCategory(Class<?> catCls, Context ctx, String key, String title, int order) throws Exception {
        Object cat = newPref(catCls, ctx);
        callOneArg(cat, "setKey", String.class, key);
        callOneArg(cat, "setTitle", CharSequence.class, title);
        callOneArg(cat, "setOrder", int.class, order);
        callOneArg(cat, "setIconSpaceReserved", boolean.class, false);
        return cat;
    }

    private static Object makeActionPref(ClassLoader cl, Class<?> prefCls, Context ctx,
                                         String key, String title, int order, boolean iconSpace,
                                         final Runnable onClick) throws Exception {
        Object p = newPref(prefCls, ctx);
        callOneArg(p, "setKey", String.class, key);
        callOneArg(p, "setTitle", CharSequence.class, title);
        callOneArg(p, "setOrder", int.class, order);
        callOneArg(p, "setIconSpaceReserved", boolean.class, iconSpace);
        if (onClick != null) {
            Class<?> clickCls = cl.loadClass("androidx.preference.Preference$OnPreferenceClickListener");
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{clickCls}, new InvocationHandler() {
                @Override public Object invoke(Object pr, Method m, Object[] args) {
                    if ("onPreferenceClick".equals(m.getName())) {
                        onClick.run();
                        return Boolean.TRUE;
                    }
                    return Boolean.FALSE;
                }
            });
            Method setC = findMethodByArity(p.getClass(), "setOnPreferenceClickListener", 1);
            if (setC != null) setC.invoke(p, proxy);
        }
        return p;
    }

    private static Object makeSwitchPref(ClassLoader cl, Context ctx, String key, String title, int order,
                                         final BoolChangeCallback cb) throws Exception {
        Class<?> swCls = loadSwitchClass(cl);
        Object sw = newPref(swCls, ctx);
        callOneArg(sw, "setKey", String.class, key);
        callOneArg(sw, "setTitle", CharSequence.class, title);
        callOneArg(sw, "setOrder", int.class, order);
        callOneArg(sw, "setIconSpaceReserved", boolean.class, false);
        callOneArg(sw, "setPersistent", boolean.class, false);
        Class<?> lCls = cl.loadClass("androidx.preference.Preference$OnPreferenceChangeListener");
        Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{lCls}, new InvocationHandler() {
            @Override public Object invoke(Object pr, Method m, Object[] args) {
                if ("onPreferenceChange".equals(m.getName()) && args != null && args.length >= 2) {
                    if (sUpdatingPrefs) return Boolean.TRUE;
                    cb.onChanged(Boolean.TRUE.equals(args[1]));
                    return Boolean.TRUE;
                }
                return Boolean.FALSE;
            }
        });
        Method setL = findMethodByArity(sw.getClass(), "setOnPreferenceChangeListener", 1);
        if (setL != null) setL.invoke(sw, proxy);
        return sw;
    }

    private static Object makeSliderPref(ClassLoader cl, Context ctx, String key, String title,
                                         int min, int max, int step, int defVal, int order,
                                         final IntChangeCallback cb) throws Exception {
        boolean isM3Slider = false;
        Class<?> slCls;
        try {
            slCls = cl.loadClass("com.android.settingslib.widget.SliderPreference");
            isM3Slider = true;
        } catch (Throwable ignored) {
            slCls = cl.loadClass("androidx.preference.SeekBarPreference");
        }
        Object sl = newPref(slCls, ctx);
        callOneArg(sl, "setKey", String.class, key);
        callOneArg(sl, "setTitle", CharSequence.class, title);
        callOneArg(sl, "setOrder", int.class, order);
        callOneArg(sl, "setIconSpaceReserved", boolean.class, false);
        callOneArg(sl, "setPersistent", boolean.class, false);
        callOneArg(sl, "setMin", int.class, min);
        callOneArg(sl, "setMax", int.class, max);
        if (isM3Slider) {
            callOneArg(sl, "setSliderIncrement", int.class, step);
            callOneArg(sl, "setUpdatesContinuously", boolean.class, false);
            callOneArg(sl, "setHapticFeedbackMode", int.class, 1);
            callOneArg(sl, "setValue", int.class, defVal);
        } else {
            callOneArg(sl, "setSeekBarIncrement", int.class, step);
            callOneArg(sl, "setUpdatesContinuously", boolean.class, false);
            callOneArg(sl, "setValue", int.class, defVal);
        }
        Class<?> lCls = cl.loadClass("androidx.preference.Preference$OnPreferenceChangeListener");
        Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{lCls}, new InvocationHandler() {
            @Override public Object invoke(Object pr, Method m, Object[] args) {
                if ("onPreferenceChange".equals(m.getName()) && args != null && args.length >= 2) {
                    if (sUpdatingPrefs) return Boolean.TRUE;
                    if (args[1] instanceof Number) {
                        sLastSliderTouchMs = SystemClock.uptimeMillis();
                        cb.onChanged(((Number) args[1]).intValue());
                    }
                    return Boolean.TRUE;
                }
                return Boolean.FALSE;
            }
        });
        Method setL = findMethodByArity(sl.getClass(), "setOnPreferenceChangeListener", 1);
        if (setL != null) setL.invoke(sl, proxy);
        return sl;
    }

    private static void syncSwitchChecked(Object sw, boolean target) {
        Boolean cur = (Boolean) callNoArg(sw, "isChecked");
        if (cur == null || cur != target) {
            callOneArg(sw, "setChecked", boolean.class, target);
        }
    }

    private static void syncSliderValue(Object sl, int target) {
        Integer cur = (Integer) callNoArg(sl, "getValue");
        if (cur == null || cur != target) {
            callOneArg(sl, "setValue", int.class, target);
        }
    }

    private static void addPref(Object group, Object pref) throws Exception {
        Method add = findMethodByArity(group.getClass(), "addPreference", 1);
        if (add != null) add.invoke(group, pref);
    }

    private static void attachEmbeddedLaunchClick(ClassLoader cl, final Activity act, final Object frag,
                                                  Object pref, final boolean fromTopLevel) throws Exception {
        Class<?> clickCls = cl.loadClass("androidx.preference.Preference$OnPreferenceClickListener");
        Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{clickCls}, new InvocationHandler() {
            @Override
            public Object invoke(Object p, Method m, Object[] args) {
                if ("onPreferenceClick".equals(m.getName())) {
                    openEmbeddedFocusPenSettings(act, frag, fromTopLevel);
                    return Boolean.TRUE;
                }
                return Boolean.FALSE;
            }
        });
        Method setC = findMethodByArity(pref.getClass(), "setOnPreferenceClickListener", 1);
        if (setC != null) setC.invoke(pref, proxy);
    }

    // =========================================================================
    // Android 17 Expressive Layout & 40dp Stylus Badge Rendering
    // =========================================================================
    private static Class<?> loadHomepagePrefClass(ClassLoader cl) throws Exception {
        try {
            return cl.loadClass("com.android.settings.widget.HomepagePreference");
        } catch (Throwable ignored) {
            return cl.loadClass("androidx.preference.Preference");
        }
    }

    private static int resolveExpressiveUntitledCatLayout(Context ctx) {
        try {
            int id = ctx.getResources().getIdentifier(
                    "settingslib_expressive_untitled_preference_category", "layout", "com.android.settings");
            if (id != 0) return id;
            return ctx.getResources().getIdentifier(
                    "settingslib_untitled_preference_category", "layout", "com.android.settings");
        } catch (Throwable ignored) { return 0; }
    }

    private static int resolveHomepagePrefLayout(Context ctx, Object screen) {
        try {
            Object ref = callOneArg(screen, "findPreference", CharSequence.class, "top_level_connected_devices");
            if (ref == null) ref = callOneArg(screen, "findPreference", CharSequence.class, "top_level_network");
            if (ref != null) {
                Integer lr = (Integer) callNoArg(ref, "getLayoutResource");
                if (lr != null && lr != 0) return lr;
            }
            int id = ctx.getResources().getIdentifier(
                    "homepage_preference_expressive", "layout", "com.android.settings");
            if (id != 0) return id;
            return ctx.getResources().getIdentifier("homepage_preference", "layout", "com.android.settings");
        } catch (Throwable ignored) { return 0; }
    }

    private static Drawable getFocusPenTopIcon(Context ctx) {
        boolean dark = (ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        if (dark && sCachedTopIconDark != null) return sCachedTopIconDark;
        if (!dark && sCachedTopIconLight != null) return sCachedTopIconLight;
        int sz = resolveTileIconPx(ctx, 40);
        Drawable d = renderStylusBadge(ctx, sz, dark);
        if (dark) sCachedTopIconDark = d; else sCachedTopIconLight = d;
        return d;
    }

    private static int resolveTileIconPx(Context ctx, int fallbackDp) {
        try {
            int dimId = ctx.getResources().getIdentifier("dashboard_tile_image_size", "dimen", "com.android.settings");
            if (dimId != 0) {
                int px = ctx.getResources().getDimensionPixelSize(dimId);
                if (px > 0) return px;
            }
        } catch (Throwable ignored) {}
        return Math.max(80, Math.round(fallbackDp * ctx.getResources().getDisplayMetrics().density));
    }

    private static Drawable renderStylusBadge(Context ctx, int sz, boolean dark) {
        try {
            Bitmap bmp = Bitmap.createBitmap(sz, sz, Bitmap.Config.ARGB_8888);
            Canvas c = new Canvas(bmp);
            Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

            // PixelOS 17 Expressive circular badge: soft pastel circle + dark crisp glyph (dark mode),
            // or saturated container + white glyph (light mode)
            p.setColor(dark ? Color.parseColor("#7FE6D0") : Color.parseColor("#00796B"));
            c.drawCircle(sz * 0.5f, sz * 0.5f, sz * 0.495f, p);

            // Draw sleek diagonal Focus Pen stylus centered inside circle
            p.setColor(dark ? Color.parseColor("#07332C") : Color.WHITE);
            p.setStyle(Paint.Style.FILL);
            c.save();
            c.translate(sz * 0.5f, sz * 0.5f);
            c.rotate(-45f);

            float len = sz * 0.48f;
            float halfW = sz * 0.068f;
            // Pen barrel
            c.drawRoundRect(-len * 0.30f, -halfW, len * 0.52f, halfW, halfW, halfW, p);
            // Tapered precision nib pointing left (bottom-left after -45 deg rotation)
            Path nib = new Path();
            nib.moveTo(-len * 0.30f, -halfW);
            nib.lineTo(-len * 0.62f, 0f);
            nib.lineTo(-len * 0.30f, halfW);
            nib.close();
            c.drawPath(nib, p);
            // Subtle Focus button accent notch on barrel
            p.setColor(dark ? Color.parseColor("#7FE6D0") : Color.parseColor("#00796B"));
            c.drawRoundRect(-len * 0.06f, -halfW * 0.42f, len * 0.14f, halfW * 0.42f, halfW * 0.35f, halfW * 0.35f, p);
            c.restore();

            BitmapDrawable bd = new BitmapDrawable(ctx.getResources(), bmp);
            bd.setBounds(0, 0, sz, sz);
            return bd;
        } catch (Throwable t) {
            return null;
        }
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
        String mLbl = holdModeLabel(mode);
        String pct = (soc >= 0 && soc <= 100) ? (soc + "%") : "";
        String state = paused ? "Smart Charge Paused" : (charging ? "Charging" : (docked ? "Docked" : "Ready"));
        return (pct.isEmpty() ? state : (pct + " • " + state)) + " • " + mLbl;
    }

    private static String holdModeLabel(String mode) {
        for (int i = 0; i < HOLD_VALS.length; i++) if (HOLD_VALS[i].equals(mode)) return HOLD_LABELS[i];
        return "Laser Pointer";
    }

    private static String laserColorLabel(String hex) {
        for (int i = 0; i < LASER_COLORS.length; i++) if (LASER_COLORS[i].equalsIgnoreCase(hex)) return LASER_NAMES[i];
        return "Custom";
    }

    private static String actionLabel(String val) {
        for (int i = 0; i < ACTION_VALS.length; i++) if (ACTION_VALS[i].equals(val)) return ACTION_LABELS[i];
        return val;
    }

    private static String resolveAppLabel(Context ctx, String pkg) {
        try {
            PackageManager pm = ctx.getPackageManager();
            return pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() + " (" + pkg + ")";
        } catch (Throwable ignored) {
            return pkg;
        }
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
