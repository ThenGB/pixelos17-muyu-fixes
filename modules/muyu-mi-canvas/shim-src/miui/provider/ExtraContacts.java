package miui.provider;

import android.net.Uri;

public class ExtraContacts {
    public static class AccountSyncState {
        public static final Uri CONTENT_URI = Uri.parse("content://com.android.contacts/account_sync_state");
    }
}
