package com.xiaomi.account.utils;

import android.content.Intent;

/**
 * Safe AOSP / PixelOS 17 override for com.xiaomi.account.utils.MiuiIntent.
 * Prevents fatal NoSuchMethodError: Intent.getMiuiFlags()I during login & risk auth flows.
 */
public class MiuiIntent {
    public MiuiIntent() {}

    public static int getMiuiFlags(Intent intent) {
        return 0;
    }
}
