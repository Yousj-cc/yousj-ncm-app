package cc.yousj.ncm;

import java.io.BufferedOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Base64;
import java.util.Locale;

/**
 * QQ 音乐加密音频（QMC 家族）离线解密，纯 Java 实现（仅 java.io / java.util，Android API 26+）。
 *
 * <p>本文件代码为自研实现，未复制任何开源项目源码。算法规格为公开的事实性格式说明，
 * 参考来源（仅核对 footer 结构、密钥派生与流密码参数等规格事实）：
 * <ul>
 *   <li>unlock-music 项目（um/cli，git.um-react.app/um/cli）公开的 QMC 格式说明与测试向量规格；</li>
 *   <li>bczhc/qmc-decode（GitHub）README 中 QTag / STag / 尾部长度等格式说明；</li>
 *   <li>TEA 算法本身（Needham &amp; Wheeler 1994，delta=0x9E3779B9，大端字序）。</li>
 * </ul>
 * 其中静态密钥表、EncV2 固定混淆键等是 QQ 音乐格式本身的常量数据，按规格写入。
 *
 * <p>覆盖范围：
 * <ul>
 *   <li>旧版静态密钥：qmc0/qmc2/qmc3/qmcflac/qmcogg/tkm 等整文件静态 XOR；</li>
 *   <li>内嵌 ekey：mflac/mgg（含 0/1/2/a/h/l/m 后缀变体）的 QTag footer、
 *       以及尾部「ekey + 小端长度」的旧式 footer，ekey 经腾讯 TEA 变体派生
 *       （含 "QQMusic EncV2,Key:" 二次封装），派生后按密钥长度走 Map（&le;300）或 RC4 变体（&gt;300）；</li>
 *   <li>解不了并明确报错：MusicEx footer（新版，无内嵌密钥）、STag footer（只有资源 id）——
 *       抛 {@link NeedKeyException}，提示需密钥库/ekey 或降级旧版客户端重下，不假装能解；
 *       若调用方已从密钥库拿到 ekey，可走 {@link #decryptWithEkey(File, File, String)}。</li>
 * </ul>
 */
public final class QqDecrypt {

    /** 文件本身没有内嵌密钥、必须外部提供 ekey 时抛此异常，message 可直接给用户看。 */
    public static final class NeedKeyException extends Exception {
        public NeedKeyException(String message) { super(message); }
    }

    private QqDecrypt() {}

    // ------------------------------------------------------------------ 识别

    private static final String[] QQ_EXTS = {
            "qmc0", "qmc2", "qmc3", "qmc4", "qmc6", "qmc8", "qmcflac", "qmcogg", "tkm",
            "mflac", "mflac0", "mflac1", "mflac2", "mflaca", "mflach", "mflacl", "mflacm",
            "mgg", "mgg0", "mgg1", "mgg2", "mgga", "mggh", "mggl", "mggm", "mmp4",
            "bkcmp3", "bkcm4a", "bkcflac", "bkcwav", "bkcape", "bkcogg", "bkcwma"
    };

    /**
     * 简单判断是不是 QQ 音乐加密文件：扩展名命中，或尾部带 QTag/STag/musicex 标记。
     * head/tail 可传 null；tail 建议传文件最后至少 16 字节。
     */
    public static boolean isQqFormat(String name, byte[] head, byte[] tail) {
        if (tail != null && tail.length >= 4) {
            String last4 = new String(tail, tail.length - 4, 4, StandardCharsets.US_ASCII);
            if ("QTag".equals(last4) || "STag".equals(last4)) return true;
            if (tail.length >= 8) {
                String last8 = new String(tail, tail.length - 8, 8, StandardCharsets.US_ASCII);
                if ("musicex\0".equals(last8)) return true;
            }
        }
        if (name == null) return false;
        String lower = name.toLowerCase(Locale.ROOT);
        int dot = lower.lastIndexOf('.');
        if (dot < 0 || dot == lower.length() - 1) return false;
        String ext = lower.substring(dot + 1);
        for (String e : QQ_EXTS) if (e.equals(ext)) return true;
        return false;
    }

    // ------------------------------------------------------------------ 入口

    /**
     * 解密 in 到 out（流式，大文件不整读内存），返回解出音频的扩展名（flac/ogg/mp3/m4a/wav/ape/wma）。
     * 失败抛 Exception，message 为人话原因；无内嵌密钥时抛 {@link NeedKeyException}。
     */
    public static String decrypt(File in, File out) throws Exception {
        return decryptInternal(in, out, null);
    }

    /** 已从 QQ 音乐密钥库等渠道拿到 ekey（Base64 文本）时用此入口，可解 MusicEx/STag 文件。 */
    public static String decryptWithEkey(File in, File out, String ekeyBase64) throws Exception {
        if (ekeyBase64 == null || ekeyBase64.trim().isEmpty())
            throw new NeedKeyException("没有提供 ekey，无法解密这个 QQ 音乐文件");
        return decryptInternal(in, out, ekeyBase64.trim());
    }

    private static String decryptInternal(File in, File out, String externalEkey) throws Exception {
        if (in == null || !in.isFile()) throw new Exception("输入文件不存在：" + in);
        long fileSize = in.length();
        if (fileSize < 16) throw new Exception("文件太小，不像是完整的 QQ 音乐加密文件（" + fileSize + " 字节）");

        try (RandomAccessFile raf = new RandomAccessFile(in, "r")) {
            byte[] last16 = readAt(raf, fileSize - 16, 16);
            String last4 = new String(last16, 12, 4, StandardCharsets.US_ASCII);
            String last8 = new String(last16, 8, 8, StandardCharsets.US_ASCII);

            long audioLen;
            byte[] derivedKey = null; // null = 静态密钥

            if ("musicex\0".equals(last8)) {
                long tagSize = u32le(last16, 0);
                long tagVersion = u32le(last16, 4);
                if (tagSize < 0xC0 || tagSize > fileSize)
                    throw new Exception("MusicEx 尾部标记损坏（tagSize=" + tagSize + "），文件可能不完整，请重新下载");
                audioLen = fileSize - tagSize;
                if (externalEkey == null) {
                    String mediaName = readMusicExMediaName(raf, fileSize - tagSize, tagSize);
                    throw new NeedKeyException("这是新版 QQ 音乐 MusicEx 文件"
                            + (mediaName.isEmpty() ? "" : "（" + mediaName + "）")
                            + "，文件里没有内嵌密钥，离线解不了。请导入 QQ 音乐密钥库/ekey 后再试，"
                            + "或用旧版 QQ 音乐客户端重新下载这首歌（旧版下载的文件带内嵌密钥，可直接解）");
                }
                if (tagVersion != 1)
                    throw new Exception("不支持的 MusicEx 版本 " + tagVersion + "，请更新 YousjNCM 后再试");
                derivedKey = deriveKey(externalEkey.getBytes(StandardCharsets.US_ASCII));
            } else if ("STag".equals(last4)) {
                // STag footer 只带资源 id，没有密钥；音频长度需按 meta 长度扣掉
                long metaLen = u32be(readAt(raf, fileSize - 8, 4), 0);
                if (metaLen <= 0 || metaLen > fileSize - 8)
                    throw new Exception("STag 尾部标记损坏，文件可能不完整，请重新下载");
                audioLen = fileSize - 8 - metaLen;
                if (externalEkey == null)
                    throw new NeedKeyException("这是 QQ 音乐 STag 文件，文件里只有资源编号、没有内嵌密钥，离线解不了。"
                            + "请导入 QQ 音乐密钥库/ekey 后再试，或用旧版 QQ 音乐客户端重新下载这首歌");
                derivedKey = deriveKey(externalEkey.getBytes(StandardCharsets.US_ASCII));
            } else if ("QTag".equals(last4)) {
                long metaLen = u32be(readAt(raf, fileSize - 8, 4), 0);
                if (metaLen <= 0 || metaLen > fileSize - 8 || metaLen > 1024 * 1024)
                    throw new Exception("QTag 尾部标记损坏，文件可能不完整，请重新下载");
                byte[] meta = readAt(raf, fileSize - 8 - metaLen, (int) metaLen);
                String metaText = new String(meta, StandardCharsets.US_ASCII);
                String[] parts = metaText.split(",", -1);
                if (parts.length < 1 || parts[0].trim().isEmpty())
                    throw new Exception("QTag 里没有可用的 ekey，文件可能损坏，请重新下载");
                audioLen = fileSize - 8 - metaLen;
                derivedKey = deriveKey(parts[0].trim().getBytes(StandardCharsets.US_ASCII));
            } else if (externalEkey != null) {
                audioLen = fileSize;
                derivedKey = deriveKey(externalEkey.getBytes(StandardCharsets.US_ASCII));
            } else {
                // 旧式 footer：尾部 4 字节小端 = ekey 文本长度；也可能是静态密钥文件（无 footer）
                long keyLen = u32le(last16, 12);
                byte[] key = null;
                long len = fileSize;
                if (keyLen > 0 && keyLen <= 0xFFFF && keyLen < fileSize - 4) {
                    byte[] rawKey = readAt(raf, fileSize - 4 - keyLen, (int) keyLen);
                    int end = rawKey.length;
                    while (end > 0 && rawKey[end - 1] == 0) end--;
                    rawKey = Arrays.copyOf(rawKey, end);
                    if (looksLikeBase64(rawKey)) {
                        try {
                            key = deriveKey(rawKey);
                            len = fileSize - 4 - keyLen;
                        } catch (Exception ignored) {
                            key = null; // 派生失败则按静态密钥整文件试
                        }
                    }
                }
                if (key != null) {
                    derivedKey = key;
                    audioLen = len;
                } else if (isNewStyleExt(in.getName())) {
                    throw new Exception("这个 mflac/mgg 文件尾部没有找到内嵌 ekey（可能已损坏或为新版无密钥文件），"
                            + "离线解不了。请重新下载，或导入 QQ 音乐密钥库/ekey 后再试");
                } else {
                    audioLen = fileSize; // 静态密钥
                }
            }

            if (audioLen <= 0) throw new Exception("音频数据长度异常，文件可能损坏，请重新下载");
            XorStream cipher = makeCipher(derivedKey);
            return streamDecrypt(raf, out, audioLen, cipher);
        }
    }

    private static boolean isNewStyleExt(String name) {
        String lower = name.toLowerCase(Locale.ROOT);
        return lower.contains(".mflac") || lower.contains(".mgg") || lower.endsWith(".mmp4");
    }

    private static boolean looksLikeBase64(byte[] b) {
        if (b.length < 16) return false;
        for (byte v : b) {
            char c = (char) (v & 0xFF);
            boolean ok = (c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9')
                    || c == '+' || c == '/' || c == '=' || c == '\r' || c == '\n';
            if (!ok) return false;
        }
        return true;
    }

    /** MusicEx tag 里 UTF-16LE 存的媒体文件名（偏移 0x48，最多 50 字符），读不到返回空串。 */
    private static String readMusicExMediaName(RandomAccessFile raf, long tagStart, long tagSize) {
        try {
            if (tagSize < 0x48 + 2) return "";
            int max = (int) Math.min(100, tagSize - 0x48);
            byte[] buf = readAt(raf, tagStart + 0x48, max);
            StringBuilder sb = new StringBuilder();
            for (int i = 0; i + 1 < buf.length; i += 2) {
                int c = (buf[i] & 0xFF) | ((buf[i + 1] & 0xFF) << 8);
                if (c == 0) break;
                sb.append((char) c);
            }
            return sb.toString().trim();
        } catch (Exception e) {
            return "";
        }
    }

    // ------------------------------------------------------------------ 流式解密 + 嗅探

    private interface XorStream {
        void apply(byte[] buf, int off, int len, long pos);
    }

    private static String streamDecrypt(RandomAccessFile raf, File out, long audioLen, XorStream cipher)
            throws Exception {
        raf.seek(0);
        byte[] buf = new byte[64 * 1024];
        int firstLen = (int) Math.min(buf.length, audioLen);
        raf.readFully(buf, 0, firstLen);
        cipher.apply(buf, 0, firstLen, 0);
        String ext = sniffExt(buf, firstLen);
        if (ext == null)
            throw new Exception("解密后不是可识别的音频（文件头对不上），可能密钥不对或文件损坏，请重新下载后再试");

        File parent = out.getAbsoluteFile().getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        long pos = 0;
        try (BufferedOutputStream bos = new BufferedOutputStream(new FileOutputStream(out))) {
            bos.write(buf, 0, firstLen);
            pos += firstLen;
            while (pos < audioLen) {
                int want = (int) Math.min(buf.length, audioLen - pos);
                raf.readFully(buf, 0, want);
                cipher.apply(buf, 0, want, pos);
                bos.write(buf, 0, want);
                pos += want;
            }
        } catch (IOException e) {
            // 写一半失败就删掉残文件，避免留下假成品
            try { out.delete(); } catch (Exception ignored) {}
            throw new Exception("写出解密文件失败：" + e.getMessage(), e);
        }
        return ext;
    }

    /** 按文件头嗅探音频格式，认不出返回 null。 */
    static String sniffExt(byte[] h, int len) {
        if (len >= 4 && h[0] == 'f' && h[1] == 'L' && h[2] == 'a' && h[3] == 'C') return "flac";
        if (len >= 4 && h[0] == 'O' && h[1] == 'g' && h[2] == 'g' && h[3] == 'S') return "ogg";
        if (len >= 3 && h[0] == 'I' && h[1] == 'D' && h[2] == '3') return "mp3";
        if (len >= 2 && (h[0] & 0xFF) == 0xFF && (h[1] & 0xE0) == 0xE0) return "mp3"; // MP3 帧同步
        if (len >= 8 && h[4] == 'f' && h[5] == 't' && h[6] == 'y' && h[7] == 'p') return "m4a";
        if (len >= 4 && h[0] == 'R' && h[1] == 'I' && h[2] == 'F' && h[3] == 'F') return "wav";
        if (len >= 4 && h[0] == 'M' && h[1] == 'A' && h[2] == 'C' && h[3] == ' ') return "ape";
        if (len >= 16 && (h[0] & 0xFF) == 0x30 && (h[1] & 0xFF) == 0x26 && (h[2] & 0xFF) == 0xB2
                && (h[3] & 0xFF) == 0x75) return "wma";
        return null;
    }

    // ------------------------------------------------------------------ 三种流密码（自研实现）

    private static XorStream makeCipher(byte[] derivedKey) {
        if (derivedKey == null || derivedKey.length == 0) return new StaticCipher();
        if (derivedKey.length > 300) return new Rc4VariantCipher(derivedKey);
        return new MapCipher(derivedKey);
    }

    /** 旧版静态密钥：位置折叠后查 256 字节静态表。 */
    private static final class StaticCipher implements XorStream {
        public void apply(byte[] buf, int off, int len, long pos) {
            for (int i = 0; i < len; i++) {
                long p = pos + i;
                if (p > 0x7FFF) p %= 0x7FFF;
                int idx = (int) ((p * p + 27) & 0xFF);
                buf[off + i] ^= STATIC_BOX[idx];
            }
        }
    }

    /** Map 模式：密钥字节按位置选出并做位旋转后 XOR。 */
    private static final class MapCipher implements XorStream {
        private final byte[] key;
        MapCipher(byte[] key) { this.key = key; }
        public void apply(byte[] buf, int off, int len, long pos) {
            int n = key.length;
            for (int i = 0; i < len; i++) {
                long p = pos + i;
                if (p > 0x7FFF) p %= 0x7FFF;
                int idx = (int) ((p * p + 71214) % n);
                int v = key[idx] & 0xFF;
                int rot = ((idx & 7) + 4) % 8;
                int mask = ((v << rot) | (v >> rot)) & 0xFF;
                buf[off + i] ^= (byte) mask;
            }
        }
    }

    /**
     * RC4 变体：密钥长 &gt;300 时使用。首 128 字节直接取密钥字节，
     * 其后按 5120 字节分段，每段从初始盒状态重跑并跳过一段伪随机长度。
     */
    private static final class Rc4VariantCipher implements XorStream {
        private static final int SEGMENT = 5120;
        private static final int FIRST = 128;
        private final byte[] key;
        private final int n;
        private final byte[] initBox;
        private final long hash;

        Rc4VariantCipher(byte[] key) {
            this.key = key;
            this.n = key.length;
            initBox = new byte[n];
            for (int i = 0; i < n; i++) initBox[i] = (byte) i;
            int j = 0;
            for (int i = 0; i < n; i++) {
                j = (j + (initBox[i] & 0xFF) + (key[i % n] & 0xFF)) % n;
                byte t = initBox[i]; initBox[i] = initBox[j]; initBox[j] = t;
            }
            long h = 1;
            for (int i = 0; i < n; i++) {
                int v = key[i] & 0xFF;
                if (v == 0) continue;
                long next = (h * v) & 0xFFFFFFFFL;
                if (next == 0 || next <= h) break;
                h = next;
            }
            hash = h;
        }

        private int segmentSkip(long id) {
            int seed = key[(int) (id % n)] & 0xFF;
            if (seed == 0) return 0;
            long idx = (long) ((double) hash / (double) ((id + 1) * seed) * 100.0);
            return (int) (idx % n);
        }

        public void apply(byte[] buf, int off, int len, long pos) {
            int done = 0;
            long p = pos;
            if (p < FIRST) {
                int take = (int) Math.min(len, FIRST - p);
                for (int i = 0; i < take; i++)
                    buf[off + i] ^= key[segmentSkip(p + i)];
                done += take;
                p += take;
                if (done >= len) return;
            }
            while (done < len) {
                int take = (int) Math.min(len - done, SEGMENT - (p % SEGMENT));
                applySegment(buf, off + done, take, p);
                done += take;
                p += take;
            }
        }

        private void applySegment(byte[] buf, int off, int len, long pos) {
            byte[] box = initBox.clone();
            int j = 0, k = 0;
            long skip = (pos % SEGMENT) + segmentSkip(pos / SEGMENT);
            for (long i = -skip; i < len; i++) {
                j = (j + 1) % n;
                k = ((box[j] & 0xFF) + k) % n;
                byte t = box[j]; box[j] = box[k]; box[k] = t;
                if (i >= 0) buf[off + (int) i] ^= box[((box[j] & 0xFF) + (box[k] & 0xFF)) % n];
            }
        }
    }

    // ------------------------------------------------------------------ ekey 派生（腾讯 TEA 变体）

    private static final String ENCV2_PREFIX = "QQMusic EncV2,Key:";
    // EncV2 两层固定混淆键（格式常量）
    private static final byte[] ENCV2_KEY1 = {
            0x33, 0x38, 0x36, 0x5A, 0x4A, 0x59, 0x21, 0x40,
            0x23, 0x2A, 0x24, 0x25, 0x5E, 0x26, 0x29, 0x28};
    private static final byte[] ENCV2_KEY2 = {
            0x2A, 0x2A, 0x23, 0x21, 0x28, 0x23, 0x24, 0x25,
            0x26, 0x5E, 0x61, 0x31, 0x63, 0x5A, 0x2C, 0x54};
    // simpleMakeKey(106,8) 的结果（tan 派生的固定盐，写死保证各平台一致）
    private static final byte[] SIMPLE_SALT = {0x69, 0x56, 0x46, 0x38, 0x2B, 0x20, 0x15, 0x0B};

    /** ekey(Base64 文本) → 真正用于流密码的密钥。 */
    static byte[] deriveKey(byte[] ekeyText) throws Exception {
        byte[] raw;
        try {
            raw = Base64.getMimeDecoder().decode(new String(ekeyText, StandardCharsets.US_ASCII).trim());
        } catch (IllegalArgumentException e) {
            throw new Exception("ekey 不是合法的 Base64，密钥可能损坏，请重新下载或重新导入密钥", e);
        }
        if (startsWith(raw, ENCV2_PREFIX.getBytes(StandardCharsets.US_ASCII))) {
            byte[] body = Arrays.copyOfRange(raw, ENCV2_PREFIX.length(), raw.length);
            body = tencentTeaDecrypt(body, ENCV2_KEY1);
            body = tencentTeaDecrypt(body, ENCV2_KEY2);
            try {
                raw = Base64.getMimeDecoder().decode(new String(body, StandardCharsets.US_ASCII).trim());
            } catch (IllegalArgumentException e) {
                throw new Exception("EncV2 ekey 内层解码失败，密钥可能损坏，请重新下载或重新导入密钥", e);
            }
        }
        if (raw.length < 16)
            throw new Exception("ekey 太短（" + raw.length + " 字节），密钥可能损坏，请重新下载或重新导入密钥");
        byte[] teaKey = new byte[16];
        for (int i = 0; i < 8; i++) {
            teaKey[i * 2] = SIMPLE_SALT[i];
            teaKey[i * 2 + 1] = raw[i];
        }
        byte[] rest = tencentTeaDecrypt(Arrays.copyOfRange(raw, 8, raw.length), teaKey);
        byte[] out = new byte[8 + rest.length];
        System.arraycopy(raw, 0, out, 0, 8);
        System.arraycopy(rest, 0, out, 8, rest.length);
        return out;
    }

    /**
     * 腾讯 TEA 变体解密：明文布局 [1字节头(低3位=填充长)][填充][2字节盐][数据][7字节零]，
     * 块间链式 XOR（首块与零块异或，后续块与前一密文块异或后再解密、结果再异或前一密文块）。
     */
    static byte[] tencentTeaDecrypt(byte[] in, byte[] key16) throws Exception {
        if (in.length % 8 != 0 || in.length < 16)
            throw new Exception("ekey 密文长度异常（" + in.length + " 字节），密钥可能损坏，请重新下载或重新导入密钥");
        byte[] plain = new byte[in.length];
        byte[] prevCipher = new byte[8];
        byte[] block = new byte[8];
        for (int off = 0; off < in.length; off += 8) {
            if (off == 0) {
                System.arraycopy(in, 0, block, 0, 8);
                teaDecryptBlock(block, key16);
                System.arraycopy(block, 0, plain, 0, 8);
            } else {
                // 链式：plain_i = Dec(cipher_i XOR cipher_{i-1}) XOR cipher_{i-1}
                for (int i = 0; i < 8; i++) block[i] = (byte) (in[off + i] ^ prevCipher[i]);
                teaDecryptBlock(block, key16);
                for (int i = 0; i < 8; i++) plain[off + i] = (byte) (block[i] ^ prevCipher[i]);
            }
            System.arraycopy(in, off, prevCipher, 0, 8);
        }
        int padLen = plain[0] & 0x7;
        int dataStart = 1 + padLen + 2;
        int dataEnd = plain.length - 7;
        if (dataEnd < dataStart)
            throw new Exception("ekey 解密后结构异常，密钥可能不对，请重新下载或重新导入密钥");
        for (int i = dataEnd; i < plain.length; i++) {
            if (plain[i] != 0)
                throw new Exception("ekey 校验失败（尾部零填充不对），密钥可能不对，请重新下载或重新导入密钥");
        }
        return Arrays.copyOfRange(plain, dataStart, dataEnd);
    }

    /** TEA 单块解密：16 轮循环（等价 32 轮 Feistel），大端字序。block 原地变换。 */
    private static void teaDecryptBlock(byte[] block, byte[] key16) {
        int v0 = get32be(block, 0), v1 = get32be(block, 4);
        int k0 = get32be(key16, 0), k1 = get32be(key16, 4), k2 = get32be(key16, 8), k3 = get32be(key16, 12);
        int sum = 0x9E3779B9 * 16;
        for (int i = 0; i < 16; i++) {
            v1 -= ((v0 << 4) + k2) ^ (v0 + sum) ^ ((v0 >>> 5) + k3);
            v0 -= ((v1 << 4) + k0) ^ (v1 + sum) ^ ((v1 >>> 5) + k1);
            sum -= 0x9E3779B9;
        }
        put32be(block, 0, v0);
        put32be(block, 4, v1);
    }

    /** TEA 单块加密（仅供自测构造样本）。 */
    private static void teaEncryptBlock(byte[] block, byte[] key16) {
        int v0 = get32be(block, 0), v1 = get32be(block, 4);
        int k0 = get32be(key16, 0), k1 = get32be(key16, 4), k2 = get32be(key16, 8), k3 = get32be(key16, 12);
        int sum = 0;
        for (int i = 0; i < 16; i++) {
            sum += 0x9E3779B9;
            v0 += ((v1 << 4) + k0) ^ (v1 + sum) ^ ((v1 >>> 5) + k1);
            v1 += ((v0 << 4) + k2) ^ (v0 + sum) ^ ((v0 >>> 5) + k3);
        }
        put32be(block, 0, v0);
        put32be(block, 4, v1);
    }

    // ------------------------------------------------------------------ 静态表（格式常量）

    private static final byte[] STATIC_BOX = {
            0x77, 0x48, 0x32, 0x73, (byte) 0xDE, (byte) 0xF2, (byte) 0xC0, (byte) 0xC8,
            (byte) 0x95, (byte) 0xEC, 0x30, (byte) 0xB2, 0x51, (byte) 0xC3, (byte) 0xE1, (byte) 0xA0,
            (byte) 0x9E, (byte) 0xE6, (byte) 0x9D, (byte) 0xCF, (byte) 0xFA, 0x7F, 0x14, (byte) 0xD1,
            (byte) 0xCE, (byte) 0xB8, (byte) 0xDC, (byte) 0xC3, 0x4A, 0x67, (byte) 0x93, (byte) 0xD6,
            0x28, (byte) 0xC2, (byte) 0x91, 0x70, (byte) 0xCA, (byte) 0x8D, (byte) 0xA2, (byte) 0xA4,
            (byte) 0xF0, 0x08, 0x61, (byte) 0x90, 0x7E, 0x6F, (byte) 0xA2, (byte) 0xE0,
            (byte) 0xEB, (byte) 0xAE, 0x3E, (byte) 0xB6, 0x67, (byte) 0xC7, (byte) 0x92, (byte) 0xF4,
            (byte) 0x91, (byte) 0xB5, (byte) 0xF6, 0x6C, 0x5E, (byte) 0x84, 0x40, (byte) 0xF7,
            (byte) 0xF3, 0x1B, 0x02, 0x7F, (byte) 0xD5, (byte) 0xAB, 0x41, (byte) 0x89,
            0x28, (byte) 0xF4, 0x25, (byte) 0xCC, 0x52, 0x11, (byte) 0xAD, 0x43,
            0x68, (byte) 0xA6, 0x41, (byte) 0x8B, (byte) 0x84, (byte) 0xB5, (byte) 0xFF, 0x2C,
            (byte) 0x92, 0x4A, 0x26, (byte) 0xD8, 0x47, 0x6A, 0x7C, (byte) 0x95,
            0x61, (byte) 0xCC, (byte) 0xE6, (byte) 0xCB, (byte) 0xBB, 0x3F, 0x47, 0x58,
            (byte) 0x89, 0x75, (byte) 0xC3, 0x75, (byte) 0xA1, (byte) 0xD9, (byte) 0xAF, (byte) 0xCC,
            0x08, 0x73, 0x17, (byte) 0xDC, (byte) 0xAA, (byte) 0x9A, (byte) 0xA2, 0x16,
            0x41, (byte) 0xD8, (byte) 0xA2, 0x06, (byte) 0xC6, (byte) 0x8B, (byte) 0xFC, 0x66,
            0x34, (byte) 0x9F, (byte) 0xCF, 0x18, 0x23, (byte) 0xA0, 0x0A, 0x74,
            (byte) 0xE7, 0x2B, 0x27, 0x70, (byte) 0x92, (byte) 0xE9, (byte) 0xAF, 0x37,
            (byte) 0xE6, (byte) 0x8C, (byte) 0xA7, (byte) 0xBC, 0x62, 0x65, (byte) 0x9C, (byte) 0xC2,
            0x08, (byte) 0xC9, (byte) 0x88, (byte) 0xB3, (byte) 0xF3, 0x43, (byte) 0xAC, 0x74,
            0x2C, 0x0F, (byte) 0xD4, (byte) 0xAF, (byte) 0xA1, (byte) 0xC3, 0x01, 0x64,
            (byte) 0x95, 0x4E, 0x48, (byte) 0x9F, (byte) 0xF4, 0x35, 0x78, (byte) 0x95,
            0x7A, 0x39, (byte) 0xD6, 0x6A, (byte) 0xA0, 0x6D, 0x40, (byte) 0xE8,
            0x4F, (byte) 0xA8, (byte) 0xEF, 0x11, 0x1D, (byte) 0xF3, 0x1B, 0x3F,
            0x3F, 0x07, (byte) 0xDD, 0x6F, 0x5B, 0x19, 0x30, 0x19,
            (byte) 0xFB, (byte) 0xEF, 0x0E, 0x37, (byte) 0xF0, 0x0E, (byte) 0xCD, 0x16,
            0x49, (byte) 0xFE, 0x53, 0x47, 0x13, 0x1A, (byte) 0xBD, (byte) 0xA4,
            (byte) 0xF1, 0x40, 0x19, 0x60, 0x0E, (byte) 0xED, 0x68, 0x09,
            0x06, 0x5F, 0x4D, (byte) 0xCF, 0x3D, 0x1A, (byte) 0xFE, 0x20,
            0x77, (byte) 0xE4, (byte) 0xD9, (byte) 0xDA, (byte) 0xF9, (byte) 0xA4, 0x2B, 0x76,
            0x1C, 0x71, (byte) 0xDB, 0x00, (byte) 0xBC, (byte) 0xFD, 0x0C, 0x6C,
            (byte) 0xA5, 0x47, (byte) 0xF7, (byte) 0xF6, 0x00, 0x79, 0x4A, 0x11
    };

    // ------------------------------------------------------------------ 小工具

    private static byte[] readAt(RandomAccessFile raf, long pos, int len) throws IOException {
        byte[] b = new byte[len];
        raf.seek(pos);
        raf.readFully(b);
        return b;
    }

    private static long u32le(byte[] b, int off) {
        return (b[off] & 0xFFL) | ((b[off + 1] & 0xFFL) << 8)
                | ((b[off + 2] & 0xFFL) << 16) | ((b[off + 3] & 0xFFL) << 24);
    }

    private static long u32be(byte[] b, int off) {
        return ((b[off] & 0xFFL) << 24) | ((b[off + 1] & 0xFFL) << 16)
                | ((b[off + 2] & 0xFFL) << 8) | (b[off + 3] & 0xFFL);
    }

    private static int get32be(byte[] b, int off) {
        return ((b[off] & 0xFF) << 24) | ((b[off + 1] & 0xFF) << 16)
                | ((b[off + 2] & 0xFF) << 8) | (b[off + 3] & 0xFF);
    }

    private static void put32be(byte[] b, int off, int v) {
        b[off] = (byte) (v >>> 24);
        b[off + 1] = (byte) (v >>> 16);
        b[off + 2] = (byte) (v >>> 8);
        b[off + 3] = (byte) v;
    }

    private static boolean startsWith(byte[] b, byte[] prefix) {
        if (b.length < prefix.length) return false;
        for (int i = 0; i < prefix.length; i++) if (b[i] != prefix[i]) return false;
        return true;
    }

    // ==================================================================
    // 自测（桌面 JVM 跑：javac QqDecrypt.java && java cc.yousj.ncm.QqDecrypt）
    // 按规格自己构造加密样本再解回，逐格式往返验证 + 文件头嗅探 + 无密钥报错。
    // ==================================================================

    public static void main(String[] args) throws Exception {
        File dir = new File(System.getProperty("java.io.tmpdir"), "qqdecrypt-selftest");
        dir.mkdirs();
        int passed = 0;

        // 1) 静态密钥 qmcflac（fLaC 头，跨 0x7FFF 折叠点的大文件）
        byte[] flac = fakeAudio("fLaC", 200_000, 1);
        File f1 = write(dir, "a.qmcflac", xorAll(flac, new StaticCipher()));
        passed += checkRoundTrip("static qmcflac", f1, new File(dir, "a.out"), flac, "flac");

        // 2) 静态密钥 qmc0（ID3 头）
        byte[] mp3 = fakeAudio("ID3", 50_000, 2);
        File f2 = write(dir, "b.qmc0", xorAll(mp3, new StaticCipher()));
        passed += checkRoundTrip("static qmc0", f2, new File(dir, "b.out"), mp3, "mp3");

        // 3) QTag + Map 密钥（256 字节派生键）mgg → ogg
        byte[] ogg = fakeAudio("OggS", 120_000, 3);
        byte[] mapKey = detBytes(256, 7);
        String ekeyMap = makeEkey(mapKey);
        File f3 = write(dir, "c.mgg", concat(xorAll(ogg, new MapCipher(mapKey)), qtagFooter(ekeyMap)));
        passed += checkRoundTrip("QTag Map mgg", f3, new File(dir, "c.out"), ogg, "ogg");

        // 4) QTag + RC4 变体密钥（512 字节派生键，跨 5120 分段）mflac → flac
        byte[] rc4Key = detBytes(512, 11);
        String ekeyRc4 = makeEkey(rc4Key);
        File f4 = write(dir, "d.mflac", concat(xorAll(flac, new Rc4VariantCipher(rc4Key)), qtagFooter(ekeyRc4)));
        passed += checkRoundTrip("QTag RC4 mflac", f4, new File(dir, "d.out"), flac, "flac");

        // 5) 旧式 footer（ekey + 小端长度）mflac0 → flac，Map 密钥
        byte[] ekeyBytes = ekeyMap.getBytes(StandardCharsets.US_ASCII);
        byte[] lenLe = {(byte) ekeyBytes.length, (byte) (ekeyBytes.length >> 8), 0, 0};
        File f5 = write(dir, "e.mflac0", concat(concat(xorAll(flac, new MapCipher(mapKey)), ekeyBytes), lenLe));
        passed += checkRoundTrip("legacy-footer mflac0", f5, new File(dir, "e.out"), flac, "flac");

        // 6) EncV2 ekey（QTag 内）mgg1 → ogg
        String ekeyV2 = makeEncV2Ekey(mapKey);
        File f6 = write(dir, "f.mgg1", concat(xorAll(ogg, new MapCipher(mapKey)), qtagFooter(ekeyV2)));
        passed += checkRoundTrip("EncV2 QTag mgg1", f6, new File(dir, "f.out"), ogg, "ogg");

        // 7) MusicEx 无内嵌密钥 → 必须抛 NeedKeyException 且提示人话；带 ekey 则可解
        byte[] musicex = concat(xorAll(flac, new MapCipher(mapKey)), musicExFooter("song.mflac"));
        File f7 = write(dir, "g.mflac", musicex);
        try {
            decrypt(f7, new File(dir, "g.out"));
            throw new AssertionError("MusicEx 应抛 NeedKeyException 却解成功了");
        } catch (NeedKeyException e) {
            assertTrue(e.getMessage().contains("MusicEx") && e.getMessage().contains("没有内嵌密钥"),
                    "MusicEx 提示文案不对：" + e.getMessage());
            System.out.println("PASS musicex-needkey: " + e.getMessage());
            passed++;
        }
        String ext7 = decryptWithEkey(f7, new File(dir, "g2.out"), ekeyMap);
        assertTrue("flac".equals(ext7) && Arrays.equals(readAll(new File(dir, "g2.out")), flac),
                "MusicEx 带 ekey 解密结果不对");
        System.out.println("PASS musicex-with-ekey -> " + ext7);
        passed++;

        // 8) STag 无内嵌密钥 → NeedKeyException
        File f8 = write(dir, "h.mgg", concat(xorAll(ogg, new MapCipher(mapKey)), stagFooter()));
        try {
            decrypt(f8, new File(dir, "h.out"));
            throw new AssertionError("STag 应抛 NeedKeyException 却解成功了");
        } catch (NeedKeyException e) {
            assertTrue(e.getMessage().contains("STag"), "STag 提示文案不对：" + e.getMessage());
            System.out.println("PASS stag-needkey: " + e.getMessage());
            passed++;
        }

        // 9) isQqFormat 识别
        assertTrue(isQqFormat("x.mflac", null, null), "mflac 应识别");
        assertTrue(isQqFormat("x.qmcflac", null, null), "qmcflac 应识别");
        assertTrue(isQqFormat("x.tkm", null, null), "tkm 应识别");
        assertTrue(isQqFormat("x.bin", null, qtagFooter(ekeyMap)), "QTag 尾应识别");
        assertTrue(!isQqFormat("x.mp3", null, null), "mp3 不应识别为 QQ 格式");
        System.out.println("PASS isQqFormat");
        passed++;

        // 10) tkm 静态（ftyp 头 → m4a）
        byte[] m4a = fakeAudio("\0\0\0\0ftyp", 30_000, 5);
        File f10 = write(dir, "i.tkm", xorAll(m4a, new StaticCipher()));
        passed += checkRoundTrip("static tkm", f10, new File(dir, "i.out"), m4a, "m4a");

        System.out.println("ALL PASS (" + passed + " checks), samples in " + dir);
    }

    private static int checkRoundTrip(String name, File in, File out, byte[] expect, String expectExt)
            throws Exception {
        String ext = decrypt(in, out);
        byte[] got = readAll(out);
        assertTrue(expectExt.equals(ext), name + " 嗅探扩展名应为 " + expectExt + " 实际 " + ext);
        assertTrue(Arrays.equals(got, expect), name + " 解回字节与原文不一致（" + got.length + " vs " + expect.length + "）");
        System.out.println("PASS " + name + " -> " + ext + " (" + got.length + " bytes, byte-identical)");
        return 1;
    }

    private static void assertTrue(boolean cond, String msg) {
        if (!cond) throw new AssertionError(msg);
    }

    private static byte[] fakeAudio(String header, int len, int seed) {
        byte[] b = detBytes(len, seed);
        byte[] h = header.getBytes(StandardCharsets.ISO_8859_1);
        System.arraycopy(h, 0, b, 0, h.length);
        return b;
    }

    private static byte[] detBytes(int len, int seed) {
        byte[] b = new byte[len];
        long s = seed * 2654435761L + 97;
        for (int i = 0; i < len; i++) {
            s = s * 6364136223846793005L + 1442695040888963407L;
            b[i] = (byte) (s >>> 33);
            if (b[i] == 0) b[i] = 1; // 密钥字节避 0，避免 RC4 skip 除零歧义
        }
        return b;
    }

    private static byte[] xorAll(byte[] plain, XorStream cipher) {
        byte[] b = plain.clone();
        // 分块调用，顺带验证流式 offset 处理
        int pos = 0;
        while (pos < b.length) {
            int take = Math.min(65536, b.length - pos);
            cipher.apply(b, pos, take, pos);
            pos += take;
        }
        return b;
    }

    /** 由目标派生键反构造 ekey：raw = key[0..8] + 腾讯TEA加密(key[8..])，再 Base64。 */
    private static String makeEkey(byte[] derivedKey) {
        byte[] teaKey = new byte[16];
        for (int i = 0; i < 8; i++) {
            teaKey[i * 2] = SIMPLE_SALT[i];
            teaKey[i * 2 + 1] = derivedKey[i];
        }
        byte[] enc = tencentTeaEncrypt(Arrays.copyOfRange(derivedKey, 8, derivedKey.length), teaKey);
        byte[] raw = concat(Arrays.copyOfRange(derivedKey, 0, 8), enc);
        return Base64.getEncoder().encodeToString(raw);
    }

    private static String makeEncV2Ekey(byte[] derivedKey) {
        String inner = makeEkey(derivedKey);
        byte[] layer = tencentTeaEncrypt(inner.getBytes(StandardCharsets.US_ASCII), ENCV2_KEY2);
        layer = tencentTeaEncrypt(layer, ENCV2_KEY1);
        byte[] raw = concat(ENCV2_PREFIX.getBytes(StandardCharsets.US_ASCII), layer);
        return Base64.getEncoder().encodeToString(raw);
    }

    /** 腾讯 TEA 变体加密（自测构造样本用，与解密互逆）。 */
    private static byte[] tencentTeaEncrypt(byte[] data, byte[] key16) {
        int padLen = (8 - ((10 + data.length) % 8)) % 8;
        byte[] plain = new byte[1 + padLen + 2 + data.length + 7];
        plain[0] = (byte) (0xA8 | padLen);
        for (int i = 0; i < padLen + 2; i++) plain[1 + i] = (byte) (0x41 + i);
        System.arraycopy(data, 0, plain, 1 + padLen + 2, data.length);
        byte[] cipher = new byte[plain.length];
        byte[] prev = new byte[8];
        byte[] block = new byte[8];
        for (int off = 0; off < plain.length; off += 8) {
            if (off == 0) {
                System.arraycopy(plain, 0, block, 0, 8);
                teaEncryptBlock(block, key16);
                System.arraycopy(block, 0, cipher, 0, 8);
            } else {
                for (int i = 0; i < 8; i++) block[i] = (byte) (plain[off + i] ^ prev[i]);
                teaEncryptBlock(block, key16);
                for (int i = 0; i < 8; i++) cipher[off + i] = (byte) (block[i] ^ prev[i]);
            }
            System.arraycopy(cipher, off, prev, 0, 8);
        }
        return cipher;
    }

    private static byte[] qtagFooter(String ekey) {
        byte[] meta = (ekey + ",12345,0").getBytes(StandardCharsets.US_ASCII);
        byte[] footer = new byte[meta.length + 8];
        System.arraycopy(meta, 0, footer, 0, meta.length);
        put32be(footer, meta.length, meta.length);
        System.arraycopy("QTag".getBytes(StandardCharsets.US_ASCII), 0, footer, meta.length + 4, 4);
        return footer;
    }

    private static byte[] stagFooter() {
        byte[] meta = "12345,0".getBytes(StandardCharsets.US_ASCII);
        byte[] footer = new byte[meta.length + 8];
        System.arraycopy(meta, 0, footer, 0, meta.length);
        put32be(footer, meta.length, meta.length);
        System.arraycopy("STag".getBytes(StandardCharsets.US_ASCII), 0, footer, meta.length + 4, 4);
        return footer;
    }

    private static byte[] musicExFooter(String mediaName) {
        byte[] tag = new byte[0xC0];
        // 媒体文件名 UTF-16LE @0x48
        for (int i = 0; i < mediaName.length() && 0x48 + i * 2 + 1 < tag.length; i++) {
            tag[0x48 + i * 2] = (byte) mediaName.charAt(i);
            tag[0x48 + i * 2 + 1] = 0;
        }
        int sizeOff = tag.length - 16;
        tag[sizeOff] = (byte) 0xC0; // TagSize LE
        tag[sizeOff + 4] = 1;       // TagVersion LE
        System.arraycopy("musicex\0".getBytes(StandardCharsets.US_ASCII), 0, tag, tag.length - 8, 8);
        return tag;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] out = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, out, a.length, b.length);
        return out;
    }

    private static File write(File dir, String name, byte[] data) throws IOException {
        File f = new File(dir, name);
        try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(data); }
        return f;
    }

    private static byte[] readAll(File f) throws IOException {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            byte[] b = new byte[(int) raf.length()];
            raf.readFully(b);
            return b;
        }
    }
}
