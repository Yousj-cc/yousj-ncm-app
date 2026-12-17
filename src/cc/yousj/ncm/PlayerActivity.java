package cc.yousj.ncm;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.database.Cursor;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class PlayerActivity extends Activity {
    static final int BG = Color.parseColor("#131209");
    static final int CARD = Color.parseColor("#1c1a12");
    static final int CARD2 = Color.parseColor("#242114");
    static final int AMBER = Color.parseColor("#f0b429");
    static final int AMBER_DIM = Color.parseColor("#8a6a1d");
    static final int INK = Color.parseColor("#f5efe0");
    static final int MUTED = Color.parseColor("#a89f88");
    static final int LINE = Color.parseColor("#332e1d");
    static final int ERR = Color.parseColor("#e08a6d");
    static final int REQ_PICK = 2001;

    PlaybackService svc;
    boolean bound = false;
    DiscView disc;
    ObjectAnimator spin;
    TextView titleTv, artistTv, stateTv, posTv, durTv, countTv;
    ControlView playBtn;
    Button loopBtn;
    SeekBar seek;
    LinearLayout listBox;
    boolean seeking = false;
    LinearLayout lyricsBox;
    ScrollView lyricsScroll;
    TextView lyricsStatus;
    Button lyricsBtn;
    final List<Long> lyricTimes = new ArrayList<>();
    final List<TextView> lyricViews = new ArrayList<>();
    int lyricIndex = -1;
    String lyricsUri = null;
    int lyricsGen = 0;
    boolean lyricsLoaded = false;
    long lyricsFailAt = 0;
    long lyricOffsetMs = 0;      // 用户微调：正数=歌词提前显示
    long lyricTagOffsetMs = 0;   // LRC 自带 [offset:] 标签
    TextView offsetTv;
    boolean recognizing = false;
    String coverUri = null;
    String metaArtist = null;
    int coverGen = 0;
    final Handler handler = new Handler(Looper.getMainLooper());
    final Runnable ticker = new Runnable() {
        @Override public void run() {
            updateProgress();
            handler.postDelayed(this, 500);
        }
    };

    final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) {
            svc = ((PlaybackService.LocalBinder) b).get();
            bound = true;
            svc.setListener(() -> runOnUiThread(() -> refresh()));
            handleIncoming(getIntent());
            refresh();
        }
        @Override public void onServiceDisconnected(ComponentName n) { bound = false; svc = null; }
    };

    int dp(float v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    GradientDrawable bg(int color, float radius, int stroke, int w) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color); d.setCornerRadius(dp(radius));
        if (w > 0) d.setStroke(dp(w), stroke);
        return d;
    }

    TextView tv(String s, float size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(size); t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    LinearLayout.LayoutParams mt(int v) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(v); return lp;
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        if (Build.VERSION.SDK_INT >= 33) {
            try { requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1); }
            catch (Exception ignored) {}
        }
        ScrollView scroll = new ScrollView(this);
        GradientDrawable pageBg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{Color.parseColor("#1d190d"), BG, Color.parseColor("#0e0d07")});
        scroll.setBackground(pageBg); scroll.setVerticalScrollBarEnabled(false);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(22), dp(20), dp(22), dp(32));
        scroll.addView(root, new ViewGroup.LayoutParams(-1, -2));

        // 头部小品牌行 + 低调添加按钮
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(this);
        logo.setImageResource(cc.yousj.ncmconverter.R.mipmap.ic_launcher);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        head.addView(logo, new LinearLayout.LayoutParams(dp(32), dp(32)));
        LinearLayout brandBox = new LinearLayout(this);
        brandBox.setOrientation(LinearLayout.VERTICAL);
        brandBox.setPadding(dp(10), 0, 0, 0);
        brandBox.addView(tv("Yousj 播放器", 15, INK, true));
        brandBox.addView(tv("NCM 直接播 · MP3 · FLAC · MP4 · M4A", 11, MUTED, false));
        head.addView(brandBox, new LinearLayout.LayoutParams(0, -2, 1f));
        Button addBtn = pillBtn("＋ 添加文件", INK);
        addBtn.setOnClickListener(v -> pickFiles());
        head.addView(addBtn, new LinearLayout.LayoutParams(-2, dp(38)));
        root.addView(head);

        // 唱片机：黑胶大盘 + 中心封面 + 唱臂（播放搭上、暂停移开，盘面带封面转）
        disc = new DiscView(this);
        LinearLayout.LayoutParams discLp = new LinearLayout.LayoutParams(-1, dp(308));
        discLp.topMargin = dp(14);
        root.addView(disc, discLp);
        spin = ObjectAnimator.ofFloat(disc, "discAngle", 0f, 360f);
        spin.setDuration(18000);
        spin.setRepeatCount(ValueAnimator.INFINITE);
        spin.setInterpolator(new LinearInterpolator());

        // 歌名 / 歌手 / 状态
        titleTv = tv("还没选歌", 22, INK, true);
        titleTv.setGravity(Gravity.CENTER);
        titleTv.setMaxLines(2);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = mt(8);
        root.addView(titleTv, titleLp);
        artistTv = tv("添加文件开始播放", 14, MUTED, false);
        artistTv.setGravity(Gravity.CENTER);
        artistTv.setMaxLines(1);
        artistTv.setEllipsize(TextUtils.TruncateAt.END);
        root.addView(artistTv, mt(6));
        stateTv = tv("", 12, AMBER, false);
        stateTv.setGravity(Gravity.CENTER);
        root.addView(stateTv, mt(8));

        // 进度条
        seek = new SeekBar(this);
        seek.setMax(1000);
        styleSeek(seek);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                if (fromUser && svc != null) {
                    int dur = svc.getDuration();
                    if (dur > 0) posTv.setText(fmtTime(dur * p / 1000));
                }
            }
            @Override public void onStartTrackingTouch(SeekBar sb) { seeking = true; }
            @Override public void onStopTrackingTouch(SeekBar sb) {
                seeking = false;
                if (svc != null) {
                    int dur = svc.getDuration();
                    if (dur > 0) svc.seekTo(dur * sb.getProgress() / 1000);
                }
            }
        });
        LinearLayout.LayoutParams seekLp = new LinearLayout.LayoutParams(-1, dp(36));
        seekLp.topMargin = dp(18);
        root.addView(seek, seekLp);

        LinearLayout times = new LinearLayout(this);
        times.setOrientation(LinearLayout.HORIZONTAL);
        posTv = tv("0:00", 12, MUTED, false);
        durTv = tv("0:00", 12, MUTED, false);
        durTv.setGravity(Gravity.END);
        times.addView(posTv, new LinearLayout.LayoutParams(0, -2, 1f));
        times.addView(durTv, new LinearLayout.LayoutParams(0, -2, 1f));
        root.addView(times);

        // 控制组：上一首 / 大圆播放 / 下一首
        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        controls.setGravity(Gravity.CENTER);
        ControlView prevBtn = new ControlView(this, ControlView.PREV, false);
        prevBtn.setContentDescription("上一首");
        prevBtn.setOnClickListener(v -> { if (svc != null) svc.prev(); });
        playBtn = new ControlView(this, ControlView.PLAY, true);
        playBtn.setContentDescription("播放或暂停");
        playBtn.setOnClickListener(v -> { if (svc != null) svc.toggle(); });
        ControlView nextBtn = new ControlView(this, ControlView.NEXT, false);
        nextBtn.setContentDescription("下一首");
        nextBtn.setOnClickListener(v -> { if (svc != null) svc.next(true); });
        controls.addView(prevBtn, new LinearLayout.LayoutParams(dp(56), dp(56)));
        LinearLayout.LayoutParams pp = new LinearLayout.LayoutParams(dp(74), dp(74));
        pp.leftMargin = dp(24); pp.rightMargin = dp(24);
        controls.addView(playBtn, pp);
        controls.addView(nextBtn, new LinearLayout.LayoutParams(dp(56), dp(56)));
        root.addView(controls, mt(16));

        // 循环 pill
        LinearLayout loopRow = new LinearLayout(this);
        loopRow.setGravity(Gravity.CENTER);
        loopBtn = pillBtn("↻ 列表循环", AMBER);
        loopBtn.setOnClickListener(v -> { if (svc != null) { svc.cycleLoop(); refresh(); } });
        LinearLayout.LayoutParams loopLp = new LinearLayout.LayoutParams(-2, dp(40));
        loopRow.addView(loopBtn, loopLp);
        root.addView(loopRow, mt(16));


        // 歌词：先查同步歌词（LRCLIB），查不到可模型识别（大阪 Whisper）
        LinearLayout lyricsHead = new LinearLayout(this);
        lyricsHead.setOrientation(LinearLayout.HORIZONTAL);
        lyricsHead.setGravity(Gravity.CENTER_VERTICAL);
        lyricsHead.addView(tv("歌词", 16, INK, true),
            new LinearLayout.LayoutParams(0, -2, 1f));
        lyricsBtn = pillBtn("识别歌词", AMBER);
        lyricsBtn.setOnClickListener(v -> recognizeLyrics());
        lyricsHead.addView(lyricsBtn, new LinearLayout.LayoutParams(-2, dp(36)));
        root.addView(lyricsHead, mt(26));
        lyricsStatus = tv("", 12, MUTED, false);
        root.addView(lyricsStatus, mt(6));
        // 歌词时间校准：提前/延后 0.5 秒，按歌记住
        LinearLayout offsetRow = new LinearLayout(this);
        offsetRow.setOrientation(LinearLayout.HORIZONTAL);
        offsetRow.setGravity(Gravity.CENTER_VERTICAL);
        offsetRow.addView(tv("歌词校准", 12, MUTED, false));
        Button earlyBtn = pillBtn("提前 0.5s", INK);
        earlyBtn.setOnClickListener(v -> adjustLyricOffset(500));
        LinearLayout.LayoutParams obLp = new LinearLayout.LayoutParams(-2, dp(34));
        obLp.leftMargin = dp(10);
        offsetRow.addView(earlyBtn, obLp);
        Button lateBtn = pillBtn("延后 0.5s", INK);
        lateBtn.setOnClickListener(v -> adjustLyricOffset(-500));
        LinearLayout.LayoutParams obLp2 = new LinearLayout.LayoutParams(-2, dp(34));
        obLp2.leftMargin = dp(8);
        offsetRow.addView(lateBtn, obLp2);
        offsetTv = tv("", 12, AMBER, false);
        LinearLayout.LayoutParams otLp = new LinearLayout.LayoutParams(-2, -2);
        otLp.leftMargin = dp(10);
        offsetRow.addView(offsetTv, otLp);
        root.addView(offsetRow, mt(8));
        updateOffsetLabel();
        lyricsScroll = new ScrollView(this);
        lyricsScroll.setVerticalScrollBarEnabled(false);
        lyricsScroll.setBackground(bg(CARD, 18, LINE, 1));
        lyricsScroll.setOnTouchListener((v, e) -> {
            v.getParent().requestDisallowInterceptTouchEvent(true);
            return false;
        });
        lyricsBox = new LinearLayout(this);
        lyricsBox.setOrientation(LinearLayout.VERTICAL);
        lyricsBox.setPadding(dp(18), dp(16), dp(18), dp(16));
        lyricsScroll.addView(lyricsBox, new ViewGroup.LayoutParams(-1, -2));
        LinearLayout.LayoutParams lyricsLp = new LinearLayout.LayoutParams(-1, dp(230));
        lyricsLp.topMargin = dp(10);
        root.addView(lyricsScroll, lyricsLp);

        // 播放列表
        LinearLayout listHead = new LinearLayout(this);
        listHead.setOrientation(LinearLayout.HORIZONTAL);
        listHead.setGravity(Gravity.CENTER_VERTICAL);
        listHead.addView(tv("播放列表", 16, INK, true),
            new LinearLayout.LayoutParams(0, -2, 1f));
        countTv = tv("", 12.5f, MUTED, false);
        listHead.addView(countTv);
        root.addView(listHead, mt(30));

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        listBox.setBackground(bg(CARD, 18, LINE, 1));
        listBox.setPadding(0, dp(6), 0, dp(6));
        root.addView(listBox, mt(12));

        TextView foot = tv("后台播放时通知栏可暂停 / 切歌 · Yousj 出品", 12, MUTED, false);
        foot.setGravity(Gravity.CENTER);
        root.addView(foot, mt(26));

        setContentView(scroll);
        Intent svcIntent = new Intent(this, PlaybackService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(svcIntent);
        else startService(svcIntent);
        bindService(svcIntent, conn, BIND_AUTO_CREATE);
    }

    Button pillBtn(String s, int color) {
        Button b = new Button(this);
        b.setText(s); b.setTextSize(13); b.setTextColor(color);
        b.setTypeface(Typeface.DEFAULT_BOLD); b.setAllCaps(false);
        b.setMinWidth(0); b.setMinimumWidth(0);
        b.setMinHeight(0); b.setMinimumHeight(0);
        b.setPadding(dp(16), 0, dp(16), 0);
        b.setStateListAnimator(null);
        b.setBackground(bg(CARD, 999, LINE, 1));
        return b;
    }

    void styleSeek(SeekBar sb) {
        GradientDrawable track = new GradientDrawable();
        track.setColor(LINE); track.setCornerRadius(dp(2));
        GradientDrawable prog = new GradientDrawable();
        prog.setColor(AMBER); prog.setCornerRadius(dp(2));
        ClipDrawable clip = new ClipDrawable(prog, Gravity.LEFT, ClipDrawable.HORIZONTAL);
        LayerDrawable layers = new LayerDrawable(new android.graphics.drawable.Drawable[]{track, clip});
        layers.setId(0, android.R.id.background);
        layers.setId(1, android.R.id.progress);
        layers.setLayerHeight(0, dp(4));
        layers.setLayerHeight(1, dp(4));
        sb.setProgressDrawable(layers);
        GradientDrawable thumb = new GradientDrawable();
        thumb.setShape(GradientDrawable.OVAL);
        thumb.setColor(AMBER);
        thumb.setStroke(dp(2), BG);
        thumb.setSize(dp(16), dp(16));
        sb.setThumb(thumb);
        sb.setSplitTrack(false);
        sb.setPadding(dp(8), dp(10), dp(8), dp(10));
    }

    void pickFiles() {
        // 优先拉起系统文件管理器（小米澎湃/华为等）选文件，拉不起回退原生 SAF
        // 不限 mime，.ncm 也能选进来直接播
        FilePicker.pickFiles(this, REQ_PICK, null);
    }

    void handleIncoming(Intent it) {
        if (it == null || svc == null) return;
        Uri u = it.getData();
        if (u == null) return;
        grant(u); // 持久化授权，关掉 App 再打开列表还在、还能播
        // 同一首已经是当前曲：正在播就别重播，暂停着就续播，真失败过才重试
        PlaybackService.Track cur = svc.current();
        if (cur != null && cur.uri.toString().equals(u.toString())) {
            if (svc.playing) { refresh(); return; }
            if (svc.prepared && svc.error == null) { svc.resume(); return; }
            svc.playAt(svc.index);
            return;
        }
        String title = it.getStringExtra("title");
        if (title == null) title = queryName(u);
        for (int i = 0; i < svc.playlist.size(); i++) {
            if (svc.playlist.get(i).uri.toString().equals(u.toString())) { svc.playAt(i); return; }
        }
        List<PlaybackService.Track> one = new ArrayList<>();
        one.add(new PlaybackService.Track(u, title));
        svc.addTracks(one, true);
    }

    @Override protected void onNewIntent(Intent it) {
        super.onNewIntent(it);
        setIntent(it);
        handleIncoming(it);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req != REQ_PICK || res != RESULT_OK || data == null || svc == null) return;
        List<PlaybackService.Track> tracks = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                Uri u = data.getClipData().getItemAt(i).getUri();
                grant(u);
                tracks.add(new PlaybackService.Track(u, queryName(u)));
            }
        } else if (data.getData() != null) {
            grant(data.getData());
            tracks.add(new PlaybackService.Track(data.getData(), queryName(data.getData())));
        }
        if (!tracks.isEmpty()) svc.addTracks(tracks, svc.current() == null);
        refresh();
    }

    void grant(Uri u) {
        try { getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION); }
        catch (Exception ignored) {}
    }

    String queryName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0 && c.getString(i) != null) return c.getString(i);
            }
        } catch (Exception ignored) {}
        String p = uri.getLastPathSegment();
        return p == null ? "未知文件" : p;
    }

    // 「歌手 - 歌名.mp3」拆成 [歌名, 歌手]；拆不出歌手为 null
    static String[] splitTitle(String raw) {
        String s = raw == null ? "" : raw.trim();
        s = s.replaceFirst("(?i)\\.(mp3|flac|wav|m4a|ogg|aac|mp4|mkv|webm|opus|ncm)$", "");
        for (String sep : new String[]{" - ", " – ", " — "}) {
            int i = s.indexOf(sep);
            if (i > 0 && i + sep.length() < s.length()) {
                return new String[]{s.substring(i + sep.length()).trim(), s.substring(0, i).trim()};
            }
        }
        return new String[]{s, null};
    }

    void updateTitleTexts() {
        PlaybackService.Track t = svc != null ? svc.current() : null;
        if (t == null) {
            titleTv.setText("还没选歌");
            artistTv.setText("点右上角添加文件，或从转换列表点已保存的歌进来");
            return;
        }
        String[] parts = splitTitle(t.title);
        titleTv.setText(parts[0].isEmpty() ? t.title : parts[0]);
        String artist = t.artist != null && !t.artist.isEmpty() ? t.artist
            : parts[1] != null ? parts[1] : metaArtist;
        artistTv.setText(artist != null && !artist.trim().isEmpty() ? artist.trim() : "未知歌手");
    }

    // 原图高清解码：不预缩略，超大图才降采样到 1600px 级别防爆内存
    static Bitmap decodeCover(byte[] data) {
        if (data == null || data.length == 0) return null;
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeByteArray(data, 0, data.length, bounds);
        BitmapFactory.Options opt = new BitmapFactory.Options();
        opt.inPreferredConfig = Bitmap.Config.ARGB_8888;
        int sample = 1;
        while (bounds.outWidth / (sample * 2) >= 1600
                && bounds.outHeight / (sample * 2) >= 1600) sample *= 2;
        opt.inSampleSize = sample;
        return BitmapFactory.decodeByteArray(data, 0, data.length, opt);
    }

    // 网易云专辑图链接带尺寸参数时要最大图（param=1200y1200）
    Bitmap fetchBigCover(String albumPic) {
        if (albumPic == null || !albumPic.startsWith("http")) return null;
        String url = albumPic.replaceFirst("(?i)[?&]param=[^&]*", "");
        url += (url.contains("?") ? "&" : "?") + "param=1200y1200";
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(10000); c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", "YousjNCM/1.4.5 (yousj.cc)");
            if (c.getResponseCode() != 200) return null;
            return decodeCover(readAll(c.getInputStream()));
        } catch (Exception e) { return null; }
        finally { if (c != null) c.disconnect(); }
    }

    void ensureCover(PlaybackService.Track t) {
        if (t == null) {
            coverUri = null; metaArtist = null; coverGen++;
            disc.setCover(null);
            return;
        }
        String key = t.uri.toString();
        if (key.equals(coverUri)) return;
        coverUri = key; metaArtist = null;
        disc.setCover(null);
        final int gen = ++coverGen;
        final Uri uri = t.uri;
        final boolean isNcm = t.isNcm();
        new Thread(() -> {
            Bitmap bmp = null;
            String artist = null;
            if (isNcm) {
                // NCM 封面/歌手从元信息读
                try {
                    java.io.InputStream in = "file".equals(uri.getScheme())
                        ? new java.io.FileInputStream(new java.io.File(uri.getPath()))
                        : getContentResolver().openInputStream(uri);
                    if (in != null) {
                        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                        byte[] buf = new byte[65536]; int n;
                        while ((n = in.read(buf)) > 0) {
                            out.write(buf, 0, n);
                            if (out.size() >= 4 * 1024 * 1024) break;
                        }
                        in.close();
                        MainActivity.Ncm.Meta m = MainActivity.Ncm.parseMeta(out.toByteArray());
                        if (m != null) {
                            if (m.cover != null) bmp = decodeCover(m.cover);
                            artist = m.artist;
                            // NCM 内嵌封面常是小图：有专辑大图链接就取最大尺寸
                            Bitmap big = fetchBigCover(m.albumPic);
                            if (big != null && (bmp == null
                                    || big.getWidth() * big.getHeight()
                                        > bmp.getWidth() * bmp.getHeight())) bmp = big;
                        }
                    }
                } catch (Exception ignored) {}
            } else {
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                try {
                    mmr.setDataSource(PlayerActivity.this, uri);
                    byte[] pic = mmr.getEmbeddedPicture();
                    if (pic != null && pic.length > 0) bmp = decodeCover(pic);
                    artist = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_ARTIST);
                } catch (Exception ignored) {
                } finally {
                    try { mmr.release(); } catch (Exception ignored) {}
                }
            }
            final Bitmap fb = bmp;
            final String fa = artist;
            runOnUiThread(() -> {
                if (gen != coverGen) return;
                if (svc == null || svc.current() == null
                        || !key.equals(svc.current().uri.toString())) return;
                metaArtist = fa;
                disc.setCover(fb);
                updateTitleTexts();
                if (!lyricsLoaded && !recognizing && svc.current() != null) {
                    lyricsFailAt = 0;
                    ensureLyrics(svc.current());
                }
            });
        }).start();
    }


    // ---------- 歌词：LRCLIB 同步歌词优先，模型识别兜底，结果本地缓存 ----------
    File lyricsCacheFile(String uri) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-1")
                .digest(uri.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format(Locale.ROOT, "%02x", b));
            File dir = new File(getFilesDir(), "lyrics-v2");
            dir.mkdirs();
            return new File(dir, sb + ".lrc");
        } catch (Exception e) { return null; }
    }

    // 剥掉分轨/版本后缀再查歌词：--vocals、--accompaniment、(Acapella)、【纯人声】等
    static String cleanSongName(String name) {
        String s = name == null ? "" : name.trim();
        s = s.replace('_', ' ');
        s = s.replaceFirst("^\\d{1,3}[.、\\s-]+", "");           // 曲目号
        s = s.replaceAll("(?i)\\s*--.*$", "");                    // --vocals 等一切双横线后缀
        s = s.replaceAll("(?i)\\s*-\\s*(vocals?|accompaniment|instrumental|drum beat|bass|enhanced|acapella)\\b.*$", "");
        s = s.replaceAll("(?i)\\s*[(（\\[【][^)）\\]】]*(acapella|instrumental|vocals?|纯人声|纯伴奏|伴奏|人声|enhanced)[^)）\\]】]*[)）\\]】]", "");
        s = s.replaceAll("(?i)\\s+(acapella|instrumental|纯人声|纯伴奏)\\s*$", "");
        return s.replaceAll("\\s+", " ").trim();
    }

    static String cleanArtistName(String name) {
        String s = name == null ? "" : name.trim();
        if (s.equals("未知歌手") || s.equalsIgnoreCase("unknown")
                || s.equalsIgnoreCase("unknown artist")) return "";
        return cleanSongName(s);
    }

    void ensureLyrics(PlaybackService.Track t) {
        if (t == null) {
            if (lyricsUri != null) {
                lyricsUri = null; lyricsGen++;
                showLyrics(null, "选一首歌，这里显示歌词");
            }
            return;
        }
        String key = t.uri.toString();
        if (key.equals(lyricsUri)) {
            // 上次没查到不长期挡住：隔 20 秒后刷新/回前台自动重试
            if (lyricsLoaded || recognizing
                    || System.currentTimeMillis() - lyricsFailAt < 20000) return;
        }
        lyricsUri = key;
        lyricsLoaded = false;
        lyricTagOffsetMs = 0;
        lyricOffsetMs = getSharedPreferences("lyrics_offset", MODE_PRIVATE)
            .getLong(key, 0);
        updateOffsetLabel();
        final int gen = ++lyricsGen;
        recognizing = false;
        lyricsBtn.setEnabled(true);
        lyricsBtn.setText("识别歌词");
        showLyrics(null, "正在查同步歌词…");
        String[] parts = splitTitle(t.title);
        final String song = cleanSongName(parts[0]);
        final String artist = cleanArtistName(
            t.artist != null && !t.artist.isEmpty() ? t.artist
            : parts[1] != null ? parts[1]
            : metaArtist != null ? metaArtist : "");
        final int durSec = svc != null ? svc.getDuration() / 1000 : 0;
        new Thread(() -> {
            String lrc = null, source = null;
            File cache = lyricsCacheFile(key);
            if (cache != null && cache.isFile() && cache.length() > 0) {
                try { lrc = new String(readAll(new FileInputStream(cache)), StandardCharsets.UTF_8);
                      source = "本地缓存"; } catch (Exception ignored) {}
            }
            if (lrc == null && !song.isEmpty()) {
                lrc = fetchLrclib(song, artist, durSec);
                if (lrc != null) { source = "同步歌词 · LRCLIB"; saveLyricsCache(cache, lrc); }
            }
            final String fl = lrc, fs = source;
            runOnUiThread(() -> {
                if (gen != lyricsGen) return;
                if (fl != null) { lyricsLoaded = true; showLyrics(fl, fs); }
                else {
                    lyricsFailAt = System.currentTimeMillis();
                    showLyrics(null, "没查到同步歌词，点「识别歌词」用模型听一遍生成");
                }
            });
        }).start();
    }

    void updateOffsetLabel() {
        if (offsetTv == null) return;
        long total = lyricOffsetMs + lyricTagOffsetMs;
        offsetTv.setText(total == 0 ? "已对齐"
            : String.format(Locale.ROOT, "%s %.1fs", total > 0 ? "提前" : "延后",
                Math.abs(total) / 1000.0));
    }

    void adjustLyricOffset(long delta) {
        lyricOffsetMs = Math.max(-10000, Math.min(10000, lyricOffsetMs + delta));
        if (lyricsUri != null) {
            getSharedPreferences("lyrics_offset", MODE_PRIVATE).edit()
                .putLong(lyricsUri, lyricOffsetMs).apply();
        }
        updateOffsetLabel();
        lyricIndex = -1;
        updateProgress();
    }

    void saveLyricsCache(File cache, String lrc) {
        if (cache == null) return;
        try (FileOutputStream o = new FileOutputStream(cache)) {
            o.write(lrc.getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {}
    }

    static byte[] readAll(InputStream in) throws Exception {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buf = new byte[65536]; int n;
        while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
        in.close();
        return out.toByteArray();
    }

    String httpGet(String url) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000); c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", "YousjNCM/1.4.5 (yousj.cc)");
            if (c.getResponseCode() != 200) return null;
            return new String(readAll(c.getInputStream()), StandardCharsets.UTF_8);
        } catch (Exception e) { return null; }
        finally { if (c != null) c.disconnect(); }
    }

    static int lyricLineCount(String lrc) {
        int n = 0;
        for (String line : lrc.split("\n")) if (line.trim().length() > 10) n++;
        return n;
    }

    // 伴唱/语气词计数：oh、ow、ooh、yeah、uh 等，越全越优先
    static int interjectionCount(String lrc) {
        java.util.regex.Matcher m = java.util.regex.Pattern
            .compile("(?i)\\b(oh+|ow+|ooh+|yeah|uh+|ah+|hey|woo+|la la|na na)\\b")
            .matcher(lrc);
        int n = 0;
        while (m.find() && n < 40) n++;
        return n;
    }

    static String normName(String s) {
        return s == null ? "" : s.toLowerCase(Locale.ROOT)
            .replaceAll("[^a-z0-9\u4e00-\u9fff]", "");
    }

    String fetchLrclib(String song, String artist, int durSec) {
        // 多路查：歌名+歌手 → 只歌名 → q 全文；结果按歌名/歌手匹配度+时长挑
        String[][] queries = new String[3][];
        try {
            String encSong = URLEncoder.encode(song, "UTF-8");
            String encArtist = artist != null && !artist.isEmpty()
                ? URLEncoder.encode(artist, "UTF-8") : null;
            queries[0] = encArtist != null
                ? new String[]{"track_name=" + encSong + "&artist_name=" + encArtist} : null;
            queries[1] = new String[]{"track_name=" + encSong};
            queries[2] = new String[]{"q=" + URLEncoder.encode(
                song + (encArtist != null ? " " + artist : ""), "UTF-8")};
        } catch (Exception e) { return null; }
        String wantSong = normName(song), wantArtist = normName(artist);
        String bestPlain = null;
        for (String[] qq : queries) {
            if (qq == null) continue;
            try {
                String body = httpGet("https://lrclib.net/api/search?" + qq[0]);
                if (body == null) continue;
                org.json.JSONArray arr = new org.json.JSONArray(body);
                String best = null;
                long bestScore = Long.MAX_VALUE;
                for (int i = 0; i < arr.length(); i++) {
                    org.json.JSONObject o = arr.optJSONObject(i);
                    if (o == null || o.optBoolean("instrumental")) continue;
                    String track = normName(o.optString("trackName", ""));
                    String art = normName(o.optString("artistName", ""));
                    // 歌名必须对得上（相等或互相包含），防只搜歌名时串歌
                    if (!track.equals(wantSong)
                            && !track.contains(wantSong) && !wantSong.contains(track)) continue;
                    String synced = o.optString("syncedLyrics", "");
                    String plain = o.optString("plainLyrics", "");
                    if (bestPlain == null && !plain.isEmpty()
                            && (wantArtist.isEmpty() || art.contains(wantArtist)
                                || wantArtist.contains(art))) bestPlain = plain;
                    if (synced.isEmpty()) continue;
                    // 时长越接近越准（防时间差）；同等时长下优先行数全、
                    // 带 oh/ow/ooh 等伴唱语气词的完整版本
                    long durDiff = durSec > 0
                        ? Math.abs(Math.round(o.optDouble("duration", 0)) - durSec) : i;
                    long score = durDiff * 20;
                    if (!wantArtist.isEmpty() && !art.contains(wantArtist)
                            && !wantArtist.contains(art)) score += 100000;
                    if (!track.equals(wantSong)) score += 10000;
                    score -= Math.min(lyricLineCount(synced), 90);
                    score -= interjectionCount(synced) * 3;
                    if (score < bestScore) { bestScore = score; best = synced; }
                }
                if (best != null) return best;
            } catch (Exception ignored) {}
        }
        return bestPlain;
    }

    void recognizeLyrics() {
        if (svc == null || svc.current() == null || recognizing) return;
        PlaybackService.Track t = svc.current();
        final String key = t.uri.toString();
        final int gen = lyricsGen;
        recognizing = true;
        lyricsBtn.setEnabled(false);
        lyricsBtn.setText("识别中…");
        lyricsStatus.setText("先再查一次同步歌词，查不到再上传大阪模型识别");
        String[] rparts = splitTitle(t.title);
        final String rsong = cleanSongName(rparts[0]);
        final String rartist = cleanArtistName(
            t.artist != null && !t.artist.isEmpty() ? t.artist
            : rparts[1] != null ? rparts[1]
            : metaArtist != null ? metaArtist : "");
        final int rdur = svc != null ? svc.getDuration() / 1000 : 0;
        new Thread(() -> {
            String lrc = null, err = null;
            try {
                if (!rsong.isEmpty()) lrc = fetchLrclib(rsong, rartist, rdur);
                if (lrc != null) {
                    saveLyricsCache(lyricsCacheFile(key), lrc);
                    final String fl2 = lrc;
                    runOnUiThread(() -> {
                        recognizing = false;
                        lyricsBtn.setEnabled(true);
                        lyricsBtn.setText("识别歌词");
                        if (gen != lyricsGen) return;
                        lyricsLoaded = true;
                        showLyrics(fl2, "同步歌词 · LRCLIB");
                    });
                    return;
                }
                runOnUiThread(() -> {
                    if (gen == lyricsGen && recognizing)
                        lyricsStatus.setText("同步歌词没查到，上传到大阪模型识别中，整首要几分钟，播着等就行");
                });
                byte[] data = "file".equals(t.uri.getScheme())
                    ? readAll(new FileInputStream(new File(t.uri.getPath())))
                    : readAll(getContentResolver().openInputStream(t.uri));
                if (data.length > 80 * 1024 * 1024) throw new Exception("文件超过 80MB");
                String boundary = "----yousj" + System.nanoTime();
                HttpURLConnection c = (HttpURLConnection) new URL(
                    MainActivity.API_BASE + "/lyrics").openConnection();
                c.setDoOutput(true);
                c.setConnectTimeout(20000); c.setReadTimeout(300000);
                c.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
                try (OutputStream os = c.getOutputStream()) {
                    os.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                        + t.title.replace("\"", "") + "\"\r\nContent-Type: application/octet-stream\r\n\r\n")
                        .getBytes(StandardCharsets.UTF_8));
                    os.write(data);
                    os.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
                }
                String resp = new String(readAll(c.getInputStream()), StandardCharsets.UTF_8);
                String jid = new org.json.JSONObject(resp).optString("id", "");
                if (jid.isEmpty()) throw new Exception("服务器没接任务");
                for (int i = 0; i < 360; i++) {
                    Thread.sleep(5000);
                    String st = httpGet(MainActivity.API_BASE + "/job/" + jid);
                    if (st == null) continue;
                    org.json.JSONObject job = new org.json.JSONObject(st);
                    String status = job.optString("status", "");
                    final String msg = job.optString("message", "");
                    runOnUiThread(() -> {
                        if (gen == lyricsGen && recognizing)
                            lyricsStatus.setText("模型识别中 · " + msg);
                    });
                    if ("done".equals(status)) {
                        lrc = httpGet(MainActivity.API_BASE + "/download/" + jid + "/lyrics.lrc");
                        break;
                    }
                    if ("error".equals(status)) { err = msg; break; }
                }
                if (lrc == null && err == null) err = "识别超时，再点一次试试";
            } catch (Exception e) {
                err = e.getMessage() != null ? e.getMessage() : "识别失败";
            }
            final String fl = lrc, fe = err;
            if (fl != null) saveLyricsCache(lyricsCacheFile(key), fl);
            runOnUiThread(() -> {
                recognizing = false;
                lyricsBtn.setEnabled(true);
                lyricsBtn.setText(fl != null ? "识别歌词" : "再识别一次");
                if (gen != lyricsGen) return;
                if (fl != null) { lyricsLoaded = true; showLyrics(fl, "模型识别 · 大阪 Whisper"); }
                else {
                    lyricsFailAt = 0; // 失败不挡重试，马上能再点/自动重查
                    lyricsStatus.setText((fe != null ? fe : "识别失败") + "，可以再点一次");
                }
            });
        }).start();
    }

    void showLyrics(String lrc, String status) {
        lyricsStatus.setText(status != null ? status : "");
        lyricsBox.removeAllViews();
        lyricTimes.clear(); lyricViews.clear(); lyricIndex = -1;
        if (lrc == null || lrc.trim().isEmpty()) {
            TextView empty = tv("暂无歌词", 14, MUTED, false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, dp(30), 0, dp(30));
            lyricsBox.addView(empty);
            return;
        }
        java.util.regex.Pattern pat = java.util.regex.Pattern
            .compile("\\[(\\d+):(\\d+(?:\\.\\d+)?)\\](.*)");
        for (String raw : lrc.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            long time = -1; String text = line;
            java.util.regex.Matcher m = pat.matcher(line);
            if (m.matches()) {
                time = Long.parseLong(m.group(1)) * 60000
                    + Math.round(Double.parseDouble(m.group(2)) * 1000);
                text = m.group(3).trim();
                if (text.isEmpty()) continue;
            } else if (line.startsWith("[") && line.contains(":")) {
                // [offset:+500] 是 LRC 自带时间校准，读出来用
                java.util.regex.Matcher om = java.util.regex.Pattern
                    .compile("(?i)\\[offset:\\s*([+-]?\\d+)\\]").matcher(line);
                if (om.find()) {
                    try { lyricTagOffsetMs = Long.parseLong(om.group(1)); }
                    catch (Exception ignored) {}
                    updateOffsetLabel();
                }
                continue; // [ti:] [ar:] 等元信息
            }
            TextView tvLine = tv(text, 15, MUTED, false);
            tvLine.setGravity(Gravity.CENTER);
            tvLine.setPadding(0, dp(5), 0, dp(5));
            lyricsBox.addView(tvLine);
            lyricTimes.add(time);
            lyricViews.add(tvLine);
        }
        if (lyricViews.isEmpty()) showLyrics(null, status);
    }

    void updateLyricHighlight(int posMs) {
        if (lyricTimes.isEmpty()) return;
        int idx = -1;
        for (int i = 0; i < lyricTimes.size(); i++) {
            long t = lyricTimes.get(i);
            if (t >= 0 && t <= posMs) idx = i;
            else if (t > posMs) break;
        }
        if (idx == lyricIndex) return;
        if (lyricIndex >= 0 && lyricIndex < lyricViews.size()) {
            TextView old = lyricViews.get(lyricIndex);
            old.setTextColor(MUTED); old.setTextSize(15);
            old.setTypeface(Typeface.DEFAULT);
        }
        lyricIndex = idx;
        if (idx >= 0) {
            TextView cur = lyricViews.get(idx);
            cur.setTextColor(AMBER); cur.setTextSize(17);
            cur.setTypeface(Typeface.DEFAULT_BOLD);
            lyricsScroll.post(() -> {
                int y = cur.getTop() - lyricsScroll.getHeight() / 2 + cur.getHeight() / 2;
                lyricsScroll.smoothScrollTo(0, Math.max(0, y));
            });
        }
    }

    void updateSpin() {
        boolean playing = svc != null && svc.playing;
        if (disc != null) disc.setPlaying(playing);
        if (spin == null) return;
        if (playing) {
            if (!spin.isStarted()) spin.start();
            else if (spin.isPaused()) spin.resume();
        } else if (spin.isStarted() && !spin.isPaused()) {
            spin.pause();
        }
    }

    void refresh() {
        if (svc == null) return;
        PlaybackService.Track t = svc.current();
        ensureCover(t);
        ensureLyrics(t);
        updateTitleTexts();
        // 正在播就不显示错误（双保险，根因已在 Service 代次校验修掉）
        if (svc.error != null && !svc.playing) {
            stateTv.setText(svc.error);
            stateTv.setTextColor(ERR);
        } else if (t == null) {
            stateTv.setText("");
        } else {
            stateTv.setText(svc.playing ? "播放中 · 切到后台也能继续" : "已暂停");
            stateTv.setTextColor(svc.playing ? AMBER : MUTED);
        }
        playBtn.setPlaying(svc.playing);
        loopBtn.setText(svc.loopMode == 2 ? "↻ 单曲循环"
            : svc.loopMode == 1 ? "↻ 列表循环" : "→ 不循环");
        loopBtn.setTextColor(svc.loopMode == 0 ? MUTED : AMBER);
        loopBtn.setBackground(bg(CARD, 999, svc.loopMode == 0 ? LINE : AMBER_DIM, 1));
        countTv.setText(svc.playlist.isEmpty() ? "" : "共 " + svc.playlist.size() + " 首");
        listBox.removeAllViews();
        if (svc.playlist.isEmpty()) {
            TextView empty = tv("还没有歌，点右上角「添加文件」选几首进来，.ncm 也能直接播", 13.5f, MUTED, false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(16), dp(20), dp(16), dp(20));
            listBox.addView(empty);
        }
        for (int i = 0; i < svc.playlist.size(); i++) {
            final int idx = i;
            boolean cur = i == svc.index;
            if (i > 0) {
                View div = new View(this);
                div.setBackgroundColor(LINE);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, 1);
                dlp.leftMargin = dp(56); dlp.rightMargin = dp(16);
                listBox.addView(div, dlp);
            }
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), 0, dp(14), 0);
            if (cur) row.setBackground(bg(Color.parseColor("#26200f"), 12, 0, 0));
            TextView mark = tv(cur ? "▂▄▆" : String.format(Locale.ROOT, "%02d", i + 1),
                cur ? 11 : 13, cur ? AMBER : MUTED, cur);
            mark.setGravity(Gravity.CENTER);
            row.addView(mark, new LinearLayout.LayoutParams(dp(36), -2));
            PlaybackService.Track tr = svc.playlist.get(i);
            String[] parts = splitTitle(tr.title);
            LinearLayout nameBox = new LinearLayout(this);
            nameBox.setOrientation(LinearLayout.VERTICAL);
            nameBox.setPadding(dp(10), 0, 0, 0);
            TextView name = tv(parts[0].isEmpty() ? tr.title : parts[0],
                15, tr.invalid ? MUTED : cur ? AMBER : INK, cur);
            name.setMaxLines(1);
            name.setEllipsize(TextUtils.TruncateAt.END);
            nameBox.addView(name);
            String subArtist = tr.artist != null && !tr.artist.isEmpty() ? tr.artist : parts[1];
            if (tr.invalid) subArtist = "文件没了" + (subArtist != null ? " · " + subArtist : "");
            else if (tr.isNcm()) subArtist = "NCM" + (subArtist != null ? " · " + subArtist : "");
            if (subArtist != null) {
                TextView sub = tv(subArtist, 12, tr.invalid ? ERR : MUTED, false);
                sub.setMaxLines(1);
                sub.setEllipsize(TextUtils.TruncateAt.END);
                nameBox.addView(sub);
            }
            row.addView(nameBox, new LinearLayout.LayoutParams(0, -2, 1f));
            if (cur) {
                TextView tag = tv(svc.playing ? "播放中" : "已暂停", 11,
                    svc.playing ? AMBER : MUTED, false);
                row.addView(tag);
            }
            // 去掉这首：只移出播放列表，不删手机里的文件
            TextView del = tv("✕", 16, MUTED, false);
            del.setGravity(Gravity.CENTER);
            del.setContentDescription("从播放列表去掉");
            del.setPadding(dp(10), dp(8), dp(2), dp(8));
            del.setOnClickListener(v -> {
                if (svc != null) {
                    svc.removeAt(idx);
                    android.widget.Toast.makeText(this, "已从播放列表去掉（文件还在）",
                        android.widget.Toast.LENGTH_SHORT).show();
                    refresh();
                }
            });
            row.addView(del);
            row.setOnClickListener(v -> { if (svc != null) svc.playAt(idx); });
            row.setOnLongClickListener(v -> {
                if (svc != null) { svc.removeAt(idx); refresh(); }
                return true;
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(58));
            lp.leftMargin = dp(6); lp.rightMargin = dp(6);
            listBox.addView(row, lp);
        }
        updateSpin();
        updateProgress();
    }

    void updateProgress() {
        if (svc == null || seeking) return;
        int dur = svc.getDuration(), pos = svc.getPosition();
        seek.setProgress(dur > 0 ? pos * 1000 / dur : 0);
        posTv.setText(fmtTime(pos));
        durTv.setText(fmtTime(dur));
        updateLyricHighlight((int) (pos + lyricOffsetMs + lyricTagOffsetMs));
    }

    static String fmtTime(int ms) {
        if (ms < 0) ms = 0;
        int s = ms / 1000;
        return String.format(Locale.ROOT, "%d:%02d", s / 60, s % 60);
    }

    @Override protected void onResume() {
        super.onResume();
        handler.post(ticker);
        refresh();
    }

    @Override protected void onPause() {
        super.onPause();
        if (svc != null) svc.saveState(); // 保持上次的样子
        handler.removeCallbacks(ticker);
        if (spin != null && spin.isStarted() && !spin.isPaused()) spin.pause();
    }

    @Override protected void onDestroy() {
        if (spin != null) spin.cancel();
        coverGen++;
        if (bound) { try { unbindService(conn); } catch (Exception ignored) {} }
        super.onDestroy();
    }

    // 唱片机：黑色大唱片盘，封面在盘心圆形显示并随盘旋转；
    // 唱臂播放时自动搭到盘面上，暂停时移开（夜城琥珀配色）
    class DiscView extends View {
        Bitmap cover;
        float discAngle = 0f;      // 盘面+封面旋转角（ObjectAnimator 驱动）
        float armT = 0f;           // 0=唱针移开，1=搭在盘面上
        boolean playing = false;
        ValueAnimator armAnim;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        DiscView(Context c) { super(c); }

        void setCover(Bitmap b) { cover = b; invalidate(); }

        public float getDiscAngle() { return discAngle; }
        public void setDiscAngle(float a) { discAngle = a; invalidate(); }

        void setPlaying(boolean v) {
            if (playing == v) return;
            playing = v;
            if (armAnim != null) armAnim.cancel();
            armAnim = ValueAnimator.ofFloat(armT, v ? 1f : 0f);
            armAnim.setDuration(700);
            armAnim.setInterpolator(new DecelerateInterpolator());
            armAnim.addUpdateListener(a -> { armT = (float) a.getAnimatedValue(); invalidate(); });
            armAnim.start();
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            float cx = w / 2f;
            float r = Math.min(w / 2f - dp(14), h * 0.415f);
            float cy = h - r - dp(10);
            float labelR = r * 0.62f;

            // 盘下柔光 + 阴影
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.argb(22, 240, 180, 41));
            canvas.drawCircle(cx, cy, r + dp(9), p);
            p.setColor(Color.argb(90, 0, 0, 0));
            canvas.drawOval(new RectF(cx - r * 0.92f, cy + r * 0.86f,
                cx + r * 0.92f, cy + r * 1.04f), p);

            // 黑胶盘面
            p.setShader(new android.graphics.RadialGradient(cx - r * 0.35f, cy - r * 0.4f,
                r * 1.5f,
                new int[]{Color.parseColor("#2b2b2e"), Color.parseColor("#111113"),
                    Color.parseColor("#050506")},
                new float[]{0f, 0.55f, 1f}, Shader.TileMode.CLAMP));
            canvas.drawCircle(cx, cy, r, p);
            p.setShader(null);
            // 盘面纹路（细同心圆，低透明度）
            p.setStyle(Paint.Style.STROKE);
            for (float f = 0.68f; f <= 0.965f; f += 0.032f) {
                p.setStrokeWidth(dp(1));
                p.setColor(Color.argb(f > 0.9f ? 34 : 20, 245, 239, 224));
                canvas.drawCircle(cx, cy, r * f, p);
            }
            // 盘面反光弧
            p.setStrokeWidth(dp(10));
            p.setColor(Color.argb(16, 245, 239, 224));
            canvas.drawArc(new RectF(cx - r * 0.86f, cy - r * 0.86f,
                cx + r * 0.86f, cy + r * 0.86f), 118f, 52f, false, p);
            canvas.drawArc(new RectF(cx - r * 0.78f, cy - r * 0.78f,
                cx + r * 0.78f, cy + r * 0.78f), -52f, 40f, false, p);
            // 外圈描边
            p.setStrokeWidth(dp(1.5f));
            p.setColor(Color.parseColor("#3a3423"));
            canvas.drawCircle(cx, cy, r - dp(1), p);

            // 盘心封面（随盘旋转）
            canvas.save();
            canvas.rotate(discAngle, cx, cy);
            Path clip = new Path();
            clip.addCircle(cx, cy, labelR, Path.Direction.CW);
            canvas.clipPath(clip);
            if (cover != null && !cover.isRecycled()) {
                int side = Math.min(cover.getWidth(), cover.getHeight());
                int sx = (cover.getWidth() - side) / 2;
                int sy = (cover.getHeight() - side) / 2;
                Rect src = new Rect(sx, sy, sx + side, sy + side);
                RectF dst = new RectF(cx - labelR, cy - labelR, cx + labelR, cy + labelR);
                p.setStyle(Paint.Style.FILL);
                p.setFilterBitmap(true);
                p.setDither(true);
                canvas.drawBitmap(cover, src, dst, p);
            } else {
                p.setStyle(Paint.Style.FILL);
                p.setShader(new LinearGradient(cx - labelR, cy - labelR,
                    cx + labelR, cy + labelR,
                    new int[]{Color.parseColor("#3a2f14"), Color.parseColor("#1c1a12"),
                        Color.parseColor("#0f0e08")},
                    null, Shader.TileMode.CLAMP));
                canvas.drawCircle(cx, cy, labelR, p);
                p.setShader(null);
                p.setColor(AMBER);
                p.setTextAlign(Paint.Align.CENTER);
                p.setTypeface(Typeface.DEFAULT_BOLD);
                p.setTextSize(labelR * 0.72f);
                Paint.FontMetrics fm = p.getFontMetrics();
                canvas.drawText("♪", cx, cy - (fm.ascent + fm.descent) / 2f, p);
            }
            canvas.restore();
            // 封面琥珀圈 + 中心孔
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(2));
            p.setColor(AMBER);
            canvas.drawCircle(cx, cy, labelR - dp(1), p);
            p.setStyle(Paint.Style.FILL);
            p.setColor(BG);
            canvas.drawCircle(cx, cy, r * 0.055f, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(1.5f));
            p.setColor(AMBER);
            canvas.drawCircle(cx, cy, r * 0.055f, p);
            p.setStyle(Paint.Style.FILL);
            canvas.drawCircle(cx, cy, r * 0.018f, p);

            drawTonearm(canvas, cx, cy, r);
        }

        // 唱臂：支点在盘上方，针头播放时落在盘面右上，暂停时抬起移开
        void drawTonearm(Canvas canvas, float cx, float cy, float r) {
            float px = cx + r * 0.30f, py = cy - r - dp(26);
            // 针头落点（盘面）与移开点（盘外右上），按 armT 插值并带一点抬起弧线
            float onX = cx + r * 0.74f, onY = cy - r * 0.52f;
            float offX = cx + r * 1.04f, offY = cy - r * 0.94f;
            float t = armT;
            float nx = offX + (onX - offX) * t;
            float ny = offY + (onY - offY) * t - (float) Math.sin(t * Math.PI) * dp(10);
            // 肘部：支点到针头中点向外弯一点，像网易云的弯臂
            float ex = (px + nx) / 2f + dp(16), ey = (py + ny) / 2f - dp(6);

            Path arm = new Path();
            arm.moveTo(px, py);
            arm.quadTo(ex, ey, nx, ny);
            // 臂影 + 臂身
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeCap(Paint.Cap.ROUND);
            p.setStrokeWidth(dp(6));
            p.setColor(Color.argb(110, 0, 0, 0));
            canvas.save();
            canvas.translate(dp(2), dp(3));
            canvas.drawPath(arm, p);
            canvas.restore();
            p.setStrokeWidth(dp(5));
            p.setColor(INK);
            canvas.drawPath(arm, p);
            p.setStrokeWidth(dp(1.5f));
            p.setColor(Color.argb(120, 240, 180, 41));
            canvas.drawPath(arm, p);

            // 针头（唱头）：沿臂末端方向的小长条 + 琥珀针尖
            float ang = (float) Math.toDegrees(Math.atan2(ny - ey, nx - ex));
            canvas.save();
            canvas.translate(nx, ny);
            canvas.rotate(ang);
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.parseColor("#242114"));
            RectF head = new RectF(-dp(4), -dp(6), dp(20), dp(6));
            canvas.drawRoundRect(head, dp(4), dp(4), p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(1.2f));
            p.setColor(AMBER);
            canvas.drawRoundRect(head, dp(4), dp(4), p);
            p.setStyle(Paint.Style.FILL);
            canvas.drawCircle(dp(16), 0, dp(2.6f), p);
            canvas.restore();

            // 支点底座
            p.setStyle(Paint.Style.FILL);
            p.setColor(CARD2);
            canvas.drawCircle(px, py, dp(15), p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(1.5f));
            p.setColor(AMBER_DIM);
            canvas.drawCircle(px, py, dp(15), p);
            p.setStyle(Paint.Style.FILL);
            p.setColor(INK);
            canvas.drawCircle(px, py, dp(6), p);
            p.setColor(AMBER);
            canvas.drawCircle(px, py, dp(2.6f), p);
            p.setStrokeCap(Paint.Cap.BUTT);
        }
    }

    // 圆形控制按钮，图标手绘，不用 emoji 字形
    class ControlView extends View {
        static final int PREV = 0, PLAY = 1, NEXT = 2;
        final int type;
        final boolean primary;
        boolean playing = false;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        ControlView(Context c, int type, boolean primary) {
            super(c);
            this.type = type;
            this.primary = primary;
            GradientDrawable d = new GradientDrawable();
            d.setShape(GradientDrawable.OVAL);
            d.setColor(primary ? AMBER : CARD);
            if (!primary) d.setStroke(dp(1), LINE);
            setBackground(d);
            setClickable(true);
            setOnTouchListener((v, e) -> {
                if (e.getAction() == MotionEvent.ACTION_DOWN) {
                    v.animate().scaleX(0.93f).scaleY(0.93f).setDuration(80).start();
                } else if (e.getAction() == MotionEvent.ACTION_UP
                        || e.getAction() == MotionEvent.ACTION_CANCEL) {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(120).start();
                }
                return false;
            });
        }

        void setPlaying(boolean v) {
            if (playing != v) { playing = v; invalidate(); }
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float w = getWidth(), h = getHeight();
            float cx = w / 2f, cy = h / 2f;
            float s = Math.min(w, h);
            p.setStyle(Paint.Style.FILL);
            p.setColor(primary ? BG : INK);
            if (type == PLAY && playing) {
                float bw = s * 0.11f, bh = s * 0.34f, gap = s * 0.10f;
                RectF left = new RectF(cx - gap / 2 - bw, cy - bh / 2, cx - gap / 2, cy + bh / 2);
                RectF right = new RectF(cx + gap / 2, cy - bh / 2, cx + gap / 2 + bw, cy + bh / 2);
                canvas.drawRoundRect(left, bw / 2, bw / 2, p);
                canvas.drawRoundRect(right, bw / 2, bw / 2, p);
            } else if (type == PLAY) {
                Path tri = new Path();
                float tw = s * 0.32f, th = s * 0.38f;
                tri.moveTo(cx - tw / 2 + s * 0.03f, cy - th / 2);
                tri.lineTo(cx - tw / 2 + s * 0.03f, cy + th / 2);
                tri.lineTo(cx + tw / 2 + s * 0.03f, cy);
                tri.close();
                canvas.drawPath(tri, p);
            } else {
                boolean prev = type == PREV;
                float dir = prev ? -1f : 1f;
                float bw = s * 0.07f, bh = s * 0.32f;
                float barX = cx + dir * s * 0.20f;
                RectF bar = new RectF(barX - bw / 2, cy - bh / 2, barX + bw / 2, cy + bh / 2);
                canvas.drawRoundRect(bar, bw / 2, bw / 2, p);
                Path tri = new Path();
                float tipX = cx - dir * s * 0.22f;
                float baseX = cx + dir * s * 0.10f;
                tri.moveTo(tipX, cy);
                tri.lineTo(baseX, cy - bh / 2);
                tri.lineTo(baseX, cy + bh / 2);
                tri.close();
                canvas.drawPath(tri, p);
            }
        }
    }
}
