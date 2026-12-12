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
                           boolean independentSurface, boolean forceBounds) {
        if (bounds == null) return false;
        if (options != null) {
            int requestedMode = options.getInt(WINDOWING_MODE);
            if (requestedMode != 0 && requestedMode != FREEFORM) return false;
        }

        ComponentName target = request.getComponent();
        if (target == null || !PACKAGE.equals(target.getPackageName())) return false;
        String activity = target.getClassName();
        boolean fromWorkspace = WORKSPACE.equals(source) || DIALOG.equals(source);
        boolean hasWindowId = request.getIntExtra("window_id", -1) > 0;
        if (DIALOG.equals(activity) && (fromWorkspace || independentSurface) && hasWindowId) {
            if (!independentSurface) {
                if ((request.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) == 0) {
                    request.addFlags(Intent.FLAG_ACTIVITY_NO_ANIMATION);
                    return true;
                }
                return false;
            }
            request.setComponent(new ComponentName(PACKAGE, WORKSPACE));
            request.addFlags(NEW_WINDOW | Intent.FLAG_ACTIVITY_NEW_DOCUMENT);
            activity = WORKSPACE;
        }

        if (!WORKSPACE.equals(activity) || (!WELCOME.equals(source) && !fromWorkspace && !independentSurface)) return false;
        if (independentSurface && fromWorkspace && hasWindowId) {
            request.addFlags(NEW_WINDOW | Intent.FLAG_ACTIVITY_NEW_DOCUMENT);
        }
        if (options != null) {
            options.putInt(WINDOWING_MODE, FREEFORM);
            // The launcher uses both flags when PC Frame opens an independent document.
            // In desktop mode WMShell places regular new documents inside the current desk,
            // while pop-up / modal dialogs pass forceBounds=true to launch at their natural X11 size.
            boolean independent = fromWorkspace && hasWindowId && (request.getFlags() & NEW_WINDOW) == NEW_WINDOW;
            if ((forceBounds || !independent) && !options.containsKey(LAUNCH_BOUNDS)) {
                options.putParcelable(LAUNCH_BOUNDS, new Rect(bounds));
            }
        }
        return true;
    }
}
