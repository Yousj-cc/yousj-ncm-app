package cc.yousj.ncm;

import android.content.Context;

import java.io.BufferedReader;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 网易云 Audio Vivid 三维声（av3a）本地解码，v1.6.0 起内置，不再弹窗赶人。
 *
 * 解码器本体是自家 Rust 代码（av3a-dec/，静态链接 arm64 可执行文件，
 * 以 lib/arm64-v8a/libav3adec.so 形式随 APK 分发，运行时从 nativeLibraryDir
 * 直接 exec）。熵解码逻辑是读了 FFmpeg 未合并 PR #25207（Peter Ross，
 * avs3adec.c）的实现思路后用自己的代码重写的，出处说清，不冒充纯自研；
 * 神经网络权重表转录自公开标准 T/AI 109.3-2023 附录 B（assets 里
 * av3a-tables.zip，约 96KB，首次使用解到 filesDir）。
 * v5 质量（真文件 They Don't Care About Us 实测）：60-90 秒频带差 0.79
 * 个百分点、包络相关 0.9996；沙箱 4 线程整首约 60 秒，手机多核同量级。
 * 输出 44.1kHz 16bit 立体声 WAV。
 */
final class Av3aDecoder {
    private Av3aDecoder() {}

    interface Progress { void onProgress(int pct, String msg); }

    private static final String TABLES_VER = "av3a-tables-v5";

    static synchronized File ensureTables(Context ctx) throws Exception {
        File dir = new File(ctx.getFilesDir(), TABLES_VER);
        File marker = new File(dir, ".ok");
        if (marker.exists()) return dir;
        File tmp = new File(ctx.getFilesDir(), TABLES_VER + ".tmp");
        deleteRec(tmp);
        if (!tmp.mkdirs()) throw new Exception("三维声权重表解压失败：建不了目录");
        try (InputStream in = ctx.getAssets().open("av3a-tables.zip");
             ZipInputStream zin = new ZipInputStream(in)) {
            ZipEntry e;
            byte[] buf = new byte[65536];
            while ((e = zin.getNextEntry()) != null) {
                String name = e.getName();
                // zip 内是 av3a-tables/...，剥掉第一层
                int slash = name.indexOf('/');
                if (slash >= 0) name = name.substring(slash + 1);
                if (name.isEmpty() || name.contains("..")) continue;
                File out = new File(tmp, name);
                if (e.isDirectory()) { out.mkdirs(); continue; }
                File parent = out.getParentFile();
                if (parent != null) parent.mkdirs();
                try (FileOutputStream fos = new FileOutputStream(out)) {
                    int n;
                    while ((n = zin.read(buf)) > 0) fos.write(buf, 0, n);
                }
            }
        }
        deleteRec(dir);
        if (!tmp.renameTo(dir)) throw new Exception("三维声权重表解压失败：改名失败");
        try (FileOutputStream fos = new FileOutputStream(marker)) { fos.write(1); }
        return dir;
    }

    private static void deleteRec(File f) {
        if (f == null || !f.exists()) return;
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteRec(k);
        f.delete();
    }

    /** av3a MP4 文件 -> 立体声 WAV。失败抛人话 Exception。 */
    static void decode(Context ctx, File inAv3a, File outWav, Progress cb) throws Exception {
        File tables = ensureTables(ctx);
        String exe = new File(ctx.getApplicationInfo().nativeLibraryDir, "libav3adec.so")
            .getAbsolutePath();
        if (!new File(exe).exists())
            throw new Exception("三维声解码器没装好（libav3adec.so 不在），重装 App 试试");
        int threads = Math.max(2, Math.min(8, Runtime.getRuntime().availableProcessors()));
        ProcessBuilder pb = new ProcessBuilder(exe, inAv3a.getAbsolutePath(),
            "999999", String.valueOf(threads));
        pb.environment().put("AV3A_DATA_DIR", tables.getAbsolutePath());
        pb.environment().put("AV3A_OUT_WAV", outWav.getAbsolutePath());
        pb.redirectErrorStream(true);
        Process p = pb.start();
        String lastLine = "";
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(p.getInputStream(), "UTF-8"))) {
            String line;
            while ((line = br.readLine()) != null) {
                lastLine = line;
                if (cb != null && line.startsWith("progress ")) {
                    // progress done/total elapsed=..s
                    try {
                        String[] parts = line.split("[ /]");
                        int done = Integer.parseInt(parts[1]);
                        int total = Integer.parseInt(parts[2]);
                        if (total > 0) cb.onProgress(done * 100 / total,
                            "三维声解码中 " + (done * 100 / total) + "%");
                    } catch (Exception ignored) {}
                }
            }
        }
        int code = p.waitFor();
        if (code != 0 || !outWav.exists() || outWav.length() < 4096) {
            outWav.delete();
            throw new Exception("三维声解码失败（退出码 " + code + "）"
                + (lastLine.isEmpty() ? "" : "：" + lastLine));
        }
    }
}
