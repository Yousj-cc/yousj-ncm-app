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
import android.view.animation.LinearInterpolator;
import android.widget.Button;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;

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

        // 唱片
        disc = new DiscView(this);
        LinearLayout.LayoutParams discLp = new LinearLayout.LayoutParams(dp(252), dp(252));
        discLp.gravity = Gravity.CENTER_HORIZONTAL;
        discLp.topMargin = dp(30);
        root.addView(disc, discLp);
        spin = ObjectAnimator.ofFloat(disc, "rotation", 0f, 360f);
        spin.setDuration(16000);
        spin.setRepeatCount(ValueAnimator.INFINITE);
        spin.setInterpolator(new LinearInterpolator());

        // 歌名 / 歌手 / 状态
        titleTv = tv("还没选歌", 22, INK, true);
        titleTv.setGravity(Gravity.CENTER);
        titleTv.setMaxLines(2);
        titleTv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams titleLp = mt(26);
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
                            if (m.cover != null) bmp = BitmapFactory.decodeByteArray(m.cover, 0, m.cover.length);
                            artist = m.artist;
                        }
                    }
                } catch (Exception ignored) {}
            } else {
                MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                try {
                    mmr.setDataSource(PlayerActivity.this, uri);
                    byte[] pic = mmr.getEmbeddedPicture();
                    if (pic != null && pic.length > 0) {
                        bmp = BitmapFactory.decodeByteArray(pic, 0, pic.length);
                    }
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
            });
        }).start();
    }

    void updateSpin() {
        if (spin == null) return;
        if (svc != null && svc.playing) {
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

    // 圆形唱片：有封面裁圆铺满，没有就夜城渐变 + 唱片纹 + ♪
    class DiscView extends View {
        Bitmap cover;
        final Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);

        DiscView(Context c) { super(c); }

        void setCover(Bitmap b) { cover = b; invalidate(); }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            float cx = getWidth() / 2f, cy = getHeight() / 2f;
            float r = Math.min(cx, cy) - dp(8);
            // 柔光
            p.setStyle(Paint.Style.FILL);
            p.setColor(Color.argb(26, 240, 180, 41));
            canvas.drawCircle(cx, cy, r + dp(6), p);
            // 盘面（裁圆）
            Path clip = new Path();
            clip.addCircle(cx, cy, r, Path.Direction.CW);
            canvas.save();
            canvas.clipPath(clip);
            if (cover != null && !cover.isRecycled()) {
                int side = Math.min(cover.getWidth(), cover.getHeight());
                int sx = (cover.getWidth() - side) / 2;
                int sy = (cover.getHeight() - side) / 2;
                Rect src = new Rect(sx, sy, sx + side, sy + side);
                RectF dst = new RectF(cx - r, cy - r, cx + r, cy + r);
                canvas.drawBitmap(cover, src, dst, p);
                // 压暗一点，唱片感
                p.setColor(Color.argb(36, 10, 9, 4));
                canvas.drawCircle(cx, cy, r, p);
            } else {
                p.setShader(new LinearGradient(cx - r, cy - r, cx + r, cy + r,
                    new int[]{Color.parseColor("#3a2f14"), Color.parseColor("#1c1a12"),
                        Color.parseColor("#0f0e08")},
                    null, Shader.TileMode.CLAMP));
                canvas.drawCircle(cx, cy, r, p);
                p.setShader(null);
                p.setColor(AMBER);
                p.setTextAlign(Paint.Align.CENTER);
                p.setTypeface(Typeface.DEFAULT_BOLD);
                p.setTextSize(r * 0.72f);
                Paint.FontMetrics fm = p.getFontMetrics();
                canvas.drawText("♪", cx, cy - (fm.ascent + fm.descent) / 2f, p);
            }
            // 唱片纹
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(1));
            for (float f = 0.86f; f > 0.34f; f -= 0.13f) {
                p.setColor(Color.argb(cover != null ? 34 : 52, 245, 239, 224));
                canvas.drawCircle(cx, cy, r * f, p);
            }
            canvas.restore();
            // 琥珀外环
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(2));
            p.setColor(AMBER);
            canvas.drawCircle(cx, cy, r - dp(1), p);
            p.setStrokeWidth(dp(1));
            p.setColor(Color.argb(90, 240, 180, 41));
            canvas.drawCircle(cx, cy, r * 0.30f, p);
            // 中心孔
            p.setStyle(Paint.Style.FILL);
            p.setColor(BG);
            canvas.drawCircle(cx, cy, r * 0.15f, p);
            p.setStyle(Paint.Style.STROKE);
            p.setStrokeWidth(dp(1.5f));
            p.setColor(AMBER);
            canvas.drawCircle(cx, cy, r * 0.15f, p);
            p.setStyle(Paint.Style.FILL);
            canvas.drawCircle(cx, cy, r * 0.045f, p);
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
