package cc.yousj.ncm;

import android.content.Context;
import android.net.Uri;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Locale;

/**
 * 各平台加密音乐格式的统一入口（v1.6.0）：网易云 ncm（含三维声 av3a）、
 * QQ音乐 mflac/mgg/qmc/tkm、酷狗 kgm/kgma/vpr/kgg、酷我 kwm。
 * 解密逻辑全部自己实现（各 *Decrypt.java 文件头写了参考的公开格式说明），
 * 不搬开源项目代码；解不了的新版（QQ MusicEx 无内嵌密钥、酷狗 kgg 需
 * 本地密钥库、酷我 kwm v2 需客户端 ekey）由各解密类抛人话异常如实提示。
 */
final class EncryptedAudio {
    private EncryptedAudio() {}

    static String extOf(String name) {
        if (name == null) return "";
        String n = name.toLowerCase(Locale.ROOT);
        int i = n.lastIndexOf('.');
        return i > 0 ? n.substring(i + 1) : "";
    }

    static boolean isQq(String ext) {
        switch (ext) {
            case "mflac": case "mflac0": case "mflac1": case "mflac2": case "mflaca":
            case "mflach": case "mflacl": case "mflacm":
            case "mgg": case "mgg0": case "mgg1": case "mgg2": case "mgga":
            case "mggh": case "mggl": case "mggm": case "mmp4":
            case "qmcflac": case "qmcogg": case "qmc0": case "qmc2": case "qmc3":
            case "qmc4": case "qmc6": case "qmc8": case "tkm":
            case "bkcmp3": case "bkcm4a": case "bkcflac": case "bkcwav":
            case "bkcape": case "bkcogg": case "bkcwma":
                return true;
            default: return false;
        }
    }

    static boolean isKugou(String ext) {
        switch (ext) {
            case "kgm": case "kgma": case "vpr": case "kgg":
                return true;
            default: return false;
        }
    }

    static boolean isKuwo(String ext) { return "kwm".equals(ext); }

    /** 加密格式（不含 ncm，ncm 走原有专用流）。 */
    static boolean isEncrypted(String name) {
        String e = extOf(name);
        return isQq(e) || isKugou(e) || isKuwo(e);
    }

    static String platformName(String name) {
        String e = extOf(name);
        if (isQq(e)) return "QQ音乐";
        if (isKugou(e)) return "酷狗";
        if (isKuwo(e)) return "酷我";
        if ("ncm".equals(e)) return "网易云";
        return "";
    }

    /**
     * 把加密文件解密成普通音频文件写到 out，返回内芯格式（flac/mp3/ogg/wav…）。
     * ncm 内芯是三维声 av3a 时直接本地解码成 wav；裸 av3a m4a 同理。
     * metaOut 非空时回填 ncm 元信息（title/artist/cover/durationMs）。
     */
    /** 本线程最近一次 decryptAny 的内芯是不是三维声 av3a。 */
    static final ThreadLocal<Boolean> lastWasAv3a = new ThreadLocal<>();

    static String decryptAny(Context ctx, Uri uri, String name, File out,
                             MainActivity.Ncm.Meta[] metaOut,
                             Av3aDecoder.Progress cb) throws Exception {
        return decryptAny(ctx, uri, name, out, metaOut, cb, null);
    }

    static String decryptAny(Context ctx, Uri uri, String name, File out,
                             MainActivity.Ncm.Meta[] metaOut,
                             Av3aDecoder.Progress cb,
                             Av3aDecoder.StreamReady ready) throws Exception {
        lastWasAv3a.set(false);
        String ext = extOf(name);
        File tmpIn = new File(ctx.getCacheDir(), "enc_in_" + System.nanoTime() + ".bin");
        try {
            if ("ncm".equals(ext)) {
                MainActivity.Ncm.Result r;
                try (InputStream in = open(ctx, uri)) {
                    r = MainActivity.Ncm.decryptStreamToFile(in, tmpIn);
                }
                if (metaOut != null && metaOut.length > 0) metaOut[0] = r.meta;
                if ("av3a".equals(r.format)) {
                    lastWasAv3a.set(true);
                    if (cb != null) cb.onProgress(0, "三维声解码中 0%");
                    File wav = Av3aDecoder.decodeToCache(ctx, tmpIn, cb, ready);
                    copy(wav, out);
                    return "wav";
                }
                copy(tmpIn, out);
                return r.format == null || r.format.isEmpty() ? "mp3" : r.format;
            }
            // 其余格式解密类要随机访问，先落临时文件
            try (InputStream in = open(ctx, uri);
                 OutputStream os = new BufferedOutputStream(new FileOutputStream(tmpIn), 262144)) {
                byte[] buf = new byte[262144]; int n;
                while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
            }
            if (isQq(ext)) return QqDecrypt.decrypt(tmpIn, out);
            if (isKugou(ext)) return KugouDecrypt.decrypt(tmpIn, out);
            if (isKuwo(ext)) return KuwoDecrypt.decrypt(tmpIn, out);
            // 裸三维声 m4a/mp4
            byte[] head = new byte[1024 * 1024];
            int hn = 0;
            try (InputStream in = new FileInputStream(tmpIn)) {
                int n;
                while (hn < head.length && (n = in.read(head, hn, head.length - hn)) > 0) hn += n;
            }
            byte[] exact = hn == head.length ? head : java.util.Arrays.copyOf(head, hn);
            if ("av3a".equals(AudioCheck.sniff(exact))) {
                lastWasAv3a.set(true);
                if (cb != null) cb.onProgress(0, "三维声解码中 0%");
                File wav = Av3aDecoder.decodeToCache(ctx, tmpIn, cb, ready);
                copy(wav, out);
                return "wav";
            }
            throw new Exception("不是认识的加密格式：" + name);
        } finally {
            tmpIn.delete();
        }
    }

    private static InputStream open(Context ctx, Uri uri) throws Exception {
        InputStream in = "file".equals(uri.getScheme())
            ? new FileInputStream(new File(uri.getPath()))
            : ctx.getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("打不开文件");
        return in;
    }

    private static void copy(File a, File b) throws Exception {
        try (InputStream in = new FileInputStream(a);
             OutputStream os = new BufferedOutputStream(new FileOutputStream(b), 262144)) {
            byte[] buf = new byte[262144]; int n;
            while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
        }
    }
}
