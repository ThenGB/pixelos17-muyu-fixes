package miui.util;

import android.os.IBinder;
import android.os.Parcel;
import android.util.Log;

import java.lang.reflect.Method;

public class ITouchFeature {
    private static final String TAG = "ITouchFeature";
    private static final String SERVICE_AIDL_NAME_V1 =
            "vendor.xiaomi.hw.touchfeature.ITouchFeature/default";
    private static final String AIDL_INTERFACE =
            "vendor.xiaomi.hw.touchfeature.ITouchFeature";

    private static final int AIDL_V1_GET_MODE_CUR_VALUE = 1;
    private static final int AIDL_V1_MODE_RESET = 7;
    private static final int AIDL_V1_SET_MODE_VALUE = 9;

    public static final int TOUCH_ID_PRIMARY = 0;
    public static final int TOUCH_ID_SECONDARY = 1;
    public static final int TOUCH_GAME_MODE = 0;
    public static final int TOUCH_ACTIVE_MODE = 1;
    public static final int TOUCH_UP_THRESHOLD = 2;
    public static final int TOUCH_TOLERANCE = 3;
    public static final int TOUCH_STYLUS_MODE = 20;
    public static final int TOUCH_PERFORMANCE_MODE = 21;
    public static final int TOUCH_STYLUS_BOOST_MODE = 21;
    public static final int TOUCH_STYLUS_HOPPING_MODE = 22;
    public static final int TOUCH_PASSIVE_PEN_MODE = 23;
    public static final int TOUCH_STYLUS_QUICK_NOTE_MODE = 24;
    public static final int TOUCH_TP_EDGE_MODE = 25;
    public static final int TOUCH_STYLUS_SLEEP_STATE = 29;
    public static final int TOUCH_STYLUS_GAMEMODE_ENABLE = 33;
    public static final int TOUCH_SINGLETAP_MODE = 34;
    public static final int TOUCH_STYLUS_PAINTAPP_ENABLE = 36;
    public static final int TOUCH_STYLUS_HOVER_ENABLE = 39;
    public static final int TOUCH_GLOVE_MODE = 40;

    private static volatile ITouchFeature sInstance;
    private IBinder mService;

    private ITouchFeature() {
        mService = fetchService();
    }

    public static ITouchFeature getInstance() {
        if (sInstance == null) {
            synchronized (ITouchFeature.class) {
                if (sInstance == null) {
                    sInstance = new ITouchFeature();
                }
            }
        }
        return sInstance;
    }

    private static IBinder fetchService() {
        try {
            Class<?> sm = Class.forName("android.os.ServiceManager");
            Method getService = sm.getMethod("getService", String.class);
            Object b = getService.invoke(null, SERVICE_AIDL_NAME_V1);
            return (b instanceof IBinder) ? (IBinder) b : null;
        } catch (Throwable t) {
            return null;
        }
    }

    private IBinder getService() {
        IBinder s = mService;
        if (s == null || !s.isBinderAlive()) {
            s = fetchService();
            mService = s;
        }
        return s;
    }

    public boolean setTouchMode(int mode, int value) {
        return setTouchMode(TOUCH_ID_PRIMARY, mode, value);
    }

    public boolean setTouchMode(int touchId, int mode, int value) {
        IBinder svc = getService();
        if (svc == null) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(AIDL_INTERFACE);
            data.writeInt(touchId);
            data.writeInt(mode);
            data.writeInt(value);
            boolean ok = svc.transact(AIDL_V1_SET_MODE_VALUE, data, reply, 0);
            if (!ok) return false;
            reply.readException();
            return reply.readInt() == 0;
        } catch (Throwable t) {
            Log.w(TAG, "setTouchMode(" + touchId + "," + mode + "," + value + ") ignored", t);
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public int getTouchModeCurValue(int mode) {
        return getTouchModeCurValue(TOUCH_ID_PRIMARY, mode);
    }

    public int getTouchModeCurValue(int touchId, int mode) {
        IBinder svc = getService();
        if (svc == null) return -1;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(AIDL_INTERFACE);
            data.writeInt(touchId);
            data.writeInt(mode);
            if (!svc.transact(AIDL_V1_GET_MODE_CUR_VALUE, data, reply, 0)) return -1;
            reply.readException();
            return reply.readInt();
        } catch (Throwable t) {
            return -1;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public boolean resetTouchMode(int mode) {
        return resetTouchMode(TOUCH_ID_PRIMARY, mode);
    }

    public boolean resetTouchMode(int touchId, int mode) {
        IBinder svc = getService();
        if (svc == null) return false;
        Parcel data = Parcel.obtain();
        Parcel reply = Parcel.obtain();
        try {
            data.writeInterfaceToken(AIDL_INTERFACE);
            data.writeInt(touchId);
            data.writeInt(mode);
            if (!svc.transact(AIDL_V1_MODE_RESET, data, reply, 0)) return false;
            reply.readException();
            return reply.readInt() == 0;
        } catch (Throwable t) {
            return false;
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    public int getSupportTouchFeatureVersion() {
        return getService() != null ? 1 : 0;
    }
}
