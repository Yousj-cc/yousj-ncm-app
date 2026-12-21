package cc.yousj.ncm;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 转换/解密输出的标签+封面嵌入（v1.6.2，自己实现，不搬上游代码）。
 * 背景：原格式直出以前只有 MP3 走 Id3.embed，FLAC 等直接拷贝解密字节，
 * 封面/歌手全丢（用户真机：转换器列表有封面，保存后播放器没封面）。
 * 现在所有输出落盘前统一走这里：
 *  mp3  -> ID3v2.3 TIT2/TPE1/TALB/APIC
 *  flac -> Vorbis comment TITLE/ARTIST/ALBUM + PICTURE 块
 *  m4a/mp4 -> ©nam/©ART/©alb/covr
 *  ogg/opus -> Vorbis/Opus comment + METADATA_BLOCK_PICTURE
 *  wav  -> LIST INFO (INAM/IART/IPRD) + id3 chunk（内含 APIC）
 *  webm 等无标准封面容器：返回 false 如实不嵌，不假装。
 * 同时提供 readMeta 自写解析，给播放器在 MediaMetadataRetriever
 * 读不到内嵌图时兜底（尤其 FLAC PICTURE）。
 */
final class AudioTags {
    private AudioTags() {}

    static class Meta {
        String title, artist, album;
        byte[] cover;
        boolean any() {
            return (title != null && !title.isEmpty())
                || (artist != null && !artist.isEmpty())
                || (album != null && !album.isEmpty())
                || (cover != null && cover.length > 0);
        }
    }

    /** 就地嵌入：写临时文件成功后替换原文件。失败不破坏原文件，返回 false。 */
    static boolean embedInPlace(File f, String ext, String title, String artist,
                                String album, byte[] cover) {
        if (f == null || !f.exists() || f.length() == 0) return false;
        Meta m = new Meta();
        m.title = title; m.artist = artist; m.album = album; m.cover = cover;
        if (!m.any()) return false;
        String e = ext == null ? "" : ext.toLowerCase(Locale.ROOT);
        if (e.isEmpty()) e = sniffExt(f);
        File tmp = new File(f.getParentFile(), f.getName() + ".tagtmp");
        try {
            boolean ok;
            switch (e) {
                case "mp3": ok = embedMp3(f, tmp, m); break;
                case "flac": ok = embedFlac(f, tmp, m); break;
                case "m4a": case "mp4": case "aac": ok = embedMp4(f, tmp, m); break;
                case "ogg": case "oga": case "opus": ok = embedOgg(f, tmp, m); break;
                case "wav": ok = embedWav(f, tmp, m); break;
                default: return false; // webm/ape/wma 等无标准封面，如实不嵌
            }
            if (!ok || !tmp.exists() || tmp.length() == 0) { tmp.delete(); return false; }
            if (!tmp.renameTo(f)) {
                copy(tmp, f);
                tmp.delete();
            }
            return true;
        } catch (Exception ex) {
            tmp.delete();
            return false;
        }
    }

    static String sniffExt(File f) {
        try (InputStream in = new FileInputStream(f)) {
            byte[] h = new byte[16];
            int n = in.read(h);
            if (n < 4) return "";
            String s = new String(h, 0, Math.min(n, 12), StandardCharsets.US_ASCII);
            if (s.startsWith("fLaC")) return "flac";
            if (s.startsWith("OggS")) return "ogg";
            if (s.startsWith("RIFF") && s.contains("WAVE")) return "wav";
            if (s.startsWith("ID3")) return "mp3";
            if (n >= 8 && "ftyp".equals(new String(h, 4, 4, StandardCharsets.US_ASCII))) return "m4a";
            if ((h[0] & 0xFF) == 0xFF && (h[1] & 0xE0) == 0xE0) return "mp3";
        } catch (Exception ignored) {}
        return "";
    }

    // ---------- 通用 ----------
    static void copy(File a, File b) throws Exception {
        try (InputStream in = new BufferedInputStream(new FileInputStream(a), 262144);
             OutputStream out = new BufferedOutputStream(new FileOutputStream(b), 262144)) {
            byte[] buf = new byte[262144]; int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        }
    }
    static void copyRange(InputStream in, OutputStream out, long len) throws Exception {
        byte[] buf = new byte[262144];
        long left = len;
        while (left > 0) {
            int n = in.read(buf, 0, (int) Math.min(buf.length, left));
            if (n < 0) throw new Exception("文件被截断");
            out.write(buf, 0, n); left -= n;
        }
    }
    static byte[] readExact(InputStream in, int n) throws Exception {
        byte[] b = new byte[n]; int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new Exception("文件被截断");
            off += r;
        }
        return b;
    }
    static String coverMime(byte[] c) {
        if (c != null && c.length > 8 && c[1] == 'P' && c[2] == 'N' && c[3] == 'G')
            return "image/png";
        return "image/jpeg";
    }
    /** 封面宽高（JPEG SOF / PNG IHDR），读不到返回 {0,0}。 */
    static int[] coverDims(byte[] c) {
        try {
            if (c.length > 24 && c[1] == 'P' && c[2] == 'N' && c[3] == 'G') {
                int w = be32(c, 16), h = be32(c, 20);
                return new int[]{w, h};
            }
            if (c.length > 4 && (c[0] & 0xFF) == 0xFF && (c[1] & 0xFF) == 0xD8) {
                int i = 2;
                while (i + 9 < c.length) {
                    if ((c[i] & 0xFF) != 0xFF) { i++; continue; }
                    int marker = c[i + 1] & 0xFF;
                    if (marker >= 0xC0 && marker <= 0xCF && marker != 0xC4 && marker != 0xC8 && marker != 0xCC) {
                        int h = ((c[i + 5] & 0xFF) << 8) | (c[i + 6] & 0xFF);
                        int w = ((c[i + 7] & 0xFF) << 8) | (c[i + 8] & 0xFF);
                        return new int[]{w, h};
                    }
                    int len = ((c[i + 2] & 0xFF) << 8) | (c[i + 3] & 0xFF);
                    if (len < 2) break;
                    i += 2 + len;
                }
            }
        } catch (Exception ignored) {}
        return new int[]{0, 0};
    }
    static int be32(byte[] b, int o) {
        return ((b[o] & 0xFF) << 24) | ((b[o + 1] & 0xFF) << 16)
             | ((b[o + 2] & 0xFF) << 8) | (b[o + 3] & 0xFF);
    }
    static long be64(byte[] b, int o) {
        long v = 0;
        for (int i = 0; i < 8; i++) v = (v << 8) | (b[o + i] & 0xFF);
        return v;
    }
    static int le32(byte[] b, int o) {
        return (b[o] & 0xFF) | ((b[o + 1] & 0xFF) << 8)
             | ((b[o + 2] & 0xFF) << 16) | ((b[o + 3] & 0xFF) << 24);
    }
    static void putBe32(ByteArrayOutputStream o, int v) {
        o.write((v >> 24) & 0xFF); o.write((v >> 16) & 0xFF);
        o.write((v >> 8) & 0xFF); o.write(v & 0xFF);
    }
    static void putLe32(ByteArrayOutputStream o, int v) {
        o.write(v & 0xFF); o.write((v >> 8) & 0xFF);
        o.write((v >> 16) & 0xFF); o.write((v >> 24) & 0xFF);
    }

    // ---------- MP3 ID3v2.3 ----------
    static byte[] id3Tag(Meta m) throws Exception {
        ByteArrayOutputStream frames = new ByteArrayOutputStream();
        if (notEmpty(m.title)) frames.write(id3Text("TIT2", m.title));
        if (notEmpty(m.artist)) frames.write(id3Text("TPE1", m.artist));
        if (notEmpty(m.album)) frames.write(id3Text("TALB", m.album));
        if (m.cover != null && m.cover.length > 0) frames.write(id3Apic(m.cover));
        byte[] fb = frames.toByteArray();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[]{'I', 'D', '3', 3, 0, 0,
            (byte) ((fb.length >> 21) & 0x7F), (byte) ((fb.length >> 14) & 0x7F),
            (byte) ((fb.length >> 7) & 0x7F), (byte) (fb.length & 0x7F)});
        out.write(fb);
        return out.toByteArray();
    }
    static boolean notEmpty(String s) { return s != null && !s.isEmpty(); }
    static byte[] id3Text(String id, String text) throws Exception {
        byte[] t = text.getBytes(StandardCharsets.UTF_16); // 带 BOM
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write(id.getBytes(StandardCharsets.US_ASCII));
        int len = t.length + 1;
        f.write(new byte[]{(byte) (len >> 24), (byte) (len >> 16), (byte) (len >> 8), (byte) len, 0, 0, 1});
        f.write(t);
        return f.toByteArray();
    }
    static byte[] id3Apic(byte[] cover) throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write(0);
        body.write(coverMime(cover).getBytes(StandardCharsets.US_ASCII)); body.write(0);
        body.write(3); // front cover
        body.write(0);
        body.write(cover);
        byte[] b = body.toByteArray();
        ByteArrayOutputStream f = new ByteArrayOutputStream();
        f.write("APIC".getBytes(StandardCharsets.US_ASCII));
        f.write(new byte[]{(byte) (b.length >> 24), (byte) (b.length >> 16),
            (byte) (b.length >> 8), (byte) b.length, 0, 0});
        f.write(b);
        return f.toByteArray();
    }
    static boolean embedMp3(File in, File out, Meta m) throws Exception {
        long skip = 0;
        try (RandomAccessFile raf = new RandomAccessFile(in, "r")) {
            byte[] h = new byte[10];
            if (raf.read(h) == 10 && h[0] == 'I' && h[1] == 'D' && h[2] == '3') {
                int sz = ((h[6] & 0x7F) << 21) | ((h[7] & 0x7F) << 14)
                       | ((h[8] & 0x7F) << 7) | (h[9] & 0x7F);
                skip = 10L + sz + (((h[5] & 0x10) != 0) ? 10 : 0);
                if (skip > in.length()) skip = 0;
            }
        }
        try (InputStream is = new BufferedInputStream(new FileInputStream(in), 262144);
             OutputStream os = new BufferedOutputStream(new FileOutputStream(out), 262144)) {
            os.write(id3Tag(m));
            long left = skip;
            while (left > 0) {
                long s = is.skip(left);
                if (s <= 0) { if (is.read() < 0) break; s = 1; }
                left -= s;
            }
            byte[] buf = new byte[262144]; int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
        }
        return true;
    }

    // ---------- FLAC ----------
    static byte[] flacPictureBlock(byte[] cover) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        putBe32(b, 3); // front cover
        byte[] mime = coverMime(cover).getBytes(StandardCharsets.US_ASCII);
        putBe32(b, mime.length); b.write(mime);
        putBe32(b, 0); // desc
        int[] d = coverDims(cover);
        putBe32(b, d[0]); putBe32(b, d[1]); putBe32(b, 24); putBe32(b, 0);
        putBe32(b, cover.length); b.write(cover);
        return b.toByteArray();
    }
    static byte[] vorbisComment(String vendor, Map<String, String> tags) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] v = vendor.getBytes(StandardCharsets.UTF_8);
        putLe32(b, v.length); b.write(v);
        putLe32(b, tags.size());
        for (Map.Entry<String, String> e : tags.entrySet()) {
            byte[] s = (e.getKey() + "=" + e.getValue()).getBytes(StandardCharsets.UTF_8);
            putLe32(b, s.length); b.write(s);
        }
        return b.toByteArray();
    }
    static Map<String, String> tagMap(Meta m) {
        Map<String, String> t = new LinkedHashMap<>();
        if (notEmpty(m.title)) t.put("TITLE", m.title);
        if (notEmpty(m.artist)) t.put("ARTIST", m.artist);
        if (notEmpty(m.album)) t.put("ALBUM", m.album);
        return t;
    }
    static boolean embedFlac(File in, File out, Meta m) throws Exception {
        try (InputStream is = new BufferedInputStream(new FileInputStream(in), 262144);
             OutputStream os = new BufferedOutputStream(new FileOutputStream(out), 262144)) {
            byte[] magic = readExact(is, 4);
            if (!"fLaC".equals(new String(magic, StandardCharsets.US_ASCII))) return false;
            List<byte[]> keep = new ArrayList<>(); // 每项: type(1)+data
            boolean last = false;
            while (!last) {
                byte[] hdr = readExact(is, 4);
                last = (hdr[0] & 0x80) != 0;
                int type = hdr[0] & 0x7F;
                int len = ((hdr[1] & 0xFF) << 16) | ((hdr[2] & 0xFF) << 8) | (hdr[3] & 0xFF);
                byte[] data = readExact(is, len);
                if (type == 4 || type == 6 || type == 1) continue; // 旧 comment/封面/padding 丢弃重写
                ByteArrayOutputStream e = new ByteArrayOutputStream();
                e.write(type); e.write(data);
                keep.add(e.toByteArray());
            }
            if (keep.isEmpty() || keep.get(0)[0] != 0) return false; // 无 STREAMINFO 不是合法 FLAC
            List<byte[]> blocks = new ArrayList<>();
            blocks.add(keep.get(0));
            ByteArrayOutputStream vc = new ByteArrayOutputStream();
            vc.write(4); vc.write(vorbisComment("YousjNCM", tagMap(m)));
            blocks.add(vc.toByteArray());
            if (m.cover != null && m.cover.length > 0) {
                ByteArrayOutputStream pic = new ByteArrayOutputStream();
                pic.write(6); pic.write(flacPictureBlock(m.cover));
                blocks.add(pic.toByteArray());
            }
            for (int i = 1; i < keep.size(); i++) blocks.add(keep.get(i));
            ByteArrayOutputStream pad = new ByteArrayOutputStream();
            pad.write(1); pad.write(new byte[8192]);
            blocks.add(pad.toByteArray());
            os.write(magic);
            for (int i = 0; i < blocks.size(); i++) {
                byte[] blk = blocks.get(i);
                int type = blk[0] & 0x7F;
                int len = blk.length - 1;
                os.write((i == blocks.size() - 1 ? 0x80 : 0) | type);
                os.write((len >> 16) & 0xFF); os.write((len >> 8) & 0xFF); os.write(len & 0xFF);
                os.write(blk, 1, len);
            }
            byte[] buf = new byte[262144]; int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
        }
        return true;
    }

    // ---------- MP4 / M4A ----------
    static class Box {
        String type; long start; long size; int headerLen;
    }
    static List<Box> readBoxes(RandomAccessFile raf, long from, long to) throws Exception {
        List<Box> list = new ArrayList<>();
        long pos = from;
        while (pos + 8 <= to) {
            raf.seek(pos);
            byte[] h = new byte[16];
            int got = raf.read(h);
            if (got < 8) break;
            long size = be32(h, 0) & 0xFFFFFFFFL;
            String type = new String(h, 4, 4, StandardCharsets.ISO_8859_1);
            int headerLen = 8;
            if (size == 1) { size = be64(h, 8); headerLen = 16; }
            else if (size == 0) size = to - pos;
            if (size < headerLen || pos + size > to + 8) break;
            Box b = new Box();
            b.type = type; b.start = pos; b.size = size; b.headerLen = headerLen;
            list.add(b);
            pos += size;
        }
        return list;
    }
    static byte[] boxBytes(String type, byte[] payload) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        putBe32(o, payload.length + 8);
        o.write(type.getBytes(StandardCharsets.ISO_8859_1));
        o.write(payload);
        return o.toByteArray();
    }
    static byte[] ilstItem(String type, int dataType, byte[] payload) throws Exception {
        ByteArrayOutputStream data = new ByteArrayOutputStream();
        putBe32(data, dataType); putBe32(data, 0); data.write(payload);
        return boxBytes(type, boxBytes("data", data.toByteArray()));
    }
    /** 在 moov 字节里找/建 udta/meta/ilst 并写入标签，返回新 moov 字节。 */
    static byte[] patchMoov(byte[] moov, Meta m) throws Exception {
        // moov 子盒
        List<int[]> children = new ArrayList<>(); // typeOff,start,size
        int pos = 8;
        while (pos + 8 <= moov.length) {
            long size = be32(moov, pos) & 0xFFFFFFFFL;
            int headerLen = 8;
            if (size == 1) { size = be64(moov, pos + 8); headerLen = 16; }
            if (size < headerLen || pos + size > moov.length) break;
            children.add(new int[]{pos, (int) size, headerLen});
            pos += size;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[8]); // moov 头占位
        boolean wroteUdta = false;
        for (int[] c : children) {
            String type = new String(moov, c[0] + 4, 4, StandardCharsets.ISO_8859_1);
            if ("udta".equals(type)) {
                out.write(patchUdta(Arrays.copyOfRange(moov, c[0], c[0] + c[1]), m));
                wroteUdta = true;
            } else {
                out.write(moov, c[0], c[1]);
            }
        }
        if (!wroteUdta) out.write(patchUdta(boxBytes("udta", new byte[0]), m));
        byte[] r = out.toByteArray();
        r[0] = (byte) (r.length >> 24); r[1] = (byte) (r.length >> 16);
        r[2] = (byte) (r.length >> 8); r[3] = (byte) r.length;
        System.arraycopy("moov".getBytes(StandardCharsets.ISO_8859_1), 0, r, 4, 4);
        return r;
    }
    static byte[] patchUdta(byte[] udta, Meta m) throws Exception {
        List<int[]> children = new ArrayList<>();
        int pos = 8;
        while (pos + 8 <= udta.length) {
            long size = be32(udta, pos) & 0xFFFFFFFFL;
            int headerLen = 8;
            if (size == 1) { size = be64(udta, pos + 8); headerLen = 16; }
            if (size < headerLen || pos + size > udta.length) break;
            children.add(new int[]{pos, (int) size, headerLen});
            pos += size;
        }
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[8]);
        boolean wroteMeta = false;
        for (int[] c : children) {
            String type = new String(udta, c[0] + 4, 4, StandardCharsets.ISO_8859_1);
            if ("meta".equals(type)) {
                out.write(patchMeta(Arrays.copyOfRange(udta, c[0], c[0] + c[1]), m));
                wroteMeta = true;
            } else out.write(udta, c[0], c[1]);
        }
        if (!wroteMeta) {
            // 新建 meta: version/flags + hdlr(mdir) + ilst
            ByteArrayOutputStream metaPayload = new ByteArrayOutputStream();
            metaPayload.write(new byte[4]);
            ByteArrayOutputStream hdlr = new ByteArrayOutputStream();
            hdlr.write(new byte[4]); putBe32(hdlr, 0);
            hdlr.write("mdir".getBytes(StandardCharsets.ISO_8859_1));
            hdlr.write(new byte[12]); hdlr.write(0);
            metaPayload.write(boxBytes("hdlr", hdlr.toByteArray()));
            metaPayload.write(buildIlst(m, null));
            out.write(boxBytes("meta", metaPayload.toByteArray()));
        }
        byte[] r = out.toByteArray();
        r[0] = (byte) (r.length >> 24); r[1] = (byte) (r.length >> 16);
        r[2] = (byte) (r.length >> 8); r[3] = (byte) r.length;
        System.arraycopy("udta".getBytes(StandardCharsets.ISO_8859_1), 0, r, 4, 4);
        return r;
    }
    static byte[] patchMeta(byte[] meta, Meta m) throws Exception {
        // meta: 8 头 + 4 version/flags + 子盒
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        out.write(new byte[8]);
        out.write(meta, 8, 4);
        int pos = 12;
        boolean wroteIlst = false;
        while (pos + 8 <= meta.length) {
            long size = be32(meta, pos) & 0xFFFFFFFFL;
            int headerLen = 8;
            if (size == 1) { size = be64(meta, pos + 8); headerLen = 16; }
            if (size < headerLen || pos + size > meta.length) break;
            String type = new String(meta, pos + 4, 4, StandardCharsets.ISO_8859_1);
            if ("ilst".equals(type)) {
                out.write(buildIlst(m, Arrays.copyOfRange(meta, pos, pos + (int) size)));
                wroteIlst = true;
            } else out.write(meta, pos, (int) size);
            pos += size;
        }
        if (!wroteIlst) out.write(buildIlst(m, null));
        byte[] r = out.toByteArray();
        r[0] = (byte) (r.length >> 24); r[1] = (byte) (r.length >> 16);
        r[2] = (byte) (r.length >> 8); r[3] = (byte) r.length;
        System.arraycopy("meta".getBytes(StandardCharsets.ISO_8859_1), 0, r, 4, 4);
        return r;
    }
    static byte[] buildIlst(Meta m, byte[] oldIlst) throws Exception {
        ByteArrayOutputStream items = new ByteArrayOutputStream();
        // 保留旧 ilst 里不冲突的条目
        if (oldIlst != null) {
            int pos = 8;
            while (pos + 8 <= oldIlst.length) {
                long size = be32(oldIlst, pos) & 0xFFFFFFFFL;
                if (size < 8 || pos + size > oldIlst.length) break;
                String type = new String(oldIlst, pos + 4, 4, StandardCharsets.ISO_8859_1);
                if (!"\u00A9nam".equals(type) && !"\u00A9ART".equals(type)
                        && !"aART".equals(type) && !"\u00A9alb".equals(type)
                        && !"covr".equals(type))
                    items.write(oldIlst, pos, (int) size);
                pos += size;
            }
        }
        if (notEmpty(m.title)) items.write(ilstItem("\u00A9nam", 1, m.title.getBytes(StandardCharsets.UTF_8)));
        if (notEmpty(m.artist)) {
            items.write(ilstItem("\u00A9ART", 1, m.artist.getBytes(StandardCharsets.UTF_8)));
            items.write(ilstItem("aART", 1, m.artist.getBytes(StandardCharsets.UTF_8)));
        }
        if (notEmpty(m.album)) items.write(ilstItem("\u00A9alb", 1, m.album.getBytes(StandardCharsets.UTF_8)));
        if (m.cover != null && m.cover.length > 0)
            items.write(ilstItem("covr", "image/png".equals(coverMime(m.cover)) ? 14 : 13, m.cover));
        return boxBytes("ilst", items.toByteArray());
    }
    /** moov 变大/变小后修正 stco/co64（仅当 moov 在 mdat 前时偏移才变）。 */
    static void fixChunkOffsets(byte[] moov, long delta) {
        if (delta == 0) return;
        for (int i = 0; i + 8 < moov.length; i++) {
            String t = new String(moov, i + 4, 4, StandardCharsets.ISO_8859_1);
            if ("stco".equals(t)) {
                long size = be32(moov, i) & 0xFFFFFFFFL;
                if (size < 16 || i + size > moov.length) continue;
                int count = be32(moov, i + 12);
                for (int k = 0; k < count; k++) {
                    int o = i + 16 + k * 4;
                    if (o + 4 > i + size) break;
                    long v = (be32(moov, o) & 0xFFFFFFFFL) + delta;
                    moov[o] = (byte) (v >> 24); moov[o + 1] = (byte) (v >> 16);
                    moov[o + 2] = (byte) (v >> 8); moov[o + 3] = (byte) v;
                }
                i += (int) size - 1;
            } else if ("co64".equals(t)) {
                long size = be32(moov, i) & 0xFFFFFFFFL;
                if (size < 16 || i + size > moov.length) continue;
                int count = be32(moov, i + 12);
                for (int k = 0; k < count; k++) {
                    int o = i + 16 + k * 8;
                    if (o + 8 > i + size) break;
                    long v = be64(moov, o) + delta;
                    for (int s = 0; s < 8; s++) moov[o + s] = (byte) (v >> (56 - 8 * s));
                }
                i += (int) size - 1;
            }
        }
    }
    static boolean embedMp4(File in, File out, Meta m) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(in, "r")) {
            List<Box> boxes = readBoxes(raf, 0, in.length());
            Box moov = null, mdat = null;
            for (Box b : boxes) {
                if ("moov".equals(b.type)) moov = b;
                if ("mdat".equals(b.type) && mdat == null) mdat = b;
            }
            if (moov == null || moov.size > 64L * 1024 * 1024) return false;
            byte[] moovBytes = new byte[(int) moov.size];
            raf.seek(moov.start);
            raf.readFully(moovBytes);
            byte[] newMoov = patchMoov(moovBytes, m);
            long delta = newMoov.length - moov.size;
            if (mdat != null && moov.start < mdat.start) fixChunkOffsets(newMoov, delta);
            try (InputStream is = new BufferedInputStream(new FileInputStream(in), 262144);
                 OutputStream os = new BufferedOutputStream(new FileOutputStream(out), 262144)) {
                long pos = 0;
                for (Box b : boxes) {
                    if (b.start > pos) copyRange(is, os, b.start - pos);
                    if (b == moov) {
                        os.write(newMoov);
                        skipFully(is, b.size);
                    } else {
                        copyRange(is, os, b.size);
                    }
                    pos = b.start + b.size;
                }
                byte[] buf = new byte[262144]; int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            }
        }
        return true;
    }
    static void skipFully(InputStream in, long n) throws Exception {
        long left = n;
        while (left > 0) {
            long s = in.skip(left);
            if (s <= 0) { if (in.read() < 0) break; s = 1; }
            left -= s;
        }
    }

    // ---------- OGG (Vorbis / Opus) ----------
    static final int[] OGG_CRC = buildOggCrc();
    static int[] buildOggCrc() {
        int[] table = new int[256];
        for (int i = 0; i < 256; i++) {
            int r = i << 24;
            for (int j = 0; j < 8; j++)
                r = ((r & 0x80000000) != 0) ? ((r << 1) ^ 0x04c11db7) : (r << 1);
            table[i] = r;
        }
        return table;
    }
    static int oggCrc(byte[] data, int off, int len) {
        int crc = 0;
        for (int i = off; i < off + len; i++)
            crc = (crc << 8) ^ OGG_CRC[((crc >> 24) ^ data[i]) & 0xFF];
        return crc;
    }
    static class OggPage {
        int type; long granule; int serial; int seq;
        int[] segments; byte[] data; int rawOff; int rawLen;
    }
    static List<OggPage> parseOggPages(byte[] d) {
        List<OggPage> pages = new ArrayList<>();
        int pos = 0;
        while (pos + 27 <= d.length) {
            if (!(d[pos] == 'O' && d[pos + 1] == 'g' && d[pos + 2] == 'g' && d[pos + 3] == 'S'))
                break;
            OggPage p = new OggPage();
            p.rawOff = pos;
            p.type = d[pos + 5] & 0xFF;
            p.granule = 0;
            for (int i = 0; i < 8; i++) p.granule |= (long) (d[pos + 6 + i] & 0xFF) << (8 * i);
            p.serial = le32(d, pos + 14);
            p.seq = le32(d, pos + 18);
            int nseg = d[pos + 26] & 0xFF;
            if (pos + 27 + nseg > d.length) break;
            p.segments = new int[nseg];
            int dataLen = 0;
            for (int i = 0; i < nseg; i++) { p.segments[i] = d[pos + 27 + i] & 0xFF; dataLen += p.segments[i]; }
            int dataOff = pos + 27 + nseg;
            if (dataOff + dataLen > d.length) break;
            p.data = Arrays.copyOfRange(d, dataOff, dataOff + dataLen);
            p.rawLen = 27 + nseg + dataLen;
            pages.add(p);
            pos = dataOff + dataLen;
        }
        return pages;
    }
    static byte[] oggPageBytes(int type, long granule, int serial, int seq, byte[] data, int off, int len) throws Exception {
        // 按 255 切段；len 恰为 255 倍数时补 0 段表示包结束
        List<Integer> segs = new ArrayList<>();
        int left = len;
        while (left >= 255) { segs.add(255); left -= 255; }
        segs.add(left);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write("OggS".getBytes(StandardCharsets.US_ASCII));
        o.write(0); o.write(type);
        for (int i = 0; i < 8; i++) o.write((int) (granule >> (8 * i)) & 0xFF);
        putLe32(o, serial); putLe32(o, seq); putLe32(o, 0); // crc 占位
        o.write(segs.size());
        for (int s : segs) o.write(s);
        o.write(data, off, len);
        byte[] page = o.toByteArray();
        int crc = oggCrc(page, 0, page.length);
        page[22] = (byte) crc; page[23] = (byte) (crc >> 8);
        page[24] = (byte) (crc >> 16); page[25] = (byte) (crc >> 24);
        return page;
    }
    static boolean embedOgg(File in, File out, Meta m) throws Exception {
        if (in.length() > 200L * 1024 * 1024) return false;
        byte[] d = readWhole(in);
        List<OggPage> pages = parseOggPages(d);
        if (pages.size() < 2) return false;
        // 重组前两个包，定位 comment 包结束的页
        List<byte[]> packets = new ArrayList<>();
        ByteArrayOutputStream cur = new ByteArrayOutputStream();
        int commentEndPage = -1;
        for (int pi = 0; pi < pages.size() && packets.size() < 2; pi++) {
            OggPage p = pages.get(pi);
            int off = 0;
            for (int seg : p.segments) {
                cur.write(p.data, off, seg);
                off += seg;
                if (seg < 255) {
                    packets.add(cur.toByteArray());
                    cur.reset();
                    if (packets.size() == 2) { commentEndPage = pi; break; }
                }
            }
        }
        if (packets.size() < 2 || commentEndPage < 0) return false;
        byte[] idPacket = packets.get(0);
        byte[] commentPacket = packets.get(1);
        boolean opus = idPacket.length >= 8
            && "OpusHead".equals(new String(idPacket, 0, 8, StandardCharsets.US_ASCII));
        boolean vorbis = idPacket.length >= 7 && idPacket[0] == 1
            && "vorbis".equals(new String(idPacket, 1, 6, StandardCharsets.US_ASCII));
        if (!opus && !vorbis) return false;
        // comment 包里可能还有 setup 包同页（vorbis 第三包）：同页剩余段不能丢
        OggPage endPage = pages.get(commentEndPage);
        // 找出 comment 包在 endPage 中结束的位置，剩余字节属于后续包
        int consumedInEnd = 0;
        {
            // 重新数：前 commentEndPage 页的段 + endPage 内直到第二包结束
            int packetCount = 0;
            outer:
            for (int pi = 0; pi <= commentEndPage; pi++) {
                OggPage p = pages.get(pi);
                int off = 0;
                for (int seg : p.segments) {
                    off += seg;
                    if (seg < 255) {
                        packetCount++;
                        if (packetCount == 2) { consumedInEnd = off; break outer; }
                    }
                }
            }
        }
        byte[] tailOfEndPage = Arrays.copyOfRange(endPage.data, consumedInEnd, endPage.data.length);
        int[] tailSegs = null;
        {
            int off = 0; List<Integer> segs = new ArrayList<>();
            boolean past = false;
            for (int seg : endPage.segments) {
                if (!past) {
                    off += seg;
                    if (off >= consumedInEnd) past = true;
                } else segs.add(seg);
            }
            tailSegs = new int[segs.size()];
            for (int i = 0; i < segs.size(); i++) tailSegs[i] = segs.get(i);
        }
        // 构造新 comment 包
        Map<String, String> tags = tagMap(m);
        if (m.cover != null && m.cover.length > 0) {
            byte[] picBlock = flacPictureBlock(m.cover);
            tags.put("METADATA_BLOCK_PICTURE",
                Base64.getEncoder().encodeToString(picBlock));
        }
        ByteArrayOutputStream comment = new ByteArrayOutputStream();
        if (opus) comment.write("OpusTags".getBytes(StandardCharsets.US_ASCII));
        else { comment.write(3); comment.write("vorbis".getBytes(StandardCharsets.US_ASCII)); }
        comment.write(vorbisComment("YousjNCM", tags));
        if (vorbis) comment.write(1); // framing bit
        byte[] newComment = comment.toByteArray();
        int serial = pages.get(0).serial;
        try (OutputStream os = new BufferedOutputStream(new FileOutputStream(out), 262144)) {
            // 第 0 页原样（id 包，BOS）
            OggPage p0 = pages.get(0);
            os.write(d, p0.rawOff, p0.rawLen);
            int seq = p0.seq + 1;
            // 新 comment 包分页写（每页最多 65025 字节数据）
            int off = 0;
            boolean first = true;
            while (off < newComment.length) {
                int chunk = Math.min(65025, newComment.length - off);
                // 非最后一页必须以 255 段结尾表示续包：chunk 取 255 倍数
                if (off + chunk < newComment.length) chunk = (chunk / 255) * 255;
                os.write(oggPageBytes(first ? 0 : 1, 0, serial, seq++, newComment, off, chunk));
                off += chunk;
                first = false;
            }
            // comment 结束页的尾巴（setup 包开头）单独成页，granule 沿用原页
            int seqDelta;
            if (tailOfEndPage.length > 0) {
                // 尾巴可能以续包开头：type 保留原页的 continued 位
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                o.write("OggS".getBytes(StandardCharsets.US_ASCII));
                o.write(0); o.write(endPage.type & 1);
                for (int i = 0; i < 8; i++) o.write((int) (endPage.granule >> (8 * i)) & 0xFF);
                putLe32(o, serial); putLe32(o, seq++); putLe32(o, 0);
                o.write(tailSegs.length);
                for (int s : tailSegs) o.write(s);
                o.write(tailOfEndPage);
                byte[] page = o.toByteArray();
                int crc = oggCrc(page, 0, page.length);
                page[22] = (byte) crc; page[23] = (byte) (crc >> 8);
                page[24] = (byte) (crc >> 16); page[25] = (byte) (crc >> 24);
                os.write(page);
            }
            seqDelta = seq - (endPage.seq + 1);
            // 后续页原样拷贝，序号平移 + 重算 CRC
            for (int pi = commentEndPage + 1; pi < pages.size(); pi++) {
                OggPage p = pages.get(pi);
                byte[] raw = Arrays.copyOfRange(d, p.rawOff, p.rawOff + p.rawLen);
                if (seqDelta != 0) {
                    int ns = p.seq + seqDelta;
                    raw[18] = (byte) ns; raw[19] = (byte) (ns >> 8);
                    raw[20] = (byte) (ns >> 16); raw[21] = (byte) (ns >> 24);
                    raw[22] = raw[23] = raw[24] = raw[25] = 0;
                    int crc = oggCrc(raw, 0, raw.length);
                    raw[22] = (byte) crc; raw[23] = (byte) (crc >> 8);
                    raw[24] = (byte) (crc >> 16); raw[25] = (byte) (crc >> 24);
                }
                os.write(raw);
            }
        }
        return true;
    }
    static byte[] readWhole(File f) throws Exception {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        try (InputStream in = new BufferedInputStream(new FileInputStream(f), 262144)) {
            byte[] buf = new byte[262144]; int n;
            while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
        }
        return o.toByteArray();
    }

    // ---------- WAV ----------
    static boolean embedWav(File in, File out, Meta m) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(in, "r")) {
            byte[] h = new byte[12];
            if (raf.read(h) < 12) return false;
            if (!"RIFF".equals(new String(h, 0, 4, StandardCharsets.US_ASCII))
                    || !"WAVE".equals(new String(h, 8, 4, StandardCharsets.US_ASCII)))
                return false;
            // 收集 chunk（跳过旧 LIST INFO / id3）
            List<long[]> chunks = new ArrayList<>(); // start,size(含头)
            long pos = 12;
            while (pos + 8 <= in.length()) {
                raf.seek(pos);
                byte[] ch = new byte[8];
                if (raf.read(ch) < 8) break;
                String id = new String(ch, 0, 4, StandardCharsets.US_ASCII);
                long size = le32(ch, 4) & 0xFFFFFFFFL;
                long total = 8 + size + (size % 2);
                if (pos + total > in.length()) total = in.length() - pos;
                boolean drop = false;
                if ("id3 ".equals(id) || "ID3 ".equals(id)) drop = true;
                if ("LIST".equals(id) && size >= 4) {
                    raf.seek(pos + 8);
                    byte[] lt = new byte[4];
                    raf.read(lt);
                    if ("INFO".equals(new String(lt, StandardCharsets.US_ASCII))) drop = true;
                }
                if (!drop) chunks.add(new long[]{pos, total});
                pos += total;
                if ("data".equals(id)) {
                    // data 后可能还有 chunk，继续扫（size 已知）
                }
            }
            if (chunks.isEmpty()) return false;
            byte[] info = wavInfoChunk(m);
            byte[] id3 = wavId3Chunk(m);
            long riffSize = 4 + info.length + id3.length;
            for (long[] c : chunks) riffSize += c[1];
            try (InputStream is = new BufferedInputStream(new FileInputStream(in), 262144);
                 OutputStream os = new BufferedOutputStream(new FileOutputStream(out), 262144)) {
                ByteArrayOutputStream head = new ByteArrayOutputStream();
                head.write("RIFF".getBytes(StandardCharsets.US_ASCII));
                putLe32(head, (int) riffSize);
                head.write("WAVE".getBytes(StandardCharsets.US_ASCII));
                os.write(head.toByteArray());
                os.write(info);
                os.write(id3);
                skipFully(is, 12); // 输入流先跳过 RIFF 头，和 cur 对齐
                long cur = 12;
                for (long[] c : chunks) {
                    if (c[0] > cur) skipFully(is, c[0] - cur);
                    else if (c[0] < cur) throw new Exception("WAV chunk 顺序异常");
                    copyRange(is, os, c[1]);
                    cur = c[0] + c[1];
                }
            }
        }
        return true;
    }
    static byte[] wavInfoChunk(Meta m) throws Exception {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        body.write("INFO".getBytes(StandardCharsets.US_ASCII));
        if (notEmpty(m.title)) body.write(wavInfoItem("INAM", m.title));
        if (notEmpty(m.artist)) body.write(wavInfoItem("IART", m.artist));
        if (notEmpty(m.album)) body.write(wavInfoItem("IPRD", m.album));
        byte[] b = body.toByteArray();
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write("LIST".getBytes(StandardCharsets.US_ASCII));
        putLe32(o, b.length);
        o.write(b);
        if (b.length % 2 == 1) o.write(0);
        return o.toByteArray();
    }
    static byte[] wavInfoItem(String id, String text) throws Exception {
        byte[] t = (text + "\0").getBytes(StandardCharsets.UTF_8);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write(id.getBytes(StandardCharsets.US_ASCII));
        putLe32(o, t.length);
        o.write(t);
        if (t.length % 2 == 1) o.write(0);
        return o.toByteArray();
    }
    static byte[] wavId3Chunk(Meta m) throws Exception {
        byte[] tag = id3Tag(m);
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write("id3 ".getBytes(StandardCharsets.US_ASCII));
        putLe32(o, tag.length);
        o.write(tag);
        if (tag.length % 2 == 1) o.write(0);
        return o.toByteArray();
    }

    // ---------- 读取（播放器兜底 + 转换前补元信息） ----------
    /** 从文件头自写解析 title/artist/album/cover。读不到返回空 Meta。 */
    static Meta readMeta(File f) {
        Meta m = new Meta();
        if (f == null || !f.exists()) return m;
        try {
            String ext = sniffExt(f);
            switch (ext) {
                case "mp3": readId3(f, m, 0); break;
                case "flac": readFlac(f, m); break;
                case "m4a": readMp4(f, m); break;
                case "ogg": readOgg(f, m); break;
                case "wav": readWav(f, m); break;
            }
        } catch (Exception ignored) {}
        return m;
    }
    static void readId3(File f, Meta m, long baseOff) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            raf.seek(baseOff);
            byte[] h = new byte[10];
            if (raf.read(h) < 10 || h[0] != 'I' || h[1] != 'D' || h[2] != '3') return;
            int ver = h[3] & 0xFF;
            int tagSize = ((h[6] & 0x7F) << 21) | ((h[7] & 0x7F) << 14)
                        | ((h[8] & 0x7F) << 7) | (h[9] & 0x7F);
            if (tagSize <= 0 || tagSize > 64 * 1024 * 1024) return;
            byte[] tag = new byte[tagSize];
            raf.seek(baseOff + 10);
            raf.readFully(tag);
            int pos = 0;
            while (pos + 10 <= tag.length) {
                String id = new String(tag, pos, 4, StandardCharsets.US_ASCII);
                if (id.charAt(0) == 0) break;
                long size = ver >= 4
                    ? (((tag[pos + 4] & 0x7F) << 21) | ((tag[pos + 5] & 0x7F) << 14)
                        | ((tag[pos + 6] & 0x7F) << 7) | (tag[pos + 7] & 0x7F))
                    : (be32(tag, pos + 4) & 0xFFFFFFFFL);
                if (size < 0 || pos + 10 + size > tag.length) break;
                int bodyOff = pos + 10;
                int bodyLen = (int) size;
                if ("TIT2".equals(id)) m.title = id3TextValue(tag, bodyOff, bodyLen);
                else if ("TPE1".equals(id)) m.artist = id3TextValue(tag, bodyOff, bodyLen);
                else if ("TALB".equals(id)) m.album = id3TextValue(tag, bodyOff, bodyLen);
                else if ("APIC".equals(id)) {
                    int p = bodyOff;
                    int enc = tag[p++] & 0xFF;
                    while (p < bodyOff + bodyLen && tag[p] != 0) p++;
                    p++; // mime 结束
                    p++; // picture type
                    if (enc == 1 || enc == 2) {
                        while (p + 1 < bodyOff + bodyLen && !(tag[p] == 0 && tag[p + 1] == 0)) p += 2;
                        p += 2;
                    } else {
                        while (p < bodyOff + bodyLen && tag[p] != 0) p++;
                        p++;
                    }
                    if (p < bodyOff + bodyLen)
                        m.cover = Arrays.copyOfRange(tag, p, bodyOff + bodyLen);
                }
                pos += 10 + bodyLen;
            }
        }
    }
    static String id3TextValue(byte[] tag, int off, int len) {
        if (len <= 1) return null;
        int enc = tag[off] & 0xFF;
        try {
            String s;
            if (enc == 1) s = new String(tag, off + 1, len - 1, StandardCharsets.UTF_16);
            else if (enc == 2) s = new String(tag, off + 1, len - 1, StandardCharsets.UTF_16BE);
            else if (enc == 3) s = new String(tag, off + 1, len - 1, StandardCharsets.UTF_8);
            else s = new String(tag, off + 1, len - 1, StandardCharsets.ISO_8859_1);
            return s.replace("\0", "").trim();
        } catch (Exception e) { return null; }
    }
    static void readFlac(File f, Meta m) throws Exception {
        try (InputStream is = new BufferedInputStream(new FileInputStream(f), 262144)) {
            byte[] magic = readExact(is, 4);
            if (!"fLaC".equals(new String(magic, StandardCharsets.US_ASCII))) return;
            boolean last = false;
            while (!last) {
                byte[] hdr = readExact(is, 4);
                last = (hdr[0] & 0x80) != 0;
                int type = hdr[0] & 0x7F;
                int len = ((hdr[1] & 0xFF) << 16) | ((hdr[2] & 0xFF) << 8) | (hdr[3] & 0xFF);
                if (len > 64 * 1024 * 1024) return;
                byte[] data = readExact(is, len);
                if (type == 4) parseVorbisComment(data, 0, m);
                else if (type == 6) m.cover = parseFlacPicture(data, 0);
            }
        }
    }
    static void parseVorbisComment(byte[] d, int off, Meta m) {
        try {
            int p = off;
            int vlen = le32(d, p); p += 4 + vlen;
            int count = le32(d, p); p += 4;
            for (int i = 0; i < count && p + 4 <= d.length; i++) {
                int len = le32(d, p); p += 4;
                if (len < 0 || p + len > d.length) break;
                String s = new String(d, p, len, StandardCharsets.UTF_8);
                p += len;
                int eq = s.indexOf('=');
                if (eq <= 0) continue;
                String k = s.substring(0, eq).toUpperCase(Locale.ROOT);
                String v = s.substring(eq + 1);
                if ("TITLE".equals(k)) m.title = v;
                else if ("ARTIST".equals(k)) m.artist = v;
                else if ("ALBUM".equals(k)) m.album = v;
                else if ("METADATA_BLOCK_PICTURE".equals(k)) {
                    try {
                        byte[] block = Base64.getDecoder().decode(v);
                        m.cover = parseFlacPicture(block, 0);
                    } catch (Exception ignored) {}
                }
            }
        } catch (Exception ignored) {}
    }
    static byte[] parseFlacPicture(byte[] d, int off) {
        try {
            int p = off + 4; // type
            int mimeLen = be32(d, p); p += 4 + mimeLen;
            int descLen = be32(d, p); p += 4 + descLen;
            p += 16; // w/h/depth/colors
            int dataLen = be32(d, p); p += 4;
            if (dataLen <= 0 || p + dataLen > d.length) return null;
            return Arrays.copyOfRange(d, p, p + dataLen);
        } catch (Exception e) { return null; }
    }
    static void readMp4(File f, Meta m) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            List<Box> boxes = readBoxes(raf, 0, f.length());
            for (Box b : boxes) {
                if (!"moov".equals(b.type) || b.size > 64L * 1024 * 1024) continue;
                byte[] moov = new byte[(int) b.size];
                raf.seek(b.start);
                raf.readFully(moov);
                scanIlst(moov, 0, moov.length, m);
            }
        }
    }
    static void scanIlst(byte[] d, int from, int to, Meta m) {
        int pos = from;
        while (pos + 8 <= to) {
            // 在任意层级找 ilst 条目：逐盒下钻 moov/udta/meta
            long size = be32(d, pos) & 0xFFFFFFFFL;
            int headerLen = 8;
            if (size == 1) { size = be64(d, pos + 8); headerLen = 16; }
            if (size < headerLen || pos + size > to) break;
            String type = new String(d, pos + 4, 4, StandardCharsets.ISO_8859_1);
            if ("moov".equals(type) || "udta".equals(type)) {
                scanIlst(d, pos + headerLen, pos + (int) size, m);
            } else if ("meta".equals(type)) {
                scanIlst(d, pos + headerLen + 4, pos + (int) size, m);
            } else if ("ilst".equals(type)) {
                int p = pos + headerLen;
                int end = pos + (int) size;
                while (p + 8 <= end) {
                    long itemSize = be32(d, p) & 0xFFFFFFFFL;
                    if (itemSize < 8 || p + itemSize > end) break;
                    String itemType = new String(d, p + 4, 4, StandardCharsets.ISO_8859_1);
                    // item 内找 data 盒
                    int q = p + 8;
                    while (q + 8 <= p + itemSize) {
                        long ds = be32(d, q) & 0xFFFFFFFFL;
                        if (ds < 8 || q + ds > p + itemSize) break;
                        String dt = new String(d, q + 4, 4, StandardCharsets.ISO_8859_1);
                        if ("data".equals(dt) && ds > 16) {
                            int payloadOff = q + 16;
                            int payloadLen = (int) ds - 16;
                            if ("\u00A9nam".equals(itemType))
                                m.title = new String(d, payloadOff, payloadLen, StandardCharsets.UTF_8);
                            else if ("\u00A9ART".equals(itemType) || "aART".equals(itemType)) {
                                if (m.artist == null)
                                    m.artist = new String(d, payloadOff, payloadLen, StandardCharsets.UTF_8);
                            } else if ("\u00A9alb".equals(itemType))
                                m.album = new String(d, payloadOff, payloadLen, StandardCharsets.UTF_8);
                            else if ("covr".equals(itemType))
                                m.cover = Arrays.copyOfRange(d, payloadOff, payloadOff + payloadLen);
                        }
                        q += ds;
                    }
                    p += itemSize;
                }
            }
            pos += size;
        }
    }
    static void readOgg(File f, Meta m) throws Exception {
        if (f.length() > 200L * 1024 * 1024) return;
        // 只读前 4MB 找 comment 包
        byte[] d;
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[262144]; int n;
            while (o.size() < 4 * 1024 * 1024 && (n = in.read(buf)) > 0) o.write(buf, 0, n);
            d = o.toByteArray();
        }
        List<OggPage> pages = parseOggPages(d);
        List<byte[]> packets = new ArrayList<>();
        ByteArrayOutputStream cur = new ByteArrayOutputStream();
        for (OggPage p : pages) {
            if (packets.size() >= 2) break;
            int off = 0;
            for (int seg : p.segments) {
                cur.write(p.data, off, seg);
                off += seg;
                if (seg < 255) { packets.add(cur.toByteArray()); cur.reset(); }
                if (packets.size() >= 2) break;
            }
        }
        if (packets.size() < 2) return;
        byte[] c = packets.get(1);
        if (c.length >= 8 && "OpusTags".equals(new String(c, 0, 8, StandardCharsets.US_ASCII)))
            parseVorbisComment(c, 8, m);
        else if (c.length >= 7 && c[0] == 3)
            parseVorbisComment(c, 7, m);
    }
    static void readWav(File f, Meta m) throws Exception {
        try (RandomAccessFile raf = new RandomAccessFile(f, "r")) {
            long pos = 12;
            while (pos + 8 <= f.length()) {
                raf.seek(pos);
                byte[] ch = new byte[8];
                if (raf.read(ch) < 8) break;
                String id = new String(ch, 0, 4, StandardCharsets.US_ASCII);
                long size = le32(ch, 4) & 0xFFFFFFFFL;
                if ("id3 ".equals(id) || "ID3 ".equals(id)) {
                    readId3(f, m, pos + 8);
                    return;
                }
                if ("LIST".equals(id) && size >= 4 && size < 1024 * 1024) {
                    byte[] body = new byte[(int) size];
                    raf.seek(pos + 8);
                    raf.readFully(body);
                    if ("INFO".equals(new String(body, 0, 4, StandardCharsets.US_ASCII))) {
                        int p = 4;
                        while (p + 8 <= body.length) {
                            String sub = new String(body, p, 4, StandardCharsets.US_ASCII);
                            int slen = le32(body, p + 4);
                            if (slen < 0 || p + 8 + slen > body.length) break;
                            String v = new String(body, p + 8, slen, StandardCharsets.UTF_8)
                                .replace("\0", "").trim();
                            if ("INAM".equals(sub)) m.title = v;
                            else if ("IART".equals(sub)) m.artist = v;
                            else if ("IPRD".equals(sub)) m.album = v;
                            p += 8 + slen + (slen % 2);
                        }
                    }
                }
                pos += 8 + size + (size % 2);
            }
        }
    }
}
