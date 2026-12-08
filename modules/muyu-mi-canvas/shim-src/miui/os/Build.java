package miui.os;

import java.util.Locale;

public class Build {
    public static final boolean IS_ALPHA_BUILD = false;
    public static final boolean IS_DEVELOPMENT_VERSION = false;
    public static final boolean IS_STABLE_VERSION = true;
    public static final boolean IS_INTERNATIONAL_BUILD = true;
    public static final boolean IS_GLOBAL_BUILD = true;
    public static final boolean IS_TABLET = true;
    public static final boolean IS_CTS_BUILD = false;
    public static final boolean IS_MIUI = true;
    public static final boolean IS_DEBUGGABLE = false;
    public static final boolean IS_PRIVATE_BUILD = false;
    public static final boolean IS_PRIVATE_WATER_MARKER = false;
    public static final String DEVICE = android.os.Build.DEVICE;
    public static final String TYPE = android.os.Build.TYPE;

    public static String getRegion() {
        try {
            String c = Locale.getDefault().getCountry();
            return (c != null && !c.isEmpty()) ? c : "GLOBAL";
        } catch (Throwable t) {
            return "GLOBAL";
        }
    }

    public static boolean checkRegion(String region) {
        if (region == null) return false;
        return region.equalsIgnoreCase(getRegion());
    }

    public static int getUserMode() {
        return 0;
    }
}
