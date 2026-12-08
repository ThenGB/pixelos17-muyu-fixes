package miui.util;
import android.content.Context;
import android.net.Uri;
import android.os.VibrationAttributes;
import android.os.VibrationEffect;
import android.os.Vibrator;
public class HapticFeedbackUtil {
    private final Vibrator mVibrator;
    public HapticFeedbackUtil(Context context, boolean onceOnly) {
        Vibrator v = null;
        try {
            if (context != null) {
                v = (Vibrator) context.getSystemService(Context.VIBRATOR_SERVICE);
            }
        } catch (Throwable ignored) {}
        mVibrator = v;
    }
    public static boolean isSupportLinearMotorVibrate() { return false; }
    public static boolean isSupportLinearMotorVibrate(int effectId) { return false; }
    public boolean isSupportExtHapticFeedback(int effectId) { return false; }
    private boolean tick() {
        try {
            if (mVibrator != null && mVibrator.hasVibrator()) {
                mVibrator.vibrate(VibrationEffect.createPredefined(VibrationEffect.EFFECT_TICK));
                return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }
    public boolean performExtHapticFeedback(int effectId) { return false; }
    public boolean performExtHapticFeedback(int effectId, double intensity, String reason) { return false; }
    public boolean performExtHapticFeedback(int effectId, int flags) { return false; }
    public boolean performExtHapticFeedback(int effectId, int flags, boolean always) { return false; }
    public boolean performExtHapticFeedback(int effectId, boolean always) { return false; }
    public boolean performExtHapticFeedback(Uri uri) { return false; }
    public boolean performExtHapticFeedback(Uri uri, boolean always) { return false; }
    public boolean performExtHapticFeedback(VibrationAttributes attrs, int effectId) { return false; }
    public boolean performExtHapticFeedback(VibrationAttributes attrs, int effectId, boolean always) { return false; }
    public boolean performHapticFeedback(int effectId, double intensity, String reason) { return tick(); }
    public boolean performHapticFeedback(int effectId, boolean always) { return tick(); }
    public boolean performHapticFeedback(int effectId, boolean always, int flags) { return tick(); }
    public boolean performHapticFeedback(VibrationAttributes attrs, int effectId, double intensity, String reason) { return tick(); }
    public boolean performHapticFeedback(VibrationAttributes attrs, int effectId, boolean always) { return tick(); }
    public boolean performHapticFeedback(VibrationAttributes attrs, int effectId, boolean always, int flags) { return tick(); }
    public void release() {}
    public void stop() {
        try { if (mVibrator != null) mVibrator.cancel(); } catch (Throwable ignored) {}
    }
}
