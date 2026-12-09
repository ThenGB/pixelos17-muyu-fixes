package android.app;

/**
 * Compatibility shim for HyperOS android.app.MiuiNotification on AOSP / PixelOS 17.
 */
public class MiuiNotification {
    public MiuiNotification setCustomizedIcon(boolean customized) {
        return this;
    }
}
