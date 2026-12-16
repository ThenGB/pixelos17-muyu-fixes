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
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Privileged root/system Audio Routing, Per-App Volume, Multi-Audio Focus,
 * Multi-Device Volume, Live Sample-Rate Telemetry & Low-Latency Game Sync Daemon (v2.1).
 * Runs via app_process (zero Vector/LSPosed, zero metamodule).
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

    // aptX Adaptive QTI mode flags (codecSpecific1 — matches A2dpAptxAdaptiveToHalConfig + WCN785x 0xFC0A)
    private static final long APTX_MODE_HIGH_QUALITY = 0x1000L;
    private static final long APTX_MODE_LOW_LATENCY = 0x2000L;
    private static final long APTX_MODE_ULTRA_LOW_LATENCY = 0x4000L;

    private static final int SHAPER_ID_PER_APP = 77;
    private static final int SHAPER_ID_BT_SMOOTH = 78;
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

    // Dynamic AudioPolicy for simultaneous Per-App Output Routing
    private static final Object sPolicyLock = new Object();
    private static volatile Object sDynamicPolicy = null;
    private static volatile String sPolicySignature = "";
    private static volatile String sDynamicPolicyStatus = "Idle";

    // Strict Playing-Only runtime tracking & Per-App / Per-Device Volumes
    private static final Map<Integer, Float> sPiidAppliedGain = new ConcurrentHashMap<>();
    private static final Set<Integer> sPiidHasShaper = Collections.newSetFromMap(new ConcurrentHashMap<Integer, Boolean>());
    private static final Set<Integer> sPiidHasBtFadeShaper = Collections.newSetFromMap(new ConcurrentHashMap<Integer, Boolean>());
    private static final Set<Integer> sKnownStartedMediaPiids = Collections.newSetFromMap(new ConcurrentHashMap<Integer, Boolean>());
    private static volatile long sLastNewMediaPiidMs = 0L;
    private static volatile long sLastFlingerProbeFinishMs = 0L;
    private static volatile JSONObject sPushedBtCodecInfo = new JSONObject();
    private static volatile long sPushedBtCodecMs = 0L;
    private static volatile Runnable sBtFadeRestoreTask = null;
    private static final Map<String, PlayingAppInfo> sPlayingApps = new ConcurrentHashMap<>();
    private static final Map<String, Integer> sDeviceVolumes = new ConcurrentHashMap<>();
    private static final Map<String, Boolean> sDeviceMutes = new ConcurrentHashMap<>();

    // Low-Latency Game Sync state
    private static volatile boolean sGameModeEngaged = false;
    private static volatile String sActiveLlTier = "hq"; // "hq", "ll", "ull"
    private static volatile String sActiveGamePkg = "";
    private static volatile boolean sSwitchedAptxForGame = false;
    private static volatile String sLastAppliedBtLlProp = "";
    private static volatile long sLastGameMgrProbeMs = 0L;
    private static final Set<String> sGameManagerPkgs = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    private static volatile long sLastFocusProbeMs = 0L;
    private static volatile String sCachedFocusPkg = "";
    private static final AtomicBoolean sFastKeeperRun = new AtomicBoolean(false);
    private static volatile Thread sFastKeeperThread = null;

    // Live AudioFlinger & Bluetooth codec telemetry cache
    private static volatile long sLastTelemetryProbeMs = 0L;
    private static volatile int sCachedHalSampleRate = 0;
    private static volatile int sCachedHalBitDepth = 0;
    private static volatile String sCachedPipelineMode = "Idle";
    private static volatile boolean sCachedBitPerfectActive = false;
    private static volatile boolean sCachedDirectOrOffload = false;
    private static volatile int sCachedTrackSampleRate = 0;
    private static volatile int sCachedTrackBitDepth = 0;
    private static volatile int sCachedLatencyMs = 0;
    private static volatile String sActiveAudioEffectName = "";
    private static volatile long sLastBtDumpProbeMs = 0L;
    private static volatile JSONObject sCachedBtDumpCodec = new JSONObject();

    // Adaptive True Bit-Perfect Engine (Dynamic Per-Song Sample Rate & Format Matching)
    private static volatile Map<Integer, TrackFlingerInfo> sFlingerTracksByUid = Collections.emptyMap();
    private static final Object sFlingerProbeLock = new Object();
    private static final Object sAdaptiveBpLock = new Object();
    private static final Object sBtEventLock = new Object();
    private static volatile long sBtEventSeq = 1L;
    private static volatile long sLastBtEventBridgeMs = 0L;
    private static volatile String sLastBtEventSig = "";
    private static volatile int sLastUsbBpPortId = -1;
    private static volatile int sLastUsbBpUid = -1;
    private static volatile int sLastUsbBpSr = 0;
    private static volatile int sLastUsbBpEnc = 0;
    private static volatile int sLastUsbBpBeh = -1;
    private static volatile int sLastUsbBpChosenSr = 0;
    private static volatile int sLastUsbBpChosenEnc = 0;
    private static volatile int sLastUsbMaxDacSr = 0;
    private static volatile int sLastLoggedUsbPortId = -1;
    private static volatile int sUsbBpRetryCount = 0;
    private static volatile long sLastUsbSwitchMs = 0L;
    private static volatile long sLastFastBtPushMs = 0L;
    private static volatile int sPendingUsbPortId = -1;
    private static volatile int sPendingUsbTargetUid = -1;
    private static volatile int sPendingUsbTargetSr = 0;
    private static volatile long sPendingUsbCheckSinceMs = 0L;
    private static volatile Runnable sUsbPendingTask = null;
    private static volatile Runnable sBtPendingTask = null;
    private static volatile Runnable sCoalescedCheckTask = null;
    private static volatile Runnable sBurstResumeTask = null;
    private static final long[] sRecentRateSwitchTimes = new long[8];
    private static int sRecentRateSwitchIdx = 0;
    private static volatile int sLastBurstSampleRate = 0;
    private static volatile long sRateSwitchHoldUntilMs = 0L;
    private static volatile int sDesiredBtMusicSr = 0;
    private static volatile int sDesiredBtMusicBits = 0;
    private static volatile long sLastBtMusicSwitchMs = 0L;
    private static volatile int sLastDaemonBtMusicSr = 0;
    private static volatile int sPendingBtTrackSr = 0;
    private static volatile long sPendingBtTrackSinceMs = 0L;
    private static volatile long sLastSidebarPollMs = 0L;
    private static volatile String sActiveSourcePkg = "";
    private static volatile String sActiveSourceLabel = "";
    private static volatile int sActiveSourceSr = 0;
    private static volatile int sActiveSourceBits = 0;
    private static volatile String sActiveBpPathLabel = "";
    private static volatile String sLastTrackSig = "";
    private static volatile String sLastActivePiidsSig = "";
    private static volatile boolean sTelemetrySvcRunning = false;
    private static volatile long sLastTelemetryLaunchMs = 0L;

    private static final class TrackFlingerInfo {
        final int trackId;
        final int uid;
        final int sampleRate;
        final int encoding;
        final int bitDepth;
        final int channelMask;
        final int usage;
        final boolean bitPerfect;
        final int threadSr;
        final int threadBits;
        final boolean threadBp;
        final boolean threadDirect;

        TrackFlingerInfo(int trackId, int uid, int sampleRate, int encoding, int bitDepth, int channelMask,
                         int usage, boolean bitPerfect, int threadSr, int threadBits,
                         boolean threadBp, boolean threadDirect) {
            this.trackId = trackId;
            this.uid = uid;
            this.sampleRate = sampleRate;
            this.encoding = encoding;
            this.bitDepth = bitDepth;
            this.channelMask = channelMask;
            this.usage = usage;
            this.bitPerfect = bitPerfect;
            this.threadSr = threadSr;
            this.threadBits = threadBits;
            this.threadBp = threadBp;
            this.threadDirect = threadDirect;
        }
    }

    // Runtime tracking
    private static volatile String sLastAppliedAppOut = "";
    private static volatile String sLastAppliedAppIn = "";
    private static volatile String sActiveProfileStatus = "Default Profile";
    private static volatile String sLastError = "";

    private static final ExecutorService sHttpPool = Executors.newFixedThreadPool(6);

    private static final class PlayingAppInfo {
        final String pkg;
        final int uid;
        final String label;
        volatile boolean isGame;
        volatile int usage;
        volatile int sampleRate;
        volatile int audioEncoding;
        volatile int bitDepth;
        volatile int channelMask;
        volatile boolean trackBitPerfect;
        volatile int routedDeviceId;
        volatile int routedDeviceType;
        volatile String routedDeviceAddr;
        volatile String routedDeviceName;
        volatile String routedDeviceKey;

        PlayingAppInfo(String pkg, int uid, String label) {
            this.pkg = pkg;
            this.uid = uid;
            this.label = label;
            this.usage = AudioAttributes.USAGE_UNKNOWN;
            this.routedDeviceAddr = "";
            this.routedDeviceName = "";
            this.routedDeviceKey = "";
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

            registerPlaybackCallbackSafe();
            registerDeviceCallbackSafe();

            sMainHandler.postDelayed(new Runnable() {
                @Override
                public void run() {
                    applyAllConfigSafe();
                }
            }, 1500);

            Thread serverThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    runHttpServer();
                }
            }, "MuyuAudioHttp");
            serverThread.setDaemon(true);
            serverThread.start();

            Thread watcherThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    runPerAppWatcher();
                }
            }, "MuyuAudioWatcher");
            watcherThread.setDaemon(true);
            watcherThread.start();

            Log.i(TAG, "MuyuAudioRouterd v2.12.0 (Zero-Fork Idle + True Multi-Rate USB/BT/LC3/Cast + Burst-Safe Rate Switcher) started on 127.0.0.1:" + PORT);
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
                        applyLowLatencyState(sGameModeEngaged, sActiveLlTier);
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
                    String prevPiidSig = sLastActivePiidsSig;
                    enforceAllPerAppVolumes(configs);
                    if (prevPiidSig.equals(sLastActivePiidsSig)) {
                        scheduleAdaptiveBitPerfectCheck(false);
                    }
                }
            }, sMainHandler);
            Log.i(TAG, "Registered live AudioPlaybackCallback");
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
                            JSONObject defIn = sConfig.optJSONObject("defaultInput");
                            if (defIn != null && defIn.optInt("type", 0) > 0) applyInputProfile(defIn);
                            if ("always".equals(getLowLatencyMode()) || "always_ull".equals(getLowLatencyMode()) || sGameModeEngaged) {
                                applyLowLatencyState(true, sActiveLlTier);
                            }
                            sLastUsbBpPortId = -1;
                            sLastUsbBpUid = -1;
                            sLastUsbBpSr = 0;
                            sLastUsbBpEnc = 0;
                            sLastUsbBpBeh = -1;
                            sLastUsbBpChosenSr = 0;
                            sLastUsbBpChosenEnc = 0;
                            sLastUsbMaxDacSr = 0;
                            sPendingUsbPortId = -1;
                            sPendingUsbTargetUid = -1;
                            sPendingUsbTargetSr = 0;
                            sPendingUsbCheckSinceMs = 0L;
                            sLastLoggedUsbPortId = -1;
                            sUsbBpRetryCount = 0;
                            sLastBtDumpProbeMs = 0L;
                            sPendingBtTrackSr = 0;
                            notifyBtBridgeEvent(true);
                            scheduleAdaptiveBitPerfectCheck(true);
                        }
                    }, 200);
                }

                @Override
                public void onAudioDevicesRemoved(final AudioDeviceInfo[] removedDevices) {
                    boolean btRemoved = false;
                    boolean inputRemoved = false;
                    if (removedDevices != null) {
                        for (AudioDeviceInfo d : removedDevices) {
                            if (d == null) continue;
                            if (d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                                btRemoved = true;
                            }
                            if (d.isSource()
                                    || d.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                                    || d.getType() == AudioDeviceInfo.TYPE_USB_DEVICE
                                    || d.getType() == AudioDeviceInfo.TYPE_USB_HEADSET
                                    || d.getType() == AudioDeviceInfo.TYPE_WIRED_HEADSET
                                    || d.getType() == 26) {
                                inputRemoved = true;
                            }
                        }
                    }
                    // Immediately revert selected microphone to System Default (Auto) if it disconnected
                    verifyDefaultInputConnected(removedDevices);
                    final boolean fBtRemoved = btRemoved;
                    final boolean fInputRemoved = inputRemoved;
                    sMainHandler.postDelayed(new Runnable() {
                        @Override
                        public void run() {
                            boolean revertedIn = verifyDefaultInputConnected(removedDevices);
                            if (fInputRemoved || revertedIn) {
                                if (!sLastAppliedAppIn.isEmpty()) {
                                    sLastAppliedAppIn = "";
                                    applyInputProfile(sConfig.optJSONObject("defaultInput"));
                                }
                            }
                            rebuildDynamicPerAppPolicy(true);
                            sLastUsbBpPortId = -1;
                            sLastUsbBpUid = -1;
                            sLastUsbBpSr = 0;
                            sLastUsbBpEnc = 0;
                            sLastUsbBpBeh = -1;
                            sDesiredBtMusicSr = 0;
                            sDesiredBtMusicBits = 0;
                            sLastDaemonBtMusicSr = 0;
                            sPendingBtTrackSr = 0;
                            sLastBtDumpProbeMs = 0L;
                            if (fBtRemoved) {
                                sPushedBtCodecInfo = new JSONObject();
                                sPushedBtCodecMs = 0L;
                                sCachedBtDumpCodec = new JSONObject();
                            }
                            notifyBtBridgeEvent(true);
                            scheduleAdaptiveBitPerfectCheck(true);
                        }
                    }, 200);
                }
            }, sMainHandler);
            Log.i(TAG, "Registered live AudioDeviceCallback");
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
            if (!sConfig.has("multiAudioFocus")) sConfig.put("multiAudioFocus", false);
            if (!sConfig.has("lowLatencyMode")) sConfig.put("lowLatencyMode", "auto_game");
            if (!sConfig.has("autoBitPerfect")) sConfig.put("autoBitPerfect", true);
            if (!sConfig.has("statusBarRateNotif")) sConfig.put("statusBarRateNotif", true);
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
            out.put("type", 0);
            out.put("address", "");
            out.put("name", "System Default (Auto)");
            out.put("sampleRate", 0);
            out.put("bitDepth", 0);
            out.put("channelMode", 0);
            out.put("mixerBehavior", 1);
            out.put("btCodec", -1);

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
            root.put("lowLatencyMode", "auto_game"); // "auto_game", "always", "off"
            root.put("autoBitPerfect", true);
            root.put("statusBarRateNotif", true);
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

    private static String getLowLatencyMode() {
        return sConfig.optString("lowLatencyMode", "auto_game");
    }

    // =========================================================================
    // LOW-LATENCY GAME & AUDIO SYNC ENGINE (ZERO QUALITY LOSS)
    // =========================================================================

    private static void evaluateLowLatencyGameSync(PackageManager pm) {
        String mode = getLowLatencyMode();
        boolean wantLowLat;
        String wantTier;
        String detectedGame = "";

        if ("off".equals(mode)) {
            wantLowLat = false;
            wantTier = "hq";
        } else if ("always_ull".equals(mode)) {
            wantLowLat = true;
            wantTier = "ull";
            detectedGame = "Always-On Ultra Low Latency";
        } else if ("always".equals(mode)) {
            wantLowLat = true;
            wantTier = "ll";
            detectedGame = "Always-On Low Latency";
        } else {
            // "auto_game" (ULL ~45ms) or "auto_game_ll" (LL ~60ms):
            // engage when any playing app is USAGE_GAME or foreground app is CATEGORY_GAME / rhythm game!
            for (PlayingAppInfo info : sPlayingApps.values()) {
                if (info.isGame) {
                    detectedGame = info.pkg;
                    break;
                }
            }
            if (detectedGame.isEmpty()) {
                detectedGame = findForegroundGamePkg(pm);
            }
            wantLowLat = !detectedGame.isEmpty();
            wantTier = wantLowLat ? ("auto_game_ll".equals(mode) ? "ll" : "ull") : "hq";
        }

        if (wantLowLat != sGameModeEngaged || !wantTier.equals(sActiveLlTier)) {
            sGameModeEngaged = wantLowLat;
            sActiveLlTier = wantTier;
            sActiveGamePkg = detectedGame;
            applyLowLatencyState(wantLowLat, wantTier);
        }
    }

    private static String findForegroundGamePkg(PackageManager pm) {
        refreshGameManagerListIfNeeded();
        // 1. Check current focused window package (catches Unity/rhythm games like BanG Dream! Our Notes immediately!)
        String focusPkg = probeCurrentFocusedPkg();
        if (!focusPkg.isEmpty() && isPackageGame(pm, focusPkg)) {
            return focusPkg;
        }
        // 2. Fallback: ActivityManager foreground processes
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) sCtx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am == null) return "";
            List<android.app.ActivityManager.RunningAppProcessInfo> procs = am.getRunningAppProcesses();
            if (procs == null) return "";
            for (android.app.ActivityManager.RunningAppProcessInfo p : procs) {
                if (p.importance == android.app.ActivityManager.RunningAppProcessInfo.IMPORTANCE_FOREGROUND
                        && p.pkgList != null) {
                    for (String pkg : p.pkgList) {
                        if (isPackageGame(pm, pkg)) return pkg;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return "";
    }

    private static void refreshGameManagerListIfNeeded() {
        long now = System.currentTimeMillis();
        // Fixed: never hammer `dumpsys game` every 550ms when list is empty! Refresh every 2 min.
        if (sLastGameMgrProbeMs > 0L && (now - sLastGameMgrProbeMs) < 120000L) return;
        sLastGameMgrProbeMs = now;
        try {
            Process proc = new ProcessBuilder("dumpsys", "game").redirectErrorStream(true).start();
            BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
            Pattern p1 = Pattern.compile("package\\s+([a-zA-Z0-9_.]+)");
            Pattern p2 = Pattern.compile("\\[Name:([a-zA-Z0-9_.]+)");
            String line;
            while ((line = br.readLine()) != null) {
                Matcher m1 = p1.matcher(line);
                if (m1.find()) sGameManagerPkgs.add(m1.group(1));
                Matcher m2 = p2.matcher(line);
                if (m2.find()) sGameManagerPkgs.add(m2.group(1));
            }
            br.close();
            try { proc.waitFor(); } catch (Throwable ignored) {}
        } catch (Throwable ignored) {}
    }

    @SuppressWarnings("deprecation")
    private static String probeCurrentFocusedPkg() {
        long now = System.currentTimeMillis();
        if ((now - sLastFocusProbeMs) < 900L) return sCachedFocusPkg;
        sLastFocusProbeMs = now;

        // Zero-fork in-process Binder query first (~0.2ms, zero shell/dumpsys forks!)
        try {
            android.app.ActivityManager am = (android.app.ActivityManager) sCtx.getSystemService(Context.ACTIVITY_SERVICE);
            if (am != null) {
                List<android.app.ActivityManager.RunningTaskInfo> tasks = am.getRunningTasks(1);
                if (tasks != null && !tasks.isEmpty() && tasks.get(0) != null && tasks.get(0).topActivity != null) {
                    String topPkg = tasks.get(0).topActivity.getPackageName();
                    if (topPkg != null && !topPkg.isEmpty()
                            && !"com.android.systemui".equals(topPkg) && !"android".equals(topPkg)) {
                        sCachedFocusPkg = topPkg;
                        return sCachedFocusPkg;
                    }
                }
            }
        } catch (Throwable ignored) {}

        // Rare fallback only if Binder query returned nothing
        if ((now - sLastFocusProbeMs) < 0L) return sCachedFocusPkg;
        try {
            Process proc = new ProcessBuilder("dumpsys", "window", "displays")
                    .redirectErrorStream(true).start();
            BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
            Pattern p = Pattern.compile("([a-zA-Z0-9_]+\\.[a-zA-Z0-9_.]+)/");
            String line;
            String found = "";
            while ((line = br.readLine()) != null) {
                if (!line.contains("mCurrentFocus") && !line.contains("mFocusedApp")) continue;
                Matcher m = p.matcher(line);
                if (m.find()) {
                    String cand = m.group(1);
                    if (!"com.android.systemui".equals(cand) && !"android".equals(cand)) {
                        found = cand;
                        break;
                    }
                }
            }
            br.close();
            try { proc.waitFor(); } catch (Throwable ignored) {}
            sCachedFocusPkg = found;
        } catch (Throwable ignored) {}
        return sCachedFocusPkg;
    }

    private static boolean isPackageGame(PackageManager pm, String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (sGameManagerPkgs.contains(pkg)) return true;
        String low = pkg.toLowerCase(Locale.US);
        if (low.contains("ournotes") || low.contains("our_notes")
                || low.contains("sirius") || low.contains("bangdream") || low.contains("bang_dream")
                || low.contains("bandori") || low.contains("bushiroad") || low.contains("craftegg")
                || low.contains("girlsband") || low.contains("garupa") || low.contains("d4dj")
                || low.contains("sekai") || low.contains("proseka") || low.contains("colorfulstage")
                || low.contains("arcaea") || low.contains("phigros") || low.contains("sonolus")
                || low.contains("cytus") || low.contains("deemo") || low.contains("rotaeno")
                || low.contains("kalpa") || low.contains("hololive.dreams") || low.contains("rhythm")
                || low.contains("musedash") || low.contains("osu") || low.contains("malody")
                || low.contains("lanota") || low.contains("takumi") || low.contains("rizline")
                || low.contains("paradigm") || low.contains("vividstasis") || low.contains("dynamix")
                || low.contains("voez") || low.contains("milthm") || low.contains("perfectpiano")
                || low.contains("genshin") || low.contains("honkai") || low.contains("wuthering")
                || low.contains("pubg") || low.contains("codm") || low.contains("mobilelegends")
                || low.contains("wildrift") || low.contains("brawlstars") || low.contains("valorant")
                || low.startsWith("game.")) {
            return true;
        }
        try {
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            if (ai == null) return false;
            if (ai.category == ApplicationInfo.CATEGORY_GAME) return true;
            if ((ai.flags & ApplicationInfo.FLAG_IS_GAME) != 0) return true;
        } catch (Throwable ignored) {}
        return false;
    }

    private static void syncBtLlHardwareProp(String tier) {
        String normalized = ("ull".equals(tier) || "ll".equals(tier)) ? tier : "hq";
        if (normalized.equals(sLastAppliedBtLlProp)) return;
        sLastAppliedBtLlProp = normalized;
        try {
            // Readable by com.android.bluetooth (bluetooth_config_prop SELinux policy)
            Process p = new ProcessBuilder("sh", "-c",
                    "setprop persist.bluetooth.muyu_ll_mode " + normalized
                    + " 2>/dev/null || resetprop persist.bluetooth.muyu_ll_mode " + normalized + " 2>/dev/null; "
                    + "setprop debug.muyu.bt_ll_mode " + normalized + " 2>/dev/null || true")
                    .redirectErrorStream(true).start();
            p.waitFor();
            Log.i(TAG, "Synced WCN785x BT LL hardware property -> " + normalized);
        } catch (Throwable t) {
            Log.w(TAG, "syncBtLlHardwareProp warning: " + t.getMessage());
        }
    }

    private static void applyLowLatencyState(boolean enable, String tier) {
        try {
            String hwTier = enable ? (("ll".equals(tier)) ? "ll" : "ull") : "hq";

            // 1. IMMEDIATELY sync WCN785x QTI HCI engine property BEFORE any A2DP reconfigure!
            //    Ensures com.android.bluetooth native hook rewrites ttp (45/60ms) + encoder_mode (0x4000/0x2000)
            //    on offload start AND live-switches via 0xFC0A sub 0x13 without dropping audio!
            syncBtLlHardwareProp(hwTier);
            notifyBtBridgeEvent(true);

            // 2. Qualcomm audio.primary.pineapple.so PAL Game Low-Latency parameter
            if (sAudio != null) {
                sAudio.setParameters(enable
                        ? "game_mode=true;bt_a2dp_low_latency=true"
                        : "game_mode=false;bt_a2dp_low_latency=false");
            }

            // 3. Keep a silent 0-gain PERFORMANCE_MODE_LOW_LATENCY USAGE_GAME AudioTrack alive ONLY during
            //    active game / Always-LL so AudioFlinger keeps FastMixer + BTA_AvSetLatency(true) engaged!
            //    Also bounce it at +1600ms after BT codec reconfigure so AudioFlinger re-applies
            //    SetLatencyMode(LOW_LATENCY) once BtLowLatencyBridge re-enables setLowLatencyAudioAllowed(true)!
            setFastLowLatencyKeeper(enable);
            if (enable && sMainHandler != null) {
                sMainHandler.postDelayed(new Runnable() {
                    @Override public void run() {
                        if (sGameModeEngaged) {
                            setFastLowLatencyKeeper(false);
                            sMainHandler.postDelayed(new Runnable() {
                                @Override public void run() {
                                    if (sGameModeEngaged) setFastLowLatencyKeeper(true);
                                }
                            }, 120L);
                        }
                    }
                }, 1650L);
            }

            // 4. Bluetooth proxy (fallback if available; primary BLUETOOTH_PRIVILEGED A2DP switch also runs in SystemUI bridge!)
            if (sA2dpProxy != null) {
                List<BluetoothDevice> devs = sA2dpProxy.getConnectedDevices();
                if (devs != null) {
                    for (BluetoothDevice d : devs) {
                        try {
                            callMethod(d, "setLowLatencyAudioAllowed",
                                    new Class<?>[]{boolean.class}, new Object[]{enable});
                        } catch (Throwable ignored) {}

                        try {
                            Object dynSup = callNoArg(sA2dpProxy, "getDynamicBufferSupport");
                            if (dynSup instanceof Integer && ((Integer) dynSup) > 0) {
                                Object st = callMethod(sA2dpProxy, "getCodecStatus",
                                        new Class<?>[]{BluetoothDevice.class}, new Object[]{d});
                                Object cfg = st != null ? callNoArg(st, "getCodecConfig") : null;
                                int ct = cfg != null ? getIntNoArg(cfg, "getCodecType", -1) : -1;
                                Object constraints = callNoArg(sA2dpProxy, "getBufferConstraints");
                                if (constraints != null && ct >= 0) {
                                    Object bc = callMethod(constraints, "forCodec",
                                            new Class<?>[]{int.class}, new Object[]{ct});
                                    if (bc != null) {
                                        int targetMs = enable
                                                ? getIntNoArg(bc, "getMinimumMillis", 0)
                                                : getIntNoArg(bc, "getDefaultMillis", 0);
                                        if (targetMs > 0) {
                                            callMethod(sA2dpProxy, "setBufferLengthMillis",
                                                    new Class<?>[]{int.class, int.class},
                                                    new Object[]{ct, targetMs});
                                        }
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}

                        // Smart aptX Adaptive switch (ZERO quality loss):
                        //   Lossless 44.1kHz (240-360ms ARQ) <-> 48kHz / 24-bit ULL (~45ms) / LL (~60ms)!
                        try {
                            Object st = callMethod(sA2dpProxy, "getCodecStatus",
                                    new Class<?>[]{BluetoothDevice.class}, new Object[]{d});
                            Object cfg = st != null ? callNoArg(st, "getCodecConfig") : null;
                            if (cfg != null) {
                                int ct = getIntNoArg(cfg, "getCodecType", -1);
                                if (ct == CODEC_APTX_ADAPTIVE) {
                                    if (enable) {
                                        applyAptxAdaptiveLowLatency(d, st, cfg, hwTier);
                                        sSwitchedAptxForGame = true;
                                    } else if (sSwitchedAptxForGame) {
                                        sSwitchedAptxForGame = false;
                                        JSONObject defOut = sConfig.optJSONObject("defaultOutput");
                                        int savedCodec = defOut != null ? defOut.optInt("btCodec", -1) : -1;
                                        if (savedCodec >= 0) {
                                            applyBluetoothCodecConfig(d.getAddress(), savedCodec,
                                                    defOut.optInt("sampleRate", 0),
                                                    defOut.optInt("bitDepth", 0),
                                                    defOut.optInt("channelMode", 0));
                                        } else {
                                            applyAptxAdaptiveLowLatency(d, st, cfg, "hq");
                                        }
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            }
            Log.i(TAG, "Low-Latency Game Sync -> " + (enable ? "ENGAGED [" + hwTier.toUpperCase(Locale.US) + "] (" + sActiveGamePkg + ")" : "NORMAL [HQ]"));
        } catch (Throwable t) {
            Log.w(TAG, "applyLowLatencyState warning", t);
        }
    }

    private static synchronized void setFastLowLatencyKeeper(boolean enable) {
        if (enable) {
            if (sFastKeeperRun.compareAndSet(false, true)) {
                Thread t = new Thread(new Runnable() {
                    @Override
                    public void run() {
                        android.media.AudioTrack track = null;
                        try {
                            int sr = 48000;
                            int minBuf = android.media.AudioTrack.getMinBufferSize(
                                    sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT);
                            if (minBuf <= 0) minBuf = 1920;
                            track = new android.media.AudioTrack.Builder()
                                    .setAudioAttributes(new android.media.AudioAttributes.Builder()
                                            .setUsage(android.media.AudioAttributes.USAGE_GAME)
                                            .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                                            .build())
                                    .setAudioFormat(new AudioFormat.Builder()
                                            .setSampleRate(sr)
                                            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                                            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                                            .build())
                                    .setPerformanceMode(android.media.AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                                    .setBufferSizeInBytes(minBuf)
                                    .setTransferMode(android.media.AudioTrack.MODE_STREAM)
                                    .build();
                            track.setVolume(0.0f);
                            track.play();
                            short[] silent = new short[480 * 2]; // 10ms zero PCM
                            Log.i(TAG, "FastMixer + BT LOW_LATENCY keeper started (minBuf=" + minBuf + ")");
                            while (sFastKeeperRun.get()) {
                                int w = track.write(silent, 0, silent.length);
                                if (w < 0) Thread.sleep(50);
                            }
                        } catch (Throwable ex) {
                            Log.w(TAG, "FastLowLatencyKeeper stopped: " + ex.getMessage());
                        } finally {
                            if (track != null) {
                                try { track.stop(); } catch (Throwable ignored) {}
                                try { track.release(); } catch (Throwable ignored) {}
                            }
                            sFastKeeperRun.set(false);
                            Log.i(TAG, "FastMixer + BT LOW_LATENCY keeper released");
                        }
                    }
                }, "MuyuFastLLKeeper");
                t.setDaemon(true);
                t.start();
                sFastKeeperThread = t;
            }
        } else {
            sFastKeeperRun.set(false);
            Thread t = sFastKeeperThread;
            if (t != null) {
                t.interrupt();
                sFastKeeperThread = null;
            }
        }
    }

    private static Object resolveAptxAdaptiveCodecType(Object codecStatus) throws Exception {
        if (codecStatus != null) {
            List<?> caps = (List<?>) callNoArg(codecStatus, "getCodecsSelectableCapabilities");
            if (caps != null) {
                for (Object cap : caps) {
                    if (getIntNoArg(cap, "getCodecType", -1) == CODEC_APTX_ADAPTIVE) {
                        Object ext = callNoArg(cap, "getExtendedCodecType");
                        if (ext != null) return ext;
                    }
                }
            }
        }
        Class<?> typeClass = Class.forName("android.bluetooth.BluetoothCodecType");
        Constructor<?> tc = typeClass.getDeclaredConstructor(int.class, long.class, String.class);
        tc.setAccessible(true);
        return tc.newInstance(CODEC_APTX_ADAPTIVE, CODEC_ID_APTX_ADAPTIVE, "aptX Adaptive");
    }

    private static void applyAptxAdaptiveLowLatency(BluetoothDevice dev, Object codecStatus, Object curCfg, String tier) {
        try {
            Class<?> typeClass = Class.forName("android.bluetooth.BluetoothCodecType");
            Class<?> cfgClass = Class.forName("android.bluetooth.BluetoothCodecConfig");
            Object typeObj = resolveAptxAdaptiveCodecType(codecStatus);
            Constructor<?> cfgCtor = cfgClass.getDeclaredConstructor(
                    typeClass, int.class, int.class, int.class, int.class,
                    long.class, long.class, long.class, long.class);
            cfgCtor.setAccessible(true);

            boolean isLowLat = "ull".equals(tier) || "ll".equals(tier);
            int srMask = isLowLat ? 2 /* 48000 Hz */ : 1 /* 44100 Hz Lossless */;
            int bpsMask = 2; // 24-bit studio depth preserved in ALL modes!
            int chMask = 2;  // Stereo
            long spec1 = "ull".equals(tier) ? APTX_MODE_ULTRA_LOW_LATENCY
                    : ("ll".equals(tier) ? APTX_MODE_LOW_LATENCY : APTX_MODE_HIGH_QUALITY);
            long spec3 = isLowLat ? 0L : 0x2000L;

            // If already on 48kHz with a different codec_specific_1, nudge sample rate briefly so
            // A2dpCodecConfig::setCodecUserConfig sets p_restart_output=true and reconfigures ADSP!
            int curSrMask = curCfg != null ? getIntNoArg(curCfg, "getSampleRate", 0) : 0;
            long curSpec1 = curCfg != null ? getLongNoArg(curCfg, "getCodecSpecific1") : 0L;
            if (isLowLat && curSrMask == 2 && curSpec1 != spec1) {
                Object nudgeCfg = cfgCtor.newInstance(typeObj, 1_000_000, 1, bpsMask, chMask,
                        spec1, 0L, 0L, 0L);
                callMethod(sA2dpProxy, "setCodecConfigPreference",
                        new Class<?>[]{BluetoothDevice.class, cfgClass}, new Object[]{dev, nudgeCfg});
                try { Thread.sleep(160); } catch (InterruptedException ignored) {}
            }

            Object cfg = cfgCtor.newInstance(typeObj, 1_000_000, srMask, bpsMask, chMask,
                    spec1, 0L, spec3, 0L);
            callMethod(sA2dpProxy, "setCodecConfigPreference",
                    new Class<?>[]{BluetoothDevice.class, cfgClass}, new Object[]{dev, cfg});
            Log.i(TAG, "aptX Adaptive mode -> " + (isLowLat
                    ? ("48kHz/24-bit " + tier.toUpperCase(Locale.US) + " (spec1=0x" + Long.toHexString(spec1) + ")")
                    : "44.1kHz/24-bit Lossless (spec1=0x1000)"));
        } catch (Throwable t) {
            Log.w(TAG, "applyAptxAdaptiveLowLatency warning", t);
        }
    }

    // =========================================================================
    // MULTI AUDIO FOCUS ENGINE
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
    // REAL-TIME PLAYING-ONLY PER-APP & PER-DEVICE VOLUME ENGINE
    // =========================================================================

    private static float volumePctToGain(int pct, boolean muted) {
        if (muted || pct <= 0) return 0.0f;
        if (pct >= 100) return 1.0f;
        return (float) Math.max(0.001, Math.min(1.0, Math.pow(pct / 100.0, 1.5)));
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

    private static int getDeviceVolumePct(String devKey) {
        Integer v = sDeviceVolumes.get(devKey);
        return v != null ? Math.max(0, Math.min(100, v)) : 100;
    }

    private static boolean getDeviceMuted(String devKey) {
        Boolean m = sDeviceMutes.get(devKey);
        return m != null && m;
    }

    private static String deviceKeyOf(int type, String addr) {
        return type + "|" + (addr != null ? addr : "");
    }

    private static void enforceAllPerAppVolumes(List<AudioPlaybackConfiguration> configs) {
        if (sAudio == null || sCtx == null) return;
        try {
            if (configs == null) {
                configs = sAudio.getActivePlaybackConfigurations();
            }
            if (configs == null) return;

            PackageManager pm = sCtx.getPackageManager();
            Set<Integer> livePiids = new HashSet<>();
            Map<String, PlayingAppInfo> activeNow = new LinkedHashMap<>();
            PlayingAppInfo fastNewMediaApp = null;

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

                if (uid <= 1000) continue;
                String[] pkgs = pm.getPackagesForUid(uid);
                if (pkgs == null || pkgs.length == 0) continue;
                String pkg = pkgs[0];
                if ("com.android.systemui".equals(pkg) || "android".equals(pkg)
                        || "com.muyu.audiorouter".equals(pkg)) continue;

                // STRICT: ONLY include apps that are ACTUALLY PLAYING RIGHT NOW (PLAYER_STATE_STARTED == 2)!
                boolean isStarted = (state == 2 /* PLAYER_STATE_STARTED */);

                AudioAttributes aa = cfg.getAudioAttributes();
                int usage = aa != null ? aa.getUsage() : AudioAttributes.USAGE_UNKNOWN;
                boolean isMediaOrGame = (usage == AudioAttributes.USAGE_MEDIA
                        || usage == AudioAttributes.USAGE_GAME
                        || usage == AudioAttributes.USAGE_UNKNOWN
                        || usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
                        || usage == AudioAttributes.USAGE_ASSISTANT
                        || usage == AudioAttributes.USAGE_ASSISTANCE_NAVIGATION_GUIDANCE);

                AudioDeviceInfo routedDev = getPlaybackDeviceSafe(cfg);
                if (routedDev == null) {
                    routedDev = resolveExpectedOutputDeviceForPkg(pkg);
                }
                String devKey = routedDev != null ? deviceKeyOf(routedDev.getType(), routedDev.getAddress()) : "0|";

                if (isStarted && isMediaOrGame) {
                    PlayingAppInfo info = activeNow.get(pkg);
                    if (info == null) {
                        info = new PlayingAppInfo(pkg, uid, resolveAppLabel(pm, pkg));
                        activeNow.put(pkg, info);
                    }
                    info.usage = usage;
                    info.isGame = (usage == AudioAttributes.USAGE_GAME) || isPackageGame(pm, pkg);
                    if (routedDev != null) {
                        info.routedDeviceId = routedDev.getId();
                        info.routedDeviceType = routedDev.getType();
                        info.routedDeviceAddr = routedDev.getAddress() != null ? routedDev.getAddress() : "";
                        info.routedDeviceName = cleanShortDeviceName(routedDev);
                        info.routedDeviceKey = devKey;
                    }
                    // ALWAYS read instant t=0ms sampleRate from AudioPlaybackConfiguration FIRST!
                    // Only allow sFlingerTracksByUid.sampleRate to override when cfgSr <= 0 OR
                    // AudioFlinger was freshly probed AFTER the newest track started (prevents Song 1's
                    // stale rate from overwriting Song 2's fresh rate at t=0ms!).
                    int cfgSr = getIntNoArg(cfg, "getSampleRate", 0);
                    int cfgCh = getIntNoArg(cfg, "getChannelMask", 0);
                    boolean isNewMediaPiid = (usage == AudioAttributes.USAGE_MEDIA || usage == AudioAttributes.USAGE_UNKNOWN)
                            && !info.isGame && !sKnownStartedMediaPiids.contains(piid);
                    if (isNewMediaPiid) {
                        sKnownStartedMediaPiids.add(piid);
                        sLastNewMediaPiidMs = System.currentTimeMillis();
                    }
                    if (cfgSr >= 8000 && cfgSr <= 384000) info.sampleRate = cfgSr;
                    if (cfgCh > 0) info.channelMask = cfgCh;

                    TrackFlingerInfo tf = sFlingerTracksByUid.get(uid);
                    if (tf != null) {
                        boolean flingerFresh = (sLastFlingerProbeFinishMs >= sLastNewMediaPiidMs);
                        if ((info.sampleRate <= 0 || flingerFresh) && tf.sampleRate >= 8000 && tf.sampleRate <= 384000) {
                            info.sampleRate = tf.sampleRate;
                        }
                        if (tf.encoding > 0) info.audioEncoding = tf.encoding;
                        if (tf.bitDepth > 0) info.bitDepth = tf.bitDepth;
                        if (info.channelMask <= 0 && tf.channelMask > 0) info.channelMask = tf.channelMask;
                        info.trackBitPerfect = tf.bitPerfect;
                    }
                    if (isNewMediaPiid && info.sampleRate >= 8000) {
                        fastNewMediaApp = info;
                    }
                }

                // Compute effective multiplicative gain = App Gain * Secondary Device Gain
                int appPct = getSavedAppVolumePct(pkg);
                boolean appMuted = getSavedAppMuted(pkg);
                float appGain = volumePctToGain(appPct, appMuted);

                int devPct = getDeviceVolumePct(devKey);
                boolean devMuted = getDeviceMuted(devKey);
                float devGain = volumePctToGain(devPct, devMuted);

                float targetGain = appGain * devGain;
                Float prevApplied = sPiidAppliedGain.get(piid);
                boolean needsApply = (prevApplied == null && targetGain < 0.999f)
                        || (prevApplied != null && Math.abs(prevApplied - targetGain) > 0.002f);

                if (needsApply) {
                    float fromGain = (prevApplied != null) ? prevApplied : 1.0f;
                    applyGainToPlayer(cfg, piid, fromGain, targetGain);
                }
            }

            // Replace sPlayingApps atomically so paused/stopped apps vanish immediately!
            sPlayingApps.keySet().retainAll(activeNow.keySet());
            sPlayingApps.putAll(activeNow);

            sPiidAppliedGain.keySet().retainAll(livePiids);
            sPiidHasShaper.retainAll(livePiids);
            sPiidHasBtFadeShaper.retainAll(livePiids);
            sKnownStartedMediaPiids.retainAll(livePiids);

            // ZERO-DELAY FAST-PATH (t = ~1ms!): When a brand-new USAGE_MEDIA AudioTrack starts
            // with an already-known sampleRate, immediately push BT A2DP rate or kick USB DAC
            // BEFORE any dumpsys fork or debounce delay — switches during the song's 0:00.0 silent intro!
            if (fastNewMediaApp != null && isAutoBitPerfectEnabled()) {
                fastDispatchNewMediaTrack(fastNewMediaApp);
            }

            // Detect new AudioTrack / song creation immediately via active piid signature!
            StringBuilder piidSb = new StringBuilder();
            List<Integer> sortedPiids = new ArrayList<>(livePiids);
            Collections.sort(sortedPiids);
            for (Integer id : sortedPiids) piidSb.append(id).append(',');
            String newPiidSig = piidSb.toString();
            if (!newPiidSig.equals(sLastActivePiidsSig)) {
                sLastActivePiidsSig = newPiidSig;
                if (!activeNow.isEmpty()) {
                    scheduleAdaptiveBitPerfectCheck(true, fastNewMediaApp != null);
                }
            }
            syncPlayingOnlyTelemetryNotification(!activeNow.isEmpty());
        } catch (Throwable t) {
            Log.w(TAG, "enforceAllPerAppVolumes warning", t);
        }
    }

    private static AudioDeviceInfo resolveExpectedOutputDeviceForPkg(String pkg) {
        try {
            JSONObject perApp = sConfig.optJSONObject("perApp");
            if (perApp != null && perApp.has(pkg)) {
                JSONObject p = perApp.optJSONObject(pkg);
                if (p != null && p.optInt("outType", 0) > 0) {
                    AudioDeviceInfo d = findDevice(AudioManager.GET_DEVICES_OUTPUTS,
                            p.optInt("outType", 0), p.optString("outAddr", ""));
                    if (d != null) return d;
                }
            }
            return resolvePrimarySystemOutputDevice();
        } catch (Throwable ignored) {}
        return null;
    }

    private static AudioDeviceInfo resolvePrimarySystemOutputDevice() {
        if (sAudio == null) return null;
        try {
            JSONObject defOut = sConfig.optJSONObject("defaultOutput");
            if (defOut != null && defOut.optInt("type", 0) > 0) {
                AudioDeviceInfo d = findDevice(AudioManager.GET_DEVICES_OUTPUTS,
                        defOut.optInt("type", 0), defOut.optString("address", ""));
                if (d != null) return d;
            }
            // Fallback priority: USB DAC -> Bluetooth A2DP / LE -> Wired -> Built-in Speaker
            AudioDeviceInfo[] devs = sAudio.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            AudioDeviceInfo usb = null, bt = null, wired = null, spk = null;
            if (devs != null) {
                for (AudioDeviceInfo d : devs) {
                    int t = d.getType();
                    if (t == AudioDeviceInfo.TYPE_USB_DEVICE || t == AudioDeviceInfo.TYPE_USB_HEADSET) usb = d;
                    else if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || isLeAudioDeviceType(t)) bt = d;
                    else if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) wired = d;
                    else if (t == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) spk = d;
                }
            }
            if (usb != null) return usb;
            if (bt != null) return bt;
            if (wired != null) return wired;
            return spk;
        } catch (Throwable ignored) {}
        return null;
    }

    private static void applyGainToPlayer(AudioPlaybackConfiguration cfg, int piid, float fromGain, float targetGain) {
        try {
            Object proxy = callNoArg(cfg, "getPlayerProxy");
            if (proxy == null) return;

            boolean appliedViaShaper = false;
            try {
                Constructor<VolumeShaper.Configuration> ctor = VolumeShaper.Configuration.class.getDeclaredConstructor(
                        int.class, int.class, int.class, double.class, int.class, float[].class, float[].class);
                ctor.setAccessible(true);
                float[] times = new float[]{0.0f, 1.0f};
                float[] vols = new float[]{
                        Math.max(0.0f, Math.min(1.0f, fromGain)),
                        Math.max(0.0f, Math.min(1.0f, targetGain))
                };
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
                Log.w(TAG, "VolumeShaper failed for piid=" + piid + ", fallback setVolume");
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

    private static boolean isLeAudioDeviceType(int type) {
        return type == 26 /* TYPE_BLE_HEADSET */
                || type == 27 /* TYPE_BLE_SPEAKER */
                || type == 30 /* TYPE_BLE_BROADCAST */;
    }

    /**
     * Applies an independent smooth VolumeShaper fade-down / fade-up (SHAPER_ID_BT_SMOOTH)
     * across active media players around a genuine Bluetooth A2DP sample-rate transition,
     * eliminating harsh clicks/pops and making rate adaptation sound like a studio micro-crossfade.
     * Always arms a safety auto-restore timer so volume can NEVER remain ducked.
     */
    private static void applyBtSmoothFade(boolean fadeDown, int durationMs) {
        if (sAudio == null) return;
        final int dur = Math.max(40, Math.min(400, durationMs));
        try {
            if (sMainHandler != null && sBtFadeRestoreTask != null) {
                sMainHandler.removeCallbacks(sBtFadeRestoreTask);
                sBtFadeRestoreTask = null;
            }
            List<AudioPlaybackConfiguration> configs = sAudio.getActivePlaybackConfigurations();
            if (configs == null || configs.isEmpty()) return;

            Constructor<VolumeShaper.Configuration> ctor = VolumeShaper.Configuration.class.getDeclaredConstructor(
                    int.class, int.class, int.class, double.class, int.class, float[].class, float[].class);
            ctor.setAccessible(true);
            float[] times = new float[]{0.0f, 0.5f, 1.0f};
            float[] vols = fadeDown
                    ? new float[]{1.0f, 0.36f, 0.06f}
                    : new float[]{0.06f, 0.62f, 1.0f};
            VolumeShaper.Configuration shaperCfg = ctor.newInstance(
                    1, SHAPER_ID_BT_SMOOTH, 2, (double) dur, 1, times, vols);

            for (AudioPlaybackConfiguration cfg : configs) {
                if (cfg == null) continue;
                Integer piidObj = (Integer) callNoArg(cfg, "getPlayerInterfaceId");
                Integer stateObj = (Integer) callNoArg(cfg, "getPlayerState");
                if (piidObj == null || stateObj == null || stateObj != 2) continue;
                int piid = piidObj;
                Object proxy = callNoArg(cfg, "getPlayerProxy");
                if (proxy == null) continue;
                try {
                    VolumeShaper.Operation op;
                    if (sPiidHasBtFadeShaper.contains(piid)) {
                        Class<?> opBuilderCls = Class.forName("android.media.VolumeShaper$Operation$Builder");
                        Object opBuilder = opBuilderCls.getConstructor(VolumeShaper.Operation.class)
                                .newInstance(VolumeShaper.Operation.PLAY);
                        callMethod(opBuilder, "replace",
                                new Class<?>[]{int.class, boolean.class},
                                new Object[]{SHAPER_ID_BT_SMOOTH, Boolean.TRUE});
                        op = (VolumeShaper.Operation) callNoArg(opBuilder, "build");
                    } else {
                        op = VolumeShaper.Operation.PLAY;
                    }
                    Method applyShaper = proxy.getClass().getMethod("applyVolumeShaper",
                            VolumeShaper.Configuration.class, VolumeShaper.Operation.class);
                    applyShaper.invoke(proxy, shaperCfg, op);
                    sPiidHasBtFadeShaper.add(piid);
                } catch (Throwable ignored) {}
            }

            if (fadeDown && sMainHandler != null) {
                sBtFadeRestoreTask = new Runnable() {
                    @Override public void run() {
                        sBtFadeRestoreTask = null;
                        applyBtSmoothFade(false, 180);
                    }
                };
                sMainHandler.postDelayed(sBtFadeRestoreTask, 550L);
            }
        } catch (Throwable t) {
            Log.w(TAG, "applyBtSmoothFade warning", t);
        }
    }

    // =========================================================================
    // LIVE AUDIOFLINGER TELEMETRY (SAMPLE RATE, BIT DEPTH, BIT-PERFECT, LATENCY)
    // =========================================================================

    private static void probeAudioFlingerTelemetryIfNeeded(boolean force) {
        synchronized (sFlingerProbeLock) {
            long now = System.currentTimeMillis();
            long minInterval = force ? 75L : 550L;
            if ((now - sLastTelemetryProbeMs) < minInterval) return;
            sLastTelemetryProbeMs = now;
            try {
                Process proc = new ProcessBuilder("dumpsys", "media.audio_flinger").redirectErrorStream(true).start();
            BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
            String line;
            boolean inActiveThread = false;
            boolean inLocalLog = false;
            String curType = "";
            String curFlags = "";
            int curSr = 0;
            int curBits = 0;
            int curLat = 0;
            boolean curStandbyNo = false;
            boolean curBitPerfect = false;
            boolean curDirect = false;
            int curTrackSr = 0;
            int curTrackBits = 0;

            int bestSr = 0, bestBits = 0, bestLat = 0, bestTrackSr = 0, bestTrackBits = 0;
            String bestMode = "Idle";
            boolean bestBp = false;
            boolean bestDirect = false;
            int bestPriority = -1;
            String detectedEffect = "";
            boolean inEffectBlock = false;
            boolean curEffectEnabled = false;
            boolean curEffectInternal = false;

            Map<Integer, TrackFlingerInfo> freshTracks = new HashMap<>();

            Pattern pLat = Pattern.compile("latency=([0-9]+(?:\\.[0-9]+)?)\\s*ms");
            Pattern pSr = Pattern.compile("Sample rate:\\s*(\\d+)\\s*Hz");
            Pattern pWriteLat = Pattern.compile("Threadloop write latency stats:\\s*ave=([0-9]+(?:\\.[0-9]+)?)");
            // Verified against Android 17 (PixelOS 17 muyu) dumpsys media.audio_flinger:
            //  Id  Active  pid/uid  Session  PortId  State  Flags  Format(8hex)  ChMask(8hex)  SRate  ST  Usg  ...  BitPerfect  InternalMute  Latency
            Pattern pTrackRow = Pattern.compile(
                    "\\s+(\\d+)\\s+(yes|no)\\s+\\d+/\\s*(\\d+)\\s+\\d+\\s+\\d+\\s+\\S+\\s+0x[0-9a-fA-F]+\\s+([0-9a-fA-F]{8})\\s+([0-9a-fA-F]{8})\\s+(\\d{4,6})\\s+(\\d+)\\s+(\\d+)\\s+.*?\\s+(true|false)\\s+(true|false)\\s+([0-9]+(?:\\.[0-9]+)?)?");

            while ((line = br.readLine()) != null) {
                // STOP immediately at historical closed threads ("- Output thread ..." / "Previous threads")
                if (line.startsWith("- Output thread ") || line.startsWith("Previous threads")) {
                    break;
                }
                if (line.startsWith("Output thread ")) {
                    if (inActiveThread && curStandbyNo) {
                        int prio = curBitPerfect ? 5 : (curType.contains("OFFLOAD") ? 4 : (curType.contains("DIRECT") ? 3 : 2));
                        if (prio > bestPriority) {
                            bestPriority = prio;
                            bestSr = curSr;
                            bestBits = curBits;
                            bestLat = curLat;
                            bestBp = curBitPerfect;
                            bestDirect = curDirect;
                            bestTrackSr = curTrackSr;
                            bestTrackBits = curTrackBits;
                            bestMode = describePipelineMode(curType, curFlags, curBitPerfect);
                        }
                    }
                    inActiveThread = true;
                    inLocalLog = false;
                    curType = line;
                    curFlags = "";
                    curSr = 0;
                    curBits = 0;
                    curLat = 0;
                    curTrackSr = 0;
                    curTrackBits = 0;
                    curStandbyNo = false;
                    curBitPerfect = line.contains("BIT_PERFECT");
                    curDirect = line.contains("DIRECT") || line.contains("OFFLOAD");
                } else if (inActiveThread) {
                    String t = line.trim();
                    if (t.startsWith("Effect ID ")) {
                        inEffectBlock = true;
                        curEffectEnabled = false;
                        curEffectInternal = false;
                        continue;
                    }
                    if (inEffectBlock) {
                        // Session State Registered Internal Enabled Suspended:
                        // 00000   000   y          n        y       n
                        if (t.matches("^\\d{5}\\s+\\d{3}\\s+[yn]\\s+[yn]\\s+[yn]\\s+[yn].*")) {
                            String[] cols = t.split("\\s+");
                            if (cols.length >= 6) {
                                curEffectInternal = "y".equals(cols[3]);
                                curEffectEnabled = "y".equals(cols[4]) && !"y".equals(cols[5]);
                            }
                        } else if (t.startsWith("- name:")) {
                            String eName = t.substring(7).trim();
                            if (curEffectEnabled && !curEffectInternal) {
                                String lowE = eName.toLowerCase(Locale.US);
                                if (lowE.contains("dap") || lowE.contains("dolby")) {
                                    detectedEffect = "Dolby Atmos";
                                } else if (!lowE.contains("volume") && !lowE.contains("helper")
                                        && !lowE.contains("listener") && !lowE.contains("visualizer")
                                        && detectedEffect.isEmpty()) {
                                    if (lowE.contains("dynamics")) detectedEffect = "Dynamics EQ";
                                    else if (lowE.contains("equalizer")) detectedEffect = "Equalizer";
                                    else if (lowE.contains("misound")) detectedEffect = "Mi Sound";
                                    else if (lowE.contains("james")) detectedEffect = "JamesDSP";
                                    else detectedEffect = eName;
                                }
                            }
                        } else if (t.startsWith("Local log:")) {
                            inEffectBlock = false;
                        }
                    }
                    if (t.startsWith("Local log:")) {
                        inLocalLog = true;
                        continue;
                    }
                    if (inLocalLog) continue;
                    if (t.equals("Standby: no")) {
                        curStandbyNo = true;
                    } else if (t.startsWith("Sample rate:")) {
                        Matcher m = pSr.matcher(t);
                        if (m.find()) curSr = Integer.parseInt(m.group(1));
                    } else if (t.startsWith("HAL format:")) {
                        if (t.contains("PCM_32") || t.contains("FLOAT")) curBits = 32;
                        else if (t.contains("PCM_24") || t.contains("PCM_8_24")) curBits = 24;
                        else if (t.contains("PCM_16")) curBits = 16;
                    } else if (t.contains("AudioStreamOut:") && t.contains("flags")) {
                        curFlags = t;
                        if (t.contains("BIT_PERFECT")) curBitPerfect = true;
                        if (t.contains("DIRECT") || t.contains("OFFLOAD")) curDirect = true;
                    } else if (t.contains("latency=")) {
                        Matcher m = pLat.matcher(t);
                        if (m.find()) curLat = Math.round(Float.parseFloat(m.group(1)));
                    } else if (t.startsWith("Threadloop write latency stats:")) {
                        if (curLat <= 0) {
                            Matcher mw = pWriteLat.matcher(t);
                            if (mw.find()) {
                                int wl = Math.round(Float.parseFloat(mw.group(1)));
                                if (wl > 0 && wl < 2000) curLat = wl;
                            }
                        }
                    } else if (line.contains("/") && line.contains(" yes ")) {
                        Matcher mt = pTrackRow.matcher(line);
                        if (mt.find()) {
                            int tId = Integer.parseInt(mt.group(1));
                            boolean isAct = "yes".equals(mt.group(2));
                            int tUid = Integer.parseInt(mt.group(3));
                            String fmtHex = mt.group(4);
                            String chHex = mt.group(5);
                            int tSr = Integer.parseInt(mt.group(6));
                            int tUsg = Integer.parseInt(mt.group(8));
                            boolean tBp = "true".equals(mt.group(9));
                            String tLatStr = mt.group(11);
                            if (curLat <= 0 && tLatStr != null && !tLatStr.isEmpty()) {
                                try {
                                    int tl = Math.round(Float.parseFloat(tLatStr));
                                    if (tl > 0 && tl < 2000) curLat = tl;
                                } catch (Throwable ignored) {}
                            }
                            int tEnc = nativeFormatHexToJavaEncoding(fmtHex);
                            int tBits = nativeFormatHexToBits(fmtHex);
                            int tCh = nativeChMaskHexToJava(chHex);
                            if (isAct && tUid > 1000 && tSr >= 8000 && tSr <= 384000) {
                                TrackFlingerInfo existing = freshTracks.get(tUid);
                                // Always prefer the NEWEST (highest trackId) active track when an app switches songs!
                                if (existing == null || tBp || (tId > existing.trackId)
                                        || (tUsg == AudioAttributes.USAGE_MEDIA && existing.usage != AudioAttributes.USAGE_MEDIA)) {
                                    freshTracks.put(tUid, new TrackFlingerInfo(
                                            tId, tUid, tSr, tEnc, tBits, tCh, tUsg, tBp,
                                            curSr, curBits, curBitPerfect || tBp, curDirect));
                                }
                                if (curTrackSr == 0 || tUsg == AudioAttributes.USAGE_MEDIA || tBp) {
                                    curTrackSr = tSr;
                                    curTrackBits = tBits;
                                }
                                if (tBp) curBitPerfect = true;
                            }
                        }
                    }
                }
            }
            if (inActiveThread && curStandbyNo) {
                int prio = curBitPerfect ? 5 : (curType.contains("OFFLOAD") ? 4 : (curType.contains("DIRECT") ? 3 : 2));
                if (prio > bestPriority) {
                    bestSr = curSr;
                    bestBits = curBits;
                    bestLat = curLat;
                    bestBp = curBitPerfect;
                    bestDirect = curDirect;
                    bestTrackSr = curTrackSr;
                    bestTrackBits = curTrackBits;
                    bestMode = describePipelineMode(curType, curFlags, curBitPerfect);
                }
            }
            br.close();
            try { proc.waitFor(); } catch (Throwable ignored) {}

            sFlingerTracksByUid = Collections.unmodifiableMap(freshTracks);
            sLastFlingerProbeFinishMs = System.currentTimeMillis();

            // Sync fresh AudioFlinger track formats back into live PlayingAppInfo entries
            for (PlayingAppInfo app : sPlayingApps.values()) {
                TrackFlingerInfo tf = freshTracks.get(app.uid);
                if (tf != null) {
                    if (tf.sampleRate >= 8000 && tf.sampleRate <= 384000) app.sampleRate = tf.sampleRate;
                    if (tf.encoding > 0) app.audioEncoding = tf.encoding;
                    if (tf.bitDepth > 0) app.bitDepth = tf.bitDepth;
                    if (app.channelMask <= 0 && tf.channelMask > 0) app.channelMask = tf.channelMask;
                    app.trackBitPerfect = tf.bitPerfect;
                }
            }

            sCachedHalSampleRate = bestSr;
            sCachedHalBitDepth = bestBits;
            sCachedPipelineMode = bestMode;
            sCachedBitPerfectActive = bestBp;
            sCachedDirectOrOffload = bestDirect;
            sCachedTrackSampleRate = bestTrackSr;
            sCachedTrackBitDepth = bestTrackBits;
            sActiveAudioEffectName = detectedEffect;
            // Reset latency cleanly when no active thread is playing (prevents stale BT 467ms on idle Speaker!)
            sCachedLatencyMs = bestLat;
            } catch (Throwable ignored) {}
        }
    }

    private static int nativeFormatHexToJavaEncoding(String hex) {
        if (hex == null) return AudioFormat.ENCODING_PCM_16BIT;
        try {
            int v = (int) Long.parseLong(hex, 16);
            switch (v) {
                case 0x00000001: return AudioFormat.ENCODING_PCM_16BIT;        // AUDIO_FORMAT_PCM_16_BIT
                case 0x00000003: return 22;                                     // AUDIO_FORMAT_PCM_32_BIT -> ENCODING_PCM_32BIT
                case 0x00000004: return 21;                                     // AUDIO_FORMAT_PCM_8_24_BIT -> 24-bit
                case 0x00000005: return AudioFormat.ENCODING_PCM_FLOAT;         // AUDIO_FORMAT_PCM_FLOAT
                case 0x00000006: return 21;                                     // AUDIO_FORMAT_PCM_24_BIT_PACKED -> ENCODING_PCM_24BIT_PACKED
                default: return AudioFormat.ENCODING_PCM_16BIT;
            }
        } catch (Throwable ignored) { return AudioFormat.ENCODING_PCM_16BIT; }
    }

    private static int nativeFormatHexToBits(String hex) {
        if (hex == null) return 16;
        try {
            int v = (int) Long.parseLong(hex, 16);
            switch (v) {
                case 0x00000001: return 16;
                case 0x00000004:
                case 0x00000006: return 24;
                case 0x00000003:
                case 0x00000005: return 32;
                default: return 16;
            }
        } catch (Throwable ignored) { return 16; }
    }

    private static int javaEncodingToBits(int enc) {
        switch (enc) {
            case AudioFormat.ENCODING_PCM_16BIT: return 16;
            case 21: return 24;
            case 22:
            case AudioFormat.ENCODING_PCM_FLOAT: return 32;
            default: return 0;
        }
    }

    private static int nativeChMaskHexToJava(String hex) {
        if (hex == null) return AudioFormat.CHANNEL_OUT_STEREO;
        try {
            int v = (int) Long.parseLong(hex, 16);
            if (v == 0x1) return AudioFormat.CHANNEL_OUT_MONO;
            return AudioFormat.CHANNEL_OUT_STEREO;
        } catch (Throwable ignored) { return AudioFormat.CHANNEL_OUT_STEREO; }
    }

    // =========================================================================
    // ADAPTIVE TRUE BIT-PERFECT ENGINE (PER-SONG SAMPLE RATE & FORMAT MATCHER)
    // =========================================================================

    private static boolean isAutoBitPerfectEnabled() {
        return sConfig.optBoolean("autoBitPerfect", true);
    }

    private static void notifyBtBridgeEvent(boolean force) {
        String tier = sGameModeEngaged ? sActiveLlTier : "hq";
        String sig = tier + "|" + sDesiredBtMusicSr + "|" + sDesiredBtMusicBits;
        if (!force && sig.equals(sLastBtEventSig)) return;
        sLastBtEventSig = sig;
        synchronized (sBtEventLock) {
            sBtEventSeq++;
            sBtEventLock.notifyAll();
        }
    }

    private static void scheduleAdaptiveBitPerfectCheck(final boolean forceProbe) {
        scheduleAdaptiveBitPerfectCheck(forceProbe, false);
    }

    private static void scheduleAdaptiveBitPerfectCheck(final boolean forceProbe, final boolean immediate) {
        if (sMainHandler != null && !immediate) {
            if (sCoalescedCheckTask != null) sMainHandler.removeCallbacks(sCoalescedCheckTask);
            sCoalescedCheckTask = new Runnable() {
                @Override
                public void run() {
                    sCoalescedCheckTask = null;
                    sHttpPool.execute(new Runnable() {
                        @Override
                        public void run() {
                            if (forceProbe) probeAudioFlingerTelemetryIfNeeded(true);
                            evaluateAdaptiveBitPerfect();
                        }
                    });
                }
            };
            sMainHandler.postDelayed(sCoalescedCheckTask, 40L);
            return;
        }
        sHttpPool.execute(new Runnable() {
            @Override
            public void run() {
                if (forceProbe) {
                    if (!immediate) {
                        try { Thread.sleep(20); } catch (InterruptedException ignored) {}
                    }
                    probeAudioFlingerTelemetryIfNeeded(true);
                }
                evaluateAdaptiveBitPerfect();
            }
        });
    }

    private static boolean isDedicatedMusicPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        String low = pkg.toLowerCase(Locale.US);
        return low.contains("apple.android.music")
                || low.contains("youtube.music")
                || low.contains("tidal")
                || low.contains("qobuz")
                || low.contains("spotify")
                || low.contains("poweramp")
                || low.contains("hiby")
                || low.contains("uapp")
                || low.contains("usbaudioplayerpro")
                || low.contains("neutron")
                || low.contains("deezer")
                || low.contains("amazon.mp3")
                || low.contains("foobar2000")
                || low.contains("aimp")
                || low.contains("plexamp")
                || low.contains("symfonium")
                || low.contains("soundcloud");
    }

    private static boolean isVideoOrBrowserPkg(String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (isDedicatedMusicPkg(pkg)) return false;
        String low = pkg.toLowerCase(Locale.US);
        return low.contains("youtube")
                || low.contains("revanced")
                || low.contains("morphe")
                || low.contains("vanced")
                || low.contains("newpipe")
                || low.contains("libretube")
                || low.contains("piped")
                || low.contains("musically")
                || low.contains("trill")
                || low.contains("tiktok")
                || low.contains("instagram")
                || low.contains("facebook.katana")
                || low.contains("netflix")
                || low.contains("disney")
                || low.contains("primevideo")
                || low.contains("amazon.avod")
                || low.contains("bilibili")
                || low.contains("iqiyi")
                || low.contains("wetv")
                || low.contains("viu")
                || low.contains("hbo")
                || low.contains("twitch")
                || low.contains("kick")
                || low.contains("mxtech")
                || low.contains("vlc")
                || low.contains("mpv")
                || low.contains("kodi")
                || low.contains("plex")
                || low.contains("telegram")
                || low.contains("whatsapp")
                || low.contains("discord")
                || low.contains("chrome")
                || low.contains("firefox")
                || low.contains("mozilla")
                || low.contains("kiwi")
                || low.contains("brave")
                || low.contains("opera")
                || low.contains("vivaldi")
                || low.contains("edge")
                || low.contains("emmix")
                || low.contains("webview");
    }

    private static boolean checkBurstBeforeSwitch(int targetSr) {
        long now = System.currentTimeMillis();
        if (now < sRateSwitchHoldUntilMs) {
            return true;
        }
        if (targetSr <= 0 || targetSr == sLastBurstSampleRate) {
            return false;
        }
        sLastBurstSampleRate = targetSr;
        sRecentRateSwitchTimes[sRecentRateSwitchIdx % sRecentRateSwitchTimes.length] = now;
        sRecentRateSwitchIdx++;
        int recentCount = 0;
        for (long ts : sRecentRateSwitchTimes) {
            if (ts > 0L && (now - ts) <= 6000L) {
                recentCount++;
            }
        }
        if (recentCount >= 3) {
            sRateSwitchHoldUntilMs = now + 5000L;
            Log.w(TAG, "Adaptive rate circuit breaker engaged (" + recentCount
                    + " transitions in 6s -> holding steady for 5000ms)");
            if (sMainHandler != null) {
                if (sBurstResumeTask != null) sMainHandler.removeCallbacks(sBurstResumeTask);
                sBurstResumeTask = new Runnable() {
                    @Override public void run() {
                        sBurstResumeTask = null;
                        scheduleAdaptiveBitPerfectCheck(true);
                    }
                };
                sMainHandler.postDelayed(sBurstResumeTask, 5050L);
            }
            return true;
        }
        return false;
    }

    private static void scheduleDeferredUsbCheck(long delayMs) {
        if (sMainHandler == null) return;
        if (sUsbPendingTask != null) sMainHandler.removeCallbacks(sUsbPendingTask);
        sUsbPendingTask = new Runnable() {
            @Override public void run() {
                sUsbPendingTask = null;
                scheduleAdaptiveBitPerfectCheck(true);
            }
        };
        sMainHandler.postDelayed(sUsbPendingTask, Math.max(40L, delayMs));
    }

    private static void scheduleDeferredBtCheck(long delayMs) {
        if (sMainHandler == null) return;
        if (sBtPendingTask != null) sMainHandler.removeCallbacks(sBtPendingTask);
        sBtPendingTask = new Runnable() {
            @Override public void run() {
                sBtPendingTask = null;
                scheduleAdaptiveBitPerfectCheck(true);
            }
        };
        sMainHandler.postDelayed(sBtPendingTask, Math.max(40L, delayMs));
    }

    /**
     * Zero-delay fast-path executed inside AudioPlaybackCallback for dedicated lossless music apps
     * when a new USAGE_MEDIA track starts. Video/browser apps skip this fast-path so rapid
     * video swiping (e.g. YouTube) cannot hammer AudioFlinger/AVDTP.
     */
    private static void fastDispatchNewMediaTrack(PlayingAppInfo app) {
        try {
            if (app == null || app.sampleRate < 8000 || app.sampleRate > 384000) return;
            if (sGameModeEngaged) return;
            if (isVideoOrBrowserPkg(app.pkg) || !isDedicatedMusicPkg(app.pkg)) return;
            JSONObject defOut = sConfig.optJSONObject("defaultOutput");
            if (defOut != null && defOut.optInt("sampleRate", 0) > 0) return;

            int devType = app.routedDeviceType;
            if (devType <= 0) {
                AudioDeviceInfo prim = resolveActivePrimaryDevice();
                if (prim != null) devType = prim.getType();
            }
            if (devType != AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return;

            long now = System.currentTimeMillis();
            if (now < sRateSwitchHoldUntilMs) return;

            // Only use fast in-memory BT codec state (pushed by SystemUI BtLowLatencyBridge)
            JSONObject bt = sPushedBtCodecInfo;
            if (bt == null || !bt.has("codecType") || !bt.optBoolean("connected", true)) {
                bt = sCachedBtDumpCodec;
            }
            if (bt == null || !bt.has("codecType")) return;

            int ct = bt.optInt("codecType", -1);
            int curBtSr = bt.optInt("sampleRate", 0);
            int selMask = bt.optInt("selectableSampleRatesMask", 0);
            if (ct < 0) return;

            int targetSr = pickBestBtTargetSampleRate(ct, selMask, app.sampleRate);
            if (targetSr <= 0) return;
            int targetBits = (ct == CODEC_APTX || ct == CODEC_AAC || ct == CODEC_SBC || ct == CODEC_OPUS) ? 16 : 24;

            sActiveSourcePkg = app.pkg;
            sActiveSourceLabel = app.label;
            sActiveSourceSr = app.sampleRate;
            sActiveSourceBits = app.bitDepth > 0 ? app.bitDepth : 16;

            if (targetSr == curBtSr) {
                sPendingBtTrackSr = targetSr;
                sDesiredBtMusicSr = targetSr;
                sDesiredBtMusicBits = targetBits;
                return;
            }
            if ((now - sLastFastBtPushMs) < 1800L || (now - sLastBtMusicSwitchMs) < 1800L) {
                sPendingBtTrackSr = targetSr;
                sPendingBtTrackSinceMs = now;
                scheduleDeferredBtCheck(1850L - Math.min(now - sLastFastBtPushMs, now - sLastBtMusicSwitchMs));
                return;
            }
            if (checkBurstBeforeSwitch(targetSr)) {
                return;
            }

            sLastFastBtPushMs = now;
            sPendingBtTrackSr = targetSr;
            sPendingBtTrackSinceMs = now - 500L;
            sDesiredBtMusicSr = targetSr;
            sDesiredBtMusicBits = targetBits;

            notifyBtBridgeEvent(true);
            Log.i(TAG, "FastPath t=0ms BT Rate Push: " + app.label + " " + app.sampleRate
                    + "Hz -> " + targetSr + "Hz (cur=" + curBtSr + "Hz)");
        } catch (Throwable ignored) {}
    }

    private static PlayingAppInfo pickPrimaryMusicSource() {
        PlayingAppInfo best = null;
        int bestRank = -1;
        for (PlayingAppInfo app : sPlayingApps.values()) {
            if (app == null || app.uid <= 1000) continue;
            if ("com.muyu.audiorouter".equals(app.pkg)) continue;
            int rank = 1;
            if (app.usage == AudioAttributes.USAGE_MEDIA && !app.isGame) rank = 10;
            else if (!app.isGame) rank = 6;
            else rank = 2;
            if (app.sampleRate > 0) rank += 3;
            if (app.bitDepth > 16) rank += 1;
            // Prioritize dedicated Hi-Res / lossless music apps when multiple streams play
            String low = app.pkg.toLowerCase(Locale.US);
            if (low.contains("apple.android.music") || low.contains("youtube.music")
                    || low.contains("tidal") || low.contains("qobuz") || low.contains("spotify")
                    || low.contains("poweramp") || low.contains("hiby") || low.contains("uapp")
                    || low.contains("neutron") || low.contains("deezer") || low.contains("amazon.mp3")) {
                rank += 4;
            }
            if (rank > bestRank) {
                bestRank = rank;
                best = app;
            }
        }
        return best;
    }

    private static void evaluateAdaptiveBitPerfect() {
        synchronized (sAdaptiveBpLock) {
            try {
                if (!isAutoBitPerfectEnabled()) {
                    clearAdaptiveUsbBitPerfect();
                    sDesiredBtMusicSr = 0;
                    sDesiredBtMusicBits = 0;
                    sLastDaemonBtMusicSr = 0;
                    sActiveBpPathLabel = "";
                    return;
                }

                PlayingAppInfo src = pickPrimaryMusicSource();
                if (src == null) {
                    // Fallback: check if AudioFlinger has an active non-system track (e.g., native/NDK player)
                    TrackFlingerInfo bestTf = null;
                    for (TrackFlingerInfo tf : sFlingerTracksByUid.values()) {
                        if (tf.uid > 1000 && tf.sampleRate >= 8000) {
                            if (bestTf == null || tf.usage == AudioAttributes.USAGE_MEDIA) bestTf = tf;
                        }
                    }
                    if (bestTf == null) {
                        sActiveSourcePkg = "";
                        sActiveSourceLabel = "";
                        sActiveSourceSr = 0;
                        sActiveSourceBits = 0;
                        sDesiredBtMusicSr = 0;
                        sDesiredBtMusicBits = 0;
                        sLastTrackSig = "";
                        return;
                    }
                    PackageManager pm = sCtx != null ? sCtx.getPackageManager() : null;
                    String pkg = "";
                    String label = "Media";
                    if (pm != null) {
                        String[] pkgs = pm.getPackagesForUid(bestTf.uid);
                        if (pkgs != null && pkgs.length > 0) {
                            pkg = pkgs[0];
                            label = resolveAppLabel(pm, pkg);
                        }
                    }
                    src = new PlayingAppInfo(pkg, bestTf.uid, label);
                    src.sampleRate = bestTf.sampleRate;
                    src.audioEncoding = bestTf.encoding;
                    src.bitDepth = bestTf.bitDepth;
                    src.channelMask = bestTf.channelMask;
                    src.usage = bestTf.usage;
                    src.trackBitPerfect = bestTf.bitPerfect;
                }

                // Sync authoritative AudioFlinger format, but NEVER let Song 1's stale AudioFlinger
                // sampleRate overwrite Song 2's fresh AudioPlaybackConfiguration.getSampleRate()!
                TrackFlingerInfo tf = sFlingerTracksByUid.get(src.uid);
                if (tf == null) {
                    probeAudioFlingerTelemetryIfNeeded(true);
                    tf = sFlingerTracksByUid.get(src.uid);
                }
                if (tf != null) {
                    boolean flingerFresh = (sLastFlingerProbeFinishMs >= sLastNewMediaPiidMs);
                    if ((src.sampleRate <= 0 || flingerFresh) && tf.sampleRate >= 8000 && tf.sampleRate <= 384000) {
                        src.sampleRate = tf.sampleRate;
                    }
                    if (tf.encoding > 0) src.audioEncoding = tf.encoding;
                    if (tf.bitDepth > 0) src.bitDepth = tf.bitDepth;
                    if (tf.channelMask > 0) src.channelMask = tf.channelMask;
                    src.trackBitPerfect = tf.bitPerfect;
                }

                int trackSr = src.sampleRate;
                int trackEnc = src.audioEncoding > 0 ? src.audioEncoding : AudioFormat.ENCODING_PCM_16BIT;
                int trackBits = src.bitDepth > 0 ? src.bitDepth : Math.max(16, javaEncodingToBits(trackEnc));
                int trackCh = src.channelMask > 0 ? src.channelMask : AudioFormat.CHANNEL_OUT_STEREO;

                sActiveSourcePkg = src.pkg;
                sActiveSourceLabel = src.label;
                sActiveSourceSr = trackSr;
                sActiveSourceBits = trackBits;

                if (trackSr < 8000 || trackSr > 384000) return;

                // Resolve the ACTUAL output device carrying this music source!
                AudioDeviceInfo outDev = null;
                if (src.routedDeviceType > 0) {
                    outDev = findDevice(AudioManager.GET_DEVICES_OUTPUTS, src.routedDeviceType, src.routedDeviceAddr);
                }
                if (outDev == null) {
                    outDev = resolveActivePrimaryDevice();
                }
                if (outDev == null) return;

                int devType = outDev.getType();
                String fxSig = sActiveAudioEffectName != null ? sActiveAudioEffectName : "";
                String trackSig = src.uid + "|" + devType + "|" + outDev.getId() + "|" + trackSr + "|" + trackEnc + "|" + trackCh + "|" + fxSig;
                boolean trackChanged = !trackSig.equals(sLastTrackSig);
                sLastTrackSig = trackSig;

                if (devType == AudioDeviceInfo.TYPE_USB_DEVICE || devType == AudioDeviceInfo.TYPE_USB_HEADSET) {
                    sDesiredBtMusicSr = 0;
                    sDesiredBtMusicBits = 0;
                    sPendingBtTrackSr = 0;
                    applyAdaptiveUsbBitPerfect(outDev, src.uid, src.pkg, src.label, trackSr, trackEnc, trackBits, trackCh, trackChanged);
                } else if (devType == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                    clearAdaptiveUsbBitPerfect();
                    // Only adapt A2DP rate for sustained media playback (ignore notification/alarm chimes!)
                    if (src.usage == AudioAttributes.USAGE_MEDIA || src.usage == AudioAttributes.USAGE_UNKNOWN) {
                        applyAdaptiveBtMusicSampleRate(outDev, src.pkg, src.label, trackSr, trackBits);
                    }
                } else if (isLeAudioDeviceType(devType)) {
                    // LE Audio (LC3) is managed natively by LeAudioService + PAL offload; never send A2DP config!
                    clearAdaptiveUsbBitPerfect();
                    sDesiredBtMusicSr = 0;
                    sDesiredBtMusicBits = 0;
                    sPendingBtTrackSr = 0;
                    sActiveBpPathLabel = "LC3";
                } else if (devType == 25) {
                    // Wireless Display / Miracast Cast-OUT (TYPE_REMOTE_SUBMIX): native 48 kHz transport
                    clearAdaptiveUsbBitPerfect();
                    sDesiredBtMusicSr = 0;
                    sDesiredBtMusicBits = 0;
                    sPendingBtTrackSr = 0;
                    sActiveBpPathLabel = "Cast";
                } else {
                    sDesiredBtMusicSr = 0;
                    sDesiredBtMusicBits = 0;
                    sPendingBtTrackSr = 0;
                    sActiveBpPathLabel = "";
                }
            } catch (Throwable t) {
                Log.w(TAG, "evaluateAdaptiveBitPerfect warning", t);
            }
        }
    }

    private static void applyAdaptiveUsbBitPerfect(AudioDeviceInfo usbDev, int targetUid, String pkg, String appLabel,
                                                   int trackSr, int trackEnc, int trackBits, int trackCh,
                                                   boolean trackChanged) {
        if (sAudio == null || usbDev == null || targetUid <= 1000) return;
        try {
            int portId = usbDev.getId();
            if (trackChanged || portId != sLastUsbBpPortId || targetUid != sLastUsbBpUid
                    || trackSr != sLastUsbBpSr || trackEnc != sLastUsbBpEnc) {
                sUsbBpRetryCount = 0;
            }

            Object supportedObj = callMethod(sAudio, "getSupportedMixerAttributes",
                    new Class<?>[]{AudioDeviceInfo.class}, new Object[]{usbDev});
            if (!(supportedObj instanceof List) || ((List<?>) supportedObj).isEmpty()) {
                return;
            }
            List<?> supported = (List<?>) supportedObj;

            // Log full USB DAC supported mixer attributes once per plugged-in DAC for clear diagnostics
            if (portId != sLastLoggedUsbPortId) {
                sLastLoggedUsbPortId = portId;
                StringBuilder sb = new StringBuilder();
                int bpCnt = 0;
                for (Object cand : supported) {
                    Object fo = callNoArg(cand, "getFormat");
                    Integer bo = (Integer) callNoArg(cand, "getMixerBehavior");
                    if (fo instanceof AudioFormat) {
                        AudioFormat af = (AudioFormat) fo;
                        int b = bo != null ? bo : 0;
                        if (b == 1) bpCnt++;
                        if (sb.length() < 420) {
                            if (sb.length() > 0) sb.append(", ");
                            sb.append(af.getSampleRate()).append("/e").append(af.getEncoding())
                              .append("/c").append(af.getChannelCount())
                              .append(b == 1 ? "[BP]" : "[DEF]");
                        }
                    }
                }
                Log.i(TAG, "USB DAC connected: " + cleanShortDeviceName(usbDev) + " (port=" + portId
                        + ", totalAttrs=" + supported.size() + ", bpAttrs=" + bpCnt + "): " + sb);
            }

            // 3-Tier Adaptive True Bit-Perfect Matcher:
            //   Tier 1: MIXER_BEHAVIOR_BIT_PERFECT (1) with EXACT (trackSr, trackEnc, stereo/ch) -> True Bypass!
            //   Tier 2: MIXER_BEHAVIOR_DEFAULT (0) with EXACT trackSr + highest lossless PCM bit-depth -> 0% resampling!
            //   Tier 3: If trackSr > DAC max supported rate -> pick HIGHEST supported rate on DAC;
            //           else pick cleanest integer multiple or smallest supported rate >= trackSr!
            // Safety & Video/Audio Effects Compatibility:
            //   - Video/Browser apps (YouTube, ReVanced, browsers, etc.) NEVER enter exclusive Tier 1 BIT_PERFECT
            //     so rapid video switching cannot contend on exclusive pcm_open handles.
            //   - When Dolby Atmos / Audio Effects are ACTIVE, use Tier 2 (0% resampling + FX intact).
            boolean fxActive = (sActiveAudioEffectName != null && !sActiveAudioEffectName.isEmpty());
            boolean isVideoApp = isVideoOrBrowserPkg(pkg);
            boolean allowTier1 = !fxActive && !isVideoApp && !(sUsbBpRetryCount >= 1 && sLastUsbBpBeh == 1);
            int maxDacSr = 0;
            for (Object cand : supported) {
                Object fmtObj = callNoArg(cand, "getFormat");
                if (fmtObj instanceof AudioFormat) {
                    int sr = ((AudioFormat) fmtObj).getSampleRate();
                    if (sr > maxDacSr) maxDacSr = sr;
                }
            }
            sLastUsbMaxDacSr = maxDacSr;

            Object tier1 = null;
            Object tier2 = null;
            int tier2DepthRank = -1;
            Object tier3 = null;
            int tier3Score = Integer.MIN_VALUE;

            int wantChCount = (trackCh == AudioFormat.CHANNEL_OUT_MONO) ? 1 : 2;
            for (Object cand : supported) {
                Object fmtObj = callNoArg(cand, "getFormat");
                if (!(fmtObj instanceof AudioFormat)) continue;
                AudioFormat fmt = (AudioFormat) fmtObj;
                Integer behObj = (Integer) callNoArg(cand, "getMixerBehavior");
                int beh = behObj != null ? behObj : 0;
                int cSr = fmt.getSampleRate();
                int cEnc = fmt.getEncoding();
                int cCh = fmt.getChannelCount();
                if (cCh != wantChCount && cCh != 2) continue;

                // Tier 1: Exact BIT_PERFECT bypass (requires exact format + rate + channel match in APM!)
                if (allowTier1 && beh == 1 && cSr == trackSr && cEnc == trackEnc && cCh == wantChCount) {
                    tier1 = cand;
                    break;
                }
                // Tier 2: Exact native sample rate via mixer (zero resampling, lossless bit padding!)
                if (beh == 0 && cSr == trackSr) {
                    int dRank = (cEnc == 22 ? 4 : (cEnc == 21 ? 3 : (cEnc == AudioFormat.ENCODING_PCM_FLOAT ? 2 : 1)));
                    if (cEnc == trackEnc) dRank += 10;
                    if (cCh == wantChCount) dRank += 5;
                    if (dRank > tier2DepthRank) {
                        tier2DepthRank = dRank;
                        tier2 = cand;
                    }
                }
                // Tier 3: Track rate not supported natively ->
                //   if trackSr > maxDacSr: prefer HIGHEST rate supported by DAC (maxDacSr) + highest bit depth!
                //   else: prefer exact integer multiple / smallest supported rate >= trackSr!
                if (beh == 0 && cSr > 0) {
                    int sc = 0;
                    if (maxDacSr > 0 && trackSr > maxDacSr) {
                        sc = (cSr == maxDacSr) ? 1000 : (cSr / 1000);
                    } else {
                        if (cSr % trackSr == 0) sc += 200;
                        else if (trackSr % cSr == 0) sc += 120;
                        if (cSr >= trackSr) sc += 80 - (cSr - trackSr) / 2000;
                        else sc -= (trackSr - cSr) / 1000;
                    }
                    sc += (cEnc == 22 ? 8 : (cEnc == 21 ? 6 : 2));
                    if (sc > tier3Score) {
                        tier3Score = sc;
                        tier3 = cand;
                    }
                }
            }

            Object chosen = (tier1 != null) ? tier1 : (tier2 != null ? tier2 : tier3);
            if (chosen == null) return;

            AudioFormat chosenFmt = (AudioFormat) callNoArg(chosen, "getFormat");
            Integer chosenBehObj = (Integer) callNoArg(chosen, "getMixerBehavior");
            int chosenBeh = chosenBehObj != null ? chosenBehObj : 0;
            int chosenSr = chosenFmt.getSampleRate();
            int chosenEnc = chosenFmt.getEncoding();

            // Skip reconfiguring if the effective resolved mixer attribute is ALREADY active!
            if (portId == sLastUsbBpPortId && targetUid == sLastUsbBpUid
                    && chosenSr == sLastUsbBpChosenSr && chosenEnc == sLastUsbBpChosenEnc
                    && chosenBeh == sLastUsbBpBeh) {
                if (sCachedHalSampleRate == chosenSr || sUsbBpRetryCount >= 2) return;
                if (!trackChanged && (System.currentTimeMillis() - sLastUsbSwitchMs) < 2500L) return;
            }

            long now = System.currentTimeMillis();
            if (now < sRateSwitchHoldUntilMs) {
                scheduleDeferredUsbCheck((sRateSwitchHoldUntilMs - now) + 60L);
                return;
            }

            // Coalesced stability debounce prevents rapid YouTube/browser track changes from crashing AudioFlinger
            long usbDebounceMs = isVideoApp ? 1200L : (isDedicatedMusicPkg(pkg) ? 300L : 600L);
            if (portId != sPendingUsbPortId || targetUid != sPendingUsbTargetUid || chosenSr != sPendingUsbTargetSr) {
                sPendingUsbPortId = portId;
                sPendingUsbTargetUid = targetUid;
                sPendingUsbTargetSr = chosenSr;
                sPendingUsbCheckSinceMs = now;
                scheduleDeferredUsbCheck(usbDebounceMs + 30L);
                return;
            }
            if ((now - sPendingUsbCheckSinceMs) < usbDebounceMs) {
                scheduleDeferredUsbCheck((usbDebounceMs - (now - sPendingUsbCheckSinceMs)) + 30L);
                return;
            }

            // Cooldown between distinct USB DAC reopenOutput() cycles
            if ((now - sLastUsbSwitchMs) < 1500L) {
                scheduleDeferredUsbCheck((1550L - (now - sLastUsbSwitchMs)));
                return;
            }

            // Sliding-window burst protection (except initial first-ever application)
            if (sLastUsbBpChosenSr > 0 && chosenSr != sLastUsbBpChosenSr && checkBurstBeforeSwitch(chosenSr)) {
                return;
            }

            AudioAttributes mediaAttrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();

            // Clear any prior PreferredMixerAttributes first and allow AudioFlinger 80ms to finish closing cleanly
            if (sLastUsbBpPortId > 0 && sLastUsbBpUid > 0) {
                clearPreferredMixerAttributesDirect(mediaAttrs, sLastUsbBpPortId, sLastUsbBpUid);
                try { Thread.sleep(80); } catch (InterruptedException ignored) {}
            }

            int rc = setPreferredMixerAttributesDirect(mediaAttrs, portId, targetUid, chosen);
            if (rc != 0) {
                // Fallback to AudioManager API if native UID path rejected
                Object ok = callMethod(sAudio, "setPreferredMixerAttributes",
                        new Class<?>[]{AudioAttributes.class, AudioDeviceInfo.class, chosen.getClass()},
                        new Object[]{mediaAttrs, usbDev, chosen});
                rc = Boolean.TRUE.equals(ok) ? 0 : rc;
            }

            if (rc == 0) {
                sLastUsbBpPortId = portId;
                sLastUsbBpUid = targetUid;
                sLastUsbBpSr = trackSr;
                sLastUsbBpEnc = trackEnc;
                sLastUsbBpBeh = chosenBeh;
                sLastUsbBpChosenSr = chosenSr;
                sLastUsbBpChosenEnc = chosenEnc;
                sUsbBpRetryCount++;
                sLastUsbSwitchMs = System.currentTimeMillis();
                sActiveBpPathLabel = (chosenBeh == 1)
                        ? ("USB Bit-Perfect Bypass (" + formatKhz(chosenSr) + " / " + javaEncodingToBits(chosenEnc) + "-bit)")
                        : ("USB 1:1 Native Rate (" + formatKhz(chosenSr) + " / " + javaEncodingToBits(chosenEnc) + "-bit)");
                Log.i(TAG, "Adaptive USB Bit-Perfect APPLIED: " + appLabel + " (uid=" + targetUid + ") "
                        + trackSr + "Hz/" + trackBits + "b -> DAC " + chosenSr + "Hz/"
                        + javaEncodingToBits(chosenEnc) + "b beh="
                        + (chosenBeh == 1 ? "BIT_PERFECT" : "NATIVE_MIXER") + " rc=0");
                // Re-probe AudioFlinger after reopenOutput() completes
                if (sMainHandler != null) {
                    sMainHandler.postDelayed(new Runnable() {
                        @Override public void run() {
                            sHttpPool.execute(new Runnable() {
                                @Override public void run() { probeAudioFlingerTelemetryIfNeeded(true); }
                            });
                        }
                    }, 500L);
                }
            } else {
                Log.w(TAG, "Adaptive USB Bit-Perfect setPreferredMixerAttributes rc=" + rc
                        + " for uid=" + targetUid + " port=" + portId);
            }
        } catch (Throwable t) {
            Log.w(TAG, "applyAdaptiveUsbBitPerfect error", t);
        }
    }

    private static void clearAdaptiveUsbBitPerfect() {
        if (sLastUsbBpPortId > 0 && sLastUsbBpUid > 0) {
            try {
                AudioAttributes mediaAttrs = new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build();
                clearPreferredMixerAttributesDirect(mediaAttrs, sLastUsbBpPortId, sLastUsbBpUid);
            } catch (Throwable ignored) {}
            sLastUsbBpPortId = -1;
            sLastUsbBpUid = -1;
            sLastUsbBpSr = 0;
            sLastUsbBpEnc = 0;
            sLastUsbBpBeh = -1;
            sLastUsbBpChosenSr = 0;
            sLastUsbBpChosenEnc = 0;
        }
    }

    private static int setPreferredMixerAttributesDirect(AudioAttributes attrs, int portId, int uid, Object mixerAttrs) {
        try {
            Class<?> asCls = Class.forName("android.media.AudioSystem");
            Class<?> maCls = Class.forName("android.media.AudioMixerAttributes");
            Method m = asCls.getDeclaredMethod("setPreferredMixerAttributes",
                    AudioAttributes.class, int.class, int.class, maCls);
            m.setAccessible(true);
            Object r = m.invoke(null, attrs, portId, uid, mixerAttrs);
            return (r instanceof Integer) ? (Integer) r : -1;
        } catch (Throwable t) {
            Log.w(TAG, "AudioSystem.setPreferredMixerAttributes reflection failed: " + t.getMessage());
            return -1;
        }
    }

    private static void clearPreferredMixerAttributesDirect(AudioAttributes attrs, int portId, int uid) {
        try {
            Class<?> asCls = Class.forName("android.media.AudioSystem");
            Method m = asCls.getDeclaredMethod("clearPreferredMixerAttributes",
                    AudioAttributes.class, int.class, int.class);
            m.setAccessible(true);
            m.invoke(null, attrs, portId, uid);
        } catch (Throwable ignored) {}
    }

    private static void applyAdaptiveBtMusicSampleRate(AudioDeviceInfo btDev, String pkg, String appLabel, int trackSr, int trackBits) {
        // Never fight active Game Low-Latency Mode (Game ULL 48kHz/24-bit has priority!)
        if (sGameModeEngaged) {
            sDesiredBtMusicSr = 0;
            sDesiredBtMusicBits = 0;
            return;
        }
        // Respect manual fixed sample rate override if user explicitly locked one in Output Format
        JSONObject defOut = sConfig.optJSONObject("defaultOutput");
        if (defOut != null && defOut.optInt("sampleRate", 0) > 0) {
            sDesiredBtMusicSr = 0;
            sDesiredBtMusicBits = 0;
            return;
        }

        JSONObject btInfo = getLiveBluetoothCodecInfoJson();
        int ct = btInfo.optInt("codecType", -1);
        int curBtSr = btInfo.optInt("sampleRate", 0);
        int selectableMask = btInfo.optInt("selectableSampleRatesMask", 0);
        if (ct < 0) return;

        int targetSr = pickBestBtTargetSampleRate(ct, selectableMask, trackSr);
        if (targetSr <= 0) {
            sDesiredBtMusicSr = 0;
            sDesiredBtMusicBits = 0;
            sPendingBtTrackSr = 0;
            return;
        }

        int targetBits = (ct == CODEC_APTX || ct == CODEC_AAC || ct == CODEC_SBC || ct == CODEC_OPUS) ? 16 : 24;

        // Already matching live A2DP sample rate? Hold steady with ZERO interruption!
        if (targetSr == curBtSr) {
            sPendingBtTrackSr = targetSr;
            sDesiredBtMusicSr = targetSr;
            sDesiredBtMusicBits = targetBits;
            sLastDaemonBtMusicSr = targetSr;
            if (sMainHandler != null && sBtPendingTask != null) {
                sMainHandler.removeCallbacks(sBtPendingTask);
                sBtPendingTask = null;
            }
            return;
        }

        long now = System.currentTimeMillis();
        if (now < sRateSwitchHoldUntilMs) {
            scheduleDeferredBtCheck((sRateSwitchHoldUntilMs - now) + 60L);
            return;
        }

        // Single coalesced stability debounce: shields AVDTP from rapid YouTube/browser video zapping
        long debounceMs = isVideoOrBrowserPkg(pkg) ? 1400L : (isDedicatedMusicPkg(pkg) ? 350L : 700L);
        if (targetSr != sPendingBtTrackSr) {
            sPendingBtTrackSr = targetSr;
            sPendingBtTrackSinceMs = now;
            scheduleDeferredBtCheck(debounceMs + 30L);
            return;
        }
        if ((now - sPendingBtTrackSinceMs) < debounceMs) {
            scheduleDeferredBtCheck((debounceMs - (now - sPendingBtTrackSinceMs)) + 30L);
            return;
        }
        if ((now - sLastBtMusicSwitchMs) < 1800L) {
            scheduleDeferredBtCheck(1850L - (now - sLastBtMusicSwitchMs));
            return;
        }
        if (checkBurstBeforeSwitch(targetSr)) {
            return;
        }

        boolean changedDesired = (sDesiredBtMusicSr != targetSr || sDesiredBtMusicBits != targetBits);
        sDesiredBtMusicSr = targetSr;
        sDesiredBtMusicBits = targetBits;
        sLastBtMusicSwitchMs = now;
        // Wake SystemUI BtLowLatencyBridge in < 1 ms via /bt/events long-poll push (works even with screen OFF!)
        notifyBtBridgeEvent(changedDesired || (targetSr != curBtSr));

        // SINGLE EXECUTOR RULE: When SystemUI BtLowLatencyBridge is connected via /bt/events or /mixer,
        // let BtLowLatencyBridge execute the SINGLE smooth micro-faded AVDTP switch so we NEVER
        // trigger a double AVDTP reconfigure! Only fall back to daemon proxy if SystemUI bridge is absent.
        boolean sidebarBridgeActive = (now - sLastBtEventBridgeMs) < 35000L || (now - sLastSidebarPollMs) < 15000L;
        if (!sidebarBridgeActive && sA2dpProxy != null
                && (targetSr != sLastDaemonBtMusicSr || (now - sLastBtMusicSwitchMs) > 3500L)) {
            sLastDaemonBtMusicSr = targetSr;
            final int fCodecChoice;
            if (ct == CODEC_APTX_ADAPTIVE) {
                if (targetSr == 44100) fCodecChoice = 100;
                else if (targetSr == 96000) fCodecChoice = 101;
                else fCodecChoice = CODEC_APTX_ADAPTIVE;
            } else {
                fCodecChoice = ct;
            }
            final String fAddr = btDev != null ? btDev.getAddress() : "";
            final int fTargetSr = targetSr;
            final int fTargetBits = targetBits;
            sHttpPool.execute(new Runnable() {
                @Override public void run() {
                    try {
                        applyBtSmoothFade(true, 55);
                        Thread.sleep(60);
                        applyBluetoothCodecConfig(fAddr, fCodecChoice, fTargetSr, fTargetBits, 2);
                        Thread.sleep(160);
                        sLastBtDumpProbeMs = 0L;
                        applyBtSmoothFade(false, 130);
                    } catch (Throwable ignored) {
                        applyBtSmoothFade(false, 120);
                    }
                }
            });
            Log.i(TAG, "Adaptive BT Instant Rate (daemon fallback): " + appLabel + " (" + trackSr + "Hz/" + trackBits
                    + "b) -> " + codecTypeName(ct) + " " + targetSr + "Hz/" + targetBits + "b");
        }
    }

    private static int defaultBtCodecSrMask(int codecType) {
        switch (codecType) {
            case CODEC_APTX_ADAPTIVE: return 1 | 2 | 8;           // 44.1 | 48 | 96 kHz
            case CODEC_LDAC:          return 1 | 2 | 4 | 8;       // 44.1 | 48 | 88.2 | 96 kHz
            case CODEC_LHDCV5:        return 1 | 2 | 8 | 32;      // 44.1 | 48 | 96 | 192 kHz
            case CODEC_APTX_HD:
            case CODEC_APTX:          return 1 | 2;               // 44.1 | 48 kHz
            case CODEC_AAC:
            case CODEC_SBC:           return 1;                   // 44.1 kHz
            case CODEC_OPUS:          return 2;                   // 48 kHz
            default:                  return 0;
        }
    }

    private static int pickBestBtTargetSampleRate(int codecType, int selectableMask, int trackSr) {
        int mask = (selectableMask > 0) ? selectableMask : defaultBtCodecSrMask(codecType);
        if (mask <= 0) return 0;
        int[] allRates = new int[]{44100, 48000, 88200, 96000, 176400, 192000};
        int[] allBits  = new int[]{1, 2, 4, 8, 16, 32};
        List<Integer> sup = new ArrayList<>();
        for (int i = 0; i < allRates.length; i++) {
            if ((mask & allBits[i]) != 0) sup.add(allRates[i]);
        }
        if (sup.isEmpty()) return 0;
        // 1. Exact 1:1 match supported by this device & codec!
        if (sup.contains(trackSr)) return trackSr;
        int maxSup = sup.get(sup.size() - 1);
        // 2. Track sample rate is higher than this device/codec supports -> use HIGHEST supported!
        if (trackSr > maxSup) return maxSup;
        // 3. Otherwise prefer exact integer multiple >= trackSr, else smallest supported >= trackSr
        for (int r : sup) {
            if (r >= trackSr && (r % trackSr == 0)) return r;
        }
        for (int r : sup) {
            if (r >= trackSr) return r;
        }
        return maxSup;
    }

    private static void syncPlayingOnlyTelemetryNotification(boolean playing) {
        if (!sConfig.optBoolean("statusBarRateNotif", true)) {
            sTelemetrySvcRunning = false;
            return;
        }
        if (playing) {
            long now = System.currentTimeMillis();
            if (!sTelemetrySvcRunning || (now - sLastTelemetryLaunchMs) > 15000L) {
                sTelemetrySvcRunning = true;
                sLastTelemetryLaunchMs = now;
                sHttpPool.execute(new Runnable() {
                    @Override public void run() {
                        try {
                            JSONObject tel = buildAudioTelemetryJson();
                            if (!tel.optBoolean("isPlaying", false)) return;
                            Process p = new ProcessBuilder(
                                    "am", "start-foreground-service",
                                    "-n", "com.muyu.audiorouter/.AudioTelemetryService",
                                    "--ei", "sr", String.valueOf(tel.optInt("sampleRateHz", 48000)),
                                    "--ei", "trackSr", String.valueOf(tel.optInt("trackSampleRateHz", 0)),
                                    "--ei", "bits", String.valueOf(tel.optInt("bitDepth", 24)),
                                    "--es", "srcLabel", tel.optString("sourceAppLabel", ""),
                                    "--es", "dev", tel.optString("activeDeviceName", "Output"),
                                    "--es", "codec", tel.optString("codecName", "PCM"),
                                    "--es", "pipeline", tel.optString("pipelineMode", "Mixer"),
                                    "--ez", "bpAct", String.valueOf(tel.optBoolean("bitPerfectActive", false)),
                                    "--es", "bpStatus", tel.optString("bitPerfectStatus", "OFF"),
                                    "--es", "activeEffect", tel.optString("activeEffect", ""),
                                    "--ei", "latMs", String.valueOf(tel.optInt("latencyMs", 0)),
                                    "--ez", "gameMode", String.valueOf(tel.optBoolean("gameModeEngaged", false))
                            ).redirectErrorStream(true).start();
                            p.waitFor();
                        } catch (Throwable ignored) {}
                    }
                });
            }
        } else {
            sTelemetrySvcRunning = false;
        }
    }

    private static String formatKhz(int sr) {
        if (sr <= 0) return "? kHz";
        return (sr % 1000 == 0) ? (sr / 1000) + " kHz"
                : String.format(Locale.US, "%.1f kHz", sr / 1000.0);
    }

    private static String describePipelineMode(String threadHeader, String flagsLine, boolean bp) {
        if (bp) return "Bit-Perfect (Bypass Mixer)";
        if (threadHeader.contains("OFFLOAD") || flagsLine.contains("COMPRESS_OFFLOAD")) return "HW Offload";
        if (threadHeader.contains("DIRECT") || flagsLine.contains("FLAG_DIRECT")) return "Direct PCM";
        if (flagsLine.contains("FLAG_FAST") || flagsLine.contains("FLAG_PRIMARY")) return "FastMixer (Low-Latency)";
        if (flagsLine.contains("DEEP_BUFFER")) return "Deep Buffer Mixer";
        return "AudioFlinger Mixer";
    }

    private static JSONObject buildAudioTelemetryJson() {
        JSONObject t = new JSONObject();
        try {
            boolean isPlaying = !sPlayingApps.isEmpty() || !sFlingerTracksByUid.isEmpty();
            long staleMs = isPlaying ? 1600L : 3500L;
            if ((System.currentTimeMillis() - sLastTelemetryProbeMs) >= staleMs) {
                sHttpPool.execute(new Runnable() {
                    @Override public void run() { probeAudioFlingerTelemetryIfNeeded(false); }
                });
            }

            AudioDeviceInfo primaryDev = resolveActivePrimaryDevice();
            String devName = primaryDev != null ? cleanShortDeviceName(primaryDev) : "Built-in Speaker";
            int devType = primaryDev != null ? primaryDev.getType() : AudioDeviceInfo.TYPE_BUILTIN_SPEAKER;

            // Determine best live sample rate & bit depth
            int liveSr = 0;
            int liveBits = sCachedHalBitDepth > 0 ? sCachedHalBitDepth : 24;
            String codecName = "PCM";

            // 1. If primary playback is Bluetooth A2DP or LE Audio (LC3), read exact active BT codec!
            JSONObject btInfo = getLiveBluetoothCodecInfoJson();
            boolean isBt = (devType == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP);
            boolean isBle = isLeAudioDeviceType(devType);
            boolean isUsb = (devType == AudioDeviceInfo.TYPE_USB_DEVICE || devType == AudioDeviceInfo.TYPE_USB_HEADSET);
            boolean isCast = (devType == 25); // AudioDeviceInfo.TYPE_REMOTE_SUBMIX (Miracast / Wireless Display)
            if (isBt && btInfo.has("codecName")) {
                codecName = btInfo.optString("codecName", "Bluetooth");
                int btSr = btInfo.optInt("sampleRate", 0);
                int btBits = btInfo.optInt("bitDepth", 0);
                if (btSr > 0) liveSr = btSr;
                if (btBits > 0) liveBits = btBits;
            } else if (isBle) {
                codecName = "LC3 (LE Audio)";
                if (sCachedHalSampleRate > 0) liveSr = sCachedHalSampleRate;
                else liveSr = 48000;
                if (liveBits <= 0) liveBits = 24;
            } else if (isCast) {
                codecName = "Miracast 48k";
                liveSr = sCachedHalSampleRate > 0 ? sCachedHalSampleRate : 48000;
                if (liveBits <= 0) liveBits = 16;
            }

            // 2. Source music app & exact track sample rate / bit depth
            PlayingAppInfo srcApp = pickPrimaryMusicSource();
            int trackSr = srcApp != null && srcApp.sampleRate > 0 ? srcApp.sampleRate
                    : (sActiveSourceSr > 0 ? sActiveSourceSr : sCachedTrackSampleRate);
            int trackBits = srcApp != null && srcApp.bitDepth > 0 ? srcApp.bitDepth
                    : (sActiveSourceBits > 0 ? sActiveSourceBits : (sCachedTrackBitDepth > 0 ? sCachedTrackBitDepth : 16));
            String srcLabel = srcApp != null ? srcApp.label : sActiveSourceLabel;
            String srcPkg = srcApp != null ? srcApp.pkg : sActiveSourcePkg;

            if (liveSr <= 0) {
                liveSr = sCachedHalSampleRate > 0 ? sCachedHalSampleRate : (trackSr > 0 ? trackSr : 48000);
            }
            if (!isBt && !isBle && !isCast) {
                codecName = "PCM " + liveBits + "-bit";
            }

            // 3. Honest Adaptive Bit-Perfect status (USB Bypass / USB 1:1 / BT Lossless / BT 1:1 / LC3 / Speaker / Direct)
            boolean autoBp = isAutoBitPerfectEnabled();
            boolean bpSupported = primaryDev != null && supportsBitPerfectMixer(primaryDev);
            boolean bpRequested = autoBp || (sConfig.optJSONObject("defaultOutput") != null
                    && sConfig.optJSONObject("defaultOutput").optInt("mixerBehavior", 0) == 1);
            boolean exactRateMatch = (trackSr > 0 && liveSr > 0 && trackSr == liveSr);
            boolean usbTrueBypass = isPlaying && isUsb && (sCachedBitPerfectActive
                    || (srcApp != null && srcApp.trackBitPerfect));
            boolean usbNativeZeroResample = isPlaying && isUsb && exactRateMatch && sCachedHalSampleRate == trackSr;
            boolean usbMaxCapMatch = isPlaying && isUsb && autoBp && sLastUsbMaxDacSr > 0
                    && trackSr > sLastUsbMaxDacSr && liveSr == sLastUsbMaxDacSr;
            boolean directExact = isPlaying && sCachedDirectOrOffload && (trackSr <= 0 || trackSr == liveSr);
            boolean btLosslessExact = isPlaying && isBt && !sGameModeEngaged
                    && "aptX Lossless".equals(codecName) && exactRateMatch;
            boolean btNativeExact = isPlaying && isBt && !sGameModeEngaged && autoBp && exactRateMatch;
            int btMaxSr = (isBt && btInfo.has("codecType"))
                    ? pickBestBtTargetSampleRate(btInfo.optInt("codecType", -1),
                            btInfo.optInt("selectableSampleRatesMask", 0), 384000)
                    : 0;
            boolean btMaxCapMatch = isPlaying && isBt && !sGameModeEngaged && autoBp
                    && btMaxSr > 0 && trackSr > btMaxSr && liveSr == btMaxSr;
            boolean bleNativeExact = isPlaying && isBle && autoBp && exactRateMatch;
            boolean bleMaxCapMatch = isPlaying && isBle && autoBp && trackSr > liveSr && liveSr >= 48000;
            boolean castNativeExact = isPlaying && isCast && autoBp && exactRateMatch;
            boolean castMaxCapMatch = isPlaying && isCast && autoBp && trackSr > 48000 && liveSr == 48000;
            boolean spkNativeExact = isPlaying && !isUsb && !isBt && !isBle && !isCast && autoBp && exactRateMatch;
            boolean spkMaxCapMatch = isPlaying && !isUsb && !isBt && !isBle && !isCast && autoBp
                    && trackSr > 48000 && liveSr == 48000;

            boolean bpActive = usbTrueBypass || directExact || (autoBp && (usbNativeZeroResample || usbMaxCapMatch))
                    || btLosslessExact || btNativeExact || btMaxCapMatch
                    || bleNativeExact || bleMaxCapMatch
                    || castNativeExact || castMaxCapMatch
                    || spkNativeExact || spkMaxCapMatch;

            String activeFx = sActiveAudioEffectName != null ? sActiveAudioEffectName : "";
            boolean hasFx = !activeFx.isEmpty();
            String fxShort = "Dolby Atmos".equals(activeFx) ? "Dolby" : (hasFx ? "FX" : "");
            String fxSuffix = hasFx ? (" + " + activeFx) : "";

            String bpMode;
            String bpStatus;
            String bpReason;
            if (!isPlaying) {
                bpMode = "IDLE";
                bpStatus = autoBp ? (hasFx ? "READY · " + fxShort : "READY") : "OFF";
                if (!autoBp) {
                    bpReason = "Auto Bit-Perfect OFF • Standard " + formatKhz(liveSr) + " / " + liveBits + "-bit" + fxSuffix;
                } else if (isUsb) {
                    bpReason = hasFx
                            ? ("Ready • USB 1:1 Native Rate + " + activeFx + " (up to 384 kHz)")
                            : (bpSupported
                                ? "Ready • USB Bit-Perfect Bypass (up to 384 kHz)"
                                : "Ready • USB Auto Native Sample-Rate");
                } else if (isBt) {
                    bpReason = "Ready • Adaptive BT (" + codecName + ")" + fxSuffix + " — smooth per-song sync";
                } else if (isBle) {
                    bpReason = "Ready • LE Audio (LC3 " + formatKhz(liveSr) + ")" + fxSuffix;
                } else if (isCast) {
                    bpReason = "Ready • Wireless Display Miracast (48 kHz)" + fxSuffix;
                } else {
                    bpReason = "Ready • Adaptive Auto BP (Speaker max 48 kHz / 24-bit)" + fxSuffix;
                }
            } else if (usbTrueBypass) {
                bpMode = "BIT_PERFECT";
                bpStatus = "BIT-PERFECT";
                bpReason = "True Bit-Perfect USB Bypass • " + (srcLabel.isEmpty() ? "Audio" : srcLabel)
                        + " " + formatKhz(trackSr) + "/" + trackBits + "b → DAC " + formatKhz(liveSr) + "/" + liveBits + "b";
            } else if (directExact) {
                bpMode = "DIRECT";
                bpStatus = hasFx ? ("DIRECT · " + fxShort) : "DIRECT 1:1";
                bpReason = "Direct / HW Offload 1:1" + fxSuffix + " • " + formatKhz(liveSr) + " / " + liveBits + "-bit";
            } else if (autoBp && usbNativeZeroResample) {
                bpMode = "NATIVE_USB";
                bpStatus = hasFx ? ("1:1 · " + fxShort) : "1:1 NATIVE";
                bpReason = "Zero-Resample USB Native Rate" + fxSuffix + " • " + (srcLabel.isEmpty() ? "Audio" : srcLabel)
                        + " " + formatKhz(trackSr) + "/" + trackBits + "b → DAC " + formatKhz(liveSr) + "/" + liveBits + "b";
            } else if (usbMaxCapMatch) {
                boolean isHalCap = (sLastUsbMaxDacSr == 192000);
                bpMode = "MAX_USB";
                bpStatus = hasFx ? ("MAX · " + fxShort) : (isHalCap ? "MAX HAL" : "MAX DAC");
                bpReason = "USB Hardware Max Rate" + fxSuffix + " • " + (srcLabel.isEmpty() ? "Audio" : srcLabel)
                        + " " + formatKhz(trackSr) + "/" + trackBits + "b → DAC "
                        + (sLastUsbBpChosenSr > 0 ? formatKhz(sLastUsbBpChosenSr) : formatKhz(liveSr))
                        + "/" + liveBits + "b";
            } else if (btLosslessExact) {
                bpMode = "LOSSLESS_BT";
                bpStatus = hasFx ? ("LOSSLESS · " + fxShort) : "LOSSLESS";
                bpReason = "Adaptive BT aptX Lossless 1:1" + fxSuffix + " • " + (srcLabel.isEmpty() ? "Audio" : srcLabel)
                        + " " + formatKhz(trackSr) + " → " + codecName + " " + formatKhz(liveSr) + "/" + liveBits + "b";
            } else if (btNativeExact) {
                bpMode = "NATIVE_BT";
                bpStatus = hasFx ? ("1:1 · " + fxShort) : "1:1 BT";
                bpReason = "Adaptive BT Native Rate" + fxSuffix + " • " + (srcLabel.isEmpty() ? "Audio" : srcLabel)
                        + " " + formatKhz(trackSr) + " → " + codecName + " " + formatKhz(liveSr) + "/" + liveBits + "b";
            } else if (btMaxCapMatch) {
                bpMode = "MAX_BT";
                bpStatus = hasFx ? ("MAX · " + fxShort) : "MAX CODEC";
                bpReason = "Highest BT Codec Rate" + fxSuffix + " • " + (srcLabel.isEmpty() ? "Audio" : srcLabel)
                        + " " + formatKhz(trackSr) + " → " + codecName + " max " + formatKhz(liveSr) + "/" + liveBits + "b";
            } else if (bleNativeExact) {
                bpMode = "NATIVE_BLE";
                bpStatus = hasFx ? ("LC3 · " + fxShort) : "1:1 LC3";
                bpReason = "LE Audio LC3 Native 1:1" + fxSuffix + " • " + (srcLabel.isEmpty() ? "Audio" : srcLabel)
                        + " " + formatKhz(trackSr) + " → LC3 " + formatKhz(liveSr) + "/" + liveBits + "b";
            } else if (bleMaxCapMatch) {
                bpMode = "MAX_BLE";
                bpStatus = hasFx ? ("LC3 · " + fxShort) : "MAX LC3";
                bpReason = "LE Audio LC3 Max Rate" + fxSuffix + " • " + (srcLabel.isEmpty() ? "Audio" : srcLabel)
                        + " " + formatKhz(trackSr) + " → LC3 " + formatKhz(liveSr) + "/" + liveBits + "b";
            } else if (castNativeExact) {
                bpMode = "NATIVE_CAST";
                bpStatus = hasFx ? ("CAST · " + fxShort) : "CAST 1:1";
                bpReason = "Wireless Display Miracast 1:1" + fxSuffix + " • " + (srcLabel.isEmpty() ? "Audio" : srcLabel)
                        + " " + formatKhz(trackSr) + " → Cast " + formatKhz(liveSr) + "/" + liveBits + "b";
            } else if (castMaxCapMatch) {
                bpMode = "MAX_CAST";
                bpStatus = hasFx ? ("CAST · " + fxShort) : "CAST 48k";
                bpReason = "Wireless Display Miracast Max Rate" + fxSuffix + " • " + (srcLabel.isEmpty() ? "Audio" : srcLabel)
                        + " " + formatKhz(trackSr) + " → Cast " + formatKhz(liveSr) + "/" + liveBits + "b";
            } else if (spkNativeExact) {
                bpMode = "NATIVE_SPK";
                bpStatus = hasFx ? ("1:1 · " + fxShort) : "1:1 NATIVE";
                bpReason = "Zero-Resample Speaker 1:1" + fxSuffix + " • " + (srcLabel.isEmpty() ? "Audio" : srcLabel)
                        + " " + formatKhz(trackSr) + " → " + formatKhz(liveSr) + "/" + liveBits + "b";
            } else if (spkMaxCapMatch) {
                bpMode = "MAX_SPK";
                bpStatus = hasFx ? ("MAX · " + fxShort) : "MAX HW";
                bpReason = "Speaker Hardware Max Rate" + fxSuffix + " • " + (srcLabel.isEmpty() ? "Audio" : srcLabel)
                        + " " + formatKhz(trackSr) + " → max " + formatKhz(liveSr) + "/" + liveBits + "b";
            } else if (!bpRequested) {
                bpMode = "MIXER";
                bpStatus = "OFF";
                bpReason = (isBt || isBle)
                        ? ("Auto Bit-Perfect OFF • " + codecName + " (" + formatKhz(liveSr) + " / " + liveBits + "-bit)")
                        : ("Auto Bit-Perfect OFF • Standard " + formatKhz(liveSr) + " / " + liveBits + "-bit Mixer");
            } else if (isUsb) {
                bpMode = "MIXER";
                bpStatus = "ADAPTING";
                bpReason = (trackSr > 0 ? (formatKhz(trackSr) + " → " + formatKhz(liveSr) + " • ") : "")
                        + (bpSupported ? "Switching USB DAC rate..." : "USB DAC fixed mixer rate");
            } else if (isBt) {
                bpMode = sGameModeEngaged ? "GAME_LL" : "MIXER";
                bpStatus = sGameModeEngaged ? "GAME ULL" : "ADAPTING";
                bpReason = sGameModeEngaged
                        ? ("Game Low-Latency Active • " + codecName + " 48 kHz / 24-bit (~45ms)")
                        : ("Adapting " + codecName + " (" + formatKhz(trackSr) + " → " + formatKhz(liveSr) + ")");
            } else if (isBle) {
                bpMode = "MIXER";
                bpStatus = "LC3 DSP";
                bpReason = "LE Audio LC3 " + formatKhz(liveSr)
                        + (trackSr > 0 ? (" • Source: " + (srcLabel.isEmpty() ? "" : srcLabel + " ") + formatKhz(trackSr) + "/" + trackBits + "b") : "");
            } else if (isCast) {
                bpMode = "MIXER";
                bpStatus = "CAST 48k";
                bpReason = "Wireless Display Miracast 48 kHz"
                        + (trackSr > 0 ? (" • Source: " + (srcLabel.isEmpty() ? "" : srcLabel + " ") + formatKhz(trackSr) + "/" + trackBits + "b") : "");
            } else {
                bpMode = "MIXER";
                bpStatus = "48k DSP";
                bpReason = "Speaker fixed 48 kHz / 24-bit amp"
                        + (trackSr > 0 ? (" • Source: " + (srcLabel.isEmpty() ? "" : srcLabel + " ") + formatKhz(trackSr) + "/" + trackBits + "b") : "");
            }

            String pipeline = isPlaying ? sCachedPipelineMode : "Idle";
            if (isPlaying && isBt && btInfo.has("codecName")) {
                pipeline = codecName + " • " + pipeline;
            } else if (isPlaying && isBle) {
                pipeline = "LC3 HW Offload • " + pipeline;
            } else if (isPlaying && isCast) {
                pipeline = "Wireless Display (Miracast) • " + pipeline;
            } else if (isPlaying && usbTrueBypass) {
                pipeline = "USB Bit-Perfect Bypass";
            } else if (isPlaying && autoBp && usbNativeZeroResample) {
                pipeline = "USB 1:1 Native Rate";
            }

            t.put("isPlaying", isPlaying);
            t.put("sampleRateHz", liveSr);
            t.put("trackSampleRateHz", trackSr);
            t.put("trackBitDepth", trackBits);
            t.put("sourceAppPkg", srcPkg != null ? srcPkg : "");
            t.put("sourceAppLabel", srcLabel != null ? srcLabel : "");
            t.put("bitDepth", liveBits);
            t.put("codecName", codecName);
            t.put("pipelineMode", pipeline);
            t.put("activeDeviceName", devName);
            t.put("activeDeviceType", devType);
            t.put("autoBitPerfect", autoBp);
            t.put("bitPerfectSupported", bpSupported);
            t.put("bitPerfectRequested", bpRequested);
            t.put("bitPerfectActive", bpActive);
            t.put("bitPerfectMode", bpMode);
            t.put("bitPerfectStatus", bpStatus);
            t.put("bitPerfectReason", bpReason);
            int outLatMs = sCachedLatencyMs;
            if (sGameModeEngaged && isBt) {
                outLatMs = "ull".equals(sActiveLlTier) ? 45 : 80;
            } else if (isBt && btInfo.optInt("sinkDelayMs", 0) > 0) {
                outLatMs = btInfo.optInt("sinkDelayMs", 0);
            } else if (outLatMs <= 0 && isPlaying) {
                outLatMs = isUsb ? 25 : (isBle ? 45 : (isCast ? 45 : (isBt ? 220 : 20)));
            }

            t.put("activeEffect", activeFx);
            t.put("selectableSampleRatesMask", isBt ? btInfo.optInt("selectableSampleRatesMask", 0) : 0);
            t.put("latencyMs", outLatMs);
            t.put("lowLatencyMode", getLowLatencyMode());
            t.put("gameModeEngaged", sGameModeEngaged);
            t.put("requestBtLowLatency", sGameModeEngaged);
            t.put("desiredBtLlTier", sGameModeEngaged ? sActiveLlTier : "hq");
            t.put("desiredBtMusicSr", sGameModeEngaged ? 0 : sDesiredBtMusicSr);
            t.put("desiredBtMusicBits", sGameModeEngaged ? 0 : sDesiredBtMusicBits);
            t.put("activeGamePkg", sActiveGamePkg);
            t.put("statusBarRateNotif", sConfig.optBoolean("statusBarRateNotif", true));
            t.put("sidebarEnabled", sConfig.optBoolean("sidebarEnabled", true));
        } catch (Throwable ignored) {}
        return t;
    }

    private static AudioDeviceInfo resolveActivePrimaryDevice() {
        // Prefer the device currently playing audio that belongs to the global default / primary stream!
        AudioDeviceInfo sysPrimary = resolvePrimarySystemOutputDevice();
        if (!sPlayingApps.isEmpty()) {
            // If any playing app is actively casting via Wireless Display (Miracast), prioritize it!
            for (PlayingAppInfo app : sPlayingApps.values()) {
                if (app.routedDeviceType == 25) {
                    AudioDeviceInfo castDev = findDevice(AudioManager.GET_DEVICES_OUTPUTS,
                            app.routedDeviceType, app.routedDeviceAddr);
                    if (castDev != null) return castDev;
                }
            }
            // If any playing app is on sysPrimary, return sysPrimary first
            String sysKey = sysPrimary != null ? deviceKeyOf(sysPrimary.getType(), sysPrimary.getAddress()) : "";
            for (PlayingAppInfo app : sPlayingApps.values()) {
                if (!sysKey.isEmpty() && sysKey.equals(app.routedDeviceKey)) {
                    return sysPrimary;
                }
            }
            // Otherwise return the routed device of the first playing app
            PlayingAppInfo first = sPlayingApps.values().iterator().next();
            AudioDeviceInfo found = findDevice(AudioManager.GET_DEVICES_OUTPUTS,
                    first.routedDeviceType, first.routedDeviceAddr);
            if (found != null) return found;
        }
        return sysPrimary;
    }

    private static JSONArray buildActivePlaybackDevicesJson() {
        JSONArray arr = new JSONArray();
        try {
            AudioDeviceInfo primaryDev = resolveActivePrimaryDevice();
            String primaryKey = primaryDev != null ? deviceKeyOf(primaryDev.getType(), primaryDev.getAddress()) : "";
            int curVol = sAudio != null ? sAudio.getStreamVolume(AudioManager.STREAM_MUSIC) : 0;
            int maxVol = sAudio != null ? Math.max(1, sAudio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)) : 25;
            boolean masterMuted = curVol <= 0 || (sAudio != null && sAudio.isStreamMute(AudioManager.STREAM_MUSIC));
            int masterPct = masterMuted ? 0 : Math.round(curVol * 100f / maxVol);

            Map<String, JSONObject> byKey = new LinkedHashMap<>();

            // Always put primary device first if any app is playing on it (or as sole active device)
            if (primaryDev != null) {
                JSONObject po = new JSONObject();
                po.put("deviceKey", primaryKey);
                po.put("type", primaryDev.getType());
                po.put("address", primaryDev.getAddress() != null ? primaryDev.getAddress() : "");
                po.put("name", cleanShortDeviceName(primaryDev));
                po.put("isPrimary", true);
                po.put("volumePct", masterPct);
                po.put("muted", masterMuted);
                po.put("apps", new JSONArray());
                byKey.put(primaryKey, po);
            }

            // Collect all distinct devices currently playing audio!
            for (PlayingAppInfo app : sPlayingApps.values()) {
                String k = app.routedDeviceKey;
                if (k == null || k.isEmpty() || "0|".equals(k)) k = primaryKey;
                JSONObject devObj = byKey.get(k);
                if (devObj == null) {
                    devObj = new JSONObject();
                    devObj.put("deviceKey", k);
                    devObj.put("type", app.routedDeviceType);
                    devObj.put("address", app.routedDeviceAddr);
                    devObj.put("name", app.routedDeviceName.isEmpty() ? deviceTypeLabel(app.routedDeviceType) : app.routedDeviceName);
                    devObj.put("isPrimary", false);
                    devObj.put("volumePct", getDeviceVolumePct(k));
                    devObj.put("muted", getDeviceMuted(k));
                    devObj.put("apps", new JSONArray());
                    byKey.put(k, devObj);
                }
                devObj.getJSONArray("apps").put(app.label);
            }

            // If multiple devices exist in map, remove primary only if it has 0 apps AND there's another playing device?
            // Keep primary if it has apps OR if it's the only device!
            for (JSONObject o : byKey.values()) {
                if (byKey.size() > 1 && o.optBoolean("isPrimary", false) && o.getJSONArray("apps").length() == 0) {
                    // Promote the other device or keep only devices with actual active audio
                    continue;
                }
                arr.put(o);
            }
            // Ensure first element is marked isPrimary=true (keyboard controls it!)
            if (arr.length() > 0) {
                arr.getJSONObject(0).put("isPrimary", true);
                arr.getJSONObject(0).put("volumePct", masterPct);
                arr.getJSONObject(0).put("muted", masterMuted);
            }
        } catch (Throwable ignored) {}
        return arr;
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

                        String devKey = deviceKeyOf(targetDev.getType(), targetDev.getAddress());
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
                if (!force && newSig.equals(sPolicySignature)) return;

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
            evaluateLowLatencyGameSync(sCtx.getPackageManager());
            evaluateAdaptiveBitPerfect();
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
        String base = sDynamicPolicy != null
                ? ((maf ? "Multi-Audio + " : "") + sDynamicPolicyStatus)
                : (maf ? "Multi-Audio Active" : "Default Profile");
        if (isAutoBitPerfectEnabled()) base += " • Auto BP";
        if (sGameModeEngaged) base += " • Game LL";
        return base;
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
                AudioDeviceInfo usb = findFirstConnectedUsbOut();
                if (usb != null) applyMixerAttributes(usb, sampleRate, bitDepth, mixerBehavior);
                if (btCodec >= 0 || sampleRate > 0 || bitDepth > 0 || channelMode > 0) {
                    applyBluetoothCodecConfig("", btCodec, sampleRate, bitDepth, channelMode);
                }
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
                            || target.getType() == 26) {
                        setCommunicationDeviceSafe(target);
                    }
                    if (target.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) {
                        applyBluetoothCodecConfig(target.getAddress(), btCodec, sampleRate, bitDepth, channelMode);
                    } else if (!isLeAudioDeviceType(target.getType())) {
                        applyMixerAttributes(target, sampleRate, bitDepth, mixerBehavior);
                    }
                }
            }
        } catch (Throwable t) {
            sLastError = "applyOutput: " + t.getMessage();
            Log.e(TAG, "applyOutputProfile error", t);
        }
    }

    private static void clearPreferredCapturePresets() {
        if (sAudio == null) return;
        for (int preset : CAPTURE_PRESETS) {
            callMethod(sAudio, "clearPreferredDevicesForCapturePreset",
                    new Class<?>[]{int.class}, new Object[]{preset});
        }
    }

    private static AudioDeviceInfo findInputDeviceExact(int type, String addr) {
        if (sAudio == null || type <= 0) return null;
        AudioDeviceInfo[] devs = sAudio.getDevices(AudioManager.GET_DEVICES_INPUTS);
        if (devs == null) return null;
        boolean hasAddr = addr != null && !addr.isEmpty();
        for (AudioDeviceInfo d : devs) {
            if (d == null || d.getType() != type) continue;
            String dAddr = d.getAddress() != null ? d.getAddress() : "";
            if (hasAddr) {
                if (addr.equalsIgnoreCase(dAddr)) return d;
            } else {
                return d;
            }
        }
        return null;
    }

    private static boolean verifyDefaultInputConnected(AudioDeviceInfo[] removedDevices) {
        if (sAudio == null) return false;
        boolean reverted = false;
        String oldName = "";
        int oldType = 0;
        String oldAddr = "";
        synchronized (AudioRouterDaemon.class) {
            JSONObject defIn = sConfig.optJSONObject("defaultInput");
            if (defIn == null) return false;
            int wantedType = defIn.optInt("type", 0);
            if (wantedType <= 0) return false;
            String wantedAddr = defIn.optString("address", "");

            boolean explicitlyRemoved = false;
            if (removedDevices != null) {
                boolean hasAddr = !wantedAddr.isEmpty();
                for (AudioDeviceInfo rd : removedDevices) {
                    if (rd == null || rd.getType() != wantedType) continue;
                    String rdAddr = rd.getAddress() != null ? rd.getAddress() : "";
                    if (!hasAddr || wantedAddr.equalsIgnoreCase(rdAddr)) {
                        explicitlyRemoved = true;
                        break;
                    }
                }
            }

            AudioDeviceInfo stillConnected = findInputDeviceExact(wantedType, wantedAddr);
            if (stillConnected == null || explicitlyRemoved) {
                // Double-check if explicitlyRemoved was fired for a non-source twin while source still exists
                if (stillConnected != null && explicitlyRemoved) {
                    // Only treat as disconnected if a source device was actually removed
                    boolean sourceRemoved = false;
                    for (AudioDeviceInfo rd : removedDevices) {
                        if (rd != null && rd.isSource() && rd.getType() == wantedType) {
                            String rdAddr = rd.getAddress() != null ? rd.getAddress() : "";
                            if (wantedAddr.isEmpty() || wantedAddr.equalsIgnoreCase(rdAddr)) {
                                sourceRemoved = true;
                                break;
                            }
                        }
                    }
                    if (!sourceRemoved) return false;
                }
                oldName = defIn.optString("name", "type=" + wantedType);
                oldType = wantedType;
                oldAddr = wantedAddr;
                try {
                    defIn.put("type", 0);
                    defIn.put("address", "");
                    defIn.put("name", "System Default (Auto)");
                    saveConfigLocked();
                    reverted = true;
                } catch (Throwable ignored) {}
            }
        }
        if (reverted) {
            clearPreferredCapturePresets();
            sLastAppliedAppIn = "";
            try {
                AudioDeviceInfo comm = (AudioDeviceInfo) callNoArg(sAudio, "getCommunicationDevice");
                if (comm != null && comm.getType() == oldType
                        && (oldAddr.isEmpty() || oldAddr.equalsIgnoreCase(comm.getAddress() != null ? comm.getAddress() : ""))) {
                    clearCommunicationDeviceSafe();
                }
            } catch (Throwable ignored) {}
            Log.i(TAG, "Selected microphone disconnected (" + oldName + ", type=" + oldType
                    + ") -> reverted defaultInput to System Default (Auto)");
        }
        return reverted;
    }

    private static void applyInputProfile(JSONObject prof) {
        if (sAudio == null || prof == null) return;
        int wantedType = prof.optInt("type", 0);
        String wantedAddr = prof.optString("address", "");

        try {
            if (wantedType <= 0) {
                clearPreferredCapturePresets();
            } else {
                AudioDeviceInfo target = findInputDeviceExact(wantedType, wantedAddr);
                if (target != null) {
                    Object devAttr = buildAudioDeviceAttributes(target);
                    if (devAttr != null) {
                        for (int preset : CAPTURE_PRESETS) {
                            callMethod(sAudio, "setPreferredDeviceForCapturePreset",
                                    new Class<?>[]{int.class, devAttr.getClass()},
                                    new Object[]{preset, devAttr});
                        }
                    }
                } else {
                    // Target input device is disconnected: never leave stale capture presets!
                    if (prof == sConfig.optJSONObject("defaultInput")) {
                        verifyDefaultInputConnected(null);
                    } else {
                        JSONObject defIn = sConfig.optJSONObject("defaultInput");
                        if (defIn != null && defIn != prof && defIn.optInt("type", 0) > 0) {
                            applyInputProfile(defIn);
                        } else {
                            clearPreferredCapturePresets();
                        }
                    }
                }
            }
        } catch (Throwable t) {
            sLastError = "applyInput: " + t.getMessage();
        }
    }

    private static void applyMixerAttributes(AudioDeviceInfo device, int sampleRate, int bitDepth, int mixerBehavior) {
        if (sAudio == null || device == null) return;
        try {
            // When Auto Bit-Perfect is enabled and no manual fixed rate is locked,
            // let the Adaptive Per-Song Bit-Perfect Engine manage exact per-UID USB attributes!
            if (isAutoBitPerfectEnabled() && sampleRate <= 0 && bitDepth <= 0) {
                scheduleAdaptiveBitPerfectCheck(true);
                return;
            }
            AudioAttributes mediaAttrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();

            if (sampleRate <= 0 && bitDepth <= 0 && mixerBehavior <= 0) {
                clearAdaptiveUsbBitPerfect();
                callMethod(sAudio, "clearPreferredMixerAttributes",
                        new Class<?>[]{AudioAttributes.class, AudioDeviceInfo.class},
                        new Object[]{mediaAttrs, device});
                return;
            }
            clearAdaptiveUsbBitPerfect();

            Object supportedObj = callMethod(sAudio, "getSupportedMixerAttributes",
                    new Class<?>[]{AudioDeviceInfo.class}, new Object[]{device});
            if (!(supportedObj instanceof List) || ((List<?>) supportedObj).isEmpty()) return;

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
                if (sampleRate <= 0) score += (fmt.getSampleRate() / 44100);
                if (score > bestScore) {
                    bestScore = score;
                    bestMatch = cand;
                }
            }
            if (bestMatch != null) {
                callMethod(sAudio, "setPreferredMixerAttributes",
                        new Class<?>[]{AudioAttributes.class, AudioDeviceInfo.class, bestMatch.getClass()},
                        new Object[]{mediaAttrs, device, bestMatch});
            }
        } catch (Throwable ignored) {}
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
                    if (getIntNoArg(cap, "getCodecType", -1) == resolvedType) {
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
            long spec1 = 0L;
            long spec3 = 0L;

            if (btCodec == 100) {
                resolvedType = CODEC_APTX_ADAPTIVE;
                if (srMask == 0) srMask = 1;
                if (bpsMask == 0) bpsMask = 2;
                if (chMask == 0) chMask = 2;
                spec1 = APTX_MODE_HIGH_QUALITY;
                spec3 = 0x2000L;
                if (!sGameModeEngaged) syncBtLlHardwareProp("hq");
            } else if (btCodec == 101) {
                resolvedType = CODEC_APTX_ADAPTIVE;
                if (srMask == 0) srMask = 8;
                if (bpsMask == 0) bpsMask = 2;
                if (chMask == 0) chMask = 2;
                spec1 = APTX_MODE_HIGH_QUALITY;
                if (!sGameModeEngaged) syncBtLlHardwareProp("hq");
            } else if (btCodec == 102) { // aptX Adaptive Low Latency (48 kHz / 24-bit)
                resolvedType = CODEC_APTX_ADAPTIVE;
                if (srMask == 0) srMask = 2;
                if (bpsMask == 0) bpsMask = 2;
                if (chMask == 0) chMask = 2;
                spec1 = APTX_MODE_LOW_LATENCY;
                syncBtLlHardwareProp("ll");
            } else if (btCodec == 103) { // aptX Adaptive Ultra Low Latency (48 kHz / 24-bit)
                resolvedType = CODEC_APTX_ADAPTIVE;
                if (srMask == 0) srMask = 2;
                if (bpsMask == 0) bpsMask = 2;
                if (chMask == 0) chMask = 2;
                spec1 = APTX_MODE_ULTRA_LOW_LATENCY;
                syncBtLlHardwareProp("ull");
            }

            Constructor<?> cfgCtor = cfgClass.getDeclaredConstructor(
                    typeClass, int.class, int.class, int.class, int.class,
                    long.class, long.class, long.class, long.class);
            cfgCtor.setAccessible(true);
            Object cfg = cfgCtor.newInstance(typeObj, 1_000_000, srMask, bpsMask, chMask, spec1, 0L, spec3, 0L);

            callMethod(sA2dpProxy, "setCodecConfigPreference",
                    new Class<?>[]{BluetoothDevice.class, cfgClass}, new Object[]{targetDev, cfg});
        } catch (Throwable t) {
            Log.w(TAG, "applyBluetoothCodecConfig error", t);
        }
    }

    // =========================================================================
    // PER-APP WATCHER (PLAYING-ONLY VOLUME + GAME LOW-LATENCY + MIC ROUTING)
    // =========================================================================

    private static void runPerAppWatcher() {
        PackageManager pm = sCtx.getPackageManager();
        android.os.PowerManager powerMgr = (android.os.PowerManager) sCtx.getSystemService(Context.POWER_SERVICE);
        while (true) {
            try {
                boolean playing = !sPlayingApps.isEmpty();
                boolean screenOn = (powerMgr == null) || powerMgr.isInteractive();
                // Adaptive battery-friendly sleep: 550ms playing | 1200ms idle screen ON | 2500ms idle screen OFF!
                // (AudioPlaybackCallback still wakes track start/switch in t=0ms even when screen is OFF!)
                Thread.sleep(playing ? 550L : (screenOn ? 1200L : 2500L));

                enforceAllPerAppVolumes(null);
                playing = !sPlayingApps.isEmpty();

                if (playing) {
                    if ((System.currentTimeMillis() - sLastTelemetryProbeMs) >= 1600L) {
                        probeAudioFlingerTelemetryIfNeeded(false);
                    }
                } else if (screenOn) {
                    if ((System.currentTimeMillis() - sLastTelemetryProbeMs) >= 5000L) {
                        probeAudioFlingerTelemetryIfNeeded(false);
                    }
                }

                // Only check foreground game detection when screen is ON (or playing/engaged)
                if (screenOn || playing || sGameModeEngaged) {
                    evaluateLowLatencyGameSync(pm);
                }
                evaluateAdaptiveBitPerfect();
                rebuildDynamicPerAppPolicy(false);
                verifyDefaultInputConnected(null);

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

                String activeRecPkg = findActiveProfiledRecordingPkg(pm, perApp);
                if (activeRecPkg != null) {
                    JSONObject appProf = perApp.optJSONObject(activeRecPkg);
                    int appInType = appProf != null ? appProf.optInt("inType", 0) : 0;
                    String appInAddr = appProf != null ? appProf.optString("inAddr", "") : "";
                    if (appInType > 0) {
                        if (findInputDeviceExact(appInType, appInAddr) != null) {
                            if (!activeRecPkg.equals(sLastAppliedAppIn)) {
                                JSONObject inObj = new JSONObject();
                                inObj.put("type", appInType);
                                inObj.put("address", appInAddr);
                                applyInputProfile(inObj);
                                sLastAppliedAppIn = activeRecPkg;
                            }
                        } else if (activeRecPkg.equals(sLastAppliedAppIn)) {
                            applyInputProfile(sConfig.optJSONObject("defaultInput"));
                            sLastAppliedAppIn = "";
                        }
                    }
                } else if (!sLastAppliedAppIn.isEmpty()) {
                    String fgPkg = findForegroundProfiledPkg(pm, perApp);
                    if (fgPkg == null || !fgPkg.equals(sLastAppliedAppIn)) {
                        applyInputProfile(sConfig.optJSONObject("defaultInput"));
                        sLastAppliedAppIn = "";
                    } else {
                        JSONObject fgProf = perApp.optJSONObject(fgPkg);
                        int fgInType = fgProf != null ? fgProf.optInt("inType", 0) : 0;
                        String fgInAddr = fgProf != null ? fgProf.optString("inAddr", "") : "";
                        if (fgInType <= 0 || findInputDeviceExact(fgInType, fgInAddr) == null) {
                            applyInputProfile(sConfig.optJSONObject("defaultInput"));
                            sLastAppliedAppIn = "";
                        }
                    }
                }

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
                        int appInType = appProf.optInt("inType", 0);
                        String appInAddr = appProf.optString("inAddr", "");
                        if (activeRecPkg == null && !activeOutPkg.equals(sLastAppliedAppIn)
                                && appInType > 0 && findInputDeviceExact(appInType, appInAddr) != null) {
                            JSONObject inObj = new JSONObject();
                            inObj.put("type", appInType);
                            inObj.put("address", appInAddr);
                            applyInputProfile(inObj);
                            sLastAppliedAppIn = activeOutPkg;
                        }
                    }
                } else if (!sLastAppliedAppOut.isEmpty()) {
                    if (sDynamicPolicy == null) applyOutputProfile(sConfig.optJSONObject("defaultOutput"));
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
                for (String pkg : pkgs) if (perApp.has(pkg)) return pkg;
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static String findActiveProfiledPlaybackPkg(PackageManager pm, JSONObject perApp) {
        for (String pkg : sPlayingApps.keySet()) {
            if (perApp.has(pkg)) return pkg;
        }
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
                    for (String pkg : p.pkgList) if (perApp.has(pkg)) return pkg;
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

            if (path.startsWith("/bt/events")) {
                sock.setSoTimeout(30000);
            }
            JSONObject resp = dispatchApi(method, path, body);
            byte[] respBytes = resp.toString().getBytes(StandardCharsets.UTF_8);
            String hdr = "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: "
                    + respBytes.length + "\r\nConnection: close\r\n\r\n";
            OutputStream os = sock.getOutputStream();
            os.write(hdr.getBytes(StandardCharsets.UTF_8));
            os.write(respBytes);
            os.flush();
        } catch (Throwable ignored) {
        } finally {
            try { sock.close(); } catch (Throwable ignored) {}
        }
    }

    private static JSONObject dispatchApi(String method, String path, String body) {
        JSONObject out = new JSONObject();
        try {
            if (path.startsWith("/bt/events")) {
                sLastBtEventBridgeMs = System.currentTimeMillis();
                long clientSeq = 0L;
                int qIdx = path.indexOf("seq=");
                if (qIdx >= 0) {
                    try {
                        String tail = path.substring(qIdx + 4);
                        int amp = tail.indexOf('&');
                        if (amp >= 0) tail = tail.substring(0, amp);
                        clientSeq = Long.parseLong(tail.trim());
                    } catch (Throwable ignored) {}
                }
                synchronized (sBtEventLock) {
                    if (clientSeq > 0 && clientSeq == sBtEventSeq) {
                        try { sBtEventLock.wait(22000L); } catch (InterruptedException ignored) {}
                    }
                    sLastBtEventBridgeMs = System.currentTimeMillis();
                    out.put("ok", true);
                    out.put("seq", sBtEventSeq);
                    out.put("desiredBtLlTier", sGameModeEngaged ? sActiveLlTier : "hq");
                    out.put("requestBtLowLatency", sGameModeEngaged);
                    out.put("desiredBtMusicSr", sDesiredBtMusicSr);
                    out.put("desiredBtMusicBits", sDesiredBtMusicBits);
                    out.put("isPlaying", !sPlayingApps.isEmpty());
                }
            } else if ("/telemetry".equals(path)) {
                out.put("ok", true);
                out.put("telemetry", buildAudioTelemetryJson());
            } else if ("/mixer".equals(path)) {
                sLastSidebarPollMs = System.currentTimeMillis();
                enforceAllPerAppVolumes(null);
                out.put("ok", true);
                out.put("multiAudioFocus", isMultiAudioFocusLive());
                out.put("dynamicPolicyStatus", sDynamicPolicyStatus);
                fillMasterVolume(out);
                out.put("activePlaybackDevices", buildActivePlaybackDevicesJson());
                out.put("outputs", listDevicesJson(AudioManager.GET_DEVICES_OUTPUTS));
                // STRICT: /mixer ONLY returns apps that are ACTUALLY PLAYING RIGHT NOW!
                out.put("apps", buildPlayingAppsJson());
                out.put("savedApps", buildSavedAppsJson());
                out.put("telemetry", buildAudioTelemetryJson());
            } else if ("/status".equals(path)) {
                verifyDefaultInputConnected(null);
                enforceAllPerAppVolumes(null);
                probeAudioFlingerTelemetryIfNeeded(true);
                out.put("ok", true);
                out.put("activeStatus", sActiveProfileStatus);
                out.put("dynamicPolicyStatus", sDynamicPolicyStatus);
                out.put("multiAudioFocus", isMultiAudioFocusLive());
                out.put("autoBitPerfect", isAutoBitPerfectEnabled());
                out.put("lowLatencyMode", getLowLatencyMode());
                out.put("gameModeEngaged", sGameModeEngaged);
                out.put("statusBarRateNotif", sConfig.optBoolean("statusBarRateNotif", true));
                out.put("lastError", sLastError);
                fillMasterVolume(out);
                out.put("config", sConfig);
                out.put("activePlaybackDevices", buildActivePlaybackDevicesJson());
                out.put("outputs", listDevicesJson(AudioManager.GET_DEVICES_OUTPUTS));
                out.put("inputs", listDevicesJson(AudioManager.GET_DEVICES_INPUTS));
                out.put("apps", buildPlayingAppsJson());
                out.put("savedApps", buildSavedAppsJson());
                out.put("telemetry", buildAudioTelemetryJson());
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
            } else if ("/set_auto_bit_perfect".equals(path) && "POST".equals(method)) {
                JSONObject req = new JSONObject(body);
                boolean enabled = req.optBoolean("enabled", true);
                synchronized (AudioRouterDaemon.class) {
                    sConfig.put("autoBitPerfect", enabled);
                    JSONObject defOut = sConfig.optJSONObject("defaultOutput");
                    if (defOut != null) defOut.put("mixerBehavior", enabled ? 1 : 0);
                    saveConfigLocked();
                }
                if (enabled) {
                    sLastTrackSig = "";
                    scheduleAdaptiveBitPerfectCheck(true);
                } else {
                    clearAdaptiveUsbBitPerfect();
                    sDesiredBtMusicSr = 0;
                    sDesiredBtMusicBits = 0;
                    sLastDaemonBtMusicSr = 0;
                }
                sActiveProfileStatus = buildActiveStatusSummary();
                out.put("ok", true);
                out.put("autoBitPerfect", enabled);
            } else if ("/set_low_latency_mode".equals(path) && "POST".equals(method)) {
                JSONObject req = new JSONObject(body);
                String mode = req.optString("mode", "auto_game");
                synchronized (AudioRouterDaemon.class) {
                    sConfig.put("lowLatencyMode", mode);
                    saveConfigLocked();
                }
                evaluateLowLatencyGameSync(sCtx.getPackageManager());
                sActiveProfileStatus = buildActiveStatusSummary();
                out.put("ok", true);
                out.put("lowLatencyMode", mode);
                out.put("gameModeEngaged", sGameModeEngaged);
            } else if ("/bt/live-state".equals(path) && "POST".equals(method)) {
                JSONObject req = new JSONObject(body != null && !body.isEmpty() ? body : "{}");
                if (req.optBoolean("connected", false) && req.has("codecType")) {
                    // Preserve richer selectableSampleRatesMask if early Connecting push sent only 0x1
                    int inMask = req.optInt("selectableSampleRatesMask", 0);
                    int inCt = req.optInt("codecType", -1);
                    String inAddr = req.optString("address", "");
                    int prevMask = sPushedBtCodecInfo.optInt("selectableSampleRatesMask", 0);
                    if (prevMask == 0 && sCachedBtDumpCodec.optInt("codecType", -1) == inCt) {
                        prevMask = sCachedBtDumpCodec.optInt("selectableSampleRatesMask", 0);
                    }
                    if (Integer.bitCount(inMask) <= 1 && Integer.bitCount(prevMask) > 1
                            && inCt == sPushedBtCodecInfo.optInt("codecType", inCt)
                            && (inAddr.isEmpty() || inAddr.equals(sPushedBtCodecInfo.optString("address", inAddr)))) {
                        req.put("selectableSampleRatesMask", prevMask);
                    }
                    // Carry forward sinkDelayMs from dumpsys if push doesn't include it
                    if (req.optInt("sinkDelayMs", 0) <= 0 && sCachedBtDumpCodec.optInt("sinkDelayMs", 0) > 0) {
                        req.put("sinkDelayMs", sCachedBtDumpCodec.optInt("sinkDelayMs", 0));
                    }
                    sPushedBtCodecInfo = req;
                    sPushedBtCodecMs = System.currentTimeMillis();
                    // Re-evaluate adaptive bit-perfect immediately when a richer rate mask arrives!
                    if (Integer.bitCount(req.optInt("selectableSampleRatesMask", 0)) > 1 && !sPlayingApps.isEmpty()) {
                        scheduleAdaptiveBitPerfectCheck(false);
                    }
                } else {
                    sPushedBtCodecInfo = new JSONObject();
                    sPushedBtCodecMs = 0L;
                }
                sLastBtDumpProbeMs = 0L;
                out.put("ok", true);
            } else if ("/bt/smooth-transition".equals(path) && "POST".equals(method)) {
                JSONObject req = new JSONObject(body != null && !body.isEmpty() ? body : "{}");
                String phase = req.optString("phase", "up");
                int durMs = req.optInt("ms", "down".equals(phase) ? 55 : 130);
                if (!"down".equals(phase)) {
                    // Immediately invalidate stale BT dumpsys cache so telemetry/notification reflects new rate!
                    sLastBtDumpProbeMs = 0L;
                }
                applyBtSmoothFade("down".equals(phase), durMs);
                out.put("ok", true);
                out.put("phase", phase);
            } else if ("/set_statusbar_notif".equals(path) && "POST".equals(method)) {
                JSONObject req = new JSONObject(body);
                boolean enabled = req.optBoolean("enabled", true);
                synchronized (AudioRouterDaemon.class) {
                    sConfig.put("statusBarRateNotif", enabled);
                    saveConfigLocked();
                }
                out.put("ok", true);
                out.put("statusBarRateNotif", enabled);
            } else if ("/set_sidebar_enabled".equals(path) && "POST".equals(method)) {
                JSONObject req = new JSONObject(body);
                boolean enabled = req.optBoolean("enabled", true);
                synchronized (AudioRouterDaemon.class) {
                    sConfig.put("sidebarEnabled", enabled);
                    saveConfigLocked();
                }
                out.put("ok", true);
                out.put("sidebarEnabled", enabled);
            } else if ("/set_device_volume".equals(path) && "POST".equals(method)) {
                JSONObject req = new JSONObject(body);
                String devKey = req.optString("deviceKey", "");
                int pct = Math.max(0, Math.min(100, req.optInt("volumePct", 100)));
                boolean muted = req.optBoolean("muted", false);
                if (!devKey.isEmpty()) {
                    sDeviceVolumes.put(devKey, pct);
                    sDeviceMutes.put(devKey, muted);
                    enforceAllPerAppVolumes(null);
                }
                out.put("ok", true);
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
                    enforceAllPerAppVolumes(null);
                }
                out.put("ok", true);
            } else if ("/set_app_output".equals(path) && "POST".equals(method)) {
                JSONObject req = new JSONObject(body);
                String pkg = req.optString("pkg", "");
                int outType = req.optInt("outType", 0);
                String outAddr = req.optString("outAddr", "");
                String outName = req.optString("outName", "Default");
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
                    if (!remove && !pkg.isEmpty() && req.has("volumePct")) {
                        int v = Math.max(0, Math.min(100, req.optInt("volumePct", 100)));
                        boolean m = req.optBoolean("muted", false);
                        JSONObject vols = sConfig.optJSONObject("appVolumes");
                        if (vols == null) { vols = new JSONObject(); sConfig.put("appVolumes", vols); }
                        if (v == 100 && !m) vols.remove(pkg);
                        else {
                            JSONObject vo = new JSONObject();
                            vo.put("volumePct", v);
                            vo.put("muted", m);
                            vols.put(pkg, vo);
                        }
                    } else if (remove && !pkg.isEmpty()) {
                        JSONObject vols = sConfig.optJSONObject("appVolumes");
                        if (vols != null) vols.remove(pkg);
                    }
                    saveConfigLocked();
                }
                rebuildDynamicPerAppPolicy(true);
                enforceAllPerAppVolumes(null);
                sActiveProfileStatus = buildActiveStatusSummary();
                out.put("ok", true);
            } else if ("/reset_all".equals(path) && "POST".equals(method)) {
                synchronized (AudioRouterDaemon.class) {
                    sConfig = createDefaultConfig();
                    sDeviceVolumes.clear();
                    sDeviceMutes.clear();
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

    private static JSONArray buildPlayingAppsJson() {
        JSONArray arr = new JSONArray();
        try {
            JSONObject perApp = sConfig.optJSONObject("perApp");
            for (PlayingAppInfo info : sPlayingApps.values()) {
                JSONObject o = new JSONObject();
                o.put("pkg", info.pkg);
                o.put("uid", info.uid);
                o.put("label", info.label);
                o.put("playing", true);
                o.put("isGame", info.isGame);
                o.put("sampleRate", info.sampleRate);
                o.put("bitDepth", info.bitDepth > 0 ? info.bitDepth : 16);
                o.put("trackBitPerfect", info.trackBitPerfect);
                o.put("volumePct", getSavedAppVolumePct(info.pkg));
                o.put("muted", getSavedAppMuted(info.pkg));
                JSONObject prof = perApp != null ? perApp.optJSONObject(info.pkg) : null;
                o.put("outType", prof != null ? prof.optInt("outType", 0) : 0);
                o.put("outAddr", prof != null ? prof.optString("outAddr", "") : "");
                o.put("outName", prof != null && prof.optInt("outType", 0) > 0
                        ? prof.optString("outName", "Custom") : "Default");
                o.put("routedDeviceName", info.routedDeviceName != null ? info.routedDeviceName : "");
                o.put("routedDeviceKey", info.routedDeviceKey != null ? info.routedDeviceKey : "");
                arr.put(o);
            }
        } catch (Throwable ignored) {}
        return arr;
    }

    private static JSONArray buildSavedAppsJson() {
        JSONArray arr = new JSONArray();
        try {
            PackageManager pm = sCtx.getPackageManager();
            JSONObject perApp = sConfig.optJSONObject("perApp");
            JSONObject vols = sConfig.optJSONObject("appVolumes");
            Set<String> pkgs = new HashSet<>();
            if (perApp != null) {
                Iterator<String> it = perApp.keys();
                while (it.hasNext()) pkgs.add(it.next());
            }
            if (vols != null) {
                Iterator<String> it = vols.keys();
                while (it.hasNext()) pkgs.add(it.next());
            }
            List<String> sorted = new ArrayList<>(pkgs);
            Collections.sort(sorted);
            for (String pkg : sorted) {
                JSONObject o = new JSONObject();
                o.put("pkg", pkg);
                o.put("label", resolveAppLabel(pm, pkg));
                o.put("playing", sPlayingApps.containsKey(pkg));
                o.put("volumePct", getSavedAppVolumePct(pkg));
                o.put("muted", getSavedAppMuted(pkg));
                JSONObject prof = perApp != null ? perApp.optJSONObject(pkg) : null;
                o.put("outType", prof != null ? prof.optInt("outType", 0) : 0);
                o.put("outAddr", prof != null ? prof.optString("outAddr", "") : "");
                o.put("outName", prof != null && prof.optInt("outType", 0) > 0
                        ? prof.optString("outName", "Custom") : "Default");
                arr.put(o);
            }
        } catch (Throwable ignored) {}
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
                    || t == 25 || t == AudioDeviceInfo.TYPE_IP) {
                continue;
            }
            try {
                JSONObject o = new JSONObject();
                o.put("id", d.getId());
                o.put("type", t);
                o.put("typeLabel", deviceTypeLabel(t));
                o.put("name", friendlyDeviceName(d));
                o.put("shortName", cleanShortDeviceName(d));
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
        int t = device.getType();
        if (t != AudioDeviceInfo.TYPE_USB_DEVICE && t != AudioDeviceInfo.TYPE_USB_HEADSET) {
            return false;
        }
        try {
            Object supportedObj = callMethod(sAudio, "getSupportedMixerAttributes",
                    new Class<?>[]{AudioDeviceInfo.class}, new Object[]{device});
            if (supportedObj instanceof List) {
                for (Object cand : (List<?>) supportedObj) {
                    Integer beh = (Integer) callNoArg(cand, "getMixerBehavior");
                    if (beh != null && beh == 1) return true;
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static JSONObject getLiveBluetoothCodecInfoJson() {
        // 0. Instant 0.005ms in-memory BT codec state pushed directly by SystemUI BtLowLatencyBridge
        //    on BluetoothA2dp proxy bind & ACTION_CODEC_CONFIG_CHANGED (ZERO dumpsys forks!)
        JSONObject pushed = sPushedBtCodecInfo;
        if (pushed != null && pushed.optBoolean("connected", false) && pushed.has("codecName")) {
            return pushed;
        }
        JSONObject info = new JSONObject();
        try {
            if (sA2dpProxy != null) {
                List<BluetoothDevice> devs = sA2dpProxy.getConnectedDevices();
                if (devs != null && !devs.isEmpty()) {
                    BluetoothDevice d = devs.get(0);
                    Object st = callMethod(sA2dpProxy, "getCodecStatus", new Class<?>[]{BluetoothDevice.class}, new Object[]{d});
                    Object cfg = st != null ? callNoArg(st, "getCodecConfig") : null;
                    if (cfg != null) {
                        int ct = getIntNoArg(cfg, "getCodecType", -1);
                        int sr = getIntNoArg(cfg, "getSampleRate", 0);
                        int bps = getIntNoArg(cfg, "getBitsPerSample", 0);
                        long spec1 = getLongNoArg(cfg, "getCodecSpecific1");
                        long spec3 = getLongNoArg(cfg, "getCodecSpecific3");
                        boolean isUll = (ct == CODEC_APTX_ADAPTIVE && (spec1 == APTX_MODE_ULTRA_LOW_LATENCY
                                || (sGameModeEngaged && "ull".equals(sActiveLlTier))));
                        boolean isLl = (ct == CODEC_APTX_ADAPTIVE && (spec1 == APTX_MODE_LOW_LATENCY
                                || (sGameModeEngaged && "ll".equals(sActiveLlTier))));
                        boolean isLossless = (ct == CODEC_APTX_ADAPTIVE && !isUll && !isLl
                                && (spec3 & 0x3000L) == 0x2000L && sr == 1);
                        int selMask = 0;
                        try {
                            Object caps = callNoArg(st, "getCodecsSelectableCapabilities");
                            if (caps instanceof List) {
                                for (Object cap : (List<?>) caps) {
                                    if (getIntNoArg(cap, "getCodecType", -1) == ct) {
                                        selMask = getIntNoArg(cap, "getSampleRate", 0);
                                        break;
                                    }
                                }
                            }
                        } catch (Throwable ignored) {}
                        info.put("deviceName", d.getName());
                        info.put("address", d.getAddress());
                        info.put("codecType", ct);
                        info.put("codecName", isUll ? "aptX Adaptive ULL"
                                : (isLl ? "aptX Adaptive LL"
                                : (isLossless ? "aptX Lossless" : codecTypeName(ct))));
                        info.put("sampleRate", a2dpMaskToSampleRate(sr));
                        info.put("bitDepth", a2dpMaskToBitDepth(bps));
                        info.put("selectableSampleRatesMask", selMask);
                        return info;
                    }
                }
            }
        } catch (Throwable ignored) {}

        // Reliable fallback for root app_process: parse live active mCodecConfig from dumpsys bluetooth_manager!
        return probeBluetoothCodecFromDumpsys();
    }

    private static JSONObject probeBluetoothCodecFromDumpsys() {
        long now = System.currentTimeMillis();
        if ((now - sLastBtDumpProbeMs) < 1800L && sCachedBtDumpCodec.has("codecName")) {
            return sCachedBtDumpCodec;
        }
        sLastBtDumpProbeMs = now;
        JSONObject res = new JSONObject();
        try {
            // Check if any A2DP device is connected first
            AudioDeviceInfo btDev = findDevice(AudioManager.GET_DEVICES_OUTPUTS, AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, "");
            if (btDev == null) {
                sCachedBtDumpCodec = res;
                return res;
            }
            Process proc = new ProcessBuilder("dumpsys", "bluetooth_manager").redirectErrorStream(true).start();
            BufferedReader br = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8));
            String line;
            String lastCodecLine = null;
            String lastSelectableLine = null;
            boolean inMultiLineSelectable = false;
            Map<Integer, Integer> liveSelectableByCodec = new HashMap<>();
            int delayTenthMs = 0;
            Pattern pDelay = Pattern.compile("Delay Reporting:\\s*(\\d+)");
            while ((line = br.readLine()) != null) {
                String t = line.trim();
                if (t.equals("mCodecsSelectableCapabilities:")) {
                    inMultiLineSelectable = true;
                    liveSelectableByCodec.clear();
                    continue;
                }
                if (inMultiLineSelectable) {
                    if (t.startsWith("{codecName:") && t.contains("mCodecType:")) {
                        int capCt = extractIntRegex(t, "mCodecType:(\\d+)", -1);
                        Matcher ms = Pattern.compile("mSampleRate:0x([0-9a-fA-F]+)").matcher(t);
                        if (capCt >= 0 && ms.find()) {
                            try {
                                int mVal = Integer.parseInt(ms.group(1), 16);
                                liveSelectableByCodec.put(capCt, mVal);
                            } catch (Throwable ignored) {}
                        }
                        continue;
                    } else {
                        inMultiLineSelectable = false;
                    }
                }
                if (t.startsWith("mCodecConfig: {") && !t.contains("mCodecType:1000000")) {
                    lastCodecLine = t;
                } else if (t.contains("mCodecsSelectableCapabilities:[") && t.contains("mCodecType:")) {
                    lastSelectableLine = t;
                } else if (t.startsWith("Delay Reporting:")) {
                    Matcher md = pDelay.matcher(t);
                    if (md.find()) {
                        int d = Integer.parseInt(md.group(1));
                        if (d > 0) delayTenthMs = d;
                    }
                }
            }
            br.close();
            try { proc.waitFor(); } catch (Throwable ignored) {}

            if (lastCodecLine != null) {
                int ct = extractIntRegex(lastCodecLine, "mCodecType:(\\d+)", -1);
                int sr = extractIntRegex(lastCodecLine, "mSampleRate:0x[0-9a-fA-F]+\\((\\d+)\\)", 48000);
                int bps = extractIntRegex(lastCodecLine, "mBitsPerSample:0x[0-9a-fA-F]+\\((\\d+)\\)", 16);
                long spec1 = extractLongRegex(lastCodecLine, "mCodecSpecific1:(\\d+)", 0L);
                long spec3 = extractLongRegex(lastCodecLine, "mCodecSpecific3:(\\d+)", 0L);
                long spec4 = extractLongRegex(lastCodecLine, "mCodecSpecific4:(\\d+)", 0L);
                String rawName = extractStrRegex(lastCodecLine, "codecName:([^,}]+)", codecTypeName(ct));
                int selMask = 0;
                Integer liveSel = liveSelectableByCodec.get(ct);
                if (liveSel != null && liveSel > 0) {
                    selMask = liveSel;
                } else if (lastSelectableLine != null && ct >= 0) {
                    int sIdx = lastSelectableLine.indexOf("mCodecsSelectableCapabilities:[");
                    if (sIdx >= 0) {
                        String seg = lastSelectableLine.substring(sIdx);
                        Matcher ms = Pattern.compile("mCodecType:" + ct + ",[^}]*mSampleRate:0x([0-9a-fA-F]+)").matcher(seg);
                        if (ms.find()) {
                            try { selMask = Integer.parseInt(ms.group(1), 16); } catch (Throwable ignored) {}
                        }
                    }
                }

                boolean isUll = (ct == CODEC_APTX_ADAPTIVE && (spec1 == APTX_MODE_ULTRA_LOW_LATENCY
                        || (sGameModeEngaged && "ull".equals(sActiveLlTier))));
                boolean isLl = (ct == CODEC_APTX_ADAPTIVE && !isUll && (spec1 == APTX_MODE_LOW_LATENCY
                        || (sGameModeEngaged && "ll".equals(sActiveLlTier))));
                boolean isLossless = (ct == CODEC_APTX_ADAPTIVE && !isUll && !isLl
                        && (spec3 & 0x3000L) == 0x2000L && sr == 44100);
                String displayName = isUll ? "aptX Adaptive ULL"
                        : (isLl ? "aptX Adaptive LL"
                        : (isLossless ? "aptX Lossless"
                        : (rawName != null && !rawName.isEmpty() ? rawName : codecTypeName(ct))));

                res.put("deviceName", cleanShortDeviceName(btDev));
                res.put("address", btDev.getAddress() != null ? btDev.getAddress() : "");
                res.put("codecType", ct);
                res.put("codecName", displayName);
                res.put("sampleRate", sr);
                res.put("bitDepth", bps);
                res.put("selectableSampleRatesMask", selMask);
                if (delayTenthMs > 0) {
                    res.put("sinkDelayMs", delayTenthMs / 10);
                    sCachedLatencyMs = delayTenthMs / 10;
                }
            }
        } catch (Throwable ignored) {}
        sCachedBtDumpCodec = res;
        return res;
    }

    private static int extractIntRegex(String text, String pattern, int def) {
        try {
            Matcher m = Pattern.compile(pattern).matcher(text);
            if (m.find()) return Integer.parseInt(m.group(1));
        } catch (Throwable ignored) {}
        return def;
    }

    private static long extractLongRegex(String text, String pattern, long def) {
        try {
            Matcher m = Pattern.compile(pattern).matcher(text);
            if (m.find()) return Long.parseLong(m.group(1));
        } catch (Throwable ignored) {}
        return def;
    }

    private static String extractStrRegex(String text, String pattern, String def) {
        try {
            Matcher m = Pattern.compile(pattern).matcher(text);
            if (m.find()) return m.group(1).trim();
        } catch (Throwable ignored) {}
        return def;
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
            if (t == AudioDeviceInfo.TYPE_USB_DEVICE || t == AudioDeviceInfo.TYPE_USB_HEADSET) return d;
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
        } catch (Throwable ignored) { return -1; }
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
                if (addr != null && !addr.isEmpty() && addr.equalsIgnoreCase(d.getAddress())) return d;
                if (fallback == null) fallback = d;
            }
        }
        return fallback;
    }

    private static Object buildAudioDeviceAttributes(AudioDeviceInfo info) {
        try {
            Class<?> cls = Class.forName("android.media.AudioDeviceAttributes");
            return cls.getConstructor(AudioDeviceInfo.class).newInstance(info);
        } catch (Throwable ignored) { return null; }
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
        try { callMethod(sAudio, "setCommunicationDevice", new Class<?>[]{AudioDeviceInfo.class}, new Object[]{dev}); }
        catch (Throwable ignored) {}
    }

    private static void clearCommunicationDeviceSafe() {
        try { callNoArg(sAudio, "clearCommunicationDevice"); }
        catch (Throwable ignored) {}
    }

    private static String cleanShortDeviceName(AudioDeviceInfo d) {
        CharSequence pn = d.getProductName();
        String base = (pn != null && pn.length() > 0) ? pn.toString().trim() : "";
        switch (d.getType()) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "Built-in Speaker";
            case AudioDeviceInfo.TYPE_BUILTIN_EARPIECE: return "Earpiece";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP:
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO:
            case 26:
            case 27:
            case 30:
                return base.isEmpty() ? "Bluetooth LE Audio" : base;
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
                return base.isEmpty() ? "USB DAC" : base;
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
                return base.isEmpty() ? "Wired Headphones" : base;
            case AudioDeviceInfo.TYPE_HDMI: return "HDMI Audio";
            case 25: return "Wireless Display";
            default: return base.isEmpty() ? deviceTypeLabel(d.getType()) : base;
        }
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
                return (base.isEmpty() ? "LE Audio" : base) + (d.isSource() ? " Mic (LC3)" : " (LE Audio • LC3)");
            case 27:
                return (base.isEmpty() ? "LE Audio Speaker" : base) + " (LE Audio • LC3)";
            case 30:
                return (base.isEmpty() ? "LE Broadcast" : base) + " (Auracast • LC3)";
            case AudioDeviceInfo.TYPE_USB_DEVICE:
            case AudioDeviceInfo.TYPE_USB_HEADSET:
                return (base.isEmpty() ? "USB Audio" : base) + (d.isSource() ? " Mic (USB)" : " (USB DAC)");
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES:
                return base.isEmpty() ? "Wired Audio" : base;
            case AudioDeviceInfo.TYPE_HDMI: return "HDMI / DisplayPort Audio";
            case 25: return "Wireless Display (Miracast)";
            default: return base.isEmpty() ? deviceTypeLabel(d.getType()) : base;
        }
    }

    private static String deviceTypeLabel(int type) {
        switch (type) {
            case AudioDeviceInfo.TYPE_BUILTIN_SPEAKER: return "Speaker";
            case AudioDeviceInfo.TYPE_BUILTIN_MIC: return "Built-in Mic";
            case AudioDeviceInfo.TYPE_BLUETOOTH_A2DP: return "Bluetooth A2DP";
            case AudioDeviceInfo.TYPE_BLUETOOTH_SCO: return "Bluetooth SCO";
            case 26: return "Bluetooth LE Audio (LC3)";
            case 27: return "LE Audio Speaker (LC3)";
            case 30: return "LE Audio Broadcast (LC3)";
            case AudioDeviceInfo.TYPE_USB_HEADSET:
            case AudioDeviceInfo.TYPE_USB_DEVICE: return "USB Audio";
            case AudioDeviceInfo.TYPE_WIRED_HEADSET:
            case AudioDeviceInfo.TYPE_WIRED_HEADPHONES: return "Wired";
            case AudioDeviceInfo.TYPE_HDMI: return "HDMI";
            case 25: return "Wireless Display";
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
