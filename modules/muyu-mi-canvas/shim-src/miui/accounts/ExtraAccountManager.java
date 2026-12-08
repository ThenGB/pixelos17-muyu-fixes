package miui.accounts;

import android.accounts.Account;
import android.accounts.AccountManager;
import android.content.Context;

public class ExtraAccountManager {
    public static final String XIAOMI_ACCOUNT_TYPE = "com.xiaomi";
    public static final String LOGIN_ACCOUNTS_PRE_CHANGED_ACTION =
            "android.accounts.LOGIN_ACCOUNTS_PRE_CHANGED";
    public static final String LOGIN_ACCOUNTS_POST_CHANGED_ACTION =
            "android.accounts.LOGIN_ACCOUNTS_POST_CHANGED";
    public static final String EXTRA_ACCOUNT = "extra_account";
    public static final String EXTRA_UPDATE_TYPE = "extra_update_type";
    public static final int TYPE_REMOVE = 1;
    public static final int TYPE_ADD = 2;

    public static Account getXiaomiAccount(Context context) {
        if (context == null) return null;
        try {
            AccountManager am = AccountManager.get(context);
            if (am == null) return null;
            Account[] accounts = am.getAccountsByType(XIAOMI_ACCOUNT_TYPE);
            return (accounts != null && accounts.length > 0) ? accounts[0] : null;
        } catch (Throwable t) {
            return null;
        }
    }
}
