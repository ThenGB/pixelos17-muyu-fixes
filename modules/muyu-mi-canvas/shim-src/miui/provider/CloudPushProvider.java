package miui.provider;

public class CloudPushProvider {
    public static class Watermark {
        public String mName;
        public long mValue;
        public String mType;

        public Watermark(String name, long value, String type) {
            this.mName = name;
            this.mValue = value;
            this.mType = type;
        }
    }
}
