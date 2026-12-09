package android.provider;

import android.content.ContentResolver;
import android.content.Context;
import android.os.Build;

/**
 * Compatibility shim for HyperOS android.provider.MiuiSettings on AOSP / PixelOS 17.
 */
public class MiuiSettings {
    public static class System {
        public static String getDeviceName(Context context) {
            try {
                if (context != null) {
                    ContentResolver cr = context.getContentResolver();
                    String name = Settings.Global.getString(cr, Settings.Global.DEVICE_NAME);
                    if (name != null && !name.isEmpty()) return name;
                }
            } catch (Throwable ignored) {}
            return (Build.MODEL != null && !Build.MODEL.isEmpty()) ? Build.MODEL : "Xiaomi Pad 7 Pro";
        }

        public static String getString(ContentResolver resolver, String name) {
            try {
                return Settings.System.getString(resolver, name);
            } catch (Throwable ignored) {
                return null;
            }
        }

        public static boolean getBoolean(ContentResolver resolver, String name, boolean def) {
            try {
                return Settings.System.getInt(resolver, name, def ? 1 : 0) != 0;
            } catch (Throwable ignored) {
                return def;
            }
        }
    }

    public static class Secure {
        public static boolean hasCommonPassword(Context context) {
            return false;
        }

        public static boolean isSecureSpace(ContentResolver resolver) {
            return false;
        }
    }

    public static class Telephony {
        public static boolean getEnabledVoiceService(ContentResolver resolver) {
            return false;
        }
    }

    public static class VirtualSim {
        public static boolean isVirtualSimEnabled(Context context) {
            return false;
        }

        public static int getVirtualSimSlotId(Context context) {
            return -1;
        }

        public static int getVirtualSimType(Context context) {
            return 0;
        }
    }
}
