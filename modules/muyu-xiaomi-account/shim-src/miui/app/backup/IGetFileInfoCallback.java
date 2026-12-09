package miui.app.backup;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;

public interface IGetFileInfoCallback extends IInterface {
    abstract class Stub extends Binder implements IGetFileInfoCallback {
        public Stub() {}
        @Override public IBinder asBinder() { return this; }
    }
}
