package miui.cloud.content;

/**
 * Safe AOSP / PixelOS 17 override for miui.cloud.content.Intent.
 * Prevents fatal NoSuchMethodError: android.content.Intent.getSender() in com.miui.cloudservice.
 */
public class Intent {
    public Intent() {}

    public static String getSender(android.content.Intent intent) {
        if (intent == null) return null;
        try {
            String pkg = intent.getPackage();
            if (pkg != null && !pkg.isEmpty()) return pkg;
        } catch (Throwable ignored) {}
        return null;
    }
}
