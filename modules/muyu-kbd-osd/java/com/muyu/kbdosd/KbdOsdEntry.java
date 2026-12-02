package com.muyu.kbdosd;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Application;
import android.app.KeyguardManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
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
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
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
    private static StatusBarAudioChipController sStatusBarChip;

    public static void install(final Application app) {
        if (app == null) return;
        if (!sInstalled.compareAndSet(false, true)) return;
        sApp = app;

        sMain.post(new Runnable() {
            @Override
            public void run() {
                try {
                    sHud = new OsdWindowController(app);
                    sStatusBarChip = new StatusBarAudioChipController(app);
                    sStatusBarChip.start();
                    installBrightnessDialogSuppressor(app);
                    installVolumeChangeReceiver(app);
                    installPreviewReceiver(app);
                    scheduleVolumeCallbackHook();
                    Log.i(TAG, "Adaptive Keyboard OSD v2.1.1 (+ Live StatusBar Rate/Codec/BP Chip) installed in " + app.getPackageName());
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
                            sMain.postDelayed(new Runnable() {
                                @Override public void run() { showLiveBrightnessHud(); }
                            }, 40);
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

                // Only update HUD if triggered by keyboard recently OR our Volume HUD is already open!
                boolean kbdRecent = (now - sLastKbdVolumeMs) < SUPPRESS_WINDOW_MS;
                boolean hudOpenOnVol = sHud.isShowingMode(MODE_VOLUME);
                if (!kbdRecent && !hudOpenOnVol) return;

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
                            // Normal system volume button pressed -> show Per-App Volume dock alongside stock panel!
                            sMain.post(new Runnable() {
                                @Override public void run() {
                                    if (sHud != null) sHud.showSystemVolumeMixerDock();
                                }
                            });
                        } else if ("onDismissRequested".equals(mname)) {
                            sMain.post(new Runnable() {
                                @Override public void run() {
                                    if (sHud != null) sHud.onStockVolumeDialogDismissed();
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
                    if (sStatusBarChip != null) sStatusBarChip.pollOnceNow();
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
        void onCapsTap();
    }

    private static final class OsdWindowController implements TouchCallback {
        private final Context mCtx;
        private final WindowManager mWm;
        private final LinearLayout mRoot;
        private final FrameLayout mMixerHost;
        private final LinearLayout mMixerCard;
        private final LinearLayout mDevicePopupCard;
        private final LinearLayout mSecondaryDevBar;
        private final LinearLayout mBottomRow;
        private final OsdPillView mPill;
        private final TextView mMixerChip;
        private final WindowManager.LayoutParams mLp;
        private boolean mAttached = false;
        private boolean mShowing = false;
        private boolean mDragging = false;
        private boolean mMixerExpanded = false;
        private boolean mSysDockOnly = false;
        private boolean mCurrentAnchorSide = false;
        private int mLastAppliedVolIndex = -1;

        private final Runnable mHideRunnable = new Runnable() {
            @Override
            public void run() {
                if (!mDragging) animateHide();
            }
        };

        OsdWindowController(Context ctx) {
            mCtx = ctx;
            mWm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);

            mRoot = new LinearLayout(ctx);
            mRoot.setOrientation(LinearLayout.VERTICAL);
            mRoot.setGravity(Gravity.CENTER_HORIZONTAL);
            int pad = dp(ctx, 10);
            mRoot.setPadding(pad, pad, pad, pad);
            mRoot.setClipChildren(false);
            mRoot.setClipToPadding(false);

            // 1. Expandable Adaptive Monet Per-App Volume & Multi-Device Mixer Host (supports in-panel Dropdown Popup!)
            mMixerHost = new FrameLayout(ctx);
            mMixerHost.setVisibility(View.GONE);
            mMixerHost.setClipChildren(false);
            mMixerHost.setClipToPadding(false);

            mMixerCard = new LinearLayout(ctx);
            mMixerCard.setOrientation(LinearLayout.VERTICAL);
            mMixerHost.addView(mMixerCard, new FrameLayout.LayoutParams(
                    dp(ctx, 356), ViewGroup.LayoutParams.WRAP_CONTENT));

            mDevicePopupCard = new LinearLayout(ctx);
            mDevicePopupCard.setOrientation(LinearLayout.VERTICAL);
            mDevicePopupCard.setVisibility(View.GONE);
            mDevicePopupCard.setClickable(true);
            FrameLayout.LayoutParams popLp = new FrameLayout.LayoutParams(
                    dp(ctx, 356), ViewGroup.LayoutParams.WRAP_CONTENT);
            popLp.gravity = Gravity.CENTER;
            mMixerHost.addView(mDevicePopupCard, popLp);

            LinearLayout.LayoutParams mcLp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            mcLp.setMargins(0, 0, 0, dp(ctx, 10));
            mRoot.addView(mMixerHost, mcLp);

            // 1b. Compact Secondary Active Playback Device Slider (auto-appears when 2+ devices play simultaneously!)
            mSecondaryDevBar = new LinearLayout(ctx);
            mSecondaryDevBar.setOrientation(LinearLayout.VERTICAL);
            mSecondaryDevBar.setVisibility(View.GONE);
            LinearLayout.LayoutParams sdLp = new LinearLayout.LayoutParams(
                    dp(ctx, 356), ViewGroup.LayoutParams.WRAP_CONTENT);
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
        }

        private void applyWindowAnchorMode(boolean sideAttached) {
            if (mCurrentAnchorSide == sideAttached) return;
            mCurrentAnchorSide = sideAttached;
            LinearLayout.LayoutParams hostLp = (LinearLayout.LayoutParams) mMixerHost.getLayoutParams();
            LinearLayout.LayoutParams chipLp = (LinearLayout.LayoutParams) mMixerChip.getLayoutParams();
            if (sideAttached) {
                // Integrated flush to the LEFT of PixelOS stock right-side VolumeDialog!
                mRoot.setOrientation(LinearLayout.HORIZONTAL);
                mRoot.setGravity(Gravity.CENTER_VERTICAL | Gravity.END);
                hostLp.setMargins(0, 0, dp(mCtx, 8), 0);
                chipLp.setMargins(0, 0, 0, 0);
                mLp.gravity = Gravity.END | Gravity.CENTER_VERTICAL;
                mLp.x = dp(mCtx, 72);
                mLp.y = 0;
            } else {
                // Bottom-center Adaptive Keyboard OSD HUD!
                mRoot.setOrientation(LinearLayout.VERTICAL);
                mRoot.setGravity(Gravity.CENTER_HORIZONTAL);
                hostLp.setMargins(0, 0, 0, dp(mCtx, 10));
                chipLp.setMargins(dp(mCtx, 10), 0, 0, 0);
                mLp.gravity = Gravity.BOTTOM | Gravity.CENTER_HORIZONTAL;
                mLp.x = 0;
                mLp.y = dp(mCtx, 84);
            }
            mMixerHost.setLayoutParams(hostLp);
            mMixerChip.setLayoutParams(chipLp);
            if (mAttached && mWm != null) {
                try {
                    mWm.updateViewLayout(mRoot, mLp);
                } catch (Throwable ignored) {}
            }
        }

        boolean isDragging() {
            return mDragging;
        }

        boolean isShowingMode(int mode) {
            return mShowing && mAttached && !mSysDockOnly && mPill.getMode() == mode;
        }

        void showSlider(int mode, String title, float fraction, boolean muted) {
            mSysDockOnly = false;
            applyWindowAnchorMode(false);
            mDevicePopupCard.setVisibility(View.GONE);
            mPill.setVisibility(View.VISIBLE);
            mPill.refreshPalette();
            mPill.setSliderState(mode, title, fraction, muted, false);
            if (mode == MODE_VOLUME) {
                styleMixerChip();
                updateSecondaryDeviceBar(sLastMixerJson);
                mMixerChip.setVisibility(View.VISIBLE);
                fetchMixerStateAsync(false);
            } else {
                mMixerExpanded = false;
                mMixerHost.setVisibility(View.GONE);
                mSecondaryDevBar.setVisibility(View.GONE);
                mMixerChip.setVisibility(View.GONE);
            }
            showInternal();
        }

        void showCaps(boolean on) {
            mSysDockOnly = false;
            applyWindowAnchorMode(false);
            mMixerExpanded = false;
            mMixerHost.setVisibility(View.GONE);
            mDevicePopupCard.setVisibility(View.GONE);
            mSecondaryDevBar.setVisibility(View.GONE);
            mMixerChip.setVisibility(View.GONE);
            mPill.setVisibility(View.VISIBLE);
            mPill.refreshPalette();
            mPill.setCapsState(on);
            showInternal();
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

        void onStockVolumeDialogDismissed() {
            if (mSysDockOnly && !mMixerExpanded && !mDragging) {
                animateHide();
            }
        }

        void openMixerExpanded() {
            mMixerExpanded = true;
            mSecondaryDevBar.setVisibility(View.GONE);
            mDevicePopupCard.setVisibility(View.GONE);
            mMixerCard.setVisibility(View.VISIBLE);
            mPill.refreshPalette();
            styleMixerChip();
            mMixerHost.setVisibility(View.VISIBLE);
            rebuildMixerCardUi(sLastMixerJson);
            fetchMixerStateAsync(true);
            showInternal();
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
            mDevicePopupCard.setVisibility(View.GONE);
            mMixerHost.setVisibility(View.GONE);
            if (!mSysDockOnly && mPill.getMode() == MODE_VOLUME) {
                updateSecondaryDeviceBar(sLastMixerJson);
            }
            styleMixerChip();
            resetAutoHide(AUTO_HIDE_MS);
        }

        void hideNow() {
            sMain.removeCallbacks(mHideRunnable);
            mRoot.animate().cancel();
            mShowing = false;
            mDragging = false;
            mMixerExpanded = false;
            mSysDockOnly = false;
            mMixerHost.setVisibility(View.GONE);
            mDevicePopupCard.setVisibility(View.GONE);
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
                                // Refresh primary pill title with exact live playback device name!
                                if (!mSysDockOnly && mPill.getMode() == MODE_VOLUME && !mDragging) {
                                    AudioManager am = (AudioManager) mCtx.getSystemService(Context.AUDIO_SERVICE);
                                    if (am != null) {
                                        int cur = am.getStreamVolume(sActiveStream);
                                        int max = Math.max(1, am.getStreamMaxVolume(sActiveStream));
                                        boolean muted = (cur <= 0) || am.isStreamMute(sActiveStream);
                                        float frac = muted ? 0f : Math.max(0f, Math.min(1f, (float) cur / (float) max));
                                        mPill.setSliderState(MODE_VOLUME, streamDisplayTitle(am, sActiveStream), frac, muted, true);
                                    }
                                    if (!mMixerExpanded) {
                                        updateSecondaryDeviceBar(json);
                                    }
                                }
                                styleMixerChip();
                                if ((rebuildCard || mMixerExpanded) && mDevicePopupCard.getVisibility() != View.VISIBLE) {
                                    rebuildMixerCardUi(json);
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

            SeekBar sb = new SeekBar(mCtx);
            sb.setMax(100);
            sb.setProgress(muted[0] ? 0 : vol[0]);
            sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, final int progress, boolean fromUser) {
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
                public void onStartTrackingTouch(SeekBar seekBar) {
                    mDragging = true;
                    sMain.removeCallbacks(mHideRunnable);
                }
                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                    mDragging = false;
                    resetAutoHide(MIXER_AUTO_HIDE_MS);
                }
            });
            box.addView(sb, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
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
                mMixerChip.setPadding(dp(mCtx, 11), dp(mCtx, 16), dp(mCtx, 11), dp(mCtx, 16));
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

        private void rebuildMixerCardUi(final JSONObject json) {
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

            SeekBar sb = new SeekBar(mCtx);
            sb.setMax(max);
            sb.setProgress(cur);
            sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, int progress, boolean fromUser) {
                    if (!fromUser || am == null) return;
                    tvPct.setText("  " + Math.round(progress * 100f / max) + "%");
                    try { am.setStreamVolume(AudioManager.STREAM_MUSIC, progress, 0); } catch (Throwable ignored) {}
                }
                @Override
                public void onStartTrackingTouch(SeekBar seekBar) {
                    mDragging = true;
                    sMain.removeCallbacks(mHideRunnable);
                }
                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                    mDragging = false;
                    resetAutoHide(MIXER_AUTO_HIDE_MS);
                }
            });
            box.addView(sb);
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

            SeekBar sb = new SeekBar(mCtx);
            sb.setMax(100);
            sb.setProgress(muted[0] ? 0 : vol[0]);
            sb.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
                @Override
                public void onProgressChanged(SeekBar seekBar, final int progress, boolean fromUser) {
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
                public void onStartTrackingTouch(SeekBar seekBar) {
                    mDragging = true;
                    sMain.removeCallbacks(mHideRunnable);
                }
                @Override
                public void onStopTrackingTouch(SeekBar seekBar) {
                    mDragging = false;
                    resetAutoHide(MIXER_AUTO_HIDE_MS);
                }
            });

            bot.addView(sb, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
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
        public void onCapsTap() {
            animateHide();
        }

        private void showInternal() {
            sMain.removeCallbacks(mHideRunnable);
            mRoot.animate().cancel();

            if (!mAttached) {
                try {
                    mWm.addView(mRoot, mLp);
                    mAttached = true;
                } catch (Throwable t) {
                    try {
                        mLp.type = 2038;
                        mWm.addView(mRoot, mLp);
                        mAttached = true;
                    } catch (Throwable t2) {
                        Log.e(TAG, "addView failed", t2);
                        return;
                    }
                }
            }

            if (!mShowing) {
                mShowing = true;
                mRoot.setAlpha(0f);
                mRoot.setTranslationX(mCurrentAnchorSide ? dp(mCtx, 16) : 0f);
                mRoot.setTranslationY(mCurrentAnchorSide ? 0f : dp(mCtx, 14));
                mRoot.setScaleX(0.95f);
                mRoot.setScaleY(0.95f);
                mRoot.animate()
                        .alpha(1f)
                        .translationX(0f)
                        .translationY(0f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(180)
                        .setInterpolator(new DecelerateInterpolator(2.0f))
                        .setListener(null)
                        .start();
            } else {
                mRoot.setAlpha(1f);
                mRoot.setTranslationX(0f);
                mRoot.setTranslationY(0f);
                mRoot.setScaleX(1f);
                mRoot.setScaleY(1f);
            }

            if (!mDragging) {
                sMain.postDelayed(mHideRunnable, mMixerExpanded ? MIXER_AUTO_HIDE_MS : AUTO_HIDE_MS);
            }
        }

        private void animateHide() {
            if (!mAttached) return;
            mShowing = false;
            mMixerExpanded = false;
            mRoot.animate().cancel();
            mRoot.animate()
                    .alpha(0f)
                    .translationX(mCurrentAnchorSide ? dp(mCtx, 12) : 0f)
                    .translationY(mCurrentAnchorSide ? 0f : dp(mCtx, 10))
                    .scaleX(0.96f)
                    .scaleY(0.96f)
                    .setDuration(220)
                    .setInterpolator(new DecelerateInterpolator(1.6f))
                    .setListener(new AnimatorListenerAdapter() {
                        @Override
                        public void onAnimationEnd(Animator animation) {
                            if (!mShowing) {
                                mMixerHost.setVisibility(View.GONE);
                                mDevicePopupCard.setVisibility(View.GONE);
                                mMixerCard.setAlpha(1f);
                                detachSafe();
                            }
                        }
                    })
                    .start();
        }

        private void detachSafe() {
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

    private static final class OsdPillView extends View {
        private final float mDensity;
        private final TouchCallback mCallback;

        private int mMode = MODE_VOLUME;
        private String mTitle = "Volume";
        private float mDisplayProgress = 0.5f;
        private boolean mMuted = false;
        private boolean mCapsOn = false;
        private boolean mIsScrubbing = false;
        private boolean mTouchStartedOnIcon = false;
        private ValueAnimator mProgressAnim;

        // Cached layout geometry for touch scrubbing
        private float mIconRightX = 0f;
        private float mTrackLeftX = 0f;
        private float mTrackRightX = 0f;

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
            setLayerType(LAYER_TYPE_SOFTWARE, null);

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

            if (mMode == MODE_CAPS) {
                if (action == MotionEvent.ACTION_UP) {
                    mCallback.onCapsTap();
                }
                return true;
            }

            switch (action) {
                case MotionEvent.ACTION_DOWN:
                    mCallback.onTouchStarted();
                    mTouchStartedOnIcon = (mMode == MODE_VOLUME && x <= mIconRightX + 6f * mDensity);
                    if (!mTouchStartedOnIcon) {
                        mIsScrubbing = true;
                        dispatchScrub(x);
                    }
                    invalidate();
                    return true;

                case MotionEvent.ACTION_MOVE:
                    if (mTouchStartedOnIcon && x > mIconRightX + 12f * mDensity) {
                        mTouchStartedOnIcon = false;
                        mIsScrubbing = true;
                    }
                    if (mIsScrubbing) {
                        dispatchScrub(x);
                    }
                    return true;

                case MotionEvent.ACTION_UP:
                    if (mTouchStartedOnIcon && mMode == MODE_VOLUME) {
                        mCallback.onToggleMute();
                    }
                    mTouchStartedOnIcon = false;
                    mIsScrubbing = false;
                    mCallback.onTouchEnded();
                    invalidate();
                    return true;

                case MotionEvent.ACTION_CANCEL:
                    mTouchStartedOnIcon = false;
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

        void setSliderState(int mode, String title, float progress, boolean muted, boolean immediate) {
            boolean modeChanged = (mMode != mode);
            mMode = mode;
            mTitle = title;
            mMuted = muted;
            float clamped = Math.max(0f, Math.min(1f, progress));

            if (modeChanged || immediate) {
                if (mProgressAnim != null) mProgressAnim.cancel();
                mDisplayProgress = clamped;
                if (modeChanged) requestLayout();
            } else {
                animateProgressTo(clamped);
            }
            invalidate();
        }

        void setCapsState(boolean on) {
            boolean modeChanged = (mMode != MODE_CAPS);
            mMode = MODE_CAPS;
            mTitle = "Caps Lock";
            mCapsOn = on;
            if (modeChanged) requestLayout();
            invalidate();
        }

        private void animateProgressTo(float target) {
            if (mProgressAnim != null) mProgressAnim.cancel();
            if (Math.abs(target - mDisplayProgress) < 0.004f) {
                mDisplayProgress = target;
                invalidate();
                return;
            }
            mProgressAnim = ValueAnimator.ofFloat(mDisplayProgress, target);
            mProgressAnim.setDuration(105);
            mProgressAnim.setInterpolator(new DecelerateInterpolator(1.8f));
            mProgressAnim.addUpdateListener(new ValueAnimator.AnimatorUpdateListener() {
                @Override
                public void onAnimationUpdate(ValueAnimator anim) {
                    mDisplayProgress = (Float) anim.getAnimatedValue();
                    invalidate();
                }
            });
            mProgressAnim.start();
        }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int wDp = (mMode == MODE_CAPS) ? 222 : 324;
            int hDp = (mMode == MODE_CAPS) ? 58 : 70;
            setMeasuredDimension(Math.round(wDp * mDensity), Math.round(hDp * mDensity));
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float radius = h / 2f;

            // 1. Frosted pill surface + subtle top glass sheen + ambient elevation shadow
            int topSheen = blendColors(mColorSurface, mColorAccentEnd, 0.06f);
            LinearGradient surfaceGrad = new LinearGradient(
                    0f, 0f, 0f, h, topSheen, mColorSurface, Shader.TileMode.CLAMP);
            mSurfacePaint.setShader(surfaceGrad);
            mSurfacePaint.setShadowLayer(14f * mDensity, 0f, 5f * mDensity, mColorShadow);
            mRect.set(0f, 0f, w, h);
            canvas.drawRoundRect(mRect, radius, radius, mSurfacePaint);
            mSurfacePaint.setShader(null);

            // Luminous hairline border
            mBorderPaint.setColor(mIsScrubbing ? mColorAccentEnd : mColorBorder);
            float inset = 0.75f * mDensity;
            mRect.set(inset, inset, w - inset, h - inset);
            canvas.drawRoundRect(mRect, radius - inset, radius - inset, mBorderPaint);

            // 2. Left tonal icon circle
            float circleR = ((mMode == MODE_CAPS) ? 19f : 21.5f) * mDensity;
            float cx = 13.5f * mDensity + circleR;
            float cy = h / 2f;
            mIconRightX = cx + circleR;

            boolean inactive = (mMode == MODE_VOLUME && mMuted) || (mMode == MODE_CAPS && !mCapsOn);
            mIconBgPaint.setColor(inactive ? mColorIconBgMuted : mColorIconBg);
            canvas.drawCircle(cx, cy, circleR, mIconBgPaint);

            int iconColor = inactive ? mColorIconFgMuted : mColorIconFg;
            if (mMode == MODE_VOLUME) {
                drawVolumeIcon(canvas, cx, cy, 10.5f * mDensity, iconColor, mDisplayProgress, mMuted);
            } else if (mMode == MODE_BRIGHTNESS) {
                drawSunIcon(canvas, cx, cy, 10.5f * mDensity, iconColor, mDisplayProgress);
            } else {
                drawCapsIcon(canvas, cx, cy, 10f * mDensity, iconColor, mCapsOn);
            }

            if (mMode == MODE_CAPS) {
                drawCapsContent(canvas, mIconRightX + 13f * mDensity, w - 16f * mDensity, cy);
            } else {
                mTrackLeftX = mIconRightX + 14f * mDensity;
                mTrackRightX = w - 25f * mDensity;
                drawSliderContent(canvas, mTrackLeftX, mTrackRightX, h);
            }
        }

        private void drawSliderContent(Canvas canvas, float left, float right, float h) {
            mTitlePaint.setColor(mColorTitle);
            mTitlePaint.setTextAlign(Paint.Align.LEFT);
            float topBaseline = 27.5f * mDensity;
            canvas.drawText(mTitle, left, topBaseline, mTitlePaint);

            String valStr = (mMode == MODE_VOLUME && mMuted)
                    ? "Muted"
                    : (Math.round(mDisplayProgress * 100f) + "%");
            mValuePaint.setColor(mMuted ? mColorIconFgMuted : mColorValue);
            mValuePaint.setTextAlign(Paint.Align.RIGHT);
            canvas.drawText(valStr, right, topBaseline, mValuePaint);

            // Thick expressive progress track (expands slightly during touch scrubbing!)
            float trackH = (mIsScrubbing ? 11f : 9.5f) * mDensity;
            float trackCy = h - 19.2f * mDensity;
            float trackTop = trackCy - trackH / 2f;
            float trackBottom = trackCy + trackH / 2f;
            float trackR = trackH / 2f;

            mTrackBgPaint.setColor(mColorTrackBg);
            mRect.set(left, trackTop, right, trackBottom);
            canvas.drawRoundRect(mRect, trackR, trackR, mTrackBgPaint);

            float fillFrac = mMuted ? 0f : mDisplayProgress;
            if (fillFrac > 0.005f) {
                float trackW = right - left;
                float fillW = Math.max(trackH, trackW * fillFrac);
                float fillRight = Math.min(right, left + fillW);

                LinearGradient grad = new LinearGradient(
                        left, trackTop, fillRight, trackTop,
                        mColorAccentStart, mColorAccentEnd, Shader.TileMode.CLAMP);
                mTrackFillPaint.setShader(grad);
                mRect.set(left, trackTop, fillRight, trackBottom);
                canvas.drawRoundRect(mRect, trackR, trackR, mTrackFillPaint);
                mTrackFillPaint.setShader(null);

                // Tactile pill thumb dot while scrubbing
                if (mIsScrubbing) {
                    mThumbPaint.setColor(mColorValue);
                    canvas.drawCircle(fillRight - trackR, trackCy, trackR * 0.72f, mThumbPaint);
                }
            }
        }

        private void drawCapsContent(Canvas canvas, float left, float right, float cy) {
            mTitlePaint.setColor(mColorValue);
            mTitlePaint.setTextSize(sp(getContext(), 14.5f));
            mTitlePaint.setTextAlign(Paint.Align.LEFT);
            Paint.FontMetrics fm = mTitlePaint.getFontMetrics();
            float textY = cy - (fm.ascent + fm.descent) / 2f;
            canvas.drawText("Caps Lock", left, textY, mTitlePaint);
            mTitlePaint.setTextSize(sp(getContext(), 12.5f));

            float chipW = 46f * mDensity;
            float chipH = 26f * mDensity;
            float chipLeft = right - chipW;
            float chipTop = cy - chipH / 2f;
            mChipBgPaint.setColor(mCapsOn ? mColorChipOnBg : mColorChipOffBg);
            mRect.set(chipLeft, chipTop, right, chipTop + chipH);
            canvas.drawRoundRect(mRect, chipH / 2f, chipH / 2f, mChipBgPaint);

            mChipTextPaint.setColor(mCapsOn ? mColorChipOnFg : mColorChipOffFg);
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
                int waves = level > 0.66f ? 3 : (level > 0.33f ? 2 : 1);
                for (int i = 1; i <= waves; i++) {
                    float wr = r * (0.28f + i * 0.26f);
                    mRect.set(sx + r * 0.12f - wr, cy - wr, sx + r * 0.12f + wr, cy + wr);
                    c.drawArc(mRect, -42f, 84f, false, mIconPaint);
                }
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
    // LIVE STATUS BAR SAMPLE RATE + CODEC + BIT-PERFECT ON/OFF PILL CONTROLLER
    // =========================================================================

    private static final class StatusBarAudioChipController {
        private static final long POLL_INTERVAL_MS = 2000L;

        private final Context mCtx;
        private final WindowManager mWm;
        private final PowerManager mPm;
        private final KeyguardManager mKm;
        private final LinearLayout mChip;
        private final View mDot;
        private final TextView mTvMain;
        private final TextView mTvSep;
        private final TextView mTvBp;
        private final WindowManager.LayoutParams mLp;

        private boolean mAttached = false;
        private boolean mStarted = false;
        private String mLastSignature = "";

        private final Runnable mPollTick = new Runnable() {
            @Override
            public void run() {
                if (!mStarted) return;
                pollOnceNow();
                sMain.postDelayed(this, POLL_INTERVAL_MS);
            }
        };

        StatusBarAudioChipController(Context ctx) {
            mCtx = ctx;
            mWm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
            mPm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            mKm = (KeyguardManager) ctx.getSystemService(Context.KEYGUARD_SERVICE);

            mChip = new LinearLayout(ctx);
            mChip.setOrientation(LinearLayout.HORIZONTAL);
            mChip.setGravity(Gravity.CENTER_VERTICAL);
            mChip.setPadding(dp(ctx, 8), dp(ctx, 2), dp(ctx, 8), dp(ctx, 2));

            mDot = new View(ctx);
            int dotSz = dp(ctx, 5.5f);
            LinearLayout.LayoutParams dotLp = new LinearLayout.LayoutParams(dotSz, dotSz);
            dotLp.setMargins(0, 0, dp(ctx, 5), 0);
            mChip.addView(mDot, dotLp);

            mTvMain = new TextView(ctx);
            mTvMain.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            mTvMain.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            mTvMain.setTextColor(Color.WHITE);
            mTvMain.setSingleLine(true);
            mTvMain.setIncludeFontPadding(false);
            mChip.addView(mTvMain);

            mTvSep = new TextView(ctx);
            mTvSep.setText(" · ");
            mTvSep.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            mTvSep.setTextColor(0x99FFFFFF);
            mTvSep.setSingleLine(true);
            mTvSep.setIncludeFontPadding(false);
            mChip.addView(mTvSep);

            mTvBp = new TextView(ctx);
            mTvBp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 9.5f);
            mTvBp.setTypeface(Typeface.create("sans-serif-medium", Typeface.BOLD));
            mTvBp.setSingleLine(true);
            mTvBp.setIncludeFontPadding(false);
            mChip.addView(mTvBp);

            int flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                    | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                    | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                    | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                    | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED;

            int pillH = dp(ctx, 19);
            int sbH = resolveStatusBarHeight(ctx);
            mLp = new WindowManager.LayoutParams(
                    WindowManager.LayoutParams.WRAP_CONTENT,
                    pillH,
                    2020 /* TYPE_VOLUME_OVERLAY */,
                    flags,
                    PixelFormat.TRANSLUCENT);
            mLp.gravity = Gravity.TOP | Gravity.END;
            mLp.x = dp(ctx, 198);
            mLp.y = Math.max(dp(ctx, 2), (sbH - pillH) / 2);
            mLp.setTitle("MuyuStatusBarAudioChip");
            try {
                // LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS (3) so pill sits cleanly inside top bar
                Field f = WindowManager.LayoutParams.class.getField("layoutInDisplayCutoutMode");
                f.setInt(mLp, 3);
            } catch (Throwable ignored) {}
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
                detachChip();
                return;
            }
            sMixerIo.execute(new Runnable() {
                @Override
                public void run() {
                    final JSONObject json = routerHttpRequest("GET", "/mixer", null);
                    if (json != null && json.optBoolean("ok", false)) {
                        sLastMixerJson = json;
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
            if (json == null || !json.optBoolean("ok", false)) {
                detachChip();
                return;
            }
            JSONObject tel = json.optJSONObject("telemetry");
            if (tel == null) {
                detachChip();
                return;
            }
            boolean showPref = tel.optBoolean("statusBarRateNotif", true);
            boolean isPlaying = tel.optBoolean("isPlaying", false);
            boolean locked = (mKm != null) && mKm.isKeyguardLocked();
            boolean interactive = (mPm == null) || mPm.isInteractive();
            if (!showPref || !isPlaying || locked || !interactive) {
                detachChip();
                return;
            }

            int sr = tel.optInt("sampleRateHz", 48000);
            int bits = tel.optInt("bitDepth", 24);
            String codec = tel.optString("codecName", "PCM");
            if (codec == null || codec.isEmpty() || "PCM".equalsIgnoreCase(codec)) {
                codec = "PCM " + bits + "b";
            } else if (codec.length() > 16) {
                codec = codec.substring(0, 15) + "…";
            }
            boolean bpAct = tel.optBoolean("bitPerfectActive", false);
            String bpStat = tel.optString("bitPerfectStatus", bpAct ? "ON" : "OFF");
            String srShort = (sr % 1000 == 0)
                    ? (sr / 1000) + "kHz"
                    : String.format(java.util.Locale.US, "%.1fkHz", sr / 1000.0);

            String mainText = srShort + " · " + codec;
            String bpText = "BP " + bpStat;
            int sbH = resolveStatusBarHeight(mCtx);
            int accent200 = sysColor(mCtx.getResources(), "system_accent1_200", 0xFFA8C7FA);
            String sig = mainText + "|" + bpText + "|" + bpAct + "|" + sbH + "|" + accent200;

            if (!sig.equals(mLastSignature)) {
                mLastSignature = sig;
                mTvMain.setText(mainText);
                mTvBp.setText(bpText);

                int dotColor = bpAct ? 0xFF34D399 : accent200;
                int borderColor = bpAct ? 0xCC34D399 : withAlpha(accent200, 125);
                mTvBp.setTextColor(bpAct ? 0xFF34D399 : 0xFFB8C2CE);

                GradientDrawable dotBg = new GradientDrawable();
                dotBg.setShape(GradientDrawable.OVAL);
                dotBg.setColor(dotColor);
                mDot.setBackground(dotBg);

                GradientDrawable pillBg = new GradientDrawable();
                pillBg.setColor(0xCC121418);
                pillBg.setCornerRadius(dp(mCtx, 10));
                pillBg.setStroke(dp(mCtx, 0.9f), borderColor);
                mChip.setBackground(pillBg);

                int pillH = dp(mCtx, 19);
                mLp.height = pillH;
                mLp.y = Math.max(dp(mCtx, 2), (sbH - pillH) / 2);

                if (mAttached && mWm != null) {
                    try {
                        mWm.updateViewLayout(mChip, mLp);
                    } catch (Throwable ignored) {}
                }
            }

            if (!mAttached && mWm != null) {
                try {
                    mWm.addView(mChip, mLp);
                    mAttached = true;
                } catch (Throwable t) {
                    Log.w(TAG, "Failed attaching status bar audio chip", t);
                }
            }
        }

        private void detachChip() {
            if (!mAttached || mWm == null) return;
            try {
                mWm.removeViewImmediate(mChip);
            } catch (Throwable ignored) {}
            mAttached = false;
            mLastSignature = "";
        }

        private static int resolveStatusBarHeight(Context ctx) {
            try {
                Resources res = ctx.getResources();
                int id = res.getIdentifier("status_bar_height", "dimen", "android");
                if (id > 0) {
                    int h = res.getDimensionPixelSize(id);
                    if (h > 0) return h;
                }
            } catch (Throwable ignored) {}
            return dp(ctx, 30);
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
