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
 * Isolated input injection targeting ONLY the Computer Use virtual displayId.
 * Never moves the main display cursor, never steals focus or touch on Display 0.
 */
public final class VirtualInputInjector {
    private static final int INJECT_INPUT_EVENT_MODE_ASYNC = 0;

    private final Object mInputManager;
    private final Method mInjectMethod;
    private final Method mSetDisplayIdMethod;

    public VirtualInputInjector() throws Exception {
        Object im = null;
        Method inj = null;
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
        mSetDisplayIdMethod.invoke(ev, displayId);
        mInjectMethod.invoke(mInputManager, ev, INJECT_INPUT_EVENT_MODE_ASYNC);
    }

    public void tap(int displayId, float x, float y) throws Exception {
        long downTime = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(
                downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0);
        down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        stampAndInject(down, displayId);
        down.recycle();

        SystemClock.sleep(35);

        long upTime = SystemClock.uptimeMillis();
        MotionEvent up = MotionEvent.obtain(
                downTime, upTime, MotionEvent.ACTION_UP, x, y, 0);
        up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        stampAndInject(up, displayId);
        up.recycle();
    }

    public void swipe(int displayId, float x1, float y1, float x2, float y2, int durationMs) throws Exception {
        int dur = Math.max(60, Math.min(durationMs, 5000));
        int steps = Math.max(6, Math.min(dur / 12, 80));
        long downTime = SystemClock.uptimeMillis();

        MotionEvent down = MotionEvent.obtain(
                downTime, downTime, MotionEvent.ACTION_DOWN, x1, y1, 0);
        down.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        stampAndInject(down, displayId);
        down.recycle();

        long stepSleep = Math.max(4, dur / steps);
        for (int i = 1; i < steps; i++) {
            SystemClock.sleep(stepSleep);
            float t = (float) i / (float) steps;
            float cx = x1 + (x2 - x1) * t;
            float cy = y1 + (y2 - y1) * t;
            long now = SystemClock.uptimeMillis();
            MotionEvent move = MotionEvent.obtain(
                    downTime, now, MotionEvent.ACTION_MOVE, cx, cy, 0);
            move.setSource(InputDevice.SOURCE_TOUCHSCREEN);
            stampAndInject(move, displayId);
            move.recycle();
        }

        SystemClock.sleep(stepSleep);
        long upTime = SystemClock.uptimeMillis();
        MotionEvent up = MotionEvent.obtain(
                downTime, upTime, MotionEvent.ACTION_UP, x2, y2, 0);
        up.setSource(InputDevice.SOURCE_TOUCHSCREEN);
        stampAndInject(up, displayId);
        up.recycle();
    }

    public void key(int displayId, int keyCode) throws Exception {
        long now = SystemClock.uptimeMillis();
        KeyEvent down = new KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        stampAndInject(down, displayId);
        SystemClock.sleep(20);
        long upTime = SystemClock.uptimeMillis();
        KeyEvent up = new KeyEvent(now, upTime, KeyEvent.ACTION_UP, keyCode, 0, 0,
                KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0, InputDevice.SOURCE_KEYBOARD);
        stampAndInject(up, displayId);
    }

    public void text(int displayId, String text) throws Exception {
        if (text == null || text.isEmpty()) return;
        KeyCharacterMap kcm = KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD);
        KeyEvent[] events = kcm.getEvents(text.toCharArray());
        if (events != null) {
            for (KeyEvent ev : events) {
                long now = SystemClock.uptimeMillis();
                KeyEvent stamped = new KeyEvent(
                        now, now, ev.getAction(), ev.getKeyCode(),
                        ev.getRepeatCount(), ev.getMetaState(),
                        KeyCharacterMap.VIRTUAL_KEYBOARD, 0, 0,
                        InputDevice.SOURCE_KEYBOARD);
                stampAndInject(stamped, displayId);
                SystemClock.sleep(8);
            }
        }
    }
}
