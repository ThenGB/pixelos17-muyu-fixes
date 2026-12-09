package android.content;

public class MiSyncStatusInfo {
    public int currentSyncState;
    public int lastPendingReason = -1;
    public String lastResultMessage = "";
    public long lastStateChangeElapsed;
    public long lastSyncDuration;
    public long pendingStartElapsed;
    public long syncStartElapsed;
}
