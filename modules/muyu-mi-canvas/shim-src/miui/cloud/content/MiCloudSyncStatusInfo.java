package miui.cloud.content;

import android.accounts.Account;
import android.content.ContentResolver;
import android.content.Context;
import android.content.SyncStatusInfo;
import android.text.format.DateUtils;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Pure-AOSP replacement for miui.cloud.content.MiCloudSyncStatusInfo.
 * Eliminates fatal NoSuchFieldError on HyperOS-only SyncStatusInfo.miSyncStatusInfo.
 */
public class MiCloudSyncStatusInfo {
    public static final int PENDING_REASON_INTERNAL_CONSTRAINTS_NOT_SATISFIED = 1;
    public static final int PENDING_REASON_INTERNAL_DEVICE_STATE_BATTERY_SAVER = 14;
    public static final int PENDING_REASON_INTERNAL_DEVICE_THERMAL = 5;
    public static final int PENDING_REASON_INTERNAL_FROZEN = 15;
    public static final int PENDING_REASON_INTERNAL_RESTRICTED_BUCKET = 6;
    public static final int PENDING_REASON_JS_APP_STANDBY = 302;
    public static final int PENDING_REASON_JS_BACKGROUND_RESTRICTION = 303;
    public static final int PENDING_REASON_JS_BATTERY_NOT_LOW = 304;
    public static final int PENDING_REASON_JS_BATTERY_SAVER = 318;
    public static final int PENDING_REASON_JS_CHARGING = 305;
    public static final int PENDING_REASON_JS_CONNECTIVITY = 306;
    public static final int PENDING_REASON_JS_DEVICE_IDLE = 308;
    public static final int PENDING_REASON_JS_DEVICE_STATE = 312;
    public static final int PENDING_REASON_JS_EXECUTING = -1;
    public static final int PENDING_REASON_JS_INVALID_JOB_ID = -2;
    public static final int PENDING_REASON_JS_MINIMUM_LATENCY = 309;
    public static final int PENDING_REASON_JS_OFFSET = 300;
    public static final int PENDING_REASON_JS_QUOTA = 314;
    public static final int PENDING_REASON_JS_STORAGE_NOT_LOW = 311;
    public static final int PENDING_REASON_JS_THERMAL = 317;
    public static final int PENDING_REASON_JS_UNDEFINED = 0;
    public static final int PENDING_REASON_MIUI_GREEZE = 100;
    public static final int PENDING_REASON_MIUI_HIGH_THERMAL = 101;
    public static final int PENDING_REASON_MIUI_LOW_BATTERY = 104;
    public static final int PENDING_REASON_MIUI_LOW_MEMORY = 102;
    public static final int PENDING_REASON_MIUI_ROOM = 103;
    public static final int PENDING_REASON_STOP_APP_STANDBY = 212;
    public static final int PENDING_REASON_STOP_BATTERY_NOT_LOW = 205;
    public static final int PENDING_REASON_STOP_BATTERY_SAVER = 218;
    public static final int PENDING_REASON_STOP_BG_RESTRICTION = 211;
    public static final int PENDING_REASON_STOP_CHARGING = 206;
    public static final int PENDING_REASON_STOP_CONNECTIVITY = 207;
    public static final int PENDING_REASON_STOP_DEVICE_IDLE = 208;
    public static final int PENDING_REASON_STOP_QUOTA = 210;
    public static final int PENDING_REASON_STOP_STORAGE_NOT_LOW = 209;
    public static final int PENDING_REASON_STOP_THERMAL = 217;
    public static final int PENDING_REASON_UNKNOWN = -1;

    public static final String RESULT_ALREADY_IN_PROGRESS = "already-in-progress";
    public static final String RESULT_AUTH_ERROR = "authentication-error";
    public static final String RESULT_BIND_FAILED = "bind_failed";
    public static final String RESULT_BIND_NOT_ALLOWED = "bind_not_allowed";
    public static final String RESULT_CANCELED = "canceled";
    public static final String RESULT_CLOUD_STORAGE_FULL = "cloud_storage_full";
    public static final String RESULT_CTA_ERROR = "permission_error";
    public static final String RESULT_GDPR_ERROR = "gdpr_error";
    public static final String RESULT_INTERNAL_ERROR = "internal-error";
    public static final String RESULT_IO_ERROR = "io-error";
    public static final String RESULT_LOCAL_FILE_EXCEPTION = "local_file_exception";
    public static final String RESULT_MI_CANCELED = "mi_canceled";
    public static final String RESULT_PARSE_ERROR = "parse-error";
    public static final String RESULT_PAUSE_LIMIT = "pause_limit";
    public static final String RESULT_PERMISSION_LIMIT = "permission_limit";
    public static final String RESULT_REQUEST_ERROR = "request_error";
    public static final String RESULT_RUNTIME_EXCEPTION = "runtime_exception";
    public static final String RESULT_SECURE_SPACE_LIMIT = "secure_space_limit";
    public static final String RESULT_SERVER_EXCEPTION = "server_exception";
    public static final String RESULT_SIM_ACTIVATED_ERROR = "sim_activated_error";
    public static final String RESULT_SUCCESS = "success";
    public static final String RESULT_SWITCH_OFF = "switch_off";
    public static final String RESULT_WLAN_ONLY = "wlan_only";

    public static final int STATE_IDLE = 0;
    public static final int STATE_PENDING = 1;
    public static final int STATE_JOB_STARTED = 2;
    public static final int STATE_BINDING = 3;
    public static final int STATE_SYNCING = 4;
    public static final int STATE_SUCCESS = 5;
    public static final int STATE_FAILED = 6;
    public static final int STATE_SYSTEM_STOPPED = 7;
    public static final int STATE_CANCELED = 8;

    private final Account mAccount;
    private final String mAuthority;
    private final SyncStatusInfo mInfo;

    public MiCloudSyncStatusInfo(Account account, String authority, SyncStatusInfo info) {
        this.mAccount = account;
        this.mAuthority = authority;
        this.mInfo = info;
    }

    public static MiCloudSyncStatusInfo create(Account account, String authority, SyncStatusInfo info) {
        return new MiCloudSyncStatusInfo(account, authority, info);
    }

    public Account getAccount() {
        return mAccount;
    }

    public String getAuthority() {
        return mAuthority;
    }

    public boolean isExtendedInfoAvailable() {
        return false;
    }

    public boolean isPending() {
        try {
            if (mAccount != null && mAuthority != null && ContentResolver.isSyncPending(mAccount, mAuthority)) {
                return true;
            }
        } catch (Throwable ignored) {}
        return getBoolField(mInfo, "pending", false);
    }

    public int getCurrentSyncState() {
        try {
            if (mAccount != null && mAuthority != null) {
                if (ContentResolver.isSyncActive(mAccount, mAuthority)) return STATE_SYNCING;
                if (ContentResolver.isSyncPending(mAccount, mAuthority)) return STATE_PENDING;
            }
        } catch (Throwable ignored) {}
        if (mInfo == null) return STATE_IDLE;
        if (getBoolField(mInfo, "pending", false)) return STATE_PENDING;
        long succ = getLastSuccessTime();
        long fail = getLastFailureTime();
        if (fail > succ && fail > 0L) return STATE_FAILED;
        if (succ > 0L) return STATE_SUCCESS;
        return STATE_IDLE;
    }

    public boolean isSyncInProgress() {
        int st = getCurrentSyncState();
        return st == STATE_SYNCING || st == STATE_BINDING || st == STATE_JOB_STARTED;
    }

    public long getLastSuccessTime() {
        return getLongField(mInfo, "lastSuccessTime", 0L);
    }

    public long getLastFailureTime() {
        return getLongField(mInfo, "lastFailureTime", 0L);
    }

    public int getLastPendingReason() {
        return PENDING_REASON_UNKNOWN;
    }

    public String getLastResultMessage() {
        String msg = getStringField(mInfo, "lastFailureMesg");
        if (msg != null && !msg.isEmpty()) return msg;
        return getLastSuccessTime() > 0L ? RESULT_SUCCESS : "";
    }

    public int convertLastSyncMesgToInt() {
        if (mInfo == null) return 0;
        try {
            Method m = mInfo.getClass().getMethod("getLastFailureMesgAsInt", int.class);
            Object r = m.invoke(mInfo, 0);
            if (r instanceof Integer) return (Integer) r;
        } catch (Throwable ignored) {}
        return 0;
    }

    public long getLastStateChangeElapsed() {
        return 0L;
    }

    public long getLastSyncDuration() {
        return 0L;
    }

    public int getNumSyncs() {
        int n = getIntField(mInfo, "numSourcePoll", 0)
                + getIntField(mInfo, "numSourceUser", 0)
                + getIntField(mInfo, "numSourcePeriodic", 0)
                + getIntField(mInfo, "numSourceLocal", 0);
        if (n > 0) return n;
        return getLastSuccessTime() > 0L ? 1 : 0;
    }

    public long getPendingStartElapsed() {
        return 0L;
    }

    public long getSyncStartElapsed() {
        return 0L;
    }

    public long getTotalElapsedTime() {
        return getLongField(mInfo, "totalElapsedTime", 0L);
    }

    public String getLastSuccessTimeText(Context ctx) {
        return getTimeText(ctx, getLastSuccessTime());
    }

    public static String getTimeText(Context ctx, long timeMs) {
        if (ctx == null || timeMs <= 0L) return "";
        try {
            return DateUtils.formatDateTime(ctx, timeMs,
                    DateUtils.FORMAT_SHOW_DATE | DateUtils.FORMAT_SHOW_TIME);
        } catch (Throwable ignored) {
            return "";
        }
    }

    @Override
    public String toString() {
        return "MiCloudSyncStatusInfo{authority=" + mAuthority
                + ", state=" + getCurrentSyncState()
                + ", lastSuccess=" + getLastSuccessTime() + "}";
    }

    private static long getLongField(Object obj, String name, long def) {
        if (obj == null) return def;
        try {
            Field f = obj.getClass().getField(name);
            return f.getLong(obj);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static int getIntField(Object obj, String name, int def) {
        if (obj == null) return def;
        try {
            Field f = obj.getClass().getField(name);
            return f.getInt(obj);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static boolean getBoolField(Object obj, String name, boolean def) {
        if (obj == null) return def;
        try {
            Field f = obj.getClass().getField(name);
            return f.getBoolean(obj);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private static String getStringField(Object obj, String name) {
        if (obj == null) return null;
        try {
            Field f = obj.getClass().getField(name);
            Object v = f.get(obj);
            return v != null ? v.toString() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}
