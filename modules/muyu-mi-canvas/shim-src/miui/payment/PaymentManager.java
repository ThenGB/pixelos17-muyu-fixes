package miui.payment;

import android.os.Bundle;

public class PaymentManager {
    public interface PaymentListener {
        void onSuccess(String paymentId, Bundle result);
        void onFailed(String paymentId, int code, String message, Bundle result);
    }
}
