package cc.yousj.ncm;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.Arrays;
import java.util.Random;

/**
 * 酷我音乐 .kwm 加密文件解密（纯 Java，仅 java.io / java.util，流式处理大文件）。
 *
 * <p>实现说明（出处如实交代）：本文件的代码为自行编写，未复制任何开源项目源码；
 * 但 kwm 是酷我私有格式，文件头布局与内置常量无法凭空推导，算法原理参考了公开的
 * 格式说明，主要有：
 * <ul>
 *   <li>unlock-music / um-react 项目公开的 KWMv2 头解析说明
 *       （git.um-react.app/um/um-react，提交 32dbed45「feat: add KWMv2 support」）：
 *       magic、加密版本号、rid、quality 字段的偏移与含义，以及 v2 需要外部 ekey
 *       （按 {@code rid-quality} 查酷我客户端 MMKV 里的 sec_ekey）的事实。</li>
 *   <li>jiangyalin/ncm-or-kgma-to-flac 的 decrypt/kwm.js 公开说明（DeepWiki 汇总页
 *       deepwiki.com/jiangyalin/ncm-or-kgma-to-flac/4.3-kwm-format-(kuwo-music)）：
 *       v1 的 1024 字节头、0x18 处 8 字节文件 key、32 字节 XOR mask 的生成原理
 *       与内置常量字符串。davidxuang/MusicDecrypto 亦在其 README 中声明 kwm 支持
 *       参考 unlock-music，与上述说明一致。</li>
 * </ul>
 * 除上述格式事实（偏移、magic、常量）外，流式解密、格式嗅探、异常处理与自测
 * 均为本文件自研实现。
 *
 * <p>覆盖范围：
 * <ul>
 *   <li>KWM v1（版本号字段为 1，或旧文件该字段为 0）：密钥就在文件头里，
 *       可完全离线解密，本类支持。</li>
 *   <li>KWM v2（版本号字段为 2）：音频密钥不在文件里，必须从酷我客户端的
 *       MMKV 密钥库按 {@code sec_ekey#<rid>-<quality>} 取 ekey 再走 QMCv2
 *       密钥解密，单靠 kwm 文件本身解不了。本类识别后抛明确异常，不假装能解。</li>
 *   <li>版本号为其它值：未知变体，抛明确异常。</li>
 * </ul>
 *
 * <p>文件布局（v1）：
 * <pre>
 *   0x00-0x0F  magic "yeelion-kuwo-tme"（16 字节）
 *   0x10-0x13  加密版本号 uint32 小端（1=v1，2=v2；旧文件可能为 0，按 v1 处理）
 *   0x18-0x1F  文件 key，uint64 小端；v2 时低 32 位为歌曲 rid
 *   0x30-0x3F  quality 字符串（NUL 结尾，如 "20900kmflac"，v2 查密钥用）
 *   0x400 起   加密音频数据，逐字节与 32 字节 mask 循环异或
 * </pre>
 * mask 生成：把文件 key 按无符号十进制转成字符串，循环重复补齐到 32 字符
 * （超过则截断），再与内置 32 字符常量逐字符异或。
 */
public final class KuwoDecrypt {

    private static final byte[] MAGIC = {
            'y', 'e', 'e', 'l', 'i', 'o', 'n', '-', 'k', 'u', 'w', 'o', '-', 't', 'm', 'e'
    };

    /** kwm 内置常量（格式事实，见类注释出处），与文件 key 派生串异或得到 mask。 */
    private static final String BUILTIN_KEY = "MoOtOiTvINGwd2E6n0E1i7L5t2IoOoNk";

    private static final int HEADER_LEN = 0x400;
    private static final int MASK_LEN = 32;
    private static final int CHUNK = 64 * 1024;

    /** ASF/WMA 文件头 GUID。 */
    private static final byte[] ASF_GUID = {
            0x30, 0x26, (byte) 0xB2, 0x75, (byte) 0x8E, 0x66, (byte) 0xCF, 0x11,
            (byte) 0xA6, (byte) 0xD9, 0x00, (byte) 0xAA, 0x00, 0x62, (byte) 0xCE, 0x6C
    };

    private KuwoDecrypt() {
    }

    /**
     * 解密一个 .kwm 文件，流式写入 {@code out}（大文件不整载入内存）。
     *
     * @param in  输入 .kwm 文件
     * @param out 输出文件（父目录不存在时自动创建；解密失败时不留下半成品）
     * @return 解出音频的格式扩展名（小写，不带点），按解密后文件头嗅探，
     *         如 "flac"、"mp3"、"wma"、"ogg"、"m4a"、"aac"、"wav"
     * @throws Exception 文件不存在/不是 kwm/已损坏/为需要外部密钥的 v2 变体等，
     *                   异常消息为人话原因，可直接展示给用户
     */
    public static String decrypt(File in, File out) throws Exception {
        if (in == null || out == null) {
            throw new Exception("酷我 kwm 解密失败：输入或输出文件为空");
        }
        if (!in.isFile()) {
            throw new Exception("酷我 kwm 解密失败：找不到输入文件 " + in.getPath());
        }
        if (in.getCanonicalPath().equals(out.getCanonicalPath())) {
            throw new Exception("酷我 kwm 解密失败：输出文件不能和输入文件是同一个");
        }
        if (in.length() <= HEADER_LEN) {
            throw new Exception("酷我 kwm 解密失败：文件太小（" + in.length()
                    + " 字节），连 1024 字节文件头都不完整，文件可能已损坏或下载不完整");
        }

        boolean outCreated = false;
        try (InputStream raw = new BufferedInputStream(new FileInputStream(in))) {
            byte[] header = new byte[HEADER_LEN];
            readFully(raw, header, "文件头");

            if (!startsWith(header, MAGIC)) {
                throw new Exception("这不是酷我 kwm 加密文件（文件头标识不匹配），"
                        + "可能选错了文件，或文件已损坏");
            }

            long encVersion = u32le(header, 0x10);
            if (encVersion == 2) {
                throw new Exception(v2Message(header));
            }
            if (encVersion != 0 && encVersion != 1) {
                throw new Exception("暂不支持这个酷我 kwm 变体：加密版本号为 " + encVersion
                        + "，本工具只支持 v1（离线可解）并能识别 v2；"
                        + "请确认文件来自酷我音乐客户端且未损坏");
            }

            byte[] mask = buildMask(u64le(header, 0x18));

            // 先解第一块并嗅探格式，确认是真音频再创建输出文件，
            // 避免解出垃圾还报成功、或失败时留半成品。
            byte[] buf = new byte[CHUNK];
            int first = raw.read(buf);
            if (first <= 0) {
                throw new Exception("酷我 kwm 解密失败：文件头之后没有音频数据，文件可能已损坏");
            }
            xor(buf, 0, first, mask, 0);
            String ext = sniff(buf, first);
            if (ext == null) {
                throw new Exception("酷我 kwm 解密失败：解密后认不出音频格式（文件头 "
                        + hexPrefix(buf, Math.min(first, 8)) + "），"
                        + "文件可能已损坏，或不是 v1 加密变体");
            }

            File parent = out.getAbsoluteFile().getParentFile();
            if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
                throw new Exception("酷我 kwm 解密失败：无法创建输出目录 " + parent.getPath());
            }

            long pos = first;
            try (OutputStream os = new BufferedOutputStream(new FileOutputStream(out))) {
                outCreated = true;
                os.write(buf, 0, first);
                int n;
                while ((n = raw.read(buf)) > 0) {
                    xor(buf, 0, n, mask, pos);
                    os.write(buf, 0, n);
                    pos += n;
                }
            }
            return ext;
        } catch (Exception e) {
            if (outCreated) {
                // 失败不留半成品，免得被当成解好的歌
                //noinspection ResultOfMethodCallIgnored
                out.delete();
            }
            if (e instanceof IOException) {
                throw new Exception("酷我 kwm 解密失败：读写文件出错（" + e.getMessage() + "）", e);
            }
            throw e;
        }
    }

    /** v2 变体的提示文案：说清为什么解不了、缺什么。 */
    private static String v2Message(byte[] header) {
        long rid = u32le(header, 0x18);
        String quality = asciiZ(header, 0x30, 0x10);
        StringBuilder sb = new StringBuilder();
        sb.append("这是酷我 kwm v2 加密文件，单靠文件本身解不了：")
                .append("它的音频密钥不在文件里，必须从下载这首歌的那台设备上的酷我音乐客户端")
                .append("密钥库（MMKV）里取出对应 ekey 才能解密");
        if (quality.length() > 0) {
            sb.append("（本文件需要的密钥标识为 sec_ekey#")
                    .append(rid).append('-').append(quality).append('）');
        }
        sb.append("。请在原设备上用酷我客户端重新下载为普通格式，")
                .append("或先导出客户端密钥库再用支持导入密钥的工具解密");
        return sb.toString();
    }

    /** 由文件 key 生成 32 字节 XOR mask（原理见类注释）。 */
    private static byte[] buildMask(long fileKey) {
        String digits = Long.toUnsignedString(fileKey);
        byte[] mask = new byte[MASK_LEN];
        for (int i = 0; i < MASK_LEN; i++) {
            char c = digits.charAt(i % digits.length());
            mask[i] = (byte) (BUILTIN_KEY.charAt(i) ^ c);
        }
        return mask;
    }

    private static void xor(byte[] buf, int off, int len, byte[] mask, long streamPos) {
        int m = (int) (streamPos & (MASK_LEN - 1));
        for (int i = off; i < off + len; i++) {
            buf[i] ^= mask[m];
            m = (m + 1) & (MASK_LEN - 1);
        }
    }

    /**
     * 按解密后文件头嗅探音频格式，认不出返回 null。
     * 覆盖 kwm 实际可能内含的 flac/mp3/wma/ogg/m4a/aac/wav/ape。
     */
    private static String sniff(byte[] b, int len) {
        if (len >= 4 && b[0] == 'f' && b[1] == 'L' && b[2] == 'a' && b[3] == 'C') {
            return "flac";
        }
        if (len >= 16 && startsWith(b, ASF_GUID)) {
            return "wma";
        }
        if (len >= 4 && b[0] == 'O' && b[1] == 'g' && b[2] == 'g' && b[3] == 'S') {
            return "ogg";
        }
        if (len >= 12 && b[0] == 'R' && b[1] == 'I' && b[2] == 'F' && b[3] == 'F'
                && b[8] == 'W' && b[9] == 'A' && b[10] == 'V' && b[11] == 'E') {
            return "wav";
        }
        if (len >= 8 && b[4] == 'f' && b[5] == 't' && b[6] == 'y' && b[7] == 'p') {
            // MP4 系容器：酷我场景下基本是 m4a（AAC/ALAC 音频）
            return "m4a";
        }
        if (len >= 4 && b[0] == 'M' && b[1] == 'A' && b[2] == 'C' && b[3] == ' ') {
            return "ape";
        }
        if (len >= 3 && b[0] == 'I' && b[1] == 'D' && b[2] == '3') {
            return "mp3";
        }
        if (len >= 2 && (b[0] & 0xFF) == 0xFF && (b[1] & 0xE0) == 0xE0) {
            int layer = (b[1] >> 1) & 0x3;
            if (layer == 0) {
                return "aac"; // ADTS
            }
            return "mp3"; // MPEG 音频帧同步头
        }
        return null;
    }

    // ---- 小工具 ----

    private static boolean startsWith(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }

    private static long u32le(byte[] b, int off) {
        return (b[off] & 0xFFL)
                | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16)
                | ((b[off + 3] & 0xFFL) << 24);
    }

    private static long u64le(byte[] b, int off) {
        long v = 0;
        for (int i = 7; i >= 0; i--) {
            v = (v << 8) | (b[off + i] & 0xFFL);
        }
        return v;
    }

    /** 读 NUL 结尾的 ASCII 串，非可打印字符即截断。 */
    private static String asciiZ(byte[] b, int off, int maxLen) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < maxLen && off + i < b.length; i++) {
            int c = b[off + i] & 0xFF;
            if (c < 0x21 || c > 0x7E) {
                break;
            }
            sb.append((char) c);
        }
        return sb.toString();
    }

    private static String hexPrefix(byte[] b, int len) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < len; i++) {
            if (i > 0) {
                sb.append(' ');
            }
            sb.append(Character.forDigit((b[i] >> 4) & 0xF, 16));
            sb.append(Character.forDigit(b[i] & 0xF, 16));
        }
        return sb.toString();
    }

    private static void readFully(InputStream in, byte[] buf, String what) throws Exception {
        int got = 0;
        while (got < buf.length) {
            int n = in.read(buf, got, buf.length - got);
            if (n < 0) {
                throw new Exception("酷我 kwm 解密失败：" + what + "不完整，文件可能已损坏或下载不完整");
            }
            got += n;
        }
    }

    // ================= 自测（仅 main 使用，App 里不会调用） =================
    // 按类注释的格式规格自己构造加密样本再解回，验证往返一致与异常提示。
    // 加密侧的 mask 计算在这里独立重写一份，不复用 decrypt 内部方法，
    // 免得两边错成一样还测出通过。

    public static void main(String[] args) throws Exception {
        File dir = new File(System.getProperty("java.io.tmpdir"),
                "kwm-selftest-" + System.currentTimeMillis());
        if (!dir.mkdirs()) {
            throw new Exception("无法创建自测目录 " + dir);
        }
        int passed = 0;
        try {
            // 1) FLAC 大文件往返（>3 个流式分块，验证分块边界 mask 对齐）
            byte[] flac = fakeAudio(new byte[]{'f', 'L', 'a', 'C'}, 200_003, 42L);
            passed += roundTrip(dir, "flac", flac, 1, 0x0123456789ABCDEFL, "flac");

            // 2) MP3（ID3 头）往返，版本号字段为 0 的旧文件
            byte[] mp3 = fakeAudio(new byte[]{'I', 'D', '3', 3, 0}, 50_000, 7L);
            passed += roundTrip(dir, "mp3", mp3, 0, 38525528L, "mp3");

            // 3) WMA（ASF GUID）往返，key 为全 0xFF（无符号十进制最长 20 位）
            byte[] wma = fakeAudio(ASF_GUID.clone(), 4096, 9L);
            passed += roundTrip(dir, "wma", wma, 1, -1L, "wma");

            // 4) MP3 帧同步头（无 ID3）嗅探
            byte[] mp3raw = fakeAudio(new byte[]{(byte) 0xFF, (byte) 0xFB, (byte) 0x90, 0}, 8192, 11L);
            passed += roundTrip(dir, "mp3raw", mp3raw, 1, 123456789L, "mp3");

            // 5) v2 变体：应抛明确异常且不产生输出文件
            File v2 = new File(dir, "v2.kwm");
            writeKwm(v2, flac, 2, 38525528L, "20900kmflac");
            File v2out = new File(dir, "v2.out");
            passed += expectFail("v2 需外部密钥", v2, v2out, "sec_ekey#38525528-20900kmflac");

            // 6) 未知版本号
            File v9 = new File(dir, "v9.kwm");
            writeKwm(v9, flac, 9, 1L, "");
            passed += expectFail("未知版本号", v9, new File(dir, "v9.out"), "版本号为 9");

            // 7) 不是 kwm（magic 不对）
            File bad = new File(dir, "bad.kwm");
            writeKwm(bad, flac, 1, 1L, "");
            byte[] rawBad = readAll(bad);
            rawBad[0] = 'X';
            writeAll(bad, rawBad);
            passed += expectFail("magic 不匹配", bad, new File(dir, "bad.out"), "不是酷我 kwm");

            // 8) 截断文件（只有半个头）
            File trunc = new File(dir, "trunc.kwm");
            writeAll(trunc, Arrays.copyOf(readAll(v2), 512));
            passed += expectFail("截断文件", trunc, new File(dir, "trunc.out"), "文件太小");

            // 9) 解密后认不出格式（音频区是随机垃圾）→ 报错且不留输出
            byte[] junk = fakeAudio(new byte[]{1, 2, 3, 4}, 8192, 13L);
            File junkF = new File(dir, "junk.kwm");
            writeKwm(junkF, junk, 1, 777L, "");
            passed += expectFail("解密后格式未知", junkF, new File(dir, "junk.out"), "认不出音频格式");

            System.out.println("ALL PASS: " + passed + "/9");
        } finally {
            File[] fs = dir.listFiles();
            if (fs != null) {
                for (File f : fs) {
                    //noinspection ResultOfMethodCallIgnored
                    f.delete();
                }
            }
            //noinspection ResultOfMethodCallIgnored
            dir.delete();
        }
    }

    private static int roundTrip(File dir, String name, byte[] plain, int version,
                                 long fileKey, String expectExt) throws Exception {
        File kwm = new File(dir, name + ".kwm");
        File out = new File(dir, name + ".out");
        writeKwm(kwm, plain, version, fileKey, "");
        String ext = decrypt(kwm, out);
        byte[] back = readAll(out);
        if (!expectExt.equals(ext)) {
            throw new Exception("FAIL " + name + ": 嗅探格式=" + ext + " 期望=" + expectExt);
        }
        if (!Arrays.equals(plain, back)) {
            throw new Exception("FAIL " + name + ": 解回内容与原文不一致，长度 "
                    + back.length + " vs " + plain.length);
        }
        System.out.println("PASS roundtrip " + name + " ext=" + ext + " bytes=" + plain.length);
        return 1;
    }

    private static int expectFail(String name, File kwm, File out, String msgPart) throws Exception {
        try {
            String ext = decrypt(kwm, out);
            throw new Exception("FAIL " + name + ": 本应失败却解出了 " + ext);
        } catch (Exception e) {
            if (e.getMessage() == null || !e.getMessage().contains(msgPart)) {
                throw new Exception("FAIL " + name + ": 异常文案不含「" + msgPart
                        + "」，实际：" + e.getMessage());
            }
            if (out.exists()) {
                throw new Exception("FAIL " + name + ": 失败后仍留下输出文件");
            }
            System.out.println("PASS expect-fail " + name + " -> " + e.getMessage());
            return 1;
        }
    }

    /** 按规格构造 kwm 样本：1024 字节头 + mask 异或后的音频。 */
    private static void writeKwm(File f, byte[] plain, int version, long fileKey,
                                 String quality) throws IOException {
        byte[] header = new byte[HEADER_LEN];
        System.arraycopy(MAGIC, 0, header, 0, MAGIC.length);
        putU32le(header, 0x10, version);
        putU64le(header, 0x18, fileKey);
        for (int i = 0; i < quality.length() && i < 0x10; i++) {
            header[0x30 + i] = (byte) quality.charAt(i);
        }
        // 独立重写的 mask 计算（与 decrypt 内部实现互为校验）
        String digits = Long.toUnsignedString(fileKey);
        StringBuilder repeated = new StringBuilder();
        while (repeated.length() < MASK_LEN) {
            repeated.append(digits);
        }
        byte[] mask = new byte[MASK_LEN];
        for (int i = 0; i < MASK_LEN; i++) {
            mask[i] = (byte) (BUILTIN_KEY.charAt(i) ^ repeated.charAt(i));
        }
        try (OutputStream os = new BufferedOutputStream(new FileOutputStream(f))) {
            os.write(header);
            byte[] enc = new byte[plain.length];
            for (int i = 0; i < plain.length; i++) {
                enc[i] = (byte) (plain[i] ^ mask[i % MASK_LEN]);
            }
            os.write(enc);
        }
    }

    private static byte[] fakeAudio(byte[] head, int len, long seed) {
        byte[] data = new byte[len];
        new Random(seed).nextBytes(data);
        System.arraycopy(head, 0, data, 0, head.length);
        return data;
    }

    private static void putU32le(byte[] b, int off, long v) {
        for (int i = 0; i < 4; i++) {
            b[off + i] = (byte) (v >> (8 * i));
        }
    }

    private static void putU64le(byte[] b, int off, long v) {
        for (int i = 0; i < 8; i++) {
            b[off + i] = (byte) (v >> (8 * i));
        }
    }

    private static byte[] readAll(File f) throws IOException {
        byte[] data = new byte[(int) f.length()];
        try (InputStream in = new FileInputStream(f)) {
            int got = 0;
            while (got < data.length) {
                int n = in.read(data, got, data.length - got);
                if (n < 0) {
                    break;
                }
                got += n;
            }
        }
        return data;
    }

    private static void writeAll(File f, byte[] data) throws IOException {
        try (OutputStream os = new FileOutputStream(f)) {
            os.write(data);
        }
    }
}
