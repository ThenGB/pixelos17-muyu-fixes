package com.muyu.kbdosd;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.Application;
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
import android.hardware.display.DisplayManager;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;
import android.util.Log;
import android.util.TypedValue;
import android.view.Display;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.view.animation.DecelerateInterpolator;
import android.widget.FrameLayout;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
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
    private static final long AUTO_HIDE_MS = 1850L;

    private static final AtomicBoolean sInstalled = new AtomicBoolean(false);
    private static final Handler sMain = new Handler(Looper.getMainLooper());

    private static volatile Application sApp;
    private static volatile long sLastKbdVolumeMs = 0L;
    private static volatile long sLastKbdBrightnessMs = 0L;
    private static volatile long sLastVolumeBroadcastMs = 0L;
    private static volatile int sActiveStream = AudioManager.STREAM_MUSIC;
    private static volatile boolean sVolumeHookReady = false;
    private static volatile int sVolumeHookAttempts = 0;

    private static OsdWindowController sHud;

    public static void install(final Application app) {
        if (app == null) return;
        if (!sInstalled.compareAndSet(false, true)) return;
        sApp = app;

        sMain.post(new Runnable() {
            @Override
            public void run() {
                try {
                    sHud = new OsdWindowController(app);
                    installBrightnessDialogSuppressor(app);
                    installVolumeChangeReceiver(app);
                    installPreviewReceiver(app);
                    scheduleVolumeCallbackHook();
                    Log.i(TAG, "Adaptive Keyboard OSD v1.1.0 installed in " + app.getPackageName());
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
        if (isBluetoothAudioActive(am)) return "Bluetooth Audio";
        return "Volume";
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
                } else if ("bri".equals(mode)) {
                    sHud.showSlider(MODE_BRIGHTNESS, title != null ? title : "Brightness",
                            Math.max(0f, Math.min(1f, val / 100f)), false);
                } else if ("caps".equals(mode)) {
                    sHud.showCaps(state);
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
        private final FrameLayout mRoot;
        private final OsdPillView mPill;
        private final WindowManager.LayoutParams mLp;
        private boolean mAttached = false;
        private boolean mShowing = false;
        private boolean mDragging = false;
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
            mRoot = new FrameLayout(ctx);
            int pad = dp(ctx, 18);
            mRoot.setPadding(pad, pad, pad, pad);
            mRoot.setClipChildren(false);
            mRoot.setClipToPadding(false);

            mPill = new OsdPillView(ctx, this);
            FrameLayout.LayoutParams childLp = new FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    FrameLayout.LayoutParams.WRAP_CONTENT,
                    Gravity.CENTER);
            mRoot.addView(mPill, childLp);

            // Interactive on the pill itself; touches outside pass straight through, never steals focus!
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

        boolean isDragging() {
            return mDragging;
        }

        boolean isShowingMode(int mode) {
            return mShowing && mAttached && mPill.getMode() == mode;
        }

        void showSlider(int mode, String title, float fraction, boolean muted) {
            mPill.refreshPalette();
            mPill.setSliderState(mode, title, fraction, muted, false);
            showInternal();
        }

        void showCaps(boolean on) {
            mPill.refreshPalette();
            mPill.setCapsState(on);
            showInternal();
        }

        void hideNow() {
            sMain.removeCallbacks(mHideRunnable);
            mPill.animate().cancel();
            mShowing = false;
            mDragging = false;
            detachSafe();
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
            sMain.removeCallbacks(mHideRunnable);
            sMain.postDelayed(mHideRunnable, AUTO_HIDE_MS);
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
            mPill.animate().cancel();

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
                mPill.setAlpha(0f);
                mPill.setTranslationY(dp(mCtx, 14));
                mPill.setScaleX(0.94f);
                mPill.setScaleY(0.94f);
                mPill.animate()
                        .alpha(1f)
                        .translationY(0f)
                        .scaleX(1f)
                        .scaleY(1f)
                        .setDuration(180)
                        .setInterpolator(new DecelerateInterpolator(2.0f))
                        .setListener(null)
                        .start();
            } else {
                mPill.setAlpha(1f);
                mPill.setTranslationY(0f);
                mPill.setScaleX(1f);
                mPill.setScaleY(1f);
            }

            if (!mDragging) {
                sMain.postDelayed(mHideRunnable, AUTO_HIDE_MS);
            }
        }

        private void animateHide() {
            if (!mAttached) return;
            mShowing = false;
            mPill.animate().cancel();
            mPill.animate()
                    .alpha(0f)
                    .translationY(dp(mCtx, 10))
                    .scaleX(0.96f)
                    .scaleY(0.96f)
                    .setDuration(220)
                    .setInterpolator(new DecelerateInterpolator(1.6f))
                    .setListener(new AnimatorListenerAdapter() {
                        @Override
                        public void onAnimationEnd(Animator animation) {
                            if (!mShowing) detachSafe();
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
