package miui.provider;

import android.net.Uri;

public class Notes {
    public static class Note {
        public static final Uri CONTENT_URI = Uri.parse("content://notes/note");
        public static final Uri CONTENT_URI_FOR_SYNC_ADAPTER = Uri.parse("content://notes/note_for_sync_adapter");
    }
}
