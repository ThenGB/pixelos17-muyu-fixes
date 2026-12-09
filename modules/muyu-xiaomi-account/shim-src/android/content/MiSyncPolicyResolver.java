package android.content;

import android.accounts.Account;
import android.os.IBinder;

/**
 * Compatibility shim for HyperOS android.content.MiSyncPolicyResolver on AOSP / PixelOS 17.
 */
public class MiSyncPolicyResolver {
    public static final int SYNC_STRATEGY_OFFICIAL = 0;

    public static int getMiSyncStrategy(Account account, String authority) {
        return SYNC_STRATEGY_OFFICIAL;
    }

    public static void setMiSyncStrategy(Account account, String authority, int strategy) {
    }

    public static long getMiSyncPauseToTime(Account account, String authority) {
        return 0L;
    }

    public static void setMiSyncPauseToTime(Account account, String authority, long pauseTimeMillis) {
    }

    public static void setMiSyncResume(Account account, String authority) {
    }

    public static void registerRestrictionCallback(IBinder callback) {
    }

    public static void unregisterRestrictionCallback(IBinder callback) {
    }
}
