package cc.yousj.ncm;

import android.content.Context;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.util.Locale;

/**
 * 文件好坏检测：转换前查源文件、转换/保存后验成品、列表扫描标坏文件。
 * 判定依据：文件头格式、大小、MP4 的 moov/mdat 结构、MediaExtractor 能否
 * 打开音频轨并读出时长/采样率/声道、能否读到第一帧采样。
 */
final class AudioCheck {
    private AudioCheck() {}

    static class Result {
        boolean ok;
        String reason;      // ok=false 时的人话原因
        String format;      // sniff 出的格式
        long durationMs = -1;
        int sampleRate = 0;
        int channels = 0;
        long size = 0;
        String note;        // ok=true 但走了降级验证时的说明（记录原因，不静默放行）
        String diag;        // 诊断细节：格式/大小/文件头/头部时长/解码器轨道
        static Result bad(String r) { Result x = new Result(); x.ok = false; x.reason = r; return x; }
        static Result good(String fmt) { Result x = new Result(); x.ok = true; x.format = fmt; return x; }
    }

    static String extOf(String n) {
        if (n == null) return "";
        int i = n.lastIndexOf('.');
        return i > 0 ? n.substring(i + 1).toLowerCase(Locale.ROOT) : "";
    }

    /** 网易云 Audio Vivid 三维声（av3a）：MP4 容器里装 av3a 编码，12 声道，
     *  手机系统解码器和 ffmpeg 都没有这个解码器，文件完好也播不了、转不了。
     *  2026-12-19 真文件实测：They Don't Care About Us 的 NCM 内芯就是 av3a，
     *  旧版按 ftyp 当 m4a 放行，转换成品播报错误码 1/-2147483648。 */
    // v1.6.0 起三维声 av3a 内置本地解码（Av3aDecoder），不再是坏文件；
    // 此文案只在解码真失败时兜底提示。
    static final String AV3A_MSG =
        "这是网易云 Audio Vivid 三维声（av3a）版本，本地解码失败了。解决办法：在网易云里把这首的下载音质改成普通无损/极高（不要三维声/沉浸声）重新下载，或点「去在线版找这首」直接听在线版";

    static boolean isAv3aMsg(String s) {
        return s != null && s.contains("Audio Vivid");
    }

    /** MP4 容器里 stsd 的编码标签是不是 av3a（moov 通常在文件头，扫前 1MB）。 */
    static boolean isAv3a(byte[] a) {
        if (a == null || a.length <= 8) return false;
        if (!(a[4] == 'f' && a[5] == 't' && a[6] == 'y' && a[7] == 'p')) return false;
        int n = Math.min(a.length - 4, 1024 * 1024);
        for (int i = 8; i < n; i++) {
            if (a[i] == 'a' && a[i + 1] == 'v' && a[i + 2] == '3' && a[i + 3] == 'a')
                return true;
        }
        return false;
    }

    /** 按文件头识别格式，认不出返回 ""。 */
    static String sniff(byte[] a) {
        if (a == null || a.length < 4) return "";
        if (a[0] == 'f' && a[1] == 'L' && a[2] == 'a' && a[3] == 'C') return "flac";
        if (a.length > 12 && a[0] == 'R' && a[1] == 'I' && a[2] == 'F' && a[3] == 'F'
                && a[8] == 'W' && a[9] == 'A' && a[10] == 'V' && a[11] == 'E') return "wav";
        if (a.length > 8 && a[4] == 'f' && a[5] == 't' && a[6] == 'y' && a[7] == 'p')
            return isAv3a(a) ? "av3a" : "m4a";
        if (a[0] == 'O' && a[1] == 'g' && a[2] == 'g' && a[3] == 'S') return "ogg";
        if (a.length > 4 && (a[0] & 0xFF) == 0x1A && (a[1] & 0xFF) == 0x45
                && (a[2] & 0xFF) == 0xDF && (a[3] & 0xFF) == 0xA3) return "webm";
        if (a[0] == 'I' && a[1] == 'D' && a[2] == '3') return "mp3";
        // MP3 帧同步 / AAC ADTS
        if ((a[0] & 0xFF) == 0xFF && (a[1] & 0xE0) == 0xE0) {
            int layer = (a[1] >> 1) & 0x3;
            return layer == 0 ? "aac" : "mp3";
        }
        return "";
    }

    /** 只看头部字节的快速判定（转换前源文件 / 解密出的音频头）。 */
    static Result checkHeader(byte[] head, long totalSize, String nameHint) {
        if (totalSize <= 0) return Result.bad("文件是空的（0 字节）");
        if (totalSize < 4096) return Result.bad("文件太小（只有 " + totalSize + " 字节），不像一首完整的歌");
        String fmt = sniff(head);
        if ("av3a".equals(fmt)) { Result r = Result.good("av3a"); r.size = totalSize; return r; }
        if (EncryptedAudio.isEncrypted(nameHint)) {
            Result r = Result.good(EncryptedAudio.extOf(nameHint)); r.size = totalSize; return r;
        }
        if (fmt.isEmpty())
            return Result.bad("文件头不是音频格式（可能已损坏或下错了文件）");
        Result r = Result.good(fmt);
        r.size = totalSize;
        return r;
    }

    /** MP4/M4A 结构：必须有 moov 和 mdat；requireFaststart 时 moov 必须在 mdat 前。 */
    static String mp4Problem(File f, boolean requireFaststart) {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long len = raf.length(), pos = 0, moovAt = -1, mdatAt = -1;
            byte[] hdr = new byte[16];
            while (pos + 8 <= len) {
                raf.seek(pos);
                raf.readFully(hdr, 0, 8);
                long boxSize = ((hdr[0] & 0xFFL) << 24) | ((hdr[1] & 0xFFL) << 16)
                        | ((hdr[2] & 0xFFL) << 8) | (hdr[3] & 0xFFL);
                String type = new String(hdr, 4, 4, "US-ASCII");
                int headLen = 8;
                if (boxSize == 1) { // 64 位大盒
                    raf.readFully(hdr, 8, 8);
                    boxSize = 0;
                    for (int i = 8; i < 16; i++) boxSize = (boxSize << 8) | (hdr[i] & 0xFFL);
                    headLen = 16;
                } else if (boxSize == 0) boxSize = len - pos; // 到文件尾
                if (boxSize < headLen || pos + boxSize > len)
                    return "文件被截断（" + type + " 段声明 " + boxSize + " 字节，文件只有 " + len + " 字节）";
                if ("moov".equals(type)) moovAt = pos;
                if ("mdat".equals(type)) mdatAt = pos;
                pos += boxSize;
            }
            if (moovAt < 0) return "缺 moov 索引段，播放器读不出时长";
            if (mdatAt < 0) return "缺 mdat 音频数据段";
            if (requireFaststart && moovAt > mdatAt)
                return "moov 不在文件头（不是 faststart），保存的成品不合格";
            return null;
        } catch (Exception e) {
            return "读文件结构失败：" + e.getMessage();
        }
    }

    /** 时长容差：实际解码时长与元信息时长差 ≤5 秒视为正常（283/284 这种差几秒没事），
     *  只有实际明显短于元信息（短超 5 秒）才判截断。实际更长不是损坏。
     *  大小估算（时长×码率）只能作参考，VBR/码率标注不准/封面标签占比都会偏差，
     *  绝不能单独凭大小估算判文件损坏。 */
    static final long DURATION_TOLERANCE_MS = 5000;

    static String durationProblem(long actualMs, long expectedMs) {
        if (actualMs <= 0 || expectedMs <= 0) return null;
        if (expectedMs - actualMs > DURATION_TOLERANCE_MS)
            return "音频数据被截断（元信息时长 " + (expectedMs / 1000)
                + " 秒，实际只能播 " + (actualMs / 1000) + " 秒，差 "
                + ((expectedMs - actualMs + 500) / 1000) + " 秒）";
        return null;
    }

    /** 不靠解码器、纯解析音频数据算实际时长（NCM 解密后用）。算不出返回 -1，不判死。 */
    static long actualDurationMs(byte[] audio, String fmt) {
        try {
            if (audio == null || audio.length < 64) return -1;
            if ("flac".equals(fmt)) return flacDurationMs(audio);
            if ("mp3".equals(fmt) || "aac".equals(fmt)) return mp3DurationMs(audio);
            if ("wav".equals(fmt)) return wavDurationMs(audio);
            if ("m4a".equals(fmt) || "av3a".equals(fmt)) return mp4DurationMs(audio);
        } catch (Exception ignored) {}
        return -1;
    }

    private static long flacDurationMs(byte[] a) {
        // fLaC + STREAMINFO(34字节)：采样率20bit、总采样数36bit
        if (a.length < 42 || a[0] != 'f' || a[1] != 'L') return -1;
        int off = 4;
        // 跳过元数据块头，找到 STREAMINFO（第一块必是）
        if ((a[off] & 0x7F) != 0) return -1;
        int p = off + 4; // STREAMINFO 数据起点
        int sampleRate = ((a[p + 10] & 0xFF) << 12) | ((a[p + 11] & 0xFF) << 4)
            | ((a[p + 12] & 0xF0) >> 4);
        long totalSamples = ((long) (a[p + 13] & 0x0F) << 32)
            | ((long) (a[p + 14] & 0xFF) << 24) | ((long) (a[p + 15] & 0xFF) << 16)
            | ((long) (a[p + 16] & 0xFF) << 8) | (a[p + 17] & 0xFF);
        if (sampleRate <= 0 || totalSamples <= 0) return -1;
        return totalSamples * 1000 / sampleRate;
    }

    private static final int[] MP3_BITRATES_V1 = {0,32,40,48,56,64,80,96,112,128,160,192,224,256,320,0};
    private static final int[] MP3_BITRATES_V2 = {0,8,16,24,32,40,48,56,64,80,96,112,128,144,160,0};
    private static final int[] MP3_RATES = {44100, 48000, 32000, 0};

    /** 逐帧扫描 MP3 累加时长（VBR 也准）；帧数太少视为算不出。 */
    private static long mp3DurationMs(byte[] a) {
        int pos = 0;
        if (a.length > 10 && a[0] == 'I' && a[1] == 'D' && a[2] == '3') {
            int sz = ((a[6] & 0x7F) << 21) | ((a[7] & 0x7F) << 14)
                | ((a[8] & 0x7F) << 7) | (a[9] & 0x7F);
            pos = 10 + sz;
        }
        long totalSamples = 0;
        int frames = 0;
        int rateUsed = 0;
        while (pos + 4 <= a.length) {
            int h = ((a[pos] & 0xFF) << 24) | ((a[pos + 1] & 0xFF) << 16)
                | ((a[pos + 2] & 0xFF) << 8) | (a[pos + 3] & 0xFF);
            if ((h >>> 21) != 0x7FF) { pos++; continue; } // 找帧同步
            int version = (h >> 19) & 3;      // 3=MPEG1 2=MPEG2 0=MPEG2.5
            int layer = (h >> 17) & 3;        // 1=Layer III
            int brIdx = (h >> 12) & 0xF;
            int srIdx = (h >> 10) & 3;
            int padding = (h >> 9) & 1;
            if (version == 1 || layer != 1 || brIdx == 0 || brIdx == 15 || srIdx == 3) {
                pos++; continue;
            }
            int sampleRate = MP3_RATES[srIdx];
            if (version == 2) sampleRate /= 2;
            else if (version == 0) sampleRate /= 4;
            int bitrate = (version == 3 ? MP3_BITRATES_V1[brIdx] : MP3_BITRATES_V2[brIdx]) * 1000;
            int samplesPerFrame = version == 3 ? 1152 : 576;
            int frameLen = samplesPerFrame / 8 * bitrate / sampleRate + padding;
            if (frameLen < 24 || pos + frameLen > a.length) break; // 尾帧不完整就停
            totalSamples += samplesPerFrame;
            rateUsed = sampleRate;
            frames++;
            pos += frameLen;
        }
        return frames >= 10 && rateUsed > 0 ? totalSamples * 1000 / rateUsed : -1;
    }

    private static long wavDurationMs(byte[] a) {
        if (a.length < 44) return -1;
        int byteRate = (a[28] & 0xFF) | ((a[29] & 0xFF) << 8)
            | ((a[30] & 0xFF) << 16) | ((a[31] & 0xFF) << 24);
        // 找 data 段
        int pos = 12;
        while (pos + 8 <= a.length) {
            long sz = (a[pos + 4] & 0xFFL) | ((a[pos + 5] & 0xFFL) << 8)
                | ((a[pos + 6] & 0xFFL) << 16) | ((a[pos + 7] & 0xFFL) << 24);
            if (a[pos] == 'd' && a[pos + 1] == 'a' && a[pos + 2] == 't' && a[pos + 3] == 'a') {
                if (byteRate <= 0) return -1;
                long avail = Math.min(sz, a.length - pos - 8);
                return avail * 1000 / byteRate;
            }
            if (sz < 0 || pos + 8 + sz > a.length + 8) break;
            pos += 8 + sz + (sz & 1);
        }
        return -1;
    }

    private static long mp4DurationMs(byte[] a) {
        // 找 mvhd：version0 时 timescale/duration 各 4 字节，version1 各 8/4
        for (int i = 0; i + 32 < a.length; i++) {
            if (a[i] == 'm' && a[i + 1] == 'v' && a[i + 2] == 'h' && a[i + 3] == 'd') {
                int p = i + 4;
                int ver = a[p] & 0xFF;
                long timescale, duration;
                if (ver == 1) {
                    timescale = u32be(a, p + 20);
                    duration = u64be(a, p + 24);
                } else {
                    timescale = u32be(a, p + 12);
                    duration = u32be(a, p + 16);
                }
                if (timescale <= 0 || duration <= 0) return -1;
                return duration * 1000 / timescale;
            }
        }
        return -1;
    }

    private static long u32be(byte[] a, int p) {
        return ((long) (a[p] & 0xFF) << 24) | ((a[p + 1] & 0xFF) << 16)
            | ((a[p + 2] & 0xFF) << 8) | (a[p + 3] & 0xFF);
    }
    private static long u64be(byte[] a, int p) {
        return (u32be(a, p) << 32) | u32be(a, p + 4);
    }

    /** 头部解析结果：不靠解码器，纯按格式结构算出的信息。 */
    static class HeaderInfo {
        String format = "";
        long durationMs = -1;
        int sampleRate = 0;
        int channels = 0;
        boolean structureOk = false; // 帧/块结构真验过（不是只看文件头四个字节）
        String detail = "";
    }

    /** ID3 标签总长（含头），不是 ID3 返回 0；v2.4 footer 标志再加 10。 */
    static int id3TagLength(byte[] a) {
        if (a == null || a.length < 10 || a[0] != 'I' || a[1] != 'D' || a[2] != '3') return 0;
        int sz = ((a[6] & 0x7F) << 21) | ((a[7] & 0x7F) << 14)
            | ((a[8] & 0x7F) << 7) | (a[9] & 0x7F);
        int total = 10 + sz;
        if ((a[5] & 0x10) != 0) total += 10; // footer
        return total <= a.length ? total : 0;
    }

    /** 纯头部/结构解析：识别 ID3 后面的真实内芯，算实际时长/采样率/声道。
     *  背景：NCM 元信息 format 可能和解密出的内芯不一致（如元信息写 mp3、
     *  内芯其实是 FLAC），旧版按元信息把 ID3 拼到 FLAC 头上，Android
     *  MediaExtractor 按 MP3 找帧同步找不到就报「没有音频轨道」，文件本身
     *  其实完好。所以验证不能只靠 MediaExtractor 一票否决。 */
    static HeaderInfo parseHeaderInfo(byte[] a) {
        HeaderInfo hi = new HeaderInfo();
        if (a == null || a.length < 64) return hi;
        int off = id3TagLength(a);
        byte[] inner = a;
        if (off > 0 && off < a.length) {
            inner = new byte[a.length - off];
            System.arraycopy(a, off, inner, 0, inner.length);
            String innerFmt = sniff(inner);
            if (!innerFmt.isEmpty() && !"mp3".equals(innerFmt))
                hi.detail = "ID3标签后是" + innerFmt.toUpperCase(Locale.ROOT) + "内芯";
        }
        hi.format = sniff(inner);
        if (hi.format.isEmpty()) return hi;
        try {
            if ("flac".equals(hi.format)) {
                hi.durationMs = flacDurationMs(inner);
                if (inner.length >= 42) {
                    int p = 8; // fLaC(4)+块头(4)，STREAMINFO 数据起点
                    hi.sampleRate = ((inner[p + 10] & 0xFF) << 12)
                        | ((inner[p + 11] & 0xFF) << 4) | ((inner[p + 12] & 0xF0) >> 4);
                    hi.channels = ((inner[p + 12] >> 1) & 0x7) + 1;
                }
                // 跳过全部元数据块，验第一帧同步字 0xFFF8~0xFFFB
                int pos = 4;
                while (pos + 4 <= inner.length) {
                    boolean last = (inner[pos] & 0x80) != 0;
                    int blockLen = ((inner[pos + 1] & 0xFF) << 16)
                        | ((inner[pos + 2] & 0xFF) << 8) | (inner[pos + 3] & 0xFF);
                    pos += 4 + blockLen;
                    if (last) break;
                    if (pos > inner.length) return hi;
                }
                if (pos + 2 <= inner.length
                        && (inner[pos] & 0xFF) == 0xFF && (inner[pos + 1] & 0xFE) == 0xF8)
                    hi.structureOk = hi.sampleRate > 0;
            } else if ("mp3".equals(hi.format) || "aac".equals(hi.format)) {
                hi.durationMs = actualDurationMs(a, hi.format);
                // 第一帧头取采样率/声道
                int pos = off;
                while (pos + 4 <= a.length) {
                    int h = ((a[pos] & 0xFF) << 24) | ((a[pos + 1] & 0xFF) << 16)
                        | ((a[pos + 2] & 0xFF) << 8) | (a[pos + 3] & 0xFF);
                    if ((h >>> 21) == 0x7FF && ((h >> 17) & 3) == 1 && ((h >> 19) & 3) != 1) {
                        int version = (h >> 19) & 3, srIdx = (h >> 10) & 3;
                        if (srIdx != 3) {
                            hi.sampleRate = MP3_RATES[srIdx];
                            if (version == 2) hi.sampleRate /= 2;
                            else if (version == 0) hi.sampleRate /= 4;
                            hi.channels = ((h >> 6) & 3) == 3 ? 1 : 2;
                        }
                        break;
                    }
                    pos++;
                }
                hi.structureOk = hi.durationMs > 0 && hi.sampleRate > 0;
            } else if ("wav".equals(hi.format)) {
                hi.durationMs = wavDurationMs(inner);
                if (inner.length >= 44) {
                    hi.channels = (inner[22] & 0xFF) | ((inner[23] & 0xFF) << 8);
                    hi.sampleRate = (inner[24] & 0xFF) | ((inner[25] & 0xFF) << 8)
                        | ((inner[26] & 0xFF) << 16) | ((inner[27] & 0xFF) << 24);
                }
                hi.structureOk = hi.durationMs > 0 && hi.sampleRate > 0;
            } else if ("m4a".equals(hi.format)) {
                hi.durationMs = mp4DurationMs(inner);
                for (int i = 0; i + 36 < inner.length; i++) {
                    if (inner[i] == 'm' && inner[i + 1] == 'p' && inner[i + 2] == '4' && inner[i + 3] == 'a') {
                        int p = i + 4;
                        hi.channels = ((inner[p + 16] & 0xFF) << 8) | (inner[p + 17] & 0xFF);
                        hi.sampleRate = (int) (u32be(inner, p + 24) >> 16);
                        break;
                    }
                }
                hi.structureOk = hi.durationMs > 0;
            } else if ("ogg".equals(hi.format)) {
                hi.durationMs = oggDurationMs(inner);
                hi.sampleRate = oggSampleRate(inner);
                hi.structureOk = hi.durationMs > 0 && hi.sampleRate > 0;
            }
        } catch (Exception ignored) {}
        return hi;
    }

    private static int oggSampleRate(byte[] a) {
        String head = new String(a, 0, Math.min(a.length, 4096),
            java.nio.charset.StandardCharsets.ISO_8859_1);
        if (head.contains("OpusHead")) return 48000;
        int i = head.indexOf("\u0001vorbis");
        if (i >= 0 && i + 16 <= a.length) {
            int p = i + 7 + 4 + 1; // 签名+版本+声道，接着 4 字节采样率 LE
            return (a[p] & 0xFF) | ((a[p + 1] & 0xFF) << 8)
                | ((a[p + 2] & 0xFF) << 16) | ((a[p + 3] & 0xFF) << 24);
        }
        return 0;
    }

    private static long oggDurationMs(byte[] a) {
        int rate = oggSampleRate(a);
        if (rate <= 0) return -1;
        // 最后一页 OggS 的 granule position 就是总采样数
        for (int i = a.length - 27; i >= 0; i--) {
            if (a[i] == 'O' && a[i + 1] == 'g' && a[i + 2] == 'g' && a[i + 3] == 'S') {
                long granule = 0;
                for (int k = 7; k >= 0; k--) granule = (granule << 8) | (a[i + 6 + k] & 0xFFL);
                if (granule > 0) return granule * 1000 / rate;
                return -1;
            }
        }
        return -1;
    }

    static String headDiag(byte[] a) {
        if (a == null || a.length == 0) return "无数据";
        StringBuilder hex = new StringBuilder(), asc = new StringBuilder();
        int n = Math.min(8, a.length);
        for (int i = 0; i < n; i++) {
            if (i > 0) hex.append(' ');
            hex.append(String.format(Locale.ROOT, "%02X", a[i] & 0xFF));
            char c = (char) (a[i] & 0xFF);
            asc.append(c >= 32 && c < 127 ? c : '·');
        }
        return hex + "「" + asc + "」";
    }

    static String diagOf(Result r, byte[] bytes, HeaderInfo hi,
                         long expectedMs, String extractorProblem) {
        StringBuilder d = new StringBuilder("诊断：格式");
        d.append(hi != null && !hi.format.isEmpty() ? hi.format : r.format);
        d.append("，大小").append(r.size).append("字节");
        d.append("，文件头").append(headDiag(bytes));
        if (hi != null) {
            if (!hi.detail.isEmpty()) d.append("，").append(hi.detail);
            d.append("，头部解析时长");
            d.append(hi.durationMs > 0 ? (hi.durationMs / 1000) + "秒" : "算不出");
            if (hi.sampleRate > 0) d.append("，采样率").append(hi.sampleRate);
        }
        if (expectedMs > 0) d.append("，期望时长").append(expectedMs / 1000).append("秒");
        if (extractorProblem != null) d.append("，解码器：").append(extractorProblem);
        return d.toString();
    }

    /** MediaExtractor 不认时的降级判定：头部结构验过且实际时长差 ≤5 秒判好，
     *  并记录降级原因；头部也无效/时长真差超 5 秒/读不到帧才判坏，带诊断。 */
    static Result fallbackByHeader(Result r, byte[] bytes, long expectedMs,
                                   String extractorProblem) {
        HeaderInfo hi = parseHeaderInfo(bytes);
        String diag = diagOf(r, bytes, hi, expectedMs, extractorProblem);
        // 大文件只读了头部：MP3/WAV/OGG 头部时长算不全，不能拿截断时长判坏
        boolean truncated = r.size > 0 && bytes.length < r.size;
        if (truncated && hi.sampleRate > 0 && ("mp3".equals(hi.format)
                || "aac".equals(hi.format) || "wav".equals(hi.format)
                || "ogg".equals(hi.format))) hi.structureOk = true;
        if (hi.structureOk) {
            String dp = truncated && !"flac".equals(hi.format) && !"m4a".equals(hi.format)
                ? null : durationProblem(hi.durationMs, expectedMs);
            if (dp == null) {
                r.ok = true;
                r.format = hi.format;
                r.durationMs = hi.durationMs;
                r.sampleRate = hi.sampleRate;
                r.channels = hi.channels;
                r.note = "解码器没认出轨道，已按文件头解析验证通过（" + extractorProblem + "）";
                r.diag = diag;
                return r;
            }
            Result bad = Result.bad(dp + "（" + diag + "）");
            bad.diag = diag;
            return bad;
        }
        Result bad = Result.bad(extractorProblem + "，文件头解析也没通过（" + diag + "）");
        bad.diag = diag;
        return bad;
    }

    /** 完整验证一个本地文件成品：头 + 结构 + 解码器打开 + 时长/采样率 + 第一帧。 */
    static Result checkFile(File f, boolean requireFaststart) {
        return checkFile(f, requireFaststart, 0);
    }

    // 头部降级解析要读全文件算实际时长；超大文件只读头尾，降级时如实算不出
    static final long FULL_READ_CAP = 48L * 1024 * 1024; // 超清母带等大文件只读头，整读会爆内存闪退

    static byte[] readFileBytes(File f, long size) throws Exception {
        if (size > FULL_READ_CAP) {
            byte[] head = new byte[8192];
            try (FileInputStream is = new FileInputStream(f)) {
                int off = 0, n;
                while (off < head.length && (n = is.read(head, off, head.length - off)) > 0) off += n;
            }
            return head;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream((int) Math.min(size, 1 << 24));
        try (FileInputStream is = new FileInputStream(f)) {
            byte[] buf = new byte[65536];
            int n;
            while ((n = is.read(buf)) > 0) out.write(buf, 0, n);
        }
        return out.toByteArray();
    }

    static Result checkFile(File f, boolean requireFaststart, long expectedDurationMs) {
        if (f == null || !f.exists()) return Result.bad("文件不存在");
        long size = f.length();
        byte[] bytes;
        try {
            bytes = readFileBytes(f, size);
        } catch (Exception e) {
            return Result.bad("读不了文件：" + e.getMessage());
        }
        Result r = checkHeader(bytes, size, f.getName());
        if (!r.ok) {
            r.diag = diagOf(r, bytes, parseHeaderInfo(bytes), expectedDurationMs, null);
            r.reason = r.reason + "（" + r.diag + "）";
            return r;
        }
        r.size = size;
        // 三维声/各平台加密格式：系统解码器不认是正常的，本地有解码/解密，不判坏
        if ("av3a".equals(r.format) || EncryptedAudio.isEncrypted(f.getName())) return r;
        if ("m4a".equals(r.format)) {
            String p = mp4Problem(f, requireFaststart);
            if (p != null) {
                Result bad = Result.bad(p);
                bad.diag = diagOf(r, bytes, parseHeaderInfo(bytes), expectedDurationMs, null);
                bad.reason = p + "（" + bad.diag + "）";
                return bad;
            }
        }
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(f.getAbsolutePath());
            return finishWithExtractor(ex, r, expectedDurationMs, bytes);
        } catch (Exception e) {
            return fallbackByHeader(r, bytes, expectedDurationMs,
                "解码器打不开这个文件（" + e.getClass().getSimpleName() + "）");
        } finally {
            try { ex.release(); } catch (Exception ignored) {}
        }
    }

    static Result checkFile(File f) { return checkFile(f, false); }

    /** 验证 Uri 指向的文件（本地列表扫描 / 保存后回读）。NCM 走 NCM 专用检测。 */
    static Result checkUri(Context ctx, Uri uri, String nameHint) {
        return checkUri(ctx, uri, nameHint, 0);
    }

    static Result checkUri(Context ctx, Uri uri, String nameHint, long expectedDurationMs) {
        String name = nameHint == null ? "" : nameHint;
        boolean isNcm = name.toLowerCase(Locale.ROOT).endsWith(".ncm")
                || Uri.decode(uri.toString()).toLowerCase(Locale.ROOT).endsWith(".ncm");
        if (isNcm) {
            // 流式探针：只读头+音频头判格式/三维声，超清母带大文件不整读进内存
            try (InputStream in = "file".equals(uri.getScheme())
                    ? new FileInputStream(new File(uri.getPath()))
                    : ctx.getContentResolver().openInputStream(uri)) {
                if (in == null) return Result.bad("读不了这个 NCM 文件：打不开");
                MainActivity.Ncm.Probe probe = MainActivity.Ncm.probeStream(in);
                if (probe.problem != null) return Result.bad(probe.problem);
                Result r = Result.good("ncm");
                r.format = probe.format;
                return r;
            } catch (OutOfMemoryError e) {
                return Result.bad("文件太大，检测时内存不足");
            } catch (Exception e) {
                return Result.bad("读不了这个 NCM 文件：" + e.getMessage());
            }
        }
        // 读全文件（头部降级解析要算实际时长；超上限只留头部，大小照实数）
        long size = 0;
        byte[] bytes;
        try {
            if ("file".equals(uri.getScheme())) {
                File f = new File(uri.getPath());
                if (!f.exists()) return Result.bad("文件没了");
                return checkFile(f, false, expectedDurationMs);
            }
            try (InputStream is = ctx.getContentResolver().openInputStream(uri)) {
                if (is == null) return Result.bad("文件打不开（可能被删了）");
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                int n;
                while ((n = is.read(buf)) > 0) {
                    size += n;
                    if (out.size() <= FULL_READ_CAP) out.write(buf, 0, n);
                }
                bytes = out.toByteArray();
            }
        } catch (Exception e) {
            return Result.bad("文件打不开：" + e.getMessage());
        }
        Result r = checkHeader(bytes, size, name);
        if (!r.ok) {
            r.diag = diagOf(r, bytes, parseHeaderInfo(bytes), expectedDurationMs, null);
            r.reason = r.reason + "（" + r.diag + "）";
            return r;
        }
        r.size = size;
        if ("av3a".equals(r.format) || EncryptedAudio.isEncrypted(name)) return r;
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(ctx, uri, null);
            return finishWithExtractor(ex, r, expectedDurationMs, bytes);
        } catch (Exception e) {
            return fallbackByHeader(r, bytes, expectedDurationMs,
                "解码器打不开这个文件（" + e.getClass().getSimpleName() + "）");
        } finally {
            try { ex.release(); } catch (Exception ignored) {}
        }
    }

    private static Result finishWithExtractor(MediaExtractor ex, Result r,
                                              long expectedDurationMs, byte[] bytes) {
        int track = -1;
        MediaFormat fmt = null;
        StringBuilder mimes = new StringBuilder();
        int trackCount = 0;
        try { trackCount = ex.getTrackCount(); } catch (Exception ignored) {}
        for (int i = 0; i < trackCount; i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String mime = f.getString(MediaFormat.KEY_MIME);
            if (mimes.length() > 0) mimes.append('/');
            mimes.append(mime == null ? "?" : mime);
            if (track < 0 && mime != null && mime.startsWith("audio/")) { track = i; fmt = f; }
        }
        // 解码器不认不等于文件坏：降级用头部结构解析判定，原因记录在 note/diag
        if (track < 0)
            return fallbackByHeader(r, bytes, expectedDurationMs,
                "文件里没有音频轨道（轨道数" + trackCount
                    + (mimes.length() > 0 ? "：" + mimes : "") + "）");
        try {
            if (fmt.containsKey(MediaFormat.KEY_DURATION))
                r.durationMs = fmt.getLong(MediaFormat.KEY_DURATION) / 1000;
            if (fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE))
                r.sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE);
            if (fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT))
                r.channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT);
        } catch (Exception ignored) {}
        if (r.durationMs <= 0)
            return fallbackByHeader(r, bytes, expectedDurationMs, "解码器读不出时长");
        if (r.sampleRate <= 0)
            return fallbackByHeader(r, bytes, expectedDurationMs, "解码器读不出采样率");
        // 实际时长 vs 期望时长：差 ≤5 秒正常，短超 5 秒才判截断；不拿大小估算判死。
        // 解码器时长也可能被 VBR 头误导，头部逐帧时长在容差内时以头部为准。
        String dp = durationProblem(r.durationMs, expectedDurationMs);
        if (dp != null)
            return fallbackByHeader(r, bytes, expectedDurationMs,
                "解码器时长" + (r.durationMs / 1000) + "秒与期望差超5秒");
        // 能读到第一帧采样才算真能播；读不到先降级头部判定，不一票否决
        try {
            ex.selectTrack(track);
            java.nio.ByteBuffer buf = java.nio.ByteBuffer.allocate(256 * 1024);
            int n = ex.readSampleData(buf, 0);
            if (n <= 0)
                return fallbackByHeader(r, bytes, expectedDurationMs, "解码器读不到音频数据帧");
        } catch (Exception e) {
            return fallbackByHeader(r, bytes, expectedDurationMs,
                "读音频数据失败：" + e.getClass().getSimpleName());
        }
        r.ok = true;
        return r;
    }

    static byte[] readAll(Context ctx, Uri uri) throws Exception {
        InputStream in = "file".equals(uri.getScheme())
            ? new FileInputStream(new File(uri.getPath()))
            : ctx.getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("打不开文件");
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toByteArray();
        } finally { in.close(); }
    }
}
