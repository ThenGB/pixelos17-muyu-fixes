package com.muyu.audiorouter.daemon;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.AudioRecordingConfiguration;
import android.media.MediaRecorder;
import android.os.Handler;
import android.os.Looper;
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
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Privileged root/system Audio Routing Daemon for Muyu Audio Router.
 * Runs via app_process (zero Vector/LSPosed, zero metamodule, zero app injection).
 * Controls real Android 17 AudioPolicyManager routing:
 *  - Global Default Output Device (setPreferredDeviceForStrategy)
 *  - Global Default Mic Device (setPreferredDeviceForCapturePreset)
 *  - Output Sample Rate / Bit Depth / Bit-Perfect Mixer (setPreferredMixerAttributes)
 *  - Bluetooth A2DP Codec / Sample Rate / Bit Depth / Channel (BluetoothA2dp.setCodecConfigPreference)
 *  - Per-App Output, Mic & Format Profiles (dynamic active playback/recording/foreground enforcement)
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
    private static volatile BluetoothProfile sA2dpProxy;
    private static volatile JSONObject sConfig = new JSONObject();

    // Runtime effective tracking
    private static volatile String sLastAppliedAppOut = "";
    private static volatile String sLastAppliedAppIn = "";
    private static volatile String sActiveProfileStatus = "Default Profile";
    private static volatile String sLastError = "";

    public static void main(String[] args) {
        try {
            Looper.prepareMainLooper();
            sCtx = createSystemContext();
            if (sCtx == null) {
                Log.e(TAG, "Failed to obtain system Context");
                return;
            }
            sAudio = (AudioManager) sCtx.getSystemService(Context.AUDIO_SERVICE);
            connectBluetoothA2dp();
            loadConfig();

            // Apply saved global defaults on startup (persists across reboot!)
            new Handler(Looper.getMainLooper()).postDelayed(new Runnable() {
                @Override
                public void run() {
                    applyGlobalConfigSafe();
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

            // Start lightweight Per-App Audio Profile enforcer
            Thread watcherThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    runPerAppWatcher();
                }
            }, "MuyuAudioWatcher");
            watcherThread.setDaemon(true);
            watcherThread.start();

            Log.i(TAG, "MuyuAudioRouterd started on 127.0.0.1:" + PORT);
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
    // REAL ANDROID 17 AUDIO ROUTING, MIXER SAMPLE RATE & BLUETOOTH CODEC ENGINE
    // =========================================================================

    private static synchronized void applyGlobalConfigSafe() {
        try {
            JSONObject defOut = sConfig.optJSONObject("defaultOutput");
            JSONObject defIn = sConfig.optJSONObject("defaultInput");
            if (defOut != null) applyOutputProfile(defOut);
            if (defIn != null) applyInputProfile(defIn);
            sLastAppliedAppOut = "";
            sLastAppliedAppIn = "";
            sActiveProfileStatus = "Default Profile";
        } catch (Throwable t) {
            sLastError = String.valueOf(t);
            Log.e(TAG, "applyGlobalConfigSafe error", t);
        }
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
                // Auto: clear strategy overrides
                for (Object strat : strategies) {
                    if (isMediaOrCommStrategy(strat)) {
                        callMethod(sAudio, "removePreferredDeviceForStrategy",
                                new Class<?>[]{strat.getClass()}, new Object[]{strat});
                    }
                }
                clearCommunicationDeviceSafe();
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
                    // Also route communication output if speaker/BT/USB/wired
                    if (target.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER
                            || target.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_SCO
                            || target.getType() == AudioDeviceInfo.TYPE_USB_HEADSET
                            || target.getType() == AudioDeviceInfo.TYPE_WIRED_HEADSET
                            || target.getType() == 26 /* BLE_HEADSET */) {
                        setCommunicationDeviceSafe(target);
                    }
                    Log.i(TAG, "Applied preferred output: " + target.getProductName() + " (type=" + target.getType() + ")");

                    // Apply Sample Rate / Bit Depth / Codec settings to this output!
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
                // Built-in speaker may not expose custom mixer attributes; still try constructing directly
                Log.i(TAG, "No custom AudioMixerAttributes exposed for " + device.getProductName());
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
                if (beh != null && beh == mixerBehavior) score += 4;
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

            // If user picked aptX Lossless (btCodec == 100 special code), force 44.1kHz / 24-bit / Stereo!
            if (btCodec == 100) {
                resolvedType = CODEC_APTX_ADAPTIVE;
                if (srMask == 0) srMask = 1; // 44100
                if (bpsMask == 0) bpsMask = 2; // 24-bit
                if (chMask == 0) chMask = 2; // Stereo
            } else if (btCodec == 101) { // aptX Adaptive 96kHz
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
    // PER-APP PROFILE WATCHER (DYNAMIC OUTPUT & MIC ENFORCEMENT)
    // =========================================================================

    private static void runPerAppWatcher() {
        PackageManager pm = sCtx.getPackageManager();
        while (true) {
            try {
                Thread.sleep(750);
                JSONObject perApp = sConfig.optJSONObject("perApp");
                if (perApp == null || perApp.length() == 0) {
                    if (!sLastAppliedAppOut.isEmpty() || !sLastAppliedAppIn.isEmpty()) {
                        applyGlobalConfigSafe();
                    }
                    continue;
                }

                // 1. Check active recording apps first (for exact Per-App Mic routing!)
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
                            sActiveProfileStatus = "Per-App Mic: " + activeRecPkg;
                            Log.i(TAG, "Activated Per-App Mic profile for " + activeRecPkg);
                        }
                    }
                } else if (!sLastAppliedAppIn.isEmpty()) {
                    // Recording ended -> check if foreground app wants custom mic, else restore default!
                    String fgPkg = findForegroundProfiledPkg(pm, perApp);
                    if (fgPkg == null || !fgPkg.equals(sLastAppliedAppIn)) {
                        applyInputProfile(sConfig.optJSONObject("defaultInput"));
                        sLastAppliedAppIn = "";
                        sActiveProfileStatus = sLastAppliedAppOut.isEmpty()
                                ? "Default Profile" : ("Per-App Output: " + sLastAppliedAppOut);
                    }
                }

                // 2. Check active playback or foreground app (for Per-App Output & Sample Rate/Codec!)
                String activeOutPkg = findActiveProfiledPlaybackPkg(pm, perApp);
                if (activeOutPkg == null) {
                    activeOutPkg = findForegroundProfiledPkg(pm, perApp);
                }
                if (activeOutPkg != null) {
                    JSONObject appProf = perApp.optJSONObject(activeOutPkg);
                    if (appProf != null) {
                        if (!activeOutPkg.equals(sLastAppliedAppOut) && (appProf.optInt("outType", 0) > 0 || appProf.optInt("btCodec", -1) >= 0 || appProf.optInt("sampleRate", 0) > 0)) {
                            JSONObject outObj = new JSONObject();
                            JSONObject defOut = sConfig.optJSONObject("defaultOutput");
                            outObj.put("type", appProf.optInt("outType", 0) > 0 ? appProf.optInt("outType") : (defOut != null ? defOut.optInt("type", 0) : 0));
                            outObj.put("address", appProf.optInt("outType", 0) > 0 ? appProf.optString("outAddr", "") : (defOut != null ? defOut.optString("address", "") : ""));
                            outObj.put("sampleRate", appProf.optInt("sampleRate", 0));
                            outObj.put("bitDepth", appProf.optInt("bitDepth", 0));
                            outObj.put("btCodec", appProf.optInt("btCodec", -1));
                            applyOutputProfile(outObj);
                            sLastAppliedAppOut = activeOutPkg;
                            sActiveProfileStatus = "Per-App Profile: " + activeOutPkg;
                            Log.i(TAG, "Activated Per-App Output profile for " + activeOutPkg);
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
                    applyOutputProfile(sConfig.optJSONObject("defaultOutput"));
                    sLastAppliedAppOut = "";
                    sActiveProfileStatus = sLastAppliedAppIn.isEmpty() ? "Default Profile" : ("Per-App Mic: " + sLastAppliedAppIn);
                    Log.i(TAG, "Restored Global Default Output profile");
                }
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
            try (ServerSocket server = new ServerSocket(PORT, 16, InetAddress.getByName("127.0.0.1"))) {
                while (true) {
                    final Socket client = server.accept();
                    handleClient(client);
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
            if ("/status".equals(path)) {
                out.put("ok", true);
                out.put("activeStatus", sActiveProfileStatus);
                out.put("lastError", sLastError);
                out.put("config", sConfig);
                out.put("outputs", listDevicesJson(AudioManager.GET_DEVICES_OUTPUTS));
                out.put("inputs", listDevicesJson(AudioManager.GET_DEVICES_INPUTS));
                out.put("btCodecInfo", getLiveBluetoothCodecInfoJson());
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
                    saveConfigLocked();
                }
                out.put("ok", true);
            } else if ("/reset_all".equals(path) && "POST".equals(method)) {
                synchronized (AudioRouterDaemon.class) {
                    sConfig = createDefaultConfig();
                    saveConfigLocked();
                }
                applyGlobalConfigSafe();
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

    private static JSONArray listDevicesJson(int flags) {
        JSONArray arr = new JSONArray();
        if (sAudio == null) return arr;
        AudioDeviceInfo[] devs = sAudio.getDevices(flags);
        if (devs == null) return arr;
        for (AudioDeviceInfo d : devs) {
            int t = d.getType();
            // Skip internal non-user-facing virtual/telephony/FM nodes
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
                arr.put(o);
            } catch (Throwable ignored) {}
        }
        return arr;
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
            case 26: // BLE_HEADSET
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
            case 24: return 21; // ENCODING_PCM_24BIT_PACKED
            case 32: return 22; // ENCODING_PCM_32BIT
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
