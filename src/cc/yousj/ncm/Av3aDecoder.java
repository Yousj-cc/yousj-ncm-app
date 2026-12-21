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
 * 个百分点、包络相关 0.9996；v1.6.6 优化后沙箱整首约 38 秒（1.5 核限额）、首段 1.5 秒音频约 0.4 秒出，手机多核流式先播。
 * 输出 44.1kHz 16bit 立体声 WAV。
 */
final class Av3aDecoder {
    private Av3aDecoder() {}

    interface Progress { void onProgress(int pct, String msg); }

    /** 流式就绪回调：WAV 已解出约 6 秒、文件还在继续长，播放器可先开播。 */
    interface StreamReady { void onReady(File partWav); }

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

    /**
     * av3a -> 立体声 WAV，按内容哈希缓存（播放/转换共用，解过一次
     * 再播/再转不重解）。v1.6.6 起解码器流式写 WAV：header 全长先写、
     * PCM 边解边追加，解出约 6 秒就回调 onReady 让播放器先出声，
     * 不用整首解完（旧版整首解完才播，手机上几分钟、还会被加载
     * 看门狗判超时，这就是「三维声播不了」）。
     * 返回缓存里的完整 WAV 文件。
     */
    static File decodeToCache(Context ctx, File inAv3a, Progress cb,
                              StreamReady ready) throws Exception {
        File dir = new File(ctx.getCacheDir(), "av3a-cache");
        if (!dir.exists()) dir.mkdirs();
        String hash = sha256Hex(inAv3a);
        File wav = new File(dir, hash + ".wav");
        if (isCompleteWav(wav)) {
            wav.setLastModified(System.currentTimeMillis());
            if (cb != null) cb.onProgress(100, "三维声已缓存，直接用");
            return wav;
        }
        File part = new File(dir, hash + ".part");
        part.delete();
        decodeProcess(ctx, inAv3a, part, cb, ready);
        if (!isCompleteWav(part)) {
            part.delete();
            throw new Exception("三维声解码没解完整，点重试");
        }
        wav.delete();
        if (!part.renameTo(wav)) {
            // 播放器正开着 .part 时 rename 一般没问题；不行就拷贝
            copyFile(part, wav);
            part.delete();
        }
        pruneCache(dir, wav);
        return wav;
    }

    /** av3a MP4 文件 -> 立体声 WAV 写到 out（走缓存）。 */
    static void decode(Context ctx, File inAv3a, File outWav, Progress cb) throws Exception {
        File cached = decodeToCache(ctx, inAv3a, cb, null);
        if (!cached.getAbsolutePath().equals(outWav.getAbsolutePath()))
            copyFile(cached, outWav);
    }

    private static void decodeProcess(Context ctx, File inAv3a, File outWav,
                                      Progress cb, StreamReady ready) throws Exception {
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
        boolean readyFired = false;
        // 约 6 秒立体声 44.1kHz 16bit = 6*44100*4 字节，先出声再说
        final long readyBytes = 44 + 6L * 44100 * 4;
        try (BufferedReader br = new BufferedReader(
                new InputStreamReader(p.getInputStream(), "UTF-8"))) {
            String line;
            while ((line = br.readLine()) != null) {
                lastLine = line;
                if (line.startsWith("progress ")) {
                    if (!readyFired && ready != null && outWav.length() >= readyBytes) {
                        readyFired = true;
                        try { ready.onReady(outWav); } catch (Exception ignored) {}
                    }
                    if (cb != null) {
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
        }
        int code = p.waitFor();
        if (code != 0 || !outWav.exists() || outWav.length() < 4096) {
            outWav.delete();
            throw new Exception("三维声解码失败（退出码 " + code + "）"
                + (lastLine.isEmpty() ? "" : "：" + lastLine));
        }
    }

    /** WAV header 里声明的数据长度与文件实际长度一致才算解完整。 */
    static boolean isCompleteWav(File f) {
        try {
            if (f == null || !f.exists() || f.length() < 44) return false;
            byte[] h = new byte[44];
            try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
                int n = 0;
                while (n < 44) {
                    int r = in.read(h, n, 44 - n);
                    if (r <= 0) return false;
                    n += r;
                }
            }
            if (h[0] != 'R' || h[1] != 'I' || h[2] != 'F' || h[3] != 'F') return false;
            long dataLen = (h[40] & 0xffL) | ((h[41] & 0xffL) << 8)
                | ((h[42] & 0xffL) << 16) | ((h[43] & 0xffL) << 24);
            return f.length() >= 44 + dataLen;
        } catch (Exception e) { return false; }
    }

    /** 已解出的毫秒数（流式播放 seek 护栏用），读不到返回 0。 */
    static long decodedMs(File partWav) {
        long len = partWav == null ? 0 : partWav.length();
        if (len <= 44) return 0;
        return (len - 44) * 1000L / (44100L * 4);
    }

    private static String sha256Hex(File f) throws Exception {
        java.security.MessageDigest md = java.security.MessageDigest.getInstance("SHA-256");
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            byte[] buf = new byte[262144];
            int n;
            while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder sb = new StringBuilder();
        for (byte b : md.digest()) sb.append(String.format("%02x", b));
        return sb.toString();
    }

    private static void copyFile(File a, File b) throws Exception {
        try (java.io.FileInputStream in = new java.io.FileInputStream(a);
             FileOutputStream os = new FileOutputStream(b)) {
            byte[] buf = new byte[262144];
            int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
    }

    /** 缓存只留最近 6 首 / 约 400MB，老的删掉。 */
    private static void pruneCache(File dir, File keep) {
        try {
            File[] fs = dir.listFiles((d, name) -> name.endsWith(".wav"));
            if (fs == null) return;
            java.util.Arrays.sort(fs, (a, b) ->
                Long.compare(b.lastModified(), a.lastModified()));
            long total = 0;
            for (int i = 0; i < fs.length; i++) {
                total += fs[i].length();
                if ((i >= 6 || total > 400L * 1024 * 1024)
                        && !fs[i].getAbsolutePath().equals(keep.getAbsolutePath()))
                    fs[i].delete();
            }
        } catch (Exception ignored) {}
    }

}
