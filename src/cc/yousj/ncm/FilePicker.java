package cc.yousj.ncm;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.net.Uri;
import android.os.Build;
import android.provider.DocumentsContract;
import android.widget.Toast;

import java.util.List;

/**
 * 文件选择：优先拉起手机系统自带的文件管理器（小米澎湃/HyperOS、华为、荣耀、
 * OPPO、vivo、三星等厂商管理器），不要一上来就是 Android 原生 SAF 选择器。
 *
 * 尝试顺序（选文件）：
 *   1. ACTION_GET_CONTENT + setPackage(厂商管理器包名)，逐个 resolveActivity，
 *      能解析到哪个就拉起哪个（厂商管理器普遍支持 GET_CONTENT 选文件回传 Uri）
 *   2. ACTION_OPEN_DOCUMENT + setPackage(厂商管理器包名)，同样逐个试
 *   3. 都拉不起 -> 回退原生 SAF（ACTION_OPEN_DOCUMENT），并 Toast 人话提示
 *
 * 尝试顺序（选目录）：
 *   1. ACTION_OPEN_DOCUMENT_TREE + setPackage(厂商管理器包名)，逐个试
 *   2. ACTION_GET_CONTENT type=vnd.android.document/directory + 厂商包名，逐个试
 *   3. 都拉不起 -> 回退原生 SAF 目录树，并 Toast 人话提示
 *
 * 注意：厂商管理器回传的 Uri 可能是 content:// 也可能是 file://，
 * 读取侧（ContentResolver.openInputStream / queryName 兜底）两种都能处理。
 */
final class FilePicker {
    private FilePicker() {}

    // 厂商系统文件管理器包名（按常见机型顺序；resolveActivity 逐个试，装了哪个用哪个）
    static final String[] VENDOR_MANAGERS = {
        "com.miui.globalFileexplorer", // 小米澎湃/HyperOS 全球版文件管理
        "com.android.fileexplorer",    // 小米 MIUI 文件管理
        "com.miui.fileexplorer",       // 小米旧版
        "com.huawei.hidisk",           // 华为文件管理
        "com.huawei.filemanager",      // 华为旧版
        "com.hihonor.hidisk",          // 荣耀文件管理
        "com.hihonor.filemanager",     // 荣耀旧版
        "com.coloros.filemanager",     // OPPO ColorOS 文件管理
        "com.oppo.filemanager",        // OPPO 旧版
        "com.vivo.filemanager",        // vivo 文件管理
        "com.bbk.filemanager",         // vivo 旧版
        "com.sec.android.app.myfiles", // 三星 My Files
        "com.oneplus.filemanager",     // 一加文件管理
        "com.realme.filemanager",      // realme 文件管理
        "com.transsion.filemanager",   // 传音文件管理
        "com.letv.android.filemanager",// 乐视文件管理
        "com.meizu.filemanager",       // 魅族文件管理
        "com.lenovo.FileBrowser",      // 联想文件管理
        "com.asus.filemanager",        // 华硕文件管理
        "com.sonyericsson.organizer",  // 索尼文件管理
        "com.lge.filemanager",         // LG 文件管理
        "com.htc.filemanager",         // HTC 文件管理
        "com.motorola.filemanager",    // 摩托罗拉文件管理
    };

    private static boolean canResolve(Activity act, Intent it) {
        try {
            List<ResolveInfo> list = act.getPackageManager().queryIntentActivities(it, 0);
            return list != null && !list.isEmpty();
        } catch (Exception e) {
            return false;
        }
    }

    /** 选文件：优先厂商系统文件管理器，回退原生 SAF。mimeTypes 可为 null。 */
    static void pickFiles(Activity act, int reqCode, String[] mimeTypes) {
        // 1) ACTION_GET_CONTENT 指定厂商管理器
        for (String pkg : VENDOR_MANAGERS) {
            Intent it = new Intent(Intent.ACTION_GET_CONTENT);
            it.addCategory(Intent.CATEGORY_OPENABLE);
            it.setType("*/*");
            if (mimeTypes != null) it.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes);
            it.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            it.setPackage(pkg);
            if (canResolve(act, it)) {
                try {
                    act.startActivityForResult(it, reqCode);
                    return;
                } catch (Exception ignored) { /* 拉起失败继续试下一个 */ }
            }
        }
        // 2) ACTION_OPEN_DOCUMENT 指定厂商管理器
        for (String pkg : VENDOR_MANAGERS) {
            Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            it.addCategory(Intent.CATEGORY_OPENABLE);
            it.setType("*/*");
            if (mimeTypes != null) it.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes);
            it.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            it.setPackage(pkg);
            if (canResolve(act, it)) {
                try {
                    act.startActivityForResult(it, reqCode);
                    return;
                } catch (Exception ignored) { }
            }
        }
        // 3) 回退原生 SAF
        Toast.makeText(act, "没找到系统文件管理器，用系统选择器选文件", Toast.LENGTH_SHORT).show();
        Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        it.addCategory(Intent.CATEGORY_OPENABLE);
        it.setType("*/*");
        if (mimeTypes != null) it.putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes);
        it.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try { act.startActivityForResult(it, reqCode); }
        catch (Exception e) { Toast.makeText(act, "打不开文件选择器", Toast.LENGTH_LONG).show(); }
    }

    /**
     * 选目录：优先厂商系统文件管理器，回退原生 SAF 目录树。
     * initialDocId 非空时（如 primary:Download/netease/cloudmusic/Music）
     * 回退 SAF 时直达该目录。
     */
    static void pickDirectory(Activity act, int reqCode, boolean write, String initialDocId) {
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
            | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
            | (write ? Intent.FLAG_GRANT_WRITE_URI_PERMISSION : 0);
        // 1) ACTION_OPEN_DOCUMENT_TREE 指定厂商管理器
        for (String pkg : VENDOR_MANAGERS) {
            Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
            it.addFlags(flags);
            it.setPackage(pkg);
            if (canResolve(act, it)) {
                try {
                    act.startActivityForResult(it, reqCode);
                    return;
                } catch (Exception ignored) { }
            }
        }
        // 2) ACTION_GET_CONTENT 目录类型指定厂商管理器
        for (String pkg : VENDOR_MANAGERS) {
            Intent it = new Intent(Intent.ACTION_GET_CONTENT);
            it.addCategory(Intent.CATEGORY_OPENABLE);
            it.setType("vnd.android.document/directory");
            it.addFlags(flags);
            it.setPackage(pkg);
            if (canResolve(act, it)) {
                try {
                    act.startActivityForResult(it, reqCode);
                    return;
                } catch (Exception ignored) { }
            }
        }
        // 3) 回退原生 SAF 目录树
        Toast.makeText(act, "系统文件管理器不支持选目录，用系统选择器选目录", Toast.LENGTH_SHORT).show();
        Intent it = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        it.addFlags(flags);
        if (initialDocId != null && Build.VERSION.SDK_INT >= 26) {
            try {
                Uri initial = DocumentsContract.buildDocumentUri(
                    "com.android.externalstorage.documents", initialDocId);
                it.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial);
            } catch (Exception ignored) { }
        }
        try { act.startActivityForResult(it, reqCode); }
        catch (Exception e) { Toast.makeText(act, "打不开目录选择", Toast.LENGTH_LONG).show(); }
    }
}
