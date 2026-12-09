package miui.app.backup;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;

public interface IListDirCallback extends IInterface {
    abstract class Stub extends Binder implements IListDirCallback {
        public Stub() {}
        @Override public IBinder asBinder() { return this; }
    }
}
