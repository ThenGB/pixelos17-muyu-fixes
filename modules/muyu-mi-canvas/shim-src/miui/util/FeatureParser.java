package miui.util;
import java.util.HashMap;
import java.util.Map;
public class FeatureParser {
    private static final Map<String, Boolean> BOOLS = new HashMap<>();
    static {
        BOOLS.put("is_pad", true);
        BOOLS.put("support_stylus_gesture", true);
        BOOLS.put("support_pen", true);
        BOOLS.put("support_touchfeature_gamemode", false);
        BOOLS.put("support_haptic_feedback", true);
        BOOLS.put("support_linear_motor_vibrate", true);
    }
    public static boolean getBoolean(String name, boolean defaultValue) {
        if (name == null) return defaultValue;
        Boolean v = BOOLS.get(name);
        return v != null ? v : defaultValue;
    }
    public static int getInteger(String name, int defaultValue) {
        return defaultValue;
    }
    public static String getString(String name) {
        return null;
    }
    public static String[] getStringArray(String name) {
        return null;
    }
    public static boolean hasFeature(String name, int type) {
        return name != null && BOOLS.containsKey(name);
    }
}
