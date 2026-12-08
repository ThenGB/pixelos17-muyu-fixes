package com.xiaomi.mimotion;
public class MimotionUtils {
    private static boolean sEnabled = false;
    public static boolean isEnabled() { return sEnabled; }
    public static void setEnable(boolean enable) { sEnabled = enable; }
    public static boolean setPreferredRefreshRate(Object target, int rate) { return false; }
}
