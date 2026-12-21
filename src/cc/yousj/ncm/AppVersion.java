package cc.yousj.ncm;

import android.content.Context;
import android.content.pm.PackageInfo;

/** 版本号唯一来源：AndroidManifest 的 versionName/versionCode，界面与 UA 都读这里，升版只改 Manifest。 */
final class AppVersion {
    private static String name;
    private static int code = -1;

    private AppVersion() {}

    static synchronized String name(Context ctx) {
        if (name == null) load(ctx);
        return name;
    }

    static synchronized int code(Context ctx) {
        if (code < 0) load(ctx);
        return code;
    }

    /** 界面显示用，如 v1.6.1 */
    static String label(Context ctx) {
        return "v" + name(ctx);
    }

    /** 请求头用，如 YousjNCM/1.6.1 (yousj.cc) */
    static String userAgent(Context ctx) {
        return "YousjNCM/" + name(ctx) + " (yousj.cc)";
    }

    private static void load(Context ctx) {
        try {
            PackageInfo pi = ctx.getPackageManager()
                .getPackageInfo(ctx.getPackageName(), 0);
            name = pi.versionName != null ? pi.versionName : "";
            code = pi.versionCode;
        } catch (Exception e) {
            name = "";
            code = 0;
        }
    }
}
