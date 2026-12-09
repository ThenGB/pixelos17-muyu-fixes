package miui.telephony;

public class PhoneNumberUtils {
    public static String maskPhoneNumber(String number, int type) {
        return number != null ? number : "";
    }
    public static class PhoneNumber {
        private final String raw;
        private PhoneNumber(String s) { this.raw = s != null ? s : ""; }
        public static PhoneNumber parse(CharSequence cs) {
            return new PhoneNumber(cs != null ? cs.toString() : "");
        }
        public boolean isNormalMobileNumber() {
            return raw.length() >= 7;
        }
    }
}
