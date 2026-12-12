package com.muyu.wps;

import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Rect;
import android.os.Bundle;

final class WpsDesktopLaunch {
    static final String PACKAGE = "com.xiaomi.wpslauncher";
    static final String WELCOME = PACKAGE + ".Welcome";
    static final String WORKSPACE = "com.xiaomi.mslglibrary.presentation.LinuxVirtualActivity";
    static final String DIALOG = "com.xiaomi.mslg.wpspad.multiwindow.WPSDialogActivity";
    static final int FREEFORM = 5;
    static final String WINDOWING_MODE = "android.activity.windowingMode";
    private static final String LAUNCH_BOUNDS = "android:activity.launchBounds";
    private static final int NEW_WINDOW = Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_MULTIPLE_TASK;

    private WpsDesktopLaunch() {}

    static boolean prepare(String source, Intent request, Rect bounds, Bundle options,
                           boolean independentSurface) {
        if (bounds == null || options == null) return false;
        int requestedMode = options.getInt(WINDOWING_MODE);
        if (requestedMode != 0 && requestedMode != FREEFORM) return false;

        ComponentName target = request.getComponent();
        if (target == null || !PACKAGE.equals(target.getPackageName())) return false;
        String activity = target.getClassName();
        boolean fromWorkspace = WORKSPACE.equals(source) || DIALOG.equals(source);
        boolean hasWindowId = request.getIntExtra("window_id", -1) > 0;
        if (DIALOG.equals(activity) && fromWorkspace && hasWindowId
                && (request.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) == 0) {
            if (!independentSurface || !WORKSPACE.equals(source)) {
                request.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
                return true;
            }
            request.setComponent(new ComponentName(PACKAGE, WORKSPACE));
            request.addFlags(NEW_WINDOW | Intent.FLAG_ACTIVITY_NEW_DOCUMENT);
            activity = WORKSPACE;
        }

        if (!WORKSPACE.equals(activity) || (!WELCOME.equals(source) && !fromWorkspace)) return false;
        options.putInt(WINDOWING_MODE, FREEFORM);
        // The launcher uses both flags when PC Frame opens an independent document.
        // In desktop mode WMShell can place the new task inside the current desk.
        boolean independent = fromWorkspace && hasWindowId && (request.getFlags() & NEW_WINDOW) == NEW_WINDOW;
        if (!independent && !options.containsKey(LAUNCH_BOUNDS)) {
            options.putParcelable(LAUNCH_BOUNDS, new Rect(bounds));
        }
        return true;
    }
}
