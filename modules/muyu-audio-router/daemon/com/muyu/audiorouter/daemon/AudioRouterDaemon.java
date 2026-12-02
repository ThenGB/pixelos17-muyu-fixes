package com.muyu.audiorouter.daemon;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioRecordingConfiguration;
import android.media.MediaRecorder;
import android.media.VolumeShaper;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Privileged root/system Audio Routing, Per-App Volume & Multi-Audio-Focus Daemon (v2.0).
 * Runs via app_process (zero Vector/LSPosed, zero metamodule).
 *
 * Capabilities:
 *  - Global Default Output & Mic Routing (setPreferredDeviceForStrategy / setPreferredDeviceForCapturePreset)
 *  - Multi Audio Focus (AudioManager.setMultiAudioFocusEnabled) — simultaneous multi-app playback
 *  - True Simultaneous Per-App Output Device Routing (Dynamic AudioPolicy + ROUTE_FLAG_RENDER + RULE_MATCH_UID)
 *  - Real-time Per-App Volume & Mute (AudioPlaybackCallback + PlayerProxy VolumeShaper/setVolume)
 *  - Bluetooth A2DP Codec / Sample Rate / Bit Depth / Channel control
 *  - Fast Loopback HTTP JSON API on 127.0.0.1:47621 shared by Audio Router, Android Settings & SystemUI OSD
 */
public final class AudioRouterDaemon {
    private static final String TAG = "MuyuAudioRouterd";
    private static final int PORT = 47621;
    private static final String CONFIG_DIR = "/data/adb/muyu_audio_router";
    private static final String CONFIG_FILE = CONFIG_DIR + "/config.json";

    private static final int CODEC_SBC = 0;
    private static final int CODEC_AAC = 1;
    private static final int CODEC_APTX = 2;
    private static final int CODEC_APTX_HD = 3;
    private static final int CODEC_LDAC = 4;
    private static final int CODEC_OPUS = 6;
    private static final int CODEC_LHDCV5 = 7;
    private static final int CODEC_APTX_ADAPTIVE = 8;
    private static final long CODEC_ID_APTX_ADAPTIVE = 0x00ad00d7ffL;

    // Custom VolumeShaper ID (avoids Android system duck=1, fade=2)
    private static final int SHAPER_ID_PER_APP = 77;
    private static final int RULE_MATCH_UID = 4;
    private static final int MIX_ROLE_PLAYERS = 0;
    private static final int ROUTE_FLAG_RENDER = 1;

    private static final int[] CAPTURE_PRESETS = new int[]{
            MediaRecorder.AudioSource.MIC,
            MediaRecorder.AudioSource.CAMCORDER,
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            MediaRecorder.AudioSource.UNPROCESSED,
            10 /* VOICE_PERFORMANCE */
    };

    private static Context sCtx;
    private static AudioManager sAudio;
    private static Handler sMainHandler;
    private static volatile BluetoothProfile sA2dpProxy;
    private static volatile JSONObject sConfig = new JSONObject();

    // Dynamic AudioPolicy for true simultaneous Per-App Output Routing
    private static final Object sPolicyLock = new Object();
    private static volatile Object sDynamicPolicy = null;
    private static volatile String sPolicySignature = "";
    private static volatile String sDynamicPolicyStatus = "Idle";

    // Per-App Volume runtime state
    private static final Map<Integer, Float> sPiidAppliedGain = new ConcurrentHashMap<>();
    private static final Set<Integer> sPiidHasShaper = Collections.newSetFromMap(new ConcurrentHashMap<Integer, Boolean>());
    private static final Map<String, RecentAppInfo> sRecentApps = new ConcurrentHashMap<>();

    // Runtime effective tracking
    private static volatile String sLastAppliedAppOut = "";
    private static volatile String sLastAppliedAppIn = "";
    private static volatile String sActiveProfileStatus = "Default Profile";
    private static volatile String sLastError = "";

    private static final ExecutorService sHttpPool = Executors.newFixedThreadPool(6);

    private static final class RecentAppInfo {
        final String pkg;
        final int uid;
        final String label;
        volatile boolean playing;
        volatile int routedDeviceId;
        volatile String routedDeviceName;
        volatile long lastSeenMs;

        RecentAppInfo(String pkg, int uid, String label) {
            this.pkg = pkg;
            this.uid = uid;
            this.label = label;
            this.routedDeviceName = "";
        }
    }

    public static void main(String[] args) {
        try {
            Looper.prepareMainLooper();
            sMainHandler = new Handler(Looper.getMainLooper());
            sCtx = createSystemContext();
            if (sCtx == null) {
                Log.e(TAG, "Failed to obtain system Context");
                return;
            }
            sAudio = (AudioManager) sCtx.getSystemService(Context.AUDIO_SERVICE);
            connectBluetoothA2dp();
            loadConfig();

            // Register live AudioPlaybackCallback for zero-lag Per-App Volume enforcement
            registerPlaybackCallbackSafe();

            // Register AudioDeviceCallback so hot-plug BT/USB immediately refreshes simultaneous UID routing
            registerDeviceCallbackSafe();

            // Apply saved global defaults, Multi Audio Focus, Per-App Policy & Volumes on startup
            sMainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    applyAllConfigSafe();
                }
            }, 1500);

            // Start loopback HTTP control server on 127.0.0.1:47621
            Thread serverThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    runHttpServer();
                }
            }, "MuyuAudioHttp");
            serverThread.setDaemon(true);
            serverThread.start();

            // Start lightweight Per-App Profile & Volume reconciliation watcher
            Thread watcherThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    runPerAppWatcher();
                }
            }, "MuyuAudioWatcher");
            watcherThread.setDaemon(true);
            watcherThread.start();

            Log.i(TAG, "MuyuAudioRouterd v2.0 started on 127.0.0.1:" + PORT);
            Looper.loop();
        } catch (Throwable t) {
            Log.e(TAG, "Fatal error in AudioRouterDaemon", t);
        }
    }

    private static Context createSystemContext() throws Exception {
        Class<?> atClass = Class.forName("android.app.ActivityThread");
        Method sysMain = atClass.getDeclaredMethod("systemMain");
        sysMain.setAccessible(true);
        Object at = sysMain.invoke(null);
        Method getSysCtx = atClass.getDeclaredMethod("getSystemContext");
        getSysCtx.setAccessible(true);
        return (Context) getSysCtx.invoke(at);
    }

    private static void connectBluetoothA2dp() {
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null) return;
            adapter.getProfileProxy(sCtx, new BluetoothProfile.ServiceListener() {
                @Override
                public void onServiceConnected(int profile, BluetoothProfile proxy) {
                    if (profile == BluetoothProfile.A2DP) {
                        sA2dpProxy = proxy;
                        Log.i(TAG, "Connected to BluetoothA2dp proxy");
                    }
                }
                @Override
                public void onServiceDisconnected(int profile) {
                    if (profile == BluetoothProfile.A2DP) sA2dpProxy = null;
                }
            }, BluetoothProfile.A2DP);
        } catch (Throwable t) {
            Log.w(TAG, "connectBluetoothA2dp warning", t);
        }
    }

    private static void registerPlaybackCallbackSafe() {
        if (sAudio == null) return;
        try {
            sAudio.registerAudioPlaybackCallback(new AudioManager.AudioPlaybackCallback() {
                @Override
                public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                    enforceAllPerAppVolumes(configs);
                }
            }, sMainHandler);
            Log.i(TAG, "Registered live AudioPlaybackCallback for Per-App Volume");
        } catch (Throwable t) {
            Log.w(TAG, "registerPlaybackCallbackSafe warning", t);
        }
    }

    private static void registerDeviceCallbackSafe() {
        if (sAudio == null) return;
        try {
            sAudio.registerAudioDeviceCallback(new AudioDeviceCallback() {
                @Override
                public void onAudioDevicesAdded(AudioDeviceInfo[] addedDevices) {
                    sMainHandler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            rebuildDynamicPerAppPolicy(true);
                            JSONObject defOut = sConfig.optJSONObject("defaultOutput");
                            if (defOut != null) applyOutputProfile(defOut);
                        }
                    }, 400);
                }

                @Override
                public void onAudioDevicesRemoved(AudioDeviceInfo[] removedDevices) {
                    sMainHandler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            rebuildDynamicPerAppPolicy(true);
                        }
                    }, 300);
                }
            }, sMainHandler);
            Log.i(TAG, "Registered live AudioDeviceCallback for hot-plug routing");
        } catch (Throwable t) {
            Log.w(TAG, "registerDeviceCallbackSafe warning", t);
        }
    }

    // =========================================================================
    // CONFIG PERSISTENCE (/data/adb/muyu_audio_router/config.json)
    // =========================================================================

    private static synchronized void loadConfig() {
        try {
            File f = new File(CONFIG_FILE);
            if (!f.exists()) {
                sConfig = createDefaultConfig();
                saveConfigLocked();
                return;
            }
            byte[] buf = new byte[(int) f.length()];
            try (FileInputStream fis = new FileInputStream(f)) {
                int r = fis.read(buf);
                if (r > 0) {
                    sConfig = new JSONObject(new String(buf, 0, r, StandardCharsets.UTF_8));
                } else {
                    sConfig = createDefaultConfig();
                }
            }
            // Migrate v1 config cleanly
            if (!sConfig.has("multiAudioFocus")) sConfig.put("multiAudioFocus", false);
            if (!sConfig.has("appVolumes")) sConfig.put("appVolumes", new JSONObject());
            if (!sConfig.has("perApp")) sConfig.put("perApp", new JSONObject());
        } catch (Throwable t) {
            Log.w(TAG, "loadConfig failed, using defaults", t);
            sConfig = createDefaultConfig();
        }
    }

    private static JSONObject createDefaultConfig() {
        JSONObject root = new JSONObject();
        try {
            JSONObject out = new JSONObject();
            out.put("type", 0); // 0 = Auto
            out.put("address", "");
            out.put("name", "System Default (Auto)");
            out.put("sampleRate", 0); // 0 = Auto
            out.put("bitDepth", 0);   // 0 = Auto
            out.put("channelMode", 0); // 0 = Auto/Stereo
            out.put("mixerBehavior", 0); // 0 = Default, 1 = Bit-Perfect
            out.put("btCodec", -1);   // -1 = Auto

            JSONObject in = new JSONObject();
            in.put("type", 0);
            in.put("address", "");
            in.put("name", "System Default (Auto)");
            in.put("sampleRate", 48000);
            in.put("channels", 1);
            in.put("audioSource", MediaRecorder.AudioSource.MIC);
            in.put("gainDb", 0);
            in.put("aec", true);
            in.put("ns", true);
            in.put("agc", false);

            root.put("defaultOutput", out);
            root.put("defaultInput", in);
            root.put("multiAudioFocus", false);
            root.put("appVolumes", new JSONObject());
            root.put("perApp", new JSONObject());
        } catch (Throwable ignored) {}
        return root;
    }

    private static synchronized void saveConfigLocked() {
        try {
            File dir = new File(CONFIG_DIR);
            if (!dir.exists()) dir.mkdirs();
            try (FileOutputStream fos = new FileOutputStream(CONFIG_FILE)) {
                fos.write(sConfig.toString(2).getBytes(StandardCharsets.UTF_8));
            }
        } catch (Throwable t) {
            Log.e(TAG, "saveConfig failed", t);
        }
    }

    // =========================================================================
    // MULTI AUDIO FOCUS ENGINE (NATIVE ANDROID 17 MediaFocusControl)
    // =========================================================================

    private static boolean isMultiAudioFocusLive() {
        if (sAudio == null) return sConfig.optBoolean("multiAudioFocus", false);
        try {
            Object res = callNoArg(sAudio, "isMultiAudioFocusEnabled");
            if (res instanceof Boolean) return (Boolean) res;
        } catch (Throwable ignored) {}
        return sConfig.optBoolean("multiAudioFocus", false);
    }

    private static void applyMultiAudioFocus(boolean enabled) {
        if (sAudio == null) return;
        try {
            callMethod(sAudio, "setMultiAudioFocusEnabled",
                    new Class<?>[]{boolean.class}, new Object[]{enabled});
            try {
                Settings.Global.putInt(sCtx.getContentResolver(), "muyu_multi_audio_focus", enabled ? 1 : 0);
            } catch (Throwable ignored) {}
            Log.i(TAG, "Multi Audio Focus set to " + enabled + " (live=" + isMultiAudioFocusLive() + ")");
        } catch (Throwable t) {
            sLastError = "multiAudioFocus: " + t.getMessage();
            Log.e(TAG, "applyMultiAudioFocus failed", t);
        }
    }

    // =========================================================================
    // REAL-TIME PER-APP VOLUME ENGINE (AudioPlaybackConfiguration + PlayerProxy)
    // =========================================================================

    private static float volumePctToGain(int pct, boolean muted) {
        if (muted || pct <= 0) return 0.0f;
        if (pct >= 100) return 1.0f;
        // Perceptual curve (power 1.5): 50% -> ~-9dB, 20% -> ~-21dB, 100% -> 0dB
        double norm = pct / 100.0;
        return (float) Math.max(0.001, Math.min(1.0, Math.pow(norm, 1.5)));
    }

    private static int getSavedAppVolumePct(String pkg) {
        JSONObject vols = sConfig.optJSONObject("appVolumes");
        if (vols != null && vols.has(pkg)) {
            JSONObject o = vols.optJSONObject(pkg);
            if (o != null) return Math.max(0, Math.min(100, o.optInt("volumePct", 100)));
        }
        return 100;
    }

    private static boolean getSavedAppMuted(String pkg) {
        JSONObject vols = sConfig.optJSONObject("appVolumes");
        if (vols != null && vols.has(pkg)) {
            JSONObject o = vols.optJSONObject(pkg);
            if (o != null) return o.optBoolean("muted", false);
        }
        return false;
    }

    private static void enforceAllPerAppVolumes(List<AudioPlaybackConfiguration> configs) {
        if (sAudio == null || sCtx == null) return;
        try {
            if (configs == null) {
                configs = sAudio.getActivePlaybackConfigurations();
            }
            if (configs == null) return;

            PackageManager pm = sCtx.getPackageManager();
            long now = System.currentTimeMillis();
            Set<Integer> livePiids = new HashSet<>();
            Set<String> currentlyPlayingPkgs = new HashSet<>();

            for (AudioPlaybackConfiguration cfg : configs) {
                if (cfg == null) continue;
                Integer piidObj = (Integer) callNoArg(cfg, "getPlayerInterfaceId");
                Integer uidObj = (Integer) callNoArg(cfg, "getClientUid");
                Integer stateObj = (Integer) callNoArg(cfg, "getPlayerState");
                if (piidObj == null || uidObj == null) continue;
                int piid = piidObj;
                int uid = uidObj;
                int state = stateObj != null ? stateObj : 0;
                livePiids.add(piid);

                // Ignore system UI / sound effects uid 1000 / 10167 unless explicitly configured
                if (uid <= 1000) continue;

                String[] pkgs = pm.getPackagesForUid(uid);
                if (pkgs == null || pkgs.length == 0) continue;
                String pkg = pkgs[0];
                if ("com.android.systemui".equals(pkg) || "android".equals(pkg)) continue;

                // Track active / recent playback apps for live Mixer UI
                boolean isStarted = (state == 2 /* PLAYER_STATE_STARTED */);
                boolean isPaused = (state == 3 /* PLAYER_STATE_PAUSED */);
                boolean isRelevant = isStarted || isPaused;

                AudioAttributes aa = cfg.getAudioAttributes();
                int usage = aa != null ? aa.getUsage() : AudioAttributes.USAGE_UNKNOWN;
                boolean isMediaLike = (usage == AudioAttributes.USAGE_MEDIA
                        || usage == AudioAttributes.USAGE_GAME
                        || usage == AudioAttributes.USAGE_UNKNOWN
                        || usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
                        || usage == AudioAttributes.USAGE_ASSISTANT
                        || usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE);

                if (isRelevant && isMediaLike) {
                    RecentAppInfo info = sRecentApps.get(pkg);
                    if (info == null) {
                        info = new RecentAppInfo(pkg, uid, resolveAppLabel(pm, pkg));
                        sRecentApps.put(pkg, info);
                    }
                    info.lastSeenMs = now;
                    if (isStarted) {
                        currentlyPlayingPkgs.add(pkg);
                        info.playing = true;
                    }
                    // Capture routed device name from configuration if available
                    AudioDeviceInfo dev = getPlaybackDeviceSafe(cfg);
                    if (dev != null) {
                        info.routedDeviceId = dev.getId();
                        info.routedDeviceName = friendlyDeviceName(dev);
                    }
                }

                // Apply per-app volume/mute to this player!
                int pct = getSavedAppVolumePct(pkg);
                boolean muted = getSavedAppMuted(pkg);
                float targetGain = volumePctToGain(pct, muted);

                Float prevApplied = sPiidAppliedGain.get(piid);
                boolean needsApply = (prevApplied == null && (pct < 100 || muted))
                        || (prevApplied != null && Math.abs(prevApplied - targetGain) > 0.002f);

                if (needsApply) {
                    float fromGain = (prevApplied != null) ? prevApplied : 1.0f;
                    applyGainToPlayer(cfg, piid, fromGain, targetGain);
                }
            }

            // Update playing status & prune stale apps older than 5 minutes
            Iterator<Map.Entry<String, RecentAppInfo>> it = sRecentApps.entrySet().iterator();
            while (it.hasNext()) {
                Map.Entry<String, RecentAppInfo> e = it.next();
                if (!currentlyPlayingPkgs.contains(e.getKey())) {
                    e.getValue().playing = false;
                }
                if (now - e.getValue().lastSeenMs > 300_000L && !e.getValue().playing) {
                    it.remove();
                }
            }

            // Clean up released piids
            sPiidAppliedGain.keySet().retainAll(livePiids);
            sPiidHasShaper.retainAll(livePiids);
        } catch (Throwable t) {
            Log.w(TAG, "enforceAllPerAppVolumes warning", t);
        }
    }

    private static void applyGainToPlayer(AudioPlaybackConfiguration cfg, int piid, float fromGain, float targetGain) {
        try {
            Object proxy = callNoArg(cfg, "getPlayerProxy");
            if (proxy == null) return;

            boolean appliedViaShaper = false;
            try {
                // Use dedicated VolumeShaper ID (77) — multiplicative inside AudioFlinger,
                // survives apps calling AudioTrack.setVolume(1.0f)!
                Constructor<VolumeShaper.Configuration> ctor = VolumeShaper.Configuration.class.getDeclaredConstructor(
                        int.class, int.class, int.class, double.class, int.class, float[].class, float[].class);
                ctor.setAccessible(true);
                float[] times = new float[]{0.0f, 1.0f};
                float[] vols = new float[]{
                        Math.max(0.0f, Math.min(1.0f, fromGain)),
                        Math.max(0.0f, Math.min(1.0f, targetGain))
                };
                // TYPE_SCALE = 1, OPTION_FLAG_CLOCK_TIME = 2, INTERPOLATOR_TYPE_LINEAR = 1
                VolumeShaper.Configuration shaperCfg = ctor.newInstance(
                        1, SHAPER_ID_PER_APP, 2, 15.0, 1, times, vols);

                VolumeShaper.Operation op;
                if (sPiidHasShaper.contains(piid)) {
                    Class<?> opBuilderCls = Class.forName("android.media.VolumeShaper$Operation$Builder");
                    Object opBuilder = opBuilderCls.getConstructor(VolumeShaper.Operation.class)
                            .newInstance(VolumeShaper.Operation.PLAY);
                    callMethod(opBuilder, "replace",
                            new Class<?>[]{int.class, boolean.class},
                            new Object[]{SHAPER_ID_PER_APP, Boolean.TRUE});
                    op = (VolumeShaper.Operation) callNoArg(opBuilder, "build");
                } else {
                    op = VolumeShaper.Operation.PLAY;
                }

                Method applyShaper = proxy.getClass().getMethod("applyVolumeShaper",
                        VolumeShaper.Configuration.class, VolumeShaper.Operation.class);
                applyShaper.invoke(proxy, shaperCfg, op);
                sPiidHasShaper.add(piid);
                appliedViaShaper = true;
            } catch (Throwable shaperErr) {
                Log.w(TAG, "VolumeShaper failed for piid=" + piid + ", falling back to setVolume: " + shaperErr.getMessage());
            }

            if (!appliedViaShaper) {
                Method setVol = proxy.getClass().getMethod("setVolume", float.class);
                setVol.invoke(proxy, targetGain);
            }

            sPiidAppliedGain.put(piid, targetGain);
        } catch (Throwable t) {
            Log.w(TAG, "applyGainToPlayer failed piid=" + piid, t);
        }
    }

    private static void applyPerAppVolumeImmediate(String targetPkg, int pct, boolean muted) {
        if (sAudio == null || sCtx == null || targetPkg == null) return;
        try {
            PackageManager pm = sCtx.getPackageManager();
            List<AudioPlaybackConfiguration> configs = sAudio.getActivePlaybackConfigurations();
            if (configs == null) return;
            float targetGain = volumePctToGain(pct, muted);

            for (AudioPlaybackConfiguration cfg : configs) {
                if (cfg == null) continue;
                Integer piidObj = (Integer) callNoArg(cfg, "getPlayerInterfaceId");
                Integer uidObj = (Integer) callNoArg(cfg, "getClientUid");
                if (piidObj == null || uidObj == null) continue;
                String[] pkgs = pm.getPackagesForUid(uidObj);
                if (pkgs == null) continue;
                for (String p : pkgs) {
                    if (targetPkg.equals(p)) {
                        Float prev = sPiidAppliedGain.get(piidObj);
                        float fromGain = prev != null ? prev : 1.0f;
                        applyGainToPlayer(cfg, piidObj, fromGain, targetGain);
                        break;
                    }
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "applyPerAppVolumeImmediate warning", t);
        }
    }

    // =========================================================================
    // TRUE SIMULTANEOUS PER-APP OUTPUT ROUTING (Dynamic AudioPolicy + AudioMix)
    // =========================================================================

    private static void rebuildDynamicPerAppPolicy(boolean force) {
        if (sAudio == null || sCtx == null) return;
        synchronized (sPolicyLock) {
            try {
                JSONObject perApp = sConfig.optJSONObject("perApp");
                PackageManager pm = sCtx.getPackageManager();

                // Group UIDs by target connected AudioDeviceInfo (key = type + "|" + address)
                Map<String, AudioDeviceInfo> targetDevices = new LinkedHashMap<>();
                Map<String, List<Integer>> deviceToUids = new LinkedHashMap<>();
                StringBuilder sigBuilder = new StringBuilder();

                if (perApp != null) {
                    List<String> keys = new ArrayList<>();
                    Iterator<String> it = perApp.keys();
                    while (it.hasNext()) keys.add(it.next());
                    Collections.sort(keys);

                    for (String pkg : keys) {
                        JSONObject prof = perApp.optJSONObject(pkg);
                        if (prof == null) continue;
                        int outType = prof.optInt("outType", 0);
                        if (outType <= 0) continue;
                        String outAddr = prof.optString("outAddr", "");

                        AudioDeviceInfo targetDev = findDevice(AudioManager.GET_DEVICES_OUTPUTS, outType, outAddr);
                        if (targetDev == null) continue;

                        int uid = resolveUid(pm, pkg);
                        if (uid <= 1000) continue;

                        String devKey = targetDev.getType() + "|" + (targetDev.getAddress() != null ? targetDev.getAddress() : "");
                        targetDevices.put(devKey, targetDev);
                        List<Integer> uidList = deviceToUids.get(devKey);
                        if (uidList == null) {
                            uidList = new ArrayList<>();
                            deviceToUids.put(devKey, uidList);
                        }
                        if (!uidList.contains(uid)) {
                            uidList.add(uid);
                            sigBuilder.append(uid).append("->").append(devKey).append(";");
                        }
                    }
                }

                String newSig = sigBuilder.toString();
                if (!force && newSig.equals(sPolicySignature)) {
                    return;
                }

                // Unregister existing dynamic policy first
                if (sDynamicPolicy != null) {
                    try {
                        callMethod(sAudio, "unregisterAudioPolicy",
                                new Class<?>[]{sDynamicPolicy.getClass()}, new Object[]{sDynamicPolicy});
                    } catch (Throwable ignored) {}
                    sDynamicPolicy = null;
                }

                sPolicySignature = newSig;
                if (targetDevices.isEmpty()) {
                    sDynamicPolicyStatus = "Idle";
                    Log.i(TAG, "Dynamic per-app AudioPolicy cleared (no per-app output routes)");
                    return;
                }

                Class<?> ruleBuilderCls = Class.forName("android.media.audiopolicy.AudioMixingRule$Builder");
                Class<?> mixBuilderCls = Class.forName("android.media.audiopolicy.AudioMix$Builder");
                Class<?> mixCls = Class.forName("android.media.audiopolicy.AudioMix");
                Class<?> policyBuilderCls = Class.forName("android.media.audiopolicy.AudioPolicy$Builder");
                Class<?> policyCls = Class.forName("android.media.audiopolicy.AudioPolicy");

                Object policyBuilder = policyBuilderCls.getConstructor(Context.class).newInstance(sCtx);
                callMethod(policyBuilder, "setLooper", new Class<?>[]{Looper.class}, new Object[]{Looper.getMainLooper()});

                int mixCount = 0;
                for (Map.Entry<String, AudioDeviceInfo> entry : targetDevices.entrySet()) {
                    String devKey = entry.getKey();
                    AudioDeviceInfo dev = entry.getValue();
                    List<Integer> uids = deviceToUids.get(devKey);
                    if (uids == null || uids.isEmpty()) continue;

                    Object ruleBuilder = ruleBuilderCls.getConstructor().newInstance();
                    callMethod(ruleBuilder, "setTargetMixRole", new Class<?>[]{int.class}, new Object[]{MIX_ROLE_PLAYERS});
                    for (Integer uid : uids) {
                        callMethod(ruleBuilder, "addMixRule",
                                new Class<?>[]{int.class, Object.class}, new Object[]{RULE_MATCH_UID, uid});
                    }
                    Object rule = callNoArg(ruleBuilder, "build");
                    if (rule == null) continue;

                    AudioFormat fmt = new AudioFormat.Builder()
                            .setSampleRate(48000)
                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                            .build();

                    Object mixBuilder = mixBuilderCls.getConstructor(rule.getClass()).newInstance(rule);
                    callMethod(mixBuilder, "setRouteFlags", new Class<?>[]{int.class}, new Object[]{ROUTE_FLAG_RENDER});
                    callMethod(mixBuilder, "setDevice", new Class<?>[]{AudioDeviceInfo.class}, new Object[]{dev});
                    callMethod(mixBuilder, "setFormat", new Class<?>[]{AudioFormat.class}, new Object[]{fmt});
                    Object mix = callNoArg(mixBuilder, "build");
                    if (mix != null) {
                        callMethod(policyBuilder, "addMix", new Class<?>[]{mixCls}, new Object[]{mix});
                        mixCount++;
                    }
                }

                if (mixCount > 0) {
                    Object policy = callNoArg(policyBuilder, "build");
                    Object regRes = callMethod(sAudio, "registerAudioPolicy",
                            new Class<?>[]{policyCls}, new Object[]{policy});
                    int rc = (regRes instanceof Integer) ? (Integer) regRes : -1;
                    if (rc == 0) {
                        sDynamicPolicy = policy;
                        sDynamicPolicyStatus = "Active (" + mixCount + " UID mix" + (mixCount > 1 ? "es" : "") + ")";
                        Log.i(TAG, "Registered simultaneous per-app AudioPolicy: " + newSig + " (rc=0)");
                    } else {
                        sDynamicPolicyStatus = "Fallback (rc=" + rc + ")";
                        Log.w(TAG, "registerAudioPolicy returned rc=" + rc + " for " + newSig);
                    }
                }
            } catch (Throwable t) {
                sDynamicPolicyStatus = "Error: " + t.getMessage();
                Log.e(TAG, "rebuildDynamicPerAppPolicy error", t);
            }
        }
    }

    // =========================================================================
    // GLOBAL & PER-APP ROUTING, MIXER SAMPLE RATE & BLUETOOTH CODEC ENGINE
    // =========================================================================

    private static synchronized void applyAllConfigSafe() {
        try {
            applyMultiAudioFocus(sConfig.optBoolean("multiAudioFocus", false));
            JSONObject defOut = sConfig.optJSONObject("defaultOutput");
            JSONObject defIn = sConfig.optJSONObject("defaultInput");
            if (defOut != null) applyOutputProfile(defOut);
            if (defIn != null) applyInputProfile(defIn);
            rebuildDynamicPerAppPolicy(true);
            enforceAllPerAppVolumes(null);
            sLastAppliedAppOut = "";
            sLastAppliedAppIn = "";
            sActiveProfileStatus = buildActiveStatusSummary();
        } catch (Throwable t) {
            sLastError = String.valueOf(t);
            Log.e(TAG, "applyAllConfigSafe error", t);
        }
    }

    private static String buildActiveStatusSummary() {
        boolean maf = isMultiAudioFocusLive();
        if (sDynamicPolicy != null) {
            return (maf ? "Multi-Audio + " : "") + "Per-App Routing (" + sDynamicPolicyStatus + ")";
        }
        return maf ? "Multi-Audio Focus Active" : "Default Profile";
    }

    private static void applyOutputProfile(JSONObject prof) {
        if (sAudio == null || prof == null) return;
        int wantedType = prof.optInt("type", 0);
        String wantedAddr = prof.optString("address", "");
        int sampleRate = prof.optInt("sampleRate", 0);
        int bitDepth = prof.optInt("bitDepth", 0);
        int channelMode = prof.optInt("channelMode", 0);
        int mixerBehavior = prof.optInt("mixerBehavior", 0);
        int btCodec = prof.optInt("btCodec", -1);

        try {
            List<?> strategies = getAudioProductStrategies();
            if (wantedType <= 0) {
                for (Object strat : strategies) {
                    if (isMediaOrCommStrategy(strat)) {
                        callMethod(sAudio, "removePreferredDeviceForStrategy",
                                new Class<?>[]{strat.getClass()}, new Object[]{strat});
                    }
                }
                clearCommunicationDeviceSafe();
                // Even in Auto mode, apply mixer attributes to any connected USB DAC if configured!
                AudioDeviceInfo usb = findFirstConnectedUsbOut();
                if (usb != null) {
                    applyMixerAttributes(usb, sampleRate, bitDepth, mixerBehavior);
                }
                if (btCodec >= 0 || sampleRate > 0 || bitDepth > 0 || channelMode > 0) {
                    applyBluetoothCodecConfig("", btCodec, sampleRate, bitDepth, channelMode);
                }
                Log.i(TAG, "Output routing reset to Auto (System Default)");
            } else {
                AudioDeviceInfo target = findDevice(AudioManager.GET_DEVICES_OUTPUTS, wantedType, wantedAddr);
                if (target != null) {
                    Object devAttr = buildAudioDeviceAttributes(target);
                    if (devAttr != null) {
                        for (Object strat : strategies) {
                            if (isMediaOrCommStrategy(strat)) {
                                callMethod(sAudio, "setPreferredDeviceForStrategy",
                                        new Class<?>[]{strat.getClass(), devAttr.getClass()},
                                        new Object[]{strat, devAttr});
                            }
                        }
                    }
                    if (target.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                            || target.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            || target.getType() == AudioDeviceInfo.TYPE_USB_HEADSET
                            || target.getType() == AudioDeviceInfo.TYPE_WIRED_HEADSET
                            || target.getType() == 26 /* BLE_HEADSET */) {
                        setCommunicationDeviceSafe(target);
                    }
                    Log.i(TAG, "Applied preferred output: " + target.getProductName() + " (type=" + target.getType() + ")");

                    if (target.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                        applyBluetoothCodecConfig(target.getAddress(), btCodec, sampleRate, bitDepth, channelMode);
                    } else {
                        applyMixerAttributes(target, sampleRate, bitDepth, mixerBehavior);
                    }
                } else {
                    Log.w(TAG, "Target output device not currently connected: type=" + wantedType + " addr=" + wantedAddr);
                }
            }
        } catch (Throwable t) {
            sLastError = "applyOutput: " + t.getMessage();
            Log.e(TAG, "applyOutputProfile error", t);
        }
    }

    private static void applyInputProfile(JSONObject prof) {
        if (sAudio == null || prof == null) return;
        int wantedType = prof.optInt("type", 0);
        String wantedAddr = prof.optString("address", "");

        try {
            if (wantedType <= 0) {
                for (int preset : CAPTURE_PRESETS) {
                    callMethod(sAudio, "clearPreferredDevicesForCapturePreset",
                            new Class<?>[]{int.class}, new Object[]{preset});
                }
                Log.i(TAG, "Input (Mic) routing reset to Auto (System Default)");
            } else {
                AudioDeviceInfo target = findDevice(AudioManager.GET_DEVICES_INPUTS, wantedType, wantedAddr);
                if (target != null) {
                    Object devAttr = buildAudioDeviceAttributes(target);
                    if (devAttr != null) {
                        for (int preset : CAPTURE_PRESETS) {
                            callMethod(sAudio, "setPreferredDeviceForCapturePreset",
                                    new Class<?>[]{int.class, devAttr.getClass()},
                                    new Object[]{preset, devAttr});
                        }
                        Log.i(TAG, "Applied preferred mic: " + target.getProductName()
                                + " (type=" + target.getType() + " addr=" + target.getAddress() + ")");
                    }
                } else {
                    Log.w(TAG, "Target input device not connected: type=" + wantedType + " addr=" + wantedAddr);
                }
            }
        } catch (Throwable t) {
            sLastError = "applyInput: " + t.getMessage();
            Log.e(TAG, "applyInputProfile error", t);
        }
    }

    private static void applyMixerAttributes(AudioDeviceInfo device, int sampleRate, int bitDepth, int mixerBehavior) {
        if (sAudio == null || device == null) return;
        try {
            AudioAttributes mediaAttrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();

            if (sampleRate <= 0 && bitDepth <= 0 && mixerBehavior <= 0) {
                callMethod(sAudio, "clearPreferredMixerAttributes",
                        new Class<?>[]{AudioAttributes.class, AudioDeviceInfo.class},
                        new Object[]{mediaAttrs, device});
                return;
            }

            Object supportedObj = callMethod(sAudio, "getSupportedMixerAttributes",
                    new Class<?>[]{AudioDeviceInfo.class}, new Object[]{device});
            if (!(supportedObj instanceof List) || ((List<?>) supportedObj).isEmpty()) {
                return;
            }

            int wantedEnc = bitDepthToEncoding(bitDepth);
            Object bestMatch = null;
            int bestScore = -1;
            for (Object cand : (List<?>) supportedObj) {
                Object fmtObj = callNoArg(cand, "getFormat");
                if (!(fmtObj instanceof AudioFormat)) continue;
                AudioFormat fmt = (AudioFormat) fmtObj;
                Integer beh = (Integer) callNoArg(cand, "getMixerBehavior");
                int score = 0;
                if (sampleRate > 0 && fmt.getSampleRate() == sampleRate) score += 10;
                if (wantedEnc > 0 && fmt.getEncoding() == wantedEnc) score += 6;
                if (beh != null && beh == mixerBehavior) score += 8;
                // Tie-break: prefer higher sample rate when Auto
                if (sampleRate <= 0) score += (fmt.getSampleRate() / 44100);
                if (score > bestScore) {
                    bestScore = score;
                    bestMatch = cand;
                }
            }

            if (bestMatch != null) {
                Object ok = callMethod(sAudio, "setPreferredMixerAttributes",
                        new Class<?>[]{AudioAttributes.class, AudioDeviceInfo.class, bestMatch.getClass()},
                        new Object[]{mediaAttrs, device, bestMatch});
                Log.i(TAG, "setPreferredMixerAttributes(" + bestMatch + ") -> " + ok);
            }
        } catch (Throwable t) {
            Log.w(TAG, "applyMixerAttributes warning", t);
        }
    }

    private static void applyBluetoothCodecConfig(String addr, int btCodec, int sampleRate, int bitDepth, int channelMode) {
        if (sA2dpProxy == null) return;
        if (btCodec < 0 && sampleRate <= 0 && bitDepth <= 0 && channelMode <= 0) return;

        try {
            BluetoothDevice targetDev = null;
            List<BluetoothDevice> connected = sA2dpProxy.getConnectedDevices();
            if (connected != null) {
                for (BluetoothDevice d : connected) {
                    if (addr == null || addr.isEmpty() || addr.equalsIgnoreCase(d.getAddress())) {
                        targetDev = d;
                        break;
                    }
                }
            }
            if (targetDev == null) return;

            Object status = callMethod(sA2dpProxy, "getCodecStatus",
                    new Class<?>[]{BluetoothDevice.class}, new Object[]{targetDev});
            Object curCfg = status != null ? callNoArg(status, "getCodecConfig") : null;
            List<?> caps = status != null ? (List<?>) callNoArg(status, "getCodecsSelectableCapabilities") : null;

            int resolvedType = (btCodec >= 0) ? btCodec
                    : (curCfg != null ? getIntNoArg(curCfg, "getCodecType", CODEC_APTX_ADAPTIVE) : CODEC_APTX_ADAPTIVE);

            Object typeObj = null;
            if (caps != null) {
                for (Object cap : caps) {
                    int ct = getIntNoArg(cap, "getCodecType", -1);
                    if (ct == resolvedType) {
                        typeObj = callNoArg(cap, "getExtendedCodecType");
                        break;
                    }
                }
            }

            Class<?> typeClass = Class.forName("android.bluetooth.BluetoothCodecType");
            Class<?> cfgClass = Class.forName("android.bluetooth.BluetoothCodecConfig");
            if (typeObj == null) {
                if (resolvedType == CODEC_APTX_ADAPTIVE) {
                    Constructor<?> tc = typeClass.getDeclaredConstructor(int.class, long.class, String.class);
                    tc.setAccessible(true);
                    typeObj = tc.newInstance(CODEC_APTX_ADAPTIVE, CODEC_ID_APTX_ADAPTIVE, "aptX Adaptive");
                } else {
                    Method cf = typeClass.getDeclaredMethod("createFromType", int.class);
                    cf.setAccessible(true);
                    typeObj = cf.invoke(null, resolvedType);
                }
            }

            int srMask = sampleRateToA2dpMask(sampleRate);
            int bpsMask = bitDepthToA2dpMask(bitDepth);
            int chMask = (channelMode == 1) ? 1 : (channelMode == 2 ? 2 : 0);

            if (btCodec == 100) {
                resolvedType = CODEC_APTX_ADAPTIVE;
                if (srMask == 0) srMask = 1; // 44100
                if (bpsMask == 0) bpsMask = 2; // 24-bit
                if (chMask == 0) chMask = 2; // Stereo
            } else if (btCodec == 101) {
                resolvedType = CODEC_APTX_ADAPTIVE;
                if (srMask == 0) srMask = 8; // 96000
                if (bpsMask == 0) bpsMask = 2; // 24-bit
                if (chMask == 0) chMask = 2; // Stereo
            }

            Constructor<?> cfgCtor = cfgClass.getDeclaredConstructor(
                    typeClass, int.class, int.class, int.class, int.class,
                    long.class, long.class, long.class, long.class);
            cfgCtor.setAccessible(true);
            Object cfg = cfgCtor.newInstance(typeObj, 1_000_000, srMask, bpsMask, chMask, 0L, 0L, 0L, 0L);

            callMethod(sA2dpProxy, "setCodecConfigPreference",
                    new Class<?>[]{BluetoothDevice.class, cfgClass}, new Object[]{targetDev, cfg});
            Log.i(TAG, "Applied BT A2DP codec=" + resolvedType + " srMask=" + srMask + " bpsMask=" + bpsMask);
        } catch (Throwable t) {
            Log.w(TAG, "applyBluetoothCodecConfig error", t);
        }
    }

    // =========================================================================
    // PER-APP WATCHER (MIC ROUTING + CODEC + VOLUME RECONCILIATION)
    // =========================================================================

    private static void runPerAppWatcher() {
        PackageManager pm = sCtx.getPackageManager();
        while (true) {
            try {
                Thread.sleep(600);

                // 1. Always reconcile active playback apps & per-app volumes
                enforceAllPerAppVolumes(null);

                // 2. Ensure simultaneous per-app AudioPolicy stays active when devices connect
                rebuildDynamicPerAppPolicy(false);

                JSONObject perApp = sConfig.optJSONObject("perApp");
                if (perApp == null || perApp.length() == 0) {
                    if (!sLastAppliedAppIn.isEmpty() || !sLastAppliedAppOut.isEmpty()) {
                        applyInputProfile(sConfig.optJSONObject("defaultInput"));
                        applyOutputProfile(sConfig.optJSONObject("defaultOutput"));
                        sLastAppliedAppIn = "";
                        sLastAppliedAppOut = "";
                    }
                    sActiveProfileStatus = buildActiveStatusSummary();
                    continue;
                }

                // 3. Per-App Mic routing (active recording app or foreground app)
                String activeRecPkg = findActiveProfiledRecordingPkg(pm, perApp);
                if (activeRecPkg != null) {
                    if (!activeRecPkg.equals(sLastAppliedAppIn)) {
                        JSONObject appProf = perApp.optJSONObject(activeRecPkg);
                        if (appProf != null && appProf.optInt("inType", 0) > 0) {
                            JSONObject inObj = new JSONObject();
                            inObj.put("type", appProf.optInt("inType", 0));
                            inObj.put("address", appProf.optString("inAddr", ""));
                            applyInputProfile(inObj);
                            sLastAppliedAppIn = activeRecPkg;
                            Log.i(TAG, "Activated Per-App Mic profile for " + activeRecPkg);
                        }
                    }
                } else if (!sLastAppliedAppIn.isEmpty()) {
                    String fgPkg = findForegroundProfiledPkg(pm, perApp);
                    if (fgPkg == null || !fgPkg.equals(sLastAppliedAppIn)) {
                        applyInputProfile(sConfig.optJSONObject("defaultInput"));
                        sLastAppliedAppIn = "";
                    }
                }

                // 4. Per-App BT Codec / Sample Rate (Output device itself is already handled
                //    simultaneously by sDynamicPolicy; only fall back to strategy routing if sDynamicPolicy failed!)
                String activeOutPkg = findActiveProfiledPlaybackPkg(pm, perApp);
                if (activeOutPkg == null) activeOutPkg = findForegroundProfiledPkg(pm, perApp);
                if (activeOutPkg != null) {
                    JSONObject appProf = perApp.optJSONObject(activeOutPkg);
                    if (appProf != null) {
                        if (!activeOutPkg.equals(sLastAppliedAppOut)) {
                            int appBtCodec = appProf.optInt("btCodec", -1);
                            int appSr = appProf.optInt("sampleRate", 0);
                            int appBd = appProf.optInt("bitDepth", 0);
                            if (appBtCodec >= 0 || appSr > 0 || appBd > 0) {
                                applyBluetoothCodecConfig(appProf.optString("outAddr", ""), appBtCodec, appSr, appBd, 0);
                            }
                            if (sDynamicPolicy == null && appProf.optInt("outType", 0) > 0) {
                                // Fallback only if dynamic UID AudioPolicy could not register
                                JSONObject outObj = new JSONObject();
                                outObj.put("type", appProf.optInt("outType", 0));
                                outObj.put("address", appProf.optString("outAddr", ""));
                                outObj.put("sampleRate", appSr);
                                outObj.put("bitDepth", appBd);
                                outObj.put("btCodec", appBtCodec);
                                applyOutputProfile(outObj);
                            }
                            sLastAppliedAppOut = activeOutPkg;
                        }
                        if (activeRecPkg == null && !activeOutPkg.equals(sLastAppliedAppIn) && appProf.optInt("inType", 0) > 0) {
                            JSONObject inObj = new JSONObject();
                            inObj.put("type", appProf.optInt("inType", 0));
                            inObj.put("address", appProf.optString("inAddr", ""));
                            applyInputProfile(inObj);
                            sLastAppliedAppIn = activeOutPkg;
                        }
                    }
                } else if (!sLastAppliedAppOut.isEmpty()) {
                    if (sDynamicPolicy == null) {
                        applyOutputProfile(sConfig.optJSONObject("defaultOutput"));
                    }
                    sLastAppliedAppOut = "";
                }

                sActiveProfileStatus = buildActiveStatusSummary();
            } catch (Throwable ignored) {}
        }
    }

    private static String findActiveProfiledRecordingPkg(PackageManager pm, JSONObject perApp) {
        try {
            List<AudioRecordingConfiguration> recs = sAudio.getActiveRecordingConfigurations();
            if (recs == null) return null;
            for (AudioRecordingConfiguration c : recs) {
                Integer uid = (Integer) callNoArg(c, "getClientUid");
                if (uid == null || uid <= 1000) continue;
                String[] pkgs = pm.getPackagesForUid(uid);
                if (pkgs == null) continue;
                for (String pkg : pkgs) {
                    if (perApp.has(pkg)) return pkg;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String findActiveProfiledPlaybackPkg(PackageManager pm, JSONObject perApp) {
        try {
            List<AudioPlaybackConfiguration> pbs = sAudio.getActivePlaybackConfigurations();
            if (pbs == null) return null;
            for (AudioPlaybackConfiguration c : pbs) {
                Integer state = (Integer) callNoArg(c, "getPlayerState");
                if (state == null || state != 2 /* PLAYER_STATE_STARTED */) continue;
                Integer uid = (Integer) callNoArg(c, "getClientUid");
                if (uid == null || uid <= 1000) continue;
                String[] pkgs = pm.getPackagesForUid(uid);
                if (pkgs == null) continue;
                for (String pkg : pkgs) {
                    if (perApp.has(pkg)) return pkg;
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String findForegroundProfiledPkg(PackageManager pm, JSONObject perApp) {
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) sCtx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return null;
            List<android.app.ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
            if (procs == null) return null;
            for (android.app.ActivityManager.RunningAppProcessInfo p : procs) {
                if (p.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND && p.pkgList != null) {
                    for (String pkg : p.pkgList) {
                        if (perApp.has(pkg)) return pkg;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    // =========================================================================
    // LOOPBACK HTTP JSON API (127.0.0.1:47621)
    // =========================================================================

    private static void runHttpServer() {
        while (true) {
            try (ServerSocket server = new ServerSocket(PORT, 32, InetAddress.getByName("127.0.0.1"))) {
                while (true) {
                    final Socket client = server.accept();
                    sHttpPool.execute(new Runnable() {
                        @Override
                        public void run() {
                            handleClient(client);
                        }
                    });
                }
            } catch (Throwable t) {
                Log.w(TAG, "HTTP server retry", t);
                try { Thread.sleep(1500); } catch (InterruptedException ignored) {}
            }
        }
    }

    private static void handleClient(Socket sock) {
        try {
            sock.setSoTimeout(4000);
            BufferedReader reader = new BufferedReader(new InputStreamReader(sock.getInputStream(), StandardCharsets.UTF_8));
            String reqLine = reader.readLine();
            if (reqLine == null) { sock.close(); return; }
            String[] parts = reqLine.split(" ");
            String method = parts.length > 0 ? parts[0] : "GET";
            String path = parts.length > 1 ? parts[1] : "/status";

            int contentLen = 0;
            String line;
            while ((line = reader.readLine()) != null && !line.isEmpty()) {
                if (line.toLowerCase().startsWith("content-length:")) {
                    contentLen = Integer.parseInt(line.substring(15).trim());
                }
            }
            String body = "";
            if (contentLen > 0 && contentLen < 262144) {
                char[] cb = new char[contentLen];
                int read = 0;
                while (read < contentLen) {
                    int n = reader.read(cb, read, contentLen - read);
                    if (n < 0) break;
                    read += n;
                }
                body = new String(cb, 0, read);
            }

            JSONObject resp = dispatchApi(method, path, body);
            byte[] respBytes = resp.toString().getBytes(StandardCharsets.UTF_8);
            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                    + respBytes.length + "\r\nConnection: close\r\n\r\n";
            OutputStream os = sock.getOutputStream();
            os.write(hdr.getBytes(StandardCharsets.UTF_8));
            os.write(respBytes);
            os.flush();
        } catch (Throwable t) {
            Log.w(TAG, "handleClient error", t);
        } finally {
            try { sock.close(); } catch (Throwable ignored) {}
        }
    }

    private static JSONObject dispatchApi(String method, String path, String body) {
        JSONObject out = new JSONObject();
        try {
            if ("/mixer".equals(path)) {
                enforceAllPerAppVolumes(null);
                out.put("ok", true);
                out.put("multiAudioFocus", isMultiAudioFocusLive());
                out.put("dynamicPolicyStatus", sDynamicPolicyStatus);
                fillMasterVolume(out);
                out.put("outputs", listDevicesJson(AudioManager.GET_DEVICES_OUTPUTS));
                out.put("apps", buildMixerAppsJson());
            } else if ("/status".equals(path)) {
                enforceAllPerAppVolumes(null);
                out.put("ok", true);
                out.put("activeStatus", sActiveProfileStatus);
                out.put("dynamicPolicyStatus", sDynamicPolicyStatus);
                out.put("multiAudioFocus", isMultiAudioFocusLive());
                out.put("lastError", sLastError);
                fillMasterVolume(out);
                out.put("config", sConfig);
                out.put("outputs", listDevicesJson(AudioManager.GET_DEVICES_OUTPUTS));
                out.put("inputs", listDevicesJson(AudioManager.GET_DEVICES_INPUTS));
                out.put("apps", buildMixerAppsJson());
                out.put("btCodecInfo", getLiveBluetoothCodecInfoJson());
            } else if ("/set_multi_audio_focus".equals(path) && "POST".equals(method)) {
                JSONObject req = new JSONObject(body);
                boolean enabled = req.optBoolean("enabled", false);
                synchronized (AudioRouterDaemon.class) {
                    sConfig.put("multiAudioFocus", enabled);
                    saveConfigLocked();
                }
                applyMultiAudioFocus(enabled);
                sActiveProfileStatus = buildActiveStatusSummary();
                out.put("ok", true);
                out.put("multiAudioFocus", isMultiAudioFocusLive());
            } else if ("/set_app_volume".equals(path) && "POST".equals(method)) {
                JSONObject req = new JSONObject(body);
                String pkg = req.optString("pkg", "");
                int pct = Math.max(0, Math.min(100, req.optInt("volumePct", 100)));
                boolean muted = req.optBoolean("muted", false);
                boolean remove = req.optBoolean("remove", false);
                if (!pkg.isEmpty()) {
                    synchronized (AudioRouterDaemon.class) {
                        JSONObject vols = sConfig.optJSONObject("appVolumes");
                        if (vols == null) { vols = new JSONObject(); sConfig.put("appVolumes", vols); }
                        if (remove || (pct == 100 && !muted)) {
                            vols.remove(pkg);
                        } else {
                            JSONObject entry = new JSONObject();
                            entry.put("volumePct", pct);
                            entry.put("muted", muted);
                            vols.put(pkg, entry);
                        }
                        saveConfigLocked();
                    }
                    applyPerAppVolumeImmediate(pkg, remove ? 100 : pct, !remove && muted);
                }
                out.put("ok", true);
            } else if ("/set_app_output".equals(path) && "POST".equals(method)) {
                JSONObject req = new JSONObject(body);
                String pkg = req.optString("pkg", "");
                int outType = req.optInt("outType", 0);
                String outAddr = req.optString("outAddr", "");
                String outName = req.optString("outName", "Follow Global Default");
                if (!pkg.isEmpty()) {
                    synchronized (AudioRouterDaemon.class) {
                        JSONObject perApp = sConfig.optJSONObject("perApp");
                        if (perApp == null) { perApp = new JSONObject(); sConfig.put("perApp", perApp); }
                        JSONObject prof = perApp.optJSONObject(pkg);
                        if (prof == null) {
                            prof = new JSONObject();
                            prof.put("pkg", pkg);
                            prof.put("label", resolveAppLabel(sCtx.getPackageManager(), pkg));
                        }
                        prof.put("outType", outType);
                        prof.put("outAddr", outAddr);
                        prof.put("outName", outName);
                        if (outType <= 0 && prof.optInt("inType", 0) <= 0
                                && prof.optInt("btCodec", -1) < 0 && prof.optInt("sampleRate", 0) <= 0) {
                            perApp.remove(pkg);
                        } else {
                            perApp.put(pkg, prof);
                        }
                        saveConfigLocked();
                    }
                    rebuildDynamicPerAppPolicy(true);
                    sActiveProfileStatus = buildActiveStatusSummary();
                }
                out.put("ok", true);
                out.put("dynamicPolicyStatus", sDynamicPolicyStatus);
            } else if ("/set_default_output".equals(path) && "POST".equals(method)) {
                JSONObject req = new JSONObject(body);
                synchronized (AudioRouterDaemon.class) {
                    sConfig.put("defaultOutput", req);
                    saveConfigLocked();
                }
                applyOutputProfile(req);
                out.put("ok", true);
                out.put("btCodecInfo", getLiveBluetoothCodecInfoJson());
            } else if ("/set_default_input".equals(path) && "POST".equals(method)) {
                JSONObject req = new JSONObject(body);
                synchronized (AudioRouterDaemon.class) {
                    sConfig.put("defaultInput", req);
                    saveConfigLocked();
                }
                applyInputProfile(req);
                out.put("ok", true);
            } else if ("/set_app_profile".equals(path) && "POST".equals(method)) {
                JSONObject req = new JSONObject(body);
                String pkg = req.optString("pkg", "");
                boolean remove = req.optBoolean("remove", false);
                synchronized (AudioRouterDaemon.class) {
                    JSONObject perApp = sConfig.optJSONObject("perApp");
                    if (perApp == null) { perApp = new JSONObject(); sConfig.put("perApp", perApp); }
                    if (remove) {
                        perApp.remove(pkg);
                    } else if (!pkg.isEmpty()) {
                        perApp.put(pkg, req);
                    }
                    // Also sync volume if provided inside profile
                    if (!remove && !pkg.isEmpty() && req.has("volumePct")) {
                        int v = Math.max(0, Math.min(100, req.optInt("volumePct", 100)));
                        boolean m = req.optBoolean("muted", false);
                        JSONObject vols = sConfig.optJSONObject("appVolumes");
                        if (vols == null) { vols = new JSONObject(); sConfig.put("appVolumes", vols); }
                        if (v == 100 && !m) {
                            vols.remove(pkg);
                        } else {
                            JSONObject vo = new JSONObject();
                            vo.put("volumePct", v);
                            vo.put("muted", m);
                            vols.put(pkg, vo);
                        }
                        applyPerAppVolumeImmediate(pkg, v, m);
                    } else if (remove && !pkg.isEmpty()) {
                        JSONObject vols = sConfig.optJSONObject("appVolumes");
                        if (vols != null) vols.remove(pkg);
                        applyPerAppVolumeImmediate(pkg, 100, false);
                    }
                    saveConfigLocked();
                }
                rebuildDynamicPerAppPolicy(true);
                sActiveProfileStatus = buildActiveStatusSummary();
                out.put("ok", true);
            } else if ("/reset_all".equals(path) && "POST".equals(method)) {
                synchronized (AudioRouterDaemon.class) {
                    sConfig = createDefaultConfig();
                    saveConfigLocked();
                }
                applyAllConfigSafe();
                out.put("ok", true);
            } else {
                out.put("ok", false);
                out.put("error", "Unknown endpoint: " + path);
            }
        } catch (Throwable t) {
            try {
                out.put("ok", false);
                out.put("error", String.valueOf(t));
            } catch (Throwable ignored) {}
        }
        return out;
    }

    private static void fillMasterVolume(JSONObject out) {
        try {
            if (sAudio == null) return;
            int cur = sAudio.getStreamVolume(AudioManager.STREAM_MUSIC);
            int max = Math.max(1, sAudio.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            boolean muted = cur <= 0 || sAudio.isStreamMute(AudioManager.STREAM_MUSIC);
            out.put("masterVolume", cur);
            out.put("masterMax", max);
            out.put("masterMuted", muted);
        } catch (Throwable ignored) {}
    }

    private static JSONArray buildMixerAppsJson() {
        JSONArray arr = new JSONArray();
        try {
            PackageManager pm = sCtx.getPackageManager();
            Map<String, JSONObject> map = new LinkedHashMap<>();

            // 1. Active / recently playing apps first
            List<RecentAppInfo> recents = new ArrayList<>(sRecentApps.values());
            Collections.sort(recents, new Comparator<RecentAppInfo>() {
                @Override
                public int compare(RecentAppInfo a, RecentAppInfo b) {
                    if (a.playing != b.playing) return a.playing ? -1 : 1;
                    return Long.compare(b.lastSeenMs, a.lastSeenMs);
                }
            });

            JSONObject perApp = sConfig.optJSONObject("perApp");
            for (RecentAppInfo info : recents) {
                JSONObject o = new JSONObject();
                o.put("pkg", info.pkg);
                o.put("uid", info.uid);
                o.put("label", info.label);
                o.put("playing", info.playing);
                o.put("active", true);
                o.put("volumePct", getSavedAppVolumePct(info.pkg));
                o.put("muted", getSavedAppMuted(info.pkg));
                JSONObject prof = perApp != null ? perApp.optJSONObject(info.pkg) : null;
                o.put("outType", prof != null ? prof.optInt("outType", 0) : 0);
                o.put("outAddr", prof != null ? prof.optString("outAddr", "") : "");
                o.put("outName", prof != null && prof.optInt("outType", 0) > 0
                        ? prof.optString("outName", "Custom") : "Default");
                o.put("routedDeviceName", info.routedDeviceName != null ? info.routedDeviceName : "");
                map.put(info.pkg, o);
            }

            // 2. Also include any apps that have saved custom volume or custom output device
            JSONObject vols = sConfig.optJSONObject("appVolumes");
            Set<String> extraPkgs = new HashSet<>();
            if (vols != null) {
                Iterator<String> it = vols.keys();
                while (it.hasNext()) extraPkgs.add(it.next());
            }
            if (perApp != null) {
                Iterator<String> it = perApp.keys();
                while (it.hasNext()) extraPkgs.add(it.next());
            }
            List<String> sortedExtra = new ArrayList<>(extraPkgs);
            Collections.sort(sortedExtra);
            for (String pkg : sortedExtra) {
                if (map.containsKey(pkg)) continue;
                JSONObject o = new JSONObject();
                o.put("pkg", pkg);
                o.put("uid", resolveUid(pm, pkg));
                o.put("label", resolveAppLabel(pm, pkg));
                o.put("playing", false);
                o.put("active", false);
                o.put("volumePct", getSavedAppVolumePct(pkg));
                o.put("muted", getSavedAppMuted(pkg));
                JSONObject prof = perApp != null ? perApp.optJSONObject(pkg) : null;
                o.put("outType", prof != null ? prof.optInt("outType", 0) : 0);
                o.put("outAddr", prof != null ? prof.optString("outAddr", "") : "");
                o.put("outName", prof != null && prof.optInt("outType", 0) > 0
                        ? prof.optString("outName", "Custom") : "Default");
                o.put("routedDeviceName", "");
                map.put(pkg, o);
            }

            for (JSONObject o : map.values()) arr.put(o);
        } catch (Throwable t) {
            Log.w(TAG, "buildMixerAppsJson warning", t);
        }
        return arr;
    }

    private static JSONArray listDevicesJson(int flags) {
        JSONArray arr = new JSONArray();
        if (sAudio == null) return arr;
        AudioDeviceInfo[] devs = sAudio.getDevices(flags);
        if (devs == null) return arr;
        for (AudioDeviceInfo d : devs) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_TELEPHONY || t == AudioDeviceInfo.TYPE_FM
                    || t == AudioDeviceInfo.TYPE_FM_TUNER || t == AudioDeviceInfo.TYPE_BUS
                    || t == 25 /* TYPE_REMOTE_SUBMIX */ || t == AudioDeviceInfo.TYPE_IP) {
                continue;
            }
            try {
                JSONObject o = new JSONObject();
                o.put("id", d.getId());
                o.put("type", t);
                o.put("typeLabel", deviceTypeLabel(t));
                o.put("name", friendlyDeviceName(d));
                o.put("address", d.getAddress() != null ? d.getAddress() : "");
                JSONArray srs = new JSONArray();
                int[] rates = d.getSampleRates();
                if (rates != null) for (int r : rates) srs.put(r);
                o.put("sampleRates", srs);
                if (flags == AudioManager.GET_DEVICES_OUTPUTS) {
                    o.put("bitPerfectSupported", supportsBitPerfectMixer(d));
                }
                arr.put(o);
            } catch (Throwable ignored) {}
        }
        return arr;
    }

    private static boolean supportsBitPerfectMixer(AudioDeviceInfo device) {
        if (sAudio == null || device == null) return false;
        try {
            Object supportedObj = callMethod(sAudio, "getSupportedMixerAttributes",
                    new Class<?>[]{AudioDeviceInfo.class}, new Object[]{device});
            if (supportedObj instanceof List) {
                for (Object cand : (List<?>) supportedObj) {
                    Integer beh = (Integer) callNoArg(cand, "getMixerBehavior");
                    if (beh != null && beh == 1 /* MIXER_BEHAVIOR_BIT_PERFECT */) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static JSONObject getLiveBluetoothCodecInfoJson() {
        JSONObject info = new JSONObject();
        try {
            if (sA2dpProxy == null) return info;
            List<BluetoothDevice> devs = sA2dpProxy.getConnectedDevices();
            if (devs == null || devs.isEmpty()) return info;
            BluetoothDevice d = devs.get(0);
            Object st = callMethod(sA2dpProxy, "getCodecStatus", new Class<?>[]{BluetoothDevice.class}, new Object[]{d});
            Object cfg = st != null ? callNoArg(st, "getCodecConfig") : null;
            if (cfg != null) {
                int ct = getIntNoArg(cfg, "getCodecType", -1);
                int sr = getIntNoArg(cfg, "getSampleRate", 0);
                int bps = getIntNoArg(cfg, "getBitsPerSample", 0);
                long spec3 = getLongNoArg(cfg, "getCodecSpecific3");
                boolean isLossless = (ct == CODEC_APTX_ADAPTIVE && (spec3 & 0x3000L) == 0x2000L && sr == 1);
                info.put("deviceName", d.getName());
                info.put("address", d.getAddress());
                info.put("codecType", ct);
                info.put("codecName", isLossless ? "aptX Lossless" : codecTypeName(ct));
                info.put("sampleRate", a2dpMaskToSampleRate(sr));
                info.put("bitDepth", a2dpMaskToBitDepth(bps));
            }
        } catch (Throwable ignored) {}
        return info;
    }

    // =========================================================================
    // HELPERS
    // =========================================================================

    private static AudioDeviceInfo findFirstConnectedUsbOut() {
        if (sAudio == null) return null;
        AudioDeviceInfo[] devs = sAudio.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
        if (devs == null) return null;
        for (AudioDeviceInfo d : devs) {
            int t = d.getType();
            if (t == AudioDeviceInfo.TYPE_USB_DEVICE || t == AudioDeviceInfo.TYPE_USB_HEADSET) {
                return d;
            }
        }
        return null;
    }

    private static AudioDeviceInfo getPlaybackDeviceSafe(AudioPlaybackConfiguration cfg) {
        try {
            Object d = callNoArg(cfg, "getAudioDeviceInfo");
            if (d instanceof AudioDeviceInfo) return (AudioDeviceInfo) d;
            Object list = callNoArg(cfg, "getAudioDeviceInfos");
            if (list instanceof List && !((List<?>) list).isEmpty()) {
                Object first = ((List<?>) list).get(0);
                if (first instanceof AudioDeviceInfo) return (AudioDeviceInfo) first;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static int resolveUid(PackageManager pm, String pkg) {
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            return ai != null ? ai.uid : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static String resolveAppLabel(PackageManager pm, String pkg) {
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            CharSequence l = pm.getApplicationLabel(ai);
            if (l != null && l.length() > 0) return l.toString();
        } catch (Throwable ignored) {}
        int dot = pkg.lastIndexOf('.');
        return (dot >= 0 && dot + 1 < pkg.length()) ? pkg.substring(dot + 1) : pkg;
    }

    private static AudioDeviceInfo findDevice(int flags, int type, String addr) {
        if (sAudio == null) return null;
        AudioDeviceInfo[] devs = sAudio.getDevices(flags);
        if (devs == null) return null;
        AudioDeviceInfo fallback = null;
        for (AudioDeviceInfo d : devs) {
            if (d.getType() == type) {
                if (addr != null && !addr.isEmpty() && addr.equalsIgnoreCase(d.getAddress())) {
                    return d;
                }
                if (fallback == null) fallback = d;
            }
        }
        return fallback;
    }

    private static Object buildAudioDeviceAttributes(AudioDeviceInfo info) {
        try {
            Class<?> cls = Class.forName("android.media.AudioDeviceAttributes");
            Constructor<?> c = cls.getConstructor(AudioDeviceInfo.class);
            return c.newInstance(info);
        } catch (Throwable t) {
            Log.w(TAG, "buildAudioDeviceAttributes failed", t);
            return null;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<?> getAudioProductStrategies() {
        try {
            Method m = AudioManager.class.getDeclaredMethod("getAudioProductStrategies");
            m.setAccessible(true);
            Object res = m.invoke(null);
            if (res instanceof List) return (List<?>) res;
        } catch (Throwable ignored) {}
        return Collections.emptyList();
    }

    private static boolean isMediaOrCommStrategy(Object strat) {
        if (strat == null) return false;
        String n = String.valueOf(callNoArg(strat, "getName")).toUpperCase();
        return n.contains("MEDIA") || n.contains("COMMUNICATION") || n.contains("SONIFICATION") || n.contains("PHONE");
    }

    private static void setCommunicationDeviceSafe(AudioDeviceInfo dev) {
        try {
            callMethod(sAudio, "setCommunicationDevice", new Class<?>[]{AudioDeviceInfo.class}, new Object[]{dev});
        } catch (Throwable ignored) {}
    }

    private static void clearCommunicationDeviceSafe() {
        try {
            callNoArg(sAudio, "clearCommunicationDevice");
        } catch (Throwable ignored) {}
    }

    private static String friendlyDeviceName(AudioDeviceInfo d) {
        CharSequence pn = d.getProductName();
        String base = (pn != null && pn.length() > 0) ? pn.toString() : "";
        String addr = d.getAddress() != null ? d.getAddress() : "";
        switch (d.getType()) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "Built-in Speaker";
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return "Built-in Earpiece";
            case AudioDeviceInfo.TYPE_BUILTIN_MIC:
                if ("back".equalsIgnoreCase(addr)) return "Built-in Back Mic";
                if ("bottom".equalsIgnoreCase(addr)) return "Built-in Bottom Mic";
                return "Built-in Mic" + (addr.isEmpty() ? "" : " (" + addr + ")");
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
                return (base.isEmpty() ? "Bluetooth Audio" : base) + " (A2DP)";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
                return (base.isEmpty() ? "Bluetooth Hands-Free" : base) + (d.isSource() ? " Mic (SCO)" : " (SCO)");
            case 26:
                return (base.isEmpty() ? "LE Audio" : base) + (d.isSource() ? " Mic (LC3)" : " (LE Audio)");
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
                return (base.isEmpty() ? "USB Audio" : base) + (d.isSource() ? " Mic (USB)" : " (USB DAC)");
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
                return base.isEmpty() ? "Wired Audio" : base;
            case AudioDeviceInfo.TYPE_HDMI:
                return "HDMI / DisplayPort Audio";
            default:
                return base.isEmpty() ? deviceTypeLabel(d.getType()) : base;
        }
    }

    private static String deviceTypeLabel(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "Speaker";
            case AudioDeviceInfo.TYPE_BUILTIN_MIC: return "Built-in Mic";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return "Bluetooth A2DP";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "Bluetooth SCO";
            case 26: return "Bluetooth LE Audio";
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_DEVICE: return "USB Audio";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return "Wired";
            case AudioDeviceInfo.TYPE_HDMI: return "HDMI";
            default: return "Type " + type;
        }
    }

    private static int bitDepthToEncoding(int bitDepth) {
        switch (bitDepth) {
            case 16: return AudioFormat.ENCODING_PCM_16BIT;
            case 24: return 21;
            case 32: return 22;
            case 33: return AudioFormat.ENCODING_PCM_FLOAT;
            default: return 0;
        }
    }

    private static int sampleRateToA2dpMask(int sr) {
        switch (sr) {
            case 44100: return 1;
            case 48000: return 2;
            case 88200: return 4;
            case 96000: return 8;
            case 176400: return 16;
            case 192000: return 32;
            default: return 0;
        }
    }

    private static int bitDepthToA2dpMask(int bps) {
        switch (bps) {
            case 16: return 1;
            case 24: return 2;
            case 32: return 4;
            default: return 0;
        }
    }

    private static int a2dpMaskToSampleRate(int mask) {
        switch (mask) {
            case 1: return 44100;
            case 2: return 48000;
            case 4: return 88200;
            case 8: return 96000;
            case 16: return 176400;
            case 32: return 192000;
            default: return 0;
        }
    }

    private static int a2dpMaskToBitDepth(int mask) {
        switch (mask) {
            case 1: return 16;
            case 2: return 24;
            case 4: return 32;
            default: return 0;
        }
    }

    private static String codecTypeName(int ct) {
        switch (ct) {
            case CODEC_SBC: return "SBC";
            case CODEC_AAC: return "AAC";
            case CODEC_APTX: return "aptX";
            case CODEC_APTX_HD: return "aptX HD";
            case CODEC_LDAC: return "LDAC";
            case CODEC_OPUS: return "Opus";
            case CODEC_LHDCV5: return "LHDC V5";
            case CODEC_APTX_ADAPTIVE: return "aptX Adaptive";
            default: return "HD Audio";
        }
    }

    private static Object callNoArg(Object obj, String name) {
        return callMethod(obj, name, new Class<?>[0], new Object[0]);
    }

    private static Object callMethod(Object obj, String name, Class<?>[] types, Object[] args) {
        if (obj == null) return null;
        Class<?> c = obj.getClass();
        while (c != null) {
            try {
                Method m = c.getDeclaredMethod(name, types);
                m.setAccessible(true);
                return m.invoke(obj, args);
            } catch (NoSuchMethodException ignored) {
            } catch (Throwable t) {
                return null;
            }
            c = c.getSuperclass();
        }
        return null;
    }

    private static int getIntNoArg(Object obj, String name, int def) {
        Object v = callNoArg(obj, name);
        return (v instanceof Integer) ? (Integer) v : def;
    }

    private static long getLongNoArg(Object obj, String name) {
        Object v = callNoArg(obj, name);
        return (v instanceof Long) ? (Long) v : 0L;
    }
}
