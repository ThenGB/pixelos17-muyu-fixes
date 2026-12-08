package com.miui.aiengine.common.cloud;
public class GetDownloadFileUrlFailedStatParam {
    public final String modelName;
    public final int errorCode;
    public final String errorMsg;
    public final String extra;
    public GetDownloadFileUrlFailedStatParam(String m, int c, String msg, String e) {
        modelName = m; errorCode = c; errorMsg = msg; extra = e;
    }
    public static GetDownloadFileUrlFailedStatParam createGetDownloadFileUrlFailedStatParam(String a, int b, String c, String d) {
        return new GetDownloadFileUrlFailedStatParam(a, b, c, d);
    }
}
