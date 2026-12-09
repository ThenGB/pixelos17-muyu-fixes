package com.xiaomi.account.utils;

import android.content.Context;
import android.os.Build;
import android.provider.Settings;

/**
 * Safe AOSP / PixelOS 17 override for com.xiaomi.account.utils.MiuiSettings.
 * Prevents NoClassDefFoundError on android.provider.MiuiSettings$System.
 */
public class MiuiSettings {
    public MiuiSettings() {}

    public static String getDeviceName(Context context) {
        try {
            if (context != null) {
                String name = Settings.Global.getString(context.getContentResolver(), Settings.Global.DEVICE_NAME);
                if (name != null && !name.isEmpty()) return name;
            }
        } catch (Throwable ignored) {}
        return (Build.MODEL != null && !Build.MODEL.isEmpty()) ? Build.MODEL : "Xiaomi Pad 7 Pro";
    }
}
