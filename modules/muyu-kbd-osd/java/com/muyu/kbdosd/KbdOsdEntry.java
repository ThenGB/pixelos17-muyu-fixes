package com.muyu.kbdosd;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Application;
import android.app.Dialog;
import android.app.KeyguardManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.PorterDuffXfermode;
import android.graphics.RadialGradient;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.provider.Settings;
import android.text.TextUtils;
import android.util.DisplayMetrics;
import android.util.Log;
import android.util.TypedValue;
import android.view.Choreographer;
import android.view.Display;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.PathInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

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
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Pure-Zygisk Adaptive Monet Interactive Hardware-Keyboard HUD Overlay for com.android.systemui.
 * v1.1.0:
 *  - Authoritative Caps Lock state directly from EV_LED (never inverted)
 *  - Real-time VOLUME_CHANGED_ACTION + fallback adjustStreamVolume (volume always changes & updates live)
 *  - Fully interactive touch scrubbing on Volume & Brightness bars + tap Speaker icon to Mute/Unmute
 */
public final class KbdOsdEntry {
    private static final String TAG = "MuyuKbdOSD";

    // Event codes sent from Zygisk Root Companion over companion socket
    public static final int EVT_VOL_UP = 1;
    public static final int EVT_VOL_DOWN = 2;
    public static final int EVT_VOL_MUTE = 3;
    public static final int EVT_BRI_UP = 4;
    public static final int EVT_BRI_DOWN = 5;
    public static final int EVT_CAPS_ON = 6;
    public static final int EVT_CAPS_OFF = 7;

    // HUD Modes
    private static final int MODE_VOLUME = 1;
    private static final int MODE_BRIGHTNESS = 2;
    private static final int MODE_CAPS = 3;
    private static final int MODE_PEN = 4;

    // AOSP Gamma BrightnessUtils constants (1:1 with QS brightness slider)
    private static final float GAMMA_R = 0.5f;
    private static final float GAMMA_A = 0.17883277f;
    private static final float GAMMA_B = 0.28466892f;
    private static final float GAMMA_C = 0.55991073f;

    private static final long SUPPRESS_WINDOW_MS = 1400L;
    private static final long AUTO_HIDE_MS = 2100L;
    private static final long MIXER_AUTO_HIDE_MS = 5500L;
    private static final String ROUTER_DAEMON_URL = "http://127.0.0.1:47621";

    private static final AtomicBoolean sInstalled = new AtomicBoolean(false);
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static final ExecutorService sMixerIo = Executors.newFixedThreadPool(2);

    private static volatile Application sApp;
    private static volatile JSONObject sLastMixerJson = null;
    private static volatile long sLastKbdVolumeMs = 0L;
    private static volatile long sLastKbdBrightnessMs = 0L;
    private static volatile long sLastVolumeBroadcastMs = 0L;
    private static volatile int sActiveStream = AudioManager.STREAM_MUSIC;
    private static volatile boolean sVolumeHookReady = false;
    private static volatile int sVolumeHookAttempts = 0;

    private static OsdWindowController sHud;
    private static AudioSidebarController sSidebar;
    private static BtLowLatencyBridge sBtBridge;
    private static FocusPenOverlayController sPenOverlay;
    private static volatile Object sVolumeComponentRef = null;
    private static volatile Window sGuardedVolumeWindow = null;
    private static volatile View sGuardedVolumeDecor = null;
    private static volatile Object sVolumeDialogOwner = null;
    private static volatile Object sVolumeVisibilityInteractor = null;
    private static volatile long sLastSideTouchMs = 0L;

    public static void install(final Application app) {
        if (app == null) return;
        if (!sInstalled.compareAndSet(false, true)) return;
        sApp = app;

        sMain.post(new Runnable() {
            @Override
            public void run() {
                try {
                    sHud = new OsdWindowController(app);
                    sBtBridge = new BtLowLatencyBridge(app);
                    sBtBridge.start();
                    sSidebar = new AudioSidebarController(app);
                    sSidebar.start();
                    sPenOverlay = new FocusPenOverlayController(app);
                    sPenOverlay.start();
                    installBrightnessDialogSuppressor(app);
                    installBrightnessDisplayListener(app);
                    installVolumeChangeReceiver(app);
                    installPreviewReceiver(app);
                    scheduleVolumeCallbackHook();
                    Log.i(TAG, "Adaptive Keyboard OSD v2.14.0 (Focus Pen OSD + HyperOS Laser/Spotlight + Dual-Window Mixer) installed in " + app.getPackageName());
                } catch (Throwable t) {
                    Log.e(TAG, "Failed to install KbdOsdEntry", t);
                }
            }
        });
    }

    /**
     * Called from native companion reader thread whenever a hardware keyboard key or LED fires.
     */
    public static void onHardwareKey(final int eventCode) {
        final long now = SystemClock.uptimeMillis();
        if (eventCode == EVT_VOL_UP || eventCode == EVT_VOL_DOWN || eventCode == EVT_VOL_MUTE) {
            sLastKbdVolumeMs = now;
        } else if (eventCode == EVT_BRI_UP || eventCode == EVT_BRI_DOWN) {
            sLastKbdBrightnessMs = now;
        }

        sMain.post(new Runnable() {
            @Override
            public void run() {
                if (sHud == null || sApp == null) return;
                try {
                    switch (eventCode) {
                        case EVT_VOL_UP:
                        case EVT_VOL_DOWN:
                        case EVT_VOL_MUTE:
                            if (!sVolumeHookReady) tryInstallVolumeCallbackHook();
                            handleKeyboardVolumeKey(eventCode, now);
                            break;

                        case EVT_BRI_UP:
                        case EVT_BRI_DOWN:
                            // Show current brightness immediately at t=0ms so the subsequent OS step glides smoothly!
                            showLiveBrightnessHud();
                            sMain.postDelayed(new Runnable() {
                                @Override public void run() { showLiveBrightnessHud(); }
                            }, 55);
                            sMain.postDelayed(new Runnable() {
                                @Override public void run() { showLiveBrightnessHud(); }
                            }, 160);
                            break;

                        case EVT_CAPS_ON:
                            sHud.showCaps(true);
                            break;

                        case EVT_CAPS_OFF:
                            sHud.showCaps(false);
                            break;
                    }
                } catch (Throwable t) {
                    Log.w(TAG, "onHardwareKey error code=" + eventCode, t);
                }
            }
        });
    }

    private static void handleKeyboardVolumeKey(final int eventCode, final long eventTs) {
        final AudioManager am = (AudioManager) sApp.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;

        final int stream = resolveTargetAudioStream(am);
        sActiveStream = stream;
        final int volBefore = am.getStreamVolume(stream);
        final int maxVol = Math.max(1, am.getStreamMaxVolume(stream));
        final boolean muteBefore = am.isStreamMute(stream);

        // Immediately show current HUD so response feels instant, then verify/fallback if OS didn't step volume
        showLiveVolumeHud(stream);

        sMain.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (sApp == null || sHud == null) return;
                int volAfter = am.getStreamVolume(stream);
                boolean muteAfter = am.isStreamMute(stream);
                boolean broadcastSeen = (sLastVolumeBroadcastMs >= eventTs);

                if (!broadcastSeen && volAfter == volBefore && muteAfter == muteBefore) {
                    // Fallback: if an app or policy swallowed the key without stepping volume, step it directly!
                    boolean atBoundary = (eventCode == EVT_VOL_UP && volBefore >= maxVol)
                            || (eventCode == EVT_VOL_DOWN && volBefore <= 0);
                    if (!atBoundary) {
                        int dir = (eventCode == EVT_VOL_UP) ? AudioManager.ADJUST_RAISE
                                : (eventCode == EVT_VOL_DOWN) ? AudioManager.ADJUST_LOWER
                                : AudioManager.ADJUST_TOGGLE_MUTE;
                        try {
                            am.adjustStreamVolume(stream, dir, 0 /* NO FLAG_SHOW_UI */);
                            Log.i(TAG, "Applied direct volume fallback stream=" + stream + " dir=" + dir);
                        } catch (Throwable t) {
                            Log.w(TAG, "Fallback adjustStreamVolume failed", t);
                        }
                    }
                }
                showLiveVolumeHud(stream);
            }
        }, 85);

        // Catch slow Bluetooth AVRCP Absolute Volume updates
        sMain.postDelayed(new Runnable() {
            @Override public void run() { showLiveVolumeHud(sActiveStream); }
        }, 240);
    }

    private static int resolveTargetAudioStream(AudioManager am) {
        int mode = am.getMode();
        if (mode == AudioManager.MODE_IN_CALL || mode == AudioManager.MODE_IN_COMMUNICATION) {
            return AudioManager.STREAM_VOICE_CALL;
        }
        return AudioManager.STREAM_MUSIC;
    }

    private static void showLiveVolumeHud(int stream) {
        if (sApp == null || sHud == null) return;
        if (sHud.isDragging()) return;
        AudioManager am = (AudioManager) sApp.getSystemService(Context.AUDIO_SERVICE);
        if (am == null) return;

        sActiveStream = stream;
        int cur = am.getStreamVolume(stream);
        int max = am.getStreamMaxVolume(stream);
        if (max <= 0) max = 15;
        boolean muted = (cur <= 0) || am.isStreamMute(stream);
        float frac = muted ? 0f : Math.max(0f, Math.min(1f, (float) cur / (float) max));

        String title = streamDisplayTitle(am, stream);
        sHud.showSlider(MODE_VOLUME, title, frac, muted);
    }

    private static String streamDisplayTitle(AudioManager am, int stream) {
        if (stream == AudioManager.STREAM_VOICE_CALL) return "Call Volume";
        if (stream == AudioManager.STREAM_RING) return "Ring Volume";
        if (stream == AudioManager.STREAM_ALARM) return "Alarm Volume";
        if (stream == AudioManager.STREAM_NOTIFICATION) return "Notifications";
        // 1. Prefer live primary active playback device name from MuyuAudioRouterd
        JSONObject mixer = sLastMixerJson;
        if (mixer != null) {
            JSONArray actDevs = mixer.optJSONArray("activePlaybackDevices");
            if (actDevs != null && actDevs.length() > 0) {
                JSONObject primary = actDevs.optJSONObject(0);
                if (primary != null) {
                    String n = primary.optString("name", "");
                    if (!n.isEmpty()) {
                        return trimOsdTitle(n);
                    }
                }
            }
            JSONObject tel = mixer.optJSONObject("telemetry");
            if (tel != null) {
                String dn = tel.optString("activeDeviceName", "");
                if (!dn.isEmpty()) return trimOsdTitle(dn);
            }
        }
        // 2. Instant local fallback from AudioManager connected output devices
        String localDev = resolveLocalActiveDeviceName(am);
        return (localDev != null && !localDev.isEmpty()) ? trimOsdTitle(localDev) : "Built-in Speaker";
    }

    private static String trimOsdTitle(String name) {
        if (name == null) return "Volume";
        String s = name.trim();
        return s.length() > 22 ? (s.substring(0, 21) + "…") : s;
    }

    private static String resolveLocalActiveDeviceName(AudioManager am) {
        try {
            AudioDeviceInfo[] devs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            AudioDeviceInfo usb = null, bt = null, wired = null, spk = null;
            if (devs != null) {
                for (AudioDeviceInfo d : devs) {
                    int t = d.getType();
                    if (t == AudioDeviceInfo.TYPE_USB_DEVICE || t == AudioDeviceInfo.TYPE_USB_HEADSET) usb = d;
                    else if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP || t == 26 || t == 27) bt = d;
                    else if (t == AudioDeviceInfo.TYPE_WIRED_HEADSET || t == AudioDeviceInfo.TYPE_WIRED_HEADPHONES) wired = d;
                    else if (t == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) spk = d;
                }
            }
            AudioDeviceInfo pick = usb != null ? usb : (bt != null ? bt : (wired != null ? wired : spk));
            if (pick != null) {
                if (pick.getType() == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER) return "Built-in Speaker";
                if (pick.getType() == 25) return "Wireless Display";
                CharSequence pn = pick.getProductName();
                if (pn != null && pn.length() > 0) return pn.toString().trim();
                if (pick.getType() == AudioDeviceInfo.TYPE_USB_DEVICE || pick.getType() == AudioDeviceInfo.TYPE_USB_HEADSET) return "USB DAC";
                if (pick.getType() == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP) return "Bluetooth Audio";
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean isBluetoothAudioActive(AudioManager am) {
        try {
            if (am.isBluetoothA2dpOn()) return true;
            AudioDeviceInfo[] devs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS);
            if (devs != null) {
                for (AudioDeviceInfo d : devs) {
                    int t = d.getType();
                    if (t == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
                            || t == 26 /* TYPE_BLE_HEADSET */
                            || t == 27 /* TYPE_BLE_SPEAKER */) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {}
        return false;
    }

    private static void showLiveBrightnessHud() {
        if (sApp == null || sHud == null) return;
        if (sHud.isDragging()) return;
        float frac = readPerceptualBrightness(sApp);
        sHud.showSlider(MODE_BRIGHTNESS, "Brightness", frac, false);
    }

    private static float[] readBrightnessRange(Context ctx) {
        float[] out = new float[]{0f, 1f, -1f}; // min, max, cur
        try {
            DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            Display disp = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
            if (disp != null) {
                Method getInfo = findMethod(disp.getClass(), "getBrightnessInfo");
                if (getInfo != null) {
                    Object info = getInfo.invoke(disp);
                    if (info != null) {
                        out[0] = getFloatField(info, "brightnessMinimum", 0f);
                        out[1] = getFloatField(info, "brightnessMaximum", 1f);
                        out[2] = getFloatField(info, "brightness", -1f);
                    }
                }
            }
        } catch (Throwable ignored) {}
        return out;
    }

    private static float readPerceptualBrightness(Context ctx) {
        float[] r = readBrightnessRange(ctx);
        if (r[2] >= 0f && r[1] > r[0]) {
            return convertLinearToGammaFloat(r[2], r[0], r[1]);
        }
        try {
            int raw = Settings.System.getInt(ctx.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, 128);
            return Math.max(0f, Math.min(1f, raw / 255f));
        } catch (Throwable ignored) {}
        return 0.5f;
    }

    private static void applyPerceptualBrightness(Context ctx, float gammaFrac) {
        float clamped = Math.max(0f, Math.min(1f, gammaFrac));
        float[] r = readBrightnessRange(ctx);
        float min = r[0];
        float max = (r[1] > r[0]) ? r[1] : 1f;
        float linear = convertGammaToLinearFloat(clamped, min, max);

        try {
            DisplayManager dm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);
            if (dm != null) {
                Method setBri = findMethod(dm.getClass(), "setBrightness", int.class, float.class);
                if (setBri != null) {
                    setBri.invoke(dm, Display.DEFAULT_DISPLAY, linear);
                    return;
                }
            }
        } catch (Throwable t) {
            Log.w(TAG, "DisplayManager.setBrightness failed", t);
        }

        try {
            int raw = Math.max(1, Math.min(255, Math.round(clamped * 255f)));
            Settings.System.putInt(ctx.getContentResolver(), Settings.System.SCREEN_BRIGHTNESS, raw);
        } catch (Throwable ignored) {}
    }

    private static float convertLinearToGammaFloat(float val, float min, float max) {
        float norm = (val - min) / (max - min);
        if (norm <= 0f) return 0f;
        if (norm >= 1f) return 1f;
        float normalizedVal = norm * 12f;
        float ret;
        if (normalizedVal <= 1f) {
            ret = (float) Math.sqrt(normalizedVal) * GAMMA_R;
        } else {
            ret = GAMMA_A * (float) Math.log(normalizedVal - GAMMA_B) + GAMMA_C;
        }
        return Math.max(0f, Math.min(1f, ret));
    }

    private static float convertGammaToLinearFloat(float gamma, float min, float max) {
        float ret;
        if (gamma <= GAMMA_R) {
            ret = (gamma / GAMMA_R) * (gamma / GAMMA_R);
        } else {
            ret = (float) Math.exp((gamma - GAMMA_C) / GAMMA_A) + GAMMA_B;
        }
        float norm = Math.max(0f, Math.min(1f, ret / 12f));
        return min + norm * (max - min);
    }

    // =========================================================================
    // LIVE VOLUME BROADCAST RECEIVER & STOCK DIALOG SUPPRESSORS
    // =========================================================================

    private static void installBrightnessDisplayListener(Application app) {
        try {
            DisplayManager dm = (DisplayManager) app.getSystemService(Context.DISPLAY_SERVICE);
            if (dm != null) {
                dm.registerDisplayListener(new DisplayManager.DisplayListener() {
                    @Override public void onDisplayAdded(int displayId) {}
                    @Override public void onDisplayRemoved(int displayId) {}
                    @Override
                    public void onDisplayChanged(int displayId) {
                        if (displayId != Display.DEFAULT_DISPLAY || sHud == null) return;
                        long now = SystemClock.uptimeMillis();
                        if ((now - sLastKbdBrightnessMs) < SUPPRESS_WINDOW_MS || sHud.isShowingMode(MODE_BRIGHTNESS)) {
                            showLiveBrightnessHud();
                        }
                    }
                }, sMain);
            }
        } catch (Throwable t) {
            Log.w(TAG, "installBrightnessDisplayListener warning", t);
        }
    }

    private static void installVolumeChangeReceiver(Application app) {
        IntentFilter filter = new IntentFilter();
        filter.addAction("android.media.VOLUME_CHANGED_ACTION");
        filter.addAction("android.media.STREAM_MUTE_CHANGED_ACTION");

        BroadcastReceiver br = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (intent == null || sHud == null) return;
                long now = SystemClock.uptimeMillis();
                sLastVolumeBroadcastMs = now;
                if (sSidebar != null) sSidebar.syncMasterVolumeLive();

                // Only update HUD if triggered by keyboard recently OR our Volume HUD is already open!
                boolean kbdRecent = (now - sLastKbdVolumeMs) < SUPPRESS_WINDOW_MS;
                boolean hudOpenOnVol = sHud.isShowingMode(MODE_VOLUME);
                if (!kbdRecent && !hudOpenOnVol) {
                    if (sHud.isSysDockShowing()) {
                        sHud.onStockVolumeDialogTouched();
                        sHud.syncMasterSeekBarFromSystem();
                    }
                    return;
                }

                int stream = intent.getIntExtra("android.media.EXTRA_VOLUME_STREAM_TYPE", sActiveStream);
                if (stream >= 0) {
                    showLiveVolumeHud(stream);
                }
            }
        };
        registerReceiverSafe(app, br, filter, null);
    }

    private static void installBrightnessDialogSuppressor(Application app) {
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override
            public void onActivityCreated(Activity activity, Bundle savedInstanceState) {
                if (activity == null) return;
                if (activity.getClass().getName().endsWith("BrightnessDialog")) {
                    long age = SystemClock.uptimeMillis() - sLastKbdBrightnessMs;
                    if (age >= 0 && age < SUPPRESS_WINDOW_MS) {
                        try {
                            Window w = activity.getWindow();
                            if (w != null) {
                                WindowManager.LayoutParams lp = w.getAttributes();
                                lp.alpha = 0f;
                                w.setAttributes(lp);
                            }
                            activity.finish();
                            activity.overridePendingTransition(0, 0);
                            Log.i(TAG, "Suppressed stock BrightnessDialog for keyboard key");
                        } catch (Throwable t) {
                            Log.w(TAG, "Failed suppressing BrightnessDialog", t);
                        }
                    }
                }
            }
            @Override public void onActivityStarted(Activity a) {}
            @Override public void onActivityResumed(Activity a) {}
            @Override public void onActivityPaused(Activity a) {}
            @Override public void onActivityStopped(Activity a) {}
            @Override public void onActivitySaveInstanceState(Activity a, Bundle b) {}
            @Override public void onActivityDestroyed(Activity a) {}
        });
    }

    private static void scheduleVolumeCallbackHook() {
        sMain.postDelayed(new Runnable() {
            @Override
            public void run() {
                if (tryInstallVolumeCallbackHook()) return;
                if (sVolumeHookAttempts++ < 25) {
                    sMain.postDelayed(this, 600);
                }
            }
        }, 500);
    }

    @SuppressWarnings("unchecked")
    private static boolean tryInstallVolumeCallbackHook() {
        try {
            if (sApp == null) return false;
            Object servicesRef = getFieldValue(sApp, "mServices");
            Object[] services = null;
            if (servicesRef instanceof AtomicReference) {
                Object inner = ((AtomicReference<?>) servicesRef).get();
                if (inner instanceof Object[]) services = (Object[]) inner;
            } else if (servicesRef instanceof Object[]) {
                services = (Object[]) servicesRef;
            }
            if (services == null || services.length == 0) return false;

            Object volumeUi = null;
            for (Object svc : services) {
                if (svc != null && svc.getClass().getName().endsWith("VolumeUI")) {
                    volumeUi = svc;
                    break;
                }
            }
            if (volumeUi == null) return false;

            Object volComp = getFieldValue(volumeUi, "mVolumeComponent");
            if (volComp == null) return false;
            sVolumeComponentRef = volComp;
            ensureStockVolumeWindowGuard();
            Object controller = getFieldValue(volComp, "mController");
            if (controller == null) return false;
            Object callbacksHolder = getFieldValue(controller, "mCallbacks");
            if (callbacksHolder == null) return false;
            Object mapObj = getFieldValue(callbacksHolder, "mCallbackMap");
            if (!(mapObj instanceof Map)) return false;

            Map<Object, Object> cbMap = (Map<Object, Object>) mapObj;
            if (cbMap.isEmpty()) return false;

            ClassLoader cl = sApp.getClassLoader();
            Class<?> cbInterface = cl.loadClass("com.android.systemui.plugins.VolumeDialogController$Callbacks");

            List<Map.Entry<Object, Object>> snapshot = new ArrayList<Map.Entry<Object, Object>>(cbMap.entrySet());
            int wrapped = 0;
            for (Map.Entry<Object, Object> entry : snapshot) {
                final Object origCb = entry.getKey();
                final Object handler = entry.getValue();
                if (origCb == null || Proxy.isProxyClass(origCb.getClass())) {
                    wrapped++;
                    continue;
                }
                if (!cbInterface.isInstance(origCb)) continue;

                Object proxy = Proxy.newProxyInstance(cl, new Class<?>[]{cbInterface}, new InvocationHandler() {
                    @Override
                    public Object invoke(Object p, Method method, Object[] args) throws Throwable {
                        String mname = method.getName();
                        // Suppress ONLY stock VolumeDialog showing when triggered by keyboard;
                        // keep onVolumeChangedFromKey & onStateChanged intact so AudioService stays happy!
                        if ("onShowRequested".equals(mname)) {
                            long age = SystemClock.uptimeMillis() - sLastKbdVolumeMs;
                            if (age >= 0 && age < SUPPRESS_WINDOW_MS) {
                                return null;
                            }
                            // Normal system volume button pressed -> show side-attached expand handle alongside stock panel!
                            sMain.post(new Runnable() {
                                @Override public void run() {
                                    ensureStockVolumeWindowGuard();
                                    if (sHud != null) sHud.showSystemVolumeMixerDock();
                                }
                            });
                            final int[] guardDelays = new int[]{40, 140, 320};
                            for (int d : guardDelays) {
                                sMain.postDelayed(new Runnable() {
                                    @Override public void run() {
                                        ensureStockVolumeWindowGuard();
                                    }
                                }, d);
                            }
                        } else if ("onDismissRequested".equals(mname)) {
                            if (sHud != null && sHud.shouldKeepStockVolumeAlive()) {
                                int reason = (args != null && args.length > 0 && args[0] instanceof Integer)
                                        ? (Integer) args[0] : -1;
                                if (reason == 1 /* DISMISS_REASON_TOUCH_OUTSIDE */ || reason == 3 /* TIMEOUT */) {
                                    keepStockVolumeDialogAlive();
                                    return null;
                                }
                            }
                            sMain.post(new Runnable() {
                                @Override public void run() {
                                    if (sHud != null) sHud.dismissFromStockVolume();
                                }
                            });
                        }
                        if (args == null) return method.invoke(origCb);
                        return method.invoke(origCb, args);
                    }
                });
                cbMap.remove(origCb);
                cbMap.put(proxy, handler);
                wrapped++;
            }

            if (wrapped > 0) {
                sVolumeHookReady = true;
                Log.i(TAG, "Hooked VolumeDialogController$Callbacks (wrapped=" + wrapped + ")");
                return true;
            }
        } catch (Throwable t) {
            Log.w(TAG, "tryInstallVolumeCallbackHook error", t);
        }
        return false;
    }

    /**
     * Directly binds to PixelOS 17's live VolumeDialog Window, DecorView attach lifecycle,
     * and VolumeDialogVisibilityInteractor (resetDismissTimeout / dismissDialog) as well as
     * legacy VolumeDialogImpl (rescheduleTimeoutH / dismissH).
     * Guarantees 100% locked-together show/keep-alive/dismiss between the stock Volume Slider
     * and our side-attached Expandable Per-App Mixer!
     */
    private static void ensureStockVolumeWindowGuard() {
        try {
            final Window win = findVolumeDialogWindowFromWmg();
            final Window targetWin = (win != null) ? win
                    : (sVolumeComponentRef != null ? findWindowDeep(sVolumeComponentRef, 0, new java.util.HashSet<Integer>()) : null);
            if (targetWin == null) return;

            final View decor = targetWin.peekDecorView();
            if (targetWin == sGuardedVolumeWindow && decor == sGuardedVolumeDecor && sVolumeVisibilityInteractor != null) {
                return;
            }

            final Window.Callback curCb = targetWin.getCallback();
            if (curCb != null && !Proxy.isProxyClass(curCb.getClass())) {
                sVolumeDialogOwner = curCb;
                Object interactor = extractVisibilityInteractor(curCb);
                if (interactor != null) {
                    sVolumeVisibilityInteractor = interactor;
                }

                final Window.Callback origCb = curCb;
                Window.Callback wrapped = (Window.Callback) Proxy.newProxyInstance(
                        Window.Callback.class.getClassLoader(),
                        new Class<?>[]{Window.Callback.class},
                        new InvocationHandler() {
                            @Override
                            public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
                                String mname = method.getName();
                                if ("dispatchTouchEvent".equals(mname)
                                        && args != null && args.length == 1 && args[0] instanceof MotionEvent) {
                                    MotionEvent ev = (MotionEvent) args[0];
                                    int act = ev.getActionMasked();
                                    if (act == MotionEvent.ACTION_OUTSIDE && sHud != null && sHud.isSysDockShowing()) {
                                        // Only swallow ACTION_OUTSIDE if touch landed inside our expandable bar/dock
                                        // or a slider drag/touch just started on our overlay!
                                        boolean onOurBar = sHud.containsScreenPoint(ev.getRawX(), ev.getRawY())
                                                || sHud.isDragging()
                                                || (SystemClock.uptimeMillis() - sLastSideTouchMs) < 260L;
                                        if (onOurBar) {
                                            sLastSideTouchMs = SystemClock.uptimeMillis();
                                            keepStockVolumeDialogAlive();
                                            return Boolean.TRUE;
                                        }
                                        // User tapped outside BOTH windows -> close BOTH together simultaneously!
                                        sHud.dismissFromStockVolume();
                                    } else if (act != MotionEvent.ACTION_OUTSIDE && sHud != null && sHud.isSysDockShowing()) {
                                        // User is interacting with SystemUI's stock Volume Slider -> keep our dock alive too!
                                        sHud.onStockVolumeDialogTouched();
                                    }
                                } else if ("onDetachedFromWindow".equals(mname)) {
                                    if (targetWin == sGuardedVolumeWindow) {
                                        sGuardedVolumeWindow = null;
                                        sGuardedVolumeDecor = null;
                                    }
                                    sMain.post(new Runnable() {
                                        @Override public void run() {
                                            if (sHud != null) sHud.dismissFromStockVolume();
                                        }
                                    });
                                }
                                if (args == null) return method.invoke(origCb);
                                return method.invoke(origCb, args);
                            }
                        });
                targetWin.setCallback(wrapped);
            }

            if (decor != null && decor != sGuardedVolumeDecor) {
                sGuardedVolumeDecor = decor;
                decor.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                    @Override public void onViewAttachedToWindow(View v) {}
                    @Override
                    public void onViewDetachedFromWindow(View v) {
                        if (v == sGuardedVolumeDecor) {
                            sGuardedVolumeDecor = null;
                            if (targetWin == sGuardedVolumeWindow) sGuardedVolumeWindow = null;
                        }
                        sMain.post(new Runnable() {
                            @Override public void run() {
                                if (sHud != null) sHud.dismissFromStockVolume();
                            }
                        });
                    }
                });
            }

            sGuardedVolumeWindow = targetWin;
            Log.i(TAG, "Bound unified lifecycle guard to stock VolumeDialog (owner="
                    + (sVolumeDialogOwner != null ? sVolumeDialogOwner.getClass().getSimpleName() : "unknown")
                    + ", interactor="
                    + (sVolumeVisibilityInteractor != null ? sVolumeVisibilityInteractor.getClass().getSimpleName() : "none")
                    + ")");
        } catch (Throwable t) {
            Log.w(TAG, "ensureStockVolumeWindowGuard warning", t);
        }
    }

    private static Object extractVisibilityInteractor(Object dialogObj) {
        if (dialogObj == null) return null;
        try {
            Object v = getFieldValue(dialogObj, "visibilityInteractor");
            if (v != null && findMethod(v.getClass(), "resetDismissTimeout") != null) return v;
            v = getFieldValue(dialogObj, "dialogVisibilityInteractor");
            if (v != null && findMethod(v.getClass(), "resetDismissTimeout") != null) return v;
            Class<?> c = dialogObj.getClass();
            while (c != null && !c.getName().startsWith("java.")) {
                for (Field f : c.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
                    f.setAccessible(true);
                    Object val = f.get(dialogObj);
                    if (val != null && findMethod(val.getClass(), "resetDismissTimeout") != null) {
                        return val;
                    }
                }
                c = c.getSuperclass();
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static boolean isStockVolumeWindowGuarded() {
        return sGuardedVolumeWindow != null && sGuardedVolumeDecor != null && sGuardedVolumeDecor.isAttachedToWindow();
    }

    private static Window findVolumeDialogWindowFromWmg() {
        try {
            Class<?> wmgCls = Class.forName("android.view.WindowManagerGlobal");
            Object wmg = wmgCls.getMethod("getInstance").invoke(null);
            Object viewsObj = getFieldValue(wmg, "mViews");
            Object paramsObj = getFieldValue(wmg, "mParams");
            if (viewsObj instanceof List && paramsObj instanceof List) {
                List<?> views = (List<?>) viewsObj;
                List<?> params = (List<?>) paramsObj;
                int n = Math.min(views.size(), params.size());
                for (int i = n - 1; i >= 0; i--) {
                    Object lp = params.get(i);
                    if (lp instanceof WindowManager.LayoutParams) {
                        CharSequence title = ((WindowManager.LayoutParams) lp).getTitle();
                        if (title != null && title.toString().contains("VolumeDialog")) {
                            Object v = views.get(i);
                            if (v instanceof View && !((View) v).isAttachedToWindow()) continue;
                            Object w = getFieldValue(v, "mWindow");
                            if (w instanceof Window) return (Window) w;
                        }
                    }
                }
            }
        } catch (Throwable ignored) {}
        return null;
    }

    private static Window findWindowDeep(Object obj, int depth, java.util.Set<Integer> visited) {
        if (obj == null || depth > 4) return null;
        int id = System.identityHashCode(obj);
        if (!visited.add(id)) return null;
        if (obj instanceof Window) return (Window) obj;
        if (obj instanceof Dialog) {
            Window w = ((Dialog) obj).getWindow();
            if (w != null) return w;
        }
        String cn = obj.getClass().getName();
        if (cn.startsWith("java.") || cn.startsWith("android.os.") || cn.startsWith("android.content.")) {
            return null;
        }
        if (findMethod(obj.getClass(), "resetDismissTimeout") != null) {
            sVolumeVisibilityInteractor = obj;
        } else if (findMethod(obj.getClass(), "rescheduleTimeoutH") != null) {
            sVolumeDialogOwner = obj;
        }
        Class<?> c = obj.getClass();
        while (c != null && !c.getName().startsWith("java.")) {
            try {
                for (Field f : c.getDeclaredFields()) {
                    if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
                    if (f.getType().isPrimitive()) continue;
                    String fn = f.getName().toLowerCase(java.util.Locale.US);
                    if (depth == 0 || fn.contains("dialog") || fn.contains("window")
                            || fn.contains("delegate") || fn.contains("controller")
                            || fn.contains("plugin") || fn.contains("view") || fn.contains("ui")
                            || fn.contains("visibility") || fn.contains("interactor")) {
                        f.setAccessible(true);
                        Object val = f.get(obj);
                        if (val != null) {
                            Window found = findWindowDeep(val, depth + 1, visited);
                            if (found != null) return found;
                        }
                    }
                }
            } catch (Throwable ignored) {}
            c = c.getSuperclass();
        }
        return null;
    }

    private static void keepStockVolumeDialogAlive() {
        sMain.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Object interactor = sVolumeVisibilityInteractor;
                    if (interactor == null && sVolumeDialogOwner != null) {
                        interactor = extractVisibilityInteractor(sVolumeDialogOwner);
                        if (interactor != null) sVolumeVisibilityInteractor = interactor;
                    }
                    if (interactor != null) {
                        Method reset = findMethod(interactor.getClass(), "resetDismissTimeout");
                        if (reset != null) {
                            reset.invoke(interactor);
                            return;
                        }
                    }
                    Object owner = sVolumeDialogOwner;
                    if (owner == null && sVolumeComponentRef != null) {
                        owner = getFieldValue(sVolumeComponentRef, "mDialog");
                    }
                    if (owner == null) return;
                    Method resched = findMethod(owner.getClass(), "rescheduleTimeoutH");
                    if (resched != null) resched.invoke(owner);
                } catch (Throwable ignored) {}
            }
        });
    }

    private static void dismissStockVolumeDialog(final int reason) {
        sMain.post(new Runnable() {
            @Override
            public void run() {
                try {
                    Object interactor = sVolumeVisibilityInteractor;
                    if (interactor != null) {
                        Method dis = findMethod(interactor.getClass(), "dismissDialog", int.class);
                        if (dis != null) {
                            dis.invoke(interactor, reason);
                            return;
                        }
                    }
                    Object owner = sVolumeDialogOwner;
                    if (owner != null) {
                        Method disH = findMethod(owner.getClass(), "dismissH", int.class);
                        if (disH != null) {
                            disH.invoke(owner, reason);
                            return;
                        }
                        if (owner instanceof Dialog) {
                            ((Dialog) owner).dismiss();
                        }
                    }
                } catch (Throwable ignored) {}
            }
        });
    }

    private static void installPreviewReceiver(Application app) {
        IntentFilter f = new IntentFilter("com.muyu.kbdosd.PREVIEW");
        BroadcastReceiver br = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent intent) {
                if (sHud == null || intent == null) return;
                String mode = intent.getStringExtra("mode");
                int val = intent.getIntExtra("value", 65);
                boolean muted = intent.getBooleanExtra("muted", false);
                boolean state = intent.getBooleanExtra("state", true);
                String title = intent.getStringExtra("title");
                if ("vol".equals(mode)) {
                    sHud.showSlider(MODE_VOLUME, title != null ? title : "Bluetooth Audio",
                            Math.max(0f, Math.min(1f, val / 100f)), muted);
                } else if ("mixer".equals(mode)) {
                    sHud.showSlider(MODE_VOLUME, title != null ? title : "Bluetooth Audio",
                            Math.max(0f, Math.min(1f, val / 100f)), muted);
                    sHud.openMixerExpanded();
                } else if ("sysdock".equals(mode)) {
                    sHud.showSystemVolumeMixerDock();
                } else if ("sysdock_open".equals(mode)) {
                    sHud.showSystemVolumeMixerDock();
                    sHud.openMixerExpanded();
                } else if ("sysdock_picker".equals(mode)) {
                    sHud.showSystemVolumeMixerDock();
                    sHud.openMixerExpanded();
                    sMain.postDelayed(new Runnable() {
                        @Override public void run() {
                            if (sHud != null) sHud.openDefaultDevicePickerPreview();
                        }
                    }, 350);
                } else if ("bri".equals(mode)) {
                    sHud.showSlider(MODE_BRIGHTNESS, title != null ? title : "Brightness",
                            Math.max(0f, Math.min(1f, val / 100f)), false);
                } else if ("caps".equals(mode)) {
                    sHud.showCaps(state);
                } else if ("sb_refresh".equals(mode)) {
                    if (sSidebar != null) sSidebar.pollOnceNow();
                } else if ("sidebar_open".equals(mode)) {
                    if (sSidebar != null) sSidebar.openSidebar();
                } else if ("sidebar_picker".equals(mode)) {
                    if (sSidebar != null) sSidebar.openSidebarWithDevicePicker();
                } else if ("sidebar_close".equals(mode)) {
                    if (sSidebar != null) sSidebar.closeSidebar();
                } else if ("hide".equals(mode)) {
                    sHud.hideNow();
                }
            }
        };
        registerReceiverSafe(app, br, f, "android.permission.DUMP");
    }

    private static void registerReceiverSafe(Application app, BroadcastReceiver br,
                                             IntentFilter f, String perm) {
        try {
            Method reg5 = findMethod(app.getClass(), "registerReceiver",
                    BroadcastReceiver.class, IntentFilter.class, String.class, Handler.class, int.class);
            if (reg5 != null) {
                reg5.invoke(app, br, f, perm, sMain, 2 /* RECEIVER_EXPORTED */);
                return;
            }
        } catch (Throwable ignored) {}
        try {
            if (perm != null) app.registerReceiver(br, f, perm, sMain);
            else app.registerReceiver(br, f);
        } catch (Throwable t) {
            Log.w(TAG, "registerReceiver fallback failed", t);
        }
    }

    // =========================================================================
    // INTERACTIVE TOUCH-ENABLED FLOATING WINDOW CONTROLLER & MONET HUD VIEW
    // =========================================================================

    private interface TouchCallback {
        void onTouchStarted();
        void onTouchEnded();
        void onScrubSlider(int mode, float frac);
        void onToggleMute();
        void onToggleMixer();
        void onCapsTap();
    }

    private static final class OsdWindowController implements TouchCallback {
        private final Context mCtx;
        private final WindowManager mWm;
        private final LinearLayout mRoot;
        private final FrameLayout mMixerWinRoot;
        private final FrameLayout mMixerHost;
        private final LinearLayout mMixerCard;
        private final LinearLayout mDevicePopupCard;
        private final LinearLayout mSecondaryDevBar;
        private final LinearLayout mBottomRow;
        private final OsdPillView mPill;
        private final TextView mMixerChip;
        private final WindowManager.LayoutParams mLp;
        private final WindowManager.LayoutParams mMixerLp;
        private boolean mAttached = false;
        private boolean mMixerAttached = false;
        private boolean mShowing = false;
        private boolean mEntering = false;
        private boolean mDragging = false;
        private boolean mMixerExpanded = false;
        private boolean mSysDockOnly = false;
        private boolean mCurrentAnchorSide = false;
        private int mMixerAnimGen = 0;
        private String mLastMixerCardSig = "";
        private int mLastAppliedVolIndex = -1;
        private ThickPillSliderView mPrimaryMasterSeekBar = null;
        private TextView mPrimaryMasterPctTv = null;

        private final Runnable mHideRunnable = new Runnable() {
            @Override
            public void run() {
                if (mDragging) return;
                stopStockKeepAlive();
                if (mSysDockOnly) {
                    // Dismiss BOTH stock VolumeDialog and our side-attached expandable bar TOGETHER!
                    dismissStockVolumeDialog(3 /* DISMISS_REASON_TIMEOUT */);
                }
                animateHide();
            }
        };

        /**
         * Periodic 1000ms heartbeat calling PixelOS 17 VolumeDialogVisibilityInteractor.resetDismissTimeout()
         * while our side-attached expandable bar / dropdown / slider is open or being dragged.
         * Guarantees the stock Volume Slider NEVER disappears early while interacting with our bar!
         */
        private final Runnable mStockKeepAliveRunnable = new Runnable() {
            @Override
            public void run() {
                if (!mSysDockOnly || !mShowing || !mAttached) return;
                if (mMixerExpanded || mDragging || mDevicePopupCard.getVisibility() == View.VISIBLE) {
                    ensureStockVolumeWindowGuard();
                    keepStockVolumeDialogAlive();
                    sMain.postDelayed(this, 1000L);
                }
            }
        };

        private void startStockKeepAlive() {
            sMain.removeCallbacks(mStockKeepAliveRunnable);
            if (mSysDockOnly && mShowing) {
                keepStockVolumeDialogAlive();
                sMain.postDelayed(mStockKeepAliveRunnable, 1000L);
            }
        }

        private void stopStockKeepAlive() {
            sMain.removeCallbacks(mStockKeepAliveRunnable);
        }

        OsdWindowController(Context ctx) {
            mCtx = ctx;
            mWm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);

            mRoot = new LinearLayout(ctx) {
                @Override
                public boolean dispatchTouchEvent(MotionEvent ev) {
                    if (mSysDockOnly) {
                        sLastSideTouchMs = SystemClock.uptimeMillis();
                        ensureStockVolumeWindowGuard();
                        keepStockVolumeDialogAlive();
                        if (mMixerExpanded && !mDragging) {
                            resetAutoHide(mDevicePopupCard.getVisibility() == View.VISIBLE
                                    ? (MIXER_AUTO_HIDE_MS * 2) : MIXER_AUTO_HIDE_MS);
                        }
                    }
                    return super.dispatchTouchEvent(ev);
                }
            };
            mRoot.setOrientation(LinearLayout.VERTICAL);
            mRoot.setGravity(Gravity.CENTER_HORIZONTAL);
            int pad = dp(ctx, 10);
            mRoot.setPadding(pad, pad, pad, pad);
            mRoot.setClipChildren(false);
            mRoot.setClipToPadding(false);

            // 1. Decoupled Expandable Mixer Window (zero layout resize/shift on anchor pill or side toggle!)
            mMixerWinRoot = new FrameLayout(ctx) {
                @Override
                public boolean dispatchTouchEvent(MotionEvent ev) {
                    if (mSysDockOnly) {
                        sLastSideTouchMs = SystemClock.uptimeMillis();
                        ensureStockVolumeWindowGuard();
                        keepStockVolumeDialogAlive();
                        if (mMixerExpanded && !mDragging) {
                            resetAutoHide(mDevicePopupCard.getVisibility() == View.VISIBLE
                                    ? (MIXER_AUTO_HIDE_MS * 2) : MIXER_AUTO_HIDE_MS);
                        }
                    }
                    return super.dispatchTouchEvent(ev);
                }
            };
            mMixerWinRoot.setPadding(pad, pad, pad, pad);
            mMixerWinRoot.setClipChildren(false);
            mMixerWinRoot.setClipToPadding(false);

            mMixerHost = new FrameLayout(ctx);
            mMixerHost.setClipChildren(false);
            mMixerHost.setClipToPadding(false);

            mMixerCard = new LinearLayout(ctx);
            mMixerCard.setOrientation(LinearLayout.VERTICAL);
            mMixerHost.addView(mMixerCard, new FrameLayout.LayoutParams(
                    dp(ctx, 376), ViewGroup.LayoutParams.WRAP_CONTENT));

            mDevicePopupCard = new LinearLayout(ctx);
            mDevicePopupCard.setOrientation(LinearLayout.VERTICAL);
            mDevicePopupCard.setVisibility(View.GONE);
            mDevicePopupCard.setClickable(true);
            FrameLayout.LayoutParams popLp = new FrameLayout.LayoutParams(
                    dp(ctx, 376), ViewGroup.LayoutParams.WRAP_CONTENT);
            popLp.gravity = Gravity.CENTER;
            mMixerHost.addView(mDevicePopupCard, popLp);

            mMixerWinRoot.addView(mMixerHost, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            // 1b. Compact Secondary Active Playback Device Slider (auto-appears when 2+ devices play simultaneously!)
            mSecondaryDevBar = new LinearLayout(ctx);
            mSecondaryDevBar.setOrientation(LinearLayout.VERTICAL);
            mSecondaryDevBar.setVisibility(View.GONE);
            LinearLayout.LayoutParams sdLp = new LinearLayout.LayoutParams(
                    dp(ctx, 376), ViewGroup.LayoutParams.WRAP_CONTENT);
            sdLp.setMargins(0, 0, 0, dp(ctx, 8));
            mRoot.addView(mSecondaryDevBar, sdLp);

            // 2. Bottom/Side Anchor Row: Main Primary OSD Pill (Keyboard OSD) + Mixer / Side-Expand Toggle Chip
            mBottomRow = new LinearLayout(ctx);
            mBottomRow.setOrientation(LinearLayout.HORIZONTAL);
            mBottomRow.setGravity(Gravity.CENTER_VERTICAL);
            mBottomRow.setClipChildren(false);
            mBottomRow.setClipToPadding(false);

            mPill = new OsdPillView(ctx, this);
            mBottomRow.addView(mPill, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            mMixerChip = new TextView(ctx);
            mMixerChip.setText("Mixer");
            mMixerChip.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            mMixerChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            mMixerChip.setGravity(Gravity.CENTER);
            mMixerChip.setPadding(dp(ctx, 15), dp(ctx, 12), dp(ctx, 15), dp(ctx, 12));
            mMixerChip.setVisibility(View.GONE);
            LinearLayout.LayoutParams chipLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            chipLp.setMargins(dp(ctx, 10), 0, 0, 0);
            mMixerChip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    if (mMixerExpanded) {
                        collapseMixer();
                    } else {
                        openMixerExpanded();
                    }
                }
            });
            mBottomRow.addView(mMixerChip, chipLp);
            mRoot.addView(mBottomRow, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;

            mLp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    2020 /* TYPE_VOLUME_OVERLAY */,
                    flags,
                    PixelFormat.TRANSLUCENT);
            mLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            mLp.y = dp(ctx, 84);
            mLp.setTitle("MuyuKeyboardOSD");

            mMixerLp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    2020 /* TYPE_VOLUME_OVERLAY */,
                    flags,
                    PixelFormat.TRANSLUCENT);
            mMixerLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
            mMixerLp.x = 0;
            mMixerLp.y = dp(ctx, 170);
            mMixerLp.setTitle("MuyuMixerPanel");
        }

        private void applyWindowAnchorMode(boolean sideAttached) {
            if (mCurrentAnchorSide == sideAttached) return;
            mCurrentAnchorSide = sideAttached;
            LinearLayout.LayoutParams chipLp = (LinearLayout.LayoutParams) mMixerChip.getLayoutParams();
            if (sideAttached) {
                // Integrated flush to the LEFT of PixelOS stock right-side VolumeDialog!
                mRoot.setOrientation(LinearLayout.HORIZONTAL);
                mRoot.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
                chipLp.setMargins(0, 0, 0, 0);
                mLp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
                mLp.x = dp(mCtx, 72);
                mLp.y = 0;
            } else {
                // Bottom-center Adaptive Keyboard OSD HUD!
                mRoot.setOrientation(LinearLayout.VERTICAL);
                mRoot.setGravity(Gravity.CENTER_HORIZONTAL);
                chipLp.setMargins(0, 0, 0, 0);
                mLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
                mLp.x = 0;
                mLp.y = dp(mCtx, 84);
            }
            mMixerChip.setLayoutParams(chipLp);
            if (mAttached && mWm != null) {
                try {
                    mWm.updateViewLayout(mRoot, mLp);
                } catch (Throwable ignored) {}
            }
            syncMixerWindowLayoutParams();
        }

        private void syncMixerWindowLayoutParams() {
            if (mCurrentAnchorSide) {
                int chipW = mMixerChip.getWidth() > 0 ? mMixerChip.getWidth() : dp(mCtx, 42);
                mMixerLp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
                mMixerLp.x = mLp.x + chipW + dp(mCtx, 8);
                mMixerLp.y = 0;
            } else {
                int pillH = mPill.getHeight() > 0 ? mPill.getHeight() : dp(mCtx, 76);
                mMixerLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
                mMixerLp.x = 0;
                mMixerLp.y = mLp.y + pillH + dp(mCtx, 10);
            }
            if (mMixerAttached && mWm != null) {
                try {
                    mWm.updateViewLayout(mMixerWinRoot, mMixerLp);
                } catch (Throwable ignored) {}
            }
        }

        private boolean attachMixerWindowSafe() {
            if (mMixerAttached) return false;
            syncMixerWindowLayoutParams();
            try {
                mWm.addView(mMixerWinRoot, mMixerLp);
                mMixerAttached = true;
                return true;
            } catch (Throwable t) {
                try {
                    mMixerLp.type = 2038;
                    mWm.addView(mMixerWinRoot, mMixerLp);
                    mMixerAttached = true;
                    return true;
                } catch (Throwable t2) {
                    Log.e(TAG, "addView mixer failed", t2);
                    return false;
                }
            }
        }

        private void detachMixerWindowSafe() {
            mMixerHost.animate().cancel();
            mMixerHost.setAlpha(1f);
            mMixerHost.setTranslationX(0f);
            mMixerHost.setTranslationY(0f);
            mMixerHost.setScaleX(1f);
            mMixerHost.setScaleY(1f);
            mDevicePopupCard.setVisibility(View.GONE);
            mMixerCard.setAlpha(1f);
            mLastMixerCardSig = "";
            if (mMixerAttached) {
                try {
                    mWm.removeViewImmediate(mMixerWinRoot);
                } catch (Throwable ignored) {}
                mMixerAttached = false;
            }
        }

        boolean isDragging() {
            return mDragging;
        }

        boolean isSysDockShowing() {
            return mSysDockOnly && mAttached && mShowing;
        }

        boolean shouldKeepStockVolumeAlive() {
            if (!mSysDockOnly || !mAttached || !mShowing) return false;
            if (mDragging || mMixerExpanded || mDevicePopupCard.getVisibility() == View.VISIBLE) return true;
            return (SystemClock.uptimeMillis() - sLastSideTouchMs) < 700L;
        }

        void onStockVolumeDialogTouched() {
            if (!mSysDockOnly || !mShowing) return;
            if (mMixerExpanded) {
                resetAutoHide(mDevicePopupCard.getVisibility() == View.VISIBLE
                        ? (MIXER_AUTO_HIDE_MS * 2) : MIXER_AUTO_HIDE_MS);
            } else {
                // Stock VolumeDialog will dismiss us via DecorView detach; refresh safety timer
                resetAutoHide(5000L);
            }
        }

        void syncMasterSeekBarFromSystem() {
            if (!mSysDockOnly || !mMixerExpanded || mDragging) return;
            ThickPillSliderView sb = mPrimaryMasterSeekBar;
            TextView tv = mPrimaryMasterPctTv;
            if (sb == null || tv == null) return;
            AudioManager am = (AudioManager) mCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
            int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
            sb.setMax(max);
            sb.setProgress(cur, true);
            tv.setText("  " + Math.round(cur * 100f / max) + "%");
        }

        /**
         * Called when PixelOS stock VolumeDialog detaches/dismisses (timeout, outside tap, back key, shade).
         * Immediately hides our side dock / expandable bar in the exact same frame!
         */
        void dismissFromStockVolume() {
            if (!mSysDockOnly) return;
            stopStockKeepAlive();
            sMain.removeCallbacks(mHideRunnable);
            mDragging = false;
            if (mShowing || mAttached) {
                animateHide();
            }
        }

        boolean containsScreenPoint(float rawX, float rawY) {
            int pad = dp(mCtx, 18);
            int[] loc = new int[2];
            if (mAttached && mShowing && mRoot.getWidth() > 0) {
                mRoot.getLocationOnScreen(loc);
                if (rawX >= (loc[0] - pad) && rawX <= (loc[0] + mRoot.getWidth() + pad)
                        && rawY >= (loc[1] - pad) && rawY <= (loc[1] + mRoot.getHeight() + pad)) {
                    return true;
                }
            }
            if (mMixerAttached && mMixerExpanded && mMixerWinRoot.getWidth() > 0) {
                mMixerWinRoot.getLocationOnScreen(loc);
                if (rawX >= (loc[0] - pad) && rawX <= (loc[0] + mMixerWinRoot.getWidth() + pad)
                        && rawY >= (loc[1] - pad) && rawY <= (loc[1] + mMixerWinRoot.getHeight() + pad)) {
                    return true;
                }
            }
            return false;
        }

        boolean isShowingMode(int mode) {
            return mShowing && mAttached && !mSysDockOnly && mPill.getMode() == mode;
        }

        void showSlider(int mode, String title, float fraction, boolean muted) {
            boolean wasShowingSameMode = mShowing && mAttached && !mSysDockOnly && mPill.getMode() == mode;
            mSysDockOnly = false;
            applyWindowAnchorMode(false);
            mDevicePopupCard.setVisibility(View.GONE);
            mPill.setVisibility(View.VISIBLE);
            mPill.refreshPalette();
            // Mixer toggle is now directly integrated inside mPill — keep separate mMixerChip hidden!
            mMixerChip.setVisibility(View.GONE);
            if (mode == MODE_VOLUME) {
                syncPillMixerState();
                updateSecondaryDeviceBar(sLastMixerJson);
                fetchMixerStateAsync(false);
            } else {
                mMixerExpanded = false;
                mMixerAnimGen++;
                detachMixerWindowSafe();
                mSecondaryDevBar.setVisibility(View.GONE);
            }
            // Attach/show window first so Choreographer spring ticks see isAttachedToWindow() == true!
            showInternal();
            // If re-opening from hidden, initialize bar to current value immediately so the OS step glides smoothly from it!
            mPill.setSliderState(mode, title, fraction, muted, !wasShowingSameMode);
        }

        void showCaps(boolean on) {
            mSysDockOnly = false;
            applyWindowAnchorMode(false);
            mMixerExpanded = false;
            mMixerAnimGen++;
            detachMixerWindowSafe();
            mSecondaryDevBar.setVisibility(View.GONE);
            mMixerChip.setVisibility(View.GONE);
            mPill.setVisibility(View.VISIBLE);
            mPill.refreshPalette();
            mPill.setCapsState(on);
            showInternal();
        }

        void showPenStatus(String title, String subtitle, int soc, boolean charging, boolean placeErr) {
            mSysDockOnly = false;
            applyWindowAnchorMode(false);
            mMixerExpanded = false;
            mMixerAnimGen++;
            detachMixerWindowSafe();
            mSecondaryDevBar.setVisibility(View.GONE);
            mMixerChip.setVisibility(View.GONE);
            mPill.setVisibility(View.VISIBLE);
            mPill.refreshPalette();
            showInternal();
            mPill.setPenState(title, subtitle, soc, charging, placeErr);
            resetAutoHide(2600L);
        }

        /**
         * Called when the normal SystemUI Volume Dialog opens (physical tablet volume buttons).
         * Docks a sleek side-expand button flush onto the stock right-side VolumeDialog (never floating at bottom),
         * expanding leftward into the Per-App Volume & Device Dropdown Mixer when tapped!
         */
        void showSystemVolumeMixerDock() {
            if (mShowing && !mSysDockOnly && mPill.getMode() == MODE_VOLUME) return;
            mSysDockOnly = true;
            applyWindowAnchorMode(true);
            mPill.setVisibility(View.GONE);
            mSecondaryDevBar.setVisibility(View.GONE);
            mDevicePopupCard.setVisibility(View.GONE);
            mPill.refreshPalette();
            styleMixerChip();
            mMixerChip.setVisibility(View.VISIBLE);
            fetchMixerStateAsync(false);
            showInternal();
        }

        private void syncPillMixerState() {
            int appCnt = 0;
            int devCnt = 0;
            if (sLastMixerJson != null) {
                JSONArray arr = sLastMixerJson.optJSONArray("apps");
                if (arr != null) appCnt = arr.length();
                JSONArray devs = sLastMixerJson.optJSONArray("activePlaybackDevices");
                if (devs != null) devCnt = devs.length();
            }
            mPill.setMixerUiState(mMixerExpanded, appCnt, devCnt);
        }

        void openMixerExpanded() {
            mMixerExpanded = true;
            final int gen = ++mMixerAnimGen;
            mSecondaryDevBar.setVisibility(View.GONE);
            mDevicePopupCard.setVisibility(View.GONE);
            mMixerCard.setVisibility(View.VISIBLE);
            mMixerCard.setAlpha(1f);
            mPill.refreshPalette();
            if (mSysDockOnly) {
                styleMixerChip();
            } else {
                mMixerChip.setVisibility(View.GONE);
                syncPillMixerState();
            }
            showInternal();
            rebuildMixerCardUi(sLastMixerJson, true);
            fetchMixerStateAsync(true);

            boolean wasAttached = mMixerAttached;
            mMixerHost.animate().cancel();
            if (!wasAttached) {
                // Keep invisible until OnPreDraw measures exact w/h so pivot is pixel-exact on frame 0 (zero flash/jump!)
                mMixerHost.setAlpha(0f);
                attachMixerWindowSafe();
                final boolean side = mCurrentAnchorSide;
                mMixerHost.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                    @Override
                    public boolean onPreDraw() {
                        mMixerHost.getViewTreeObserver().removeOnPreDrawListener(this);
                        if (!mMixerExpanded || gen != mMixerAnimGen || !mMixerAttached) return true;
                        float w = mMixerHost.getWidth();
                        float h = mMixerHost.getHeight();
                        if (side) {
                            mMixerHost.setPivotX(w);
                            mMixerHost.setPivotY(h * 0.5f);
                            mMixerHost.setTranslationX(dp(mCtx, 18));
                            mMixerHost.setTranslationY(0f);
                            mMixerHost.setScaleX(0.92f);
                            mMixerHost.setScaleY(0.96f);
                        } else {
                            mMixerHost.setPivotX(w * 0.5f);
                            mMixerHost.setPivotY(h);
                            mMixerHost.setTranslationX(0f);
                            mMixerHost.setTranslationY(dp(mCtx, 14));
                            mMixerHost.setScaleX(0.96f);
                            mMixerHost.setScaleY(0.90f);
                        }
                        mMixerHost.setAlpha(0f);
                        mMixerHost.animate()
                                .alpha(1f)
                                .translationX(0f)
                                .translationY(0f)
                                .scaleX(1f)
                                .scaleY(1f)
                                .setDuration(240)
                                .setInterpolator(new PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f))
                                .setListener(null)
                                .start();
                        return false;
                    }
                });
            } else {
                // Already attached (e.g. reopened mid-close): smoothly reverse back to open from current state!
                syncMixerWindowLayoutParams();
                mMixerHost.animate()
                        .alpha(1f)
                        .translationX(0f)
                        .translationY(0f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(200)
                        .setInterpolator(new PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f))
                        .setListener(null)
                        .start();
            }

            if (mSysDockOnly) {
                ensureStockVolumeWindowGuard();
                startStockKeepAlive();
            }
            resetAutoHide(MIXER_AUTO_HIDE_MS);
        }

        void openDefaultDevicePickerPreview() {
            JSONArray outputs = sLastMixerJson != null ? sLastMixerJson.optJSONArray("outputs") : null;
            int[] curType = new int[]{0};
            String[] curAddr = new String[]{""};
            if (sLastMixerJson != null) {
                JSONArray act = sLastMixerJson.optJSONArray("activePlaybackDevices");
                if (act != null && act.length() > 0 && act.optJSONObject(0) != null) {
                    curType[0] = act.optJSONObject(0).optInt("type", 0);
                    curAddr[0] = act.optJSONObject(0).optString("address", "");
                }
            }
            showDevicePickerPopup(null, "Default Output", curType, curAddr, outputs, new TextView(mCtx), 0x4488AADD);
        }

        void collapseMixer() {
            mMixerExpanded = false;
            final int gen = ++mMixerAnimGen;
            stopStockKeepAlive();
            mDevicePopupCard.setVisibility(View.GONE);
            mMixerCard.setAlpha(1f);
            if (!mSysDockOnly && mPill.getMode() == MODE_VOLUME) {
                updateSecondaryDeviceBar(sLastMixerJson);
                syncPillMixerState();
            } else {
                styleMixerChip();
            }
            if (mMixerAttached) {
                float w = mMixerHost.getWidth();
                float h = mMixerHost.getHeight();
                if (mCurrentAnchorSide) {
                    if (w > 0f) mMixerHost.setPivotX(w);
                    if (h > 0f) mMixerHost.setPivotY(h * 0.5f);
                } else {
                    if (w > 0f) mMixerHost.setPivotX(w * 0.5f);
                    if (h > 0f) mMixerHost.setPivotY(h);
                }
                mMixerHost.animate().cancel();
                mMixerHost.animate()
                        .alpha(0f)
                        .translationX(mCurrentAnchorSide ? dp(mCtx, 16) : 0f)
                        .translationY(mCurrentAnchorSide ? 0f : dp(mCtx, 12))
                        .scaleX(mCurrentAnchorSide ? 0.92f : 0.96f)
                        .scaleY(mCurrentAnchorSide ? 0.96f : 0.92f)
                        .setDuration(180)
                        .setInterpolator(new PathInterpolator(0.3f, 0f, 0.8f, 0.15f))
                        .setListener(new AnimatorListenerAdapter() {
                            @Override
                            public void onAnimationEnd(Animator animation) {
                                if (!mMixerExpanded && gen == mMixerAnimGen) {
                                    detachMixerWindowSafe();
                                }
                            }
                        })
                        .start();
            }
            if (mSysDockOnly) {
                // Reset stock VolumeDialog's 3s timer cleanly so BOTH vanish together!
                keepStockVolumeDialogAlive();
                resetAutoHide(isStockVolumeWindowGuarded() ? 5000L : AUTO_HIDE_MS);
            } else {
                resetAutoHide(AUTO_HIDE_MS);
            }
        }

        void hideNow() {
            stopStockKeepAlive();
            sMain.removeCallbacks(mHideRunnable);
            mRoot.animate().cancel();
            mShowing = false;
            mEntering = false;
            mDragging = false;
            mMixerExpanded = false;
            mMixerAnimGen++;
            mSysDockOnly = false;
            detachMixerWindowSafe();
            mSecondaryDevBar.setVisibility(View.GONE);
            detachSafe();
        }

        private void resetAutoHide(long delayMs) {
            sMain.removeCallbacks(mHideRunnable);
            if (!mDragging) {
                sMain.postDelayed(mHideRunnable, delayMs);
            }
        }

        private void fetchMixerStateAsync(final boolean rebuildCard) {
            sMixerIo.execute(new Runnable() {
                @Override
                public void run() {
                    final JSONObject json = routerHttpRequest("GET", "/mixer", null);
                    if (json != null && json.optBoolean("ok", false)) {
                        sLastMixerJson = json;
                        sMain.post(new Runnable() {
                            @Override
                            public void run() {
                                if (!mShowing) return;
                                // Refresh primary pill title & mixer badge ONLY — never snap/cancel active spring animation!
                                if (!mSysDockOnly && mPill.getMode() == MODE_VOLUME && !mDragging) {
                                    AudioManager am = (AudioManager) mCtx.getSystemService(Context.AUDIO_SERVICE);
                                    if (am != null) {
                                        mPill.updateTitleOnly(streamDisplayTitle(am, sActiveStream));
                                    }
                                    syncPillMixerState();
                                    if (!mMixerExpanded) {
                                        updateSecondaryDeviceBar(json);
                                    }
                                }
                                if (mSysDockOnly) styleMixerChip();
                                if ((rebuildCard || mMixerExpanded) && mDevicePopupCard.getVisibility() != View.VISIBLE) {
                                    rebuildMixerCardUi(json, false);
                                }
                            }
                        });
                    }
                }
            });
        }

        /**
         * When 2+ distinct devices are actively playing audio simultaneously,
         * show a sleek secondary-device touch volume bar right above the primary keyboard-controlled pill!
         */
        private void updateSecondaryDeviceBar(JSONObject json) {
            mSecondaryDevBar.removeAllViews();
            if (json == null || mMixerExpanded || mSysDockOnly || mPill.getMode() != MODE_VOLUME) {
                mSecondaryDevBar.setVisibility(View.GONE);
                return;
            }
            JSONArray actDevs = json.optJSONArray("activePlaybackDevices");
            if (actDevs == null || actDevs.length() < 2) {
                mSecondaryDevBar.setVisibility(View.GONE);
                return;
            }
            Resources res = mCtx.getResources();
            boolean dark = (res.getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
            int accent200 = sysColor(res, "system_accent1_200", 0xFFA8C7FA);
            int accent600 = sysColor(res, "system_accent1_600", 0xFF1B6EF3);
            int neutral50 = sysColor(res, "system_neutral1_50", 0xFFF8F9FA);
            int neutral900 = sysColor(res, "system_neutral1_900", 0xFF1B1C1E);
            int n2_200 = sysColor(res, "system_neutral2_200", 0xFFC4C7C5);
            int n2_600 = sysColor(res, "system_neutral2_600", 0xFF5E6368);

            int cSurf = dark ? withAlpha(neutral900, 236) : withAlpha(neutral50, 244);
            int cBorder = dark ? withAlpha(accent200, 72) : withAlpha(accent600, 56);
            int cTxt = dark ? neutral50 : neutral900;
            int cSub = dark ? n2_200 : n2_600;
            int cAcc = dark ? accent200 : accent600;

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(cSurf);
            bg.setCornerRadius(dp(mCtx, 22));
            bg.setStroke(dp(mCtx, 1.2f), cBorder);
            mSecondaryDevBar.setBackground(bg);
            mSecondaryDevBar.setPadding(dp(mCtx, 14), dp(mCtx, 8), dp(mCtx, 14), dp(mCtx, 8));

            for (int i = 1; i < actDevs.length() && i <= 2; i++) {
                JSONObject dev = actDevs.optJSONObject(i);
                if (dev != null) {
                    mSecondaryDevBar.addView(buildSecondaryDeviceSliderRow(dev, cTxt, cSub, cAcc));
                }
            }
            mSecondaryDevBar.setVisibility(View.VISIBLE);
        }

        private View buildSecondaryDeviceSliderRow(JSONObject dev, int cTxt, int cSub, int cAcc) {
            final String devKey = dev.optString("deviceKey", "");
            String devName = dev.optString("name", "Secondary Output");
            JSONArray devApps = dev.optJSONArray("apps");
            String appsTag = "";
            if (devApps != null && devApps.length() > 0) {
                appsTag = " • " + devApps.optString(0, "");
                if (devApps.length() > 1) appsTag += " +" + (devApps.length() - 1);
            }
            final int[] vol = new int[]{dev.optInt("volumePct", 100)};
            final boolean[] muted = new boolean[]{dev.optBoolean("muted", false)};

            LinearLayout box = new LinearLayout(mCtx);
            box.setOrientation(LinearLayout.VERTICAL);

            LinearLayout top = new LinearLayout(mCtx);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);

            TextView tvTitle = new TextView(mCtx);
            tvTitle.setText(devName + appsTag);
            tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            tvTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            tvTitle.setTextColor(cAcc);
            tvTitle.setSingleLine(true);
            top.addView(tvTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            final TextView tvPct = new TextView(mCtx);
            tvPct.setText(muted[0] ? "Mute" : (vol[0] + "%"));
            tvPct.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            tvPct.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            tvPct.setTextColor(cTxt);
            top.addView(tvPct);
            box.addView(top);

            ThickPillSliderView sb = new ThickPillSliderView(mCtx, 15f);
            sb.setMax(100);
            sb.setProgress(muted[0] ? 0 : vol[0], false);
            sb.setListener(new ThickPillSliderView.Listener() {
                @Override
                public void onProgressChanged(int progress, boolean fromUser) {
                    if (!fromUser) return;
                    vol[0] = progress;
                    muted[0] = (progress == 0);
                    tvPct.setText(muted[0] ? "Mute" : (progress + "%"));
                    sMixerIo.execute(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                JSONObject req = new JSONObject();
                                req.put("deviceKey", devKey);
                                req.put("volumePct", progress);
                                req.put("muted", progress == 0);
                                routerHttpRequest("POST", "/set_device_volume", req.toString());
                            } catch (Throwable ignored) {}
                        }
                    });
                }
                @Override
                public void onStartTracking() {
                    mDragging = true;
                    sMain.removeCallbacks(mHideRunnable);
                    if (mSysDockOnly) startStockKeepAlive();
                }
                @Override
                public void onStopTracking() {
                    mDragging = false;
                    resetAutoHide(MIXER_AUTO_HIDE_MS);
                }
            });
            LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(mCtx, 32));
            sbLp.topMargin = dp(mCtx, 4);
            box.addView(sb, sbLp);
            return box;
        }

        private void styleMixerChip() {
            Resources res = mCtx.getResources();
            boolean dark = (res.getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
            int accent200 = sysColor(res, "system_accent1_200", 0xFFA8C7FA);
            int accent600 = sysColor(res, "system_accent1_600", 0xFF1B6EF3);
            int accent900 = sysColor(res, "system_accent1_900", 0xFF062E6F);
            int neutral50 = sysColor(res, "system_neutral1_50", 0xFFF8F9FA);
            int neutral900 = sysColor(res, "system_neutral1_900", 0xFF1B1C1E);

            int bg = mMixerExpanded
                    ? (dark ? accent200 : accent600)
                    : (dark ? withAlpha(neutral900, 236) : withAlpha(neutral50, 244));
            int fg = mMixerExpanded
                    ? (dark ? accent900 : Color.WHITE)
                    : (dark ? accent200 : accent600);
            int border = dark ? withAlpha(accent200, 90) : withAlpha(accent600, 75);

            GradientDrawable gd = new GradientDrawable();
            gd.setColor(bg);
            gd.setCornerRadius(dp(mCtx, 24));
            gd.setStroke(dp(mCtx, 1.2f), border);
            mMixerChip.setBackground(gd);
            mMixerChip.setTextColor(fg);

            int appCnt = 0;
            int devCnt = 0;
            if (sLastMixerJson != null) {
                JSONArray arr = sLastMixerJson.optJSONArray("apps");
                if (arr != null) appCnt = arr.length();
                JSONArray devs = sLastMixerJson.optJSONArray("activePlaybackDevices");
                if (devs != null) devCnt = devs.length();
            }
            if (mSysDockOnly) {
                mMixerChip.setMinWidth(dp(mCtx, 42));
                mMixerChip.setPadding(dp(mCtx, 10), dp(mCtx, 16), dp(mCtx, 10), dp(mCtx, 16));
                if (mMixerExpanded) {
                    mMixerChip.setText("▸");
                } else if (devCnt >= 2) {
                    mMixerChip.setText("◂ " + devCnt + "D");
                } else if (appCnt > 0) {
                    mMixerChip.setText("◂ " + appCnt);
                } else {
                    mMixerChip.setText("◂");
                }
            } else {
                mMixerChip.setMinWidth(0);
                mMixerChip.setPadding(dp(mCtx, 15), dp(mCtx, 12), dp(mCtx, 15), dp(mCtx, 12));
                if (mMixerExpanded) {
                    mMixerChip.setText("Hide ▾");
                } else if (devCnt >= 2) {
                    mMixerChip.setText(devCnt + " Devices • " + appCnt);
                } else {
                    mMixerChip.setText(appCnt > 0 ? ("Mixer • " + appCnt) : "Mixer");
                }
            }
        }

        private String computeMixerCardSig(JSONObject json) {
            if (json == null) return "null|" + mSysDockOnly;
            StringBuilder sb = new StringBuilder();
            sb.append(mSysDockOnly).append('|').append(json.optBoolean("multiAudioFocus", false));
            JSONObject tel = json.optJSONObject("telemetry");
            if (tel != null && tel.optBoolean("isPlaying", false)) {
                sb.append('|').append(tel.optInt("sampleRateHz", 0))
                  .append('|').append(tel.optInt("bitDepth", 0))
                  .append('|').append(tel.optString("codecName", ""))
                  .append('|').append(tel.optString("bitPerfectStatus", ""));
            }
            JSONArray actDevs = json.optJSONArray("activePlaybackDevices");
            if (actDevs != null) {
                sb.append("|D").append(actDevs.length());
                for (int i = 0; i < actDevs.length(); i++) {
                    JSONObject d = actDevs.optJSONObject(i);
                    if (d != null) sb.append(',').append(d.optString("deviceKey", "")).append(':').append(d.optString("name", ""));
                }
            }
            JSONArray apps = json.optJSONArray("apps");
            if (apps != null) {
                sb.append("|A").append(apps.length());
                for (int i = 0; i < Math.min(apps.length(), 4); i++) {
                    JSONObject a = apps.optJSONObject(i);
                    if (a != null) {
                        sb.append(',').append(a.optString("pkg", ""))
                          .append(':').append(a.optInt("outType", 0))
                          .append(':').append(a.optString("outName", ""));
                    }
                }
            }
            return sb.toString();
        }

        private void rebuildMixerCardUi(final JSONObject json, boolean force) {
            String sig = computeMixerCardSig(json);
            if (!force && mMixerCard.getChildCount() > 0 && sig.equals(mLastMixerCardSig)) {
                if (mSysDockOnly) syncMasterSeekBarFromSystem();
                return;
            }
            mLastMixerCardSig = sig;
            mMixerCard.removeAllViews();
            Resources res = mCtx.getResources();
            boolean dark = (res.getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;

            int accent100 = sysColor(res, "system_accent1_100", 0xFFD3E3FD);
            int accent200 = sysColor(res, "system_accent1_200", 0xFFA8C7FA);
            int accent600 = sysColor(res, "system_accent1_600", 0xFF1B6EF3);
            int accent700 = sysColor(res, "system_accent1_700", 0xFF0B57D0);
            int accent900 = sysColor(res, "system_accent1_900", 0xFF062E6F);
            int neutral50 = sysColor(res, "system_neutral1_50", 0xFFF8F9FA);
            int neutral800 = sysColor(res, "system_neutral1_800", 0xFF28292D);
            int neutral900 = sysColor(res, "system_neutral1_900", 0xFF1B1C1E);
            int n2_200 = sysColor(res, "system_neutral2_200", 0xFFC4C7C5);
            int n2_600 = sysColor(res, "system_neutral2_600", 0xFF5E6368);

            final int cSurf = dark ? withAlpha(neutral900, 242) : withAlpha(neutral50, 248);
            final int cRow = dark ? withAlpha(neutral800, 220) : 0xFFEFF2F7;
            final int cBorder = dark ? withAlpha(accent200, 75) : withAlpha(accent600, 60);
            final int cAccent = dark ? accent200 : accent600;
            final int cAccentSoft = dark ? withAlpha(accent700, 145) : accent100;
            final int cOnAccent = dark ? accent900 : Color.WHITE;
            final int cTxt = dark ? neutral50 : neutral900;
            final int cSub = dark ? n2_200 : n2_600;

            GradientDrawable cardBg = new GradientDrawable();
            cardBg.setColor(cSurf);
            cardBg.setCornerRadius(dp(mCtx, 24));
            cardBg.setStroke(dp(mCtx, 1.25f), cBorder);
            mMixerCard.setBackground(cardBg);
            mMixerCard.setPadding(dp(mCtx, 16), dp(mCtx, 14), dp(mCtx, 16), dp(mCtx, 14));

            // Header row: Title + Multi-Audio Focus toggle
            LinearLayout hdr = new LinearLayout(mCtx);
            hdr.setOrientation(LinearLayout.HORIZONTAL);
            hdr.setGravity(Gravity.CENTER_VERTICAL);

            TextView tvTitle = new TextView(mCtx);
            tvTitle.setText("Audio Mixer");
            tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
            tvTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            tvTitle.setTextColor(cTxt);
            hdr.addView(tvTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            final boolean mafOn = json != null && json.optBoolean("multiAudioFocus", false);
            final TextView mafChip = new TextView(mCtx);
            mafChip.setText(mafOn ? "Multi-Audio: ON" : "Multi-Audio: OFF");
            mafChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            mafChip.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            mafChip.setTextColor(mafOn ? cOnAccent : cSub);
            mafChip.setPadding(dp(mCtx, 10), dp(mCtx, 5), dp(mCtx, 10), dp(mCtx, 5));
            GradientDrawable mafBg = new GradientDrawable();
            mafBg.setColor(mafOn ? cAccent : cRow);
            mafBg.setCornerRadius(dp(mCtx, 14));
            mafChip.setBackground(mafBg);
            mafChip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    resetAutoHide(MIXER_AUTO_HIDE_MS);
                    final boolean next = !mafOn;
                    sMixerIo.execute(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                JSONObject req = new JSONObject();
                                req.put("enabled", next);
                                routerHttpRequest("POST", "/set_multi_audio_focus", req.toString());
                                fetchMixerStateAsync(true);
                            } catch (Throwable ignored) {}
                        }
                    });
                }
            });
            hdr.addView(mafChip);
            mMixerCard.addView(hdr);

            // Live Sample Rate, Active Codec & Bit-Perfect ON/OFF status line when audio is playing
            JSONObject tel = json != null ? json.optJSONObject("telemetry") : null;
            if (tel != null && tel.optBoolean("isPlaying", false)) {
                int sr = tel.optInt("sampleRateHz", 48000);
                int bits = tel.optInt("bitDepth", 24);
                boolean bpAct = tel.optBoolean("bitPerfectActive", false);
                String codec = tel.optString("codecName", "PCM");
                String bpStat = tel.optString("bitPerfectStatus", bpAct ? "ON" : "OFF");
                String srStr = (sr % 1000 == 0) ? (sr / 1000) + " kHz" : String.format(java.util.Locale.US, "%.1f kHz", sr / 1000.0);
                String lineStr = srStr + " • " + bits + "-bit • " + codec + " • Bit-Perfect: " + bpStat;
                TextView tvTel = new TextView(mCtx);
                tvTel.setText(lineStr);
                tvTel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
                tvTel.setTextColor(bpAct ? 0xFF34D399 : cAccent);
                tvTel.setPadding(0, dp(mCtx, 3), 0, dp(mCtx, 2));
                mMixerCard.addView(tvTel);
            }

            if (json == null) {
                TextView tvWait = new TextView(mCtx);
                tvWait.setText("Connecting to Audio Router daemon...");
                tvWait.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
                tvWait.setTextColor(cSub);
                tvWait.setPadding(0, dp(mCtx, 10), 0, dp(mCtx, 4));
                mMixerCard.addView(tvWait);
                return;
            }

            // A. When expanded from SystemUI Side Volume panel (mSysDockOnly), show active output device
            //    with interactive Dropdown Popup selector (stock side slider remains right beside us!)
            final JSONArray outputs = json.optJSONArray("outputs");
            JSONArray actDevs = json.optJSONArray("activePlaybackDevices");
            if (mSysDockOnly) {
                mMixerCard.addView(buildPrimaryMasterRow(actDevs, outputs, cRow, cAccent, cAccentSoft, cTxt, cSub));
            }

            // B. Secondary Active Playback Device Slider(s) when 2+ devices are playing simultaneously!
            if (actDevs != null && actDevs.length() >= 2) {
                for (int i = 1; i < actDevs.length() && i <= 2; i++) {
                    JSONObject dev = actDevs.optJSONObject(i);
                    if (dev != null) {
                        LinearLayout wrap = new LinearLayout(mCtx);
                        wrap.setOrientation(LinearLayout.VERTICAL);
                        GradientDrawable wBg = new GradientDrawable();
                        wBg.setColor(cRow);
                        wBg.setCornerRadius(dp(mCtx, 16));
                        wBg.setStroke(dp(mCtx, 1f), cAccent);
                        wrap.setBackground(wBg);
                        wrap.setPadding(dp(mCtx, 12), dp(mCtx, 8), dp(mCtx, 12), dp(mCtx, 8));
                        LinearLayout.LayoutParams wLp = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                        wLp.setMargins(0, dp(mCtx, 8), 0, 0);
                        wrap.setLayoutParams(wLp);
                        wrap.addView(buildSecondaryDeviceSliderRow(dev, cTxt, cSub, cAccent));
                        mMixerCard.addView(wrap);
                    }
                }
            }

            // C. Playing-Only Per-App Volume Sliders!
            JSONArray apps = json.optJSONArray("apps");
            if (apps == null || apps.length() == 0) {
                TextView tvEmpty = new TextView(mCtx);
                tvEmpty.setText("No apps actively playing audio right now.\nPer-app volume sliders appear automatically when playback starts.");
                tvEmpty.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
                tvEmpty.setTextColor(cSub);
                tvEmpty.setPadding(0, dp(mCtx, 10), 0, dp(mCtx, 4));
                mMixerCard.addView(tvEmpty);
                return;
            }

            int maxRows = Math.min(apps.length(), 4);
            for (int i = 0; i < maxRows; i++) {
                JSONObject app = apps.optJSONObject(i);
                if (app == null) continue;
                mMixerCard.addView(buildOsdAppRow(app, outputs, cRow, cAccent, cAccentSoft, cTxt, cSub));
            }
        }

        private View buildPrimaryMasterRow(JSONArray actDevs, final JSONArray outputs,
                                           int cRow, int cAccent, final int cAccentSoft, int cTxt, int cSub) {
            final AudioManager am = (AudioManager) mCtx.getSystemService(Context.AUDIO_SERVICE);
            int cur = am != null ? am.getStreamVolume(AudioManager.STREAM_MUSIC) : 0;
            final int max = am != null ? Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)) : 25;
            String devName = (actDevs != null && actDevs.length() > 0 && actDevs.optJSONObject(0) != null)
                    ? actDevs.optJSONObject(0).optString("name", "Main Output")
                    : (am != null ? streamDisplayTitle(am, AudioManager.STREAM_MUSIC) : "Main Output");
            final int[] curDefType = new int[]{0};
            final String[] curDefAddr = new String[]{""};
            if (actDevs != null && actDevs.length() > 0 && actDevs.optJSONObject(0) != null) {
                curDefType[0] = actDevs.optJSONObject(0).optInt("type", 0);
                curDefAddr[0] = actDevs.optJSONObject(0).optString("address", "");
            }

            LinearLayout box = new LinearLayout(mCtx);
            box.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable rBg = new GradientDrawable();
            rBg.setColor(cRow);
            rBg.setCornerRadius(dp(mCtx, 16));
            box.setBackground(rBg);
            box.setPadding(dp(mCtx, 12), dp(mCtx, 8), dp(mCtx, 12), dp(mCtx, 8));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.setMargins(0, dp(mCtx, 8), 0, 0);
            box.setLayoutParams(lp);

            LinearLayout top = new LinearLayout(mCtx);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);
            TextView tvTitle = new TextView(mCtx);
            tvTitle.setText("Playback Output");
            tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            tvTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            tvTitle.setTextColor(cSub);
            top.addView(tvTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            final TextView devDrop = new TextView(mCtx);
            devDrop.setText(shortDeviceLabel(devName) + " ▾");
            devDrop.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            devDrop.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            devDrop.setTextColor(cTxt);
            devDrop.setPadding(dp(mCtx, 10), dp(mCtx, 4), dp(mCtx, 10), dp(mCtx, 4));
            GradientDrawable dBg = new GradientDrawable();
            dBg.setColor(cAccentSoft);
            dBg.setCornerRadius(dp(mCtx, 11));
            devDrop.setBackground(dBg);
            devDrop.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    resetAutoHide(MIXER_AUTO_HIDE_MS * 2);
                    showDevicePickerPopup(null, "Default Output", curDefType, curDefAddr, outputs, devDrop, cAccentSoft);
                }
            });
            top.addView(devDrop);

            final TextView tvPct = new TextView(mCtx);
            tvPct.setText("  " + Math.round(cur * 100f / max) + "%");
            tvPct.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            tvPct.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            tvPct.setTextColor(cAccent);
            top.addView(tvPct);
            box.addView(top);

            ThickPillSliderView sb = new ThickPillSliderView(mCtx, 16f);
            sb.setMax(max);
            sb.setProgress(cur, false);
            mPrimaryMasterSeekBar = sb;
            mPrimaryMasterPctTv = tvPct;
            sb.setListener(new ThickPillSliderView.Listener() {
                @Override
                public void onProgressChanged(int progress, boolean fromUser) {
                    if (!fromUser || am == null) return;
                    tvPct.setText("  " + Math.round(progress * 100f / max) + "%");
                    try { am.setStreamVolume(AudioManager.STREAM_MUSIC, progress, 0); } catch (Throwable ignored) {}
                }
                @Override
                public void onStartTracking() {
                    mDragging = true;
                    sMain.removeCallbacks(mHideRunnable);
                    if (mSysDockOnly) startStockKeepAlive();
                }
                @Override
                public void onStopTracking() {
                    mDragging = false;
                    resetAutoHide(MIXER_AUTO_HIDE_MS);
                }
            });
            LinearLayout.LayoutParams msLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(mCtx, 34));
            msLp.topMargin = dp(mCtx, 4);
            box.addView(sb, msLp);
            return box;
        }

        private View buildOsdAppRow(JSONObject app, final JSONArray outputs,
                                    int cRow, int cAccent, int cAccentSoft, int cTxt, int cSub) {
            final String pkg = app.optString("pkg", "");
            final String label = app.optString("label", pkg);
            final boolean playing = app.optBoolean("playing", false);
            final int[] vol = new int[]{app.optInt("volumePct", 100)};
            final boolean[] muted = new boolean[]{app.optBoolean("muted", false)};
            final int[] curOutType = new int[]{app.optInt("outType", 0)};
            final String[] curOutAddr = new String[]{app.optString("outAddr", "")};
            String curOutName = app.optString("outName", "Default");

            LinearLayout row = new LinearLayout(mCtx);
            row.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable rBg = new GradientDrawable();
            rBg.setColor(cRow);
            rBg.setCornerRadius(dp(mCtx, 16));
            row.setBackground(rBg);
            row.setPadding(dp(mCtx, 12), dp(mCtx, 8), dp(mCtx, 12), dp(mCtx, 8));
            LinearLayout.LayoutParams rLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            rLp.setMargins(0, dp(mCtx, 8), 0, 0);
            row.setLayoutParams(rLp);

            // Top line: App name + Output device cycle chip
            LinearLayout top = new LinearLayout(mCtx);
            top.setOrientation(LinearLayout.HORIZONTAL);
            top.setGravity(Gravity.CENTER_VERTICAL);

            TextView tvName = new TextView(mCtx);
            tvName.setText((playing ? "● " : "") + label);
            tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
            tvName.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            tvName.setTextColor(playing ? cAccent : cTxt);
            tvName.setSingleLine(true);
            top.addView(tvName, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            final TextView outChip = new TextView(mCtx);
            outChip.setText(shortDeviceLabel(curOutName) + " ▾");
            outChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            outChip.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            outChip.setTextColor(cTxt);
            outChip.setPadding(dp(mCtx, 10), dp(mCtx, 4), dp(mCtx, 10), dp(mCtx, 4));
            GradientDrawable oBg = new GradientDrawable();
            oBg.setColor(curOutType[0] > 0 ? cAccentSoft : 0x28888888);
            oBg.setCornerRadius(dp(mCtx, 11));
            outChip.setBackground(oBg);
            outChip.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    resetAutoHide(MIXER_AUTO_HIDE_MS * 2);
                    showDevicePickerPopup(pkg, label, curOutType, curOutAddr, outputs, outChip, cAccentSoft);
                }
            });
            top.addView(outChip);
            row.addView(top);

            // Bottom line: SeekBar + %
            LinearLayout bot = new LinearLayout(mCtx);
            bot.setOrientation(LinearLayout.HORIZONTAL);
            bot.setGravity(Gravity.CENTER_VERTICAL);
            bot.setPadding(0, dp(mCtx, 3), 0, 0);

            final TextView tvPct = new TextView(mCtx);
            tvPct.setText(muted[0] ? "Mute" : (vol[0] + "%"));
            tvPct.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.5f);
            tvPct.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            tvPct.setTextColor(muted[0] ? cSub : cTxt);
            tvPct.setMinWidth(dp(mCtx, 38));
            tvPct.setGravity(Gravity.END);

            ThickPillSliderView sb = new ThickPillSliderView(mCtx, 15f);
            sb.setMax(100);
            sb.setProgress(muted[0] ? 0 : vol[0], false);
            sb.setListener(new ThickPillSliderView.Listener() {
                @Override
                public void onProgressChanged(final int progress, boolean fromUser) {
                    if (!fromUser) return;
                    vol[0] = progress;
                    muted[0] = (progress == 0);
                    tvPct.setText(muted[0] ? "Mute" : (progress + "%"));
                    sMixerIo.execute(new Runnable() {
                        @Override
                        public void run() {
                            try {
                                JSONObject req = new JSONObject();
                                req.put("pkg", pkg);
                                req.put("volumePct", progress);
                                req.put("muted", progress == 0);
                                routerHttpRequest("POST", "/set_app_volume", req.toString());
                            } catch (Throwable ignored) {}
                        }
                    });
                }
                @Override
                public void onStartTracking() {
                    mDragging = true;
                    sMain.removeCallbacks(mHideRunnable);
                    if (mSysDockOnly) startStockKeepAlive();
                }
                @Override
                public void onStopTracking() {
                    mDragging = false;
                    resetAutoHide(MIXER_AUTO_HIDE_MS);
                }
            });

            LinearLayout.LayoutParams appSbLp = new LinearLayout.LayoutParams(0, dp(mCtx, 32), 1f);
            appSbLp.rightMargin = dp(mCtx, 6);
            bot.addView(sb, appSbLp);
            bot.addView(tvPct);
            row.addView(bot);
            return row;
        }

        /**
         * Opens a sleek Material You Dropdown / Popup Overlay listing all connected playback devices
         * so the user explicitly chooses which output device to use (never auto-switching on tap!).
         * When pkg == null, updates Global Default Output (/set_default_output); otherwise updates /set_app_output.
         */
        private void showDevicePickerPopup(final String pkg, final String titleLabel,
                                           final int[] curType, final String[] curAddr,
                                           final JSONArray outputs, final TextView chip,
                                           final int cAccentSoft) {
            mDevicePopupCard.removeAllViews();
            Resources res = mCtx.getResources();
            boolean dark = (res.getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
            int accent100 = sysColor(res, "system_accent1_100", 0xFFD3E3FD);
            int accent200 = sysColor(res, "system_accent1_200", 0xFFA8C7FA);
            int accent600 = sysColor(res, "system_accent1_600", 0xFF1B6EF3);
            int accent700 = sysColor(res, "system_accent1_700", 0xFF0B57D0);
            int neutral50 = sysColor(res, "system_neutral1_50", 0xFFF8F9FA);
            int neutral800 = sysColor(res, "system_neutral1_800", 0xFF28292D);
            int neutral900 = sysColor(res, "system_neutral1_900", 0xFF1B1C1E);
            int n2_200 = sysColor(res, "system_neutral2_200", 0xFFC4C7C5);
            int n2_600 = sysColor(res, "system_neutral2_600", 0xFF5E6368);

            int cSurf = dark ? withAlpha(neutral900, 252) : withAlpha(neutral50, 252);
            int cItem = dark ? withAlpha(neutral800, 235) : 0xFFEFF2F7;
            int cSel = dark ? withAlpha(accent700, 175) : accent100;
            int cAcc = dark ? accent200 : accent600;
            int cTxt = dark ? neutral50 : neutral900;
            int cSub = dark ? n2_200 : n2_600;

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(cSurf);
            bg.setCornerRadius(dp(mCtx, 22));
            bg.setStroke(dp(mCtx, 1.4f), withAlpha(cAcc, 140));
            mDevicePopupCard.setBackground(bg);
            mDevicePopupCard.setPadding(dp(mCtx, 14), dp(mCtx, 12), dp(mCtx, 14), dp(mCtx, 12));

            // Header with title + Cancel (✕) button
            LinearLayout hdr = new LinearLayout(mCtx);
            hdr.setOrientation(LinearLayout.HORIZONTAL);
            hdr.setGravity(Gravity.CENTER_VERTICAL);
            TextView tvH = new TextView(mCtx);
            tvH.setText("Output • " + titleLabel);
            tvH.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f);
            tvH.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            tvH.setTextColor(cTxt);
            tvH.setSingleLine(true);
            hdr.addView(tvH, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView tvClose = new TextView(mCtx);
            tvClose.setText("✕");
            tvClose.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            tvClose.setTextColor(cSub);
            tvClose.setPadding(dp(mCtx, 10), dp(mCtx, 4), dp(mCtx, 6), dp(mCtx, 4));
            tvClose.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    mDevicePopupCard.setVisibility(View.GONE);
                    mMixerCard.setAlpha(1f);
                    resetAutoHide(MIXER_AUTO_HIDE_MS);
                }
            });
            hdr.addView(tvClose);
            mDevicePopupCard.addView(hdr);

            List<Integer> types = new ArrayList<Integer>();
            List<String> addrs = new ArrayList<String>();
            List<String> names = new ArrayList<String>();
            List<String> subs = new ArrayList<String>();
            types.add(0);
            addrs.add("");
            names.add("System Default (Auto)");
            subs.add(pkg == null ? "Automatic OS audio routing" : "Follow Global Default");
            if (outputs != null) {
                for (int i = 0; i < outputs.length(); i++) {
                    JSONObject o = outputs.optJSONObject(i);
                    if (o == null) continue;
                    int t = o.optInt("type", 0);
                    if (t == 1 /* earpiece */) continue;
                    types.add(t);
                    addrs.add(o.optString("address", ""));
                    names.add(o.optString("name", "Output"));
                    subs.add(o.optString("typeLabel", "Audio Output"));
                }
            }

            for (int i = 0; i < types.size(); i++) {
                final int dType = types.get(i);
                final String dAddr = addrs.get(i);
                final String dName = names.get(i);
                boolean selected = (dType == curType[0])
                        && (dType == 0 || curAddr[0].isEmpty() || curAddr[0].equalsIgnoreCase(dAddr));

                LinearLayout opt = new LinearLayout(mCtx);
                opt.setOrientation(LinearLayout.HORIZONTAL);
                opt.setGravity(Gravity.CENTER_VERTICAL);
                GradientDrawable oBg = new GradientDrawable();
                oBg.setColor(selected ? cSel : cItem);
                oBg.setCornerRadius(dp(mCtx, 14));
                if (selected) oBg.setStroke(dp(mCtx, 1f), cAcc);
                opt.setBackground(oBg);
                opt.setPadding(dp(mCtx, 12), dp(mCtx, 9), dp(mCtx, 12), dp(mCtx, 9));
                LinearLayout.LayoutParams oLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                oLp.setMargins(0, dp(mCtx, 7), 0, 0);
                opt.setLayoutParams(oLp);

                LinearLayout col = new LinearLayout(mCtx);
                col.setOrientation(LinearLayout.VERTICAL);
                TextView t1 = new TextView(mCtx);
                t1.setText(dName);
                t1.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f);
                t1.setTypeface(Typeface.create("sans-serif-medium", selected ? Typeface.BOLD : Typeface.NORMAL));
                t1.setTextColor(cTxt);
                t1.setSingleLine(true);
                col.addView(t1);

                TextView t2 = new TextView(mCtx);
                t2.setText(subs.get(i));
                t2.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                t2.setTextColor(cSub);
                t2.setSingleLine(true);
                col.addView(t2);
                opt.addView(col, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                TextView chk = new TextView(mCtx);
                chk.setText(selected ? "✓" : "");
                chk.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f);
                chk.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                chk.setTextColor(cAcc);
                opt.addView(chk);

                opt.setOnClickListener(new View.OnClickListener() {
                    @Override
                    public void onClick(View v) {
                        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                        curType[0] = dType;
                        curAddr[0] = dAddr;
                        chip.setText(shortDeviceLabel(dName) + " ▾");
                        GradientDrawable cBg = new GradientDrawable();
                        cBg.setColor((dType > 0 || pkg == null) ? cAccentSoft : 0x28888888);
                        cBg.setCornerRadius(dp(mCtx, 11));
                        chip.setBackground(cBg);
                        mDevicePopupCard.setVisibility(View.GONE);
                        mMixerCard.setAlpha(1f);
                        resetAutoHide(MIXER_AUTO_HIDE_MS);

                        sMixerIo.execute(new Runnable() {
                            @Override
                            public void run() {
                                try {
                                    if (pkg == null) {
                                        JSONObject req = new JSONObject();
                                        req.put("type", dType);
                                        req.put("address", dAddr);
                                        req.put("name", dName);
                                        routerHttpRequest("POST", "/set_default_output", req.toString());
                                    } else {
                                        JSONObject req = new JSONObject();
                                        req.put("pkg", pkg);
                                        req.put("outType", dType);
                                        req.put("outAddr", dAddr);
                                        req.put("outName", dName);
                                        routerHttpRequest("POST", "/set_app_output", req.toString());
                                    }
                                    fetchMixerStateAsync(true);
                                } catch (Throwable ignored) {}
                            }
                        });
                    }
                });
                mDevicePopupCard.addView(opt);
            }

            mMixerCard.setAlpha(0.28f);
            mDevicePopupCard.setVisibility(View.VISIBLE);
            mDevicePopupCard.setAlpha(0f);
            mDevicePopupCard.setScaleX(0.95f);
            mDevicePopupCard.setScaleY(0.95f);
            mDevicePopupCard.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(140).start();
        }

        private String shortDeviceLabel(String full) {
            if (full == null || full.isEmpty() || "Default".equalsIgnoreCase(full) || full.startsWith("Follow")) {
                return "Default";
            }
            if (full.contains("Speaker")) return "Speaker";
            if (full.contains("USB")) return "USB DAC";
            int p = full.indexOf(" (");
            if (p > 0) return full.substring(0, Math.min(p, 12));
            return full.length() > 12 ? full.substring(0, 12) : full;
        }

        @Override
        public void onTouchStarted() {
            mDragging = true;
            mLastAppliedVolIndex = -1;
            sMain.removeCallbacks(mHideRunnable);
        }

        @Override
        public void onTouchEnded() {
            mDragging = false;
            resetAutoHide(mMixerExpanded ? MIXER_AUTO_HIDE_MS : AUTO_HIDE_MS);
        }

        @Override
        public void onScrubSlider(int mode, float frac) {
            float clamped = Math.max(0f, Math.min(1f, frac));
            if (mode == MODE_VOLUME) {
                sLastKbdVolumeMs = SystemClock.uptimeMillis();
                AudioManager am = (AudioManager) mCtx.getSystemService(Context.AUDIO_SERVICE);
                if (am != null) {
                    int max = Math.max(1, am.getStreamMaxVolume(sActiveStream));
                    int idx = Math.round(clamped * max);
                    if (idx != mLastAppliedVolIndex) {
                        mLastAppliedVolIndex = idx;
                        try {
                            am.setStreamVolume(sActiveStream, idx, 0);
                            mPill.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                        } catch (Throwable t) {
                            Log.w(TAG, "Touch setStreamVolume failed", t);
                        }
                    }
                    String title = streamDisplayTitle(am, sActiveStream);
                    mPill.setSliderState(MODE_VOLUME, title, (float) idx / (float) max, idx == 0, true);
                }
            } else if (mode == MODE_BRIGHTNESS) {
                sLastKbdBrightnessMs = SystemClock.uptimeMillis();
                applyPerceptualBrightness(mCtx, clamped);
                mPill.setSliderState(MODE_BRIGHTNESS, "Brightness", clamped, false, true);
            }
        }

        @Override
        public void onToggleMute() {
            sLastKbdVolumeMs = SystemClock.uptimeMillis();
            AudioManager am = (AudioManager) mCtx.getSystemService(Context.AUDIO_SERVICE);
            if (am == null) return;
            try {
                am.adjustStreamVolume(sActiveStream, AudioManager.ADJUST_TOGGLE_MUTE, 0);
                mPill.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                sMain.postDelayed(new Runnable() {
                    @Override public void run() { showLiveVolumeHud(sActiveStream); }
                }, 40);
            } catch (Throwable t) {
                Log.w(TAG, "Touch toggle mute failed", t);
            }
        }

        @Override
        public void onToggleMixer() {
            sLastKbdVolumeMs = SystemClock.uptimeMillis();
            mPill.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
            if (mMixerExpanded) {
                collapseMixer();
            } else {
                openMixerExpanded();
            }
        }

        @Override
        public void onCapsTap() {
            animateHide();
        }

        private void showInternal() {
            sMain.removeCallbacks(mHideRunnable);

            boolean freshlyAttached = false;
            if (!mAttached) {
                try {
                    mWm.addView(mRoot, mLp);
                    mAttached = true;
                    freshlyAttached = true;
                } catch (Throwable t) {
                    try {
                        mLp.type = 2038;
                        mWm.addView(mRoot, mLp);
                        mAttached = true;
                        freshlyAttached = true;
                    } catch (Throwable t2) {
                        Log.e(TAG, "addView failed", t2);
                        return;
                    }
                }
            }

            if (!mShowing) {
                mShowing = true;
                mEntering = true;
                mRoot.animate().cancel();
                if (freshlyAttached || mRoot.getAlpha() < 0.05f) {
                    mRoot.setAlpha(0f);
                    mRoot.setTranslationX(mCurrentAnchorSide ? dp(mCtx, 24) : 0f);
                    mRoot.setTranslationY(mCurrentAnchorSide ? 0f : dp(mCtx, 22));
                    mRoot.setScaleX(0.88f);
                    mRoot.setScaleY(0.88f);
                }
                mRoot.animate()
                        .alpha(1f)
                        .translationX(0f)
                        .translationY(0f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(320)
                        .setInterpolator(new PathInterpolator(0.18f, 1.15f, 0.30f, 1f))
                        .setListener(new AnimatorListenerAdapter() {
                            @Override
                            public void onAnimationEnd(Animator animation) {
                                mEntering = false;
                            }
                            @Override
                            public void onAnimationCancel(Animator animation) {
                                mEntering = false;
                            }
                        })
                        .start();
            } else if (!mEntering) {
                // Only normalize if not mid-entrance; never cancel/snap an active entrance spring!
                mRoot.setAlpha(1f);
                mRoot.setTranslationX(0f);
                mRoot.setTranslationY(0f);
                mRoot.setScaleX(1f);
                mRoot.setScaleY(1f);
            }

            if (!mDragging) {
                long delay;
                if (mSysDockOnly && !mMixerExpanded) {
                    // Lockstep with PixelOS VolumeDialog: let DecorView detach hide BOTH together!
                    // Keep a 5000ms safety fallback only in case VolumeDialog wasn't guarded.
                    delay = 5000L;
                } else {
                    delay = mMixerExpanded ? MIXER_AUTO_HIDE_MS : AUTO_HIDE_MS;
                }
                sMain.postDelayed(mHideRunnable, delay);
            }
        }

        private void animateHide() {
            stopStockKeepAlive();
            sMain.removeCallbacks(mHideRunnable);
            if (!mAttached && !mMixerAttached) return;
            mShowing = false;
            mEntering = false;
            mMixerExpanded = false;
            mMixerAnimGen++;
            mPrimaryMasterSeekBar = null;
            mPrimaryMasterPctTv = null;
            mPill.setMixerUiState(false, 0, 0);
            if (mMixerAttached) {
                mMixerHost.animate().cancel();
                mMixerHost.animate()
                        .alpha(0f)
                        .translationX(mCurrentAnchorSide ? dp(mCtx, 14) : 0f)
                        .translationY(mCurrentAnchorSide ? 0f : dp(mCtx, 12))
                        .scaleX(0.95f)
                        .scaleY(0.95f)
                        .setDuration(200)
                        .setInterpolator(new PathInterpolator(0.3f, 0f, 0.8f, 0.15f))
                        .setListener(null)
                        .start();
            }
            mRoot.animate().cancel();
            mRoot.animate()
                    .alpha(0f)
                    .translationX(mCurrentAnchorSide ? dp(mCtx, 14) : 0f)
                    .translationY(mCurrentAnchorSide ? 0f : dp(mCtx, 12))
                    .scaleX(0.95f)
                    .scaleY(0.95f)
                    .setDuration(200)
                    .setInterpolator(new PathInterpolator(0.3f, 0f, 0.8f, 0.15f))
                    .setListener(new AnimatorListenerAdapter() {
                        @Override
                        public void onAnimationEnd(Animator animation) {
                            if (!mShowing) {
                                detachMixerWindowSafe();
                                detachSafe();
                            }
                        }
                    })
                    .start();
        }

        private void detachSafe() {
            detachMixerWindowSafe();
            if (mAttached) {
                try {
                    mWm.removeViewImmediate(mRoot);
                } catch (Throwable ignored) {}
                mAttached = false;
            }
        }
    }

    private static JSONObject routerHttpRequest(String method, String path, String body) {
        HttpURLConnection conn = null;
        try {
            URL url = new URL(ROUTER_DAEMON_URL + path);
            conn = (HttpURLConnection) url.openConnection();
            conn.setConnectTimeout(1200);
            conn.setReadTimeout(1800);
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

    // =========================================================================
    // HIGH-CRAFT THICK EXPRESSIVE PILL SLIDER (MATERIAL YOU + SPECULAR GLASS)
    // =========================================================================

    private static final class ThickPillSliderView extends View {
        interface Listener {
            void onProgressChanged(int progress, boolean fromUser);
            void onStartTracking();
            void onStopTracking();
        }

        private final float mDensity;
        private final float mBaseTrackDp;
        private int mMax = 100;
        private int mProgress = 100;
        private float mDisplayFrac = 1f;
        private float mTargetFrac = 1f;
        private float mVel = 0f;
        private float mExpandAnim = 0f; // 0 = rest, 1 = active drag swell
        private boolean mDragging = false;
        private boolean mSpringRunning = false;
        private long mLastFrameNs = 0L;
        private int mLastHapticEdge = -1;
        private Listener mListener;

        private int mTrackBg;
        private int mTrackBorder;
        private int mFillStart;
        private int mFillEnd;
        private int mHandleCol;

        private final Paint mTrackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mSheenPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mHandlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mRect = new RectF();

        private final Choreographer.FrameCallback mTick = new Choreographer.FrameCallback() {
            @Override
            public void doFrame(long frameTimeNanos) {
                if (!mSpringRunning) return;
                float dt = (mLastFrameNs == 0L) ? (1f / 120f)
                        : Math.max(0.001f, Math.min(0.032f, (frameTimeNanos - mLastFrameNs) * 1e-9f));
                mLastFrameNs = frameTimeNanos;
                boolean keep = false;

                float diff = mTargetFrac - mDisplayFrac;
                if (Math.abs(diff) > 0.001f || Math.abs(mVel) > 0.005f) {
                    float acc = diff * 420f - mVel * 36f;
                    mVel += acc * dt;
                    mDisplayFrac += mVel * dt;
                    if (mDisplayFrac < 0f) { mDisplayFrac = 0f; mVel = 0f; }
                    if (mDisplayFrac > 1f) { mDisplayFrac = 1f; mVel = 0f; }
                    keep = true;
                } else {
                    mDisplayFrac = mTargetFrac;
                    mVel = 0f;
                }

                float wantExp = mDragging ? 1f : 0f;
                float de = wantExp - mExpandAnim;
                if (Math.abs(de) > 0.005f) {
                    mExpandAnim += de * Math.min(1f, dt * 18f);
                    keep = true;
                } else {
                    mExpandAnim = wantExp;
                }

                invalidate();
                if (keep && isAttachedToWindow()) {
                    Choreographer.getInstance().postFrameCallback(this);
                } else {
                    mSpringRunning = false;
                    mLastFrameNs = 0L;
                }
            }
        };

        ThickPillSliderView(Context ctx, float baseTrackDp) {
            super(ctx);
            mDensity = ctx.getResources().getDisplayMetrics().density;
            mBaseTrackDp = baseTrackDp;
            setLayerType(LAYER_TYPE_NONE, null);
            mBorderPaint.setStyle(Paint.Style.STROKE);
            mBorderPaint.setStrokeWidth(1f * mDensity);
            refreshPalette();
        }

        void refreshPalette() {
            Resources res = getContext().getResources();
            boolean dark = (res.getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
            int a100 = sysColor(res, "system_accent1_100", 0xFFD3E3FD);
            int a300 = sysColor(res, "system_accent1_300", 0xFF7CACF8);
            int a400 = sysColor(res, "system_accent1_400", 0xFF4C8DF6);
            int a600 = sysColor(res, "system_accent1_600", 0xFF1B6EF3);
            if (dark) {
                mTrackBg = 0x992D3342;
                mTrackBorder = 0x33FFFFFF;
                mFillStart = a300;
                mFillEnd = a100;
                mHandleCol = 0xEE111520;
            } else {
                mTrackBg = 0xFFDCE4F2;
                mTrackBorder = 0x24000000;
                mFillStart = a600;
                mFillEnd = a400;
                mHandleCol = 0xF5FFFFFF;
            }
        }

        void setMax(int max) {
            mMax = Math.max(1, max);
            if (mProgress > mMax) mProgress = mMax;
            mTargetFrac = mProgress / (float) mMax;
        }

        void setProgress(int progress, boolean animate) {
            int clamped = Math.max(0, Math.min(mMax, progress));
            mProgress = clamped;
            mTargetFrac = clamped / (float) mMax;
            if (!animate) {
                mDisplayFrac = mTargetFrac;
                mVel = 0f;
                invalidate();
            } else {
                ensureSpring();
            }
        }

        void setListener(Listener l) {
            mListener = l;
        }

        private void ensureSpring() {
            if (!mSpringRunning) {
                mSpringRunning = true;
                mLastFrameNs = 0L;
                Choreographer.getInstance().postFrameCallback(mTick);
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            mSpringRunning = false;
            mLastFrameNs = 0L;
            super.onDetachedFromWindow();
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            int act = ev.getActionMasked();
            float pad = 4f * mDensity;
            float span = Math.max(1f, getWidth() - pad * 2f);
            switch (act) {
                case MotionEvent.ACTION_DOWN:
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(true);
                    mDragging = true;
                    mLastHapticEdge = -1;
                    if (mListener != null) mListener.onStartTracking();
                    updateFromX(ev.getX(), pad, span);
                    ensureSpring();
                    return true;
                case MotionEvent.ACTION_MOVE:
                    updateFromX(ev.getX(), pad, span);
                    return true;
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL:
                    mDragging = false;
                    if (getParent() != null) getParent().requestDisallowInterceptTouchEvent(false);
                    if (mListener != null) mListener.onStopTracking();
                    ensureSpring();
                    return true;
            }
            return super.onTouchEvent(ev);
        }

        private void updateFromX(float x, float pad, float span) {
            float frac = Math.max(0f, Math.min(1f, (x - pad) / span));
            int val = Math.round(frac * mMax);
            mDisplayFrac = frac;
            mTargetFrac = frac;
            mVel = 0f;
            if (val != mProgress) {
                mProgress = val;
                if ((val == 0 || val == mMax) && mLastHapticEdge != val) {
                    mLastHapticEdge = val;
                    performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                }
                if (mListener != null) mListener.onProgressChanged(val, true);
            }
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 4f || h <= 4f) return;

            float pad = 2f * mDensity;
            float trackH = (mBaseTrackDp + 3.2f * mExpandAnim) * mDensity;
            float cy = h / 2f;
            float top = cy - trackH / 2f;
            float bot = cy + trackH / 2f;
            float r = trackH / 2f;

            // 1. Recessed rounded pill track + delicate rim border
            mTrackPaint.setColor(mTrackBg);
            mRect.set(pad, top, w - pad, bot);
            canvas.drawRoundRect(mRect, r, r, mTrackPaint);

            mBorderPaint.setColor(mTrackBorder);
            canvas.drawRoundRect(mRect, r, r, mBorderPaint);

            // 2. Lush Monet gradient fill + top specular sheen + integrated capsule handle
            float availW = (w - pad * 2f);
            if (mDisplayFrac > 0.008f) {
                float fillW = Math.max(trackH, availW * mDisplayFrac);
                float fillRight = Math.min(w - pad, pad + fillW);

                LinearGradient grad = new LinearGradient(
                        pad, top, fillRight, top, mFillStart, mFillEnd, Shader.TileMode.CLAMP);
                mFillPaint.setShader(grad);
                mRect.set(pad, top, fillRight, bot);
                canvas.drawRoundRect(mRect, r, r, mFillPaint);
                mFillPaint.setShader(null);

                // Subtle top glass specular highlight along filled bar
                mSheenPaint.setColor(0x36FFFFFF);
                float sheenH = Math.max(2f * mDensity, trackH * 0.24f);
                mRect.set(pad + r * 0.45f, top + 1.5f * mDensity,
                        Math.max(pad + r * 0.6f, fillRight - r * 0.45f), top + 1.5f * mDensity + sheenH);
                canvas.drawRoundRect(mRect, sheenH / 2f, sheenH / 2f, mSheenPaint);

                // Crisp vertical capsule thumb handle embedded at trailing edge
                float capW = (3.2f + 0.8f * mExpandAnim) * mDensity;
                float capH = trackH * (0.50f + 0.12f * mExpandAnim);
                float capCx = fillRight - r * 0.85f;
                if (capCx > pad + capW) {
                    mHandlePaint.setColor(mHandleCol);
                    mRect.set(capCx - capW / 2f, cy - capH / 2f, capCx + capW / 2f, cy + capH / 2f);
                    canvas.drawRoundRect(mRect, capW / 2f, capW / 2f, mHandlePaint);
                }
            }
        }
    }

    private static final class OsdPillView extends View {
        private final float mDensity;
        private final TouchCallback mCallback;

        private int mMode = MODE_VOLUME;
        private String mTitle = "Volume";
        private float mDisplayProgress = 0.5f;
        private float mTargetProgress = 0.5f;
        private float mVelProgress = 0f;
        private boolean mMuted = false;
        private boolean mCapsOn = false;
        private String mPenSubtitle = "";
        private int mPenSoc = -1;
        private boolean mPenCharging = false;
        private boolean mPenPlaceErr = false;
        private float mCapsAnim = 0f;     // 0f = OFF -> 1f = ON (spring-interpolated!)
        private float mCapsTarget = 0f;
        private float mCapsVel = 0f;
        private float mIconBounce = 0f;
        private float mNudgeX = 0f;         // Elastic directional nudge (+right on increase, -left on decrease)
        private float mNudgeVel = 0f;
        private float mFillGlow = 0f;       // Luminous bloom along fill tip when increasing/decreasing
        private float mTrackSwell = 0f;     // Smooth thickness expansion during change/scrub
        private float mValuePop = 0f;       // Subtle tabular % scale pop on change
        private int mLastDir = 0;           // +1 increasing, -1 decreasing
        private boolean mIsScrubbing = false;
        private boolean mTouchStartedOnIcon = false;
        private boolean mTouchStartedOnMixer = false;
        private boolean mMixerExpanded = false;
        private int mMixerAppCount = 0;
        private int mMixerDevCount = 0;
        private float mMixerAnim = 0f;      // 0f = collapsed -> 1f = expanded (spring-morphed!)
        private float mMixerTarget = 0f;
        private float mMixerVel = 0f;
        private float mMixerBounce = 0f;    // Tactile press/tap spring on integrated mixer button
        private boolean mSpringRunning = false;
        private long mLastFrameNs = 0L;

        private final Choreographer.FrameCallback mSpringTick = new Choreographer.FrameCallback() {
            @Override
            public void doFrame(long frameTimeNanos) {
                if (!mSpringRunning) return;
                float dt = (mLastFrameNs == 0L) ? (1f / 120f)
                        : Math.max(0.001f, Math.min(0.032f, (frameTimeNanos - mLastFrameNs) * 1e-9f));
                mLastFrameNs = frameTimeNanos;

                boolean keepGoing = false;

                // 1. Silky liquid spring for Volume / Brightness progress bar (preserves momentum across keyboard repeats!)
                float dp = mTargetProgress - mDisplayProgress;
                if (Math.abs(dp) > 0.0004f || Math.abs(mVelProgress) > 0.002f) {
                    float acc = dp * 145f - mVelProgress * 21.5f;
                    mVelProgress += acc * dt;
                    mDisplayProgress += mVelProgress * dt;
                    if (mDisplayProgress < 0f) { mDisplayProgress = 0f; mVelProgress = 0f; }
                    if (mDisplayProgress > 1f) { mDisplayProgress = 1f; mVelProgress = 0f; }
                    keepGoing = true;
                } else {
                    mDisplayProgress = mTargetProgress;
                    mVelProgress = 0f;
                }

                // 2. Gentle elastic directional micro-nudge spring back to 0
                if (Math.abs(mNudgeX) > 0.02f || Math.abs(mNudgeVel) > 0.08f) {
                    float acc = -mNudgeX * 195f - mNudgeVel * 20f;
                    mNudgeVel += acc * dt;
                    mNudgeX += mNudgeVel * dt;
                    keepGoing = true;
                } else {
                    mNudgeX = 0f;
                    mNudgeVel = 0f;
                }

                // 3. Smooth tactile spring for Caps Lock ON/OFF morph (chip, icon, glow, bounce)
                float dc = mCapsTarget - mCapsAnim;
                if (Math.abs(dc) > 0.001f || Math.abs(mCapsVel) > 0.005f) {
                    float acc = dc * 280f - mCapsVel * 24f;
                    mCapsVel += acc * dt;
                    mCapsAnim += mCapsVel * dt;
                    keepGoing = true;
                } else {
                    mCapsAnim = mCapsTarget;
                    mCapsVel = 0f;
                }

                // 3b. Smooth spring morph for integrated Mixer button (collapsed <-> expanded)
                float dm = mMixerTarget - mMixerAnim;
                if (Math.abs(dm) > 0.001f || Math.abs(mMixerVel) > 0.005f) {
                    float acc = dm * 260f - mMixerVel * 23f;
                    mMixerVel += acc * dt;
                    mMixerAnim += mMixerVel * dt;
                    keepGoing = true;
                } else {
                    mMixerAnim = mMixerTarget;
                    mMixerVel = 0f;
                }

                // 4. Icon bounce, mixer bounce, fill tip glow, track thickness swell & value pop decay
                if (Math.abs(mIconBounce) > 0.002f) {
                    mIconBounce *= (float) Math.exp(-11.5 * dt);
                    keepGoing = true;
                } else {
                    mIconBounce = 0f;
                }
                if (Math.abs(mMixerBounce) > 0.002f) {
                    mMixerBounce *= (float) Math.exp(-12.5 * dt);
                    keepGoing = true;
                } else {
                    mMixerBounce = 0f;
                }
                if (mFillGlow > 0.005f) {
                    mFillGlow *= (float) Math.exp(-4.8 * dt);
                    keepGoing = true;
                } else {
                    mFillGlow = 0f;
                }
                float wantSwell = mIsScrubbing ? 1f : Math.min(1f, mFillGlow * 0.90f);
                float ds = wantSwell - mTrackSwell;
                if (Math.abs(ds) > 0.003f) {
                    mTrackSwell += ds * Math.min(1f, dt * 13f);
                    keepGoing = true;
                } else {
                    mTrackSwell = wantSwell;
                }
                if (mValuePop > 0.003f) {
                    mValuePop *= (float) Math.exp(-10.5 * dt);
                    keepGoing = true;
                } else {
                    mValuePop = 0f;
                }

                invalidate();
                if (keepGoing && isAttachedToWindow()) {
                    Choreographer.getInstance().postFrameCallback(this);
                } else {
                    mSpringRunning = false;
                    mLastFrameNs = 0L;
                }
            }
        };

        private void ensureSpringRunning() {
            if (!mSpringRunning) {
                mSpringRunning = true;
                mLastFrameNs = 0L;
                Choreographer.getInstance().postFrameCallback(mSpringTick);
            }
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (Math.abs(mTargetProgress - mDisplayProgress) > 0.0004f
                    || Math.abs(mCapsTarget - mCapsAnim) > 0.001f
                    || Math.abs(mMixerTarget - mMixerAnim) > 0.001f
                    || Math.abs(mIconBounce) > 0.002f
                    || Math.abs(mMixerBounce) > 0.002f
                    || mFillGlow > 0.005f
                    || Math.abs(mNudgeX) > 0.02f) {
                ensureSpringRunning();
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            mSpringRunning = false;
            mLastFrameNs = 0L;
            super.onDetachedFromWindow();
        }

        // Cached layout geometry for touch scrubbing & integrated mixer button
        private float mIconRightX = 0f;
        private float mTrackLeftX = 0f;
        private float mTrackRightX = 0f;
        private float mMixerLeftX = 0f;
        private float mMixerCx = 0f;
        private float mMixerCy = 0f;
        private float mMixerR = 0f;

        // Adaptive Monet palette
        private int mColorSurface;
        private int mColorBorder;
        private int mColorIconBg;
        private int mColorIconBgMuted;
        private int mColorIconFg;
        private int mColorIconFgMuted;
        private int mColorTrackBg;
        private int mColorAccentStart;
        private int mColorAccentEnd;
        private int mColorTitle;
        private int mColorValue;
        private int mColorChipOnBg;
        private int mColorChipOnFg;
        private int mColorChipOffBg;
        private int mColorChipOffFg;
        private int mColorShadow;

        private final Paint mSurfacePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mIconBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mIconPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mTrackBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mTrackFillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mThumbPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mTitlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mValuePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mChipBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mChipTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF mRect = new RectF();
        private final Path mPath = new Path();

        OsdPillView(Context ctx, TouchCallback cb) {
            super(ctx);
            mDensity = ctx.getResources().getDisplayMetrics().density;
            mCallback = cb;
            // Full GPU hardware acceleration for locked 120Hz/144Hz spring animation!
            setLayerType(LAYER_TYPE_NONE, null);

            mBorderPaint.setStyle(Paint.Style.STROKE);
            mBorderPaint.setStrokeWidth(1.25f * mDensity);

            mTitlePaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            mTitlePaint.setTextSize(sp(ctx, 12.5f));

            mValuePaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            mValuePaint.setTextSize(sp(ctx, 13.5f));
            mValuePaint.setFontFeatureSettings("tnum");

            mChipTextPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            mChipTextPaint.setTextSize(sp(ctx, 12f));
            mChipTextPaint.setTextAlign(Paint.Align.CENTER);

            refreshPalette();
        }

        int getMode() {
            return mMode;
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            if (mCallback == null) return false;
            int action = ev.getActionMasked();
            float x = ev.getX();

            if (mMode == MODE_CAPS || mMode == MODE_PEN) {
                if (action == MotionEvent.ACTION_UP) {
                    mCallback.onCapsTap();
                }
                return true;
            }

            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    mCallback.onTouchStarted();
                    mTouchStartedOnIcon = (mMode == MODE_VOLUME && x <= mIconRightX + 6f * mDensity);
                    mTouchStartedOnMixer = (mMode == MODE_VOLUME && mMixerLeftX > 0f && x >= mMixerLeftX - 4f * mDensity);
                    if (mTouchStartedOnMixer) {
                        mMixerBounce = -0.09f;
                        ensureSpringRunning();
                    } else if (!mTouchStartedOnIcon) {
                        mIsScrubbing = true;
                        dispatchScrub(x);
                    }
                    invalidate();
                    return true;

                case MotionEvent.ACTION_MOVE:
                    if (mTouchStartedOnMixer) {
                        return true;
                    }
                    if (mTouchStartedOnIcon && x > mIconRightX + 12f * mDensity) {
                        mTouchStartedOnIcon = false;
                        mIsScrubbing = true;
                    }
                    if (mIsScrubbing) {
                        dispatchScrub(x);
                    }
                    return true;

                case MotionEvent.ACTION_UP:
                    if (mTouchStartedOnMixer && mMode == MODE_VOLUME) {
                        if (x >= mMixerLeftX - 10f * mDensity) {
                            mMixerBounce = 0.16f;
                            ensureSpringRunning();
                            mCallback.onToggleMixer();
                        }
                    } else if (mTouchStartedOnIcon && mMode == MODE_VOLUME) {
                        mCallback.onToggleMute();
                    }
                    mTouchStartedOnIcon = false;
                    mTouchStartedOnMixer = false;
                    mIsScrubbing = false;
                    mCallback.onTouchEnded();
                    invalidate();
                    return true;

                case MotionEvent.ACTION_CANCEL:
                    mTouchStartedOnIcon = false;
                    mTouchStartedOnMixer = false;
                    mIsScrubbing = false;
                    mCallback.onTouchEnded();
                    invalidate();
                    return true;
            }
            return super.onTouchEvent(ev);
        }

        private void dispatchScrub(float x) {
            float span = mTrackRightX - mTrackLeftX;
            if (span <= 1f) return;
            float frac = Math.max(0f, Math.min(1f, (x - mTrackLeftX) / span));
            mCallback.onScrubSlider(mMode, frac);
        }

        void refreshPalette() {
            Resources res = getContext().getResources();
            boolean dark = (res.getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;

            int accent100 = sysColor(res, "system_accent1_100", 0xFFD3E3FD);
            int accent200 = sysColor(res, "system_accent1_200", 0xFFA8C7FA);
            int accent300 = sysColor(res, "system_accent1_300", 0xFF7CACF8);
            int accent400 = sysColor(res, "system_accent1_400", 0xFF4C8DF6);
            int accent600 = sysColor(res, "system_accent1_600", 0xFF1B6EF3);
            int accent700 = sysColor(res, "system_accent1_700", 0xFF0B57D0);
            int accent900 = sysColor(res, "system_accent1_900", 0xFF062E6F);

            int neutral50  = sysColor(res, "system_neutral1_50",  0xFFF8F9FA);
            int neutral100 = sysColor(res, "system_neutral1_100", 0xFFF1F3F4);
            int neutral900 = sysColor(res, "system_neutral1_900", 0xFF1B1C1E);

            int n2_200 = sysColor(res, "system_neutral2_200", 0xFFC4C7C5);
            int n2_300 = sysColor(res, "system_neutral2_300", 0xFFA8AAAA);
            int n2_600 = sysColor(res, "system_neutral2_600", 0xFF5E6368);
            int n2_700 = sysColor(res, "system_neutral2_700", 0xFF444746);

            if (dark) {
                mColorSurface = withAlpha(neutral900, 236);
                mColorBorder = withAlpha(accent200, 68);
                mColorIconBg = withAlpha(accent700, 140);
                mColorIconBgMuted = withAlpha(n2_700, 140);
                mColorIconFg = accent100;
                mColorIconFgMuted = n2_300;
                mColorTrackBg = withAlpha(n2_700, 180);
                mColorAccentStart = accent300;
                mColorAccentEnd = accent100;
                mColorTitle = n2_200;
                mColorValue = neutral50;
                mColorChipOnBg = accent200;
                mColorChipOnFg = accent900;
                mColorChipOffBg = withAlpha(n2_700, 185);
                mColorChipOffFg = n2_200;
                mColorShadow = 0x72000000;
            } else {
                mColorSurface = withAlpha(neutral50, 244);
                mColorBorder = withAlpha(accent600, 52);
                mColorIconBg = accent100;
                mColorIconBgMuted = neutral100;
                mColorIconFg = accent700;
                mColorIconFgMuted = n2_600;
                mColorTrackBg = withAlpha(n2_200, 195);
                mColorAccentStart = accent600;
                mColorAccentEnd = accent400;
                mColorTitle = n2_700;
                mColorValue = neutral900;
                mColorChipOnBg = accent600;
                mColorChipOnFg = Color.WHITE;
                mColorChipOffBg = withAlpha(n2_200, 190);
                mColorChipOffFg = n2_700;
                mColorShadow = 0x36000000;
            }
        }

        void updateTitleOnly(String title) {
            if (title == null || title.equals(mTitle)) return;
            mTitle = title;
            invalidate();
        }

        void setMixerUiState(boolean expanded, int appCount, int devCount) {
            boolean expChanged = (mMixerExpanded != expanded);
            boolean cntChanged = (mMixerAppCount != appCount || mMixerDevCount != devCount);
            mMixerExpanded = expanded;
            mMixerTarget = expanded ? 1f : 0f;
            mMixerAppCount = appCount;
            mMixerDevCount = devCount;
            if (expChanged) {
                mMixerBounce = expanded ? 0.14f : -0.10f;
                ensureSpringRunning();
            } else if (cntChanged) {
                invalidate();
            }
        }

        void setSliderState(int mode, String title, float progress, boolean muted, boolean immediate) {
            boolean modeChanged = (mMode != mode);
            boolean muteChanged = (mMuted != muted);
            float prevTarget = mTargetProgress;
            mMode = mode;
            mTitle = title;
            mMuted = muted;
            float clamped = Math.max(0f, Math.min(1f, progress));
            mTargetProgress = clamped;

            if (modeChanged || immediate) {
                mDisplayProgress = clamped;
                mVelProgress = 0f;
                mNudgeX = 0f;
                mNudgeVel = 0f;
                mFillGlow = modeChanged ? 0.45f : 0f;
                if (modeChanged) {
                    mIconBounce = 0.10f;
                    requestLayout();
                    ensureSpringRunning();
                }
                invalidate();
            } else {
                float delta = clamped - prevTarget;
                if (delta > 0.002f) {
                    // Increasing: smooth rightward liquid impulse, luminous fill bloom, subtle icon pop!
                    mLastDir = 1;
                    mNudgeVel = Math.min(48f * mDensity, mNudgeVel + 18f * mDensity);
                    mIconBounce = Math.min(0.14f, mIconBounce + 0.09f);
                    mFillGlow = 1.0f;
                    mValuePop = 0.075f;
                    ensureSpringRunning();
                } else if (delta < -0.002f) {
                    // Decreasing: smooth leftward glide, subtle icon contract!
                    mLastDir = -1;
                    mNudgeVel = Math.max(-48f * mDensity, mNudgeVel - 16f * mDensity);
                    mIconBounce = Math.max(-0.10f, mIconBounce - 0.07f);
                    mFillGlow = 0.80f;
                    mValuePop = 0.06f;
                    ensureSpringRunning();
                } else if (muteChanged) {
                    mIconBounce = muted ? -0.12f : 0.12f;
                    mFillGlow = 0.60f;
                    ensureSpringRunning();
                }
                // Duplicate polling callback with delta == 0: do NOT twitch bounce/glow!
            }
        }

        void setPenState(String title, String subtitle, int soc, boolean charging, boolean placeErr) {
            boolean modeChanged = (mMode != MODE_PEN);
            mMode = MODE_PEN;
            mTitle = (title != null && !title.isEmpty()) ? title : "Xiaomi Focus Pen";
            mPenSubtitle = subtitle != null ? subtitle : "";
            mPenSoc = soc;
            mPenCharging = charging;
            mPenPlaceErr = placeErr;
            float target = (soc >= 0 && soc <= 100) ? (soc / 100f) : 0f;
            mTargetProgress = target;
            if (modeChanged) {
                mDisplayProgress = Math.max(0f, target - 0.14f);
                mVelProgress = 0f;
                requestLayout();
            }
            mIconBounce = 0.18f;
            mFillGlow = 0.9f;
            ensureSpringRunning();
            invalidate();
        }

        void setCapsState(boolean on) {
            boolean modeChanged = (mMode != MODE_CAPS);
            boolean stateChanged = (mCapsOn != on);
            mMode = MODE_CAPS;
            mTitle = "Caps Lock";
            mCapsOn = on;
            mCapsTarget = on ? 1f : 0f;
            if (modeChanged) {
                // Start at exact target ON/OFF color immediately (never show OFF when ON!),
                // and animate the crisp icon spring pop + pill overshoot entrance.
                mCapsAnim = mCapsTarget;
                mCapsVel = 0f;
                requestLayout();
            }
            if (stateChanged || modeChanged) {
                mIconBounce = on ? 0.22f : -0.14f;
                ensureSpringRunning();
            } else {
                invalidate();
            }
        }

        // 0 = horizontal (landscape top/bottom), 1 = vertical right-edge (-90deg), 2 = vertical left-edge (+90deg)
        private int mPenOrientation = 0;

        void setPenOrientation(int orient) {
            if (mPenOrientation != orient) {
                mPenOrientation = orient;
                requestLayout();
                invalidate();
            }
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            if (mMode == MODE_PEN && mPenOrientation != 0) {
                setMeasuredDimension(Math.round(76 * mDensity), Math.round(344 * mDensity));
                return;
            }
            int wDp = (mMode == MODE_CAPS) ? 226
                    : (mMode == MODE_VOLUME ? 376 : (mMode == MODE_PEN ? 348 : 334));
            int hDp = (mMode == MODE_CAPS) ? 60 : 76;
            setMeasuredDimension(Math.round(wDp * mDensity), Math.round(hDp * mDensity));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            boolean verticalPen = (mMode == MODE_PEN && mPenOrientation != 0);
            int rotSave = canvas.save();
            float w = getWidth();
            float h = getHeight();
            if (verticalPen) {
                if (mPenOrientation == 1) {
                    // Right magnetic edge (Portrait normal): text faces inward (left), bar hugs right edge, fills bottom->top
                    canvas.translate(0f, h);
                    canvas.rotate(-90f);
                } else {
                    // Left magnetic edge (Reverse Portrait): text faces inward (right), bar hugs left edge, fills top->bottom
                    canvas.translate(w, 0f);
                    canvas.rotate(90f);
                }
                float tmp = w;
                w = h;
                h = tmp;
            }
            float radius = h / 2f;

            // 1. GPU-accelerated frosted pill surface + subtle top sheen
            int topSheen = blendColors(mColorSurface, mColorAccentEnd, 0.07f);
            LinearGradient surfaceGrad = new LinearGradient(
                    0f, 0f, 0f, h, topSheen, mColorSurface, Shader.TileMode.CLAMP);
            mSurfacePaint.setShader(surfaceGrad);
            mRect.set(0f, 0f, w, h);
            canvas.drawRoundRect(mRect, radius, radius, mSurfacePaint);
            mSurfacePaint.setShader(null);

            // Luminous hairline border (smoothly glows when Caps Lock ON or scrubbing)
            float capsT = Math.max(0f, Math.min(1f, mCapsAnim));
            int borderColor = mIsScrubbing ? mColorAccentEnd
                    : (mMode == MODE_CAPS ? blendColors(mColorBorder, mColorAccentEnd, capsT * 0.65f) : mColorBorder);
            mBorderPaint.setColor(borderColor);
            float inset = 0.75f * mDensity;
            mRect.set(inset, inset, w - inset, h - inset);
            canvas.drawRoundRect(mRect, radius - inset, radius - inset, mBorderPaint);

            // 2. Left tonal icon circle with tactile spring pop scale
            float circleR = ((mMode == MODE_CAPS) ? 19f : 21.5f) * mDensity;
            float cx = 13.5f * mDensity + circleR;
            float cy = h / 2f;
            mIconRightX = cx + circleR;

            int iconBgColor;
            int iconColor;
            if (mMode == MODE_CAPS) {
                iconBgColor = blendColors(mColorIconBgMuted, mColorIconBg, capsT);
                iconColor = blendColors(mColorIconFgMuted, mColorIconFg, capsT);
            } else if (mMode == MODE_PEN) {
                if (mPenPlaceErr) {
                    iconBgColor = 0x55FBBF24;
                    iconColor = 0xFFFBBF24;
                } else if (mPenCharging) {
                    iconBgColor = 0x4834D399;
                    iconColor = 0xFF34D399;
                } else {
                    iconBgColor = mColorIconBg;
                    iconColor = mColorIconFg;
                }
            } else {
                boolean inactive = (mMode == MODE_VOLUME && mMuted);
                iconBgColor = inactive ? mColorIconBgMuted : mColorIconBg;
                iconColor = inactive ? mColorIconFgMuted : mColorIconFg;
            }
            float popScale = 1f + mIconBounce;
            canvas.save();
            canvas.scale(popScale, popScale, cx, cy);
            mIconBgPaint.setColor(iconBgColor);
            canvas.drawCircle(cx, cy, circleR, mIconBgPaint);

            if (mMode == MODE_VOLUME) {
                drawVolumeIcon(canvas, cx, cy, 10.5f * mDensity, iconColor, mDisplayProgress, mMuted);
            } else if (mMode == MODE_BRIGHTNESS) {
                drawSunIcon(canvas, cx, cy, 10.5f * mDensity, iconColor, mDisplayProgress);
            } else if (mMode == MODE_PEN) {
                drawPenIcon(canvas, cx, cy, 10.2f * mDensity, iconColor, mPenCharging);
            } else {
                drawCapsIcon(canvas, cx, cy, 10f * mDensity, iconColor, capsT > 0.5f);
            }
            canvas.restore();

            if (mMode == MODE_CAPS) {
                mMixerLeftX = 0f;
                drawCapsContent(canvas, mIconRightX + 13f * mDensity, w - 16f * mDensity, cy);
            } else if (mMode == MODE_PEN) {
                mMixerLeftX = 0f;
                drawPenContent(canvas, mIconRightX + 14f * mDensity, w - 22f * mDensity, h);
            } else if (mMode == MODE_VOLUME) {
                // Unified Main OSD Pill with integrated right-side Mixer action button!
                float mixerR = 21.5f * mDensity;
                float mixerCx = w - 13.5f * mDensity - mixerR;
                float divX = mixerCx - mixerR - 11f * mDensity;
                mMixerLeftX = divX;
                mMixerCx = mixerCx;
                mMixerCy = cy;
                mMixerR = mixerR;

                mTrackLeftX = mIconRightX + 14f * mDensity;
                mTrackRightX = divX - 13f * mDensity;
                drawSliderContent(canvas, mTrackLeftX, mTrackRightX, h);

                // Subtle vertical hairline divider inside unified pill
                mIconPaint.setStyle(Paint.Style.STROKE);
                mIconPaint.setStrokeWidth(1.0f * mDensity);
                mIconPaint.setColor(withAlpha(mColorBorder, 120));
                canvas.drawLine(divX, 18f * mDensity, divX, h - 18f * mDensity, mIconPaint);

                drawInlineMixerButton(canvas, mixerCx, cy, mixerR);
            } else {
                mMixerLeftX = 0f;
                mTrackLeftX = mIconRightX + 14f * mDensity;
                mTrackRightX = w - 25f * mDensity;
                drawSliderContent(canvas, mTrackLeftX, mTrackRightX, h);
            }
            canvas.restoreToCount(rotSave);
        }

        private void drawInlineMixerButton(Canvas c, float cx, float cy, float r) {
            float t = Math.max(0f, Math.min(1f, mMixerAnim));
            int bgCol = blendColors(mColorIconBg, mColorChipOnBg, t);
            int fgCol = blendColors(mColorIconFg, mColorChipOnFg, t);
            float scale = 1f + mMixerBounce;

            c.save();
            c.scale(scale, scale, cx, cy);
            mIconBgPaint.setColor(bgCol);
            c.drawCircle(cx, cy, r, mIconBgPaint);

            // Morph smoothly between 3-bar equalizer/mixer icon (t=0) and collapse chevron (t=1)
            if (t < 0.5f) {
                float alphaMul = 1f - (t * 2f);
                int icCol = withAlpha(fgCol, Math.round(Color.alpha(fgCol) * alphaMul));
                mIconPaint.setColor(icCol);
                mIconPaint.setStyle(Paint.Style.STROKE);
                mIconPaint.setStrokeCap(Paint.Cap.ROUND);
                mIconPaint.setStrokeWidth(1.85f * mDensity);

                float halfW = 8.2f * mDensity;
                float gapY = 5.2f * mDensity;
                float knobR = 2.15f * mDensity;
                float[] knobOffsets = new float[]{-3.2f * mDensity, 3.4f * mDensity, -0.8f * mDensity};
                for (int i = -1; i <= 1; i++) {
                    float ly = cy + i * gapY;
                    c.drawLine(cx - halfW, ly, cx + halfW, ly, mIconPaint);
                }
                mIconPaint.setStyle(Paint.Style.FILL);
                for (int i = -1; i <= 1; i++) {
                    float ly = cy + i * gapY;
                    c.drawCircle(cx + knobOffsets[i + 1], ly, knobR, mIconPaint);
                }
            } else {
                float alphaMul = (t - 0.5f) * 2f;
                int icCol = withAlpha(fgCol, Math.round(Color.alpha(fgCol) * alphaMul));
                mIconPaint.setColor(icCol);
                mIconPaint.setStyle(Paint.Style.STROKE);
                mIconPaint.setStrokeCap(Paint.Cap.ROUND);
                mIconPaint.setStrokeJoin(Paint.Join.ROUND);
                mIconPaint.setStrokeWidth(2.2f * mDensity);
                float cw = 6.2f * mDensity;
                float ch = 3.4f * mDensity;
                mPath.reset();
                mPath.moveTo(cx - cw, cy - ch * 0.5f);
                mPath.lineTo(cx, cy + ch);
                mPath.lineTo(cx + cw, cy - ch * 0.5f);
                c.drawPath(mPath, mIconPaint);
            }
            c.restore();

            // Live badge pill showing playing app count (or multi-device count) when collapsed
            if (t < 0.35f && (mMixerAppCount > 0 || mMixerDevCount >= 2)) {
                String badge = (mMixerDevCount >= 2) ? (mMixerDevCount + "D") : String.valueOf(mMixerAppCount);
                float bx = cx + r * 0.68f;
                float by = cy - r * 0.68f;
                float br = 7.5f * mDensity;
                mChipBgPaint.setColor(mColorChipOnBg);
                c.drawCircle(bx, by, br, mChipBgPaint);
                float prevSize = mChipTextPaint.getTextSize();
                mChipTextPaint.setTextSize(sp(getContext(), 9.2f));
                mChipTextPaint.setColor(mColorChipOnFg);
                Paint.FontMetrics fm = mChipTextPaint.getFontMetrics();
                c.drawText(badge, bx, by - (fm.ascent + fm.descent) / 2f, mChipTextPaint);
                mChipTextPaint.setTextSize(prevSize);
            }
        }

        private void drawSliderContent(Canvas canvas, float left, float right, float h) {
            float nudge = Math.max(-4.5f * mDensity, Math.min(4.5f * mDensity, mNudgeX));
            mTitlePaint.setColor(mColorTitle);
            mTitlePaint.setTextAlign(Paint.Align.LEFT);
            float topBaseline = 26.5f * mDensity;
            canvas.drawText(mTitle, left, topBaseline, mTitlePaint);

            String valStr = (mMode == MODE_VOLUME && mMuted)
                    ? "Muted"
                    : (Math.round(mDisplayProgress * 100f) + "%");
            mValuePaint.setColor(mMuted ? mColorIconFgMuted : blendColors(mColorValue, mColorAccentEnd, mFillGlow * 0.35f));
            mValuePaint.setTextAlign(Paint.Align.RIGHT);
            canvas.save();
            float vScale = 1f + mValuePop;
            canvas.scale(vScale, vScale, right, topBaseline - 4f * mDensity);
            canvas.drawText(valStr, right + nudge * 0.35f, topBaseline, mValuePaint);
            canvas.restore();

            // Thick, lush Material-You Expressive pill progress track (15dp resting -> 18dp moving/scrubbing!)
            float trackH = (15f + 3.0f * mTrackSwell) * mDensity;
            float trackCy = h - 22.5f * mDensity;
            float trackTop = trackCy - trackH / 2f;
            float trackBottom = trackCy + trackH / 2f;
            float trackR = trackH / 2f;

            // Recessed pill background + delicate hairline rim
            mTrackBgPaint.setColor(mColorTrackBg);
            mRect.set(left, trackTop, right, trackBottom);
            canvas.drawRoundRect(mRect, trackR, trackR, mTrackBgPaint);

            mBorderPaint.setColor(withAlpha(mColorBorder, 90));
            canvas.drawRoundRect(mRect, trackR, trackR, mBorderPaint);

            float fillFrac = mMuted ? 0f : mDisplayProgress;
            if (fillFrac > 0.005f) {
                float trackW = right - left;
                float fillW = Math.max(trackH, trackW * fillFrac + nudge * 0.55f);
                float fillRight = Math.max(left + trackH, Math.min(right, left + fillW));

                // Luminous accent gradient fill
                LinearGradient grad = new LinearGradient(
                        left, trackTop, fillRight, trackTop,
                        mColorAccentStart, mColorAccentEnd, Shader.TileMode.CLAMP);
                mTrackFillPaint.setShader(grad);
                mRect.set(left, trackTop, fillRight, trackBottom);
                canvas.drawRoundRect(mRect, trackR, trackR, mTrackFillPaint);
                mTrackFillPaint.setShader(null);

                // Subtle top glass specular highlight along filled bar
                mThumbPaint.setColor(withAlpha(Color.WHITE, Math.round(52 + 44 * mFillGlow)));
                float sheenH = Math.max(2.2f * mDensity, trackH * 0.24f);
                float sLeft = left + trackR * 0.45f;
                float sRight = Math.max(sLeft + 2f, fillRight - trackR * 0.45f);
                mRect.set(sLeft, trackTop + 1.6f * mDensity, sRight, trackTop + 1.6f * mDensity + sheenH);
                canvas.drawRoundRect(mRect, sheenH / 2f, sheenH / 2f, mThumbPaint);

                // Dynamic leading-edge directional bloom when increasing/decreasing
                if (mFillGlow > 0.04f) {
                    int glowCol = (mLastDir >= 0) ? withAlpha(Color.WHITE, Math.round(95 * mFillGlow))
                            : withAlpha(mColorAccentEnd, Math.round(70 * mFillGlow));
                    mThumbPaint.setColor(glowCol);
                    canvas.drawCircle(fillRight - trackR, trackCy, trackR * (0.68f + 0.16f * mFillGlow), mThumbPaint);
                }

                // Crisp embedded vertical capsule handle (subtle at rest, prominent on scrub)
                float capW = (mIsScrubbing ? 3.8f : 2.8f) * mDensity;
                float capH = trackH * (mIsScrubbing ? 0.58f : 0.44f);
                float capCx = fillRight - trackR * 0.85f;
                if (capCx > left + capW) {
                    mThumbPaint.setColor(withAlpha(mColorSurface, mIsScrubbing ? 235 : 175));
                    mRect.set(capCx - capW / 2f, trackCy - capH / 2f, capCx + capW / 2f, trackCy + capH / 2f);
                    canvas.drawRoundRect(mRect, capW / 2f, capW / 2f, mThumbPaint);
                }
            }
        }

        private void drawPenContent(Canvas canvas, float left, float right, float h) {
            mTitlePaint.setColor(mColorValue);
            mTitlePaint.setTextAlign(Paint.Align.LEFT);
            float topBaseline = 26.5f * mDensity;
            String head = mPenSubtitle.isEmpty() ? mTitle : (mTitle + "  •  " + mPenSubtitle);
            canvas.drawText(head, left, topBaseline, mTitlePaint);

            String pctStr = (mPenSoc >= 0 && mPenSoc <= 100)
                    ? ((mPenCharging ? "⚡ " : "") + mPenSoc + "%")
                    : (mPenPlaceErr ? "!" : "");
            int valCol = mPenPlaceErr ? 0xFFFBBF24 : (mPenCharging ? 0xFF34D399 : mColorValue);
            mValuePaint.setColor(valCol);
            mValuePaint.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText(pctStr, right, topBaseline, mValuePaint);

            float trackH = 12f * mDensity;
            float trackCy = h - 22.5f * mDensity;
            float trackTop = trackCy - trackH / 2f;
            float trackBottom = trackCy + trackH / 2f;
            float trackR = trackH / 2f;

            mTrackBgPaint.setColor(mColorTrackBg);
            mRect.set(left, trackTop, right, trackBottom);
            canvas.drawRoundRect(mRect, trackR, trackR, mTrackBgPaint);

            float frac = (mPenSoc >= 0 && mPenSoc <= 100) ? Math.max(0f, Math.min(1f, mDisplayProgress)) : 0f;
            if (frac > 0.01f) {
                float fillW = Math.max(trackH, (right - left) * frac);
                float fillRight = Math.min(right, left + fillW);
                int cStart = mPenPlaceErr ? 0xFFF59E0B : (mPenCharging ? 0xFF10B981 : mColorAccentStart);
                int cEnd   = mPenPlaceErr ? 0xFFFBBF24 : (mPenCharging ? 0xFF34D399 : mColorAccentEnd);
                LinearGradient grad = new LinearGradient(left, trackTop, fillRight, trackTop, cStart, cEnd, Shader.TileMode.CLAMP);
                mTrackFillPaint.setShader(grad);
                mRect.set(left, trackTop, fillRight, trackBottom);
                canvas.drawRoundRect(mRect, trackR, trackR, mTrackFillPaint);
                mTrackFillPaint.setShader(null);
            }
        }

        private void drawPenIcon(Canvas c, float cx, float cy, float r, int color, boolean charging) {
            mIconPaint.setColor(color);
            mIconPaint.setStyle(Paint.Style.STROKE);
            mIconPaint.setStrokeCap(Paint.Cap.ROUND);
            mIconPaint.setStrokeJoin(Paint.Join.ROUND);
            mIconPaint.setStrokeWidth(1.9f * mDensity);

            // Sleek diagonal stylus body + nib
            mPath.reset();
            mPath.moveTo(cx - r * 0.68f, cy + r * 0.68f);
            mPath.lineTo(cx - r * 0.22f, cy + r * 0.56f);
            mPath.lineTo(cx + r * 0.68f, cy - r * 0.34f);
            mPath.lineTo(cx + r * 0.34f, cy - r * 0.68f);
            mPath.lineTo(cx - r * 0.56f, cy + r * 0.22f);
            mPath.close();
            c.drawPath(mPath, mIconPaint);

            if (charging) {
                mIconPaint.setStyle(Paint.Style.FILL);
                c.drawCircle(cx + r * 0.55f, cy + r * 0.52f, 2.3f * mDensity, mIconPaint);
            }
        }

        private void drawCapsContent(Canvas canvas, float left, float right, float cy) {
            float t = Math.max(0f, Math.min(1f, mCapsAnim));
            mTitlePaint.setColor(mColorValue);
            mTitlePaint.setTextSize(sp(getContext(), 14.5f));
            mTitlePaint.setTextAlign(Paint.Align.LEFT);
            Paint.FontMetrics fm = mTitlePaint.getFontMetrics();
            float textY = cy - (fm.ascent + fm.descent) / 2f;
            canvas.drawText("Caps Lock", left, textY, mTitlePaint);
            mTitlePaint.setTextSize(sp(getContext(), 12.5f));

            float chipW = 52f * mDensity;
            float chipH = 26f * mDensity;
            float chipLeft = right - chipW;
            float chipTop = cy - chipH / 2f;
            mChipBgPaint.setColor(blendColors(mColorChipOffBg, mColorChipOnBg, t));
            mRect.set(chipLeft, chipTop, right, chipTop + chipH);
            canvas.drawRoundRect(mRect, chipH / 2f, chipH / 2f, mChipBgPaint);

            mChipTextPaint.setColor(blendColors(mColorChipOffFg, mColorChipOnFg, t));
            Paint.FontMetrics cfm = mChipTextPaint.getFontMetrics();
            float chipTextY = cy - (cfm.ascent + cfm.descent) / 2f;
            canvas.drawText(mCapsOn ? "ON" : "OFF", chipLeft + chipW / 2f, chipTextY, mChipTextPaint);
        }

        private void drawVolumeIcon(Canvas c, float cx, float cy, float r, int color, float level, boolean muted) {
            mIconPaint.setColor(color);
            mIconPaint.setStyle(Paint.Style.FILL);
            float sx = cx - r * 0.25f;

            mPath.reset();
            mPath.moveTo(sx - r * 0.65f, cy - r * 0.32f);
            mPath.lineTo(sx - r * 0.22f, cy - r * 0.32f);
            mPath.lineTo(sx + r * 0.25f, cy - r * 0.72f);
            mPath.lineTo(sx + r * 0.25f, cy + r * 0.72f);
            mPath.lineTo(sx - r * 0.22f, cy + r * 0.32f);
            mPath.lineTo(sx - r * 0.65f, cy + r * 0.32f);
            mPath.close();
            c.drawPath(mPath, mIconPaint);

            mIconPaint.setStyle(Paint.Style.STROKE);
            mIconPaint.setStrokeCap(Paint.Cap.ROUND);
            mIconPaint.setStrokeWidth(1.85f * mDensity);

            if (muted || level <= 0.005f) {
                float x1 = sx + r * 0.52f;
                float x2 = sx + r * 1.02f;
                float dy = r * 0.28f;
                c.drawLine(x1, cy - dy, x2, cy + dy, mIconPaint);
                c.drawLine(x2, cy - dy, x1, cy + dy, mIconPaint);
            } else {
                // Smoothly fade in each sound wave arc with mDisplayProgress instead of snapping at 33%/66%!
                float[] starts = new float[]{0.02f, 0.30f, 0.62f};
                int baseAlpha = Color.alpha(color);
                for (int i = 1; i <= 3; i++) {
                    float waveFrac = Math.max(0f, Math.min(1f, (level - starts[i - 1]) / 0.20f));
                    if (waveFrac <= 0.01f) continue;
                    mIconPaint.setColor(withAlpha(color, Math.round(baseAlpha * waveFrac)));
                    float wr = r * (0.28f + i * 0.26f);
                    mRect.set(sx + r * 0.12f - wr, cy - wr, sx + r * 0.12f + wr, cy + wr);
                    c.drawArc(mRect, -42f, 84f, false, mIconPaint);
                }
                mIconPaint.setColor(color);
            }
        }

        private void drawSunIcon(Canvas c, float cx, float cy, float r, int color, float level) {
            mIconPaint.setColor(color);
            mIconPaint.setStyle(Paint.Style.FILL);
            float coreR = r * (0.40f + 0.08f * level);
            c.drawCircle(cx, cy, coreR, mIconPaint);

            mIconPaint.setStyle(Paint.Style.STROKE);
            mIconPaint.setStrokeCap(Paint.Cap.ROUND);
            mIconPaint.setStrokeWidth(1.8f * mDensity);

            float rotOffset = level * 45f;
            float rIn = coreR + r * 0.22f;
            float rOut = r * (0.86f + 0.14f * level);
            for (int i = 0; i < 8; i++) {
                double ang = Math.toRadians(i * 45.0 + rotOffset);
                float cos = (float) Math.cos(ang);
                float sin = (float) Math.sin(ang);
                c.drawLine(cx + cos * rIn, cy + sin * rIn, cx + cos * rOut, cy + sin * rOut, mIconPaint);
            }
        }

        private void drawCapsIcon(Canvas c, float cx, float cy, float r, int color, boolean filled) {
            mIconPaint.setColor(color);
            mIconPaint.setStrokeCap(Paint.Cap.ROUND);
            mIconPaint.setStrokeJoin(Paint.Join.ROUND);
            mIconPaint.setStrokeWidth(1.8f * mDensity);

            mPath.reset();
            mPath.moveTo(cx, cy - r * 0.85f);
            mPath.lineTo(cx + r * 0.72f, cy - r * 0.02f);
            mPath.lineTo(cx + r * 0.34f, cy - r * 0.02f);
            mPath.lineTo(cx + r * 0.34f, cy + r * 0.42f);
            mPath.lineTo(cx - r * 0.34f, cy + r * 0.42f);
            mPath.lineTo(cx - r * 0.34f, cy - r * 0.02f);
            mPath.lineTo(cx - r * 0.72f, cy - r * 0.02f);
            mPath.close();

            mIconPaint.setStyle(filled ? Paint.Style.FILL_AND_STROKE : Paint.Style.STROKE);
            c.drawPath(mPath, mIconPaint);

            mIconPaint.setStyle(Paint.Style.STROKE);
            float baseY = cy + r * 0.78f;
            c.drawLine(cx - r * 0.42f, baseY, cx + r * 0.42f, baseY, mIconPaint);
        }
    }

    // =========================================================================
    // HIGH-CRAFT MINIMIZED SIDEBAR HANDLE (SCULPTED FROSTED GLASS + LIGHT BAR)
    // =========================================================================

    private static final class EdgeHandleView extends View {
        private final float mDensity;
        private boolean mDockedLeft = false;
        private boolean mFloating = false;
        private boolean mPlaying = false;
        private boolean mBpOn = false;
        private boolean mGameLl = false;
        private boolean mCastOn = false;
        private int mSrHz = 0;

        private final Paint mBgPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mBorderPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mBarPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mGlowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mTextPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint mUnitPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path mPath = new Path();
        private final RectF mRect = new RectF();

        EdgeHandleView(Context ctx) {
            super(ctx);
            mDensity = ctx.getResources().getDisplayMetrics().density;
            setLayerType(LAYER_TYPE_NONE, null);
            mBorderPaint.setStyle(Paint.Style.STROKE);
            mBorderPaint.setStrokeWidth(1.1f * mDensity);

            mTextPaint.setTypeface(Typeface.create("sans-serif-condensed", Typeface.BOLD));
            mTextPaint.setTextAlign(Paint.Align.CENTER);
            mTextPaint.setFontFeatureSettings("tnum");

            mUnitPaint.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            mUnitPaint.setTextAlign(Paint.Align.CENTER);
        }

        void updateState(boolean dockedLeft, boolean floating, boolean playing, boolean bpOn, boolean gameLl, boolean castOn, int srHz) {
            mDockedLeft = dockedLeft;
            mFloating = floating;
            mPlaying = playing;
            mBpOn = bpOn;
            mGameLl = gameLl;
            mCastOn = castOn;
            mSrHz = srHz;
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            if (w <= 2f || h <= 2f) return;

            Resources res = getContext().getResources();
            boolean dark = (res.getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
            int monetAcc = sysColor(res, dark ? "system_accent1_200" : "system_accent1_600",
                    dark ? 0xFFA8C7FA : 0xFF1B6EF3);

            int accentCol = mCastOn ? (dark ? 0xFF38BDF8 : 0xFF0284C7)
                    : (mBpOn ? (dark ? 0xFF34D399 : 0xFF0F8A5F)
                    : (mGameLl ? (dark ? 0xFF38BDF8 : 0xFF0284C7)
                    : monetAcc));

            // 1. Organic flush-edge frosted glass capsule (zero clunky boxy rectangle or ugly arrow!)
            float rOut = Math.min(w * 0.72f, 15f * mDensity);
            float[] radii;
            if (mFloating) {
                radii = new float[]{rOut, rOut, rOut, rOut, rOut, rOut, rOut, rOut};
            } else if (mDockedLeft) {
                radii = new float[]{0f, 0f, rOut, rOut, rOut, rOut, 0f, 0f};
            } else {
                radii = new float[]{rOut, rOut, 0f, 0f, 0f, 0f, rOut, rOut};
            }

            float inset = 0.75f * mDensity;
            mRect.set(
                    (!mFloating && mDockedLeft) ? -2f * mDensity : inset,
                    inset,
                    (!mFloating && !mDockedLeft) ? w + 2f * mDensity : w - inset,
                    h - inset);

            int topCol = dark ? 0xE81C212E : 0xF2F7FAFF;
            int botCol = dark ? 0xDC11151E : 0xE8E7EEF9;
            mBgPaint.setShader(new LinearGradient(0f, 0f, 0f, h, topCol, botCol, Shader.TileMode.CLAMP));
            mPath.reset();
            mPath.addRoundRect(mRect, radii, Path.Direction.CW);
            canvas.drawPath(mPath, mBgPaint);
            mBgPaint.setShader(null);

            // Delicate luminous edge hairline
            int borderCol = mBpOn ? withAlpha(accentCol, 165)
                    : (mGameLl ? withAlpha(accentCol, 165)
                    : (mPlaying ? withAlpha(accentCol, 125) : (dark ? 0x3DFFFFFF : 0x26000000)));
            mBorderPaint.setColor(borderCol);
            canvas.drawPath(mPath, mBorderPaint);

            // 2. Signature glowing vertical accent light-bar (clean tactile grip indicator!)
            float cy = h / 2f;
            if (!mPlaying || mSrHz <= 0) {
                float barW = 3.6f * mDensity;
                float barH = Math.min(h * 0.50f, 30f * mDensity);
                float bx = mFloating ? (w / 2f)
                        : (mDockedLeft ? (w * 0.56f) : (w * 0.44f));

                // Soft outer ambient halo behind pill bar
                mGlowPaint.setColor(withAlpha(accentCol, dark ? 52 : 36));
                mRect.set(bx - barW * 1.15f, cy - barH / 2f - 2.5f * mDensity,
                        bx + barW * 1.15f, cy + barH / 2f + 2.5f * mDensity);
                canvas.drawRoundRect(mRect, barW * 1.15f, barW * 1.15f, mGlowPaint);

                // Crisp luminous pill bar
                mBarPaint.setColor(withAlpha(accentCol, dark ? 235 : 220));
                mRect.set(bx - barW / 2f, cy - barH / 2f, bx + barW / 2f, cy + barH / 2f);
                canvas.drawRoundRect(mRect, barW / 2f, barW / 2f, mBarPaint);
            } else {
                // Playing mode: crisp slim vertical accent bar on top + ultra-legible kHz rate badge below!
                float topBarW = 3.2f * mDensity;
                float topBarH = 16f * mDensity;
                float cx = mFloating ? (w / 2f) : (mDockedLeft ? (w * 0.48f) : (w * 0.52f));
                float barCy = h * 0.27f;

                mGlowPaint.setColor(withAlpha(accentCol, dark ? 62 : 42));
                mRect.set(cx - topBarW * 1.3f, barCy - topBarH / 2f - 2f * mDensity,
                        cx + topBarW * 1.3f, barCy + topBarH / 2f + 2f * mDensity);
                canvas.drawRoundRect(mRect, topBarW * 1.3f, topBarW * 1.3f, mGlowPaint);

                mBarPaint.setColor(accentCol);
                mRect.set(cx - topBarW / 2f, barCy - topBarH / 2f, cx + topBarW / 2f, barCy + topBarH / 2f);
                canvas.drawRoundRect(mRect, topBarW / 2f, topBarW / 2f, mBarPaint);

                // Luminous live active micro-dot above accent bar when Bit-Perfect / Lossless is locked
                if (mBpOn) {
                    float dotR = 2.0f * mDensity;
                    float dotY = Math.max(dotR + 3.5f * mDensity, barCy - topBarH / 2f - 4.5f * mDensity);
                    mGlowPaint.setColor(withAlpha(accentCol, dark ? 110 : 80));
                    canvas.drawCircle(cx, dotY, dotR * 1.8f, mGlowPaint);
                    mBarPaint.setColor(0xFFFFFFFF);
                    canvas.drawCircle(cx, dotY, dotR * 0.72f, mBarPaint);
                }

                String shortSr = (mSrHz == 44100) ? "44.1"
                        : (mSrHz == 88200 ? "88.2"
                        : (mSrHz == 176400 ? "176" : String.valueOf(mSrHz / 1000)));
                mTextPaint.setTextSize((shortSr.length() >= 4 ? 8.2f : 9.6f) * mDensity);
                mTextPaint.setColor(mBpOn ? accentCol : (dark ? 0xFFF4F7FF : 0xFF141822));
                canvas.drawText(shortSr, cx, h * 0.65f, mTextPaint);

                mUnitPaint.setTextSize(6.6f * mDensity);
                mUnitPaint.setColor(withAlpha((mBpOn || mCastOn) ? accentCol : (dark ? 0xFFA5B0C4 : 0xFF5A6374), 220));
                canvas.drawText(mCastOn ? "CAST" : (mBpOn ? "BP" : "kHz"), cx, h * 0.83f, mUnitPaint);
            }
        }
    }

    // =========================================================================
    // REFINED DOCKABLE LEFT/RIGHT AUDIO SIDEBAR (2D DRAG + ANCHORED SPAWN!)
    // =========================================================================

    private static final class AudioSidebarController {
        private static final long POLL_INTERVAL_MS = 1600L;
        private static final String PREFS_NAME = "muyu_audio_sidebar_v2";
        private static final String KEY_DOCKED_LEFT = "docked_left";
        private static final String KEY_EDGE_Y_FRAC = "edge_y_frac";

        private final Context mCtx;
        private final WindowManager mWm;
        private final PowerManager mPm;
        private final KeyguardManager mKm;
        private final SharedPreferences mPrefs;

        // 1. High-craft sculpted minimized edge handle (Left/Right 2D draggable + inward swipe!)
        private final EdgeHandleView mEdgeTab;
        private final WindowManager.LayoutParams mEdgeLp;
        private boolean mEdgeAttached = false;
        private boolean mDockedLeft = false;
        private float mEdgeYFrac = 0.28f;
        private boolean mIsDraggingEdge = false;
        private boolean mDraggingSlider = false;
        private ValueAnimator mEdgeSnapAnim = null;

        // 2. Expanded frosted-glass Side Audio Sidebar panel (spawns anchored right at edge tab!)
        private final LinearLayout mPanelRoot;
        private final WindowManager.LayoutParams mPanelLp;
        private boolean mPanelAttached = false;
        private boolean mPanelOpen = false;
        private boolean mDevicePickerOpen = false;
        private ThickPillSliderView mMasterSliderRef = null;
        private TextView mMasterPctRef = null;

        private boolean mStarted = false;
        private boolean mSidebarEnabled = true;
        private boolean mLastPlaying = false;
        private boolean mLastBpOn = false;
        private boolean mLastGameLl = false;
        private boolean mLastCastOn = false;
        private int mLastSrHz = 0;
        private int mFailStreak = 0;
        private String mLastSidebarSig = "";

        private final Runnable mPollTick = new Runnable() {
            @Override
            public void run() {
                if (!mStarted) return;
                pollOnceNow();
                long nextMs = (mPanelOpen || mLastPlaying) ? 1400L : 2400L;
                sMain.postDelayed(this, nextMs);
            }
        };

        AudioSidebarController(Context ctx) {
            mCtx = ctx;
            mWm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            mPm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            mKm = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);
            mPrefs = ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
            mDockedLeft = mPrefs.getBoolean(KEY_DOCKED_LEFT, false);
            mEdgeYFrac = Math.max(0.08f, Math.min(0.86f, mPrefs.getFloat(KEY_EDGE_Y_FRAC, 0.28f)));

            // Build high-craft sculpted frosted-glass edge handle
            mEdgeTab = new EdgeHandleView(ctx);
            mEdgeTab.setElevation(dp(ctx, 8));
            // Exclude our edge handle from Android System Edge Back Gesture so horizontal
            // dragging from the right/left edge is NEVER stolen by Back Gesture!
            mEdgeTab.addOnLayoutChangeListener(new View.OnLayoutChangeListener() {
                @Override
                public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int orr, int ob) {
                    int w = r - l;
                    int h = b - t;
                    if (w > 0 && h > 0) {
                        try {
                            Method mExcl = findMethod(View.class, "setSystemGestureExclusionRects", List.class);
                            if (mExcl != null) {
                                mExcl.invoke(v, Collections.singletonList(new Rect(0, 0, w, h)));
                            }
                        } catch (Throwable ignored) {}
                    }
                }
            });

            int edgeFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;

            DisplayMetrics dm = ctx.getResources().getDisplayMetrics();
            int edgeW = dp(ctx, 16);
            int edgeH = dp(ctx, 66);

            mEdgeLp = new WindowManager.LayoutParams(
                    edgeW,
                    edgeH,
                    2020 /* TYPE_VOLUME_OVERLAY */,
                    edgeFlags,
                    PixelFormat.TRANSLUCENT);
            // ALWAYS use TOP | START so x can smoothly glide between Left (0) and Right (screenW - edgeW)!
            mEdgeLp.gravity = Gravity.TOP | Gravity.START;
            mEdgeLp.x = mDockedLeft ? 0 : Math.max(0, dm.widthPixels - edgeW);
            mEdgeLp.y = clampEdgeY(Math.round(dm.heightPixels * mEdgeYFrac), dm.heightPixels, edgeH);
            mEdgeLp.setTitle("MuyuAudioEdgeTab");

            // Full 2D drag across screen (Left/Right edge docking + any vertical height)
            // + natural Tap OR Quick Inward Swipe to open sidebar right at the handle's exact position!
            mEdgeTab.setOnTouchListener(new View.OnTouchListener() {
                private float downRawX, downRawY;
                private int startLpX, startLpY;
                private long downTimeMs;
                private boolean dragging;

                @Override
                public boolean onTouch(View v, MotionEvent ev) {
                    DisplayMetrics curDm = mCtx.getResources().getDisplayMetrics();
                    int scrW = Math.max(320, curDm.widthPixels);
                    int scrH = Math.max(320, curDm.heightPixels);
                    int tabW = mEdgeLp.width > 0 ? mEdgeLp.width : dp(mCtx, 28);
                    int tabH = mEdgeLp.height > 0 ? mEdgeLp.height : dp(mCtx, 64);

                    switch (ev.getActionMasked()) {
                        case MotionEvent.ACTION_DOWN:
                            if (mEdgeSnapAnim != null) { mEdgeSnapAnim.cancel(); mEdgeSnapAnim = null; }
                            downRawX = ev.getRawX();
                            downRawY = ev.getRawY();
                            startLpX = mEdgeLp.x;
                            startLpY = mEdgeLp.y;
                            downTimeMs = SystemClock.uptimeMillis();
                            dragging = false;
                            return true;

                        case MotionEvent.ACTION_MOVE: {
                            float dx = ev.getRawX() - downRawX;
                            float dy = ev.getRawY() - downRawY;
                            if (!dragging && Math.hypot(dx, dy) > dp(mCtx, 8)) {
                                dragging = true;
                                mIsDraggingEdge = true;
                                styleEdgeTab(true);
                                mEdgeTab.animate().scaleX(1.06f).scaleY(1.06f).setDuration(100).start();
                            }
                            if (dragging && mEdgeAttached && mWm != null) {
                                int nx = Math.max(0, Math.min(scrW - tabW, Math.round(startLpX + dx)));
                                int ny = clampEdgeY(Math.round(startLpY + dy), scrH, tabH);
                                mEdgeLp.x = nx;
                                mEdgeLp.y = ny;
                                try { mWm.updateViewLayout(mEdgeTab, mEdgeLp); } catch (Throwable ignored) {}
                            }
                            return true;
                        }

                        case MotionEvent.ACTION_UP:
                        case MotionEvent.ACTION_CANCEL: {
                            float dx = ev.getRawX() - downRawX;
                            float dy = ev.getRawY() - downRawY;
                            long dt = SystemClock.uptimeMillis() - downTimeMs;
                            mEdgeTab.animate().scaleX(1f).scaleY(1f).setDuration(120).start();

                            // Quick short inward flick (<92dp, <210ms): opens sidebar without relocating edge tab!
                            // Any drag further than 92dp or slower than 210ms is a deliberate 2D reposition (Left/Right edge)!
                            float inwardDx = mDockedLeft ? dx : -dx;
                            boolean isQuickInwardSwipe = dragging && dt < 210L
                                    && inwardDx > dp(mCtx, 24)
                                    && inwardDx < dp(mCtx, 92)
                                    && Math.abs(dy) < dp(mCtx, 28);

                            if (!dragging || isQuickInwardSwipe) {
                                mIsDraggingEdge = false;
                                if (isQuickInwardSwipe) {
                                    mEdgeLp.x = mDockedLeft ? 0 : Math.max(0, scrW - tabW);
                                    mEdgeLp.y = startLpY;
                                    try { if (mEdgeAttached && mWm != null) mWm.updateViewLayout(mEdgeTab, mEdgeLp); } catch (Throwable ignored) {}
                                }
                                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                                openSidebar();
                                return true;
                            }

                            // 2D Drag release -> dock magnetically to LEFT or RIGHT edge!
                            int centerX = mEdgeLp.x + tabW / 2;
                            boolean snapLeft = centerX < (scrW / 2);
                            mDockedLeft = snapLeft;
                            mEdgeYFrac = Math.max(0.06f, Math.min(0.88f, mEdgeLp.y / (float) scrH));
                            saveDockPrefs();
                            animateEdgeSnapTo(snapLeft ? 0 : Math.max(0, scrW - tabW));
                            v.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
                            return true;
                        }
                    }
                    return false;
                }
            });

            // Build expanded Side Audio Telemetry & Control Sidebar
            mPanelRoot = new LinearLayout(ctx);
            mPanelRoot.setOrientation(LinearLayout.VERTICAL);
            mPanelRoot.setElevation(dp(ctx, 14));

            // Allow swiping the open panel outward toward its docked edge OR tapping outside to dismiss!
            mPanelRoot.setOnTouchListener(new View.OnTouchListener() {
                private float pDownX, pDownY;
                @Override
                public boolean onTouch(View v, MotionEvent ev) {
                    if (ev.getActionMasked() == MotionEvent.ACTION_OUTSIDE) {
                        closeSidebar();
                        return true;
                    }
                    if (ev.getActionMasked() == MotionEvent.ACTION_DOWN) {
                        pDownX = ev.getRawX();
                        pDownY = ev.getRawY();
                    } else if (ev.getActionMasked() == MotionEvent.ACTION_UP) {
                        float dx = ev.getRawX() - pDownX;
                        float dy = ev.getRawY() - pDownY;
                        float outwardDx = mDockedLeft ? -dx : dx;
                        if (outwardDx > dp(mCtx, 44) && Math.abs(dy) < dp(mCtx, 60)) {
                            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                            closeSidebar();
                            return true;
                        }
                    }
                    return false;
                }
            });

            int panelFlags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;

            mPanelLp = new WindowManager.LayoutParams(
                    dp(ctx, 278),
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    2020 /* TYPE_VOLUME_OVERLAY */,
                    panelFlags,
                    PixelFormat.TRANSLUCENT);
            mPanelLp.gravity = Gravity.TOP | (mDockedLeft ? Gravity.START : Gravity.END);
            mPanelLp.x = dp(ctx, 10);
            mPanelLp.y = mEdgeLp.y;
            mPanelLp.setTitle("MuyuAudioSidebar");
        }

        private int clampEdgeY(int y, int scrH, int tabH) {
            int minY = dp(mCtx, 48);
            int maxY = Math.max(minY + 1, scrH - tabH - dp(mCtx, 48));
            return Math.max(minY, Math.min(maxY, y));
        }

        private void saveDockPrefs() {
            try {
                mPrefs.edit()
                        .putBoolean(KEY_DOCKED_LEFT, mDockedLeft)
                        .putFloat(KEY_EDGE_Y_FRAC, mEdgeYFrac)
                        .apply();
            } catch (Throwable ignored) {}
        }

        private void syncEdgeBoundsForCurrentScreen() {
            DisplayMetrics dm = mCtx.getResources().getDisplayMetrics();
            int scrW = Math.max(320, dm.widthPixels);
            int scrH = Math.max(320, dm.heightPixels);
            int tabW = mLastPlaying ? dp(mCtx, 23) : dp(mCtx, 16);
            int tabH = mLastPlaying ? dp(mCtx, 74) : dp(mCtx, 64);
            int newX = mDockedLeft ? 0 : Math.max(0, scrW - tabW);
            int newY = clampEdgeY(Math.round(scrH * mEdgeYFrac), scrH, tabH);
            boolean changed = (mEdgeLp.width != tabW || mEdgeLp.height != tabH
                    || (!mIsDraggingEdge && (mEdgeLp.x != newX || mEdgeLp.y != newY)));
            mEdgeLp.width = tabW;
            mEdgeLp.height = tabH;
            if (!mIsDraggingEdge) {
                mEdgeLp.x = newX;
                mEdgeLp.y = newY;
            }
            if (changed && mEdgeAttached && mWm != null && !mIsDraggingEdge) {
                try { mWm.updateViewLayout(mEdgeTab, mEdgeLp); } catch (Throwable ignored) {}
            }
        }

        private void animateEdgeSnapTo(final int targetX) {
            if (mEdgeSnapAnim != null) mEdgeSnapAnim.cancel();
            final int startX = mEdgeLp.x;
            mEdgeSnapAnim = ValueAnimator.ofInt(startX, targetX);
            mEdgeSnapAnim.setDuration(210L);
            mEdgeSnapAnim.setInterpolator(new DecelerateInterpolator(2.2f));
            mEdgeSnapAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(ValueAnimator animation) {
                    if (!mEdgeAttached || mWm == null) return;
                    mEdgeLp.x = (Integer) animation.getAnimatedValue();
                    try { mWm.updateViewLayout(mEdgeTab, mEdgeLp); } catch (Throwable ignored) {}
                }
            });
            mEdgeSnapAnim.addListener(new AnimatorListenerAdapter() {
                @Override
                public void onAnimationEnd(Animator animation) {
                    mIsDraggingEdge = false;
                    mEdgeLp.x = targetX;
                    styleEdgeTab(false);
                    if (mEdgeAttached && mWm != null) {
                        try { mWm.updateViewLayout(mEdgeTab, mEdgeLp); } catch (Throwable ignored) {}
                    }
                }
            });
            mEdgeSnapAnim.start();
        }

        void start() {
            if (mStarted) return;
            mStarted = true;
            sMain.postDelayed(mPollTick, 1200L);
        }

        void pollOnceNow() {
            boolean interactive = (mPm == null) || mPm.isInteractive();
            boolean locked = (mKm != null) && mKm.isKeyguardLocked();
            if (!interactive || locked) {
                detachEdge();
                if (mPanelOpen) closeSidebar();
                return;
            }
            final boolean needFullMixer = mPanelOpen;
            sMixerIo.execute(new Runnable() {
                @Override
                public void run() {
                    final JSONObject json = routerHttpRequest("GET", needFullMixer ? "/mixer" : "/telemetry", null);
                    if (json != null && json.optBoolean("ok", false)) {
                        if (needFullMixer) sLastMixerJson = json;
                        JSONObject tel = json.optJSONObject("telemetry");
                        if (tel != null && sBtBridge != null) {
                            String tier = tel.optString("desiredBtLlTier", "");
                            if (tier.isEmpty()) {
                                tier = tel.optBoolean("requestBtLowLatency", false) ? "ull" : "hq";
                            }
                            sBtBridge.syncDesiredLowLatency(tier);
                            int musicSr = tel.optInt("desiredBtMusicSr", 0);
                            int musicBits = tel.optInt("desiredBtMusicBits", 24);
                            sBtBridge.syncDesiredMusicSampleRate(musicSr, musicBits);
                        }
                    }
                    sMain.post(new Runnable() {
                        @Override
                        public void run() {
                            applyTelemetry(json);
                        }
                    });
                }
            });
        }

        private void applyTelemetry(JSONObject json) {
            boolean interactive = (mPm == null) || mPm.isInteractive();
            boolean locked = (mKm != null) && mKm.isKeyguardLocked();
            if (!interactive || locked) {
                detachEdge();
                return;
            }
            if (json == null || !json.optBoolean("ok", false)) {
                mFailStreak++;
                if (mFailStreak >= 6 && !mIsDraggingEdge) detachEdge();
                return;
            }
            mFailStreak = 0;
            JSONObject tel = json.optJSONObject("telemetry");
            if (tel == null) {
                return;
            }
            mSidebarEnabled = tel.optBoolean("sidebarEnabled", true);
            mLastPlaying = tel.optBoolean("isPlaying", false);
            mLastBpOn = tel.optBoolean("bitPerfectActive", false);
            mLastGameLl = tel.optBoolean("gameModeEngaged", false);
            mLastCastOn = (tel.optInt("activeDeviceType", 0) == 25);
            mLastSrHz = tel.optInt("sampleRateHz", 0);

            if (!mSidebarEnabled) {
                detachEdge();
                if (mPanelOpen) closeSidebar();
                return;
            }

            if (mPanelOpen) {
                detachEdge();
                if (!mDraggingSlider) {
                    String sig = computeSidebarSignature(json);
                    if (!sig.equals(mLastSidebarSig)) {
                        mLastSidebarSig = sig;
                        rebuildSidebarContent(json);
                        positionPanelAnchoredToEdge();
                    } else {
                        syncMasterVolumeLive();
                    }
                }
            } else if (!mIsDraggingEdge) {
                mLastSidebarSig = "";
                syncEdgeBoundsForCurrentScreen();
                styleEdgeTab(false);
                attachEdge();
            }
        }

        private void styleEdgeTab(boolean floating) {
            mEdgeTab.updateState(mDockedLeft, floating, mLastPlaying, mLastBpOn, mLastGameLl, mLastCastOn, mLastSrHz);
        }

        private void positionPanelAnchoredToEdge() {
            DisplayMetrics dm = mCtx.getResources().getDisplayMetrics();
            int scrW = Math.max(320, dm.widthPixels);
            int scrH = Math.max(320, dm.heightPixels);
            int panelW = Math.min(dp(mCtx, 296), scrW - dp(mCtx, 24));
            int maxH = Math.max(dp(mCtx, 220), scrH - dp(mCtx, 92));

            mPanelRoot.measure(
                    View.MeasureSpec.makeMeasureSpec(panelW, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(maxH, View.MeasureSpec.AT_MOST));
            int measuredH = Math.min(maxH, Math.max(dp(mCtx, 170), mPanelRoot.getMeasuredHeight()));

            int edgeH = mEdgeLp.height > 0 ? mEdgeLp.height : dp(mCtx, 56);
            int edgeCenterY = mEdgeLp.y + (edgeH / 2);
            int desiredY = edgeCenterY - (measuredH / 2);
            int minY = dp(mCtx, 40);
            int maxY = Math.max(minY, scrH - measuredH - dp(mCtx, 40));

            mPanelLp.width = panelW;
            mPanelLp.height = WindowManager.LayoutParams.WRAP_CONTENT;
            mPanelLp.gravity = Gravity.TOP | (mDockedLeft ? Gravity.START : Gravity.END);
            mPanelLp.x = dp(mCtx, 10);
            mPanelLp.y = Math.max(minY, Math.min(maxY, desiredY));

            if (mPanelAttached && mWm != null) {
                try { mWm.updateViewLayout(mPanelRoot, mPanelLp); } catch (Throwable ignored) {}
            }
        }

        void openSidebarWithDevicePicker() {
            mDevicePickerOpen = true;
            openSidebar();
        }

        void openSidebar() {
            mPanelOpen = true;
            mLastSidebarSig = "";
            detachEdge();
            rebuildSidebarContent(sLastMixerJson);
            positionPanelAnchoredToEdge();
            if (!mPanelAttached && mWm != null) {
                try {
                    mWm.addView(mPanelRoot, mPanelLp);
                    mPanelAttached = true;
                } catch (Throwable t) {
                    Log.w(TAG, "Failed attaching Audio Sidebar", t);
                    return;
                }
            }
            mPanelRoot.animate().cancel();
            mPanelRoot.setAlpha(0f);
            mPanelRoot.getViewTreeObserver().addOnPreDrawListener(new ViewTreeObserver.OnPreDrawListener() {
                @Override
                public boolean onPreDraw() {
                    mPanelRoot.getViewTreeObserver().removeOnPreDrawListener(this);
                    if (!mPanelOpen || !mPanelAttached) return true;
                    float w = mPanelRoot.getWidth();
                    float h = mPanelRoot.getHeight();
                    float startTx = mDockedLeft ? -dp(mCtx, 22) : dp(mCtx, 22);
                    mPanelRoot.setPivotX(mDockedLeft ? 0f : w);
                    mPanelRoot.setPivotY(h * 0.5f);
                    mPanelRoot.setAlpha(0f);
                    mPanelRoot.setScaleX(0.94f);
                    mPanelRoot.setScaleY(0.97f);
                    mPanelRoot.setTranslationX(startTx);
                    mPanelRoot.animate()
                            .alpha(1f)
                            .scaleX(1f)
                            .scaleY(1f)
                            .translationX(0f)
                            .setDuration(240)
                            .setInterpolator(new PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f))
                            .setListener(null)
                            .start();
                    return false;
                }
            });
            pollOnceNow();
        }

        void closeSidebar() {
            mPanelOpen = false;
            mDevicePickerOpen = false;
            mLastSidebarSig = "";
            if (!mPanelAttached) {
                if (mSidebarEnabled) {
                    syncEdgeBoundsForCurrentScreen();
                    styleEdgeTab(false);
                    attachEdge();
                }
                return;
            }
            float endTx = mDockedLeft ? -dp(mCtx, 32) : dp(mCtx, 32);
            mPanelRoot.animate().cancel();
            mPanelRoot.animate()
                    .alpha(0f)
                    .scaleX(0.95f)
                    .scaleY(0.96f)
                    .translationX(endTx)
                    .setDuration(180)
                    .setInterpolator(new PathInterpolator(0.3f, 0f, 0.8f, 0.15f))
                    .setListener(new AnimatorListenerAdapter() {
                        @Override
                        public void onAnimationEnd(Animator animation) {
                            if (!mPanelOpen) {
                                detachPanel();
                                if (mSidebarEnabled) {
                                    syncEdgeBoundsForCurrentScreen();
                                    styleEdgeTab(false);
                                    attachEdge();
                                }
                            }
                        }
                    })
                    .start();
        }

        private void flipDockSide() {
            mDockedLeft = !mDockedLeft;
            saveDockPrefs();
            syncEdgeBoundsForCurrentScreen();
            if (mPanelOpen) {
                rebuildSidebarContent(sLastMixerJson);
                positionPanelAnchoredToEdge();
            } else {
                styleEdgeTab(false);
            }
        }

        private void rebuildSidebarContent(JSONObject json) {
            mPanelRoot.removeAllViews();
            Resources res = mCtx.getResources();
            boolean dark = (res.getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;

            int accent100 = sysColor(res, "system_accent1_100", 0xFFD3E3FD);
            int accent200 = sysColor(res, "system_accent1_200", 0xFFA8C7FA);
            int accent600 = sysColor(res, "system_accent1_600", 0xFF1B6EF3);
            int accent900 = sysColor(res, "system_accent1_900", 0xFF062E6F);
            int neutral50 = sysColor(res, "system_neutral1_50", 0xFFF8F9FA);
            int neutral800 = sysColor(res, "system_neutral1_800", 0xFF1E222B);
            int neutral900 = sysColor(res, "system_neutral1_900", 0xFF12151C);
            int n2_200 = sysColor(res, "system_neutral2_200", 0xFFB8C0CE);
            int n2_600 = sysColor(res, "system_neutral2_600", 0xFF5A6370);

            int cSurf = dark ? withAlpha(neutral900, 244) : withAlpha(neutral50, 248);
            int cCard = dark ? withAlpha(neutral800, 215) : 0xFFEFF4FB;
            int cPillOff = dark ? 0xFF252A36 : 0xFFE3EBF6;
            int cAcc = dark ? accent200 : accent600;
            int cOnAcc = dark ? accent900 : Color.WHITE;
            int cTxt = dark ? neutral50 : neutral900;
            int cSub = dark ? n2_200 : n2_600;
            int cEmerald = dark ? 0xFF34D399 : 0xFF0F8A5F;
            int cEmeraldBg = dark ? 0xFF103326 : 0xFFD4F5E7;
            int cSky = dark ? 0xFF38BDF8 : 0xFF0284C7;
            int cSkyBg = dark ? 0xFF0E2B3D : 0xFFD8EFFD;

            JSONObject tel = json != null ? json.optJSONObject("telemetry") : null;
            boolean isPlaying = tel != null && tel.optBoolean("isPlaying", false);
            int sr = tel != null ? tel.optInt("sampleRateHz", 48000) : 48000;
            int trackSr = tel != null ? tel.optInt("trackSampleRateHz", 0) : 0;
            int trackBits = tel != null ? tel.optInt("trackBitDepth", 16) : 16;
            String srcLabel = tel != null ? tel.optString("sourceAppLabel", "") : "";
            int bits = tel != null ? tel.optInt("bitDepth", 24) : 24;
            String codec = tel != null ? tel.optString("codecName", "PCM") : "PCM";
            String devName = tel != null ? tel.optString("activeDeviceName", "Built-in Speaker") : "Built-in Speaker";
            String pipe = tel != null ? tel.optString("pipelineMode", "Idle") : "Idle";
            final boolean autoBp = tel == null || tel.optBoolean("autoBitPerfect", true);
            boolean bpAct = tel != null && tel.optBoolean("bitPerfectActive", false);
            String bpStat = tel != null ? tel.optString("bitPerfectStatus", bpAct ? "ON" : "OFF") : "OFF";
            int latMs = tel != null ? tel.optInt("latencyMs", 0) : 0;
            final String llMode = tel != null ? tel.optString("lowLatencyMode", "auto_game") : "auto_game";
            boolean gameLl = tel != null && tel.optBoolean("gameModeEngaged", false);
            final boolean mafOn = json != null && json.optBoolean("multiAudioFocus", false);

            GradientDrawable bg = new GradientDrawable();
            bg.setColor(cSurf);
            bg.setCornerRadius(dp(mCtx, 22));
            bg.setStroke(dp(mCtx, 1f), bpAct ? withAlpha(cEmerald, 130) : (gameLl ? withAlpha(cSky, 130) : withAlpha(cAcc, 78)));
            mPanelRoot.setBackground(bg);
            mPanelRoot.setPadding(dp(mCtx, 12), dp(mCtx, 10), dp(mCtx, 12), dp(mCtx, 12));

            // 1. Ultra-clean icon-driven Header: dot + "Audio" + [⇄] [✕] [◂/▸]
            LinearLayout hdr = new LinearLayout(mCtx);
            hdr.setOrientation(LinearLayout.HORIZONTAL);
            hdr.setGravity(Gravity.CENTER_VERTICAL);

            View hdrDot = new View(mCtx);
            GradientDrawable hdBg = new GradientDrawable();
            hdBg.setShape(GradientDrawable.OVAL);
            hdBg.setColor(bpAct ? cEmerald : (gameLl ? cSky : (isPlaying ? cAcc : cSub)));
            hdrDot.setBackground(hdBg);
            LinearLayout.LayoutParams hdLp = new LinearLayout.LayoutParams(dp(mCtx, 7), dp(mCtx, 7));
            hdLp.rightMargin = dp(mCtx, 7);
            hdr.addView(hdrDot, hdLp);

            TextView tvTitle = new TextView(mCtx);
            tvTitle.setText("Audio");
            tvTitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13.5f);
            tvTitle.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            tvTitle.setTextColor(cTxt);
            hdr.addView(tvTitle, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            // Compact live Xiaomi Focus Pen status pill inside Sidebar header (moves pen battery cleanly into UI!)
            JSONObject penSt = readFocusPenStateFile();
            if (penSt != null && penSt.optBoolean("ok", false)) {
                int pSoc = penSt.optInt("soc", -1);
                boolean pChg = penSt.optBoolean("charging", false);
                boolean pDocked = penSt.optBoolean("docked", false);
                boolean pBt = penSt.optBoolean("btConnected", false);
                if (pDocked || pBt || pSoc >= 0) {
                    TextView penChip = new TextView(mCtx);
                    String pTxt = "✎ " + (pSoc >= 0 ? (pSoc + "%") : "Pen") + (pChg ? " ⚡" : "");
                    penChip.setText(pTxt);
                    penChip.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                    penChip.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                    penChip.setTextColor(pChg ? cEmerald : cAcc);
                    penChip.setPadding(dp(mCtx, 8), dp(mCtx, 4), dp(mCtx, 8), dp(mCtx, 4));
                    GradientDrawable pBg = new GradientDrawable();
                    pBg.setColor(pChg ? cEmeraldBg : cCard);
                    pBg.setCornerRadius(dp(mCtx, 11));
                    penChip.setBackground(pBg);
                    LinearLayout.LayoutParams pLp = new LinearLayout.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    pLp.rightMargin = dp(mCtx, 6);
                    penChip.setLayoutParams(pLp);
                    penChip.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                            closeSidebar();
                            try {
                                Intent it = new Intent();
                                it.setClassName("com.muyu.focuspen", "com.muyu.focuspen.MainActivity");
                                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                mCtx.startActivity(it);
                            } catch (Throwable ignored) {}
                        }
                    });
                    hdr.addView(penChip);
                }
            }

            TextView btnFlip = makeIconBtn("⇄", cCard, cSub);
            btnFlip.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    flipDockSide();
                }
            });
            hdr.addView(btnFlip);

            TextView btnHide = makeIconBtn("✕", cCard, cSub);
            LinearLayout.LayoutParams hideLp = new LinearLayout.LayoutParams(dp(mCtx, 26), dp(mCtx, 26));
            hideLp.leftMargin = dp(mCtx, 5);
            btnHide.setLayoutParams(hideLp);
            btnHide.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    mSidebarEnabled = false;
                    closeSidebar();
                    sMixerIo.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                JSONObject req = new JSONObject();
                                req.put("enabled", false);
                                routerHttpRequest("POST", "/set_sidebar_enabled", req.toString());
                            } catch (Throwable ignored) {}
                        }
                    });
                }
            });
            hdr.addView(btnHide);

            TextView btnCollapse = makeIconBtn(mDockedLeft ? "◂" : "▸", cAcc, cOnAcc);
            LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(dp(mCtx, 26), dp(mCtx, 26));
            colLp.leftMargin = dp(mCtx, 5);
            btnCollapse.setLayoutParams(colLp);
            btnCollapse.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    closeSidebar();
                }
            });
            hdr.addView(btnCollapse);
            mPanelRoot.addView(hdr);

            String srStr = formatKhzLabel(sr);

            // 2. Hero Audio Card: Device + Status Pill + Big Rate + Compact Signal Chain
            LinearLayout infoCard = makeSidebarCard(cCard);
            LinearLayout topLine = new LinearLayout(mCtx);
            topLine.setOrientation(LinearLayout.HORIZONTAL);
            topLine.setGravity(Gravity.CENTER_VERTICAL);

            TextView tvDev = new TextView(mCtx);
            tvDev.setText(devName + (mDevicePickerOpen ? " ▴" : " ▾"));
            tvDev.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            tvDev.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            tvDev.setTextColor(mDevicePickerOpen ? cAcc : cTxt);
            tvDev.setSingleLine(true);
            tvDev.setEllipsize(TextUtils.TruncateAt.END);
            tvDev.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    mDevicePickerOpen = !mDevicePickerOpen;
                    mLastSidebarSig = "";
                    rebuildSidebarContent(sLastMixerJson != null ? sLastMixerJson : json);
                    positionPanelAnchoredToEdge();
                }
            });
            topLine.addView(tvDev, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView bpBadge = makeSmallPill(
                    gameLl ? "GAME ULL" : bpStat,
                    bpAct ? cEmeraldBg : (gameLl ? cSkyBg : cPillOff),
                    bpAct ? cEmerald : (gameLl ? cSky : cSub));
            bpBadge.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.8f);
            bpBadge.setPadding(dp(mCtx, 8), dp(mCtx, 3), dp(mCtx, 8), dp(mCtx, 3));
            topLine.addView(bpBadge);
            infoCard.addView(topLine);

            LinearLayout rateRow = new LinearLayout(mCtx);
            rateRow.setOrientation(LinearLayout.HORIZONTAL);
            rateRow.setGravity(Gravity.CENTER_VERTICAL);
            rateRow.setPadding(0, dp(mCtx, 5), 0, 0);

            TextView tvFormat = new TextView(mCtx);
            tvFormat.setText(srStr + " · " + bits + "-bit");
            tvFormat.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15.5f);
            tvFormat.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            tvFormat.setTextColor(bpAct ? cEmerald : (gameLl ? cSky : cAcc));
            rateRow.addView(tvFormat, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            TextView tvSubCodec = new TextView(mCtx);
            String meta = codec + (latMs > 0 ? (" · " + latMs + "ms") : "");
            tvSubCodec.setText(meta);
            tvSubCodec.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
            tvSubCodec.setTextColor(cSub);
            tvSubCodec.setSingleLine(true);
            rateRow.addView(tvSubCodec);
            infoCard.addView(rateRow);

            // Compact Source -> Output bar ONLY while playing (clean, zero fluff!)
            if (isPlaying && trackSr > 0) {
                boolean rateMatched = (trackSr == sr);
                TextView tvChain = new TextView(mCtx);
                String srcName = srcLabel.isEmpty() ? "Track" : srcLabel;
                tvChain.setText("♫ " + srcName + "  " + formatKhzLabel(trackSr) + "/" + trackBits + "b  →  "
                        + srStr + "/" + bits + "b" + (rateMatched ? "  ✓" : ""));
                tvChain.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.2f);
                tvChain.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                tvChain.setTextColor(rateMatched ? cEmerald : cSub);
                tvChain.setSingleLine(true);
                tvChain.setEllipsize(TextUtils.TruncateAt.END);
                tvChain.setPadding(dp(mCtx, 8), dp(mCtx, 4), dp(mCtx, 8), dp(mCtx, 4));
                GradientDrawable chBg = new GradientDrawable();
                chBg.setColor(rateMatched ? cEmeraldBg : cPillOff);
                chBg.setCornerRadius(dp(mCtx, 8));
                tvChain.setBackground(chBg);
                LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                chLp.topMargin = dp(mCtx, 6);
                infoCard.addView(tvChain, chLp);
            } else {
                TextView tvIdle = new TextView(mCtx);
                tvIdle.setText(isPlaying ? pipe : (autoBp ? "Idle · Auto Bit-Perfect ready" : "Idle · Auto Bit-Perfect off"));
                tvIdle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                tvIdle.setTextColor(cSub);
                tvIdle.setPadding(0, dp(mCtx, 3), 0, 0);
                infoCard.addView(tvIdle);
            }
            mPanelRoot.addView(infoCard);

            // 2b. Inline 1-Tap Output Device Switcher (expands right below Hero Card when device name tapped!)
            if (mDevicePickerOpen) {
                LinearLayout pickCard = makeSidebarCard(cCard);
                TextView tvPickHdr = new TextView(mCtx);
                tvPickHdr.setText("SWITCH OUTPUT DEVICE");
                tvPickHdr.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.2f);
                tvPickHdr.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                tvPickHdr.setTextColor(cSub);
                tvPickHdr.setPadding(0, 0, 0, dp(mCtx, 4));
                pickCard.addView(tvPickHdr);

                JSONObject activeDevObj = null;
                JSONArray actDevs = json != null ? json.optJSONArray("activePlaybackDevices") : null;
                if (actDevs != null && actDevs.length() > 0) activeDevObj = actDevs.optJSONObject(0);
                int curOutType = tel != null ? tel.optInt("activeDeviceType", 0) : 0;
                String curOutAddr = activeDevObj != null ? activeDevObj.optString("address", "") : "";

                // Always offer System Default (Auto) first
                addSidebarOutputChoice(pickCard, "System Default (Auto)", 0, "", false, cAcc, cOnAcc, cPillOff, cTxt);

                JSONArray outs = json != null ? json.optJSONArray("outputs") : null;
                if (outs != null) {
                    int shown = 0;
                    for (int i = 0; i < outs.length() && shown < 5; i++) {
                        JSONObject o = outs.optJSONObject(i);
                        if (o == null) continue;
                        int ot = o.optInt("type", 0);
                        String oAddr = o.optString("address", "");
                        String oName = o.optString("name", "Audio Output");
                        boolean isActive = (ot == curOutType && (curOutAddr.isEmpty() || curOutAddr.equals(oAddr)));
                        if (!isActive && (ot == 1 || ot == 7)) continue;
                        addSidebarOutputChoice(pickCard, oName, ot, oAddr, isActive, cAcc, cOnAcc, cPillOff, cTxt);
                        shown++;
                    }
                }
                mPanelRoot.addView(pickCard);
            }

            // 3. Single-Row 3-Pill Quick Controls: [Auto BP] [Game ULL] [Multi]
            LinearLayout ctrlRow = new LinearLayout(mCtx);
            ctrlRow.setOrientation(LinearLayout.HORIZONTAL);
            LinearLayout.LayoutParams crLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            crLp.topMargin = dp(mCtx, 8);
            ctrlRow.setLayoutParams(crLp);

            TextView btnAutoBp = makeToggleChip("Auto BP", autoBp, cEmeraldBg, cEmerald, cPillOff, cSub);
            btnAutoBp.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    sMixerIo.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                JSONObject req = new JSONObject();
                                req.put("enabled", !autoBp);
                                routerHttpRequest("POST", "/set_auto_bit_perfect", req.toString());
                                pollOnceNow();
                            } catch (Throwable ignored) {}
                        }
                    });
                }
            });
            ctrlRow.addView(btnAutoBp, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

            boolean forceLl = "always".equals(llMode) || "always_ull".equals(llMode);
            TextView btnLl = makeToggleChip(forceLl ? "ULL ON" : "Game ULL",
                    forceLl || gameLl, cSkyBg, cSky, cPillOff, cSub);
            LinearLayout.LayoutParams llLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            llLp.leftMargin = dp(mCtx, 6);
            btnLl.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    final String nextMode = ("always".equals(llMode) || "always_ull".equals(llMode))
                            ? "auto_game" : "always_ull";
                    if (sBtBridge != null) {
                        sBtBridge.syncDesiredLowLatency("always_ull".equals(nextMode) ? "ull" : "hq");
                    }
                    sMixerIo.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                JSONObject req = new JSONObject();
                                req.put("mode", nextMode);
                                routerHttpRequest("POST", "/set_low_latency_mode", req.toString());
                                pollOnceNow();
                            } catch (Throwable ignored) {}
                        }
                    });
                }
            });
            ctrlRow.addView(btnLl, llLp);

            TextView btnMaf = makeToggleChip("Multi", mafOn, cAcc, cOnAcc, cPillOff, cSub);
            LinearLayout.LayoutParams mLp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            mLp.leftMargin = dp(mCtx, 6);
            btnMaf.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    sMixerIo.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                JSONObject req = new JSONObject();
                                req.put("enabled", !mafOn);
                                routerHttpRequest("POST", "/set_multi_audio_focus", req.toString());
                                pollOnceNow();
                            } catch (Throwable ignored) {}
                        }
                    });
                }
            });
            ctrlRow.addView(btnMaf, mLp);
            mPanelRoot.addView(ctrlRow);

            // 4. Quick Launch Action Bar: Dolby Atmos + Wireless Display Receiver (1-tap!)
            String activeEffect = tel != null ? tel.optString("activeEffect", "") : "";
            boolean hasDolbyPkg = false;
            try {
                mCtx.getPackageManager().getPackageInfo("co.aospa.dolby", 0);
                hasDolbyPkg = true;
            } catch (Throwable ignored) {}
            boolean hasCastSinkPkg = false;
            try {
                mCtx.getPackageManager().getPackageInfo("com.muyu.wfdsink", 0);
                hasCastSinkPkg = true;
            } catch (Throwable ignored) {}
            boolean showDolby = !activeEffect.isEmpty() || hasDolbyPkg;
            if (showDolby || hasCastSinkPkg) {
                LinearLayout qaRow = new LinearLayout(mCtx);
                qaRow.setOrientation(LinearLayout.HORIZONTAL);
                LinearLayout.LayoutParams qaLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                qaLp.topMargin = dp(mCtx, 7);
                if (showDolby) {
                    boolean fxOn = !activeEffect.isEmpty();
                    String fxTxt = hasCastSinkPkg
                            ? (fxOn ? ("✦ " + ("Dolby Atmos".equals(activeEffect) ? "Dolby" : activeEffect) + " ↗") : "Dolby OFF ↗")
                            : (fxOn ? ("✦ " + activeEffect + " Active ↗") : "Dolby Atmos (OFF) ↗");
                    TextView fxPill = makeSmallPill(
                            fxTxt,
                            fxOn ? cSkyBg : cPillOff,
                            fxOn ? cSky : cSub);
                    fxPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
                    fxPill.setGravity(Gravity.CENTER);
                    fxPill.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                            closeSidebar();
                            try {
                                Intent di = new Intent();
                                di.setClassName("co.aospa.dolby", "co.aospa.dolby.DolbyActivity");
                                di.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                mCtx.startActivity(di);
                            } catch (Throwable ignored) {}
                        }
                    });
                    qaRow.addView(fxPill, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1.15f));
                }
                if (hasCastSinkPkg) {
                    boolean castActive = (tel != null && tel.optInt("activeDeviceType", 0) == 25);
                    TextView castPill = makeSmallPill(
                            castActive ? "✦ Cast Active ↗" : "Cast Rx ↗",
                            castActive ? cEmeraldBg : cPillOff,
                            castActive ? cEmerald : cTxt);
                    castPill.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f);
                    castPill.setGravity(Gravity.CENTER);
                    castPill.setOnClickListener(new View.OnClickListener() {
                        @Override public void onClick(View v) {
                            v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                            closeSidebar();
                            try {
                                Intent ci = new Intent();
                                ci.setClassName("com.muyu.wfdsink", "com.muyu.wfdsink.MainActivity");
                                ci.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                                mCtx.startActivity(ci);
                            } catch (Throwable ignored) {}
                        }
                    });
                    LinearLayout.LayoutParams cLp = new LinearLayout.LayoutParams(
                            0, ViewGroup.LayoutParams.WRAP_CONTENT, 0.9f);
                    if (showDolby) cLp.leftMargin = dp(mCtx, 6);
                    qaRow.addView(castPill, cLp);
                }
                mPanelRoot.addView(qaRow, qaLp);
            }

            // Quick Volume Control Card (Master Output Volume + Per-App Live Volume Sliders)
            {
                LinearLayout volCard = makeSidebarCard(cCard);
                AudioManager am = (AudioManager) mCtx.getSystemService(Context.AUDIO_SERVICE);
                final int maxVol = am != null ? Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC)) : 15;
                int curStreamVol = am != null ? am.getStreamVolume(AudioManager.STREAM_MUSIC) : 8;
                int curMasterPct = Math.round(curStreamVol * 100f / maxVol);

                LinearLayout mTop = new LinearLayout(mCtx);
                mTop.setOrientation(LinearLayout.HORIZONTAL);
                mTop.setGravity(Gravity.CENTER_VERTICAL);
                TextView tvMaster = new TextView(mCtx);
                tvMaster.setText("OUTPUT VOLUME");
                tvMaster.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.2f);
                tvMaster.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                tvMaster.setTextColor(cSub);
                mTop.addView(tvMaster, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                final TextView tvMasterPct = new TextView(mCtx);
                tvMasterPct.setText(curMasterPct + "%");
                tvMasterPct.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.5f);
                tvMasterPct.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                tvMasterPct.setTextColor(cTxt);
                mTop.addView(tvMasterPct);
                volCard.addView(mTop);

                final ThickPillSliderView masterSlider = new ThickPillSliderView(mCtx, 16.5f);
                masterSlider.setMax(100);
                masterSlider.setProgress(curMasterPct, false);
                mMasterSliderRef = masterSlider;
                mMasterPctRef = tvMasterPct;
                masterSlider.setListener(new ThickPillSliderView.Listener() {
                    @Override
                    public void onProgressChanged(int progress, boolean fromUser) {
                        if (!fromUser) return;
                        tvMasterPct.setText(progress + "%");
                        AudioManager am2 = (AudioManager) mCtx.getSystemService(Context.AUDIO_SERVICE);
                        if (am2 != null) {
                            int target = Math.round(progress * maxVol / 100f);
                            am2.setStreamVolume(AudioManager.STREAM_MUSIC, target, 0);
                        }
                    }
                    @Override public void onStartTracking() { mDraggingSlider = true; }
                    @Override public void onStopTracking() { mDraggingSlider = false; }
                });
                LinearLayout.LayoutParams msLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, dp(mCtx, 30));
                msLp.topMargin = dp(mCtx, 3);
                volCard.addView(masterSlider, msLp);

                JSONArray apps = json != null ? json.optJSONArray("apps") : null;
                if (apps != null && apps.length() > 0) {
                    TextView tvSec = new TextView(mCtx);
                    tvSec.setText("NOW PLAYING VOLUME");
                    tvSec.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.2f);
                    tvSec.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                    tvSec.setTextColor(cSub);
                    tvSec.setPadding(0, dp(mCtx, 8), 0, dp(mCtx, 3));
                    volCard.addView(tvSec);

                    for (int i = 0; i < Math.min(apps.length(), 3); i++) {
                        JSONObject a = apps.optJSONObject(i);
                        if (a == null) continue;
                        final String pkg = a.optString("pkg", "");
                        final String appLabel = a.optString("label", pkg);
                        final int[] vol = new int[]{a.optInt("volumePct", 100)};
                        final boolean[] muted = new boolean[]{a.optBoolean("muted", false)};
                        int aSr = a.optInt("sampleRate", 0);
                        int aBits = a.optInt("bitDepth", 16);

                        LinearLayout item = new LinearLayout(mCtx);
                        item.setOrientation(LinearLayout.VERTICAL);
                        if (i > 0) item.setPadding(0, dp(mCtx, 7), 0, 0);

                        LinearLayout topR = new LinearLayout(mCtx);
                        topR.setOrientation(LinearLayout.HORIZONTAL);
                        topR.setGravity(Gravity.CENTER_VERTICAL);

                        TextView tvName = new TextView(mCtx);
                        String fmtPart = aSr > 0 ? (" · " + formatKhzLabel(aSr) + "/" + aBits + "b") : "";
                        tvName.setText("● " + appLabel + fmtPart);
                        tvName.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f);
                        tvName.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
                        tvName.setTextColor(cTxt);
                        tvName.setSingleLine(true);
                        tvName.setEllipsize(TextUtils.TruncateAt.END);
                        topR.addView(tvName, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

                        final TextView btnMute = makeSmallPill(
                                muted[0] ? "Muted" : (vol[0] + "%"),
                                muted[0] ? 0x44EF4444 : cPillOff,
                                muted[0] ? 0xFFEF4444 : cTxt);
                        btnMute.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.8f);
                        btnMute.setPadding(dp(mCtx, 8), dp(mCtx, 2.5f), dp(mCtx, 8), dp(mCtx, 2.5f));
                        topR.addView(btnMute);
                        item.addView(topR);

                        final ThickPillSliderView slider = new ThickPillSliderView(mCtx, 16.5f);
                        slider.setMax(100);
                        slider.setProgress(muted[0] ? 0 : vol[0], false);
                        slider.setListener(new ThickPillSliderView.Listener() {
                            @Override
                            public void onProgressChanged(final int progress, boolean fromUser) {
                                if (!fromUser) return;
                                vol[0] = progress;
                                muted[0] = (progress == 0);
                                btnMute.setText(muted[0] ? "Muted" : (progress + "%"));
                                GradientDrawable bgM = new GradientDrawable();
                                bgM.setColor(muted[0] ? 0x44EF4444 : cPillOff);
                                bgM.setCornerRadius(dp(mCtx, 13));
                                btnMute.setBackground(bgM);
                                btnMute.setTextColor(muted[0] ? 0xFFEF4444 : cTxt);
                                sMixerIo.execute(new Runnable() {
                                    @Override public void run() {
                                        try {
                                            JSONObject req = new JSONObject();
                                            req.put("pkg", pkg);
                                            req.put("volumePct", progress);
                                            req.put("muted", progress == 0);
                                            routerHttpRequest("POST", "/set_app_volume", req.toString());
                                        } catch (Throwable ignored) {}
                                    }
                                });
                            }
                            @Override public void onStartTracking() { mDraggingSlider = true; }
                            @Override public void onStopTracking() { mDraggingSlider = false; }
                        });

                        btnMute.setOnClickListener(new View.OnClickListener() {
                            @Override public void onClick(View v) {
                                v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                                muted[0] = !muted[0];
                                if (!muted[0] && vol[0] == 0) vol[0] = 80;
                                slider.setProgress(muted[0] ? 0 : vol[0], true);
                                btnMute.setText(muted[0] ? "Muted" : (vol[0] + "%"));
                                GradientDrawable bgM = new GradientDrawable();
                                bgM.setColor(muted[0] ? 0x44EF4444 : cPillOff);
                                bgM.setCornerRadius(dp(mCtx, 13));
                                btnMute.setBackground(bgM);
                                btnMute.setTextColor(muted[0] ? 0xFFEF4444 : cTxt);
                                final int sendVol = vol[0];
                                final boolean sendMute = muted[0];
                                sMixerIo.execute(new Runnable() {
                                    @Override public void run() {
                                        try {
                                            JSONObject req = new JSONObject();
                                            req.put("pkg", pkg);
                                            req.put("volumePct", sendVol);
                                            req.put("muted", sendMute);
                                            routerHttpRequest("POST", "/set_app_volume", req.toString());
                                        } catch (Throwable ignored) {}
                                    }
                                });
                            }
                        });

                        LinearLayout.LayoutParams slLp = new LinearLayout.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT, dp(mCtx, 30));
                        slLp.topMargin = dp(mCtx, 3);
                        item.addView(slider, slLp);
                        volCard.addView(item);
                    }
                }
                mPanelRoot.addView(volCard);
            }

            // 5. Sleek Footer Action Pill
            TextView btnOpen = makeSmallPill("Open Control Center ↗", withAlpha(cAcc, dark ? 44 : 34), cAcc);
            LinearLayout.LayoutParams oLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            oLp.topMargin = dp(mCtx, 8);
            btnOpen.setLayoutParams(oLp);
            btnOpen.setGravity(Gravity.CENTER);
            btnOpen.setPadding(dp(mCtx, 10), dp(mCtx, 8), dp(mCtx, 10), dp(mCtx, 8));
            btnOpen.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    closeSidebar();
                    try {
                        Intent i = new Intent();
                        i.setComponent(new ComponentName("com.muyu.audiorouter", "com.muyu.audiorouter.MainActivity"));
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        mCtx.startActivity(i);
                    } catch (Throwable ignored) {}
                }
            });
            mPanelRoot.addView(btnOpen);
        }

        private TextView makeIconBtn(String glyph, int bg, int fg) {
            TextView tv = new TextView(mCtx);
            tv.setText(glyph);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f);
            tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            tv.setTextColor(fg);
            tv.setGravity(Gravity.CENTER);
            GradientDrawable gd = new GradientDrawable();
            gd.setShape(GradientDrawable.OVAL);
            gd.setColor(bg);
            tv.setBackground(gd);
            tv.setLayoutParams(new LinearLayout.LayoutParams(dp(mCtx, 26), dp(mCtx, 26)));
            return tv;
        }

        private TextView makeToggleChip(String label, boolean on, int onBg, int onFg, int offBg, int offFg) {
            TextView tv = new TextView(mCtx);
            tv.setText(label);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10.8f);
            tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            tv.setTextColor(on ? onFg : offFg);
            tv.setGravity(Gravity.CENTER);
            tv.setSingleLine(true);
            tv.setPadding(dp(mCtx, 6), dp(mCtx, 7), dp(mCtx, 6), dp(mCtx, 7));
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(on ? onBg : offBg);
            gd.setCornerRadius(dp(mCtx, 12));
            tv.setBackground(gd);
            return tv;
        }

        private static String formatKhzLabel(int sr) {
            if (sr <= 0) return "? kHz";
            return (sr % 1000 == 0) ? (sr / 1000) + " kHz"
                    : String.format(java.util.Locale.US, "%.1f kHz", sr / 1000.0);
        }

        private String computeSidebarSignature(JSONObject json) {
            if (json == null) return "null";
            JSONObject tel = json.optJSONObject("telemetry");
            StringBuilder sb = new StringBuilder(128);
            sb.append(mDockedLeft ? 'L' : 'R').append('|');
            sb.append(mDevicePickerOpen ? 'P' : 'p').append('|');
            sb.append(json.optBoolean("multiAudioFocus", false) ? '1' : '0').append('|');
            if (tel != null) {
                sb.append(tel.optBoolean("isPlaying", false) ? '1' : '0').append('|')
                  .append(tel.optInt("sampleRateHz", 0)).append('|')
                  .append(tel.optInt("trackSampleRateHz", 0)).append('|')
                  .append(tel.optInt("bitDepth", 0)).append('|')
                  .append(tel.optInt("latencyMs", 0)).append('|')
                  .append(tel.optString("codecName", "")).append('|')
                  .append(tel.optString("activeDeviceName", "")).append('|')
                  .append(tel.optString("bitPerfectStatus", "")).append('|')
                  .append(tel.optString("activeEffect", "")).append('|')
                  .append(tel.optBoolean("autoBitPerfect", true) ? '1' : '0').append('|')
                  .append(tel.optBoolean("gameModeEngaged", false) ? '1' : '0').append('|')
                  .append(tel.optString("lowLatencyMode", "")).append('|');
            }
            JSONArray apps = json.optJSONArray("apps");
            if (apps != null) {
                for (int i = 0; i < Math.min(apps.length(), 3); i++) {
                    JSONObject a = apps.optJSONObject(i);
                    if (a == null) continue;
                    sb.append(a.optString("pkg", "")).append(':')
                      .append(a.optInt("volumePct", 100)).append(':')
                      .append(a.optBoolean("muted", false) ? 'M' : 'U').append(':')
                      .append(a.optInt("sampleRate", 0)).append(',');
                }
            }
            return sb.toString();
        }

        void syncMasterVolumeLive() {
            if (!mPanelOpen || mDraggingSlider || mMasterSliderRef == null) return;
            try {
                AudioManager am = (AudioManager) mCtx.getSystemService(Context.AUDIO_SERVICE);
                if (am == null) return;
                int max = Math.max(1, am.getStreamMaxVolume(AudioManager.STREAM_MUSIC));
                int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                int pct = Math.round(cur * 100f / max);
                mMasterSliderRef.setProgress(pct, true);
                if (mMasterPctRef != null) mMasterPctRef.setText(pct + "%");
            } catch (Throwable ignored) {}
        }

        private void addSidebarOutputChoice(LinearLayout parent, final String label, final int type,
                                            final String addr, boolean active,
                                            int cAcc, int cOnAcc, int cPillOff, int cTxt) {
            TextView row = new TextView(mCtx);
            row.setText((active ? "✓  " : "•  ") + label);
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11.2f);
            row.setTypeface(Typeface.create("sans-serif-medium", active ? Typeface.BOLD : Typeface.NORMAL));
            row.setTextColor(active ? cOnAcc : cTxt);
            row.setSingleLine(true);
            row.setEllipsize(TextUtils.TruncateAt.END);
            row.setPadding(dp(mCtx, 10), dp(mCtx, 7), dp(mCtx, 10), dp(mCtx, 7));
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(active ? cAcc : cPillOff);
            bg.setCornerRadius(dp(mCtx, 12));
            row.setBackground(bg);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(mCtx, 4);
            row.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) {
                    v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
                    mDevicePickerOpen = false;
                    mLastSidebarSig = "";
                    sMixerIo.execute(new Runnable() {
                        @Override public void run() {
                            try {
                                JSONObject req = new JSONObject();
                                req.put("type", type);
                                req.put("address", addr != null ? addr : "");
                                req.put("name", label);
                                routerHttpRequest("POST", "/set_default_output", req.toString());
                                pollOnceNow();
                            } catch (Throwable ignored) {}
                        }
                    });
                }
            });
            parent.addView(row, lp);
        }

        private LinearLayout makeSidebarCard(int bgCol) {
            LinearLayout ll = new LinearLayout(mCtx);
            ll.setOrientation(LinearLayout.VERTICAL);
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(bgCol);
            gd.setCornerRadius(dp(mCtx, 16));
            ll.setBackground(gd);
            ll.setPadding(dp(mCtx, 12), dp(mCtx, 9), dp(mCtx, 12), dp(mCtx, 9));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.topMargin = dp(mCtx, 8);
            ll.setLayoutParams(lp);
            return ll;
        }

        private TextView makeSmallPill(String text, int bg, int fg) {
            TextView tv = new TextView(mCtx);
            tv.setText(text);
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f);
            tv.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            tv.setTextColor(fg);
            tv.setPadding(dp(mCtx, 10), dp(mCtx, 5), dp(mCtx, 10), dp(mCtx, 5));
            GradientDrawable gd = new GradientDrawable();
            gd.setColor(bg);
            gd.setCornerRadius(dp(mCtx, 13));
            tv.setBackground(gd);
            return tv;
        }

        private static String shortPkgName(String pkg) {
            if (pkg == null) return "";
            if (pkg.contains("sirius")) return "Our Notes";
            int dot = pkg.lastIndexOf('.');
            return (dot >= 0 && dot + 1 < pkg.length()) ? pkg.substring(dot + 1) : pkg;
        }

        private void attachEdge() {
            if (mEdgeAttached || mWm == null) return;
            try {
                mWm.addView(mEdgeTab, mEdgeLp);
                mEdgeAttached = true;
            } catch (Throwable t) {
                Log.w(TAG, "Failed attaching Audio Edge Tab", t);
            }
        }

        private void detachEdge() {
            if (!mEdgeAttached || mWm == null) return;
            try { mWm.removeViewImmediate(mEdgeTab); } catch (Throwable ignored) {}
            mEdgeAttached = false;
        }

        private void detachPanel() {
            if (!mPanelAttached || mWm == null) return;
            try { mWm.removeViewImmediate(mPanelRoot); } catch (Throwable ignored) {}
            mPanelAttached = false;
        }
    }

    // =========================================================================
    // BLUETOOTH_PRIVILEGED A2DP LOW-LATENCY BRIDGE (ZERO QUALITY LOSS!)
    // Runs inside com.android.systemui where BLUETOOTH_PRIVILEGED is granted!
    // =========================================================================

    private static final class BtLowLatencyBridge {
        private static final int CODEC_APTX = 2;
        private static final int CODEC_APTX_HD = 3;
        private static final int CODEC_LDAC = 4;
        private static final int CODEC_LHDCV5 = 7;
        private static final int CODEC_APTX_ADAPTIVE = 8;
        // Verified from a2dp_constants.h: VendorCodecId(0x00D7, 0x00AD) = 0x00ad00d7ffL
        private static final long CODEC_ID_APTX_ADAPTIVE = 0x00ad00d7ffL;
        private static final long APTX_MODE_HIGH_QUALITY = 0x1000L;
        private static final long APTX_MODE_LOW_LATENCY = 0x2000L;
        private static final long APTX_MODE_ULTRA_LOW_LATENCY = 0x4000L;

        private final Context mCtx;
        private volatile BluetoothProfile mA2dpProxy = null;
        private volatile String mLastAppliedTier = null; // "hq", "ll", "ull"
        private volatile boolean mSavedWasLossless = true;
        private volatile int mSavedLdacSrMask = 0;
        private volatile int mLastAppliedMusicSr = 0;
        private volatile long mLastMusicSwitchMs = 0L;
        private volatile String mLastMusicSwitchKey = "";
        private volatile boolean mEventLoopStarted = false;
        private volatile boolean mFadeInFlight = false;
        private volatile boolean mSwitchInFlight = false;
        private volatile long mSwitchInFlightSinceMs = 0L;
        private volatile int mLatestDesiredMusicSr = 0;
        private volatile int mLatestDesiredMusicBits = 24;
        private volatile Runnable mDeferredMusicRetry = null;

        BtLowLatencyBridge(Context ctx) {
            mCtx = ctx;
        }

        void start() {
            try {
                BluetoothManager bm = (BluetoothManager) mCtx.getSystemService(Context.BLUETOOTH_SERVICE);
                BluetoothAdapter ba = bm != null ? bm.getAdapter() : BluetoothAdapter.getDefaultAdapter();
                if (ba == null) return;
                ba.getProfileProxy(mCtx, new BluetoothProfile.ServiceListener() {
                    @Override
                    public void onServiceConnected(int profile, BluetoothProfile proxy) {
                        if (profile == BluetoothProfile.A2DP) {
                            mA2dpProxy = proxy;
                            Log.i(TAG, "BtLowLatencyBridge: Bound privileged BluetoothA2dp proxy!");
                            pushLiveBtStateToDaemon(proxy);
                            scheduleDelayedBtStatePush(proxy, 750L);
                            scheduleDelayedBtStatePush(proxy, 2200L);
                            if (mLastAppliedTier != null && !"hq".equals(mLastAppliedTier)) {
                                applyOnWorker(mLastAppliedTier);
                            }
                        }
                    }
                    @Override
                    public void onServiceDisconnected(int profile) {
                        if (profile == BluetoothProfile.A2DP) {
                            mA2dpProxy = null;
                            pushDisconnectedBtState();
                        }
                    }
                }, BluetoothProfile.A2DP);
                registerA2dpCodecReceiver();
                startEventPushLoop();
            } catch (Throwable t) {
                Log.w(TAG, "BtLowLatencyBridge start warning", t);
            }
        }

        private void registerA2dpCodecReceiver() {
            try {
                IntentFilter f = new IntentFilter();
                f.addAction("android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED");
                f.addAction("android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED");
                BroadcastReceiver br = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context context, Intent intent) {
                        if (intent == null) return;
                        final String act = intent.getAction();
                        sMixerIo.execute(new Runnable() {
                            @Override
                            public void run() {
                                BluetoothProfile p = mA2dpProxy;
                                if (p != null) pushLiveBtStateToDaemon(p);
                                if ("android.bluetooth.a2dp.profile.action.CODEC_CONFIG_CHANGED".equals(act)) {
                                    mSwitchInFlight = false;
                                    // Instant event-driven fade-up the exact millisecond AVDTP locks the new rate!
                                    if (mFadeInFlight) {
                                        mFadeInFlight = false;
                                        routerHttpRequest("POST", "/bt/smooth-transition", "{\"phase\":\"up\",\"ms\":110}");
                                    }
                                    if (sSidebar != null) {
                                        sMain.post(new Runnable() {
                                            @Override public void run() { if (sSidebar != null) sSidebar.pollOnceNow(); }
                                        });
                                    }
                                } else if ("android.bluetooth.a2dp.profile.action.CONNECTION_STATE_CHANGED".equals(act)) {
                                    mSwitchInFlight = false;
                                    mLastMusicSwitchKey = "";
                                    mLastAppliedMusicSr = 0;
                                    // Follow-up syncs after AVDTP capabilities settle (Connecting 0x1 -> Connected 0xb)
                                    if (p != null) {
                                        scheduleDelayedBtStatePush(p, 650L);
                                        scheduleDelayedBtStatePush(p, 1800L);
                                    }
                                    if (sSidebar != null) {
                                        sMain.post(new Runnable() {
                                            @Override public void run() { if (sSidebar != null) sSidebar.pollOnceNow(); }
                                        });
                                    }
                                }
                            }
                        });
                    }
                };
                if (mCtx instanceof Application) {
                    registerReceiverSafe((Application) mCtx, br, f, null);
                } else {
                    mCtx.registerReceiver(br, f);
                }
            } catch (Throwable t) {
                Log.w(TAG, "registerA2dpCodecReceiver warning", t);
            }
        }

        private void scheduleDelayedBtStatePush(final BluetoothProfile a2dp, long delayMs) {
            if (a2dp == null) return;
            sMain.postDelayed(new Runnable() {
                @Override public void run() {
                    BluetoothProfile p = mA2dpProxy != null ? mA2dpProxy : a2dp;
                    if (p != null) pushLiveBtStateToDaemon(p);
                }
            }, delayMs);
        }

        private void pushDisconnectedBtState() {
            sMixerIo.execute(new Runnable() {
                @Override public void run() {
                    routerHttpRequest("POST", "/bt/live-state", "{\"connected\":false}");
                }
            });
        }

        private void pushLiveBtStateToDaemon(final BluetoothProfile a2dp) {
            if (a2dp == null) return;
            sMixerIo.execute(new Runnable() {
                @Override
                public void run() {
                    try {
                        List<BluetoothDevice> devs = a2dp.getConnectedDevices();
                        if (devs == null || devs.isEmpty()) {
                            routerHttpRequest("POST", "/bt/live-state", "{\"connected\":false}");
                            return;
                        }
                        BluetoothDevice d = devs.get(0);
                        Object st = a2dp.getClass().getMethod("getCodecStatus", BluetoothDevice.class).invoke(a2dp, d);
                        Object cfg = st != null ? st.getClass().getMethod("getCodecConfig").invoke(st) : null;
                        if (cfg == null) return;
                        int ct = (Integer) cfg.getClass().getMethod("getCodecType").invoke(cfg);
                        int srMask = (Integer) cfg.getClass().getMethod("getSampleRate").invoke(cfg);
                        int bpsMask = (Integer) cfg.getClass().getMethod("getBitsPerSample").invoke(cfg);
                        long spec1 = (Long) cfg.getClass().getMethod("getCodecSpecific1").invoke(cfg);
                        long spec3 = (Long) cfg.getClass().getMethod("getCodecSpecific3").invoke(cfg);
                        int selMask = findSelectableSrMask(st, ct);

                        boolean isUll = (ct == CODEC_APTX_ADAPTIVE && (spec1 == APTX_MODE_ULTRA_LOW_LATENCY || "ull".equals(mLastAppliedTier)));
                        boolean isLl = (ct == CODEC_APTX_ADAPTIVE && (spec1 == APTX_MODE_LOW_LATENCY || "ll".equals(mLastAppliedTier)));
                        boolean isLossless = (ct == CODEC_APTX_ADAPTIVE && !isUll && !isLl && (spec3 & 0x3000L) == 0x2000L && srMask == 1);
                        String cName;
                        if (isUll) cName = "aptX Adaptive ULL";
                        else if (isLl) cName = "aptX Adaptive LL";
                        else if (isLossless) cName = "aptX Lossless";
                        else {
                            switch (ct) {
                                case 0: cName = "SBC"; break;
                                case 1: cName = "AAC"; break;
                                case 2: cName = "aptX"; break;
                                case 3: cName = "aptX HD"; break;
                                case 4: cName = "LDAC"; break;
                                case 6: cName = "Opus"; break;
                                case 7: cName = "LHDCv5"; break;
                                case 8: cName = "aptX Adaptive"; break;
                                default: cName = "Bluetooth"; break;
                            }
                        }

                        JSONObject payload = new JSONObject();
                        payload.put("connected", true);
                        payload.put("deviceName", d.getName() != null ? d.getName() : "Bluetooth");
                        payload.put("address", d.getAddress() != null ? d.getAddress() : "");
                        payload.put("codecType", ct);
                        payload.put("codecName", cName);
                        payload.put("sampleRate", a2dpMaskToHz(srMask));
                        payload.put("bitDepth", bpsMask == 4 ? 32 : (bpsMask == 2 ? 24 : 16));
                        payload.put("selectableSampleRatesMask", selMask);
                        routerHttpRequest("POST", "/bt/live-state", payload.toString());
                    } catch (Throwable ignored) {}
                }
            });
        }

        private static int a2dpMaskToHz(int mask) {
            if ((mask & 1) != 0) return 44100;
            if ((mask & 2) != 0) return 48000;
            if ((mask & 4) != 0) return 88200;
            if ((mask & 8) != 0) return 96000;
            if ((mask & 16) != 0) return 176400;
            if ((mask & 32) != 0) return 192000;
            return 48000;
        }

        /**
         * Real-time zero-polling HTTP long-poll event receiver (GET /bt/events?seq=N).
         * Wakes up in <2ms on track sample-rate changes or Game ULL switches — even when
         * the screen is OFF or locked!
         */
        private void startEventPushLoop() {
            if (mEventLoopStarted) return;
            mEventLoopStarted = true;
            Thread t = new Thread(new Runnable() {
                @Override
                public void run() {
                    long seq = 0L;
                    while (true) {
                        HttpURLConnection conn = null;
                        try {
                            URL url = new URL("http://127.0.0.1:47621/bt/events?seq=" + seq);
                            conn = (HttpURLConnection) url.openConnection();
                            conn.setRequestMethod("GET");
                            conn.setConnectTimeout(1500);
                            conn.setReadTimeout(28000);
                            int code = conn.getResponseCode();
                            if (code == 200) {
                                InputStream is = conn.getInputStream();
                                ByteArrayOutputStream baos = new ByteArrayOutputStream();
                                byte[] buf = new byte[1024];
                                int n;
                                while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
                                is.close();
                                JSONObject ev = new JSONObject(new String(baos.toByteArray(), StandardCharsets.UTF_8));
                                if (ev.optBoolean("ok", false)) {
                                    long newSeq = ev.optLong("seq", seq);
                                    boolean changed = (newSeq != seq);
                                    seq = newSeq;
                                    String tier = ev.optString("desiredBtLlTier", "hq");
                                    syncDesiredLowLatency(tier);
                                    int sr = ev.optInt("desiredBtMusicSr", 0);
                                    int bits = ev.optInt("desiredBtMusicBits", 24);
                                    if (sr > 0) {
                                        syncDesiredMusicSampleRate(sr, bits, changed);
                                    }
                                    if (changed && sSidebar != null) {
                                        sMain.post(new Runnable() {
                                            @Override public void run() { if (sSidebar != null) sSidebar.pollOnceNow(); }
                                        });
                                    }
                                }
                            } else {
                                Thread.sleep(1500L);
                            }
                        } catch (Throwable ignored) {
                            try { Thread.sleep(1500L); } catch (InterruptedException ie) { break; }
                        } finally {
                            if (conn != null) conn.disconnect();
                        }
                    }
                }
            }, "MuyuBtEventPush");
            t.setDaemon(true);
            t.start();
        }

        void syncDesiredLowLatency(final String tier) {
            String norm = ("ull".equals(tier) || "ll".equals(tier)) ? tier : "hq";
            String prev = mLastAppliedTier;
            if (norm.equals(prev)) return;
            mLastAppliedTier = norm;
            // On initial boot/bind when already in HQ mode, never trigger an unnecessary AVDTP reconfigure!
            if (prev == null && "hq".equals(norm)) return;
            if (!"hq".equals(norm)) {
                mLastAppliedMusicSr = 0;
                mLastMusicSwitchKey = "";
            }
            applyOnWorker(norm);
        }

        void syncDesiredMusicSampleRate(final int srHz, final int bits) {
            syncDesiredMusicSampleRate(srHz, bits, false);
        }

        private void scheduleDeferredMusicSync(long delayMs) {
            if (mDeferredMusicRetry != null) sMain.removeCallbacks(mDeferredMusicRetry);
            mDeferredMusicRetry = new Runnable() {
                @Override public void run() {
                    mDeferredMusicRetry = null;
                    int latestSr = mLatestDesiredMusicSr;
                    int latestBits = mLatestDesiredMusicBits;
                    if (latestSr > 0) {
                        syncDesiredMusicSampleRate(latestSr, latestBits, true);
                    }
                }
            };
            sMain.postDelayed(mDeferredMusicRetry, Math.max(80L, delayMs));
        }

        void syncDesiredMusicSampleRate(final int srHz, final int bits, final boolean forceVerify) {
            if ("ull".equals(mLastAppliedTier) || "ll".equals(mLastAppliedTier)) return;
            // Hold current BT sample rate seamlessly across pauses / gaps between songs!
            if (srHz <= 0) return;
            mLatestDesiredMusicSr = srHz;
            mLatestDesiredMusicBits = bits;
            long now = SystemClock.uptimeMillis();
            if (!forceVerify && srHz == mLastAppliedMusicSr) return;
            if (mSwitchInFlight && (now - mSwitchInFlightSinceMs) < 900L) {
                scheduleDeferredMusicSync(Math.max(120L, 920L - (now - mSwitchInFlightSinceMs)));
                return;
            }
            long elapsed = now - mLastMusicSwitchMs;
            if (elapsed < 1800L) {
                // Cooldown shields AVDTP from overlapping reconfigures on rapid YouTube switches
                scheduleDeferredMusicSync(Math.max(120L, 1850L - elapsed));
                return;
            }
            if (mDeferredMusicRetry != null) {
                sMain.removeCallbacks(mDeferredMusicRetry);
                mDeferredMusicRetry = null;
            }
            mLastAppliedMusicSr = srHz;
            mLastMusicSwitchMs = now;
            applyMusicSampleRateOnWorker(srHz, bits, forceVerify);
        }

        private void applyMusicSampleRateOnWorker(final int targetSrHz, final int targetBits, final boolean forceVerify) {
            sMixerIo.execute(new Runnable() {
                @Override
                public void run() {
                    BluetoothProfile a2dp = mA2dpProxy;
                    if (a2dp == null) return;
                    if ("ull".equals(mLastAppliedTier) || "ll".equals(mLastAppliedTier)) return;
                    try {
                        List<BluetoothDevice> devs = a2dp.getConnectedDevices();
                        if (devs == null || devs.isEmpty()) return;
                        int wantSrMask = srHzToA2dpMask(targetSrHz);
                        if (wantSrMask == 0) return;

                        for (BluetoothDevice dev : devs) {
                            Object st = a2dp.getClass().getMethod("getCodecStatus", BluetoothDevice.class).invoke(a2dp, dev);
                            Object cfg = st != null ? st.getClass().getMethod("getCodecConfig").invoke(st) : null;
                            if (cfg == null) continue;
                            int ct = (Integer) cfg.getClass().getMethod("getCodecType").invoke(cfg);
                            int curSrMask = (Integer) cfg.getClass().getMethod("getSampleRate").invoke(cfg);

                            // Check selectable capability mask so we only pick rates supported by connected earbuds!
                            int selectableSrMask = findSelectableSrMask(st, ct);
                            int resolvedSrMask = pickBestSelectableMask(selectableSrMask, wantSrMask, targetSrHz);
                            if (resolvedSrMask == 0) continue;

                            String devAddr = dev.getAddress() != null ? dev.getAddress() : "";
                            String reqKey = devAddr + "|" + ct + "|" + resolvedSrMask;

                            // Already matching live sample rate? NEVER reconfigure (zero audio dropout)!
                            if (curSrMask == resolvedSrMask) {
                                mLastMusicSwitchKey = reqKey;
                                continue;
                            }
                            // Already requested this exact device+codec+rate without a new event? Avoid retry loops!
                            if (!forceVerify && reqKey.equals(mLastMusicSwitchKey)) {
                                continue;
                            }

                            Class<?> typeClass = Class.forName("android.bluetooth.BluetoothCodecType");
                            Class<?> cfgClass = Class.forName("android.bluetooth.BluetoothCodecConfig");
                            Object typeObj = resolveExistingCodecTypeObj(st, cfg, ct);
                            if (typeObj == null) continue;

                            Constructor<?> cfgCtor = cfgClass.getDeclaredConstructor(
                                    typeClass, int.class, int.class, int.class, int.class,
                                    long.class, long.class, long.class, long.class);
                            cfgCtor.setAccessible(true);

                            int bpsMask = (ct == CODEC_APTX) ? 1 : (targetBits >= 24 ? 2 : 2);
                            long spec1 = 0L;
                            long spec3 = 0L;
                            if (ct == CODEC_APTX_ADAPTIVE) {
                                spec1 = APTX_MODE_HIGH_QUALITY;
                                spec3 = (resolvedSrMask == 1) ? 0x2000L : 0L; // R2.2 Lossless for 44.1kHz!
                                bpsMask = 2;
                            } else if (ct == CODEC_LDAC) {
                                spec1 = 1003L; // ABR / best quality
                                bpsMask = 2;
                            } else if (ct == CODEC_LHDCV5 || ct == CODEC_APTX_HD) {
                                bpsMask = 2;
                            }

                            Object newCfg = cfgCtor.newInstance(typeObj, 1_000_000, resolvedSrMask, bpsMask, 2,
                                    spec1, 0L, spec3, 0L);

                            // ZERO-ADDED-LATENCY PARALLEL MICRO-FADE:
                            // setCodecConfigPreference() takes ~70ms to reach AVDTP suspend, so firing the
                            // 50ms fade-down asynchronously IN PARALLEL completes BEFORE AVDTP suspends with
                            // 0ms added switch delay! Fade-up triggers instantaneously on CODEC_CONFIG_CHANGED!
                            mLastMusicSwitchKey = reqKey;
                            mFadeInFlight = true;
                            mSwitchInFlight = true;
                            mSwitchInFlightSinceMs = SystemClock.uptimeMillis();
                            sMixerIo.execute(new Runnable() {
                                @Override public void run() {
                                    routerHttpRequest("POST", "/bt/smooth-transition", "{\"phase\":\"down\",\"ms\":50}");
                                }
                            });
                            a2dp.getClass().getMethod("setCodecConfigPreference", BluetoothDevice.class, cfgClass)
                                    .invoke(a2dp, dev, newCfg);
                            Log.i(TAG, "BtLowLatencyBridge Zero-Delay Adaptive Rate -> ct=" + ct
                                    + " srMask=0x" + Integer.toHexString(resolvedSrMask)
                                    + " (target=" + targetSrHz + "Hz)");
                            // Safety fallbacks if CODEC_CONFIG_CHANGED broadcast is delayed
                            sMain.postDelayed(new Runnable() {
                                @Override public void run() {
                                    if (mFadeInFlight) {
                                        mFadeInFlight = false;
                                        sMixerIo.execute(new Runnable() {
                                            @Override public void run() {
                                                routerHttpRequest("POST", "/bt/smooth-transition", "{\"phase\":\"up\",\"ms\":110}");
                                            }
                                        });
                                    }
                                }
                            }, 380L);
                            sMain.postDelayed(new Runnable() {
                                @Override public void run() {
                                    mSwitchInFlight = false;
                                }
                            }, 800L);
                        }
                    } catch (Throwable t) {
                        mSwitchInFlight = false;
                        Log.w(TAG, "applyMusicSampleRateOnWorker warning", t);
                    }
                }
            });
        }

        private static int pickBestSelectableMask(int selectableMask, int wantMask, int targetSrHz) {
            if (selectableMask <= 0) return wantMask;
            if ((selectableMask & wantMask) != 0) return wantMask;
            int[] rates = new int[]{44100, 48000, 88200, 96000, 176400, 192000};
            int[] masks = new int[]{1, 2, 4, 8, 16, 32};
            int maxRate = 0, maxMask = 0;
            for (int i = 0; i < rates.length; i++) {
                if ((selectableMask & masks[i]) != 0) {
                    maxRate = rates[i];
                    maxMask = masks[i];
                }
            }
            if (maxMask == 0) return 0;
            // If playing higher than supported -> pick HIGHEST supported by this device/codec!
            if (targetSrHz > maxRate) return maxMask;
            // Otherwise prefer exact integer multiple >= target, else smallest supported >= target
            for (int i = 0; i < rates.length; i++) {
                if ((selectableMask & masks[i]) != 0 && rates[i] >= targetSrHz && (rates[i] % targetSrHz == 0)) {
                    return masks[i];
                }
            }
            for (int i = 0; i < rates.length; i++) {
                if ((selectableMask & masks[i]) != 0 && rates[i] >= targetSrHz) {
                    return masks[i];
                }
            }
            return maxMask;
        }

        private static int srHzToA2dpMask(int srHz) {
            switch (srHz) {
                case 44100: return 1;
                case 48000: return 2;
                case 88200: return 4;
                case 96000: return 8;
                case 176400: return 16;
                case 192000: return 32;
                default: return 0;
            }
        }

        private static int findSelectableSrMask(Object codecStatus, int codecType) {
            try {
                if (codecStatus == null) return 0;
                Object capsObj = codecStatus.getClass().getMethod("getCodecsSelectableCapabilities").invoke(codecStatus);
                if (capsObj instanceof List) {
                    for (Object cap : (List<?>) capsObj) {
                        int capCt = (Integer) cap.getClass().getMethod("getCodecType").invoke(cap);
                        if (capCt == codecType) {
                            return (Integer) cap.getClass().getMethod("getSampleRate").invoke(cap);
                        }
                    }
                }
            } catch (Throwable ignored) {}
            return 0;
        }

        private Object resolveExistingCodecTypeObj(Object codecStatus, Object curCfg, int ct) {
            try {
                Object ext = curCfg != null ? curCfg.getClass().getMethod("getExtendedCodecType").invoke(curCfg) : null;
                if (ext != null) return ext;
            } catch (Throwable ignored) {}
            try {
                if (ct == CODEC_APTX_ADAPTIVE) {
                    return resolveCodecTypeObj(codecStatus, CODEC_APTX_ADAPTIVE, CODEC_ID_APTX_ADAPTIVE, "aptX Adaptive");
                }
                if (ct == CODEC_LDAC) {
                    return resolveCodecTypeObj(codecStatus, CODEC_LDAC, 0x00aa012dffL, "LDAC");
                }
                Class<?> typeClass = Class.forName("android.bluetooth.BluetoothCodecType");
                Method cf = typeClass.getDeclaredMethod("createFromType", int.class);
                cf.setAccessible(true);
                return cf.invoke(null, ct);
            } catch (Throwable ignored) { return null; }
        }

        private void applyOnWorker(final String tier) {
            final boolean enable = "ull".equals(tier) || "ll".equals(tier);
            sMixerIo.execute(new Runnable() {
                @Override
                public void run() {
                    BluetoothProfile a2dp = mA2dpProxy;
                    if (a2dp == null) return;
                    try {
                        List<BluetoothDevice> devs = a2dp.getConnectedDevices();
                        if (devs == null || devs.isEmpty()) return;
                        for (BluetoothDevice dev : devs) {
                            // 1. Query active codec status
                            Object st = null;
                            Object cfg = null;
                            int ct = -1;
                            try {
                                st = a2dp.getClass().getMethod("getCodecStatus", BluetoothDevice.class).invoke(a2dp, dev);
                                cfg = st != null ? st.getClass().getMethod("getCodecConfig").invoke(st) : null;
                                if (cfg != null) {
                                    ct = (Integer) cfg.getClass().getMethod("getCodecType").invoke(cfg);
                                }
                            } catch (Throwable t) {
                                Log.w(TAG, "BtLowLatencyBridge getCodecStatus warning", t);
                            }

                            // 2. Smart Qualcomm aptX Adaptive switch FIRST (ZERO quality loss!):
                            //    Lossless 44.1kHz (240-360ms ARQ) <-> 48kHz / 24-bit ULL (~45ms) or LL (~60ms)!
                            boolean reconfigured = false;
                            try {
                                if (ct == CODEC_APTX_ADAPTIVE && cfg != null) {
                                    long spec1Cur = (Long) cfg.getClass().getMethod("getCodecSpecific1").invoke(cfg);
                                    long spec3Cur = (Long) cfg.getClass().getMethod("getCodecSpecific3").invoke(cfg);
                                    int srMaskCur = (Integer) cfg.getClass().getMethod("getSampleRate").invoke(cfg);
                                    if (enable) {
                                        if (spec1Cur != APTX_MODE_LOW_LATENCY && spec1Cur != APTX_MODE_ULTRA_LOW_LATENCY) {
                                            mSavedWasLossless = ((spec3Cur & 0x3000L) == 0x2000L && srMaskCur == 1);
                                        }
                                        switchAptxAdaptive(a2dp, dev, st, srMaskCur, spec1Cur, tier);
                                        reconfigured = true;
                                    } else if (spec1Cur == APTX_MODE_LOW_LATENCY || spec1Cur == APTX_MODE_ULTRA_LOW_LATENCY) {
                                        switchAptxAdaptive(a2dp, dev, st, srMaskCur, spec1Cur, "hq");
                                        reconfigured = true;
                                    }
                                } else if (ct == CODEC_LDAC && cfg != null) {
                                    // For LDAC headphones: avoid 96kHz double-buffer overhead during games (48kHz/24-bit)
                                    int srMaskCur = (Integer) cfg.getClass().getMethod("getSampleRate").invoke(cfg);
                                    if (enable && srMaskCur == 8 /* 96kHz */) {
                                        mSavedLdacSrMask = srMaskCur;
                                        switchLdacSampleRate(a2dp, dev, st, 2 /* 48kHz */);
                                        reconfigured = true;
                                    } else if (!enable && mSavedLdacSrMask == 8) {
                                        mSavedLdacSrMask = 0;
                                        switchLdacSampleRate(a2dp, dev, st, 8 /* 96kHz */);
                                        reconfigured = true;
                                    }
                                }
                            } catch (Throwable t) {
                                Log.w(TAG, "BtLowLatencyBridge codec switch warning", t);
                            }

                            // 3. Apply BTA_AvSetLatency / L2CA_UseLatencyMode + Dynamic Buffer AFTER codec switch!
                            //    CRITICAL: AOSP A2dpService resets allow_low_latency_audio=false on CODEC_CONFIG_CHANGED
                            //    (OnSessionStarted), so re-assert at +550ms and +1300ms after reconfiguration!
                            applyLinkLowLatencyAndBuffer(a2dp, dev, ct, enable);
                            if (enable && reconfigured) {
                                final BluetoothDevice fDev = dev;
                                final int fCt = ct;
                                sMain.postDelayed(new Runnable() {
                                    @Override public void run() {
                                        if ("ull".equals(mLastAppliedTier) || "ll".equals(mLastAppliedTier)) {
                                            sMixerIo.execute(new Runnable() {
                                                @Override public void run() {
                                                    BluetoothProfile p = mA2dpProxy;
                                                    if (p != null) applyLinkLowLatencyAndBuffer(p, fDev, fCt, true);
                                                }
                                            });
                                        }
                                    }
                                }, 550L);
                                sMain.postDelayed(new Runnable() {
                                    @Override public void run() {
                                        if ("ull".equals(mLastAppliedTier) || "ll".equals(mLastAppliedTier)) {
                                            sMixerIo.execute(new Runnable() {
                                                @Override public void run() {
                                                    BluetoothProfile p = mA2dpProxy;
                                                    if (p != null) applyLinkLowLatencyAndBuffer(p, fDev, fCt, true);
                                                }
                                            });
                                        }
                                    }
                                }, 1350L);
                            }
                        }
                        Log.i(TAG, "BtLowLatencyBridge applied tier=" + tier);
                    } catch (Throwable t) {
                        Log.w(TAG, "BtLowLatencyBridge applyOnWorker error", t);
                    }
                }
            });
        }

        private void applyLinkLowLatencyAndBuffer(BluetoothProfile a2dp, BluetoothDevice dev, int ct, boolean enable) {
            try {
                Method setLl = dev.getClass().getMethod("setLowLatencyAudioAllowed", boolean.class);
                setLl.invoke(dev, enable);
                Log.i(TAG, "BtLowLatencyBridge setLowLatencyAudioAllowed(" + enable + ")");
            } catch (Throwable ignored) {}

            try {
                Object dynSup = a2dp.getClass().getMethod("getDynamicBufferSupport").invoke(a2dp);
                if (dynSup instanceof Integer && ((Integer) dynSup) > 0 && ct >= 0) {
                    Object bc = a2dp.getClass().getMethod("getBufferConstraints").invoke(a2dp);
                    Object c = bc != null ? bc.getClass().getMethod("forCodec", int.class).invoke(bc, ct) : null;
                    if (c != null) {
                        Method mMin = findMethod(c.getClass(), "getMinimumMillis");
                        if (mMin == null) mMin = findMethod(c.getClass(), "getMinMillis");
                        Method mDef = findMethod(c.getClass(), "getDefaultMillis");
                        Method pick = enable ? mMin : mDef;
                        if (pick != null) {
                            int targetMs = (Integer) pick.invoke(c);
                            if (targetMs > 0) {
                                a2dp.getClass().getMethod("setBufferLengthMillis", int.class, int.class)
                                        .invoke(a2dp, ct, targetMs);
                            }
                        }
                    }
                }
            } catch (Throwable ignored) {}
        }

        private Object resolveCodecTypeObj(Object codecStatus, int codecType, long fallbackId, String fallbackName) throws Exception {
            if (codecStatus != null) {
                Object capsObj = codecStatus.getClass().getMethod("getCodecsSelectableCapabilities").invoke(codecStatus);
                if (capsObj instanceof List) {
                    for (Object cap : (List<?>) capsObj) {
                        int capCt = (Integer) cap.getClass().getMethod("getCodecType").invoke(cap);
                        if (capCt == codecType) {
                            Object ext = cap.getClass().getMethod("getExtendedCodecType").invoke(cap);
                            if (ext != null) return ext;
                        }
                    }
                }
            }
            Class<?> typeClass = Class.forName("android.bluetooth.BluetoothCodecType");
            Constructor<?> tc = typeClass.getDeclaredConstructor(int.class, long.class, String.class);
            tc.setAccessible(true);
            return tc.newInstance(codecType, fallbackId, fallbackName);
        }

        private void switchAptxAdaptive(BluetoothProfile a2dp, BluetoothDevice dev, Object codecStatus,
                                        int curSrMask, long curSpec1, String tier) {
            try {
                Class<?> typeClass = Class.forName("android.bluetooth.BluetoothCodecType");
                Class<?> cfgClass = Class.forName("android.bluetooth.BluetoothCodecConfig");
                Object typeObj = resolveCodecTypeObj(codecStatus, CODEC_APTX_ADAPTIVE, CODEC_ID_APTX_ADAPTIVE, "aptX Adaptive");
                Constructor<?> cfgCtor = cfgClass.getDeclaredConstructor(
                        typeClass, int.class, int.class, int.class, int.class,
                        long.class, long.class, long.class, long.class);
                cfgCtor.setAccessible(true);

                // Verified directly from PixelOS 17 libbluetooth_jni.so A2dpAptxAdaptiveToHalConfig (+0x58 = codec_specific_1):
                //   0x4000L -> ULTRA_LOW_LATENCY (~45-55ms, 48kHz / 24-bit, ZERO quality loss!)
                //   0x2000L -> LOW_LATENCY (~60-75ms, 48kHz / 24-bit, ZERO quality loss!)
                //   0x1000L -> HIGH_QUALITY / R2.2 Lossless (44.1kHz / 24-bit)
                boolean isLowLat = "ull".equals(tier) || "ll".equals(tier);
                int srMask = isLowLat ? 2 /* 48000 Hz */ : (mSavedWasLossless ? 1 /* 44100 Hz */ : 2);
                int bpsMask = 2; // 24-bit studio depth preserved in ALL modes!
                int chMask = 2;  // Stereo
                long spec1 = "ull".equals(tier) ? APTX_MODE_ULTRA_LOW_LATENCY
                        : ("ll".equals(tier) ? APTX_MODE_LOW_LATENCY : APTX_MODE_HIGH_QUALITY);
                long spec3 = isLowLat ? 0L : (mSavedWasLossless ? 0x2000L : 0L);

                // Workaround for AOSP A2dpCodecConfig::setCodecUserConfig same-rate no-op:
                // if already on 48kHz with a different spec1 mode, briefly nudge sample rate so
                // p_restart_output=true fires and reconfigures BOTH ADSP & WCN785x!
                if (isLowLat && curSrMask == 2 && curSpec1 != spec1) {
                    Object nudge = cfgCtor.newInstance(typeObj, 1_000_000, 1, bpsMask, chMask,
                            spec1, 0L, 0L, 0L);
                    a2dp.getClass().getMethod("setCodecConfigPreference", BluetoothDevice.class, cfgClass)
                            .invoke(a2dp, dev, nudge);
                    try { Thread.sleep(160); } catch (InterruptedException ignored) {}
                }

                Object cfg = cfgCtor.newInstance(typeObj, 1_000_000, srMask, bpsMask, chMask,
                        spec1, 0L, spec3, 0L);
                a2dp.getClass().getMethod("setCodecConfigPreference", BluetoothDevice.class, cfgClass)
                        .invoke(a2dp, dev, cfg);
                Log.i(TAG, "BtLowLatencyBridge aptX Adaptive -> "
                        + (isLowLat ? ("48kHz/24-bit " + tier.toUpperCase() + " (spec1=0x" + Long.toHexString(spec1) + ")")
                                    : (mSavedWasLossless ? "44.1kHz/24-bit LOSSLESS" : "48kHz/24-bit HQ")));
            } catch (Throwable t) {
                Log.w(TAG, "switchAptxAdaptive error", t);
            }
        }

        private void switchLdacSampleRate(BluetoothProfile a2dp, BluetoothDevice dev, Object codecStatus, int srMask) {
            try {
                Class<?> typeClass = Class.forName("android.bluetooth.BluetoothCodecType");
                Class<?> cfgClass = Class.forName("android.bluetooth.BluetoothCodecConfig");
                Object typeObj = resolveCodecTypeObj(codecStatus, CODEC_LDAC, 0x00aa012dffL, "LDAC");
                Constructor<?> cfgCtor = cfgClass.getDeclaredConstructor(
                        typeClass, int.class, int.class, int.class, int.class,
                        long.class, long.class, long.class, long.class);
                cfgCtor.setAccessible(true);
                Object cfg = cfgCtor.newInstance(typeObj, 1_000_000, srMask, 2, 2, 1003L /* ABR */, 0L, 0L, 0L);
                a2dp.getClass().getMethod("setCodecConfigPreference", BluetoothDevice.class, cfgClass)
                        .invoke(a2dp, dev, cfg);
                Log.i(TAG, "BtLowLatencyBridge LDAC sampleRate mask -> " + srMask);
            } catch (Throwable t) {
                Log.w(TAG, "switchLdacSampleRate warning", t);
            }
        }
    }

    // =========================================================================
    // HELPERS
    // =========================================================================

    private static int sysColor(Resources res, String name, int fallback) {
        try {
            int id = res.getIdentifier(name, "color", "android");
            if (id != 0) return res.getColor(id, null);
        } catch (Throwable ignored) {}
        return fallback;
    }

    private static int withAlpha(int color, int alpha) {
        return (color & 0x00FFFFFF) | ((alpha & 0xFF) << 24);
    }

    private static int blendColors(int base, int overlay, float ratio) {
        int a = Color.alpha(base);
        int r = Math.round(Color.red(base) * (1f - ratio) + Color.red(overlay) * ratio);
        int g = Math.round(Color.green(base) * (1f - ratio) + Color.green(overlay) * ratio);
        int b = Math.round(Color.blue(base) * (1f - ratio) + Color.blue(overlay) * ratio);
        return Color.argb(a, Math.min(255, r), Math.min(255, g), Math.min(255, b));
    }

    private static int dp(Context ctx, float dp) {
        return Math.round(TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, dp, ctx.getResources().getDisplayMetrics()));
    }

    private static float sp(Context ctx, float sp) {
        return TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_SP, sp, ctx.getResources().getDisplayMetrics());
    }

    private static JSONObject readFocusPenStateFile() {
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL("http://127.0.0.1:47624/status").openConnection();
            c.setRequestMethod("GET");
            c.setConnectTimeout(350);
            c.setReadTimeout(500);
            if (c.getResponseCode() == 200) {
                java.io.InputStream is = c.getInputStream();
                byte[] buf = new byte[4096];
                java.io.ByteArrayOutputStream baos = new java.io.ByteArrayOutputStream();
                int n;
                while ((n = is.read(buf)) > 0) baos.write(buf, 0, n);
                is.close();
                return new JSONObject(baos.toString("UTF-8"));
            }
        } catch (Throwable ignored) {
        } finally {
            if (c != null) c.disconnect();
        }
        return null;
    }

    // =========================================================================
    // ROTATION-AWARE MAGNETIC-EDGE XIAOMI FOCUS PEN OSD CONTROLLER (muyu)
    // =========================================================================
    // Physical magnetic strip location on Xiaomi Pad 7 Pro (muyu):
    //   Surface.ROTATION_90  (Landscape normal)   -> TOP edge
    //   Surface.ROTATION_270 (Landscape reverse)  -> BOTTOM edge
    //   Surface.ROTATION_0   (Portrait normal)    -> RIGHT edge
    //   Surface.ROTATION_180 (Portrait reverse)   -> LEFT edge
    private static final class PenMagneticOsdController {
        private final Context mCtx;
        private final WindowManager mWm;
        private final DisplayManager mDm;
        private final FrameLayout mRoot;
        private final OsdPillView mPill;
        private final WindowManager.LayoutParams mLp;
        private boolean mAttached = false;
        private boolean mShowing = false;
        private int mLastRotation = -1;

        private final Runnable mAutoHide = new Runnable() {
            @Override public void run() { hideAnimated(); }
        };

        private final DisplayManager.DisplayListener mRotListener = new DisplayManager.DisplayListener() {
            @Override public void onDisplayAdded(int displayId) {}
            @Override public void onDisplayRemoved(int displayId) {}
            @Override public void onDisplayChanged(int displayId) {
                if (displayId != Display.DEFAULT_DISPLAY || !mShowing || !mAttached) return;
                int rot = readCurrentRotation();
                if (rot != mLastRotation) {
                    applyEdgeForRotation(rot, true);
                }
            }
        };

        PenMagneticOsdController(Context ctx) {
            mCtx = ctx;
            mWm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            mDm = (DisplayManager) ctx.getSystemService(Context.DISPLAY_SERVICE);

            mRoot = new FrameLayout(ctx);
            mRoot.setClipChildren(false);
            mRoot.setClipToPadding(false);

            mPill = new OsdPillView(ctx, new TouchCallback() {
                @Override public void onTouchStarted() {}
                @Override public void onTouchEnded() {}
                @Override public void onScrubSlider(int mode, float frac) {}
                @Override public void onToggleMute() { openFocusPenApp(); }
                @Override public void onToggleMixer() { openFocusPenApp(); }
                @Override public void onCapsTap() { openFocusPenApp(); }
            });
            mPill.setOnClickListener(new View.OnClickListener() {
                @Override public void onClick(View v) { openFocusPenApp(); }
            });
            mRoot.addView(mPill, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

            int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                    | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
            mLp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    2020 /* TYPE_VOLUME_OVERLAY */,
                    flags,
                    PixelFormat.TRANSLUCENT);
            mLp.setTitle("MuyuFocusPenOsd");
            mLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
            mLp.y = dp(ctx, 28);

            if (mDm != null) {
                try { mDm.registerDisplayListener(mRotListener, sMain); } catch (Throwable ignored) {}
            }
        }

        private void openFocusPenApp() {
            try {
                Intent it = new Intent();
                it.setClassName("com.muyu.focuspen", "com.muyu.focuspen.MainActivity");
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                mCtx.startActivity(it);
                hideAnimated();
            } catch (Throwable ignored) {}
        }

        private int readCurrentRotation() {
            try {
                if (mDm != null) {
                    Display d = mDm.getDisplay(Display.DEFAULT_DISPLAY);
                    if (d != null) return d.getRotation();
                }
            } catch (Throwable ignored) {}
            try {
                Display d = mWm.getDefaultDisplay();
                if (d != null) return d.getRotation();
            } catch (Throwable ignored) {}
            return android.view.Surface.ROTATION_90;
        }

        private void applyEdgeForRotation(int rot, boolean updateLive) {
            mLastRotation = rot;
            if (rot == android.view.Surface.ROTATION_90) {
                // Normal Landscape -> Pen magnetic strip is at TOP (horizontal)
                mPill.setPenOrientation(0);
                mLp.gravity = Gravity.TOP | Gravity.CENTER_HORIZONTAL;
                mLp.x = 0;
                mLp.y = dp(mCtx, 28);
            } else if (rot == android.view.Surface.ROTATION_270) {
                // Reverse Landscape -> Pen magnetic strip is at BOTTOM (horizontal)
                mPill.setPenOrientation(0);
                mLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
                mLp.x = 0;
                mLp.y = dp(mCtx, 34);
            } else if (rot == android.view.Surface.ROTATION_0) {
                // Natural Portrait -> Pen magnetic strip is at RIGHT (vertical pill, -90deg inward)
                mPill.setPenOrientation(1);
                mLp.gravity = Gravity.RIGHT | Gravity.CENTER_VERTICAL;
                mLp.x = dp(mCtx, 14);
                mLp.y = 0;
            } else {
                // Reverse Portrait (ROTATION_180) -> Pen magnetic strip is at LEFT (vertical pill, +90deg inward)
                mPill.setPenOrientation(2);
                mLp.gravity = Gravity.LEFT | Gravity.CENTER_VERTICAL;
                mLp.x = dp(mCtx, 14);
                mLp.y = 0;
            }
            if (updateLive && mAttached) {
                try { mWm.updateViewLayout(mRoot, mLp); } catch (Throwable ignored) {}
            }
        }

        void show(String title, String subtitle, int soc, boolean charging, boolean placeErr) {
            sMain.removeCallbacks(mAutoHide);
            int rot = readCurrentRotation();
            applyEdgeForRotation(rot, mAttached);

            mPill.refreshPalette();
            mPill.setPenState(title, subtitle, soc, charging, placeErr);

            if (!mAttached) {
                try {
                    mWm.addView(mRoot, mLp);
                    mAttached = true;
                } catch (Throwable t) {
                    try {
                        mLp.type = 2038;
                        mWm.addView(mRoot, mLp);
                        mAttached = true;
                    } catch (Throwable ignored) { return; }
                }
            }

            if (!mShowing) {
                mShowing = true;
                mRoot.animate().cancel();
                float startTx = 0f, startTy = 0f;
                if (rot == android.view.Surface.ROTATION_90) startTy = -dp(mCtx, 30);
                else if (rot == android.view.Surface.ROTATION_270) startTy = dp(mCtx, 30);
                else if (rot == android.view.Surface.ROTATION_0) startTx = dp(mCtx, 36);
                else startTx = -dp(mCtx, 36);

                mRoot.setAlpha(0f);
                mRoot.setTranslationX(startTx);
                mRoot.setTranslationY(startTy);
                mRoot.setScaleX(0.94f);
                mRoot.setScaleY(0.94f);
                mRoot.animate()
                        .alpha(1f)
                        .translationX(0f)
                        .translationY(0f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(230)
                        .setInterpolator(new PathInterpolator(0.05f, 0.7f, 0.1f, 1.0f))
                        .setListener(null)
                        .start();
            } else {
                mRoot.animate().cancel();
                mRoot.setAlpha(1f);
                mRoot.setTranslationX(0f);
                mRoot.setTranslationY(0f);
                mRoot.setScaleX(1f);
                mRoot.setScaleY(1f);
            }
            sMain.postDelayed(mAutoHide, 2800L);
        }

        void hideAnimated() {
            sMain.removeCallbacks(mAutoHide);
            if (!mAttached || !mShowing) return;
            mShowing = false;
            float endTx = 0f, endTy = 0f;
            if (mLastRotation == android.view.Surface.ROTATION_90) endTy = -dp(mCtx, 22);
            else if (mLastRotation == android.view.Surface.ROTATION_270) endTy = dp(mCtx, 22);
            else if (mLastRotation == android.view.Surface.ROTATION_0) endTx = dp(mCtx, 26);
            else endTx = -dp(mCtx, 26);

            mRoot.animate().cancel();
            mRoot.animate()
                    .alpha(0f)
                    .translationX(endTx)
                    .translationY(endTy)
                    .scaleX(0.95f)
                    .scaleY(0.95f)
                    .setDuration(190)
                    .setInterpolator(new PathInterpolator(0.3f, 0f, 0.8f, 0.15f))
                    .setListener(new AnimatorListenerAdapter() {
                        @Override public void onAnimationEnd(Animator animation) {
                            if (!mShowing && mAttached) {
                                try { mWm.removeViewImmediate(mRoot); } catch (Throwable ignored) {}
                                mAttached = false;
                            }
                        }
                    })
                    .start();
        }
    }

    // =========================================================================
    // HYPEROS FOCUS PEN LASER POINTER, SPOTLIGHT PROJECTOR & PEN OSD RECEIVER
    // =========================================================================

    private static final class FocusPenOverlayController {
        private static final int UDP_PORT = 47623;
        private static final long IDLE_FADE_MS = 560L;
        private static final long HIGHLIGHTER_FADE_MS = 4500L;

        private final Context mCtx;
        private final WindowManager mWm;
        private final LaserCanvasView mView;
        private final PenMagneticOsdController mPenOsd;
        private final WindowManager.LayoutParams mLp;
        private boolean mAttached = false;
        private boolean mVisible = false;
        private volatile boolean mVrrPen120Active = false;
        private volatile float mUserPeakHz = 144.0f;

        private final Runnable mIdleFadeRunnable = new Runnable() {
            @Override public void run() {
                hideBeam();
            }
        };

        FocusPenOverlayController(Context ctx) {
            mCtx = ctx;
            mWm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            mView = new LaserCanvasView(ctx);
            mPenOsd = new PenMagneticOsdController(ctx);

            int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                    | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;
            mLp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    2020 /* TYPE_VOLUME_OVERLAY */,
                    flags,
                    PixelFormat.TRANSLUCENT);
            mLp.setTitle("MuyuFocusPenLaser");
        }

        void start() {
            Thread t = new Thread(new Runnable() {
                @Override public void run() {
                    runUdpLoop();
                }
            }, "MuyuFocusPenUdp");
            t.setDaemon(true);
            t.start();
            // Apply clean XiaomiPenBattery channel silence shortly after SystemUI startup
            sMain.postDelayed(new Runnable() {
                @Override public void run() {
                    try {
                        JSONObject st = readFocusPenStateFile();
                        boolean hide = true;
                        if (st != null) {
                            JSONObject cfg = st.optJSONObject("config");
                            if (cfg != null) hide = cfg.optBoolean("hideStatusBarNotif", true);
                        }
                        if (hide) applyPenBatteryNotifSilence(true);
                    } catch (Throwable ignored) {}
                }
            }, 4500L);
        }

        private void runUdpLoop() {
            java.net.DatagramSocket sock = null;
            try {
                sock = new java.net.DatagramSocket(UDP_PORT, java.net.InetAddress.getByName("127.0.0.1"));
                byte[] buf = new byte[512];
                java.net.DatagramPacket pkt = new java.net.DatagramPacket(buf, buf.length);
                Log.i(TAG, "FocusPenOverlayController listening on UDP 127.0.0.1:" + UDP_PORT);
                while (true) {
                    sock.receive(pkt);
                    final String msg = new String(pkt.getData(), pkt.getOffset(), pkt.getLength(), StandardCharsets.UTF_8).trim();
                    if (msg.isEmpty()) continue;
                    // Handle Adaptive 144Hz <-> 120Hz VRR in-process immediately (<2ms, zero fork, zero EPERM!)
                    if (msg.startsWith("R|120")) {
                        applyAdaptiveVrr120();
                        continue;
                    } else if (msg.startsWith("R|144") || msg.startsWith("R|auto")) {
                        restoreAdaptiveVrrNative();
                        continue;
                    }
                    sMain.post(new Runnable() {
                        @Override public void run() { handlePacket(msg); }
                    });
                }
            } catch (Throwable t) {
                Log.w(TAG, "FocusPenOverlay UDP loop ended", t);
            } finally {
                if (sock != null) try { sock.close(); } catch (Throwable ignored) {}
            }
        }

        private void applyAdaptiveVrr120() {
            try {
                float cur = Settings.System.getFloat(mCtx.getContentResolver(), "peak_refresh_rate", 144.0f);
                if (!mVrrPen120Active) {
                    if (cur <= 121.0f && cur > 30.0f) {
                        // User explicitly picked 60/90/120Hz — pen works natively, never touch it!
                        return;
                    }
                    if (cur > 121.0f && cur <= 145.0f) {
                        mUserPeakHz = cur;
                    }
                }
                if (cur > 121.0f || !mVrrPen120Active) {
                    mVrrPen120Active = true;
                    Settings.System.putFloat(mCtx.getContentResolver(), "peak_refresh_rate", 120.0f);
                }
            } catch (Throwable t) {
                Log.w(TAG, "applyAdaptiveVrr120 failed", t);
            }
        }

        private void restoreAdaptiveVrrNative() {
            try {
                if (!mVrrPen120Active) return;
                mVrrPen120Active = false;
                float target = (mUserPeakHz > 121.0f && mUserPeakHz <= 145.0f) ? mUserPeakHz : 144.0f;
                Settings.System.putFloat(mCtx.getContentResolver(), "peak_refresh_rate", target);
            } catch (Throwable t) {
                Log.w(TAG, "restoreAdaptiveVrrNative failed", t);
            }
        }

        private void applyPenBatteryNotifSilence(boolean hide) {
            try {
                int uid = mCtx.getPackageManager().getPackageUid("org.lineageos.pen", 0);
                Method getSvc = android.app.NotificationManager.class.getDeclaredMethod("getService");
                getSvc.setAccessible(true);
                Object inm = getSvc.invoke(null);
                if (inm == null) return;

                // Fetch XiaomiPenBattery channel ONLY (keep XiaomiPen pairing channel intact!)
                Object ch = null;
                for (Method m : inm.getClass().getMethods()) {
                    if ("getNotificationChannelForPackage".equals(m.getName())) {
                        Class<?>[] pt = m.getParameterTypes();
                        if (pt.length == 5) {
                            ch = m.invoke(inm, "org.lineageos.pen", uid, "XiaomiPenBattery", null, false);
                            break;
                        } else if (pt.length == 4) {
                            ch = m.invoke(inm, "org.lineageos.pen", uid, "XiaomiPenBattery", false);
                            break;
                        }
                    }
                }
                if (ch instanceof android.app.NotificationChannel) {
                    android.app.NotificationChannel nc = (android.app.NotificationChannel) ch;
                    nc.setImportance(hide ? 0 /* IMPORTANCE_NONE */ : 2 /* IMPORTANCE_LOW */);
                    try {
                        Method lockM = nc.getClass().getMethod("lockFields", int.class);
                        lockM.invoke(nc, 4 /* USER_LOCKED_IMPORTANCE */);
                    } catch (Throwable ignored) {}
                    for (Method m : inm.getClass().getMethods()) {
                        if ("updateNotificationChannelForPackage".equals(m.getName())
                                && m.getParameterTypes().length == 3) {
                            m.invoke(inm, "org.lineageos.pen", uid, nc);
                            break;
                        }
                    }
                    Log.i(TAG, "Updated org.lineageos.pen XiaomiPenBattery channel importance=" + (hide ? 0 : 2));
                }
                if (hide) {
                    // Also cancel currently posted XiaomiPenBattery notification (id=1001)
                    for (Method m : inm.getClass().getMethods()) {
                        if ("cancelNotificationWithTag".equals(m.getName())) {
                            Class<?>[] pt = m.getParameterTypes();
                            if (pt.length == 5) {
                                m.invoke(inm, "org.lineageos.pen", "org.lineageos.pen", null, 1001, 0);
                                break;
                            } else if (pt.length == 4) {
                                m.invoke(inm, "org.lineageos.pen", null, 1001, 0);
                                break;
                            }
                        }
                    }
                }
            } catch (Throwable t) {
                Log.w(TAG, "applyPenBatteryNotifSilence(" + hide + ") error", t);
            }
        }

        private void handlePacket(String msg) {
            try {
                String[] parts = msg.split("\\|", -1);
                if (parts.length == 0) return;
                if ("O".equals(parts[0]) && parts.length >= 7) {
                    // O|<event>|<soc>|<charging>|<docked>|<placeErr>|<subtitle>
                    int soc = Integer.parseInt(parts[2]);
                    boolean charging = "1".equals(parts[3]);
                    boolean placeErr = "1".equals(parts[5]);
                    String sub = parts[6];
                    mPenOsd.show("Xiaomi Focus Pen", sub, soc, charging, placeErr);
                } else if ("M".equals(parts[0]) && parts.length >= 7) {
                    // M|<mode>|<dx>|<dy>|<color>|<size>|<radius>
                    String mode = parts[1];
                    float dx = Float.parseFloat(parts[2]);
                    float dy = Float.parseFloat(parts[3]);
                    int color = parseColorSafe(parts[4], 0xFFFF3B30);
                    float size = Float.parseFloat(parts[5]);
                    int radiusDp = Integer.parseInt(parts[6]);
                    int mKind = "spotlight".equals(mode) ? 1 : ("highlighter".equals(mode) ? 2 : 0);
                    showOrMoveBeam(mKind, dx, dy, color, size, radiusDp);
                } else if ("P".equals(parts[0]) && parts.length >= 2) {
                    int color = parseColorSafe(parts[1], 0xFFFF3B30);
                    if (mVisible) mView.triggerPulse(color);
                } else if ("C".equals(parts[0])) {
                    mView.clearInk();
                    hideBeam();
                } else if ("N".equals(parts[0]) && parts.length >= 2) {
                    applyPenBatteryNotifSilence("hide".equals(parts[1]));
                }
            } catch (Throwable ignored) {}
        }

        private void showOrMoveBeam(int modeKind, float dx, float dy, int color, float size, int radiusDp) {
            sMain.removeCallbacks(mIdleFadeRunnable);
            boolean freshlyOpened = !mVisible;
            if (!mAttached) {
                try {
                    mWm.addView(mView, mLp);
                    mAttached = true;
                } catch (Throwable t) {
                    try {
                        mLp.type = 2038;
                        mWm.addView(mView, mLp);
                        mAttached = true;
                    } catch (Throwable ignored) { return; }
                }
            }
            if (!mVisible) {
                mVisible = true;
                mView.resetToCenter();
                mView.animate().cancel();
                mView.setAlpha(0f);
                mView.animate().alpha(1f).setDuration(110).setListener(null).start();
            }
            mView.updateMotion(modeKind, dx, dy, color, size, radiusDp, freshlyOpened);
            sMain.postDelayed(mIdleFadeRunnable, modeKind == 2 ? HIGHLIGHTER_FADE_MS : IDLE_FADE_MS);
        }

        private void hideBeam() {
            if (!mAttached || !mVisible) return;
            mVisible = false;
            mView.animate().cancel();
            mView.animate()
                    .alpha(0f)
                    .setDuration(260)
                    .setListener(new AnimatorListenerAdapter() {
                        @Override public void onAnimationEnd(Animator animation) {
                            if (!mVisible && mAttached) {
                                try { mWm.removeViewImmediate(mView); } catch (Throwable ignored) {}
                                mAttached = false;
                                mView.clearTrail();
                                mView.clearInk();
                            }
                        }
                    })
                    .start();
        }

        private static int parseColorSafe(String hex, int def) {
            try { return Color.parseColor(hex); } catch (Throwable ignored) { return def; }
        }

        private static final class LaserCanvasView extends View {
            private static final int TRAIL_MAX = 14;
            private static final int INK_MAX = 260;
            private final float mDensity;
            private final float[] mTrailX = new float[TRAIL_MAX];
            private final float[] mTrailY = new float[TRAIL_MAX];
            private int mTrailCount = 0;

            private final float[] mInkX = new float[INK_MAX];
            private final float[] mInkY = new float[INK_MAX];
            private int mInkCount = 0;

            private int mModeKind = 0; // 0=laser, 1=spotlight, 2=highlighter
            private float mTargetX = 0f, mTargetY = 0f;
            private float mX = 0f, mY = 0f;
            private int mColor = 0xFFFF3B30;
            private float mSize = 1.0f;
            private int mSpotRadiusDp = 135;
            private float mPulseAnim = 0f;
            private boolean mTickRunning = false;

            private final Paint mPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint mScrimPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
            private final Paint mClearPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

            private final Choreographer.FrameCallback mTick = new Choreographer.FrameCallback() {
                @Override
                public void doFrame(long frameTimeNanos) {
                    if (!mTickRunning) return;
                    float dx = mTargetX - mX;
                    float dy = mTargetY - mY;
                    mX += dx * 0.42f;
                    mY += dy * 0.42f;

                    if (mModeKind == 0) {
                        for (int i = Math.min(mTrailCount, TRAIL_MAX - 1); i > 0; i--) {
                            mTrailX[i] = mTrailX[i - 1];
                            mTrailY[i] = mTrailY[i - 1];
                        }
                        mTrailX[0] = mX;
                        mTrailY[0] = mY;
                        if (mTrailCount < TRAIL_MAX) mTrailCount++;
                    } else if (mModeKind == 2) {
                        if (mInkCount == 0 || Math.hypot(mX - mInkX[mInkCount - 1], mY - mInkY[mInkCount - 1]) > 2.5f * mDensity) {
                            if (mInkCount >= INK_MAX) {
                                System.arraycopy(mInkX, 1, mInkX, 0, INK_MAX - 1);
                                System.arraycopy(mInkY, 1, mInkY, 0, INK_MAX - 1);
                                mInkCount = INK_MAX - 1;
                            }
                            mInkX[mInkCount] = mX;
                            mInkY[mInkCount] = mY;
                            mInkCount++;
                        }
                    }
                    if (mPulseAnim > 0.01f) {
                        mPulseAnim *= 0.88f;
                    } else {
                        mPulseAnim = 0f;
                    }

                    invalidate();
                    boolean moving = (Math.abs(dx) > 0.35f || Math.abs(dy) > 0.35f || mPulseAnim > 0.01f);
                    if (moving && isAttachedToWindow()) {
                        Choreographer.getInstance().postFrameCallback(this);
                    } else {
                        mTickRunning = false;
                    }
                }
            };

            LaserCanvasView(Context ctx) {
                super(ctx);
                mDensity = ctx.getResources().getDisplayMetrics().density;
                setLayerType(LAYER_TYPE_HARDWARE, null);
                mScrimPaint.setColor(0x98000000);
                mClearPaint.setXfermode(new PorterDuffXfermode(PorterDuff.Mode.CLEAR));
            }

            void resetToCenter() {
                DisplayMetrics dm = getResources().getDisplayMetrics();
                mX = mTargetX = dm.widthPixels * 0.5f;
                mY = mTargetY = dm.heightPixels * 0.5f;
                mTrailCount = 0;
            }

            void clearTrail() {
                mTrailCount = 0;
                mTickRunning = false;
            }

            void clearInk() {
                mInkCount = 0;
                invalidate();
            }

            void triggerPulse(int color) {
                mColor = color;
                mPulseAnim = 1.0f;
                ensureTick();
            }

            void updateMotion(int modeKind, float dx, float dy, int color, float size, int radiusDp, boolean reset) {
                DisplayMetrics dm = getResources().getDisplayMetrics();
                float w = Math.max(1f, getWidth() > 0 ? getWidth() : dm.widthPixels);
                float h = Math.max(1f, getHeight() > 0 ? getHeight() : dm.heightPixels);
                if (reset || (mTargetX == 0f && mTargetY == 0f)) {
                    mX = mTargetX = w * 0.5f;
                    mY = mTargetY = h * 0.5f;
                    mTrailCount = 0;
                    mInkCount = 0;
                }
                if (mModeKind != modeKind) {
                    mTrailCount = 0;
                    if (modeKind != 2) mInkCount = 0;
                }
                mModeKind = modeKind;
                mColor = color;
                mSize = Math.max(0.5f, Math.min(2.0f, size));
                mSpotRadiusDp = Math.max(70, Math.min(240, radiusDp));
                mTargetX = Math.max(12f * mDensity, Math.min(w - 12f * mDensity, mTargetX + dx * mDensity * 1.4f));
                mTargetY = Math.max(12f * mDensity, Math.min(h - 12f * mDensity, mTargetY + dy * mDensity * 1.4f));
                ensureTick();
            }

            private void ensureTick() {
                if (!mTickRunning) {
                    mTickRunning = true;
                    Choreographer.getInstance().postFrameCallback(mTick);
                }
            }

            @Override
            protected void onDetachedFromWindow() {
                mTickRunning = false;
                super.onDetachedFromWindow();
            }

            @Override
            protected void onDraw(Canvas canvas) {
                float w = getWidth();
                float h = getHeight();
                if (w <= 4f || h <= 4f) return;

                if (mModeKind == 1) {
                    // HyperOS Spotlight Projector: dimmed scrim + glowing crystal-clear circular spotlight
                    float r = mSpotRadiusDp * mDensity * mSize;
                    int save = canvas.saveLayer(0f, 0f, w, h, null);
                    canvas.drawRect(0f, 0f, w, h, mScrimPaint);
                    canvas.drawCircle(mX, mY, r, mClearPaint);
                    canvas.restoreToCount(save);

                    // Crisp glowing spotlight rim
                    mPaint.setStyle(Paint.Style.STROKE);
                    mPaint.setStrokeWidth(2.4f * mDensity);
                    mPaint.setColor(withAlpha(Color.WHITE, 190));
                    canvas.drawCircle(mX, mY, r, mPaint);

                    mPaint.setStrokeWidth(6f * mDensity);
                    mPaint.setColor(withAlpha(mColor, 72));
                    canvas.drawCircle(mX, mY, r + 2f * mDensity, mPaint);
                    mPaint.setStyle(Paint.Style.FILL);
                } else if (mModeKind == 2) {
                    // HyperOS Highlighter / On-Screen Annotation Ink
                    if (mInkCount >= 2) {
                        mPaint.setStyle(Paint.Style.STROKE);
                        mPaint.setStrokeCap(Paint.Cap.ROUND);
                        mPaint.setStrokeJoin(Paint.Join.ROUND);
                        Path inkPath = new Path();
                        inkPath.moveTo(mInkX[0], mInkY[0]);
                        for (int i = 1; i < mInkCount; i++) {
                            inkPath.lineTo(mInkX[i], mInkY[i]);
                        }
                        mPaint.setColor(withAlpha(mColor, 80));
                        mPaint.setStrokeWidth(18f * mSize * mDensity);
                        canvas.drawPath(inkPath, mPaint);

                        mPaint.setColor(withAlpha(mColor, 205));
                        mPaint.setStrokeWidth(7.5f * mSize * mDensity);
                        canvas.drawPath(inkPath, mPaint);
                        mPaint.setStyle(Paint.Style.FILL);
                    }
                    // Active nib indicator
                    mPaint.setColor(withAlpha(mColor, 220));
                    canvas.drawCircle(mX, mY, 7f * mDensity * mSize, mPaint);
                    mPaint.setColor(0xEEFFFFFF);
                    canvas.drawCircle(mX, mY, 3.2f * mDensity * mSize, mPaint);
                } else {
                    // HyperOS Laser Pointer (Proyektor Poin): silky fading comet trail + multi-layer glowing laser dot
                    if (mTrailCount >= 2) {
                        mPaint.setStyle(Paint.Style.STROKE);
                        mPaint.setStrokeCap(Paint.Cap.ROUND);
                        for (int i = 0; i < mTrailCount - 1; i++) {
                            float frac = 1f - ((float) i / (float) mTrailCount);
                            mPaint.setColor(withAlpha(mColor, Math.round(135 * frac * frac)));
                            mPaint.setStrokeWidth((9.5f * mSize * frac) * mDensity);
                            canvas.drawLine(mTrailX[i], mTrailY[i], mTrailX[i + 1], mTrailY[i + 1], mPaint);
                        }
                        mPaint.setStyle(Paint.Style.FILL);
                    }

                    float outerR = 26f * mDensity * mSize;
                    RadialGradient halo = new RadialGradient(
                            mX, mY, outerR,
                            new int[]{withAlpha(mColor, 200), withAlpha(mColor, 75), 0x00000000},
                            new float[]{0.18f, 0.55f, 1.0f},
                            Shader.TileMode.CLAMP);
                    mPaint.setShader(halo);
                    canvas.drawCircle(mX, mY, outerR, mPaint);
                    mPaint.setShader(null);

                    // Saturated ring + incandescent hot white core
                    mPaint.setColor(mColor);
                    canvas.drawCircle(mX, mY, 7.2f * mDensity * mSize, mPaint);
                    mPaint.setColor(0xEEFFFFFF);
                    canvas.drawCircle(mX, mY, 3.6f * mDensity * mSize, mPaint);
                }

                if (mPulseAnim > 0.01f) {
                    float pr = (20f + (1f - mPulseAnim) * 56f) * mDensity * mSize;
                    mPaint.setStyle(Paint.Style.STROKE);
                    mPaint.setStrokeWidth(3f * mDensity);
                    mPaint.setColor(withAlpha(mColor, Math.round(220 * mPulseAnim)));
                    canvas.drawCircle(mX, mY, pr, mPaint);
                    mPaint.setStyle(Paint.Style.FILL);
                }
            }
        }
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

    private static float getFloatField(Object target, String name, float def) {
        try {
            Field f = findField(target.getClass(), name);
            if (f != null) return f.getFloat(target);
        } catch (Throwable ignored) {}
        return def;
    }
}
