package miui.provider;

import android.net.Uri;

public class ExtraTelephony {
    public static class FirewallLog {
        public static final Uri CONTENT_URI = Uri.parse("content://antispam/log");
    }
    public static class Phonelist {
        public static final Uri CONTENT_URI = Uri.parse("content://antispam/phonelist");
        public static final Uri CONTENT_URI_SYNCED_COUNT = Uri.parse("content://antispam/phonelist_synced_count");
        public static final Uri CONTENT_URI_UNSYNCED_COUNT = Uri.parse("content://antispam/phonelist_unsynced_count");
    }
    public static class PrivateAddresses {
        public static final Uri CONTENT_URI = Uri.parse("content://sms/private_addresses");
    }
    public static class SimCards {
        public static final Uri CONTENT_URI = Uri.parse("content://sms/sim_cards");
    }
}
