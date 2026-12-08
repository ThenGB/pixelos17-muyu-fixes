package miui.telephony;

public class TelephonyManager {
    private static final TelephonyManager INSTANCE = new TelephonyManager();

    public static TelephonyManager getDefault() {
        return INSTANCE;
    }

    public String getSimOperatorNameForSlot(int slotId) {
        return "";
    }

    public String getSmallDeviceId() {
        return "";
    }

    public String getDeviceId() {
        return "";
    }

    public String getMiuiDeviceId() {
        return "";
    }

    public int getPhoneCount() {
        return 0;
    }
}
