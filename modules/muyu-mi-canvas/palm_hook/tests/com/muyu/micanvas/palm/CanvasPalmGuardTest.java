package com.muyu.micanvas.palm;

import android.os.Looper;
import android.os.SystemClock;
import android.view.InputDevice;
import android.view.MotionEvent;
import android.view.Window;

import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

public final class CanvasPalmGuardTest {
    private final List<String> forwarded = new ArrayList<>();
    private final CanvasPalmGuard.PalmWindowCallback guard;
    private int undos;
    private float displacement;
    private float spacing = 85;
    private final long now = SystemClock.uptimeMillis();

    private CanvasPalmGuardTest() {
        Window.Callback target = (Window.Callback) Proxy.newProxyInstance(
                CanvasPalmGuardTest.class.getClassLoader(), new Class<?>[]{Window.Callback.class},
                (proxy, method, args) -> {
                    if (method.getName().equals("dispatchTouchEvent")) {
                        MotionEvent event = (MotionEvent) args[0];
                        forwarded.add(event.getActionMasked() + ":" + event.getPointerCount()
                                + ":" + event.getToolType(0));
                    }
                    return method.getReturnType() == boolean.class ? Boolean.TRUE : null;
                });
        guard = new CanvasPalmGuard.PalmWindowCallback(target, () -> null, () -> {
            undos++;
            return true;
        }, 18f);
    }

    private void send(long down, long offset, int action, int flags, float major, int... tools) {
        MotionEvent.PointerProperties[] props = new MotionEvent.PointerProperties[tools.length];
        MotionEvent.PointerCoords[] coords = new MotionEvent.PointerCoords[tools.length];
        for (int i = 0; i < tools.length; i++) {
            props[i] = new MotionEvent.PointerProperties();
            props[i].id = i;
            props[i].toolType = tools[i];
            coords[i] = new MotionEvent.PointerCoords();
            coords[i].x = 85 + i * spacing;
            coords[i].y = 500 + displacement;
            coords[i].touchMajor = major;
            coords[i].touchMinor = major / 2;
        }
        MotionEvent event = MotionEvent.obtain(now + down, now + offset, action,
                tools.length, props, coords, 0, 0, 1, 1, 3, 0,
                InputDevice.SOURCE_TOUCHSCREEN, flags);
        try {
            if (action == MotionEvent.ACTION_HOVER_ENTER || action == MotionEvent.ACTION_HOVER_EXIT) {
                guard.dispatchGenericMotionEvent(event);
            } else {
                guard.dispatchTouchEvent(event);
            }
        } finally {
            event.recycle();
        }
    }

    private void expect(String... expected) {
        if (!forwarded.equals(Arrays.asList(expected))) {
            throw new AssertionError("Expected " + Arrays.toString(expected) + ", got " + forwarded);
        }
        forwarded.clear();
    }

    private void run() {
        int finger = MotionEvent.TOOL_TYPE_FINGER;
        int pen = MotionEvent.TOOL_TYPE_STYLUS;
        int secondDown = MotionEvent.ACTION_POINTER_DOWN | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);
        int secondUp = MotionEvent.ACTION_POINTER_UP | (1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT);

        send(0, 0, MotionEvent.ACTION_DOWN, 0, 70, finger);
        displacement = 90;
        send(0, 90, MotionEvent.ACTION_MOVE, 0, 70, finger);
        send(0, 190, MotionEvent.ACTION_UP, 0, 70, finger);
        expect("0:1:1", "2:1:1", "1:1:1");
        displacement = 0;

        send(0, 0, MotionEvent.ACTION_HOVER_ENTER, 0, 0, pen);
        send(0, 10, MotionEvent.ACTION_DOWN, 0, 70, finger);
        send(0, 80, MotionEvent.ACTION_MOVE, 0, 70, finger);
        send(0, 180, MotionEvent.ACTION_UP, 0, 70, finger);
        expect();

        send(200, 200, MotionEvent.ACTION_DOWN, 0, 0, pen);
        send(200, 230, MotionEvent.ACTION_UP, 0, 0, pen);
        expect("0:1:2", "1:1:2");
        send(250, 250, MotionEvent.ACTION_DOWN, 0, 75, finger);
        send(250, 295, MotionEvent.ACTION_MOVE, 0, 75, finger);
        send(250, 410, secondDown, 0, 75, finger, finger);
        send(250, 425, secondUp, 0, 75, finger, finger);
        send(250, 430, MotionEvent.ACTION_UP, 0, 75, finger);
        expect();
        if (undos != 1) throw new AssertionError("Two-finger tap must call undo exactly once");

        send(500, 500, MotionEvent.ACTION_DOWN, 0, 90, finger);
        send(500, 520, secondDown, 0, 90, finger, pen);
        send(500, 535, secondUp, 0, 90, finger, pen);
        send(500, 540, MotionEvent.ACTION_UP, 0, 90, finger);
        expect("0:1:2", "1:1:2");

        send(600, 600, MotionEvent.ACTION_DOWN, 0, 65, finger);
        send(600, 615, secondDown, 0, 65, finger, finger);
        send(600, 630, secondUp, 0x20, 65, finger, finger);
        send(600, 645, MotionEvent.ACTION_UP, 0, 65, finger);
        expect();
        if (undos != 1) throw new AssertionError("A cancelled pointer must not call undo");

        send(700, 700, MotionEvent.ACTION_DOWN, 0, 280, finger);
        send(700, 725, secondDown, 0, 80, finger, finger);
        send(700, 740, secondUp, 0, 80, finger, finger);
        send(700, 752, MotionEvent.ACTION_UP, 0, 80, finger);
        expect();

        send(780, 780, MotionEvent.ACTION_DOWN, 0, 65, finger);
        send(780, 800, secondDown, 0, 65, finger, finger);
        displacement = 60;
        send(780, 835, MotionEvent.ACTION_MOVE, 0, 65, finger, finger);
        send(780, 850, secondUp, 0, 65, finger, finger);
        send(780, 870, MotionEvent.ACTION_UP, 0, 65, finger);
        expect("0:1:1", "5:2:1", "2:2:1", "6:2:1", "1:1:1");
        if (undos != 1) throw new AssertionError("Two-finger navigation must not call undo");
    }

    private void quickPan() {
        int finger = MotionEvent.TOOL_TYPE_FINGER;
        send(0, 0, MotionEvent.ACTION_DOWN, 0, 70, finger);
        displacement = 90;
        send(0, 32, MotionEvent.ACTION_MOVE, 0, 70, finger);
        send(0, 48, MotionEvent.ACTION_UP, 0, 70, finger);
        expect("0:1:1", "2:1:1", "1:1:1");
    }

    private void panAfterPen() {
        int pen = MotionEvent.TOOL_TYPE_STYLUS;
        int finger = MotionEvent.TOOL_TYPE_FINGER;
        send(0, 0, MotionEvent.ACTION_HOVER_ENTER, 0, 0, pen);
        send(10, 10, MotionEvent.ACTION_DOWN, 0, 0, pen);
        send(10, 40, MotionEvent.ACTION_UP, 0, 0, pen);
        expect("0:1:2", "1:1:2");

        // Some drivers consume the hover sequence when it becomes a stroke.
        send(275, 275, MotionEvent.ACTION_DOWN, 0, 70, finger);
        displacement = 90;
        send(275, 325, MotionEvent.ACTION_MOVE, 0, 70, finger);
        send(275, 365, MotionEvent.ACTION_UP, 0, 70, finger);
        expect("0:1:1", "2:1:1", "1:1:1");
    }

    private void closeFingerTap() {
        int finger = MotionEvent.TOOL_TYPE_FINGER;
        spacing = 31;
        int second = 1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT;
        send(0, 0, MotionEvent.ACTION_DOWN, 0, 65, finger);
        send(0, 45, MotionEvent.ACTION_POINTER_DOWN | second, 0, 65, finger, finger);
        send(0, 80, MotionEvent.ACTION_POINTER_UP | second, 0, 65, finger, finger);
        send(0, 95, MotionEvent.ACTION_UP, 0, 65, finger);
        expect();
        if (undos != 1) throw new AssertionError("Two valid nearby fingertips must call undo");
    }

    private void settlingFingertipsCanStillUndo() {
        int finger = MotionEvent.TOOL_TYPE_FINGER;
        int second = 1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT;
        send(0, 0, MotionEvent.ACTION_DOWN, 0, 65, finger);
        displacement = 25; // Greater than pan slop, but within undo slop.
        send(0, 17, MotionEvent.ACTION_MOVE, 0, 65, finger);
        send(0, 42, MotionEvent.ACTION_POINTER_DOWN | second, 0, 65, finger, finger);
        send(0, 74, MotionEvent.ACTION_POINTER_UP | second, 0, 65, finger, finger);
        send(0, 90, MotionEvent.ACTION_UP, 0, 65, finger);
        expect();
        if (undos != 1) throw new AssertionError("Early finger settling must still allow undo");
    }

    private void restingPalmKeepsPenPriority() {
        int pen = MotionEvent.TOOL_TYPE_STYLUS;
        int finger = MotionEvent.TOOL_TYPE_FINGER;
        send(0, 0, MotionEvent.ACTION_DOWN, 0, 0, pen);
        send(0, 40, MotionEvent.ACTION_UP, 0, 0, pen);
        expect("0:1:2", "1:1:2");

        send(60, 60, MotionEvent.ACTION_DOWN, 0, 80, finger);
        displacement = 90;
        send(60, 280, MotionEvent.ACTION_MOVE, 0, 80, finger);
        send(60, 320, MotionEvent.ACTION_UP, 0, 80, finger);
        expect();
    }

    private void hoveringPenBlocksFalseChordDrag() {
        int pen = MotionEvent.TOOL_TYPE_STYLUS;
        int finger = MotionEvent.TOOL_TYPE_FINGER;
        int second = 1 << MotionEvent.ACTION_POINTER_INDEX_SHIFT;
        send(0, 0, MotionEvent.ACTION_HOVER_ENTER, 0, 0, pen);
        send(10, 10, MotionEvent.ACTION_DOWN, 0, 65, finger);
        send(10, 40, MotionEvent.ACTION_POINTER_DOWN | second, 0, 65, finger, finger);
        displacement = 95;
        send(10, 60, MotionEvent.ACTION_MOVE, 0, 65, finger, finger);
        send(10, 80, MotionEvent.ACTION_POINTER_UP | second, 0, 65, finger, finger);
        send(10, 95, MotionEvent.ACTION_UP, 0, 65, finger);
        expect();
        if (undos != 0) throw new AssertionError("A moving chord must not call undo");
    }

    public static void main(String[] args) {
        Looper.prepareMainLooper();
        try {
            new CanvasPalmGuardTest().run();
            new CanvasPalmGuardTest().quickPan();
            new CanvasPalmGuardTest().panAfterPen();
            new CanvasPalmGuardTest().closeFingerTap();
            new CanvasPalmGuardTest().settlingFingertipsCanStillUndo();
            new CanvasPalmGuardTest().restingPalmKeepsPenPriority();
            new CanvasPalmGuardTest().hoveringPenBlocksFalseChordDrag();
        } catch (AssertionError failure) {
            failure.printStackTrace(System.err);
            System.exit(1);
        }
        System.out.println("CanvasPalmGuard Android gesture regression tests passed");
    }
}
