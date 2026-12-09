package miui.app;

import android.accounts.Account;
import android.content.ContentResolver;

public class RemoveDuplicateContacts {
    public interface RemoveDuplicateContactsListener {
        void onBegin(int total);
        void onProgress(int progress);
        void onEnd(boolean success);
    }
    public static int remove(Account[] accounts, ContentResolver cr, RemoveDuplicateContactsListener l, boolean auto) {
        if (l != null) { l.onBegin(0); l.onEnd(true); }
        return 0;
    }
    public static void removeGroups(Account account, ContentResolver cr) {}
}
