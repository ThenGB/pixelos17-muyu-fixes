package com.muyu.btcodecui;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.widget.Toast;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Pure-Zygisk Bluetooth Codec Indicator & Codec Switcher for com.android.settings.
 * Zero Vector / LSPosed / ART-hooking required: uses standard Application lifecycle,
 * FragmentManager inspection, and Settings' own BLUETOOTH_PRIVILEGED permissions.
 */
public final class ZygiskEntry {
    private static final String TAG = "MuyuBtCodecUI";

    // A2DP codec indices matching Android 17 / PixelOS bt_av.h
    private static final int CODEC_SBC = 0;
    private static final int CODEC_AAC = 1;
    private static final int CODEC_APTX = 2;
    private static final int CODEC_APTX_HD = 3;
    private static final int CODEC_LDAC = 4;
    private static final int CODEC_LC3 = 5;
    private static final int CODEC_OPUS = 6;
    private static final int CODEC_LHDCV5 = 7;
    private static final int CODEC_APTX_ADAPTIVE = 8;

    private static final long CODEC_ID_LHDCV5 = 0x4c35053affL;
    private static final long CODEC_ID_APTX_ADAPTIVE = 0x00ad00d7ffL;

    private static final int CODEC_PRIORITY_HIGHEST = 1_000_000;
    private static final int SAMPLE_RATE_NONE = 0;
    private static final int SAMPLE_RATE_44100 = 1 << 0;
    private static final int SAMPLE_RATE_48000 = 1 << 1;
    private static final int SAMPLE_RATE_88200 = 1 << 2;
    private static final int SAMPLE_RATE_96000 = 1 << 3;
    private static final int SAMPLE_RATE_176400 = 1 << 4;
    private static final int SAMPLE_RATE_192000 = 1 << 5;

    private static final int BITS_NONE = 0;
    private static final int BITS_16 = 1 << 0;
    private static final int BITS_24 = 1 << 1;
    private static final int BITS_32 = 1 << 2;

    private static final int CHANNEL_NONE = 0;
    private static final int CHANNEL_MONO = 1 << 0;
    private static final int CHANNEL_STEREO = 1 << 1;

    private static final long R2_2_MASK = 0x00003000L;
    private static final long R2_2_AVAILABLE = 0x00002000L;
    private static final long APTX_MODE_LOW_LATENCY = 1002L;
    private static final long APTX_MODE_ULTRA_LOW_LATENCY = 1003L;

    private static final String PREF_KEY_CODEC_SWITCHER = "muyu_bt_codec_switcher";
    private static final String PREF_KEY_HD_AUDIO = "A2dpProfileHighQualityAudio";
    private static final String BADGE_MARKER = " \u2022 "; // " • "

    private static final AtomicBoolean sInstalled = new AtomicBoolean(false);
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static final Set<Activity> sResumedActivities =
            Collections.newSetFromMap(new WeakHashMap<Activity, Boolean>());

    private static volatile boolean sLastHadBtFragment = false;

    private static final Runnable sPollRunnable = new Runnable() {
        @Override
        public void run() {
            try {
                refreshAllResumedActivities();
            } catch (Throwable t) {
                Log.w(TAG, "poll refresh error", t);
            }
            if (!sResumedActivities.isEmpty()) {
                sMain.postDelayed(this, sLastHadBtFragment ? 900L : 2500L);
            }
        }
    };

    public static void install(final Application app) {
        if (app == null) {
            Log.e(TAG, "install() called with null Application");
            return;
        }
        if (!sInstalled.compareAndSet(false, true)) {
            return;
        }
        sMain.post(new Runnable() {
            @Override
            public void run() {
                try {
                    installOnMain(app);
                    Log.i(TAG, "Zygisk BT Codec UI installed in " + app.getPackageName());
                } catch (Throwable t) {
                    Log.e(TAG, "Failed to install on main", t);
                }
            }
        });
    }

    private static void installOnMain(final Application app) {
        // 1. Live BroadcastReceiver for instant codec & connection updates
        IntentFilter filter = new IntentFilter();
        filter.addAction("android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED");
        filter.addAction("android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED");
        filter.addAction("android.bluetooth.a2dp.profile.action.PLAYING_STATE_CHANGED");
        filter.addAction("android.bluetooth.action.LE_AUDIO_CONNECTION_STATE_CHANGED");
        filter.addAction("android.bluetooth.device.action.BOND_STATE_CHANGED");
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                scheduleRefreshBurst();
            }
        };
        try {
            Method reg3 = findMethod(app.getClass(), "registerReceiver",
                    BroadcastReceiver.class, IntentFilter.class, int.class);
            if (reg3 != null) {
                reg3.invoke(app, receiver, filter, 2); // Context.RECEIVER_EXPORTED
            } else {
                app.registerReceiver(receiver, filter);
            }
        } catch (Throwable t) {
            app.registerReceiver(receiver, filter);
        }

        // 2. Activity lifecycle tracking
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityCreated(Activity a, Bundle b) {}
            @Override public void onActivityStarted(Activity a) {}
            @Override
            public void onActivityResumed(Activity a) {
                sResumedActivities.add(a);
                scheduleRefreshBurst();
                sMain.removeCallbacks(sPollRunnable);
                sMain.postDelayed(sPollRunnable, 500);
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
            @Override public void onActivityDestroyed(Activity a) {
                sResumedActivities.remove(a);
            }
        });

        // 3. Pick up any already-resumed Activity (e.g., if Settings launched right as we attached)
        collectExistingResumedActivities();
        if (!sResumedActivities.isEmpty()) {
            scheduleRefreshBurst();
            sMain.removeCallbacks(sPollRunnable);
            sMain.postDelayed(sPollRunnable, 500);
        }
    }

    private static void scheduleRefreshBurst() {
        sMain.post(new Runnable() {
            @Override public void run() { refreshAllResumedActivities(); }
        });
        sMain.postDelayed(new Runnable() {
            @Override public void run() { refreshAllResumedActivities(); }
        }, 300);
        sMain.postDelayed(new Runnable() {
            @Override public void run() { refreshAllResumedActivities(); }
        }, 1200);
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
                    if (act instanceof Activity) {
                        sResumedActivities.add((Activity) act);
                    }
                }
            }
        } catch (Throwable ignored) {}
    }

    private static void refreshAllResumedActivities() {
        boolean foundBt = false;
        List<Activity> copy = new ArrayList<Activity>(sResumedActivities);
        for (Activity activity : copy) {
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) continue;
            if (processActivity(activity)) foundBt = true;
        }
        sLastHadBtFragment = foundBt;
    }

    private static boolean processActivity(Activity activity) {
        boolean foundBt = false;
        try {
            Method getSfm = findMethod(activity.getClass(), "getSupportFragmentManager");
            if (getSfm == null) return false;
            Object fm = getSfm.invoke(activity);
            if (fm == null) return false;
            List<Object> fragments = new ArrayList<Object>();
            collectFragmentsRecursive(fm, fragments);
            for (Object frag : fragments) {
                if (frag == null) continue;
                Boolean isAdded = (Boolean) callNoArg(frag, "isAdded");
                Boolean isVisible = (Boolean) callNoArg(frag, "isVisible");
                if (isAdded == null || !isAdded || isVisible == null || !isVisible) continue;
                String clsName = frag.getClass().getName();
                if (clsName.contains("BluetoothDeviceDetailsFragment")) {
                    enhanceDeviceDetailsFragment(activity, frag);
                    foundBt = true;
                } else if (clsName.contains("ConnectedDevice")
                        || clsName.contains("BluetoothDashboard")
                        || clsName.contains("PreviouslyConnected")) {
                    enhanceDeviceListFragment(frag);
                    foundBt = true;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "processActivity error", t);
        }
        return foundBt;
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
                    if (childFm != null && childFm != fm) {
                        collectFragmentsRecursive(childFm, out);
                    }
                } catch (Throwable ignored) {}
            }
        } catch (Throwable ignored) {}
    }

    // =========================================================================
    // 1. CONNECTED DEVICES LIST: LIVE CODEC INDICATOR IN DEVICE SUMMARY
    // =========================================================================

    private static void enhanceDeviceListFragment(Object frag) {
        Object screen = callNoArg(frag, "getPreferenceScreen");
        if (screen == null) return;
        walkAndEnhanceDevicePrefs(screen);
    }

    private static void walkAndEnhanceDevicePrefs(Object prefGroup) {
        Integer count = (Integer) callNoArg(prefGroup, "getPreferenceCount");
        if (count == null) return;
        Method getPref = findMethod(prefGroup.getClass(), "getPreference", int.class);
        if (getPref == null) return;
        for (int i = 0; i < count; i++) {
            try {
                Object pref = getPref.invoke(prefGroup, i);
                if (pref == null) continue;
                String name = pref.getClass().getName();
                if (name.endsWith("BluetoothDevicePreference")) {
                    enhanceSingleDevicePref(pref);
                } else if (findMethod(pref.getClass(), "getPreferenceCount") != null) {
                    walkAndEnhanceDevicePrefs(pref);
                }
            } catch (Throwable ignored) {}
        }
    }

    private static void enhanceSingleDevicePref(Object pref) {
        try {
            Object cachedDevice = getFieldValue(pref, "mCachedDevice");
            Object localBtManager = getFieldValue(pref, "mLocalBtManager");
            if (cachedDevice == null || localBtManager == null) return;

            Boolean isConnected = (Boolean) callNoArg(cachedDevice, "isConnected");
            CharSequence curCs = (CharSequence) callNoArg(pref, "getSummary");
            String cur = curCs != null ? curCs.toString().trim() : "";
            String base = stripOurCodecSuffix(cur);

            if (isConnected == null || !isConnected) {
                if (!cur.equals(base)) {
                    setSummarySafe(pref, base);
                }
                return;
            }

            @SuppressWarnings("unchecked")
            Collection<?> group = (Collection<?>) getFieldValue(pref, "mCachedDeviceGroup");
            String badge = resolveActiveCodecBadge(cachedDevice, group, localBtManager);
            if (badge == null || badge.isEmpty()) return;

            String desired = base.isEmpty() ? badge : (base + BADGE_MARKER + badge);
            if (!desired.equals(cur)) {
                setSummarySafe(pref, desired);
            }
        } catch (Throwable t) {
            Log.w(TAG, "enhanceSingleDevicePref error", t);
        }
    }

    private static String stripOurCodecSuffix(String s) {
        if (s == null || s.isEmpty()) return "";
        int idx = s.lastIndexOf(BADGE_MARKER);
        if (idx >= 0) {
            String tail = s.substring(idx + BADGE_MARKER.length());
            if (looksLikeCodecBadge(tail)) {
                return s.substring(0, idx).trim();
            }
        }
        return s;
    }

    private static boolean looksLikeCodecBadge(String tail) {
        if (tail == null) return false;
        return tail.startsWith("aptX")
                || tail.startsWith("LDAC")
                || tail.startsWith("LHDC")
                || tail.startsWith("AAC")
                || tail.startsWith("SBC")
                || tail.startsWith("Opus")
                || tail.startsWith("LE Audio")
                || tail.startsWith("LC3")
                || tail.startsWith("HD Audio");
    }

    private static void setSummarySafe(Object pref, CharSequence summary) {
        try {
            Method m = findMethod(pref.getClass(), "setSummary", CharSequence.class);
            if (m != null) m.invoke(pref, summary);
        } catch (Throwable ignored) {}
    }

    // =========================================================================
    // 2. DEVICE DETAILS SCREEN: LIVE CODEC INFO + INTERACTIVE CODEC SWITCHER
    // =========================================================================

    private static void enhanceDeviceDetailsFragment(final Activity activity, final Object frag) {
        try {
            ClassLoader cl = activity.getClassLoader();
            Object screen = callNoArg(frag, "getPreferenceScreen");
            if (screen == null) return;

            Object profilesCtrl = findProfilesController(frag);
            Object profilesContainer = profilesCtrl != null ? getFieldValue(profilesCtrl, "mProfilesContainer") : null;
            Object cachedDevice = profilesCtrl != null ? getFieldValue(profilesCtrl, "mCachedDevice") : null;
            Object manager = profilesCtrl != null ? getFieldValue(profilesCtrl, "mManager") : null;
            @SuppressWarnings("unchecked")
            Collection<?> group = profilesCtrl != null ? (Collection<?>) getFieldValue(profilesCtrl, "mCachedDeviceGroup") : null;

            if (cachedDevice == null) cachedDevice = getFieldValue(frag, "cachedDevice");
            if (manager == null) manager = getFieldValue(frag, "localBluetoothManager");
            if (cachedDevice == null || manager == null) return;

            Object profileManager = callNoArg(manager, "getProfileManager");
            if (profileManager == null) return;

            // Clarify LE Audio label
            Object leAudioProfile = callNoArg(profileManager, "getLeAudioProfile");
            if (leAudioProfile != null && profilesContainer != null) {
                Object lePref = callOneArg(profilesContainer, "findPreference", CharSequence.class, leAudioProfile.toString());
                if (lePref != null) {
                    callOneArg(lePref, "setTitle", CharSequence.class, "LE Audio (LC3)");
                }
            }

            Object a2dpProfile = callNoArg(profileManager, "getA2dpProfile");
            Object a2dpService = a2dpProfile != null ? getFieldValue(a2dpProfile, "mService") : null;
            BluetoothDevice targetDevice = findBestAudioDevice(cachedDevice, group, a2dpService);
            if (targetDevice == null) return;

            boolean a2dpConnected = a2dpService != null
                    && getConnectionStateSafe(a2dpService, targetDevice) == BluetoothProfile.STATE_CONNECTED;
            boolean leConnected = isLeAudioConnected(cachedDevice, group, leAudioProfile);
            boolean leSupported = supportsLeAudio(cachedDevice, group, leAudioProfile);
            boolean a2dpSupported = a2dpProfile != null && (a2dpConnected || supportsA2dp(cachedDevice, group, a2dpProfile));

            // Only show Audio Codec Switcher on audio devices (A2DP or LE Audio capable)
            if (!a2dpSupported && !leSupported) return;

            Object codecStatus = (a2dpConnected && a2dpService != null)
                    ? getCodecStatusSafe(a2dpService, targetDevice) : null;
            Object currentConfig = codecStatus != null ? callNoArg(codecStatus, "getCodecConfig") : null;
            List<Object> selectableList = codecStatus != null ? getSelectableCodecs(codecStatus) : Collections.<Object>emptyList();

            // Update HD Audio toggle title if present
            if (profilesContainer != null && currentConfig != null) {
                Object hdPref = callOneArg(profilesContainer, "findPreference", CharSequence.class, PREF_KEY_HD_AUDIO);
                if (hdPref != null) {
                    callOneArg(hdPref, "setTitle", CharSequence.class, "HD Audio: " + formatShortCodecName(currentConfig));
                }
            }

            // Host preference in mProfilesContainer (if visible), else directly in PreferenceScreen
            Object hostContainer = screen;
            if (profilesContainer != null) {
                Boolean vis = (Boolean) callNoArg(profilesContainer, "isVisible");
                if (vis != null && vis) {
                    hostContainer = profilesContainer;
                }
            }

            Object existing = callOneArg(screen, "findPreference", CharSequence.class, PREF_KEY_CODEC_SWITCHER);
            if (existing == null && hostContainer != screen) {
                existing = callOneArg(hostContainer, "findPreference", CharSequence.class, PREF_KEY_CODEC_SWITCHER);
            }

            Object codecPref = existing;
            if (codecPref == null) {
                Context prefCtx = (Context) callNoArg(hostContainer, "getContext");
                if (prefCtx == null) prefCtx = activity;
                Class<?> prefClass = cl.loadClass("androidx.preference.Preference");
                Constructor<?> ctor = prefClass.getConstructor(Context.class);
                codecPref = ctor.newInstance(prefCtx);
                callOneArg(codecPref, "setKey", String.class, PREF_KEY_CODEC_SWITCHER);
                callOneArg(codecPref, "setOrder", int.class, 14);
                callOneArg(codecPref, "setIconSpaceReserved", boolean.class, false);
                Method addPref = findMethodByNameAndArity(hostContainer.getClass(), "addPreference", 1);
                if (addPref != null) addPref.invoke(hostContainer, codecPref);
            }

            String summary;
            boolean enabled;
            if (a2dpConnected && currentConfig != null) {
                summary = formatDetailedCodecInfo(currentConfig) + "  (Tap to switch)";
                enabled = true;
            } else if (leConnected) {
                summary = "LE Audio (LC3)  •  Tap to switch to aptX Lossless / A2DP";
                enabled = true;
            } else {
                summary = "Connect device to view or switch audio codec";
                enabled = false;
            }

            callOneArg(codecPref, "setTitle", CharSequence.class, "Audio Codec");
            setSummarySafe(codecPref, summary);
            callOneArg(codecPref, "setEnabled", boolean.class, enabled);
            callOneArg(codecPref, "setVisible", boolean.class, true);

            // Attach click listener to open interactive Codec Switcher dialog
            final Object fManager = manager;
            final Object fCachedDevice = cachedDevice;
            final Collection<?> fGroup = group;
            final Object fA2dpProfile = a2dpProfile;
            final Object fLeProfile = leAudioProfile;
            final BluetoothDevice fDevice = targetDevice;
            final boolean fLeConnected = leConnected;
            final boolean fLeSupported = leSupported;
            final Object fCurrentConfig = currentConfig;
            final List<Object> fSelectable = selectableList;

            Class<?> listenerIf = cl.loadClass("androidx.preference.Preference$OnPreferenceClickListener");
            Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{listenerIf}, new InvocationHandler() {
                @Override
                public Object invoke(Object p, Method m, Object[] args) {
                    if ("onPreferenceClick".equals(m.getName())) {
                        showCodecSwitcherDialog(
                                activity, cl, fManager, fCachedDevice, fGroup,
                                fA2dpProfile, fLeProfile, fDevice,
                                fLeConnected, fLeSupported, fCurrentConfig, fSelectable
                        );
                        return Boolean.TRUE;
                    }
                    return Boolean.FALSE;
                }
            });
            Method setClick = findMethodByNameAndArity(codecPref.getClass(), "setOnPreferenceClickListener", 1);
            if (setClick != null) setClick.invoke(codecPref, proxy);
        } catch (Throwable t) {
            Log.w(TAG, "enhanceDeviceDetailsFragment error", t);
        }
    }

    private static Object findProfilesController(Object frag) {
        try {
            Object mapObj = getFieldValue(frag, "mPreferenceControllers");
            if (mapObj instanceof Map) {
                for (Object val : ((Map<?, ?>) mapObj).values()) {
                    if (val instanceof Collection) {
                        for (Object ctrl : (Collection<?>) val) {
                            if (ctrl != null && ctrl.getClass().getName().endsWith("BluetoothDetailsProfilesController")) {
                                return ctrl;
                            }
                        }
                    }
                }
            }
            Object listObj = getFieldValue(frag, "mControllers");
            if (listObj instanceof Collection) {
                for (Object ctrl : (Collection<?>) listObj) {
                    if (ctrl != null && ctrl.getClass().getName().endsWith("BluetoothDetailsProfilesController")) {
                        return ctrl;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // =========================================================================
    // 3. INTERACTIVE CODEC SWITCHER DIALOG
    // =========================================================================

    private static final class CodecOption {
        final String label;
        final boolean isLeAudio;
        final int codecType;
        final long codecId;
        final String codecName;
        final Object nativeCodecTypeObj;
        final int sampleRate;
        final int bitsPerSample;
        final int channelMode;
        final long codecSpecific1;
        final boolean active;

        CodecOption(String label, boolean isLeAudio, int codecType, long codecId, String codecName,
                    Object nativeCodecTypeObj, int sampleRate, int bitsPerSample, int channelMode, boolean active) {
            this(label, isLeAudio, codecType, codecId, codecName, nativeCodecTypeObj,
                    sampleRate, bitsPerSample, channelMode, 0L, active);
        }

        CodecOption(String label, boolean isLeAudio, int codecType, long codecId, String codecName,
                    Object nativeCodecTypeObj, int sampleRate, int bitsPerSample, int channelMode,
                    long codecSpecific1, boolean active) {
            this.label = label;
            this.isLeAudio = isLeAudio;
            this.codecType = codecType;
            this.codecId = codecId;
            this.codecName = codecName;
            this.nativeCodecTypeObj = nativeCodecTypeObj;
            this.sampleRate = sampleRate;
            this.bitsPerSample = bitsPerSample;
            this.channelMode = channelMode;
            this.codecSpecific1 = codecSpecific1;
            this.active = active;
        }
    }

    private static void showCodecSwitcherDialog(
            final Activity activity,
            final ClassLoader cl,
            final Object manager,
            final Object cachedDevice,
            final Collection<?> group,
            final Object a2dpProfile,
            final Object leProfile,
            final BluetoothDevice device,
            final boolean leConnected,
            final boolean leSupported,
            final Object currentConfig,
            final List<Object> selectableList
    ) {
        final List<CodecOption> options = buildCodecOptions(leConnected, leSupported, currentConfig, selectableList);
        if (options.isEmpty()) {
            Toast.makeText(activity, "No selectable codecs available", Toast.LENGTH_SHORT).show();
            return;
        }

        CharSequence[] labels = new CharSequence[options.size()];
        int checkedIdx = -1;
        for (int i = 0; i < options.size(); i++) {
            labels[i] = options.get(i).label;
            if (options.get(i).active && checkedIdx < 0) {
                checkedIdx = i;
            }
        }

        new AlertDialog.Builder(activity)
                .setTitle("Audio Codec")
                .setSingleChoiceItems(labels, checkedIdx, new DialogInterface.OnClickListener() {
                    @Override
                    public void onClick(DialogInterface dialog, int which) {
                        dialog.dismiss();
                        CodecOption opt = options.get(which);
                        applyCodecOption(activity, cl, manager, cachedDevice, group, a2dpProfile, device, leConnected, opt);
                    }
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    private static List<CodecOption> buildCodecOptions(
            boolean leConnected,
            boolean leSupported,
            Object currentConfig,
            List<Object> selectableList
    ) {
        List<CodecOption> out = new ArrayList<CodecOption>();
        int curType = (!leConnected && currentConfig != null) ? getCodecTypeSafe(currentConfig) : -1;
        int curSr = (!leConnected && currentConfig != null) ? getIntNoArg(currentConfig, "getSampleRate") : 0;
        boolean curAptxAdaptive = (!leConnected && currentConfig != null && isAptxAdaptive(currentConfig));

        if (!selectableList.isEmpty()) {
            // 1. aptX Adaptive / Lossless first (highest priority)
            Object aptxCap = null;
            for (Object cap : selectableList) {
                if (isAptxAdaptive(cap)) {
                    aptxCap = cap;
                    break;
                }
            }
            if (aptxCap != null) {
                int capType = getCodecTypeSafe(aptxCap);
                Object extType = callNoArg(aptxCap, "getExtendedCodecType");
                int capSr = getIntNoArg(aptxCap, "getSampleRate");
                boolean has44 = (capSr & SAMPLE_RATE_44100) != 0 || capSr == 0;
                boolean has96 = (capSr & SAMPLE_RATE_96000) != 0;
                boolean has48 = (capSr & SAMPLE_RATE_48000) != 0;

                long curSpec1 = (!leConnected && currentConfig != null) ? getLongNoArg(currentConfig, "getCodecSpecific1") : 0L;
                boolean curIsUll = curAptxAdaptive && curSpec1 == APTX_MODE_ULTRA_LOW_LATENCY;
                boolean curIsLl = curAptxAdaptive && curSpec1 == APTX_MODE_LOW_LATENCY;

                if (has44) {
                    boolean act = curAptxAdaptive && !curIsUll && !curIsLl && curSr == SAMPLE_RATE_44100;
                    out.add(new CodecOption("aptX Lossless (44.1 kHz / 24-bit)", false,
                            capType, CODEC_ID_APTX_ADAPTIVE, "aptX Adaptive", extType,
                            SAMPLE_RATE_44100, BITS_24, CHANNEL_STEREO, 0L, act));
                }
                if (has96) {
                    boolean act = curAptxAdaptive && !curIsUll && !curIsLl && curSr == SAMPLE_RATE_96000;
                    out.add(new CodecOption("aptX Adaptive (96 kHz / 24-bit)", false,
                            capType, CODEC_ID_APTX_ADAPTIVE, "aptX Adaptive", extType,
                            SAMPLE_RATE_96000, BITS_24, CHANNEL_STEREO, 0L, act));
                }
                if (has48) {
                    boolean act = curAptxAdaptive && !curIsUll && !curIsLl && curSr == SAMPLE_RATE_48000;
                    out.add(new CodecOption("aptX Adaptive (48 kHz / 24-bit)", false,
                            capType, CODEC_ID_APTX_ADAPTIVE, "aptX Adaptive", extType,
                            SAMPLE_RATE_48000, BITS_24, CHANNEL_STEREO, 0L, act));
                    out.add(new CodecOption("aptX Adaptive ULL (48 kHz / Low Latency)", false,
                            capType, CODEC_ID_APTX_ADAPTIVE, "aptX Adaptive", extType,
                            SAMPLE_RATE_48000, BITS_24, CHANNEL_STEREO, APTX_MODE_ULTRA_LOW_LATENCY, curIsUll));
                }
            }

            // 2. Other supported A2DP codecs in quality order
            int[] order = new int[]{CODEC_LDAC, CODEC_LHDCV5, CODEC_APTX_HD, CODEC_APTX, CODEC_OPUS, CODEC_AAC, CODEC_SBC};
            for (int wanted : order) {
                Object cap = findCapByType(selectableList, wanted);
                if (cap == null || isAptxAdaptive(cap)) continue;
                Object extType = callNoArg(cap, "getExtendedCodecType");
                String label = labelForCodecType(wanted, extType);
                boolean act = !leConnected && curType == wanted;
                out.add(new CodecOption(label, false, wanted, -1L, null, extType,
                        SAMPLE_RATE_NONE, BITS_NONE, CHANNEL_NONE, act));
            }
        } else if (leConnected) {
            // Dual-mode device currently on LE Audio: offer one-tap switch back to A2DP codecs!
            out.add(new CodecOption("aptX Lossless (44.1 kHz / 24-bit)", false,
                    CODEC_APTX_ADAPTIVE, CODEC_ID_APTX_ADAPTIVE, "aptX Adaptive", null,
                    SAMPLE_RATE_44100, BITS_24, CHANNEL_STEREO, false));
            out.add(new CodecOption("aptX Adaptive (96 kHz / 24-bit)", false,
                    CODEC_APTX_ADAPTIVE, CODEC_ID_APTX_ADAPTIVE, "aptX Adaptive", null,
                    SAMPLE_RATE_96000, BITS_24, CHANNEL_STEREO, false));
            out.add(new CodecOption("LDAC", false, CODEC_LDAC, -1L, null, null,
                    SAMPLE_RATE_NONE, BITS_NONE, CHANNEL_NONE, false));
            out.add(new CodecOption("AAC", false, CODEC_AAC, -1L, null, null,
                    SAMPLE_RATE_NONE, BITS_NONE, CHANNEL_NONE, false));
            out.add(new CodecOption("SBC", false, CODEC_SBC, -1L, null, null,
                    SAMPLE_RATE_NONE, BITS_NONE, CHANNEL_NONE, false));
        }

        // 3. LE Audio (LC3) option for dual-mode devices
        if (leSupported || leConnected) {
            out.add(new CodecOption("LE Audio (LC3)", true, CODEC_LC3, -1L, null, null,
                    SAMPLE_RATE_NONE, BITS_NONE, CHANNEL_NONE, leConnected));
        }

        return out;
    }

    private static void applyCodecOption(
            final Activity activity,
            final ClassLoader cl,
            final Object manager,
            final Object cachedDevice,
            final Collection<?> group,
            final Object a2dpProfile,
            final BluetoothDevice device,
            final boolean wasLeConnected,
            final CodecOption opt
    ) {
        try {
            if (opt.isLeAudio) {
                setLeAudioEnabledSafe(cl, manager, cachedDevice, group, true);
                Toast.makeText(activity, "Switching to LE Audio (LC3)...", Toast.LENGTH_SHORT).show();
                scheduleRefreshBurst();
                return;
            }

            Toast.makeText(activity, "Switching to " + opt.label + "...", Toast.LENGTH_SHORT).show();

            if (wasLeConnected) {
                setLeAudioEnabledSafe(cl, manager, cachedDevice, group, false);
                // Wait for A2DP to connect after LE Audio turns off, then apply chosen codec
                Runnable applyDelayed = new Runnable() {
                    @Override
                    public void run() {
                        try {
                            Object svc = a2dpProfile != null ? getFieldValue(a2dpProfile, "mService") : null;
                            if (svc == null) return;
                            BluetoothDevice dev = findBestAudioDevice(cachedDevice, group, svc);
                            if (dev == null) dev = device;
                            if (getConnectionStateSafe(svc, dev) == BluetoothProfile.STATE_CONNECTED) {
                                sendCodecPreference(cl, svc, dev, opt);
                            }
                            refreshAllResumedActivities();
                        } catch (Throwable t) {
                            Log.w(TAG, "delayed codec apply error", t);
                        }
                    }
                };
                sMain.postDelayed(applyDelayed, 1600);
                sMain.postDelayed(applyDelayed, 3200);
            } else {
                Object svc = a2dpProfile != null ? getFieldValue(a2dpProfile, "mService") : null;
                if (svc != null) {
                    sendCodecPreference(cl, svc, device, opt);
                }
                scheduleRefreshBurst();
            }
        } catch (Throwable t) {
            Log.e(TAG, "applyCodecOption failed", t);
            Toast.makeText(activity, "Codec switch failed: " + t.getMessage(), Toast.LENGTH_SHORT).show();
        }
    }

    private static void sendCodecPreference(ClassLoader cl, Object a2dpService, BluetoothDevice device, CodecOption opt)
            throws Exception {
        Class<?> cfgClass = cl.loadClass("android.bluetooth.BluetoothCodecConfig");
        Class<?> typeClass = cl.loadClass("android.bluetooth.BluetoothCodecType");

        Object typeObj = opt.nativeCodecTypeObj;
        if (typeObj == null) {
            // Try reusing exact capability type from live codec status if available
            Object st = getCodecStatusSafe(a2dpService, device);
            if (st != null) {
                for (Object cap : getSelectableCodecs(st)) {
                    if (opt.codecId == CODEC_ID_APTX_ADAPTIVE && isAptxAdaptive(cap)) {
                        typeObj = callNoArg(cap, "getExtendedCodecType");
                        break;
                    } else if (getCodecTypeSafe(cap) == opt.codecType) {
                        typeObj = callNoArg(cap, "getExtendedCodecType");
                        break;
                    }
                }
            }
        }
        if (typeObj == null) {
            if (opt.codecId > 0 && opt.codecName != null) {
                Constructor<?> tc = typeClass.getDeclaredConstructor(int.class, long.class, String.class);
                tc.setAccessible(true);
                typeObj = tc.newInstance(opt.codecType, opt.codecId, opt.codecName);
            } else {
                Method createFromType = typeClass.getDeclaredMethod("createFromType", int.class);
                createFromType.setAccessible(true);
                typeObj = createFromType.invoke(null, opt.codecType);
            }
        }

        Constructor<?> cfgCtor = cfgClass.getDeclaredConstructor(
                typeClass, int.class, int.class, int.class, int.class,
                long.class, long.class, long.class, long.class);
        cfgCtor.setAccessible(true);
        Object cfg = cfgCtor.newInstance(
                typeObj,
                CODEC_PRIORITY_HIGHEST,
                opt.sampleRate,
                opt.bitsPerSample,
                opt.channelMode,
                opt.codecSpecific1, 0L, 0L, 0L
        );

        Method setPref = findMethod(a2dpService.getClass(), "setCodecConfigPreference", BluetoothDevice.class, cfgClass);
        if (setPref != null) {
            setPref.invoke(a2dpService, device, cfg);
            Log.i(TAG, "Applied codec preference: " + opt.label + " -> " + device.getAddress());
        }
    }

    private static void setLeAudioEnabledSafe(ClassLoader cl, Object manager, Object cachedDevice,
                                              Collection<?> group, boolean enabled) {
        try {
            Class<?> utilsClass = cl.loadClass("com.android.settings.bluetooth.Utils");
            List<Object> list = new ArrayList<Object>();
            if (group != null && !group.isEmpty()) {
                list.addAll(group);
            } else if (cachedDevice != null) {
                list.add(cachedDevice);
            }
            for (Method m : utilsClass.getDeclaredMethods()) {
                if ("setLeAudioEnabled".equals(m.getName()) && m.getParameterTypes().length == 3) {
                    m.setAccessible(true);
                    m.invoke(null, manager, list, enabled);
                    Log.i(TAG, "setLeAudioEnabled(" + enabled + ")");
                    return;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "setLeAudioEnabled failed", t);
        }
    }

    // =========================================================================
    // 4. CODEC DETECTION & FORMATTING HELPERS
    // =========================================================================

    private static String resolveActiveCodecBadge(Object cachedDevice, Collection<?> group, Object localBtManager) {
        Object profileManager = callNoArg(localBtManager, "getProfileManager");
        if (profileManager == null) return null;

        Object a2dpProfile = callNoArg(profileManager, "getA2dpProfile");
        Object a2dpService = a2dpProfile != null ? getFieldValue(a2dpProfile, "mService") : null;
        BluetoothDevice dev = findBestAudioDevice(cachedDevice, group, a2dpService);
        if (dev == null) return null;

        if (a2dpService != null && getConnectionStateSafe(a2dpService, dev) == BluetoothProfile.STATE_CONNECTED) {
            Object status = getCodecStatusSafe(a2dpService, dev);
            Object cfg = status != null ? callNoArg(status, "getCodecConfig") : null;
            if (cfg != null) {
                String name = formatShortCodecName(cfg);
                String sr = sampleRateShort(getIntNoArg(cfg, "getSampleRate"));
                String bps = bitsShort(getIntNoArg(cfg, "getBitsPerSample"));
                if (!sr.isEmpty() && !bps.isEmpty()) {
                    return name + " (" + sr + " / " + bps + ")";
                } else if (!sr.isEmpty()) {
                    return name + " (" + sr + ")";
                }
                return name;
            }
        }

        Object leProfile = callNoArg(profileManager, "getLeAudioProfile");
        if (isLeAudioConnected(cachedDevice, group, leProfile)) {
            return "LE Audio (LC3)";
        }
        return null;
    }

    private static boolean isAptxAdaptive(Object codecConfig) {
        if (codecConfig == null) return false;
        int type = getCodecTypeSafe(codecConfig);
        if (type == CODEC_APTX_ADAPTIVE) return true;
        Object ext = callNoArg(codecConfig, "getExtendedCodecType");
        if (ext != null) {
            long id = getLongNoArg(ext, "getCodecId");
            if (id == CODEC_ID_APTX_ADAPTIVE) return true;
            String n = (String) callNoArg(ext, "getCodecName");
            if (n != null) {
                String low = n.toLowerCase();
                if (low.contains("aptx") && (low.contains("adaptive") || low.contains("lossless"))) {
                    return true;
                }
            }
        }
        return false;
    }

    private static boolean isR22Lossless(Object codecConfig) {
        long spec3 = getLongNoArg(codecConfig, "getCodecSpecific3");
        return (spec3 & R2_2_MASK) == R2_2_AVAILABLE;
    }

    private static String formatShortCodecName(Object cfg) {
        if (isAptxAdaptive(cfg)) {
            int sr = getIntNoArg(cfg, "getSampleRate");
            long spec1 = getLongNoArg(cfg, "getCodecSpecific1");
            if (spec1 == APTX_MODE_ULTRA_LOW_LATENCY) {
                return "aptX Adaptive ULL";
            }
            if (spec1 == APTX_MODE_LOW_LATENCY) {
                return "aptX Adaptive LL";
            }
            if (isR22Lossless(cfg) && sr == SAMPLE_RATE_44100) {
                return "aptX Lossless";
            }
            return "aptX Adaptive";
        }
        int type = getCodecTypeSafe(cfg);
        Object ext = callNoArg(cfg, "getExtendedCodecType");
        return labelForCodecType(type, ext);
    }

    private static String formatDetailedCodecInfo(Object cfg) {
        StringBuilder sb = new StringBuilder();
        sb.append(formatShortCodecName(cfg));
        String sr = sampleRateShort(getIntNoArg(cfg, "getSampleRate"));
        String bps = bitsShort(getIntNoArg(cfg, "getBitsPerSample"));
        String ch = channelShort(getIntNoArg(cfg, "getChannelMode"));
        if (!sr.isEmpty()) sb.append(" \u2022 ").append(sr);
        if (!bps.isEmpty()) sb.append(" \u2022 ").append(bps);
        if (!ch.isEmpty()) sb.append(" \u2022 ").append(ch);
        return sb.toString();
    }

    private static String labelForCodecType(int type, Object extType) {
        switch (type) {
            case CODEC_SBC: return "SBC";
            case CODEC_AAC: return "AAC";
            case CODEC_APTX: return "aptX";
            case CODEC_APTX_HD: return "aptX HD";
            case CODEC_LDAC: return "LDAC";
            case CODEC_LC3: return "LC3";
            case CODEC_OPUS: return "Opus";
            case CODEC_LHDCV5: return "LHDC V5";
            case CODEC_APTX_ADAPTIVE: return "aptX Adaptive";
            default:
                if (extType != null) {
                    long id = getLongNoArg(extType, "getCodecId");
                    if (id == CODEC_ID_APTX_ADAPTIVE) return "aptX Adaptive";
                    if (id == CODEC_ID_LHDCV5) return "LHDC V5";
                    String n = (String) callNoArg(extType, "getCodecName");
                    if (n != null && !n.isEmpty() && !n.startsWith("UNKNOWN")) return n;
                }
                return "HD Audio";
        }
    }

    private static String sampleRateShort(int sr) {
        switch (sr) {
            case SAMPLE_RATE_44100: return "44.1 kHz";
            case SAMPLE_RATE_48000: return "48 kHz";
            case SAMPLE_RATE_88200: return "88.2 kHz";
            case SAMPLE_RATE_96000: return "96 kHz";
            case SAMPLE_RATE_176400: return "176.4 kHz";
            case SAMPLE_RATE_192000: return "192 kHz";
            default: return "";
        }
    }

    private static String bitsShort(int bps) {
        switch (bps) {
            case BITS_16: return "16-bit";
            case BITS_24: return "24-bit";
            case BITS_32: return "32-bit";
            default: return "";
        }
    }

    private static String channelShort(int ch) {
        switch (ch) {
            case CHANNEL_MONO: return "Mono";
            case CHANNEL_STEREO: return "Stereo";
            default: return "";
        }
    }

    private static Object findCapByType(List<Object> caps, int wanted) {
        for (Object c : caps) {
            if (getCodecTypeSafe(c) == wanted) return c;
        }
        return null;
    }

    private static BluetoothDevice findBestAudioDevice(Object primaryCached, Collection<?> group, Object a2dpService) {
        Set<BluetoothDevice> candidates = new LinkedHashSet<BluetoothDevice>();
        BluetoothDevice p = (BluetoothDevice) callNoArg(primaryCached, "getDevice");
        if (p != null) candidates.add(p);
        if (group != null) {
            for (Object item : group) {
                if (item != null) {
                    BluetoothDevice d = (BluetoothDevice) callNoArg(item, "getDevice");
                    if (d != null) candidates.add(d);
                }
            }
        }
        if (a2dpService != null) {
            for (BluetoothDevice d : candidates) {
                if (getConnectionStateSafe(a2dpService, d) == BluetoothProfile.STATE_CONNECTED) {
                    return d;
                }
            }
        }
        return candidates.isEmpty() ? null : candidates.iterator().next();
    }

    private static boolean isLeAudioConnected(Object primaryCached, Collection<?> group, Object leProfile) {
        if (leProfile == null) return false;
        List<Object> items = new ArrayList<Object>();
        items.add(primaryCached);
        if (group != null) items.addAll(group);
        for (Object item : items) {
            if (item == null) continue;
            BluetoothDevice dev = (BluetoothDevice) callNoArg(item, "getDevice");
            if (dev == null) continue;
            Object st = callOneArg(leProfile, "getConnectionStatus", BluetoothDevice.class, dev);
            if (st instanceof Integer && ((Integer) st) == BluetoothProfile.STATE_CONNECTED) {
                return true;
            }
        }
        return false;
    }

    private static boolean supportsLeAudio(Object primaryCached, Collection<?> group, Object leProfile) {
        if (leProfile == null) return false;
        return hasProfileInCached(primaryCached, group, leProfile);
    }

    private static boolean supportsA2dp(Object primaryCached, Collection<?> group, Object a2dpProfile) {
        if (a2dpProfile == null) return false;
        return hasProfileInCached(primaryCached, group, a2dpProfile);
    }

    private static boolean hasProfileInCached(Object primaryCached, Collection<?> group, Object wantedProfile) {
        List<Object> items = new ArrayList<Object>();
        items.add(primaryCached);
        if (group != null) items.addAll(group);
        for (Object item : items) {
            if (item == null) continue;
            Object profs = callNoArg(item, "getProfiles");
            if (profs instanceof Collection) {
                for (Object p : (Collection<?>) profs) {
                    if (p != null && p.getClass() == wantedProfile.getClass()) return true;
                }
            }
        }
        return false;
    }

    // =========================================================================
    // 5. REFLECTION HELPERS
    // =========================================================================

    private static int getCodecTypeSafe(Object cfg) {
        return getIntNoArg(cfg, "getCodecType", -1);
    }

    private static int getConnectionStateSafe(Object svc, BluetoothDevice dev) {
        Object res = callOneArg(svc, "getConnectionState", BluetoothDevice.class, dev);
        return (res instanceof Integer) ? (Integer) res : BluetoothProfile.STATE_DISCONNECTED;
    }

    private static Object getCodecStatusSafe(Object a2dpService, BluetoothDevice dev) {
        return callOneArg(a2dpService, "getCodecStatus", BluetoothDevice.class, dev);
    }

    @SuppressWarnings("unchecked")
    private static List<Object> getSelectableCodecs(Object status) {
        Object res = callNoArg(status, "getCodecsSelectableCapabilities");
        return (res instanceof List) ? (List<Object>) res : Collections.<Object>emptyList();
    }

    private static int getIntNoArg(Object target, String name) {
        return getIntNoArg(target, name, 0);
    }

    private static int getIntNoArg(Object target, String name, int def) {
        Object v = callNoArg(target, name);
        return (v instanceof Integer) ? (Integer) v : def;
    }

    private static long getLongNoArg(Object target, String name) {
        Object v = callNoArg(target, name);
        return (v instanceof Long) ? (Long) v : 0L;
    }

    private static Object callNoArg(Object target, String name) {
        if (target == null) return null;
        try {
            Method m = findMethod(target.getClass(), name);
            if (m != null) return m.invoke(target);
        } catch (Throwable ignored) {}
        return null;
    }

    private static Object callOneArg(Object target, String name, Class<?> paramType, Object arg) {
        if (target == null) return null;
        try {
            Method m = findMethod(target.getClass(), name, paramType);
            if (m != null) return m.invoke(target, arg);
        } catch (Throwable ignored) {}
        return null;
    }

    private static Method findMethod(Class<?> cls, String name, Class<?>... params) {
        Class<?> c = cls;
        while (c != null) {
            try {
                Method m = c.getDeclaredMethod(name, params);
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
                if (name.equals(m.getName()) && m.getParameterTypes().length == arity) {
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

    private static Object getFieldValue(Object target, String name) {
        if (target == null) return null;
        try {
            Field f = findField(target.getClass(), name);
            if (f != null) return f.get(target);
        } catch (Throwable ignored) {}
        return null;
    }
}
