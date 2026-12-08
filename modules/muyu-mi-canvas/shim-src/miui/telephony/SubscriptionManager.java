package miui.telephony;

public class SubscriptionManager {
    public static final int INVALID_SLOT_ID = -1;
    public static final int INVALID_SUBSCRIPTION_ID = -1;
    public static final String SLOT_KEY = "slot_id";
    private static final SubscriptionManager INSTANCE = new SubscriptionManager();

    public static SubscriptionManager getDefault() {
        return INSTANCE;
    }

    public int getDefaultSlotId() {
        return 0;
    }

    public int getSlotIdForSubscription(int subId) {
        return INVALID_SLOT_ID;
    }

    public int getSubscriptionIdForSlot(int slotId) {
        return INVALID_SUBSCRIPTION_ID;
    }
}
