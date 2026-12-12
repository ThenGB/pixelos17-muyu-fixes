package com.muyu.wps;

import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Bundle;
import android.os.Looper;

public final class WpsDesktopLaunchTest {
    private static final String PACKAGE = "com.xiaomi.wpslauncher";
    private static final String WELCOME = PACKAGE + ".Welcome";
    private static final String WORKSPACE = "com.xiaomi.mslglibrary.presentation.LinuxVirtualActivity";
    private static final String DIALOG = "com.xiaomi.mslg.wpspad.multiwindow.WPSDialogActivity";
    private static final String WINDOWING_MODE = "android.activity.windowingMode";
    private static final String LAUNCH_BOUNDS = "android:activity.launchBounds";
    private static final int FREEFORM = 5;
    private static final int NEW_WINDOW = Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK;
    private static final Rect WINDOW = new Rect(100, 150, 900, 750);

    private static Intent launch(String target, int windowId, int flags) {
        Intent request = new Intent().setComponent(new ComponentName(PACKAGE, target)).setFlags(flags);
        if (windowId >= 0) request.putExtra("window_id", windowId);
        return request;
    }

    private static void check(boolean actual, String message) {
        if (!actual) throw new AssertionError(message);
    }

    private static void run() {
        Intent document = launch(WORKSPACE, 1001, NEW_WINDOW);
        Bundle options = new Bundle();
        check(WpsDesktopLaunch.prepare(WORKSPACE, document, WINDOW, options, false),
                "A new PC Frame document must be handed off");
        check(options.getInt(WINDOWING_MODE) == FREEFORM, "A new document must stay freeform");
        check(options.getParcelable(LAUNCH_BOUNDS) == null,
                "WMShell must choose placement for independent windows");
        check(document.getIntExtra("window_id", -1) == 1001 && (document.getFlags() & NEW_WINDOW) == NEW_WINDOW,
                "The PC Frame ID and independent task flags must survive");

        options.clear();
        Intent dialog = launch(DIALOG, 1002, 0);
        check(WpsDesktopLaunch.prepare(WORKSPACE, dialog, WINDOW, options, false), "A dialog must be handed off");
        check(options.getInt(WINDOWING_MODE) == 0 && (dialog.getFlags() & NEW_WINDOW) == 0,
                "A dialog must inherit its owner's task");
        check((dialog.getFlags() & Intent.FLAG_ACTIVITY_NO_ANIMATION) != 0,
                "WPS must own the dialog presentation");

        options.clear();
        Intent detached = launch(DIALOG, 1003, 0);
        check(WpsDesktopLaunch.prepare(WORKSPACE, detached, WINDOW, options, true),
                "A detached document must open as an Android workspace even when Xiaomi chose a dialog");
        check(WORKSPACE.equals(detached.getComponent().getClassName())
                        && (detached.getFlags() & NEW_WINDOW) == NEW_WINDOW
                        && detached.getIntExtra("window_id", -1) == 1003,
                "The detached document must retain its RAIL id in a new task");
        check(options.getInt(WINDOWING_MODE) == FREEFORM && options.getParcelable(LAUNCH_BOUNDS) == null,
                "WMShell must place the detached document");
        options.clear();
        Intent startup = launch(WORKSPACE, -1, NEW_WINDOW);
        check(WpsDesktopLaunch.prepare(WELCOME, startup, WINDOW, options, false), "The initial workspace must be handed off");
        check(WINDOW.equals(options.getParcelable(LAUNCH_BOUNDS)) && options.getInt(WINDOWING_MODE) == FREEFORM,
                "The initial workspace must inherit its desktop bounds");

        options.clear();
        options.putInt(WINDOWING_MODE, 1);
        check(!WpsDesktopLaunch.prepare(WORKSPACE, document, WINDOW, options, false),
                "An explicit fullscreen request must retain its options");
        check(options.getInt(WINDOWING_MODE) == 1, "An explicit fullscreen request was overwritten");

        options.clear();
        Intent fromDialog = launch(DIALOG, 1004, 0);
        check(WpsDesktopLaunch.prepare(DIALOG, fromDialog, WINDOW, options, true),
                "An independent popup launched from a dialog must open as its own workspace");
        check(WORKSPACE.equals(fromDialog.getComponent().getClassName())
                        && (fromDialog.getFlags() & NEW_WINDOW) == NEW_WINDOW
                        && (fromDialog.getFlags() & Intent.FLAG_ACTIVITY_NEW_DOCUMENT) != 0,
                "The promoted popup must use NEW_TASK|MULTIPLE_TASK|NEW_DOCUMENT");

        Intent noOpts = launch(DIALOG, 1005, 0);
        check(WpsDesktopLaunch.prepare(WORKSPACE, noOpts, WINDOW, null, true),
                "An independent window with null options must still promote to its own workspace");
        check(WORKSPACE.equals(noOpts.getComponent().getClassName())
                        && (noOpts.getFlags() & NEW_WINDOW) == NEW_WINDOW,
                "Null-options promotion must still set independent task flags");

        check(!WpsDesktopLaunch.prepare(WORKSPACE, document, null, new Bundle(), false),
                "The desktop handoff must be limited to freeform");
        check(!WpsDesktopLaunch.prepare(WORKSPACE,
                new Intent().setComponent(new ComponentName("example.other", WORKSPACE)), WINDOW, new Bundle(), false),
                "A foreign component must be untouched");
    }

    public static void main(String[] args) {
        Looper.prepareMainLooper();
        try {
            run();
        } catch (Throwable failure) {
            failure.printStackTrace(System.err);
            System.exit(1);
        }
        System.out.println("WPS desktop launch tests passed");
    }
}
