package cc.yousj.ncm;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMetadataRetriever;
import android.media.MediaMuxer;
import android.net.Uri;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.ByteBuffer;
import java.util.Locale;

/** 视频提取音频：能无损直出音轨就直出（AAC→m4a、MP3→mp3、Opus/Vorbis→ogg），
 *  直出不了的音轨（AC3/DTS/PCM/FLAC等）本地解码转 AAC 256k m4a。
 *  封面取视频中间帧，歌名用视频名，标签由调用方统一嵌。 */
final class VideoAudio {
    private VideoAudio() {}

    interface Progress { void onProgress(int pct, String msg); }

    static class Result {
        File file; String ext; byte[] cover; long durationMs; String mime; boolean lossless;
    }

    static boolean isVideoName(String name) {
        if (name == null) return false;
        String n = name.toLowerCase(Locale.ROOT);
        return n.endsWith(".mp4") || n.endsWith(".mov") || n.endsWith(".mkv")
            || n.endsWith(".webm") || n.endsWith(".avi") || n.endsWith(".m4v")
            || n.endsWith(".3gp") || n.endsWith(".ts") || n.endsWith(".flv")
            || n.endsWith(".wmv") || n.endsWith(".mpg") || n.endsWith(".mpeg");
    }

    static byte[] coverFrame(Context ctx, Uri uri) {
        MediaMetadataRetriever mmr = new MediaMetadataRetriever();
        try {
            mmr.setDataSource(ctx, uri);
            byte[] pic = mmr.getEmbeddedPicture();
            long durMs = 0;
            try {
                String d = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (d != null) durMs = Long.parseLong(d);
            } catch (Exception ignored) {}
            Bitmap bmp = null;
            long[] at = {durMs * 500, 1_000_000, 0}; // 中间帧优先，其次1秒、首帧（微秒）
            for (long t : at) {
                try {
                    bmp = mmr.getFrameAtTime(t, MediaMetadataRetriever.OPTION_CLOSEST_SYNC);
                } catch (Exception ignored) {}
                if (bmp != null) break;
            }
            if (bmp == null) return pic;
            int max = 800;
            if (bmp.getWidth() > max || bmp.getHeight() > max) {
                float s = Math.min((float) max / bmp.getWidth(), (float) max / bmp.getHeight());
                bmp = Bitmap.createScaledBitmap(bmp,
                    Math.max(1, Math.round(bmp.getWidth() * s)),
                    Math.max(1, Math.round(bmp.getHeight() * s)), true);
            }
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            bmp.compress(Bitmap.CompressFormat.JPEG, 88, out);
            return out.toByteArray();
        } catch (Exception e) {
            return null;
        } finally {
            try { mmr.release(); } catch (Exception ignored) {}
        }
    }

    static Result extract(Context ctx, Uri uri, File outDir, Progress cb) throws Exception {
        if (!outDir.exists()) outDir.mkdirs();
        MediaExtractor ex = new MediaExtractor();
        try {
            ex.setDataSource(ctx, uri, null);
        } catch (Exception e) {
            ex.release();
            throw new Exception("这个视频打不开，可能格式不支持或文件损坏");
        }
        int track = -1; MediaFormat fmt = null; String mime = null;
        for (int i = 0; i < ex.getTrackCount(); i++) {
            MediaFormat f = ex.getTrackFormat(i);
            String m = f.getString(MediaFormat.KEY_MIME);
            if (m != null && m.startsWith("audio/")) { track = i; fmt = f; mime = m; break; }
        }
        if (track < 0) { ex.release(); throw new Exception("这个视频没有音频轨道，提取不了"); }
        long durationUs = 0;
        try { durationUs = fmt.getLong(MediaFormat.KEY_DURATION); } catch (Exception ignored) {}
        ex.selectTrack(track);
        Result r = new Result();
        r.mime = mime;
        r.durationMs = durationUs / 1000;
        if (cb != null) cb.onProgress(5, "正在提取音频（" + mime.replace("audio/", "") + "）");
        try {
            if ("audio/mp4a-latm".equals(mime)) {
                r.ext = "m4a"; r.lossless = true;
                r.file = new File(outDir, "va_" + System.nanoTime() + ".m4a");
                copyToMuxer(ex, fmt, r.file, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4,
                    durationUs, cb);
            } else if ("audio/mpeg".equals(mime)) {
                r.ext = "mp3"; r.lossless = true;
                r.file = new File(outDir, "va_" + System.nanoTime() + ".mp3");
                copyRaw(ex, r.file, durationUs, cb);
            } else if (("audio/opus".equals(mime) || "audio/vorbis".equals(mime))
                    && android.os.Build.VERSION.SDK_INT >= 29) {
                r.ext = "ogg"; r.lossless = true;
                r.file = new File(outDir, "va_" + System.nanoTime() + ".ogg");
                copyToMuxer(ex, fmt, r.file, MediaMuxer.OutputFormat.MUXER_OUTPUT_OGG,
                    durationUs, cb);
            } else {
                // 直出不了：解码转 AAC 256k（本地无 MP3 编码器，m4a 音质等同）
                r.ext = "m4a"; r.lossless = false;
                r.file = new File(outDir, "va_" + System.nanoTime() + ".m4a");
                if (cb != null) cb.onProgress(5, "音轨是 " + mime.replace("audio/", "")
                    + "，正在转码提取");
                transcodeToM4a(ex, fmt, mime, r.file, durationUs, cb);
            }
        } finally {
            ex.release();
        }
        if (r.file == null || !r.file.exists() || r.file.length() == 0)
            throw new Exception("提取失败，没产出音频");
        if (cb != null) cb.onProgress(95, "正在取封面帧");
        r.cover = coverFrame(ctx, uri);
        return r;
    }

    private static void report(Progress cb, long ptsUs, long durationUs) {
        if (cb == null || durationUs <= 0) return;
        int pct = (int) Math.min(90, 5 + ptsUs * 85 / durationUs);
        cb.onProgress(pct, "正在提取音频 " + pct + "%");
    }

    private static void copyToMuxer(MediaExtractor ex, MediaFormat fmt, File out,
                                    int muxerFormat, long durationUs, Progress cb)
            throws Exception {
        MediaMuxer mux = new MediaMuxer(out.getAbsolutePath(), muxerFormat);
        try {
            int idx = mux.addTrack(fmt);
            mux.start();
            ByteBuffer buf = ByteBuffer.allocate(1024 * 1024);
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long lastReport = 0;
            while (true) {
                int n = ex.readSampleData(buf, 0);
                if (n < 0) break;
                info.offset = 0; info.size = n;
                info.presentationTimeUs = Math.max(0, ex.getSampleTime());
                info.flags = (ex.getSampleFlags() & MediaExtractor.SAMPLE_FLAG_SYNC) != 0
                    ? MediaCodec.BUFFER_FLAG_KEY_FRAME : 0;
                mux.writeSampleData(idx, buf, info);
                if (info.presentationTimeUs - lastReport > 500_000) {
                    lastReport = info.presentationTimeUs;
                    report(cb, info.presentationTimeUs, durationUs);
                }
                ex.advance();
            }
            mux.stop();
        } finally {
            try { mux.release(); } catch (Exception ignored) {}
        }
    }

    private static void copyRaw(MediaExtractor ex, File out, long durationUs, Progress cb)
            throws Exception {
        try (FileOutputStream fos = new FileOutputStream(out)) {
            ByteBuffer buf = ByteBuffer.allocate(1024 * 1024);
            long lastReport = 0;
            while (true) {
                int n = ex.readSampleData(buf, 0);
                if (n < 0) break;
                fos.write(buf.array(), 0, n);
                long pts = ex.getSampleTime();
                if (pts - lastReport > 500_000) { lastReport = pts; report(cb, pts, durationUs); }
                ex.advance();
            }
        }
    }

    private static void transcodeToM4a(MediaExtractor ex, MediaFormat fmt, String mime,
                                       File out, long durationUs, Progress cb)
            throws Exception {
        MediaCodec dec = MediaCodec.createDecoderByType(mime);
        dec.configure(fmt, null, null, 0);
        dec.start();
        MediaCodec enc = null; MediaMuxer mux = null;
        int muxTrack = -1; boolean muxStarted = false;
        long lastPts = 0, lastReport = 0;
        boolean inDone = false, outDone = false;
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        long guard = 0;
        try {
            while (!outDone) {
                if (++guard > 4_000_000) throw new Exception("转码超时");
                if (!inDone) {
                    int idx = dec.dequeueInputBuffer(10000);
                    if (idx >= 0) {
                        ByteBuffer ib = dec.getInputBuffer(idx);
                        int n = ex.readSampleData(ib, 0);
                        if (n < 0) {
                            dec.queueInputBuffer(idx, 0, 0, 0,
                                MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                            inDone = true;
                        } else {
                            dec.queueInputBuffer(idx, 0, n, ex.getSampleTime(), 0);
                            ex.advance();
                        }
                    }
                }
                int oidx = dec.dequeueOutputBuffer(info, 10000);
                if (oidx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    MediaFormat of = dec.getOutputFormat();
                    int sr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE);
                    int ch = Math.min(2, of.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
                    MediaFormat ef = MediaFormat.createAudioFormat("audio/mp4a-latm", sr, ch);
                    ef.setInteger(MediaFormat.KEY_AAC_PROFILE, 2);
                    ef.setInteger(MediaFormat.KEY_BIT_RATE, 256000);
                    ef.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536);
                    enc = MediaCodec.createEncoderByType("audio/mp4a-latm");
                    enc.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                    enc.start();
                    mux = new MediaMuxer(out.getAbsolutePath(),
                        MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                } else if (oidx >= 0) {
                    if (info.size > 0 && enc != null) {
                        ByteBuffer ob = dec.getOutputBuffer(oidx);
                        ob.position(info.offset); ob.limit(info.offset + info.size);
                        byte[] pcm = new byte[info.size];
                        ob.get(pcm);
                        int off = 0;
                        while (off < pcm.length) {
                            int eidx = enc.dequeueInputBuffer(10000);
                            if (eidx < 0) {
                                int[] st = drainEnc(enc, mux, muxTrack, muxStarted);
                                muxTrack = st[0]; muxStarted = st[1] == 1;
                                continue;
                            }
                            ByteBuffer ib = enc.getInputBuffer(eidx);
                            int n = Math.min(ib.capacity(), pcm.length - off);
                            ib.clear(); ib.put(pcm, off, n);
                            long p = Math.max(info.presentationTimeUs, lastPts + 1);
                            lastPts = p;
                            enc.queueInputBuffer(eidx, 0, n, p, 0);
                            off += n;
                            int[] st = drainEnc(enc, mux, muxTrack, muxStarted);
                            muxTrack = st[0]; muxStarted = st[1] == 1;
                        }
                        if (info.presentationTimeUs - lastReport > 500_000) {
                            lastReport = info.presentationTimeUs;
                            report(cb, info.presentationTimeUs, durationUs);
                        }
                    }
                    dec.releaseOutputBuffer(oidx, false);
                    if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
                }
            }
            if (enc != null) {
                int eidx = enc.dequeueInputBuffer(10000);
                if (eidx >= 0) enc.queueInputBuffer(eidx, 0, 0, lastPts + 1,
                    MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                long g2 = 0;
                while (++g2 < 100000) {
                    int o = enc.dequeueOutputBuffer(info, 10000);
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        muxTrack = mux.addTrack(enc.getOutputFormat());
                        mux.start(); muxStarted = true;
                    } else if (o >= 0) {
                        if (info.size > 0 && muxStarted) {
                            ByteBuffer ob = enc.getOutputBuffer(o);
                            ob.position(info.offset); ob.limit(info.offset + info.size);
                            mux.writeSampleData(muxTrack, ob, info);
                        }
                        enc.releaseOutputBuffer(o, false);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                    }
                }
            }
        } finally {
            try { dec.stop(); } catch (Exception ignored) {}
            dec.release();
            if (enc != null) { try { enc.stop(); } catch (Exception ignored) {} enc.release(); }
            if (mux != null) {
                try { if (muxStarted) mux.stop(); } catch (Exception ignored) {}
                mux.release();
            }
        }
    }

    private static int[] drainEnc(MediaCodec enc, MediaMuxer mux, int muxTrack,
                                  boolean muxStarted) {
        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
        while (true) {
            int idx = enc.dequeueOutputBuffer(info, 0);
            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                muxTrack = mux.addTrack(enc.getOutputFormat());
                mux.start(); muxStarted = true;
            } else if (idx >= 0) {
                if (info.size > 0 && muxStarted) {
                    ByteBuffer ob = enc.getOutputBuffer(idx);
                    ob.position(info.offset); ob.limit(info.offset + info.size);
                    mux.writeSampleData(muxTrack, ob, info);
                }
                enc.releaseOutputBuffer(idx, false);
            } else break;
        }
        return new int[]{muxTrack, muxStarted ? 1 : 0};
    }
}
