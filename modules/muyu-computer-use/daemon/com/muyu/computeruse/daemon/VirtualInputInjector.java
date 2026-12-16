package com.muyu.computeruse.daemon;

import android.hardware.input.InputManager;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyCharacterMap;
import android.view.KeyEvent;
import android.view.MotionEvent;

import java.lang.reflect.Method;

/**
 * Strictly isolated input injection targeting ONLY the Computer Use virtual displayId (> 0).
 * - Uses full PointerProperties (TOOL_TYPE_FINGER) + PointerCoords so apps & FreeRDP/Qt respond cleanly.
 * - Uses INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT (2) to avoid races with Display 0 input.
 * - Blocks global-intercepting keys (HOME/APP_SWITCH/POWER) from leaking to Display 0's launcher.
 */
public final class VirtualInputInjector {
    private static final int INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT = 2;

    private final Object mInputManager;
    private final Method mInjectMethod;
    private final Method mSetDisplayIdMethod;

    public VirtualInputInjector() throws Exception {
        Object im;
        Method inj;
        try {
            Class<?> imgCls = Class.forName("android.hardware.input.InputManagerGlobal");
            im = imgCls.getMethod("getInstance").invoke(null);
            inj = imgCls.getMethod("injectInputEvent", InputEvent.class, int.class);
        } catch (Throwable ignored) {
            im = InputManager.class.getMethod("getInstance").invoke(null);
            inj = InputManager.class.getMethod("injectInputEvent", InputEvent.class, int.class);
        }
        mInputManager = im;
        mInjectMethod = inj;
        mSetDisplayIdMethod = InputEvent.class.getMethod("setDisplayId", int.class);
    }

    private void stampAndInject(InputEvent ev, int displayId) throws Exception {
        if (displayId <= 0) {
            throw new IllegalArgumentException("Refusing to inject into non-virtual displayId=" + displayId);
        }
        mSetDisplayIdMethod.invoke(ev, displayId);
        mInjectMethod.invoke(mInputManager, ev, INJECT_INPUT_EVENT_MODE_WAIT_FOR_RESULT);
    }

    private MotionEvent buildTouch(long downTime, long eventTime, int action, float x, float y) {
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[1];
        props[0] = new MotionEvent.PointerProperties();
        props[0].id = 0;
        props[0].toolType = MotionEvent.TOOL_TYPE_FINGER;

        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[1];
        coords[0] = new MotionEvent.PointerCoords();
        coords[0].x = x;
        coords[0].y = y;
        coords[0].pressure = (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) ? 0.0f : 1.0f;
        coords[0].size = 1.0f;

        return MotionEvent.obtain(
                downTime, eventTime, action,
                1, props, coords,
                0, 0, 1.0f, 1.0f,
                0, 0,
                InputDevice.SOURCE_TOUCHSCREEN, 0);
    }

    public void tap(int displayId, float x, float y) throws Exception {
        long downTime = SystemClock.uptimeMillis();
        MotionEvent down = buildTouch(downTime, downTime, MotionEvent.ACTION_DOWN, x, y);
        stampAndInject(down, displayId);
        down.recycle();

        SystemClock.sleep(36);

        long upTime = SystemClock.uptimeMillis();
        MotionEvent up = buildTouch(downTime, upTime, MotionEvent.ACTION_UP, x, y);
        stampAndInject(up, displayId);
        up.recycle();
    }

    public void swipe(int displayId, float x1, float y1, float x2, float y2, int durationMs) throws Exception {
        int dur = Math.max(60, Math.min(durationMs, 5000));
        int steps = Math.max(6, Math.min(dur / 14, 60));
        long downTime = SystemClock.uptimeMillis();

        MotionEvent down = buildTouch(downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1);
        stampAndInject(down, displayId);
        down.recycle();

        long stepSleep = Math.max(6, dur / steps);
        for (int i = 1; i < steps; i++) {
            SystemClock.sleep(stepSleep);
            float t = (float) i / (float) steps;
            float cx = x1 + (x2 - x1) * t;
            float cy = y1 + (y2 - y1) * t;
            long now = SystemClock.uptimeMillis();
            MotionEvent move = buildTouch(downTime, now, MotionEvent.ACTION_MOVE, cx, cy);
            stampAndInject(move, displayId);
            move.recycle();
        }

        SystemClock.sleep(stepSleep);
        long upTime = SystemClock.uptimeMillis();
        MotionEvent up = buildTouch(downTime, upTime, MotionEvent.ACTION_UP, x2, y2);
        stampAndInject(up, displayId);
        up.recycle();
    }

    public boolean isGlobalLeakKey(int keyCode) {
        return keyCode == KeyEvent.KEYCODE_HOME
                || keyCode == KeyEvent.KEYCODE_APP_SWITCH
                || keyCode == KeyEvent.KEYCODE_POWER
                || keyCode == KeyEvent.KEYCODE_SLEEP
                || keyCode == KeyEvent.KEYCODE_WAKEUP
                || keyCode == KeyEvent.KEYCODE_ASSIST
                || keyCode == KeyEvent.KEYCODE_VOICE_ASSIST;
    }

    public void key(int displayId, int keyCode) throws Exception {
        if (isGlobalLeakKey(keyCode)) {
            throw new IllegalArgumentException(
                    "Blocked global keyCode=" + keyCode + " to prevent leaking to Display 0 launcher");
        }
        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD);
        stampAndInject(down, displayId);
        SystemClock.sleep(20);
        long upTime = SystemClock.uptimeMillis();
        KeyEvent up = new KeyEvent(now, upTime, KeyEvent.ACTION_UP, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, KeyEvent.FLAG_FROM_SYSTEM, InputDevice.SOURCE_KEYBOARD);
        stampAndInject(up, displayId);
    }

    @SuppressWarnings("deprecation")
    public void text(int displayId, String text) throws Exception {
        if (text == null || text.isEmpty()) return;
        KeyCharacterMap kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
        int i = 0;
        while (i < text.length()) {
            int cp = text.codePointAt(i);
            int charCount = Character.charCount(cp);
            if (cp == '\n' || cp == '\r') {
                if (cp == '\r' && i + 1 < text.length() && text.charAt(i + 1) == '\n') i++;
                key(displayId, KeyEvent.KEYCODE_ENTER);
                i += charCount;
                continue;
            }
            if (cp == '\t') {
                key(displayId, KeyEvent.KEYCODE_TAB);
                i += charCount;
                continue;
            }
            char[] slice = Character.toChars(cp);
            KeyEvent[] events = (slice.length == 1) ? kcm.getEvents(slice) : null;
            if (events != null) {
                for (KeyEvent ev : events) {
                    if (isGlobalLeakKey(ev.getKeyCode())) continue;
                    long now = SystemClock.uptimeMillis();
                    KeyEvent stamped = new KeyEvent(
                            now, now, ev.getAction(), ev.getKeyCode(),
                            ev.getRepeatCount(), ev.getMetaState(),
                            KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                            InputDevice.SOURCE_KEYBOARD);
                    stampAndInject(stamped, displayId);
                    SystemClock.sleep(6);
                }
            } else {
                long now = SystemClock.uptimeMillis();
                KeyEvent multi = new KeyEvent(now, new String(slice), KeyCharacterMap.VIRTUAL_KEYBOARD, 0);
                stampAndInject(multi, displayId);
                SystemClock.sleep(8);
            }
            i += charCount;
        }
    }
}
