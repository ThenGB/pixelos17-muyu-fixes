package miui.cloud.finddevice;

import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;

/**
 * Safe AOSP / PixelOS 17 replacement for miui.cloud.finddevice.FindDeviceStatusManager.
 * Prevents fatal RuntimeException ("Can't bind service") when Xiaomi Find Device
 * system service is absent on AOSP / PixelOS 17, allowing Mi Cloud UI & Mi Canvas
 * Sync with Xiaomi Cloud to open and sync cleanly.
 */
public class FindDeviceStatusManager implements ServiceConnection {
    public static final String TAG = "FindDeviceStatusManager";
    public static final String SERVICE_PACKAGE = "com.xiaomi.finddevice";
    public static final String SERVICE_CLASS = "com.xiaomi.finddevice.v2.FindDeviceStatusManagerService";
    public static final String ASYNC_CONTROL_SERVICE_PACKAGE = "com.xiaomi.finddevice";
    public static final String ASYNC_CONTROL_SERVICE_CLASS = "com.xiaomi.finddevice.v2.FindDeviceStatusManagerAsyncService";
    public static final String DEBT_LOCK_USER_ID = "debt_lock_user_id";
    public static final String EXTRA_BOOLEAN_NOTIFY_USER = "notify_user";
    public static final String LAST_STATUS_CHANGED_ACTION = "com.xiaomi.finddevice.action.LAST_STATUS_CHANGED";
    public static final String LOCK_SYS_SETTING = "find_device_locked";
    public static final Intent OPEN_WITH_UI_INTENT = new Intent("com.xiaomi.finddevice.action.OPEN_WITH_UI");
    public static final int OPEN_WITH_UI_RESULT_OK = -1;
    public static final int OPEN_WITH_UI_RESULT_CANCELED = 0;
    public static final int OPEN_WITH_UI_RESULT_ERROR = 1;

    private final Context mCtx;
    private IFindDeviceStatusManagerAsync mService;
    private boolean mServiceRequested;

    protected FindDeviceStatusManager(Context ctx) {
        this.mCtx = ctx != null ? ctx.getApplicationContext() : null;
    }

    public static FindDeviceStatusManager obtain(Context ctx) {
        return new FindDeviceStatusManager(ctx);
    }

    public static boolean isDebtLocked(FindDeviceInfo info) {
        return false;
    }

    public static boolean shouldEnforceLockDevicePolicy(Context ctx) {
        return false;
    }

    public void release() {
        mService = null;
        mServiceRequested = false;
    }

    public boolean isOpen() {
        return false;
    }

    public boolean isLocked() {
        return false;
    }

    public FindDeviceInfo getFindDeviceInfo() {
        FindDeviceInfo info = new FindDeviceInfo();
        info.isOpen = false;
        info.isLocked = false;
        return info;
    }

    public FindDeviceInfo getFindDeviceInfoFromServer() {
        return getFindDeviceInfo();
    }

    public FindDeviceInfoWithLockMessage getFindDeviceInfoWithLockMessageFromServer() {
        FindDeviceInfoWithLockMessage info = new FindDeviceInfoWithLockMessage();
        info.findDeviceInfo = getFindDeviceInfo();
        return info;
    }

    public void open() {}
    public void openSilently() {}
    public void openWithUI(Activity activity, int requestCode) {}
    public void asyncOpen() {}
    public void asyncOpen(boolean notifyUser) {}
    public void close() {}
    public void asyncClose() {}
    public void ft() {}
    public void purge() {}
    public void unlock() {}
    public void withdraw() {}

    @Override
    public void onServiceConnected(ComponentName name, IBinder service) {
        mService = IFindDeviceStatusManagerAsync.Stub.asInterface(service);
    }

    @Override
    public void onServiceDisconnected(ComponentName name) {
        mService = null;
    }
}
