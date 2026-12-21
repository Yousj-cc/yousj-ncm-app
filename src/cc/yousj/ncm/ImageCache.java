package cc.yousj.ncm;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Handler;
import android.os.Looper;
import android.util.LruCache;
import android.widget.ImageView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 在线封面异步加载：内存 LruCache + 磁盘缓存（filesDir/cover-cache）。
 * 列表行复用防错图：加载前把 url 写进 ImageView 的 tag，回调时 tag 对不上就丢弃，
 * 滚动时旧请求回来不会盖到新行上。解码按目标边长降采样，列表滚动不卡。
 */
public final class ImageCache {
    private ImageCache() {}

    // 约 24MB 内存缓存（按字节计）
    private static final LruCache<String, Bitmap> MEM = new LruCache<String, Bitmap>(24 * 1024 * 1024) {
        @Override protected int sizeOf(String key, Bitmap b) {
            return b == null ? 0 : b.getByteCount();
        }
    };
    private static final ExecutorService POOL = Executors.newFixedThreadPool(4);
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    public interface Callback { void onBitmap(Bitmap b); }

    // YT Music 封面默认 w120 小图，放大就糊：按用途改尺寸参数向服务端
    // 直接要对应高清图（列表 320 / 中图 544 / 播放页·黑胶·超级岛 1080）
    static String sizedUrl(String url, int targetPx) {
        if (url == null || !url.contains("googleusercontent.com")) return url;
        int px = targetPx <= 200 ? 320 : targetPx <= 512 ? 544 : 1080;
        int eq = url.indexOf('=');
        String b = eq > 0 ? url.substring(0, eq) : url;
        return b + "=w" + px + "-h" + px + "-l90-rj";
    }

    static String keyOf(String url, int targetPx) {
        // 同图不同用途（列表小图/唱片大图）分开缓存，避免小图被放大糊掉
        int bucket = targetPx <= 200 ? 200 : targetPx <= 512 ? 512 : 1200;
        return bucket + "|" + url;
    }

    static File diskFile(Context ctx, String url) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-1")
                .digest(url.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format(Locale.ROOT, "%02x", b));
            File dir = new File(ctx.getFilesDir(), "cover-cache");
            if (!dir.exists()) dir.mkdirs();
            return new File(dir, sb + ".img");
        } catch (Exception e) { return null; }
    }

    /** 异步把 url 封面装进 ImageView；placeholder 先占位，tag 防复用错图。 */
    public static void loadInto(final Context ctx, final ImageView iv,
                                final String url0, final int targetPx) {
        if (iv == null) return;
        final String url = sizedUrl(url0, targetPx);
        iv.setTag(url);
        iv.setImageBitmap(null);
        if (url == null || url.isEmpty()) return;
        String key = keyOf(url, targetPx);
        Bitmap hit = MEM.get(key);
        if (hit != null && !hit.isRecycled()) { iv.setImageBitmap(hit); return; }
        final Context app = ctx.getApplicationContext();
        POOL.execute(() -> {
            Bitmap bmp = loadBitmapSync(app, url, targetPx);
            if (bmp == null) return;
            MAIN.post(() -> {
                // 行已被复用给别的歌（tag 变了）就不贴，防错位/串图
                if (url.equals(iv.getTag())) iv.setImageBitmap(bmp);
            });
        });
    }

    /** 异步取 Bitmap（唱片大图等非 ImageView 场景），回调在主线程。 */
    public static void loadAsync(final Context ctx, final String url0,
                                 final int targetPx, final Callback cb) {
        final String url = sizedUrl(url0, targetPx);
        if (url == null || url.isEmpty()) { if (cb != null) cb.onBitmap(null); return; }
        Bitmap hit = MEM.get(keyOf(url, targetPx));
        if (hit != null && !hit.isRecycled()) { if (cb != null) cb.onBitmap(hit); return; }
        final Context app = ctx.getApplicationContext();
        POOL.execute(() -> {
            Bitmap bmp = loadBitmapSync(app, url, targetPx);
            MAIN.post(() -> { if (cb != null) cb.onBitmap(bmp); });
        });
    }

    /** 同步加载（后台线程调用）：内存 → 磁盘 → 网络，网络结果落盘。 */
    public static Bitmap loadBitmapSync(Context ctx, String url0, int targetPx) {
        String url = sizedUrl(url0, targetPx);
        if (url == null || url.isEmpty()) return null;
        String key = keyOf(url, targetPx);
        Bitmap hit = MEM.get(key);
        if (hit != null && !hit.isRecycled()) return hit;
        byte[] data = null;
        File f = diskFile(ctx, url);
        if (f != null && f.isFile() && f.length() > 0) {
            try (InputStream in = new FileInputStream(f)) { data = readAll(in); }
            catch (Exception ignored) { data = null; }
        }
        if (data == null) {
            data = fetch(ctx, url);
            if (data != null && f != null) {
                try (FileOutputStream o = new FileOutputStream(f)) { o.write(data); }
                catch (Exception ignored) {}
                pruneDisk(ctx);
            }
        }
        if (data == null) return null;
        Bitmap bmp = decodeDownsampled(data, targetPx);
        if (bmp != null) MEM.put(key, bmp);
        return bmp;
    }

    // 磁盘缓存封顶：超过 300 张删最旧的 60 张，防无限涨
    static void pruneDisk(Context ctx) {
        try {
            File dir = new File(ctx.getFilesDir(), "cover-cache");
            File[] files = dir.listFiles();
            if (files == null || files.length <= 300) return;
            java.util.Arrays.sort(files,
                (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (int i = 0; i < files.length - 240; i++) {
                try { files[i].delete(); } catch (Exception ignored) {}
            }
        } catch (Exception ignored) {}
    }

    static byte[] fetch(Context ctx, String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(12000);
            c.setReadTimeout(20000);
            c.setInstanceFollowRedirects(true);
            c.setRequestProperty("User-Agent", AppVersion.userAgent(ctx));
            if (c.getResponseCode() != 200) return null;
            return readAll(c.getInputStream());
        } catch (Exception e) { return null; }
        finally { if (c != null) c.disconnect(); }
    }

    static Bitmap decodeDownsampled(byte[] data, int targetPx) {
        try {
            BitmapFactory.Options bounds = new BitmapFactory.Options();
            bounds.inJustDecodeBounds = true;
            BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
            int sample = 1;
            int maxSide = Math.max(bounds.outWidth, bounds.outHeight);
            while (targetPx > 0 && maxSide / (sample * 2) >= targetPx) sample *= 2;
            BitmapFactory.Options opt = new BitmapFactory.Options();
            opt.inSampleSize = sample;
            opt.inPreferredConfig = Bitmap.Config.ARGB_8888;
            return BitmapFactory.decodeByteArray(data, 0, data.length, opt);
        } catch (Exception e) { return null; }
    }

    static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }
}
