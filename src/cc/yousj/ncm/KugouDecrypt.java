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
import java.util.Locale;
import java.util.Random;

/**
 * 酷狗加密音频（kgm / kgma / vpr / kgg）离线解密，自行实现。
 *
 * <p>实现依据（只参考公开的格式事实性规格，代码为本文件自写，未复制任何开源项目源码）：</p>
 * <ul>
 *   <li>Unlock Music 项目（um / ix64 unlock-music）公开的 KGM 头结构与版本划分：
 *       16 字节 magic、0x10 处小端音频偏移（通常 1024）、0x14 加密版本、
 *       0x18 密钥槽（key slot）、0x1C 自检数据、0x2C 文件密钥；
 *       v5 在 0x44 后带 audio_hash，需到本地 KGMusicV3.db 按 hash 查 eKey。</li>
 *   <li>同项目公开说明的密钥派生原理：v2 为槽密钥循环异或；
 *       v3 为槽密钥与文件密钥分别做 MD5 后按 2 字节一组逆序重排，
 *       再与位置折叠字节异或（细节见下方各方法注释）。</li>
 *   <li>AudioDecrypt、kgm-vpr-decoder 等项目公开的 magic 常量与
 *       “kgg/v5 依赖 KGMusicV3.db、无离线密钥”这一事实。</li>
 * </ul>
 *
 * <p>覆盖范围（如实说明）：</p>
 * <ul>
 *   <li>kgm / kgma / vpr 的加密版本 v2、v3（槽 1）：可离线解。</li>
 *   <li>扩展名是 kgg 但实际是 v2/v3 的文件：同样可离线解。</li>
 *   <li>v5（绝大多数 kgg、部分新版 kgm/kgma）：密钥不在文件里，
 *       存在酷狗客户端本地数据库 KGMusicV3.db 中，本类无法离线解，
 *       会抛带人话原因的异常，提示导入密钥库或降级客户端重下。</li>
 *   <li>v1/v4 等未见公开规格的版本：先用文件头自检数据尝试 v2/v3 两种
 *       已知密码，自检通过才解；不通过就明确报错，不假装能解。</li>
 * </ul>
 *
 * <p>只依赖 java.io / java.util（MD5 为本文件内自写实现），流式处理大文件。</p>
 */
public final class KugouDecrypt {

    private KugouDecrypt() {
    }

    // ---- 格式常量（公开规格中的 magic 与自检明文） ----

    private static final byte[] MAGIC_KGM = {
            0x7C, (byte) 0xD5, 0x32, (byte) 0xEB, (byte) 0x86, 0x02, 0x7F, 0x4B,
            (byte) 0xA8, (byte) 0xAF, (byte) 0xA6, (byte) 0x8E, 0x0F, (byte) 0xFF, (byte) 0x99, 0x14
    };
    private static final byte[] MAGIC_VPR = {
            0x05, 0x28, (byte) 0xBC, (byte) 0x96, (byte) 0xE9, (byte) 0xE4, 0x5A, 0x43,
            (byte) 0x91, (byte) 0xAA, (byte) 0xBD, (byte) 0xD0, 0x7A, (byte) 0xF5, 0x36, 0x31
    };
    /** 自检数据解密后应得到的明文（kgm）。 */
    private static final byte[] CHALLENGE_KGM = {
            0x38, (byte) 0x85, (byte) 0xED, (byte) 0x92, 0x79, 0x5F, (byte) 0xF8, 0x4C,
            (byte) 0xB3, 0x03, 0x61, 0x41, 0x16, (byte) 0xA0, 0x1D, 0x47
    };
    /** 自检数据解密后应得到的明文（vpr）。 */
    private static final byte[] CHALLENGE_VPR = {
            0x1D, 0x5A, 0x05, 0x34, 0x0C, 0x41, (byte) 0x8D, 0x42,
            (byte) 0x9C, (byte) 0x83, (byte) 0x92, 0x6C, (byte) 0xAE, 0x16, (byte) 0xFE, 0x56
    };
    /** 已知唯一的密钥槽（slot 1）的槽密钥，4 字节。 */
    private static final byte[] SLOT1_KEY = {0x6C, 0x2C, 0x2F, 0x27};

    private static final int HEADER_MIN = 0x3C;      // 至少要读到文件密钥末尾
    private static final int DEFAULT_AUDIO_OFFSET = 1024;
    private static final int BUFFER_SIZE = 64 * 1024;

    /**
     * 解密一个酷狗加密文件，流式写入 {@code out}。
     *
     * @param in  输入文件（.kgm/.kgma/.vpr/.kgg）
     * @param out 输出文件（父目录不存在会自动创建；失败时会删除半成品）
     * @return 解出音频的格式扩展名（按文件头嗅探，如 "flac"/"mp3"/"ogg"/"m4a"/"wav"，
     *         认不出来时返回 "bin"）
     * @throws Exception 失败原因均为人话说明（v5 缺密钥库、版本不支持、文件损坏等）
     */
    public static String decrypt(File in, File out) throws Exception {
        if (in == null || out == null) {
            throw new Exception("输入或输出文件为空");
        }
        if (!in.isFile()) {
            throw new Exception("找不到要解密的文件：" + in.getName());
        }
        if (in.getCanonicalFile().equals(out.getCanonicalFile())) {
            throw new Exception("输出文件不能和原文件是同一个");
        }

        byte[] head = new byte[HEADER_MIN];
        int headLen;
        try (InputStream fis = new FileInputStream(in)) {
            headLen = readFully(fis, head);
        }
        if (headLen < HEADER_MIN) {
            throw new Exception("文件太小，不像是酷狗加密文件（" + in.getName() + "）");
        }

        boolean isKgm = startsWith(head, MAGIC_KGM);
        boolean isVpr = startsWith(head, MAGIC_VPR);
        if (!isKgm && !isVpr) {
            String name = in.getName().toLowerCase(Locale.ROOT);
            if (name.endsWith(".kgg") || name.contains(".kgg.")) {
                throw new Exception("这是酷狗新版 kgg 加密文件，密钥不在文件里，"
                        + "需要酷狗客户端本地的密钥库文件 KGMusicV3.db 才能解；"
                        + "没有密钥库的话，建议用旧版酷狗客户端重新下载成 kgm/kgma 再转换");
            }
            throw new Exception("不是酷狗加密文件（文件头对不上 kgm/vpr 标记）：" + in.getName());
        }

        long audioOffset = u32le(head, 0x10);
        int version = (int) u32le(head, 0x14);
        int slot = (int) u32le(head, 0x18);
        byte[] testData = Arrays.copyOfRange(head, 0x1C, 0x2C);
        byte[] fileKey = Arrays.copyOfRange(head, 0x2C, 0x3C);
        byte[] challenge = isVpr ? CHALLENGE_VPR : CHALLENGE_KGM;

        if (version == 5) {
            throw new Exception("这是酷狗 v5 加密文件（kgg/新版 kgm），密钥不在文件里，"
                    + "需要酷狗客户端本地的密钥库文件 KGMusicV3.db 才能解；"
                    + "没有密钥库的话，建议用旧版酷狗客户端重新下载成 kgm/kgma 再转换");
        }

        Cipher cipher = pickCipher(version, slot, fileKey, testData, challenge);

        if (audioOffset < HEADER_MIN || audioOffset >= in.length()) {
            // 头里偏移异常时，酷狗文件惯例是 1024 字节头，兜底用它
            if (in.length() > DEFAULT_AUDIO_OFFSET) {
                audioOffset = DEFAULT_AUDIO_OFFSET;
            } else {
                throw new Exception("文件头里的音频偏移不对，文件可能已损坏：" + in.getName());
            }
        }

        File parent = out.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.isDirectory()) {
            parent.mkdirs();
        }

        byte[] sniff = new byte[16];
        int sniffLen = 0;
        boolean ok = false;
        try (InputStream fis = new BufferedInputStream(new FileInputStream(in), BUFFER_SIZE);
             OutputStream fos = new BufferedOutputStream(new FileOutputStream(out), BUFFER_SIZE)) {
            skipFully(fis, audioOffset);
            byte[] buf = new byte[BUFFER_SIZE];
            long pos = 0;
            int n;
            while ((n = fis.read(buf)) > 0) {
                cipher.apply(buf, n, pos);
                if (sniffLen < sniff.length) {
                    int take = Math.min(sniff.length - sniffLen, n);
                    System.arraycopy(buf, 0, sniff, sniffLen, take);
                    sniffLen += take;
                }
                fos.write(buf, 0, n);
                pos += n;
            }
            if (pos == 0) {
                throw new Exception("文件里没有音频数据，文件可能已损坏：" + in.getName());
            }
            ok = true;
        } catch (Exception e) {
            if (!ok) {
                out.delete();
            }
            throw e;
        }
        return sniffFormat(sniff, sniffLen);
    }

    // ---- 密码选择与自检 ----

    private interface Cipher {
        void apply(byte[] buf, int len, long pos);
    }

    /**
     * 按版本选密码，并用头里的自检数据验证：自检数据解密后必须等于已知明文，
     * 否则说明版本/槽不对或文件损坏，直接报错，不产出垃圾音频。
     * 未知版本（v1/v4 等）依次试 v3、v2，自检通过才用。
     */
    private static Cipher pickCipher(int version, int slot, byte[] fileKey,
                                     byte[] testData, byte[] challenge) throws Exception {
        if (slot != 1 && (version == 2 || version == 3)) {
            throw new Exception("这个酷狗文件的密钥槽是 " + slot
                    + "，目前只知道槽 1 的密钥，暂时解不了；建议用旧版酷狗客户端重新下载再转换");
        }
        Cipher[] candidates;
        if (version == 2) {
            candidates = new Cipher[]{new V2Cipher()};
        } else if (version == 3) {
            candidates = new Cipher[]{new V3Cipher(fileKey)};
        } else {
            candidates = new Cipher[]{new V3Cipher(fileKey), new V2Cipher()};
        }
        for (Cipher c : candidates) {
            byte[] probe = testData.clone();
            c.apply(probe, probe.length, 0);
            if (Arrays.equals(probe, challenge)) {
                return c;
            }
        }
        if (version == 2 || version == 3) {
            throw new Exception("文件自检没通过，文件可能已损坏，或不是完整的酷狗加密文件");
        }
        throw new Exception("不支持的酷狗加密版本 v" + version
                + "，已知能离线解的只有 v2/v3；建议用旧版酷狗客户端重新下载成 kgm/kgma 再转换");
    }

    /** v2：与 4 字节槽密钥循环异或。 */
    private static final class V2Cipher implements Cipher {
        @Override
        public void apply(byte[] buf, int len, long pos) {
            for (int i = 0; i < len; i++) {
                buf[i] ^= SLOT1_KEY[(int) ((pos + i) & 3)];
            }
        }
    }

    /**
     * v3：槽盒 = 槽密钥 MD5 按 2 字节一组逆序重排（16 字节）；
     * 文件盒 = 文件密钥同样处理后尾部补 0x6B（17 字节）。
     * 每字节：先异或文件盒，再异或自身左移 4 位，再异或槽盒，最后异或位置的四字节折叠值。
     */
    private static final class V3Cipher implements Cipher {
        private final byte[] slotBox;
        private final byte[] fileBox; // 17 字节

        V3Cipher(byte[] fileKey) {
            slotBox = kugouHash(SLOT1_KEY);
            byte[] hashed = kugouHash(fileKey);
            fileBox = Arrays.copyOf(hashed, 17);
            fileBox[16] = 0x6B;
        }

        @Override
        public void apply(byte[] buf, int len, long pos) {
            for (int i = 0; i < len; i++) {
                long p = pos + i;
                int t = buf[i] & 0xFF;
                t ^= fileBox[(int) (p % 17)] & 0xFF;
                t ^= (t << 4) & 0xFF;
                t ^= slotBox[(int) (p & 15)] & 0xFF;
                t ^= (int) (p ^ (p >>> 8) ^ (p >>> 16) ^ (p >>> 24)) & 0xFF;
                buf[i] = (byte) t;
            }
        }
    }

    /** MD5 后按 2 字节一组逆序重排（酷狗的密钥派生方式）。 */
    private static byte[] kugouHash(byte[] data) {
        byte[] digest = md5(data);
        byte[] out = new byte[16];
        for (int i = 0; i < 8; i++) {
            out[i * 2] = digest[(7 - i) * 2];
            out[i * 2 + 1] = digest[(7 - i) * 2 + 1];
        }
        return out;
    }

    // ---- 自写 MD5（标准 RFC 1321，避免引入 java.security 之外的依赖） ----

    private static final int[] MD5_S = {
            7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22, 7, 12, 17, 22,
            5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20, 5, 9, 14, 20,
            4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23, 4, 11, 16, 23,
            6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21, 6, 10, 15, 21
    };
    private static final int[] MD5_K = new int[64];

    static {
        for (int i = 0; i < 64; i++) {
            MD5_K[i] = (int) (long) (Math.abs(Math.sin(i + 1)) * 4294967296.0);
        }
    }

    private static byte[] md5(byte[] msg) {
        int origLen = msg.length;
        int paddedLen = ((origLen + 8) / 64 + 1) * 64;
        byte[] m = new byte[paddedLen];
        System.arraycopy(msg, 0, m, 0, origLen);
        m[origLen] = (byte) 0x80;
        long bitLen = (long) origLen * 8;
        for (int i = 0; i < 8; i++) {
            m[paddedLen - 8 + i] = (byte) (bitLen >>> (8 * i));
        }
        int a0 = 0x67452301, b0 = 0xEFCDAB89, c0 = 0x98BADCFE, d0 = 0x10325476;
        int[] w = new int[16];
        for (int block = 0; block < paddedLen; block += 64) {
            for (int i = 0; i < 16; i++) {
                int o = block + i * 4;
                w[i] = (m[o] & 0xFF) | ((m[o + 1] & 0xFF) << 8)
                        | ((m[o + 2] & 0xFF) << 16) | ((m[o + 3] & 0xFF) << 24);
            }
            int a = a0, b = b0, c = c0, d = d0;
            for (int i = 0; i < 64; i++) {
                int f, g;
                if (i < 16) {
                    f = (b & c) | (~b & d);
                    g = i;
                } else if (i < 32) {
                    f = (d & b) | (~d & c);
                    g = (5 * i + 1) & 15;
                } else if (i < 48) {
                    f = b ^ c ^ d;
                    g = (3 * i + 5) & 15;
                } else {
                    f = c ^ (b | ~d);
                    g = (7 * i) & 15;
                }
                int tmp = d;
                d = c;
                c = b;
                int sum = a + f + MD5_K[i] + w[g];
                b = b + Integer.rotateLeft(sum, MD5_S[i]);
                a = tmp;
            }
            a0 += a;
            b0 += b;
            c0 += c;
            d0 += d;
        }
        byte[] out = new byte[16];
        int[] state = {a0, b0, c0, d0};
        for (int i = 0; i < 4; i++) {
            for (int j = 0; j < 4; j++) {
                out[i * 4 + j] = (byte) (state[i] >>> (8 * j));
            }
        }
        return out;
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
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
    }

    private static int readFully(InputStream in, byte[] buf) throws IOException {
        int total = 0;
        while (total < buf.length) {
            int n = in.read(buf, total, buf.length - total);
            if (n < 0) {
                break;
            }
            total += n;
        }
        return total;
    }

    private static void skipFully(InputStream in, long bytes) throws IOException {
        long left = bytes;
        while (left > 0) {
            long skipped = in.skip(left);
            if (skipped <= 0) {
                if (in.read() < 0) {
                    break;
                }
                skipped = 1;
            }
            left -= skipped;
        }
    }

    /** 按解出内容的文件头嗅探音频格式。 */
    private static String sniffFormat(byte[] h, int len) {
        if (len >= 4 && h[0] == 'f' && h[1] == 'L' && h[2] == 'a' && h[3] == 'C') {
            return "flac";
        }
        if (len >= 3 && h[0] == 'I' && h[1] == 'D' && h[2] == '3') {
            return "mp3";
        }
        if (len >= 2 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xE0) == 0xE0) {
            int layer = (h[1] >> 1) & 3;
            return layer == 0 ? "aac" : "mp3"; // ADTS 的 layer 位为 0
        }
        if (len >= 4 && h[0] == 'O' && h[1] == 'g' && h[2] == 'g' && h[3] == 'S') {
            return "ogg";
        }
        if (len >= 12 && h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F'
                && h[8] == 'W' && h[9] == 'A' && h[10] == 'V' && h[11] == 'E') {
            return "wav";
        }
        if (len >= 8 && h[4] == 'f' && h[5] == 't' && h[6] == 'y' && h[7] == 'p') {
            return "m4a";
        }
        if (len >= 4 && h[0] == 'M' && h[1] == 'A' && h[2] == 'C' && h[3] == ' ') {
            return "ape";
        }
        if (len >= 4 && h[0] == 'D' && h[1] == 'S' && h[2] == 'D' && h[3] == ' ') {
            return "dsf";
        }
        // WMA/ASF 头 GUID 前 4 字节
        if (len >= 4 && (h[0] & 0xFF) == 0x30 && (h[1] & 0xFF) == 0x26
                && (h[2] & 0xFF) == 0xB2 && (h[3] & 0xFF) == 0x75) {
            return "wma";
        }
        return "bin";
    }

    // =====================================================================
    // 自测：按公开规格自己构造加密样本（加密为解密的逆运算），验证往返。
    // 运行：javac KugouDecrypt.java && java cc.yousj.ncm.KugouDecrypt
    // =====================================================================

    public static void main(String[] args) throws Exception {
        File dir = new File(System.getProperty("java.io.tmpdir"), "kugou-decrypt-test");
        dir.mkdirs();
        int passed = 0, total = 0;
        Random rnd = new Random(42);

        // MD5 已知向量：MD5("abc") = 900150983cd24fb0d6963f7d28e17f72
        total++;
        String abc = toHex(md5(new byte[]{'a', 'b', 'c'}));
        check("md5(abc)", "900150983cd24fb0d6963f7d28e17f72".equals(abc), abc);
        passed++;

        // v3 kgm + FLAC（跨 64K 缓冲与位置折叠边界）
        total++;
        byte[] plainFlac = fakeAudio("fLaC", 200_000, rnd);
        File f1 = writeSample(dir, "t_v3.kgm", MAGIC_KGM, CHALLENGE_KGM, 3, 1, plainFlac, rnd);
        passed += roundTrip(dir, f1, plainFlac, "flac", "v3 kgm/flac 200KB");

        // v3 kgma + MP3(ID3)
        total++;
        byte[] plainMp3 = fakeAudio("ID3", 50_000, rnd);
        File f2 = writeSample(dir, "t_v3.kgma", MAGIC_KGM, CHALLENGE_KGM, 3, 1, plainMp3, rnd);
        passed += roundTrip(dir, f2, plainMp3, "mp3", "v3 kgma/mp3");

        // v2 vpr + OGG
        total++;
        byte[] plainOgg = fakeAudio("OggS", 30_000, rnd);
        File f3 = writeSample(dir, "t_v2.vpr", MAGIC_VPR, CHALLENGE_VPR, 2, 1, plainOgg, rnd);
        passed += roundTrip(dir, f3, plainOgg, "ogg", "v2 vpr/ogg");

        // v3 vpr + MP3 帧头
        total++;
        byte[] plainFrame = fakeAudioBytes(new byte[]{(byte) 0xFF, (byte) 0xFB}, 10_000, rnd);
        File f4 = writeSample(dir, "t_v3.vpr", MAGIC_VPR, CHALLENGE_VPR, 3, 1, plainFrame, rnd);
        passed += roundTrip(dir, f4, plainFrame, "mp3", "v3 vpr/mp3帧");

        // kgg 扩展名但实际 v3 -> 可离线解
        total++;
        File f5 = writeSample(dir, "t_v3.kgg", MAGIC_KGM, CHALLENGE_KGM, 3, 1, plainFlac, rnd);
        passed += roundTrip(dir, f5, plainFlac, "flac", "kgg扩展名/v3内容");

        // 未知版本 v4 但密码与 v3 相同 -> 自检兜底通过才解
        total++;
        File f6 = writeSample(dir, "t_v4.kgm", MAGIC_KGM, CHALLENGE_KGM, 4, 1, plainMp3, rnd);
        passed += roundTrip(dir, f6, plainMp3, "mp3", "v4标签/v3密码兜底");

        // v5 kgg -> 必须抛需密钥库的异常，且不留半成品
        total++;
        File f7 = writeSample(dir, "t_v5.kgg", MAGIC_KGM, CHALLENGE_KGM, 5, -1, plainFlac, rnd);
        passed += expectFail(dir, f7, "KGMusicV3.db", "v5 kgg 需密钥库提示");

        // 无 magic 的 .kgg -> 需密钥库提示
        total++;
        File f8 = new File(dir, "t_nomagic.kgg");
        writeBytes(f8, fakeAudio("XXXX", 2048, rnd));
        passed += expectFail(dir, f8, "KGMusicV3.db", "无magic kgg 提示");

        // 自检数据被破坏 -> 报错不产出
        total++;
        File f9 = writeSample(dir, "t_broken.kgm", MAGIC_KGM, CHALLENGE_KGM, 3, 1, plainMp3, rnd);
        byte[] broken = readBytes(f9);
        broken[0x1C] ^= 0x55;
        writeBytes(f9, broken);
        passed += expectFail(dir, f9, "自检", "自检破坏报错");

        // 未知槽 -> 报错
        total++;
        File f10 = writeSample(dir, "t_slot9.kgm", MAGIC_KGM, CHALLENGE_KGM, 3, 9, plainMp3, rnd);
        passed += expectFail(dir, f10, "密钥槽", "未知槽报错");

        System.out.println("RESULT " + passed + "/" + total + " passed");
        if (passed != total) {
            System.exit(1);
        }
    }

    // ---- 自测辅助：加密（逆运算）构造样本 ----

    private static byte[] encryptV2(byte[] plain) {
        byte[] out = plain.clone();
        new V2Cipher().apply(out, out.length, 0); // 异或自逆
        return out;
    }

    private static byte[] encryptV3(byte[] plain, byte[] fileKey) {
        byte[] slotBox = kugouHash(SLOT1_KEY);
        byte[] fileBox = Arrays.copyOf(kugouHash(fileKey), 17);
        fileBox[16] = 0x6B;
        byte[] out = new byte[plain.length];
        for (int i = 0; i < plain.length; i++) {
            int t2 = (plain[i] & 0xFF) ^ (slotBox[i & 15] & 0xFF)
                    ^ ((i ^ (i >>> 8) ^ (i >>> 16) ^ (i >>> 24)) & 0xFF);
            // t2 = t1 ^ ((t1 & 0xF) << 4)：低半字节不变，高半字节 = t2高 ^ t2低
            int t1 = (t2 & 0x0F) | (((t2 >> 4) ^ (t2 & 0x0F)) << 4);
            out[i] = (byte) (t1 ^ (fileBox[i % 17] & 0xFF));
        }
        return out;
    }

    private static File writeSample(File dir, String name, byte[] magic, byte[] challenge,
                                    int version, int slot, byte[] plain, Random rnd)
            throws IOException {
        byte[] fileKey = new byte[16];
        rnd.nextBytes(fileKey);
        byte[] header = new byte[DEFAULT_AUDIO_OFFSET];
        System.arraycopy(magic, 0, header, 0, 16);
        putU32le(header, 0x10, DEFAULT_AUDIO_OFFSET);
        putU32le(header, 0x14, version);
        putU32le(header, 0x18, slot);
        byte[] testData = version == 2 ? encryptV2(challenge) : encryptV3(challenge, fileKey);
        System.arraycopy(testData, 0, header, 0x1C, 16);
        System.arraycopy(fileKey, 0, header, 0x2C, 16);
        byte[] cipherText = version == 2 ? encryptV2(plain) : encryptV3(plain, fileKey);
        File f = new File(dir, name);
        try (OutputStream os = new BufferedOutputStream(new FileOutputStream(f))) {
            os.write(header);
            os.write(cipherText);
        }
        return f;
    }

    private static int roundTrip(File dir, File in, byte[] plain, String wantFmt, String label)
            throws Exception {
        File out = new File(dir, in.getName() + ".out");
        String fmt = decrypt(in, out);
        byte[] got = readBytes(out);
        boolean ok = fmt.equals(wantFmt) && Arrays.equals(got, plain);
        check(label, ok, "fmt=" + fmt + " bytes=" + got.length + "/" + plain.length
                + " equal=" + Arrays.equals(got, plain));
        return ok ? 1 : 0;
    }

    private static int expectFail(File dir, File in, String keyword, String label) {
        File out = new File(dir, in.getName() + ".out");
        out.delete();
        try {
            String fmt = decrypt(in, out);
            check(label, false, "不该成功却返回了 " + fmt);
            return 0;
        } catch (Exception e) {
            boolean ok = e.getMessage() != null && e.getMessage().contains(keyword)
                    && !out.exists();
            check(label, ok, "异常: " + e.getMessage());
            return ok ? 1 : 0;
        }
    }

    private static void check(String label, boolean ok, String detail) {
        System.out.println((ok ? "PASS " : "FAIL ") + label + " | " + detail);
        if (!ok) {
            throw new AssertionError(label + ": " + detail);
        }
    }

    private static byte[] fakeAudio(String magic, int len, Random rnd) {
        byte[] m = new byte[magic.length()];
        for (int i = 0; i < magic.length(); i++) {
            m[i] = (byte) magic.charAt(i);
        }
        return fakeAudioBytes(m, len, rnd);
    }

    private static byte[] fakeAudioBytes(byte[] magic, int len, Random rnd) {
        byte[] b = new byte[len];
        rnd.nextBytes(b);
        System.arraycopy(magic, 0, b, 0, magic.length);
        return b;
    }

    private static void putU32le(byte[] b, int off, int v) {
        b[off] = (byte) v;
        b[off + 1] = (byte) (v >>> 8);
        b[off + 2] = (byte) (v >>> 16);
        b[off + 3] = (byte) (v >>> 24);
    }

    private static String toHex(byte[] b) {
        StringBuilder sb = new StringBuilder();
        for (byte x : b) {
            sb.append(String.format("%02x", x));
        }
        return sb.toString();
    }

    private static byte[] readBytes(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) f.length()];
            int total = readFully(in, buf);
            return Arrays.copyOf(buf, total);
        }
    }

    private static void writeBytes(File f, byte[] data) throws IOException {
        try (OutputStream os = new FileOutputStream(f)) {
            os.write(data);
        }
    }
}
