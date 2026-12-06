package com.muyu.wfdsink;

import android.content.Context;
import android.content.SharedPreferences;

public final class SinkPrefs {
    private static final String PREF_NAME = "muyu_wfd_sink_prefs";

    public static final int QUALITY_1080P60 = 0;
    public static final int QUALITY_1080P30 = 1;
    public static final int QUALITY_720P60 = 2;

    public static final int SCALE_FIT = 0;
    public static final int SCALE_FILL = 1;

    private static SharedPreferences prefs(Context ctx) {
        return ctx.getApplicationContext().getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE);
    }

    public static String getDeviceName(Context ctx) {
        return prefs(ctx).getString("device_name", "Xiaomi Pad 7 Pro");
    }

    public static void setDeviceName(Context ctx, String name) {
        prefs(ctx).edit().putString("device_name", name).apply();
    }

    public static boolean isAutoDiscoverOnOpen(Context ctx) {
        return prefs(ctx).getBoolean("auto_discover_open", true);
    }

    public static void setAutoDiscoverOnOpen(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean("auto_discover_open", v).apply();
    }

    public static boolean isKeepInBackground(Context ctx) {
        return prefs(ctx).getBoolean("keep_bg", false);
    }

    public static void setKeepInBackground(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean("keep_bg", v).apply();
    }

    public static boolean isAutoAccept(Context ctx) {
        return prefs(ctx).getBoolean("auto_accept", true);
    }

    public static void setAutoAccept(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean("auto_accept", v).apply();
    }

    public static boolean isUibcEnabled(Context ctx) {
        return prefs(ctx).getBoolean("uibc_enabled", true);
    }

    public static void setUibcEnabled(Context ctx, boolean v) {
        prefs(ctx).edit().putBoolean("uibc_enabled", v).apply();
    }

    public static int getQualityPreset(Context ctx) {
        return prefs(ctx).getInt("quality_preset", QUALITY_1080P60);
    }

    public static void setQualityPreset(Context ctx, int q) {
        prefs(ctx).edit().putInt("quality_preset", q).apply();
    }

    public static int getScaleMode(Context ctx) {
        return prefs(ctx).getInt("scale_mode", SCALE_FIT);
    }

    public static void setScaleMode(Context ctx, int m) {
        prefs(ctx).edit().putInt("scale_mode", m).apply();
    }
}
