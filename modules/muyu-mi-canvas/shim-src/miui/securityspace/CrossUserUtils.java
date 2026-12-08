package miui.securityspace;
import android.content.Context;
import android.content.pm.PackageManager;
public class CrossUserUtils {
    public static boolean checkUidPermission(Context context, String permission) {
        if (context == null || permission == null) return false;
        try {
            return context.checkCallingOrSelfPermission(permission) == PackageManager.PERMISSION_GRANTED;
        } catch (Throwable t) {
            return false;
        }
    }
}
