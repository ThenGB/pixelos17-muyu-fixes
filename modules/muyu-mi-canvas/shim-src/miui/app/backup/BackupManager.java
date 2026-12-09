package miui.app.backup;

import android.content.Context;

public class BackupManager {
    private static final BackupManager INSTANCE = new BackupManager();
    public static BackupManager getBackupManager(Context ctx) { return INSTANCE; }
    public boolean getDataFileInfo(String path, boolean checksum, IGetFileInfoCallback cb) { return false; }
    public boolean listDataDir(String path, long since, int limit, IListDirCallback cb) { return false; }
    public boolean transferData(String a, String b, String c, String d, int e, boolean f, boolean g, int h, boolean i, ITransferDataCallback cb) { return false; }
}
