package android.view;
import java.util.concurrent.Executor;
public abstract class MiuiCompositionSamplingListener {
    private final Executor mExecutor;
    public MiuiCompositionSamplingListener(Executor executor) {
        mExecutor = executor;
    }
    public abstract void onSampleCollected(float medianLuma);
    public static void register(MiuiCompositionSamplingListener listener, int displayId, SurfaceControl stopLayer, float samplingArea, int flags) {}
    public static void unregister(MiuiCompositionSamplingListener listener) {}
}
