package cc.yousj.ncm;

import android.animation.ObjectAnimator;
import android.animation.ValueAnimator;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ContentValues;
import android.content.ClipboardManager;
import android.content.SharedPreferences;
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
import android.os.Environment;
import android.os.Bundle;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.text.Editable;
import android.text.InputType;
import android.text.Spannable;
import android.text.SpannableString;
import android.text.TextUtils;
import android.text.TextWatcher;
import android.text.style.ForegroundColorSpan;
import android.text.style.StyleSpan;
import android.view.ViewOutlineProvider;
import android.view.Surface;
import android.view.TextureView;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.view.animation.DecelerateInterpolator;
import android.view.animation.LinearInterpolator;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.ProgressBar;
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
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

import org.json.JSONArray;
import org.json.JSONObject;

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
    static final int REQ_PICK_EXTRACT = 2002; // 视频提取音频专用（与添加视频播放分开）

    PlaybackService svc;
    boolean bound = false;
    DiscView disc;
    ObjectAnimator spin;
    // MP4 双模式（v1.8.4）：看视频时 TextureView 占唱片位出画面，
    // 只听音乐时切回唱片界面；Surface 挂/摘在 PlaybackService，音频不断
    FrameLayout videoBox;
    TextureView videoView;
    LinearLayout videoModeRow;
    Button watchBtn, listenBtn;
    TextView titleTv, artistTv, stateTv, posTv, durTv, countTv;
    ControlView playBtn;
    Button loopBtn;
    Button xiaomiFxBtn;
    Button earphoneModelBtn;
    SeekBar seek;
    LinearLayout listBox;
    boolean seeking = false;
    LinearLayout lyricsBox;
    ScrollView lyricsScroll;
    TextView lyricsStatus;
    Button lyricsBtn;
    final List<Long> lyricTimes = new ArrayList<>();
    final List<String> lyricTexts = new ArrayList<>();
    final List<TextView> lyricViews = new ArrayList<>();
    // 歌词选段复制：长按进入，点选起止行（之间全选），切歌/切来源自动退出
    boolean lyricSelMode = false;
    int lyricSelAnchor = -1, lyricSelStart = -1, lyricSelEnd = -1;
    boolean copyWithTs = false;
    LinearLayout lyricCopyBar;
    Button copyAllBtn, copyTsBtn, copySelBtn;
    int lyricIndex = -1;
    long lyricManualUntil = 0; // 手动滑歌词后暂停自动滚动到此时刻，防被拽回去
    String lyricsUri = null;
    int lyricsGen = 0;
    boolean lyricsLoaded = false;
    long lyricsFailAt = 0;
    // 方向约定（全链路统一，勿改符号）：正数=歌词提前显示，负数=延后。
    // 高亮条件 pos+总偏移 >= 行时间，故提前0.5s在行时间前500ms亮、延后0.5s在行时间后500ms亮。
    // LRC [offset:+500] 按标准也是提前500ms，与此约定同号，可直接相加。
    long lyricOffsetMs = 0;      // 用户校准（按歌+来源存）：正数=提前
    long lyricTagOffsetMs = 0;   // LRC 自带 [offset:] 标签：正数=提前（标准同号）
    static final long LYRIC_OFFSET_MAX_MS = 15000; // 校准范围 ±15s（版本前奏差几秒也调得回来）
    TextView offsetTv;
    boolean recognizing = false;
    String recognizingKey = null; // 正在识别哪首，切走再回来恢复进度
    // 本地版 / 在线版
    boolean onlineMode = false;
    ScrollView localScroll;
    LinearLayout onlineBox, onlineResultsBox, detailBox;
    Button modeLocalBtn, modeOnlineBtn;
    EditText searchInput, localSearchInput;
    TextView searchClearBtn, onlineStatusTv;
    ProgressBar onlineProgress;
    final List<Button> catBtns = new ArrayList<>();
    String onlineQuery = "";
    String onlineFilter = "all"; // all|songs|playlists|albums|artists
    int searchGen = 0;
    boolean detailOpen = false;
    String detailKind = null; // artist|album|playlist
    int lastErrorSeqSeen = -1; // 播放错误只 toast 一次（按 svc.errorSeq）
    // 在线单曲行的状态标签/保存按钮注册表：在线列表不随 refresh 重建，靠注册表刷状态
    final java.util.Map<String, java.util.List<TextView>> songStateTvs = new java.util.HashMap<>();
    final java.util.Map<String, java.util.List<TextView>> songSaveTvs = new java.util.HashMap<>();
    Button playerSaveBtn; // 播放页「保存到本地」
    // 底部悬浮播放条 + 队列面板
    LinearLayout bottomBar, queueBox, queueListBox;
    ImageView barCover;
    TextView barTitle, barArtist, barPlayBtn;
    ProgressBar barProgress;
    String barCoverKey = null;
    // 歌词来源定版（最多4页签）：①YT Music同步歌词（仅在线歌）②LRCLIB ③网易云 ④模型识别。
    // 查不到的云端来源不显示空页签，模型页签恒显示（可主动识别）。
    // 各源独立缓存（lyrics-v3/<id>/）与独立校准（key=歌|来源id），复制/选段/点句通用。
    // 默认选中第一个查到的云端源；用户手动选过的来源按歌记住、优先恢复。
    // 旧双版的 cloud 缓存/校准迁到 cloud-lrclib（旧版以LRCLIB优先查词）。
    static class LyricSource {
        final String id, label;
        LyricSource(String id, String label) { this.id = id; this.label = label; }
        boolean isCloud() { return id.startsWith("cloud"); }
        boolean isModel() { return "model".equals(id); }
    }
    static final LyricSource[] LYRIC_SOURCES = {
        new LyricSource("cloud-ytmusic", "YT Music"),
        new LyricSource("cloud-lrclib", "LRCLIB"),
        new LyricSource("cloud-netease", "网易云"),
        new LyricSource("model", "模型识别"),
    };
    static LyricSource lyricSource(String id) {
        for (LyricSource src : LYRIC_SOURCES) if (src.id.equals(id)) return src;
        return LYRIC_SOURCES[1];
    }
    static boolean isCloudSource(String id) { return id != null && id.startsWith("cloud"); }
    static boolean isModelSource(String id) { return "model".equals(id); }
    String lyricsMode = "cloud-lrclib"; // 当前来源 id
    boolean lyricsModeRemembered = false; // 本首是否手动选过来源
    final java.util.Set<String> lyricsFoundSources = new HashSet<>(); // 本首已查到的云端源
    Button lyricsRetryBtn; // 无云端源时重查入口
    LinearLayout lyricsSeg;
    final java.util.Map<String, Button> lyricsSourceBtns = new java.util.HashMap<>();
    ProgressBar lyricsProgress;
    boolean cloudFetching = false;
    int recognizeGen = -1;
    String coverUri = null;
    String metaArtist = null;
    int coverGen = 0;
    final Handler handler = new Handler(Looper.getMainLooper());
    final Runnable ticker = new Runnable() {
        @Override public void run() {
            updateProgress();
            handler.postDelayed(this, 100); // 100ms轮询：500ms会让高亮最晚晚0.5s
        }
    };

    final ServiceConnection conn = new ServiceConnection() {
        @Override public void onServiceConnected(ComponentName n, IBinder b) {
            svc = ((PlaybackService.LocalBinder) b).get();
            bound = true;
            lastErrorSeqSeen = svc.errorSeq; // 打开页面前已有的旧错误不重复 toast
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
        localScroll = scroll;
        GradientDrawable pageBg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{Color.parseColor("#1d190d"), BG, Color.parseColor("#0e0d07")});
        scroll.setBackground(pageBg); scroll.setVerticalScrollBarEnabled(false);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(22), dp(20), dp(22), dp(110)); // 底部留白给悬浮播放条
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
        brandBox.addView(tv(AppVersion.label(this) + " · 本地 / 在线 · NCM 直接播 · MP4", 11, MUTED, false));
        head.addView(brandBox, new LinearLayout.LayoutParams(0, -2, 1f));
        Button videoBtn = pillBtn("🎬 视频", AMBER);
        videoBtn.setOnClickListener(v -> new AlertDialog.Builder(this)
            .setTitle("视频（MP4 等）")
            .setItems(new String[]{"添加视频播放（可看视频 / 只听背景音）",
                    "提取音频进播放列表"}, (d, which) ->
                FilePicker.pickFiles(this,
                    which == 0 ? REQ_PICK : REQ_PICK_EXTRACT,
                    new String[]{"video/*"}))
            .setNegativeButton("取消", null).show());
        LinearLayout.LayoutParams vbLp = new LinearLayout.LayoutParams(-2, dp(38));
        vbLp.rightMargin = dp(8);
        head.addView(videoBtn, vbLp);
        Button addBtn = pillBtn("＋ 添加文件", INK);
        addBtn.setOnClickListener(v -> pickFiles());
        head.addView(addBtn, new LinearLayout.LayoutParams(-2, dp(38)));
        root.addView(head);

        // 本地版 / 在线版分段切换（切换不丢播放状态和队列）
        LinearLayout modeSeg = new LinearLayout(this);
        modeSeg.setOrientation(LinearLayout.HORIZONTAL);
        modeSeg.setBackground(bg(CARD, 14, LINE, 1));
        modeSeg.setPadding(dp(4), dp(4), dp(4), dp(4));
        modeLocalBtn = segBtn("本地版");
        modeLocalBtn.setOnClickListener(v -> setOnlineMode(false));
        modeOnlineBtn = segBtn("在线版");
        modeOnlineBtn.setOnClickListener(v -> setOnlineMode(true));
        modeSeg.addView(modeLocalBtn, new LinearLayout.LayoutParams(0, dp(42), 1f));
        LinearLayout.LayoutParams segLp = new LinearLayout.LayoutParams(0, dp(42), 1f);
        segLp.leftMargin = dp(4);
        modeSeg.addView(modeOnlineBtn, segLp);
        root.addView(modeSeg, mt(16));

        // 唱片机：黑胶大盘 + 中心封面 + 唱臂（播放搭上、暂停移开，盘面带封面转）
        disc = new DiscView(this);
        LinearLayout.LayoutParams discLp = new LinearLayout.LayoutParams(-1, dp(308));
        discLp.topMargin = dp(14);
        root.addView(disc, discLp);
        spin = ObjectAnimator.ofFloat(disc, "discAngle", 0f, 360f);
        spin.setDuration(18000);
        spin.setRepeatCount(ValueAnimator.INFINITE);
        spin.setInterpolator(new LinearInterpolator());

        // 视频画面区：与唱片同位，看视频模式显示、只听模式隐藏
        videoBox = new FrameLayout(this);
        videoBox.setBackground(bg(Color.BLACK, 18, LINE, 1));
        videoBox.setClipToOutline(true);
        videoBox.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, android.graphics.Outline outline) {
                outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), dp(18));
            }
        });
        videoView = new TextureView(this);
        videoView.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override public void onSurfaceTextureAvailable(
                    android.graphics.SurfaceTexture st, int w, int h) {
                if (svc != null) svc.setVideoSurface(new Surface(st));
            }
            @Override public void onSurfaceTextureSizeChanged(
                    android.graphics.SurfaceTexture st, int w, int h) {}
            @Override public boolean onSurfaceTextureDestroyed(
                    android.graphics.SurfaceTexture st) {
                // 切后台/息屏画面 Surface 被回收：只摘画面，背景音继续播
                if (svc != null) svc.setVideoSurface(null);
                return true;
            }
            @Override public void onSurfaceTextureUpdated(
                    android.graphics.SurfaceTexture st) {}
        });
        videoBox.addView(videoView, new FrameLayout.LayoutParams(-1, -1));
        videoBox.setVisibility(View.GONE);
        LinearLayout.LayoutParams videoLp = new LinearLayout.LayoutParams(-1, dp(220));
        videoLp.topMargin = dp(14);
        root.addView(videoBox, videoLp);
        // 看视频 / 只听音乐切换（当前是视频文件才显示）
        videoModeRow = new LinearLayout(this);
        videoModeRow.setOrientation(LinearLayout.HORIZONTAL);
        videoModeRow.setBackground(bg(CARD, 14, LINE, 1));
        videoModeRow.setPadding(dp(4), dp(4), dp(4), dp(4));
        watchBtn = segBtn("🎬 看视频");
        watchBtn.setOnClickListener(v -> {
            if (svc != null) { svc.setVideoWatchMode(true); refresh(); }
        });
        listenBtn = segBtn("🎧 只听音乐");
        listenBtn.setOnClickListener(v -> {
            if (svc != null) { svc.setVideoWatchMode(false); refresh(); }
        });
        videoModeRow.addView(watchBtn, new LinearLayout.LayoutParams(0, dp(42), 1f));
        LinearLayout.LayoutParams listenLp = new LinearLayout.LayoutParams(0, dp(42), 1f);
        listenLp.leftMargin = dp(4);
        videoModeRow.addView(listenBtn, listenLp);
        videoModeRow.setVisibility(View.GONE);
        root.addView(videoModeRow, mt(12));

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
        stateTv.setLineSpacing(dp(2), 1f);
        stateTv.setOnClickListener(v -> {
            if (svc != null && svc.error != null && !svc.playing)
                showErrorDialog("播放报错全文", svc.error);
        });
        root.addView(stateTv, mt(8));

        // 进度条
        seek = new PlayerSeekBar(this);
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
        prevBtn.setOnClickListener(v -> onPrevNext(false));
        playBtn = new ControlView(this, ControlView.PLAY, true);
        playBtn.setContentDescription("播放或暂停");
        playBtn.setOnClickListener(v -> onTogglePlay());
        ControlView nextBtn = new ControlView(this, ControlView.NEXT, false);
        nextBtn.setContentDescription("下一首");
        nextBtn.setOnClickListener(v -> onPrevNext(true));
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
        loopBtn.setOnClickListener(v -> {
            if (svc == null) { toast("播放器还没准备好，稍等一下"); return; }
            svc.cycleLoop(); refresh();
        });
        LinearLayout.LayoutParams loopLp = new LinearLayout.LayoutParams(-2, dp(40));
        loopRow.addView(loopBtn, loopLp);
        playerSaveBtn = pillBtn("⬇ 保存到本地", AMBER);
        playerSaveBtn.setVisibility(View.GONE);
        playerSaveBtn.setOnClickListener(v -> onPlayerSaveClicked());
        LinearLayout.LayoutParams psLp = new LinearLayout.LayoutParams(-2, dp(40));
        psLp.leftMargin = dp(10);
        loopRow.addView(playerSaveBtn, psLp);
        root.addView(loopRow, mt(16));

        // 小米耳机专用开关：开启音效拉满 + 3D 环绕（v1.7.1）
        LinearLayout fxRow = new LinearLayout(this);
        fxRow.setGravity(Gravity.CENTER);
        xiaomiFxBtn = pillBtn("🎧 小米耳机：关", MUTED);
        xiaomiFxBtn.setOnClickListener(v -> {
            if (svc == null) { toast("播放器还没准备好，稍等一下"); return; }
            toast(svc.setXiaomiFx(!svc.isXiaomiFx()));
            refresh();
        });
        fxRow.addView(xiaomiFxBtn, new LinearLayout.LayoutParams(-2, dp(40)));
        earphoneModelBtn = pillBtn("型号：REDMI Buds 8 Pro ▾", MUTED);
        earphoneModelBtn.setOnClickListener(v -> {
            if (svc == null) { toast("播放器还没准备好，稍等一下"); return; }
            new AlertDialog.Builder(this)
                .setTitle("选择耳机型号（专属适配）")
                .setSingleChoiceItems(PlaybackService.EARPHONE_MODELS,
                    svc.earphoneModel, (d, which) -> {
                    toast(svc.setEarphoneModel(which));
                    d.dismiss(); refresh();
                }).setNegativeButton("取消", null).show();
        });
        LinearLayout.LayoutParams emLp = new LinearLayout.LayoutParams(-2, dp(40));
        emLp.leftMargin = dp(8);
        fxRow.addView(earphoneModelBtn, emLp);
        root.addView(fxRow, mt(10));


        // 歌词双版：云端歌词（LRCLIB/网易云）/ 模型识别（大阪 Whisper），独立缓存与校准
        LinearLayout lyricsHead = new LinearLayout(this);
        lyricsHead.setOrientation(LinearLayout.HORIZONTAL);
        lyricsHead.setGravity(Gravity.CENTER_VERTICAL);
        lyricsHead.addView(tv("歌词", 16, INK, true),
            new LinearLayout.LayoutParams(0, -2, 1f));
        lyricsBtn = pillBtn("查找歌词", AMBER);
        lyricsBtn.setOnClickListener(v -> onLyricsAction());
        lyricsHead.addView(lyricsBtn, new LinearLayout.LayoutParams(-2, dp(36)));
        root.addView(lyricsHead, mt(26));
        lyricsSeg = new LinearLayout(this);
        lyricsSeg.setOrientation(LinearLayout.HORIZONTAL);
        lyricsSeg.setBackground(bg(CARD, 12, LINE, 1));
        lyricsSeg.setPadding(dp(3), dp(3), dp(3), dp(3));
        rebuildLyricsSeg(); // 页签按 LYRIC_SOURCES 动态生成，加来源不用改这里
        root.addView(lyricsSeg, mt(10));
        lyricsStatus = tv("", 12, MUTED, false);
        root.addView(lyricsStatus, mt(6));
        lyricsProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        lyricsProgress.setIndeterminate(true);
        lyricsProgress.setIndeterminateTintList(
            android.content.res.ColorStateList.valueOf(AMBER));
        lyricsProgress.setVisibility(View.GONE);
        root.addView(lyricsProgress, mt(6));
        // 歌词时间校准：点按步进0.1s，长按连调且加速（版本差几秒也调得回来），
        // 范围±15s，按歌+来源记住。正数=提前、负数=延后（见字段处约定）。
        LinearLayout offsetRow = new LinearLayout(this);
        offsetRow.setOrientation(LinearLayout.HORIZONTAL);
        offsetRow.setGravity(Gravity.CENTER_VERTICAL);
        offsetRow.addView(tv("歌词校准", 12, MUTED, false));
        Button earlyBtn = pillBtn("提前 0.1s", INK);
        earlyBtn.setPadding(dp(10), 0, dp(10), 0);
        bindOffsetRepeat(earlyBtn, 100);
        LinearLayout.LayoutParams obLp = new LinearLayout.LayoutParams(-2, dp(34));
        obLp.leftMargin = dp(8);
        offsetRow.addView(earlyBtn, obLp);
        Button lateBtn = pillBtn("延后 0.1s", INK);
        lateBtn.setPadding(dp(10), 0, dp(10), 0);
        bindOffsetRepeat(lateBtn, -100);
        LinearLayout.LayoutParams obLp2 = new LinearLayout.LayoutParams(-2, dp(34));
        obLp2.leftMargin = dp(6);
        offsetRow.addView(lateBtn, obLp2);
        Button zeroBtn = pillBtn("归零", MUTED);
        zeroBtn.setPadding(dp(10), 0, dp(10), 0);
        zeroBtn.setOnClickListener(v -> adjustLyricOffset(-lyricOffsetMs));
        LinearLayout.LayoutParams obLp3 = new LinearLayout.LayoutParams(-2, dp(34));
        obLp3.leftMargin = dp(6);
        offsetRow.addView(zeroBtn, obLp3);
        offsetTv = tv("", 12, AMBER, false);
        offsetTv.setSingleLine(true); offsetTv.setMaxLines(1);
        offsetTv.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams otLp = new LinearLayout.LayoutParams(0, -2, 1f);
        otLp.leftMargin = dp(8);
        offsetRow.addView(offsetTv, otLp);
        root.addView(offsetRow, mt(8));
        updateOffsetLabel();
        // 复制歌词：全部复制 + 带时间戳开关（默认纯文本）；长按行选段复制
        LinearLayout copyRow = new LinearLayout(this);
        copyRow.setOrientation(LinearLayout.HORIZONTAL);
        copyRow.setGravity(Gravity.CENTER_VERTICAL);
        copyAllBtn = pillBtn("复制全部", INK);
        copyAllBtn.setPadding(dp(12), 0, dp(12), 0);
        copyAllBtn.setOnClickListener(v -> copyLyrics(0, lyricTexts.size() - 1, true));
        copyRow.addView(copyAllBtn, new LinearLayout.LayoutParams(-2, dp(34)));
        copyTsBtn = pillBtn("带时间戳：关", MUTED);
        copyTsBtn.setPadding(dp(12), 0, dp(12), 0);
        copyTsBtn.setOnClickListener(v -> {
            copyWithTs = !copyWithTs;
            copyTsBtn.setText(copyWithTs ? "带时间戳：开" : "带时间戳：关");
            copyTsBtn.setTextColor(copyWithTs ? AMBER : MUTED);
        });
        LinearLayout.LayoutParams ctLp = new LinearLayout.LayoutParams(-2, dp(34));
        ctLp.leftMargin = dp(8);
        copyRow.addView(copyTsBtn, ctLp);
        TextView copyHint = tv("点句跳转 · 长按选段", 11.5f, MUTED, false);
        copyHint.setSingleLine(true); copyHint.setMaxLines(1);
        copyHint.setEllipsize(TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams chLp = new LinearLayout.LayoutParams(0, -2, 1f);
        chLp.leftMargin = dp(10);
        copyRow.addView(copyHint, chLp);
        lyricsRetryBtn = pillBtn("重查云端", AMBER);
        lyricsRetryBtn.setPadding(dp(12), 0, dp(12), 0);
        lyricsRetryBtn.setVisibility(View.GONE);
        lyricsRetryBtn.setOnClickListener(v -> {
            PlaybackService.Track t = svc != null ? svc.current() : null;
            if (t != null && lyricsUri != null) probeCloudSources(t, lyricsUri, true, true);
        });
        copyRow.addView(lyricsRetryBtn, new LinearLayout.LayoutParams(-2, dp(34)));
        root.addView(copyRow, mt(8));
        // 选段操作条（长按进入选择模式才显示）
        lyricCopyBar = new LinearLayout(this);
        lyricCopyBar.setOrientation(LinearLayout.HORIZONTAL);
        lyricCopyBar.setGravity(Gravity.CENTER_VERTICAL);
        lyricCopyBar.setBackground(bg(CARD2, 12, AMBER_DIM, 1));
        lyricCopyBar.setPadding(dp(10), dp(6), dp(10), dp(6));
        lyricCopyBar.setVisibility(View.GONE);
        copySelBtn = pillBtn("复制所选（0行）", AMBER);
        copySelBtn.setOnClickListener(v -> {
            if (lyricSelStart >= 0) copyLyrics(lyricSelStart, lyricSelEnd, false);
            exitLyricSelection();
        });
        lyricCopyBar.addView(copySelBtn, new LinearLayout.LayoutParams(-2, dp(36)));
        Button cancelSelBtn = pillBtn("取消", INK);
        cancelSelBtn.setOnClickListener(v -> exitLyricSelection());
        LinearLayout.LayoutParams csLp = new LinearLayout.LayoutParams(-2, dp(36));
        csLp.leftMargin = dp(8);
        lyricCopyBar.addView(cancelSelBtn, csLp);
        TextView selHint = tv("点另一行选连续多行", 11.5f, MUTED, false);
        LinearLayout.LayoutParams shLp = new LinearLayout.LayoutParams(-2, -2);
        shLp.leftMargin = dp(10);
        lyricCopyBar.addView(selHint, shLp);
        root.addView(lyricCopyBar, mt(8));
        lyricsScroll = new ScrollView(this) {
            float lastTouchY = 0;
            boolean touchMoved = false;
            @Override public boolean dispatchTouchEvent(MotionEvent e) {
                ViewGroup parent = (ViewGroup) getParent();
                switch (e.getActionMasked()) {
                    case MotionEvent.ACTION_DOWN:
                        lastTouchY = e.getY();
                        touchMoved = false;
                        // 手指按住歌词就暂停自动滚动（LRCLIB 时间戳密时
                        // 高亮频繁 smoothScroll 会把手动滑动一直拽回去）
                        lyricManualUntil = System.currentTimeMillis() + 8000;
                        if (parent != null)
                            parent.requestDisallowInterceptTouchEvent(true);
                        break;
                    case MotionEvent.ACTION_MOVE: {
                        float dy = e.getY() - lastTouchY;
                        lastTouchY = e.getY();
                        if (Math.abs(dy) > 2) touchMoved = true;
                        // 手指下拖看上面的词 / 上拖看下面的词；到边了才放行整页滚
                        boolean canInner = dy > 0 ? canScrollVertically(-1)
                            : dy < 0 ? canScrollVertically(1) : true;
                        if (parent != null)
                            parent.requestDisallowInterceptTouchEvent(canInner);
                        if (touchMoved)
                            lyricManualUntil = System.currentTimeMillis() + 8000;
                        break;
                    }
                    case MotionEvent.ACTION_UP:
                    case MotionEvent.ACTION_CANCEL:
                        if (parent != null)
                            parent.requestDisallowInterceptTouchEvent(false);
                        if (touchMoved)
                            lyricManualUntil = System.currentTimeMillis() + 8000;
                        break;
                }
                return super.dispatchTouchEvent(e);
            }
        };
        lyricsScroll.setVerticalScrollBarEnabled(false);
        lyricsScroll.setBackground(bg(CARD, 18, LINE, 1));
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
        // 本地搜索：按歌名/歌手/专辑过滤播放列表（不删歌，清空恢复全表）
        localSearchInput = searchField("搜索本地歌曲 / 歌手");
        localSearchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void afterTextChanged(Editable e) { refresh(); }
        });
        root.addView(localSearchInput, mt(12));

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        listBox.setBackground(bg(CARD, 18, LINE, 1));
        listBox.setPadding(0, dp(6), 0, dp(6));
        root.addView(listBox, mt(12));

        TextView foot = tv("后台播放时通知栏可暂停 / 切歌 · Yousj 播放器 " + AppVersion.label(this), 12, MUTED, false);
        foot.setGravity(Gravity.CENTER);
        root.addView(foot, mt(26));

        FrameLayout frame = new FrameLayout(this);
        frame.setBackground(pageBg);
        frame.addView(scroll, new FrameLayout.LayoutParams(-1, -1));
        buildOnlineUi(frame);
        buildQueueUi(frame);
        buildBottomBar(frame);
        setContentView(frame);
        styleModeSeg();
        styleLyricsSeg();
        Intent svcIntent = new Intent(this, PlaybackService.class);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(svcIntent);
        else startService(svcIntent);
        bindService(svcIntent, conn, BIND_AUTO_CREATE);
        loadSavedSongs();
        handleOnlineQuery(getIntent());
    }

    /** 三维声等播不了时从转换页跳过来：直接切在线版搜这首。 */
    void handleOnlineQuery(Intent it) {
        if (it == null) return;
        String q = it.getStringExtra("online_query");
        if (q == null || q.trim().isEmpty()) return;
        it.removeExtra("online_query");
        setOnlineMode(true);
        if (searchInput != null) {
            searchInput.setText(q.trim());
            searchInput.setSelection(searchInput.getText().length());
        }
        doSearch();
    }

    Button pillBtn(String s, int color) {
        Button b = new Button(this);
        b.setText(s); b.setTextSize(13); b.setTextColor(color);
        b.setTypeface(Typeface.DEFAULT_BOLD); b.setAllCaps(false);
        b.setSingleLine(true); b.setMaxLines(1);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setMinWidth(0); b.setMinimumWidth(0);
        b.setMinHeight(0); b.setMinimumHeight(0);
        b.setPadding(dp(16), 0, dp(16), 0);
        b.setStateListAnimator(null);
        b.setBackground(bg(CARD, 999, LINE, 1));
        return b;
    }

    Button segBtn(String s) {
        Button b = new Button(this);
        b.setText(s); b.setTextSize(14); b.setAllCaps(false);
        b.setSingleLine(true); b.setMaxLines(1);
        b.setEllipsize(TextUtils.TruncateAt.END);
        b.setMinWidth(0); b.setMinimumWidth(0);
        b.setMinHeight(0); b.setMinimumHeight(0);
        b.setPadding(0, 0, 0, 0);
        b.setStateListAnimator(null);
        return b;
    }

    void styleSegBtn(Button b, boolean sel) {
        if (b == null) return;
        b.setBackground(bg(sel ? AMBER : Color.TRANSPARENT, 11, 0, 0));
        b.setTextColor(sel ? BG : MUTED);
        b.setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
    }

    EditText searchField(String hint) {
        EditText et = new EditText(this);
        et.setHint(hint);
        et.setHintTextColor(MUTED);
        et.setTextColor(INK);
        et.setTextSize(15);
        et.setSingleLine(true);
        et.setInputType(InputType.TYPE_CLASS_TEXT);
        et.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        et.setBackground(bg(CARD2, 999, LINE, 1));
        et.setPadding(dp(18), dp(10), dp(18), dp(10));
        return et;
    }

    void styleSeek(SeekBar sb) {
        // 绘制全部自绘（见 PlayerSeekBar），系统 progressDrawable/thumb 设透明，
        // 避免 LayerDrawable 层高/重力与 thumbOffset 对不齐导致圆点偏出轨道、旁边露小点。
        // 左右 padding 恰好等于 thumb 半径：AbsSeekBar 的触摸映射与自绘轨道
        // [paddingLeft, width-paddingRight] 完全一致，拖动跟手、两端不出界不裁切。
        sb.setProgressDrawable(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        sb.setThumb(new android.graphics.drawable.ColorDrawable(Color.TRANSPARENT));
        sb.setThumbOffset(0);
        sb.setSplitTrack(false);
        sb.setPadding(dp(11), 0, dp(11), 0); // >= 按下时 thumb 半径 10dp
    }

    // 自绘进度条：轨道/已播放填充/thumb 一次画完，thumb 圆心恒在轨道上
    class PlayerSeekBar extends SeekBar {
        final Paint trackPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        PlayerSeekBar(Context c) { super(c); }
        @Override protected synchronized void onDraw(Canvas canvas) {
            int max = getMax();
            float fraction = max > 0 ? (float) getProgress() / max : 0f;
            if (fraction < 0f) fraction = 0f;
            if (fraction > 1f) fraction = 1f;
            float left = getPaddingLeft();
            float right = getWidth() - getPaddingRight();
            if (right < left) right = left;
            float cy = getHeight() / 2f;
            float thumbCx = left + fraction * (right - left);
            float trackH = dp(4);
            // 未播放段：暗色轨道（整条先画）
            trackPaint.setStyle(Paint.Style.FILL);
            trackPaint.setColor(LINE);
            canvas.drawRoundRect(new RectF(left, cy - trackH / 2f, right, cy + trackH / 2f),
                trackH / 2f, trackH / 2f, trackPaint);
            // 已播放段：金黄色填充到 thumb 圆心
            if (thumbCx > left) {
                trackPaint.setColor(AMBER);
                canvas.drawRoundRect(new RectF(left, cy - trackH / 2f, thumbCx, cy + trackH / 2f),
                    trackH / 2f, trackH / 2f, trackPaint);
            }
            // thumb：金黄圆点 + 深色描边，圆心=轨道上进度点，半径=左右 padding，永不出界
            float r = isPressed() ? dp(10) : dp(8);
            trackPaint.setColor(AMBER);
            canvas.drawCircle(thumbCx, cy, r, trackPaint);
            trackPaint.setStyle(Paint.Style.STROKE);
            trackPaint.setStrokeWidth(dp(2));
            trackPaint.setColor(BG);
            canvas.drawCircle(thumbCx, cy, r - dp(1), trackPaint);
            trackPaint.setStyle(Paint.Style.FILL);
        }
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
        if (VideoAudio.isVideoName(title)) {
            PlaybackService.Track vt = new PlaybackService.Track(u, title);
            vt.isVideo = true;
            List<PlaybackService.Track> one = new ArrayList<>();
            one.add(vt);
            svc.addTracks(one, true);
            toast("已添加视频，可切换看视频 / 只听音乐");
            return;
        }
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
        handleOnlineQuery(it);
    }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if ((req != REQ_PICK && req != REQ_PICK_EXTRACT)
                || res != RESULT_OK || data == null || svc == null) return;
        List<PlaybackService.Track> tracks = new ArrayList<>();
        List<Uri> videos = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                Uri u = data.getClipData().getItemAt(i).getUri();
                grant(u);
                if (req == REQ_PICK_EXTRACT && VideoAudio.isVideoName(queryName(u)))
                    videos.add(u);
                else {
                    PlaybackService.Track tr =
                        new PlaybackService.Track(u, queryName(u));
                    tr.isVideo = VideoAudio.isVideoName(queryName(u));
                    tracks.add(tr);
                }
            }
        } else if (data.getData() != null) {
            Uri u = data.getData();
            grant(u);
            if (req == REQ_PICK_EXTRACT && VideoAudio.isVideoName(queryName(u)))
                videos.add(u);
            else {
                PlaybackService.Track tr = new PlaybackService.Track(u, queryName(u));
                tr.isVideo = VideoAudio.isVideoName(queryName(u));
                tracks.add(tr);
            }
        }
        boolean hasVideo = false;
        for (PlaybackService.Track tr : tracks) if (tr.isVideo) hasVideo = true;
        // 导入了视频就直接播它（默认看视频模式，可切只听）；纯音频保持旧行为
        if (!tracks.isEmpty())
            svc.addTracks(tracks, hasVideo || svc.current() == null);
        if (hasVideo) toast("已添加视频，可切换看视频 / 只听音乐");
        for (Uri v : videos) extractVideoToPlaylist(v);
        refresh();
    }

    // 视频提取音频进播放列表：提取完嵌封面标签、直接播放，可保存到本地
    void extractVideoToPlaylist(Uri videoUri) {
        String name = queryName(videoUri);
        String title = name.replaceFirst("(?i)\\.[^.]+$", "");
        toast("正在从视频提取音频：" + title);
        new Thread(() -> {
            try {
                File dir = new File(getCacheDir(), "video-audio");
                VideoAudio.Result r = VideoAudio.extract(this, videoUri, dir,
                    (pct, msg) -> { if (pct % 25 == 0)
                        runOnUiThread(() -> toast(msg + " · " + title)); });
                File out = new File(dir, title.replaceAll("[\\\\/:*?\"<>|]", "_")
                    + "." + r.ext);
                try (java.io.InputStream in = new java.io.FileInputStream(r.file);
                     java.io.OutputStream os = new java.io.FileOutputStream(out)) {
                    byte[] buf = new byte[262144]; int n;
                    while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                }
                r.file.delete();
                AudioTags.embedInPlace(out, r.ext, title, null, null, r.cover);
                PlaybackService.Track t = new PlaybackService.Track(
                    Uri.fromFile(out), out.getName());
                t.extractedFromVideo = true;
                runOnUiThread(() -> {
                    if (svc == null) return;
                    List<PlaybackService.Track> one = new ArrayList<>();
                    one.add(t);
                    svc.addTracks(one, true);
                    toast("提取完成，正在播放：" + title
                        + (r.lossless ? "（音轨无损直出）" : "（转码提取）"));
                    refresh();
                });
            } catch (Exception e) {
                runOnUiThread(() -> toast("视频提取失败：" + e.getMessage()));
            }
        }).start();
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
            c.setRequestProperty("User-Agent", AppVersion.userAgent(this));
            if (c.getResponseCode() != 200) return null;
            return decodeCover(readAll(c.getInputStream()));
        } catch (Exception e) { return null; }
        finally { if (c != null) c.disconnect(); }
    }

    /** MMR 读不到内嵌图时自写解析兜底（FLAC PICTURE / MP3 APIC / M4A covr / OGG）。 */
    AudioTags.Meta readTagsFallback(android.net.Uri uri) {
        try {
            java.io.File f;
            boolean tmp = false;
            if ("file".equals(uri.getScheme())) {
                f = new java.io.File(uri.getPath());
            } else {
                f = new java.io.File(getCacheDir(), "tagprobe_" + System.nanoTime());
                tmp = true;
                try (java.io.InputStream in = getContentResolver().openInputStream(uri);
                     java.io.OutputStream out = new java.io.FileOutputStream(f)) {
                    if (in == null) return null;
                    byte[] buf = new byte[262144]; int n; long total = 0;
                    while ((n = in.read(buf)) > 0) {
                        out.write(buf, 0, n); total += n;
                        if (total > 32L * 1024 * 1024) break;
                    }
                }
            }
            AudioTags.Meta m = AudioTags.readMeta(f);
            if (tmp) f.delete();
            return m;
        } catch (Exception e) { return null; }
    }

    void ensureCover(PlaybackService.Track t) {
        if (t == null) {
            coverUri = null; metaArtist = null; coverGen++;
            disc.setCover(null);
            return;
        }
        String key = trackKey(t);
        if (key.equals(coverUri)) return;
        coverUri = key; metaArtist = null;
        disc.setCover(null);
        final int gen = ++coverGen;
        if (t.isOnline() || (t.coverUrl != null && !t.coverUrl.isEmpty())) {
            // 在线封面走 ImageCache（内存+磁盘缓存），大图给唱片
            ImageCache.loadAsync(this, t.coverUrl, 1200, bmp -> {
                if (gen != coverGen) return;
                if (svc == null || svc.current() == null
                        || !key.equals(trackKey(svc.current()))) return;
                disc.setCover(bmp);
                updateTitleTexts();
                if (!lyricsLoaded && !recognizing && svc.current() != null)
                    ensureLyrics(svc.current());
            });
            return;
        }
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
                    if (bmp == null || artist == null) {
                        AudioTags.Meta am = readTagsFallback(uri);
                        if (am != null) {
                            if (bmp == null && am.cover != null) bmp = decodeCover(am.cover);
                            if (artist == null) artist = am.artist;
                        }
                    }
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
                        || !key.equals(trackKey(svc.current()))) return;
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

    static String fmtOffsetSec(long ms) {
        double sec = Math.abs(ms) / 1000.0;
        return String.format(Locale.ROOT, Math.abs(ms) % 100 == 0 ? "%.1fs" : "%.2fs", sec);
    }
    static String offsetWord(long ms) { // 正=提前、负=延后，全链路同义
        return ms == 0 ? "已对齐" : (ms > 0 ? "提前" : "延后") + fmtOffsetSec(ms);
    }
    long lyricTotalOffsetMs() { return lyricOffsetMs + lyricTagOffsetMs; }

    void updateOffsetLabel() {
        if (offsetTv == null) return;
        String txt = "当前：" + offsetWord(lyricOffsetMs);
        if (lyricTagOffsetMs != 0) // 歌词自带校准单独标，不和用户校准混成一个数
            txt += " · 自带" + offsetWord(lyricTagOffsetMs);
        offsetTv.setText(txt);
    }

    // 校准按钮：点按±0.1s；长按连调，步长/速度递增（0.1s→0.2s→0.5s）
    void bindOffsetRepeat(Button btn, final long stepMs) {
        btn.setOnClickListener(v -> adjustLyricOffset(stepMs)); // 无障碍/键盘点击
        final Runnable[] repeat = new Runnable[1];
        final int[] count = {0};
        final boolean[] repeated = {false};
        repeat[0] = () -> {
            count[0]++;
            long step = stepMs * (count[0] > 24 ? 5 : count[0] > 10 ? 2 : 1);
            adjustLyricOffset(step);
            repeated[0] = true;
            handler.postDelayed(repeat[0], count[0] > 24 ? 45 : count[0] > 10 ? 70 : 110);
        };
        btn.setOnTouchListener((v, e) -> {
            if (e.getAction() == MotionEvent.ACTION_DOWN) {
                count[0] = 0; repeated[0] = false;
                v.setPressed(true);
                handler.postDelayed(repeat[0], 380);
                return true;
            }
            if (e.getAction() == MotionEvent.ACTION_UP
                    || e.getAction() == MotionEvent.ACTION_CANCEL) {
                handler.removeCallbacks(repeat[0]);
                v.setPressed(false);
                if (e.getAction() == MotionEvent.ACTION_UP && !repeated[0])
                    adjustLyricOffset(stepMs); // 点按只走一步
                return true;
            }
            return true;
        });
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
            c.setRequestProperty("User-Agent", AppVersion.userAgent(this));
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

    // 返回 {lrc, 时长差秒}；时长差 -1=未知（纯文本/拿不到本曲时长）。
    // 时长差是版本对不对的关键证据：差几秒多半前奏/版本不同，时间戳会整体偏。
    String[] fetchLrclib(String song, String artist, int durSec) {
        // 多路查：歌名+歌手 → 只歌名 → q 全文；跨路一起挑，不再第一路有结果就收
        // （第一路可能只有差几秒的别的版本，后面路里有对版的）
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
        String bestPlain = null, best = null;
        long bestScore = Long.MAX_VALUE, bestDiff = -1;
        for (String[] qq : queries) {
            if (qq == null) continue;
            // 已找到时长差≤2s 的对版就不用再查后面几路
            if (best != null && bestDiff >= 0 && bestDiff <= 2) break;
            try {
                String body = httpGet("https://lrclib.net/api/search?" + qq[0]);
                if (body == null) continue;
                org.json.JSONArray arr = new org.json.JSONArray(body);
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
                    // 时长越接近越准（防版本差导致整体偏移）；同等时长下优先行数全、
                    // 带 oh/ow/ooh 等伴唱语气词的完整版本。
                    // 本曲时长未知时不拿序号冒充时长差（旧bug：未prepared时duration=0，
                    // 时长完全没参与挑选，差几秒的版本也能被选中）
                    long candDur = Math.round(o.optDouble("duration", 0));
                    long durDiff = (durSec > 0 && candDur > 0)
                        ? Math.abs(candDur - durSec) : -1;
                    long score = durDiff >= 0 ? durDiff * 20 : 200;
                    if (!wantArtist.isEmpty() && !art.contains(wantArtist)
                            && !wantArtist.contains(art)) score += 100000;
                    if (!track.equals(wantSong)) score += 10000;
                    score -= Math.min(lyricLineCount(synced), 90);
                    score -= interjectionCount(synced) * 3;
                    if (score < bestScore) {
                        bestScore = score; best = synced; bestDiff = durDiff;
                    }
                }
            } catch (Exception ignored) {}
        }
        if (best != null) return new String[]{best, String.valueOf(bestDiff)};
        return bestPlain != null ? new String[]{bestPlain, "-1"} : null;
    }

    // ---------- 歌词来源：独立缓存、独立校准、记住每首上次选的来源 ----------
    static String trackKey(PlaybackService.Track t) {
        if (t == null) return null;
        return t.isOnline() ? "yt:" + t.videoId : t.uri.toString();
    }

    File lyricsCacheFile(String key, String mode) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-1")
                .digest(key.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format(Locale.ROOT, "%02x", b));
            File dir = new File(new File(getFilesDir(), "lyrics-v3"), mode);
            dir.mkdirs();
            return new File(dir, sb + ".lrc");
        } catch (Exception e) { return null; }
    }

    // 旧版单缓存（lyrics-v2，按 uri 命名）：自动查到的多为云端词，迁作云端版兜底，不丢已缓存
    File legacyLyricsFile(String uri) {
        try {
            byte[] h = MessageDigest.getInstance("SHA-1")
                .digest(uri.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder();
            for (byte b : h) sb.append(String.format(Locale.ROOT, "%02x", b));
            return new File(new File(getFilesDir(), "lyrics-v2"), sb + ".lrc");
        } catch (Exception e) { return null; }
    }

    String readLyricsCache(String key, String mode, PlaybackService.Track t) {
        File cache = lyricsCacheFile(key, mode);
        if (cache != null && cache.isFile() && cache.length() > 0) {
            try { return new String(readAll(new FileInputStream(cache)), StandardCharsets.UTF_8); }
            catch (Exception ignored) {}
        }
        // 旧双版云端缓存（lyrics-v3/cloud/ 与更早的 lyrics-v2/）迁到 LRCLIB 源：
        // 旧版以 LRCLIB 优先、网易云兜底，绝大多数缓存来自 LRCLIB；
        // 个别其实是网易云的，点「重新查找」会按 LRCLIB 真查一遍覆盖。
        if ("cloud-lrclib".equals(mode) && t != null) {
            File[] legacies = {lyricsCacheFile(key, "cloud"),
                t.isOnline() ? null : legacyLyricsFile(t.uri.toString())};
            for (File legacy : legacies) {
                if (legacy != null && legacy.isFile() && legacy.length() > 0) {
                    try {
                        String lrc = new String(readAll(new FileInputStream(legacy)),
                            StandardCharsets.UTF_8);
                        saveLyricsCache(cache, lrc);
                        return lrc;
                    } catch (Exception ignored) {}
                }
            }
        }
        return null;
    }

    // 来源是否适用于本首：YT Music 歌词在线歌按 videoId 直查，
    // 本地/转换文件按歌名+歌手搜 YT Music 匹配（服务端 /song-lyrics?q=）
    boolean sourceApplicable(LyricSource src, PlaybackService.Track t) {
        return t != null;
    }

    // 页签可见性：模型恒显示（可主动识别）；云端源查到/有缓存才显示，不显示空页签；
    // YT Music 源本地歌不适用、永不显示
    boolean sourceTabVisible(LyricSource src) {
        PlaybackService.Track t = svc != null ? svc.current() : null;
        if (!sourceApplicable(src, t)) return false;
        if (src.isModel()) return true;
        if (lyricsUri == null) return false;
        if (lyricsFoundSources.contains(src.id)) return true;
        File f = lyricsCacheFile(lyricsUri, src.id);
        if (f != null && f.isFile() && f.length() > 0) return true;
        // LRCLIB 源还要认旧双版缓存（迁移前页签就该在）
        if ("cloud-lrclib".equals(src.id)) {
            File legacy = lyricsCacheFile(lyricsUri, "cloud");
            return legacy != null && legacy.isFile() && legacy.length() > 0;
        }
        return false;
    }

    void rebuildLyricsSeg() {
        if (lyricsSeg == null) return;
        lyricsSeg.removeAllViews();
        lyricsSourceBtns.clear();
        boolean first = true;
        for (LyricSource src : LYRIC_SOURCES) {
            if (!sourceTabVisible(src)) continue;
            Button b = segBtn(src.label);
            b.setTextSize(13);
            final String id = src.id;
            b.setOnClickListener(v -> switchLyricsMode(id));
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(36), 1f);
            if (!first) lp.leftMargin = dp(3);
            first = false;
            lyricsSeg.addView(b, lp);
            lyricsSourceBtns.put(id, b);
        }
        if (lyricsRetryBtn != null) {
            boolean anyCloud = false;
            for (String id : lyricsSourceBtns.keySet())
                if (isCloudSource(id)) anyCloud = true;
            lyricsRetryBtn.setVisibility(
                !anyCloud && lyricsUri != null && !cloudFetching
                    ? View.VISIBLE : View.GONE);
        }
        styleLyricsSeg();
    }

    void styleLyricsSeg() {
        for (java.util.Map.Entry<String, Button> e : lyricsSourceBtns.entrySet())
            styleSegBtn(e.getValue(), e.getKey().equals(lyricsMode));
        if (lyricsBtn != null) {
            boolean busy = isModelSource(lyricsMode) ? recognizing : cloudFetching;
            lyricsBtn.setEnabled(!busy);
            lyricsBtn.setText(busy
                ? (isModelSource(lyricsMode) ? "识别中…" : "查找中…")
                : isModelSource(lyricsMode)
                    ? (lyricsLoaded ? "重新识别" : "开始模型识别")
                    : (lyricsLoaded ? "重新查找" : "查找云端歌词"));
        }
    }

    void loadLyricOffsetForMode() {
        if (lyricsUri == null) { lyricOffsetMs = 0; updateOffsetLabel(); return; }
        SharedPreferences sp = getSharedPreferences("lyrics_offset", MODE_PRIVATE);
        String k = lyricsUri + "|" + lyricsMode;
        if (sp.contains(k)) lyricOffsetMs = sp.getLong(k, 0);
        else if ("cloud-lrclib".equals(lyricsMode))
            // 旧双版校准（uri|cloud / 更早的 uri）归 LRCLIB 源，原样保留值与方向，
            // 用户已调的提前0.5s不丢，点延后即可拉回
            lyricOffsetMs = sp.contains(lyricsUri + "|cloud")
                ? sp.getLong(lyricsUri + "|cloud", 0) : sp.getLong(lyricsUri, 0);
        else lyricOffsetMs = 0;
        lyricOffsetMs = Math.max(-LYRIC_OFFSET_MAX_MS,
            Math.min(LYRIC_OFFSET_MAX_MS, lyricOffsetMs));
        lyricTagOffsetMs = 0;
        updateOffsetLabel();
    }

    void switchLyricsMode(String mode) {
        if (mode.equals(lyricsMode) && lyricsUri != null) return;
        exitLyricSelection(); // 切来源退出选段
        lyricsMode = mode;
        lyricsModeRemembered = true;
        if (lyricsUri != null) {
            getSharedPreferences("lyrics_mode", MODE_PRIVATE).edit()
                .putString(lyricsUri, mode).apply();
        }
        // 不作废在途请求：云端/模型各自完成各自进本版缓存，展示时按当前版本过滤
        loadLyricsForMode(false);
    }

    void onLyricsAction() {
        if (svc == null || svc.current() == null) return;
        if (isModelSource(lyricsMode)) recognizeLyrics();
        else loadLyricsForMode(true);
    }

    void ensureLyrics(PlaybackService.Track t) {
        if (t == null) {
            if (lyricsUri != null) {
                lyricsUri = null; lyricsGen++;
                lyricsLoaded = false;
                lyricsFoundSources.clear();
                showLyrics(null, "选一首歌，这里显示歌词");
                styleLyricsSeg();
            }
            return;
        }
        String key = trackKey(t);
        if (key.equals(lyricsUri)) {
            // 云端版上次没查到：隔 20 秒自动重试；已缓存/识别中/模型版未识别都不重复请求
            if (isCloudSource(lyricsMode) && !lyricsLoaded && !cloudFetching
                    && System.currentTimeMillis() - lyricsFailAt >= 20000
                    && lyricsFailAt > 0) {
                loadLyricsForMode(false);
            }
            return;
        }
        exitLyricSelection(); // 切歌退出选段
        lyricsUri = key;
        lyricsGen++;
        // 识别任务在大阪跑，切歌不作废它（结果进缓存）；回来时按 recognizingKey 恢复显示
        cloudFetching = false;
        lyricsLoaded = false;
        lyricsFailAt = 0;
        lyricsFoundSources.clear();
        String remembered = getSharedPreferences("lyrics_mode", MODE_PRIVATE)
            .getString(key, null);
        if ("cloud".equals(remembered)) remembered = "cloud-lrclib"; // 旧双版映射
        lyricsModeRemembered = remembered != null
            && lyricSource(remembered).id.equals(remembered)
            && sourceApplicable(lyricSource(remembered), t);
        // 没手动选过：先指向第一个适用云端源，探测后默认选第一个查到的
        lyricsMode = lyricsModeRemembered ? remembered
            : (sourceApplicable(lyricSource("cloud-ytmusic"), t)
                ? "cloud-ytmusic" : "cloud-lrclib");
        loadLyricsForMode(false);
    }

    // 本曲时长（秒）：切歌瞬间播放器可能还没prepared、getDuration()=0，
    // 旧代码直接拿0去匹配，时长完全没参与挑选。等一会儿/读文件元数据兜底。
    int resolveTrackDurationSec(PlaybackService.Track t, String key) {
        for (int i = 0; i < 24; i++) {
            if (svc != null && key.equals(trackKey(svc.current()))) {
                int d = svc.getDuration() / 1000;
                if (d > 0) return d;
            } else break;
            try { Thread.sleep(150); } catch (Exception e) { break; }
        }
        if (t != null && !t.isOnline()) {
            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
            try {
                mmr.setDataSource(this, t.uri);
                String d = mmr.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION);
                if (d != null) return (int) (Long.parseLong(d) / 1000);
            } catch (Exception ignored) {
            } finally { try { mmr.release(); } catch (Exception ignored) {} }
        }
        return 0;
    }

    // 时长差警告文案：差>6s 基本是别的版本（前奏长短不同），不自动按比例缩放
    // （前奏差是整体平移、缩放会越播越偏；速度差才该缩放，两者分不出来），
    // 明确提示 + 靠校准（±15s）或模型识别解决
    static String durDiffWarn(long diffSec) {
        if (diffSec > 6) return " · 注意：歌词源时长与本曲差约" + diffSec
            + "秒，可能是别的版本、时间戳会整体偏，可用校准调或切模型识别";
        if (diffSec > 3) return " · 歌词源时长与本曲差约" + diffSec + "秒";
        return "";
    }

    // 加载当前来源歌词：先读本来源缓存（命中不发请求），云端版没缓存才联网查，
    // 模型版没缓存只提示、等用户点识别（不自动上传）
    // 显示某来源的缓存歌词（状态带来源名+时长差警告）
    boolean showCachedLyrics(String key, String mode, PlaybackService.Track t) {
        String cached = readLyricsCache(key, mode, t);
        if (cached == null) return false;
        lyricsLoaded = true;
        if (isCloudSource(mode)) lyricsFoundSources.add(mode);
        SharedPreferences meta = getSharedPreferences("lyrics_meta", MODE_PRIVATE);
        long savedDiff = meta.getLong(key + "|" + mode + "|durdiff", -1);
        if (savedDiff < 0 && "cloud-lrclib".equals(mode))
            savedDiff = meta.getLong(key + "|cloud|durdiff", -1); // 旧双版记录
        showLyrics(cached, (isModelSource(mode)
            ? "模型识别 · 本地缓存"
            : lyricSource(mode).label + " · 本地缓存") + durDiffWarn(savedDiff));
        rebuildLyricsSeg();
        maybeTranslateLyrics(key, mode, cached);
        return true;
    }

    // 加载当前来源：有缓存直接显示并后台探测其他云端源补页签；
    // 当前云端源没缓存就探测全部适用云端源，默认选第一个查到的；
    // 模型没缓存只提示、等用户点识别（不自动上传），云端页签照样后台探测
    void loadLyricsForMode(boolean force) {
        PlaybackService.Track t = svc != null ? svc.current() : null;
        rebuildLyricsSeg();
        loadLyricOffsetForMode();
        if (t == null || lyricsUri == null) {
            showLyrics(null, "选一首歌，这里显示歌词");
            return;
        }
        final String key = lyricsUri;
        final String mode = lyricsMode;
        if (force && isCloudSource(mode)) { // 「重新查找」只重查当前来源
            fetchSingleCloudSource(t, key, mode);
            return;
        }
        if (showCachedLyrics(key, mode, t)) {
            probeCloudSources(t, key, false, false);
            return;
        }
        lyricsLoaded = false;
        if (isModelSource(mode)) {
            if (recognizing && key.equals(recognizingKey)) {
                // 正在识别这首：显示进度状态，别刷成「还没识别过」把进度条弄没
                if (lyricsProgress != null) lyricsProgress.setVisibility(View.VISIBLE);
                lyricsStatus.setText("模型识别中，整首要几分钟，播着等就行");
                styleLyricsSeg();
                return;
            }
            showLyrics(null, "模型版还没识别过。点「开始模型识别」，大阪模型听一遍生成同步歌词"
                + (t.isOnline() ? "（在线歌不用上传文件）" : "（会上传这首文件到大阪）"));
            styleLyricsSeg();
            probeCloudSources(t, key, false, false);
            return;
        }
        showLyrics(null, "正在查歌词…");
        probeCloudSources(t, key, false, true);
    }

    // 单个云端来源查词，返回 {lrc, 来源文案, 时长差秒}，查不到 null
    String[] fetchCloudSource(String sourceId, PlaybackService.Track t,
                              String song, String artist, int durSec) {
        if (song.isEmpty() && !"cloud-ytmusic".equals(sourceId)) return null;
        if ("cloud-ytmusic".equals(sourceId)) {
            // 后端契约：在线歌 /ytmusic/song-lyrics?videoId=，
            // 本地歌 ?q=歌名 歌手（服务端搜 YT Music 匹配）→ {ok, source, lrc}
            try {
                String qs = t.isOnline() && t.videoId != null && !t.videoId.isEmpty()
                    ? "videoId=" + URLEncoder.encode(t.videoId, "UTF-8")
                    : "q=" + URLEncoder.encode(
                        (song + " " + (artist == null ? "" : artist)).trim(), "UTF-8");
                String body = httpGet(MainActivity.API_BASE
                    + "/ytmusic/song-lyrics?" + qs);
                if (body == null) return null;
                JSONObject o = new JSONObject(body);
                String lrc = o.optString("lrc", "");
                if (!o.optBoolean("ok") || lrc.trim().isEmpty()) return null;
                String src = o.optString("source", "");
                return new String[]{lrc,
                    src.isEmpty() ? "YT Music 同步歌词" : "YT Music · " + src, "-1"};
            } catch (Exception e) { return null; }
        }
        if ("cloud-lrclib".equals(sourceId)) {
            String[] lr = fetchLrclib(song, artist, durSec);
            return lr == null ? null : new String[]{lr[0], "LRCLIB", lr[1]};
        }
        if ("cloud-netease".equals(sourceId))
            return fetchNeteaseLyrics(song, artist, durSec);
        return null;
    }

    String[] songArtistOf(PlaybackService.Track t) {
        String[] parts = splitTitle(t.title);
        return new String[]{
            cleanSongName(t.isOnline() ? t.title : parts[0]),
            cleanArtistName(t.artist != null && !t.artist.isEmpty() ? t.artist
                : parts[1] != null ? parts[1]
                : metaArtist != null ? metaArtist : "")};
    }

    // 探测全部适用云端源（YT Music→LRCLIB→网易云）：查到的进各自缓存+显示页签，
    // 查不到的不显示页签且记负缓存24h（免得每次切歌重查三遍），force 可绕过。
    // autoSelect=true 时默认选中第一个查到的；全查不到则切到模型页签提示识别。
    void probeCloudSources(final PlaybackService.Track t, final String key,
                           final boolean force, final boolean autoSelect) {
        if (cloudFetching) return;
        cloudFetching = true;
        final int gen = lyricsGen;
        final String wantedMode = lyricsMode; // 手动选过的来源优先于第一个查到的
        if (force) { lyricsFoundSources.clear(); rebuildLyricsSeg(); }
        if (lyricsProgress != null) lyricsProgress.setVisibility(View.VISIBLE);
        styleLyricsSeg();
        new Thread(() -> {
            int durSec = resolveTrackDurationSec(t, key);
            String[] sa = songArtistOf(t);
            SharedPreferences meta = getSharedPreferences("lyrics_meta", MODE_PRIVATE);
            String firstFound = null, firstTimedFound = null;
            boolean wantedFound = false;
            for (LyricSource src : LYRIC_SOURCES) {
                if (!src.isCloud() || !sourceApplicable(src, t)) continue;
                String cached = readLyricsCache(key, src.id, t);
                if (cached != null && !force) {
                    if (firstFound == null) firstFound = src.id;
                    if (firstTimedFound == null && hasTimedLyrics(cached))
                        firstTimedFound = src.id;
                    if (src.id.equals(wantedMode)) wantedFound = true;
                    final String fid = src.id;
                    runOnUiThread(() -> {
                        if (gen == lyricsGen && key.equals(lyricsUri)) {
                            lyricsFoundSources.add(fid);
                            rebuildLyricsSeg();
                        }
                    });
                    continue;
                }
                long notFoundAt = meta.getLong(key + "|" + src.id + "|notfound", 0);
                if (!force && cached == null
                        && System.currentTimeMillis() - notFoundAt < 24L * 3600 * 1000)
                    continue; // 负缓存期内不重查
                String[] r = fetchCloudSource(src.id, t, sa[0], sa[1], durSec);
                if (r != null && r[0] != null && !r[0].trim().isEmpty()) {
                    long diff = -1;
                    try { diff = Long.parseLong(r[2]); } catch (Exception ignored) {}
                    saveLyricsCache(lyricsCacheFile(key, src.id), r[0]);
                    meta.edit().putLong(key + "|" + src.id + "|durdiff", diff)
                        .remove(key + "|" + src.id + "|notfound").apply();
                    if (firstFound == null) firstFound = src.id;
                    if (firstTimedFound == null && hasTimedLyrics(r[0]))
                        firstTimedFound = src.id;
                    if (src.id.equals(wantedMode)) wantedFound = true;
                    final String fid = src.id;
                    runOnUiThread(() -> {
                        if (gen == lyricsGen && key.equals(lyricsUri)) {
                            lyricsFoundSources.add(fid);
                            rebuildLyricsSeg();
                        }
                    });
                } else if (cached == null) {
                    meta.edit().putLong(key + "|" + src.id + "|notfound",
                        System.currentTimeMillis()).apply();
                } else {
                    if (firstFound == null) firstFound = src.id; // 重查失败但旧缓存还在，页签保留
                    if (firstTimedFound == null && hasTimedLyrics(cached))
                        firstTimedFound = src.id;
                    if (src.id.equals(wantedMode)) wantedFound = true;
                }
            }
            final String ff = wantedFound ? wantedMode
                : (firstTimedFound != null ? firstTimedFound : firstFound);
            runOnUiThread(() -> {
                if (gen != lyricsGen || !key.equals(lyricsUri)) return;
                cloudFetching = false;
                if (lyricsProgress != null && !recognizing)
                    lyricsProgress.setVisibility(View.GONE);
                rebuildLyricsSeg();
                // 探测期间用户手动切了来源就不抢选择
                if (!autoSelect || !lyricsMode.equals(wantedMode)) {
                    styleLyricsSeg(); return;
                }
                if (ff != null) {
                    // 默认选第一个查到的云端源（自动选择不记为手动选择）
                    lyricsMode = ff;
                    loadLyricOffsetForMode();
                    if (!showCachedLyrics(key, ff, t)) {
                        lyricsLoaded = false;
                        showLyrics(null, "歌词读取失败，点「重查云端」再试");
                    }
                    lyricsFailAt = 0;
                } else {
                    lyricsLoaded = false;
                    lyricsFailAt = System.currentTimeMillis();
                    lyricsMode = "model";
                    loadLyricOffsetForMode();
                    showLyrics(null, "云端没查到这首的歌词。可以点「开始模型识别」"
                        + "让模型听一遍，或点「重查云端」再查");
                }
                rebuildLyricsSeg();
                styleLyricsSeg();
            });
        }).start();
    }

    // 「重新查找」：只重查当前云端来源，失败保留旧缓存显示、不清空
    void fetchSingleCloudSource(final PlaybackService.Track t, final String key,
                                final String mode) {
        if (cloudFetching) return;
        cloudFetching = true;
        final int gen = lyricsGen;
        if (lyricsProgress != null) lyricsProgress.setVisibility(View.VISIBLE);
        lyricsStatus.setText("正在重新查找" + lyricSource(mode).label + "歌词…");
        styleLyricsSeg();
        new Thread(() -> {
            int durSec = resolveTrackDurationSec(t, key);
            String[] sa = songArtistOf(t);
            String[] r = fetchCloudSource(mode, t, sa[0], sa[1], durSec);
            long diff = -1;
            if (r != null) {
                try { diff = Long.parseLong(r[2]); } catch (Exception ignored) {}
                saveLyricsCache(lyricsCacheFile(key, mode), r[0]);
                getSharedPreferences("lyrics_meta", MODE_PRIVATE).edit()
                    .putLong(key + "|" + mode + "|durdiff", diff)
                    .remove(key + "|" + mode + "|notfound").apply();
            }
            final String[] fr = r;
            final long fdiff = diff;
            runOnUiThread(() -> {
                if (gen != lyricsGen || !key.equals(lyricsUri)) return;
                cloudFetching = false;
                if (lyricsProgress != null && !recognizing)
                    lyricsProgress.setVisibility(View.GONE);
                if (fr != null) {
                    lyricsFoundSources.add(mode);
                    lyricsLoaded = true;
                    lyricsFailAt = 0;
                    if (mode.equals(lyricsMode)) {
                        showLyrics(fr[0], fr[1] + durDiffWarn(fdiff));
                        maybeTranslateLyrics(key, mode, fr[0]);
                    }
                } else {
                    android.widget.Toast.makeText(this,
                        lyricSource(mode).label + "这次没查到，保留原来的歌词",
                        android.widget.Toast.LENGTH_SHORT).show();
                    if (mode.equals(lyricsMode) && !showCachedLyrics(key, mode, t)) {
                        lyricsLoaded = false;
                        lyricsFailAt = System.currentTimeMillis();
                        showLyrics(null, lyricSource(mode).label
                            + "没查到这首的歌词，可切其他来源或模型识别");
                    }
                }
                rebuildLyricsSeg();
                styleLyricsSeg();
            });
        }).start();
    }

    // YT Music / LRCLIB 歌词自动翻译成中文：原文先显示不卡播放，
    // 译文回来后并到每行下面（原文\\n译文，与网易云翻译同格式）并写回缓存，
    // 第二次打开直接带译文。已是中文/已带译文/翻译失败都降级原文。
    final java.util.Set<String> translateAttempted =
        java.util.Collections.synchronizedSet(new java.util.HashSet<>());

    void maybeTranslateLyrics(final String key, final String mode, String lrcIn) {
        if (true) return; // 歌词翻译已取消（2026-12-23 用户亲订），只显示原文
        if (!"cloud-ytmusic".equals(mode) && !"cloud-lrclib".equals(mode)) return;
        if (lrcIn == null || lrcIn.trim().isEmpty()) return;
        if (lrcIn.contains("[tr:v2]")) return; // 已是整首语境新译文
        // 旧版逐行机翻译文（无 v2 标记）剥掉重译，不然看到的还是果酱版
        String stripped = lrcIn.replaceAll("\\\\n[^\\n]*", "");
        final String lrc = stripped;
        PlaybackService.Track cur = svc != null ? svc.current() : null;
        final String[] sa = cur != null ? songArtistOf(cur) : new String[]{"", ""};
        // 提取每行纯文本（去时间戳），整体中文占比高就不用译
        final java.util.List<String> texts = new ArrayList<>();
        int cjk = 0, letters = 0;
        for (String raw : lrc.split("\\r?\\n")) {
            String text = raw.replaceAll("^\\s*(\\[[^\\]]*\\])+", "").trim();
            texts.add(text);
            cjk += countCjk(text);
            for (char ch : text.toCharArray()) if (Character.isLetter(ch)) letters++;
        }
        if (letters == 0 || (double) cjk / letters > 0.5) return;
        String attemptKey = key + "|" + mode;
        if (!translateAttempted.add(attemptKey)) return;
        lyricsStatus.setText(lyricsStatus.getText() + " · 正在整首重译（文艺版）…");
        new Thread(() -> {
            try {
                org.json.JSONArray arr = new org.json.JSONArray();
                for (String t : texts) arr.put(t);
                org.json.JSONObject req = new org.json.JSONObject();
                req.put("lines", arr);
                req.put("title", sa[0]);
                req.put("artist", sa[1]);
                req.put("version", 2);
                // 整首翻译可能几分钟，长连接被掐就重试：服务端译完会缓存，重试秒回
                String body = null;
                for (int attempt = 0; attempt < 3 && body == null; attempt++) {
                    if (attempt > 0) Thread.sleep(20000);
                    body = httpPostJson(MainActivity.API_BASE
                        + "/ytmusic/translate", req.toString());
                }
                if (body == null) throw new Exception("no body");
                org.json.JSONObject o = new JSONObject(body);
                org.json.JSONArray trs = o.optJSONArray("translations");
                if (!o.optBoolean("ok") || trs == null) throw new Exception("bad resp");
                StringBuilder out = new StringBuilder();
                String[] rawLines = lrc.split("\\r?\\n", -1);
                int any = 0;
                for (int i = 0; i < rawLines.length; i++) {
                    String raw = rawLines[i];
                    String tr = i < trs.length() ? trs.optString(i, "").trim() : "";
                    if (!tr.isEmpty() && !tr.equals(texts.get(i))) {
                        raw = raw + "\\n" + tr;
                        any++;
                    }
                    out.append(raw);
                    if (i < rawLines.length - 1) out.append("\n");
                }
                if (any == 0) throw new Exception("empty translation");
                final String merged = "[tr:v2]\n" + out.toString();
                saveLyricsCache(lyricsCacheFile(key, mode), merged);
                runOnUiThread(() -> {
                    if (key.equals(lyricsUri) && mode.equals(lyricsMode))
                        showLyrics(merged, lyricSource(mode).label
                            + " · 含中文翻译（整首文艺版）");
                });
            } catch (Exception e) {
                translateAttempted.remove(attemptKey); // 下次打开可重试
                runOnUiThread(() -> {
                    if (key.equals(lyricsUri) && mode.equals(lyricsMode))
                        lyricsStatus.setText(lyricsStatus.getText()
                            .toString().replace(" · 正在整首重译（文艺版）…",
                                " · 翻译失败，先显示原文"));
                });
            }
        }).start();
    }

    static int countCjk(String s) {
        int n = 0;
        for (char ch : s.toCharArray()) if (ch >= 0x4e00 && ch <= 0x9fff) n++;
        return n;
    }

    String httpPostJson(String url, String json) {
        try {
            HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(900000); // 整首语境翻译本地模型可能要几分钟，原文先显示不卡播放
            c.setRequestMethod("POST");
            c.setDoOutput(true);
            c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
            c.setRequestProperty("User-Agent", AppVersion.userAgent(this));
            try (OutputStream os = c.getOutputStream()) {
                os.write(json.getBytes(StandardCharsets.UTF_8));
            }
            int code = c.getResponseCode();
            String body = new String(readAll(code >= 200 && code < 300
                ? c.getInputStream() : c.getErrorStream()), StandardCharsets.UTF_8);
            c.disconnect();
            return code >= 200 && code < 300 ? body : null;
        } catch (Exception e) { return null; }
    }

    // 网易云兜底：搜歌名+歌手核对一致才取词；有中文翻译（tlyric）就并到每行下面
    // 返回 {lrc, 来源文案, 时长差秒}；同名同歌手多版本时挑时长最接近的，
    // 不再拿搜索结果第一条（旧bug：第一条可能是时长差几秒的别的版本）
    String[] fetchNeteaseLyrics(String song, String artist, int durSec) {
        try {
            String q = song + (artist != null && !artist.isEmpty() ? " " + artist : "");
            String body = httpPostForm("https://music.163.com/api/search/get/web?csrf_token=",
                "s=" + URLEncoder.encode(q, "UTF-8") + "&type=1&limit=10&offset=0");
            if (body == null) return null;
            JSONObject root = new JSONObject(body);
            JSONArray songs = root.optJSONObject("result") == null ? null
                : root.optJSONObject("result").optJSONArray("songs");
            if (songs == null) return null;
            String wantSong = normName(song), wantArtist = normName(artist);
            long bestId = -1, bestDiff = -1;
            for (int i = 0; i < songs.length(); i++) {
                JSONObject o = songs.optJSONObject(i);
                if (o == null) continue;
                String name = normName(o.optString("name", ""));
                if (!name.equals(wantSong) && !name.contains(wantSong)
                        && !wantSong.contains(name)) continue;
                if (!wantArtist.isEmpty()) {
                    JSONArray ars = o.optJSONArray("artists");
                    boolean ok = false;
                    if (ars != null) {
                        for (int j = 0; j < ars.length(); j++) {
                            String an = normName(ars.optJSONObject(j) == null ? ""
                                : ars.optJSONObject(j).optString("name", ""));
                            if (!an.isEmpty() && (an.contains(wantArtist)
                                    || wantArtist.contains(an))) { ok = true; break; }
                        }
                    }
                    if (!ok) continue;
                }
                long candDur = o.optLong("duration", 0) / 1000; // 网易云 duration 是毫秒
                long d = (durSec > 0 && candDur > 0) ? Math.abs(candDur - durSec) : -1;
                if (bestId <= 0 || (d >= 0 && (bestDiff < 0 || d < bestDiff))) {
                    bestId = o.optLong("id", -1); bestDiff = d;
                }
                if (bestDiff == 0) break; // 时长完全对版，不用再看
            }
            if (bestId <= 0) return null;
            String lb = httpGet("https://music.163.com/api/song/lyric?id=" + bestId
                + "&lv=-1&kv=-1&tv=-1");
            if (lb == null) return null;
            JSONObject lo = new JSONObject(lb);
            String lrc = lo.optJSONObject("lrc") == null ? ""
                : lo.optJSONObject("lrc").optString("lyric", "");
            if (lrc == null || lrc.trim().isEmpty()) return null;
            String tlyric = lo.optJSONObject("tlyric") == null ? ""
                : lo.optJSONObject("tlyric").optString("lyric", "");
            boolean hasTrans = tlyric != null && !tlyric.trim().isEmpty();
            if (hasTrans) lrc = mergeTranslation(lrc, tlyric);
            return new String[]{lrc, hasTrans
                ? "网易云" : "网易云",
                String.valueOf(bestDiff)};
        } catch (Exception e) { return null; }
    }

    // 把翻译 LRC 按时间戳并到原文行下面（同一行两段文字）
    static String mergeTranslation(String lrc, String tlyric) {
        java.util.Map<String, String> trans = new java.util.HashMap<>();
        java.util.regex.Pattern pat = java.util.regex.Pattern
            .compile("\\[(\\d+:\\d+(?:\\.\\d+)?)\\](.*)");
        for (String raw : tlyric.split("\\r?\\n")) {
            java.util.regex.Matcher m = pat.matcher(raw.trim());
            if (m.matches() && !m.group(2).trim().isEmpty())
                trans.put(m.group(1), m.group(2).trim());
        }
        if (trans.isEmpty()) return lrc;
        StringBuilder out = new StringBuilder();
        for (String raw : lrc.split("\\r?\\n")) {
            out.append(raw);
            java.util.regex.Matcher m = pat.matcher(raw.trim());
            if (m.matches()) {
                String tr = trans.get(m.group(1));
                if (tr != null && !tr.equals(m.group(2).trim()))
                    out.append("\\n").append(tr); // 同行翻译，showLyrics 还原成换行
            }
            out.append("\n");
        }
        return out.toString();
    }

    String httpPostForm(String url, String form) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setDoOutput(true);
            c.setConnectTimeout(15000); c.setReadTimeout(30000);
            c.setRequestProperty("User-Agent", AppVersion.userAgent(this));
            c.setRequestProperty("Referer", "https://music.163.com/");
            c.setRequestProperty("Content-Type", "application/x-www-form-urlencoded");
            try (OutputStream os = c.getOutputStream()) {
                os.write(form.getBytes(StandardCharsets.UTF_8));
            }
            if (c.getResponseCode() != 200) return null;
            return new String(readAll(c.getInputStream()), StandardCharsets.UTF_8);
        } catch (Exception e) { return null; }
        finally { if (c != null) c.disconnect(); }
    }

    void adjustLyricOffset(long delta) {
        lyricOffsetMs = Math.max(-LYRIC_OFFSET_MAX_MS,
            Math.min(LYRIC_OFFSET_MAX_MS, lyricOffsetMs + delta));
        if (lyricsUri != null) {
            // 校准按歌+来源分开存，互不影响
            getSharedPreferences("lyrics_offset", MODE_PRIVATE).edit()
                .putLong(lyricsUri + "|" + lyricsMode, lyricOffsetMs).apply();
        }
        updateOffsetLabel();
        // 立即按新偏移重算高亮（先清旧高亮，避免两行同亮）
        int old = lyricIndex; lyricIndex = -1;
        if (old >= 0) applyLyricLineStyle(old);
        if (svc != null) updateLyricHighlight(
            (int) (svc.getPosition() + lyricTotalOffsetMs()));
        pushRearLyrics(); // 同步给小米背屏沉浸式歌词 + 自家背屏页
    }

    // 模型识别（纯模型，不再先查 LRCLIB）：本地歌上传文件，在线歌报 videoId
    void recognizeLyrics() {
        if (svc == null || svc.current() == null || recognizing) return;
        if (!isModelSource(lyricsMode)) switchLyricsMode("model");
        final PlaybackService.Track t = svc.current();
        final String key = trackKey(t);
        lyricsUri = key;
        final int gen = lyricsGen;
        recognizeGen = gen;
        recognizing = true;
        recognizingKey = key;
        lyricsBtn.setEnabled(false);
        lyricsBtn.setText("识别中…");
        if (lyricsProgress != null) lyricsProgress.setVisibility(View.VISIBLE);
        lyricsStatus.setText(t.isOnline()
            ? "已提交大阪模型识别，整首要几分钟，播着等就行"
            : "上传到大阪模型识别中，整首要几分钟，播着等就行");
        new Thread(() -> {
            String lrc = null, err = null;
            try {
                String jid;
                if (t.isOnline()) {
                    JSONObject req = new JSONObject();
                    req.put("videoId", t.videoId);
                    req.put("title", t.title == null ? "" : t.title);
                    req.put("artist", t.artist == null ? "" : t.artist);
                    HttpURLConnection c = (HttpURLConnection) new URL(
                        MainActivity.API_BASE + "/ytmusic/lyrics").openConnection();
                    c.setDoOutput(true);
                    c.setConnectTimeout(20000); c.setReadTimeout(60000);
                    c.setRequestProperty("Content-Type", "application/json; charset=utf-8");
                    c.setRequestProperty("User-Agent", AppVersion.userAgent(this));
                    try (OutputStream os = c.getOutputStream()) {
                        os.write(req.toString().getBytes(StandardCharsets.UTF_8));
                    }
                    int code = c.getResponseCode();
                    String resp = new String(readAll(code >= 200 && code < 300
                        ? c.getInputStream() : c.getErrorStream()), StandardCharsets.UTF_8);
                    c.disconnect();
                    if (code < 200 || code >= 300)
                        throw new Exception("服务器没接任务（" + code + "）");
                    jid = new JSONObject(resp).optString("id", "");
                } else {
                    String fileName = t.title == null ? "song" : t.title.replace("\"", "");
                    String uriStr = Uri.decode(t.uri.toString()).toLowerCase(Locale.ROOT);
                    if (t.isNcm() && !fileName.toLowerCase(Locale.ROOT).endsWith(".ncm"))
                        fileName += ".ncm";
                    else if (!fileName.contains(".")) {
                        for (String ext : new String[]{".flac", ".mp3", ".m4a",
                                ".wav", ".ogg", ".aac", ".mp4"})
                            if (uriStr.contains(ext)) { fileName += ext; break; }
                    }
                    String boundary = "----yousj" + System.nanoTime();
                    HttpURLConnection c = (HttpURLConnection) new URL(
                        MainActivity.API_BASE + "/lyrics").openConnection();
                    c.setDoOutput(true);
                    c.setChunkedStreamingMode(262144);
                    c.setConnectTimeout(20000); c.setReadTimeout(300000);
                    c.setRequestProperty("Content-Type",
                        "multipart/form-data; boundary=" + boundary);
                    try (java.io.InputStream in = "file".equals(t.uri.getScheme())
                            ? new FileInputStream(new File(t.uri.getPath()))
                            : getContentResolver().openInputStream(t.uri);
                         OutputStream os = c.getOutputStream()) {
                        if (in == null) throw new Exception("文件打不开");
                        os.write(("--" + boundary
                            + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                            + fileName
                            + "\"\r\nContent-Type: application/octet-stream\r\n\r\n")
                            .getBytes(StandardCharsets.UTF_8));
                        byte[] buf = new byte[262144];
                        int n;
                        while ((n = in.read(buf)) > 0) {
                            os.write(buf, 0, n); // 流式上传，不设大小上限
                        }
                        os.write(("\r\n--" + boundary + "--\r\n")
                            .getBytes(StandardCharsets.UTF_8));
                    }
                    int code = c.getResponseCode();
                    String resp = new String(readAll(code >= 200 && code < 300
                        ? c.getInputStream() : c.getErrorStream()),
                        StandardCharsets.UTF_8);
                    c.disconnect();
                    if (code < 200 || code >= 300) {
                        String em = "";
                        try { em = new JSONObject(resp).optString("error", ""); }
                        catch (Exception ignored) {}
                        throw new Exception(em.isEmpty()
                            ? "服务器没接任务（" + code + "）" : em);
                    }
                    jid = new JSONObject(resp).optString("id", "");
                }
                if (jid == null || jid.isEmpty()) throw new Exception("服务器没接任务");
                for (int i = 0; i < 360; i++) {
                    Thread.sleep(5000);
                    String st = httpGet(MainActivity.API_BASE + "/job/" + jid);
                    if (st == null) continue;
                    JSONObject job = new JSONObject(st);
                    String status = job.optString("status", "");
                    final String msg = job.optString("message", "");
                    final int waited = (i + 1) * 5;
                    runOnUiThread(() -> {
                        if (gen == lyricsGen && recognizing && isModelSource(lyricsMode))
                            lyricsStatus.setText("模型识别中 · 已等 " + waited + " 秒"
                                + (msg.isEmpty() ? "" : " · " + msg));
                    });
                    if ("done".equals(status)) {
                        lrc = httpGet(MainActivity.API_BASE + "/download/" + jid
                            + "/lyrics.lrc");
                        break;
                    }
                    if ("error".equals(status)) { err = msg; break; }
                }
                if (lrc == null && err == null) err = "识别超时";
            } catch (Exception e) {
                err = e.getMessage() != null ? e.getMessage() : "识别失败";
            }
            final String fl = lrc, fe = err;
            if (fl != null) saveLyricsCache(lyricsCacheFile(key, "model"), fl);
            runOnUiThread(() -> {
                if (gen != recognizeGen) return; // 已有更新的识别任务，旧结果只进缓存
                recognizing = false;
                recognizingKey = null;
                if (gen != lyricsGen) { styleLyricsSeg(); return; } // 已切歌不刷界面
                if (lyricsProgress != null && !cloudFetching)
                    lyricsProgress.setVisibility(View.GONE);
                if (fl != null) {
                    if (isModelSource(lyricsMode) && key.equals(lyricsUri)) {
                        lyricsLoaded = true;
                        showLyrics(fl, "模型识别 · 大阪 Whisper");
                    }
                } else if (isModelSource(lyricsMode) && key.equals(lyricsUri)) {
                    showLyrics(null, (fe != null ? fe : "识别失败")
                        + "。点「开始模型识别」可以重试");
                }
                styleLyricsSeg();
                if (fl == null && isModelSource(lyricsMode))
                    lyricsBtn.setText("重试识别");
            });
        }).start();
    }


    // 背屏歌词：把当前解析好的逐句歌词送进 PlaybackService，
    // 由它塞进 MediaSession 的 LYRIC 元数据给小米背屏读；
    // 自家背屏页（RearLyricActivity）也读同一份。
    void pushRearLyrics() {
        if (svc == null) return;
        PlaybackService.Track t = svc.current();
        String uri = t != null ? t.uri.toString() : null;
        if (lyricTimes.isEmpty()) {
            svc.setRearLyrics(uri, null, null, null, 0);
            return;
        }
        long off = lyricTotalOffsetMs();
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < lyricTimes.size(); i++) {
            long ms = lyricTimes.get(i);
            if (ms < 0) continue;
            long adj = Math.max(0, ms - off); // 校准烘进时间戳，背屏不用再算
            sb.append(String.format(java.util.Locale.ROOT, "[%02d:%02d.%02d]",
                adj / 60000, (adj % 60000) / 1000, (adj % 1000) / 10));
            sb.append(lyricTexts.get(i).replace("\n", " ")).append("\n");
        }
        svc.setRearLyrics(uri, sb.toString(),
            new ArrayList<>(lyricTimes), new ArrayList<>(lyricTexts), off);
    }

    // 打开自家背屏歌词页：小米背屏是 displayId 1，把歌词页投到那块屏。
    // 官方沉浸式歌词模板有包名白名单，我们不在名单里，所以自己做一页
    // 保证能显示；LYRIC 元数据同时已送出，白名单放行后官方模板也能读。
    void openRearLyrics() {
        try {
            android.hardware.display.DisplayManager dm =
                (android.hardware.display.DisplayManager)
                    getSystemService(DISPLAY_SERVICE);
            int rearId = -1;
            if (dm != null) for (android.view.Display d : dm.getDisplays()) {
                if (d.getDisplayId() != android.view.Display.DEFAULT_DISPLAY) {
                    rearId = d.getDisplayId(); break;
                }
            }
            if (rearId < 0) {
                toast("没检测到背屏，这台机器可能没有第二块屏");
                return;
            }
            pushRearLyrics();
            android.app.ActivityOptions opt = android.app.ActivityOptions.makeBasic();
            opt.setLaunchDisplayId(rearId);
            startActivity(new Intent(this, RearLyricActivity.class)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                    | Intent.FLAG_ACTIVITY_MULTIPLE_TASK), opt.toBundle());
            toast("歌词已投到背屏，翻过来看");
        } catch (Exception e) {
            toast("背屏投屏失败：" + e.getMessage());
        }
    }

    void showLyrics(String lrc, String status) {
        // 歌词翻译已取消（2026-12-23 用户亲订）：只显示原文，
        // 旧缓存里并入的译文（\n 后半段）和 v2 标记一律剥掉
        if (lrc != null) lrc = lrc.replace("[tr:v2]\n", "")
            .replaceAll("\\\\n[^\\n]*", "");
        lyricsStatus.setText(status != null ? status : "");
        exitLyricSelection(); // 切歌/切来源/重查都退出选段
        lyricsBox.removeAllViews();
        lyricTimes.clear(); lyricTexts.clear(); lyricViews.clear(); lyricIndex = -1;
        lyricManualUntil = 0;
        lyricTagOffsetMs = 0; // 先清自带校准，防上一首的[offset:]串到这首（旧bug）
        if (lrc == null || lrc.trim().isEmpty()) {
            TextView empty = tv("暂无歌词", 14, MUTED, false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(0, dp(30), 0, dp(30));
            lyricsBox.addView(empty);
            updateOffsetLabel();
            pushRearLyrics(); // 无歌词就清掉背屏上一首的残留
            return;
        }
        // 先扫 [offset:]（标准：正数=提前，与用户校准同号；多个取最后一个，全文生效）
        java.util.regex.Matcher om = java.util.regex.Pattern
            .compile("(?im)^\\[offset:\\s*([+-]?\\d+)\\]").matcher(lrc);
        while (om.find()) {
            try { lyricTagOffsetMs = Long.parseLong(om.group(1)); }
            catch (Exception ignored) {}
        }
        updateOffsetLabel();
        // 解析成行：一行多时间戳 [00:10][00:45]副歌 展开成多行；<mm:ss>逐字标签剥掉
        java.util.List<long[]> timesTmp = new ArrayList<>();
        java.util.List<String> textsTmp = new ArrayList<>();
        java.util.regex.Pattern tagPat = java.util.regex.Pattern
            .compile("\\[(\\d+):(\\d+(?:\\.\\d+)?)\\]");
        for (String raw : lrc.split("\\r?\\n")) {
            String line = raw.trim();
            if (line.isEmpty()) continue;
            java.util.List<Long> stamps = new ArrayList<>();
            java.util.regex.Matcher m = tagPat.matcher(line);
            int pos = 0;
            while (m.find() && m.start() == pos) {
                stamps.add(Long.parseLong(m.group(1)) * 60000
                    + Math.round(Double.parseDouble(m.group(2)) * 1000));
                pos = m.end();
            }
            if (stamps.isEmpty()) {
                if (line.startsWith("[") && line.contains(":")) continue; // [ti:][ar:]等元信息
                timesTmp.add(new long[]{-1});
                textsTmp.add(line.replace("\\n", "\n"));
            } else {
                String text = line.substring(pos).trim()
                    .replaceAll("<\\d+:\\d+(?:\\.\\d+)?>", "").trim();
                if (text.isEmpty()) continue;
                for (long t : stamps) {
                    timesTmp.add(new long[]{t});
                    textsTmp.add(text.replace("\\n", "\n"));
                }
            }
        }
        // 按时间稳定排序（无时间戳行跟随上一行），高亮扫描才能提前break
        Integer[] order = new Integer[timesTmp.size()];
        long[] sortKey = new long[timesTmp.size()];
        long lastT = -1;
        for (int k = 0; k < order.length; k++) {
            order[k] = k;
            if (timesTmp.get(k)[0] >= 0) lastT = timesTmp.get(k)[0];
            sortKey[k] = lastT;
        }
        java.util.Arrays.sort(order, (a, b) -> Long.compare(sortKey[a], sortKey[b]));
        for (int k : order) {
            final int idx = lyricViews.size();
            TextView tvLine = tv(textsTmp.get(k), 15, MUTED, false);
            tvLine.setGravity(Gravity.CENTER);
            tvLine.setPadding(dp(8), dp(5), dp(8), dp(5));
            tvLine.setClickable(true);
            tvLine.setLongClickable(true);
            tvLine.setOnClickListener(v -> onLyricLineClicked(idx));
            tvLine.setOnLongClickListener(v -> { enterLyricSelection(idx); return true; });
            lyricsBox.addView(tvLine);
            lyricTimes.add(timesTmp.get(k)[0]);
            lyricTexts.add(textsTmp.get(k));
            lyricViews.add(tvLine);
        }
        if (lyricViews.isEmpty()) { showLyrics(null, status); return; }
        // 末行时间戳明显超过歌曲时长 = 歌词源版本不对（速度/版本差），明说不装没事
        long lastStamp = -1;
        for (long t : lyricTimes) if (t > lastStamp) lastStamp = t;
        int dur = svc != null ? svc.getDuration() : 0;
        if (dur > 0 && lastStamp > dur + 5000 && status != null && !status.isEmpty())
            lyricsStatus.setText(status + " · 注意：末行歌词时间已超过歌曲时长，"
                + "歌词源可能不是这个版本");
        if (svc != null) updateLyricHighlight(
            (int) (svc.getPosition() + lyricTotalOffsetMs()));
        pushRearLyrics(); // 同步给小米背屏沉浸式歌词 + 自家背屏页
    }

    // 单行样式：高亮（金黄大字）与选段底色（金黄半透明）互不覆盖
    void applyLyricLineStyle(int i) {
        if (i < 0 || i >= lyricViews.size()) return;
        TextView v = lyricViews.get(i);
        boolean cur = i == lyricIndex;
        v.setTextColor(cur ? AMBER : MUTED);
        v.setTextSize(cur ? 17 : 15);
        v.setTypeface(cur ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        boolean sel = lyricSelMode && i >= lyricSelStart && i <= lyricSelEnd;
        v.setBackground(sel ? bg(0x55F0B429, 8, AMBER_DIM, 1) : null);
    }

    void refreshLyricSelectionUi() {
        for (int i = 0; i < lyricViews.size(); i++) applyLyricLineStyle(i);
        if (lyricCopyBar != null) {
            lyricCopyBar.setVisibility(lyricSelMode ? View.VISIBLE : View.GONE);
            if (lyricSelMode && copySelBtn != null)
                copySelBtn.setText("复制所选（"
                    + (lyricSelEnd - lyricSelStart + 1) + "行）");
        }
    }

    void enterLyricSelection(int idx) {
        lyricSelMode = true;
        lyricSelAnchor = idx; lyricSelStart = idx; lyricSelEnd = idx;
        refreshLyricSelectionUi();
    }

    void exitLyricSelection() {
        if (!lyricSelMode && lyricSelStart < 0) {
            if (lyricCopyBar != null) lyricCopyBar.setVisibility(View.GONE);
            return;
        }
        lyricSelMode = false;
        lyricSelAnchor = lyricSelStart = lyricSelEnd = -1;
        refreshLyricSelectionUi();
    }

    // 点句：选择模式下选行；否则跳到该行（播放位置=行时间-总偏移，保持播放/暂停状态）
    void onLyricLineClicked(int idx) {
        if (idx < 0 || idx >= lyricTimes.size()) return;
        if (lyricSelMode) {
            lyricSelStart = Math.min(lyricSelAnchor, idx);
            lyricSelEnd = Math.max(lyricSelAnchor, idx);
            refreshLyricSelectionUi();
            return;
        }
        long t = lyricTimes.get(idx);
        if (t < 0) {
            android.widget.Toast.makeText(this, "这一行没有时间戳，不能跳转",
                android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        if (svc == null || svc.current() == null) return;
        long target = t - lyricTotalOffsetMs();
        int dur = svc.getDuration();
        if (target < 0) target = 0;
        if (dur > 0 && target > dur) target = dur;
        svc.seekTo((int) target); // seekTo不改变播放/暂停状态，暂停时点句只定位
        lyricManualUntil = 0;
        // 高亮立即跟上（不等播放器seek完成后的轮询），进度条同步刷新
        int old = lyricIndex; lyricIndex = -1;
        if (old >= 0) applyLyricLineStyle(old);
        updateLyricHighlight((int) (target + lyricTotalOffsetMs()));
        posTv.setText(fmtTime((int) target));
        if (dur > 0) {
            seek.setProgress((int) (target * 1000 / dur));
            if (barProgress != null) barProgress.setProgress((int) (target * 1000 / dur));
        }
    }

    static String fmtLrcTs(long ms) {
        if (ms < 0) ms = 0;
        long cs = ms / 10; // 按厘秒算，避免 59.999 格式化成 60.00
        return String.format(Locale.ROOT, "[%02d:%02d.%02d]",
            cs / 6000, (cs / 100) % 60, cs % 100);
    }
    static boolean hasTimedLyrics(String lrc) {
        return lrc != null && java.util.regex.Pattern
            .compile("\\[\\d+:\\d+(?:\\.\\d+)?\\]").matcher(lrc).find();
    }

    // 复制歌词（全部/所选，云端/模型通用）：默认纯文本，开开关带[mm:ss.xx]
    void copyLyrics(int from, int to, boolean all) {
        if (lyricTexts.isEmpty() || from < 0 || to < from) {
            android.widget.Toast.makeText(this, "暂无歌词可复制",
                android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        to = Math.min(to, lyricTexts.size() - 1);
        StringBuilder sb = new StringBuilder();
        for (int i = from; i <= to; i++) {
            if (sb.length() > 0) sb.append("\n");
            if (copyWithTs && lyricTimes.get(i) >= 0) sb.append(fmtLrcTs(lyricTimes.get(i)));
            sb.append(lyricTexts.get(i));
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("歌词", sb.toString()));
        android.widget.Toast.makeText(this, all
                ? "已复制全部歌词（" + (to - from + 1) + "行）"
                : "已复制所选" + (to - from + 1) + "行歌词",
            android.widget.Toast.LENGTH_SHORT).show();
    }

    // posMs = 播放位置+总偏移（调用方已加）；行时间<=posMs的最后一行高亮。
    // 例：行48000、延后0.5s(偏移-500)：pos47900→47400不高亮，pos48500→48000高亮；
    //     提前0.5s(偏移+500)：pos47500→48000高亮。
    void updateLyricHighlight(int posMs) {
        if (lyricTimes.isEmpty()) return;
        int idx = -1;
        for (int i = 0; i < lyricTimes.size(); i++) {
            long t = lyricTimes.get(i);
            if (t >= 0 && t <= posMs) idx = i;
            else if (t > posMs) break;
        }
        if (idx == lyricIndex) return;
        int old = lyricIndex;
        lyricIndex = idx;
        if (old >= 0) applyLyricLineStyle(old);
        if (idx >= 0) {
            applyLyricLineStyle(idx);
            TextView cur = lyricViews.get(idx);
            if (System.currentTimeMillis() < lyricManualUntil) return;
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

    // 播放控制键统一入口：没准备好/没歌/加载中都立刻给话，不点了像没点
    void onTogglePlay() {
        if (svc == null) { toast("播放器还没准备好，稍等一下"); return; }
        if (svc.playlist.isEmpty()) { toast("还没有歌，先添加文件或去在线版搜一首"); return; }
        if (svc.loading) { svc.cancelLoading(); toast("已取消加载"); refresh(); return; }
        svc.toggle(); refresh();
    }
    void onPrevNext(boolean next) {
        if (svc == null) { toast("播放器还没准备好，稍等一下"); return; }
        if (svc.playlist.isEmpty()) { toast("还没有歌，先添加文件或去在线版搜一首"); return; }
        if (next) svc.next(true); else svc.prev();
        refresh(); // 立刻高亮新行 + 显示加载中，不等异步回调
    }
    // 当前曲状态文案（加载/缓冲带百分比），行标签/状态行/底部条共用
    String playStateLabel() {
        if (svc == null || svc.current() == null) return "";
        if (svc.loading) return svc.bufferPercent > 0
            ? "加载中 " + svc.bufferPercent + "%" : "加载中…";
        if (svc.buffering) return svc.bufferPercent > 0
            ? "缓冲中 " + svc.bufferPercent + "%" : "缓冲中…";
        if (svc.error != null && !svc.playing) return "播不了";
        return svc.playing ? "播放中" : "已暂停";
    }

    // MP4 双模式界面：当前是视频文件才显示切换行；看视频=画面占唱片位，
    // 只听音乐=切回唱片界面。切换只挂/摘 Surface，进度与音频不中断。
    void updateVideoUi(PlaybackService.Track t) {
        if (videoBox == null) return;
        boolean isVideo = t != null && t.isVideoFile();
        videoModeRow.setVisibility(isVideo ? View.VISIBLE : View.GONE);
        boolean watch = isVideo && svc.videoWatchMode;
        videoBox.setVisibility(watch ? View.VISIBLE : View.GONE);
        disc.setVisibility(watch ? View.GONE : View.VISIBLE);
        if (isVideo) {
            styleSegBtn(watchBtn, svc.videoWatchMode);
            styleSegBtn(listenBtn, !svc.videoWatchMode);
            if (watch && svc.videoWidth > 0 && svc.videoHeight > 0) {
                int boxW = getResources().getDisplayMetrics().widthPixels - dp(44);
                int boxH = (int) ((long) boxW * svc.videoHeight / svc.videoWidth);
                boxH = Math.max(dp(160), Math.min(dp(430), boxH));
                LinearLayout.LayoutParams lp =
                    (LinearLayout.LayoutParams) videoBox.getLayoutParams();
                if (lp.height != boxH) { lp.height = boxH; videoBox.setLayoutParams(lp); }
            }
            // TextureView 已就绪但 Service 还没拿到 Surface 时补挂
            if (watch && videoView.isAvailable())
                svc.setVideoSurface(new Surface(videoView.getSurfaceTexture()));
        }
        // 看视频播放中保持屏幕常亮；只听/暂停恢复正常息屏（音频后台继续）
        if (watch && svc.playing)
            getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        else
            getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    void refresh() {
        if (svc == null) return;
        // 新播放错误 toast 一次（行上同时标原因）
        if (svc.error != null && svc.errorSeq != lastErrorSeqSeen) {
            lastErrorSeqSeen = svc.errorSeq;
            toast("这首播不了，原因看歌名下面，点开看全文");
        }
        PlaybackService.Track t = svc.current();
        updateVideoUi(t);
        ensureCover(t);
        ensureLyrics(t);
        updateTitleTexts();
        // 正在播就不显示错误（双保险，根因已在 Service 代次校验修掉）
        if (svc.error != null && !svc.playing && !svc.loading) {
            stateTv.setText(svc.error);
            stateTv.setTextColor(ERR);
        } else if (t == null) {
            stateTv.setText("");
        } else if (svc.loading) {
            stateTv.setText(t.isOnline()
                ? playStateLabel() + "（在线流经服务器解析，稍等一下）"
                : playStateLabel() + (t.isNcm() ? "（NCM 解密中）" : ""));
            stateTv.setTextColor(AMBER);
        } else if (svc.buffering) {
            stateTv.setText(playStateLabel() + "（网络慢，正在缓冲）");
            stateTv.setTextColor(AMBER);
        } else {
            stateTv.setText(svc.playing ? "播放中 · 切到后台也能继续" : "已暂停");
            stateTv.setTextColor(svc.playing ? AMBER : MUTED);
        }
        playBtn.setPlaying(svc.playing || svc.loading || svc.buffering);
        updatePlayerSaveBtn();
        updateOnlineRowStates();
        loopBtn.setText(svc.loopMode == 2 ? "↻ 单曲循环"
            : svc.loopMode == 1 ? "↻ 列表循环" : "→ 不循环");
        loopBtn.setTextColor(svc.loopMode == 0 ? MUTED : AMBER);
        loopBtn.setBackground(bg(CARD, 999, svc.loopMode == 0 ? LINE : AMBER_DIM, 1));
        if (xiaomiFxBtn != null) {
            boolean fxOn = svc.isXiaomiFx();
            xiaomiFxBtn.setText(fxOn ? "🎧 专属适配：开" : "🎧 专属适配：关");
            if (earphoneModelBtn != null)
                earphoneModelBtn.setText("型号：" + svc.earphoneModelName() + " ▾");
            xiaomiFxBtn.setTextColor(fxOn ? AMBER : MUTED);
            xiaomiFxBtn.setBackground(bg(fxOn ? Color.parseColor("#26200f") : CARD,
                999, fxOn ? AMBER_DIM : LINE, 1));
        }
        String localQ = localSearchInput == null ? ""
            : localSearchInput.getText().toString().trim().toLowerCase(Locale.ROOT);
        int shownCount = 0;
        for (PlaybackService.Track tr0 : svc.playlist) if (matchesLocal(tr0, localQ)) shownCount++;
        countTv.setText(svc.playlist.isEmpty() ? ""
            : localQ.isEmpty() ? "共 " + svc.playlist.size() + " 首"
            : "找到 " + shownCount + " / " + svc.playlist.size() + " 首");
        listBox.removeAllViews();
        if (svc.playlist.isEmpty()) {
            TextView empty = tv("还没有歌，点右上角「添加文件」选几首进来，.ncm 也能直接播；或切到在线版搜歌", 13.5f, MUTED, false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(16), dp(20), dp(16), dp(20));
            listBox.addView(empty);
        } else if (shownCount == 0) {
            TextView empty = tv("本地列表里没找到「" + localQ + "」，换个词或清空搜索", 13.5f, MUTED, false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(16), dp(20), dp(16), dp(20));
            listBox.addView(empty);
        }
        boolean firstRow = true;
        for (int i = 0; i < svc.playlist.size(); i++) {
            if (!matchesLocal(svc.playlist.get(i), localQ)) continue;
            final int idx = i;
            boolean cur = i == svc.index;
            if (!firstRow) {
                View div = new View(this);
                div.setBackgroundColor(LINE);
                LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(-1, 1);
                dlp.leftMargin = dp(56); dlp.rightMargin = dp(16);
                listBox.addView(div, dlp);
            }
            firstRow = false;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(dp(14), 0, dp(14), 0);
            if (cur) row.setBackground(bg(Color.parseColor("#26200f"), 12, 0, 0));
            PlaybackService.Track tr = svc.playlist.get(i);
            if (tr.isOnline() && tr.coverUrl != null && !tr.coverUrl.isEmpty()) {
                ImageView thumb = coverImage(10, false);
                ImageCache.loadInto(this, thumb, tr.coverUrl, dp(44));
                LinearLayout.LayoutParams thLp = new LinearLayout.LayoutParams(dp(44), dp(44));
                thLp.topMargin = dp(7); thLp.bottomMargin = dp(7);
                row.addView(thumb, thLp);
            } else {
                TextView mark = tv(cur ? "▂▄▆" : String.format(Locale.ROOT, "%02d", i + 1),
                    cur ? 11 : 13, cur ? AMBER : MUTED, cur);
                mark.setGravity(Gravity.CENTER);
                row.addView(mark, new LinearLayout.LayoutParams(dp(36), -2));
            }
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
            if (tr.badReason != null)
                subArtist = "已损坏：" + tr.badReason + " · 点这行删除/重新获取";
            else if (tr.playError != null && !(cur && svc.playing))
                subArtist = tr.playError;
            else if (tr.invalid) subArtist = "文件没了" + (subArtist != null ? " · " + subArtist : "");
            else if (tr.isOnline()) subArtist = "在线"
                + (subArtist != null ? " · " + subArtist : "")
                + (tr.album != null && !tr.album.isEmpty() ? " · " + tr.album : "");
            else if (tr.isVideoFile()) subArtist = "视频"
                + (subArtist != null ? " · " + subArtist : "");
            else if (tr.isAv3a) subArtist = "三维声" + (subArtist != null ? " · " + subArtist : "");
            else if (tr.isNcm()) subArtist = "NCM" + (subArtist != null ? " · " + subArtist : "");
            if (subArtist != null) {
                boolean isErr = tr.invalid || tr.playError != null || tr.badReason != null;
                TextView sub = tv(subArtist, 12, isErr ? ERR : MUTED, false);
                if (isErr) {
                    // 报错完整换行不截断，行高自适应；点报错看全文弹窗
                    sub.setLineSpacing(dp(2), 1f);
                    final String errFull = subArtist;
                    sub.setOnClickListener(v -> {
                        if (tr.badReason != null) showBadTrackDialog(idx, tr);
                        else showErrorDialog("报错全文", tr.title + "\n" + errFull);
                    });
                } else {
                    sub.setMaxLines(1);
                    sub.setEllipsize(TextUtils.TruncateAt.END);
                }
                nameBox.addView(sub);
            }
            row.addView(nameBox, new LinearLayout.LayoutParams(0, -2, 1f));
            if (cur) {
                String lbl = playStateLabel();
                TextView tag = tv(lbl, 11,
                    "播不了".equals(lbl) ? ERR : svc.playing || svc.loading ? AMBER : MUTED, false);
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
            row.setOnClickListener(v -> {
                if (svc == null) { toast("播放器还没准备好，稍等一下"); return; }
                if (tr.badReason != null) { showBadTrackDialog(idx, tr); return; }
                if (idx == svc.index && svc.loading) { toast("正在加载这首，稍等一下"); return; }
                if (idx == svc.index && svc.playing) { toast("正在播放这首"); return; }
                row.setBackground(bg(Color.parseColor("#26200f"), 12, AMBER, 1)); // 点击瞬间高亮
                svc.playAt(idx);
                refresh(); // 立刻显示加载中/错误，不等异步回调
            });
            row.setOnLongClickListener(v -> {
                if (svc != null) { svc.removeAt(idx); refresh(); }
                return true;
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
            row.setMinimumHeight(dp(58));
            row.setPadding(dp(14), dp(7), dp(14), dp(7));
            lp.leftMargin = dp(6); lp.rightMargin = dp(6);
            listBox.addView(row, lp);
        }
        updateSpin();
        updateProgress();
        updateBottomBar();
        if (queueBox != null && queueBox.getVisibility() == View.VISIBLE) refreshQueue();
    }

    boolean matchesLocal(PlaybackService.Track tr, String q) {
        if (q == null || q.isEmpty()) return true;
        String hay = ((tr.title == null ? "" : tr.title) + " "
            + (tr.artist == null ? "" : tr.artist) + " "
            + (tr.album == null ? "" : tr.album)).toLowerCase(Locale.ROOT);
        for (String w : q.split("\\s+")) if (!w.isEmpty() && !hay.contains(w)) return false;
        return true;
    }

    void updateProgress() {
        if (svc == null || seeking) return;
        int dur = svc.getDuration(), pos = svc.getPosition();
        seek.setProgress(dur > 0 ? pos * 1000 / dur : 0);
        if (barProgress != null) barProgress.setProgress(dur > 0 ? pos * 1000 / dur : 0);
        posTv.setText(fmtTime(pos));
        durTv.setText(fmtTime(dur));
        updateLyricHighlight((int) (pos + lyricTotalOffsetMs()));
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

    @Override public void onBackPressed() {
        if (queueBox != null && queueBox.getVisibility() == View.VISIBLE) {
            queueBox.setVisibility(View.GONE);
            return;
        }
        if (onlineMode && detailOpen) { closeDetail(); return; }
        if (onlineMode) { setOnlineMode(false); return; }
        super.onBackPressed();
    }

    @Override protected void onDestroy() {
        if (svc != null) svc.setVideoSurface(null);
        handler.removeCallbacks(searchDebounce);
        if (spin != null) spin.cancel();
        coverGen++;
        if (bound) { try { unbindService(conn); } catch (Exception ignored) {} }
        super.onDestroy();
    }

    // ================= 在线版（YouTube Music 经大阪后端） =================
    ScrollView detailScroll;
    String detailId = null, detailTitle = null;
    final List<String[]> detailStack = new ArrayList<>(); // {kind,id,title}
    final Runnable searchDebounce = () -> doSearch(false);

    static class Song {
        String videoId, title, artist, album, durationText, thumbnail;
        String artistBrowseId, albumBrowseId;
        boolean explicit;
        PlaybackService.Track toTrack() {
            return PlaybackService.Track.online(videoId, title, artist, album, thumbnail);
        }
        JSONObject toJson() {
            JSONObject o = new JSONObject();
            try {
                o.put("videoId", videoId); o.put("title", title);
                o.put("artist", artist); o.put("album", album);
                o.put("durationText", durationText); o.put("thumbnail", thumbnail);
                o.put("isExplicit", explicit);
                if (artistBrowseId != null) o.put("artistBrowseId", artistBrowseId);
                if (albumBrowseId != null) o.put("albumBrowseId", albumBrowseId);
            } catch (Exception ignored) {}
            return o;
        }
    }
    static class AlbumItem {
        String browseId, title, artist, year, type, thumbnail;
    }
    static class ArtistItem {
        String browseId, name, subscribers, thumbnail;
    }
    static class PlaylistItem {
        String playlistId, title, author, count, thumbnail;
    }

    static String thumbOf(JSONObject o) {
        if (o == null) return null;
        Object th = o.opt("thumbnail");
        if (th instanceof String && !((String) th).isEmpty()) return (String) th;
        if (th instanceof JSONObject) {
            String u = ((JSONObject) th).optString("url", "");
            if (!u.isEmpty()) return u;
        }
        JSONArray arr = o.optJSONArray("thumbnails");
        if (arr != null && arr.length() > 0) {
            JSONObject last = arr.optJSONObject(arr.length() - 1);
            if (last != null && !last.optString("url", "").isEmpty())
                return last.optString("url", "");
        }
        String cover = o.optString("cover", "");
        return cover.isEmpty() ? null : cover;
    }

    static Song parseSong(JSONObject o, String defArtist, String defAlbum, String defThumb) {
        if (o == null) return null;
        Song s = new Song();
        s.videoId = o.optString("videoId", "");
        if (s.videoId.isEmpty()) s.videoId = o.optString("id", "");
        if (s.videoId.isEmpty()) return null;
        s.title = o.optString("title", "未知歌曲");
        s.artist = o.optString("artist", "");
        if (s.artist.isEmpty()) s.artist = defArtist == null ? "" : defArtist;
        s.album = o.optString("album", "");
        if (s.album.isEmpty()) s.album = defAlbum == null ? "" : defAlbum;
        s.durationText = o.optString("durationText", "");
        if (s.durationText.isEmpty()) {
            int d = o.optInt("duration", 0);
            if (d > 0) s.durationText = fmtTime(d * 1000);
            else {
                String ds = o.optString("duration", "");
                if (ds.contains(":")) s.durationText = ds;
            }
        }
        s.thumbnail = thumbOf(o);
        if (s.thumbnail == null) s.thumbnail = defThumb;
        s.explicit = o.optBoolean("isExplicit", false)
            || "true".equalsIgnoreCase(o.optString("isExplicit", ""));
        s.artistBrowseId = firstNonEmpty(o.optString("artistBrowseId", ""),
            o.optString("artistId", ""));
        s.albumBrowseId = firstNonEmpty(o.optString("albumBrowseId", ""),
            o.optString("albumId", ""));
        return s;
    }

    static String firstNonEmpty(String a, String b) {
        if (a != null && !a.isEmpty()) return a;
        return b != null && !b.isEmpty() ? b : null;
    }

    static AlbumItem parseAlbum(JSONObject o) {
        if (o == null) return null;
        AlbumItem a = new AlbumItem();
        a.browseId = firstNonEmpty(o.optString("browseId", ""), o.optString("id", ""));
        if (a.browseId == null) return null;
        a.title = o.optString("title", "未知专辑");
        a.artist = o.optString("artist", "");
        a.year = o.optString("year", "");
        a.type = o.optString("type", "");
        a.thumbnail = thumbOf(o);
        return a;
    }

    static ArtistItem parseArtist(JSONObject o) {
        if (o == null) return null;
        ArtistItem a = new ArtistItem();
        a.browseId = firstNonEmpty(o.optString("browseId", ""), o.optString("id", ""));
        if (a.browseId == null) return null;
        a.name = firstNonEmpty(o.optString("name", ""), o.optString("title", "未知歌手"));
        a.subscribers = o.optString("subscribers", "");
        a.thumbnail = thumbOf(o);
        return a;
    }

    static PlaylistItem parsePlaylist(JSONObject o) {
        if (o == null) return null;
        PlaylistItem pl = new PlaylistItem();
        pl.playlistId = firstNonEmpty(o.optString("playlistId", ""),
            firstNonEmpty(o.optString("browseId", ""), o.optString("id", "")));
        if (pl.playlistId == null) return null;
        pl.title = o.optString("title", "未知歌单");
        pl.author = o.optString("author", "");
        pl.count = firstNonEmpty(o.optString("count", ""), o.optString("itemCount", ""));
        pl.thumbnail = thumbOf(o);
        return pl;
    }

    void toast(String s) {
        android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
    }

    void copyText(String s) {
        try {
            ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(ClipData.newPlainText("yousj", s));
            toast("已复制");
        } catch (Exception ignored) {}
    }

    /** 长报错全文弹窗：可滚动、可选中、带复制按钮。 */
    void showErrorDialog(String title, String msg) {
        String full = msg == null ? "" : msg;
        TextView t = tv(full, 14.5f, INK, false);
        t.setLineSpacing(dp(4), 1f);
        t.setTextIsSelectable(true);
        t.setPadding(dp(22), dp(16), dp(22), dp(8));
        android.widget.ScrollView sv = new android.widget.ScrollView(this);
        sv.addView(t);
        new AlertDialog.Builder(this)
            .setTitle(title)
            .setView(sv)
            .setPositiveButton("复制全文", (d, w) -> copyText(full))
            .setNegativeButton("关闭", null)
            .show();
    }

    ImageView coverImage(float radiusDp, boolean circle) {
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setBackground(bg(CARD2, circle ? 999 : radiusDp, LINE, 1));
        iv.setClipToOutline(true);
        final int r = dp(radiusDp);
        iv.setOutlineProvider(new ViewOutlineProvider() {
            @Override public void getOutline(View view, android.graphics.Outline outline) {
                if (circle) outline.setOval(0, 0, view.getWidth(), view.getHeight());
                else outline.setRoundRect(0, 0, view.getWidth(), view.getHeight(), r);
            }
        });
        return iv;
    }

    void styleModeSeg() {
        styleSegBtn(modeLocalBtn, !onlineMode);
        styleSegBtn(modeOnlineBtn, onlineMode);
    }

    void setOnlineMode(boolean online) {
        onlineMode = online;
        styleModeSeg();
        if (localScroll != null) localScroll.setVisibility(online ? View.GONE : View.VISIBLE);
        if (onlineBox != null) onlineBox.setVisibility(online ? View.VISIBLE : View.GONE);
        if (online && onlineResultsBox != null && onlineResultsBox.getChildCount() == 0
                && !detailOpen) showOnlineHome();
        updateBottomBar();
    }

    void buildOnlineUi(FrameLayout frame) {
        onlineBox = new LinearLayout(this);
        onlineBox.setOrientation(LinearLayout.VERTICAL);
        onlineBox.setBackgroundColor(BG);
        onlineBox.setPadding(dp(18), dp(20), dp(18), 0);
        onlineBox.setVisibility(View.GONE);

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
        brandBox.addView(tv("Yousj 播放器 · 在线版", 15, INK, true));
        brandBox.addView(tv(AppVersion.label(this) + " · 搜歌 / 歌手 / 专辑 / 歌单", 11, MUTED, false));
        head.addView(brandBox, new LinearLayout.LayoutParams(0, -2, 1f));
        Button backLocal = pillBtn("本地版", INK);
        backLocal.setOnClickListener(v -> setOnlineMode(false));
        head.addView(backLocal, new LinearLayout.LayoutParams(-2, dp(38)));
        onlineBox.addView(head);

        // 本地/在线分段（在线页顶部同样有，和本地页一致）
        LinearLayout modeSeg = new LinearLayout(this);
        modeSeg.setOrientation(LinearLayout.HORIZONTAL);
        modeSeg.setBackground(bg(CARD, 14, LINE, 1));
        modeSeg.setPadding(dp(4), dp(4), dp(4), dp(4));
        Button segLocal = segBtn("本地版");
        segLocal.setOnClickListener(v -> setOnlineMode(false));
        Button segOnline = segBtn("在线版");
        styleSegBtn(segLocal, false);
        styleSegBtn(segOnline, true);
        modeSeg.addView(segLocal, new LinearLayout.LayoutParams(0, dp(42), 1f));
        LinearLayout.LayoutParams segLp = new LinearLayout.LayoutParams(0, dp(42), 1f);
        segLp.leftMargin = dp(4);
        modeSeg.addView(segOnline, segLp);
        onlineBox.addView(modeSeg, mt(14));

        // 圆角搜索框 + 清除按钮
        LinearLayout searchRow = new LinearLayout(this);
        searchRow.setOrientation(LinearLayout.HORIZONTAL);
        searchRow.setGravity(Gravity.CENTER_VERTICAL);
        searchRow.setBackground(bg(CARD2, 999, LINE, 1));
        searchRow.setPadding(dp(6), 0, dp(6), 0);
        TextView magnifier = tv("⌕", 20, MUTED, false);
        magnifier.setPadding(dp(10), 0, 0, 0);
        searchRow.addView(magnifier);
        searchInput = new EditText(this);
        searchInput.setHint("搜索歌曲、歌手、专辑、歌单");
        searchInput.setHintTextColor(MUTED);
        searchInput.setTextColor(INK);
        searchInput.setTextSize(15);
        searchInput.setSingleLine(true);
        searchInput.setInputType(InputType.TYPE_CLASS_TEXT);
        searchInput.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        searchInput.setBackgroundColor(Color.TRANSPARENT);
        searchInput.setPadding(dp(8), dp(12), dp(4), dp(12));
        searchInput.setOnEditorActionListener((v, actionId, event) -> {
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                handler.removeCallbacks(searchDebounce);
                doSearch();
                return true;
            }
            return false;
        });
        searchInput.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void onTextChanged(CharSequence c, int a, int b, int d) {}
            @Override public void afterTextChanged(Editable e) {
                String q = e.toString().trim();
                searchClearBtn.setVisibility(q.isEmpty() ? View.GONE : View.VISIBLE);
                handler.removeCallbacks(searchDebounce);
                if (q.isEmpty()) {
                    searchGen++;
                    onlineQuery = "";
                    closeDetailAll();
                    showOnlineHome();
                } else {
                    handler.postDelayed(searchDebounce, 450); // 防抖
                }
            }
        });
        searchRow.addView(searchInput, new LinearLayout.LayoutParams(0, -2, 1f));
        searchClearBtn = tv("✕", 16, MUTED, false);
        searchClearBtn.setGravity(Gravity.CENTER);
        searchClearBtn.setPadding(dp(10), dp(8), dp(10), dp(8));
        searchClearBtn.setContentDescription("清除搜索");
        searchClearBtn.setVisibility(View.GONE);
        searchClearBtn.setOnClickListener(v -> searchInput.setText(""));
        searchRow.addView(searchClearBtn);
        onlineBox.addView(searchRow, mt(14));

        // 分类页签：综合 / 单曲 / 歌单 / 专辑 / 歌手
        LinearLayout cats = new LinearLayout(this);
        cats.setOrientation(LinearLayout.HORIZONTAL);
        String[][] catDefs = {{"综合", "all"}, {"单曲", "songs"}, {"歌单", "playlists"},
            {"专辑", "albums"}, {"歌手", "artists"}};
        for (String[] def : catDefs) {
            final String filter = def[1];
            Button b = segBtn(def[0]);
            b.setTextSize(14);
            b.setOnClickListener(v -> {
                onlineFilter = filter;
                styleCatBtns();
                closeDetailAll();
                if (!onlineQuery.isEmpty()) doSearch();
                else showOnlineHome();
            });
            catBtns.add(b);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(40), 1f);
            if (cats.getChildCount() > 0) lp.leftMargin = dp(4);
            cats.addView(b, lp);
        }
        styleCatBtns();
        onlineBox.addView(cats, mt(12));

        onlineProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        onlineProgress.setIndeterminate(true);
        onlineProgress.setIndeterminateTintList(
            android.content.res.ColorStateList.valueOf(AMBER));
        onlineProgress.setVisibility(View.GONE);
        onlineBox.addView(onlineProgress, mt(8));
        onlineStatusTv = tv("", 12.5f, MUTED, false);
        onlineBox.addView(onlineStatusTv, mt(6));

        ScrollView resultsScroll = new ScrollView(this);
        resultsScroll.setVerticalScrollBarEnabled(false);
        onlineResultsBox = new LinearLayout(this);
        onlineResultsBox.setOrientation(LinearLayout.VERTICAL);
        onlineResultsBox.setPadding(0, dp(6), 0, dp(110));
        resultsScroll.addView(onlineResultsBox, new ViewGroup.LayoutParams(-1, -2));
        onlineBox.addView(resultsScroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        detailScroll = new ScrollView(this);
        detailScroll.setVerticalScrollBarEnabled(false);
        detailScroll.setVisibility(View.GONE);
        detailBox = new LinearLayout(this);
        detailBox.setOrientation(LinearLayout.VERTICAL);
        detailBox.setPadding(0, dp(6), 0, dp(110));
        detailScroll.addView(detailBox, new ViewGroup.LayoutParams(-1, -2));
        onlineBox.addView(detailScroll, new LinearLayout.LayoutParams(-1, 0, 1f));

        frame.addView(onlineBox, new FrameLayout.LayoutParams(-1, -1));
    }

    void styleCatBtns() {
        String[] filters = {"all", "songs", "playlists", "albums", "artists"};
        for (int i = 0; i < catBtns.size() && i < filters.length; i++) {
            boolean sel = filters[i].equals(onlineFilter);
            Button b = catBtns.get(i);
            b.setBackground(bg(sel ? CARD2 : Color.TRANSPARENT, 999, sel ? AMBER_DIM : 0, sel ? 1 : 0));
            b.setTextColor(sel ? AMBER : MUTED);
            b.setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
    }

    // ---------- 搜索历史 / 收藏（SharedPreferences 持久化） ----------
    List<String> loadHistory() {
        List<String> out = new ArrayList<>();
        try {
            JSONArray arr = new JSONArray(getSharedPreferences("online_search", MODE_PRIVATE)
                .getString("history", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                String q = arr.optString(i, "");
                if (!q.isEmpty()) out.add(q);
            }
        } catch (Exception ignored) {}
        return out;
    }

    void saveHistory(String q) {
        List<String> h = loadHistory();
        h.remove(q);
        h.add(0, q);
        while (h.size() > 15) h.remove(h.size() - 1);
        JSONArray arr = new JSONArray();
        for (String x : h) arr.put(x);
        getSharedPreferences("online_search", MODE_PRIVATE).edit()
            .putString("history", arr.toString()).apply();
    }

    JSONArray loadFavoritesArray() {
        try {
            return new JSONArray(getSharedPreferences("online_favorites", MODE_PRIVATE)
                .getString("songs", "[]"));
        } catch (Exception e) { return new JSONArray(); }
    }

    boolean isFavorite(String videoId) {
        if (videoId == null) return false;
        JSONArray all = loadFavoritesArray();
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o != null && videoId.equals(o.optString("videoId", ""))) return true;
        }
        return false;
    }

    boolean toggleFavorite(Song s) {
        JSONArray all = loadFavoritesArray();
        JSONArray next = new JSONArray();
        boolean existed = false;
        for (int i = 0; i < all.length(); i++) {
            JSONObject o = all.optJSONObject(i);
            if (o == null) continue;
            if (s.videoId.equals(o.optString("videoId", ""))) { existed = true; continue; }
            next.put(o);
        }
        if (!existed) {
            // 新收藏放最前
            JSONArray withNew = new JSONArray();
            withNew.put(s.toJson());
            for (int i = 0; i < next.length(); i++) withNew.put(next.opt(i));
            next = withNew;
        }
        getSharedPreferences("online_favorites", MODE_PRIVATE).edit()
            .putString("songs", next.toString()).apply();
        return !existed;
    }

    List<Song> loadFavorites() {
        List<Song> out = new ArrayList<>();
        JSONArray all = loadFavoritesArray();
        for (int i = 0; i < all.length(); i++) {
            Song s = parseSong(all.optJSONObject(i), null, null, null);
            if (s != null) out.add(s);
        }
        return out;
    }

    TextView sectionHead(String s) {
        TextView t = tv(s, 16, INK, true);
        t.setPadding(0, dp(18), 0, dp(8));
        return t;
    }

    void showOnlineHome() {
        if (onlineResultsBox == null) return;
        onlineStatusTv.setText("");
        onlineProgress.setVisibility(View.GONE);
        onlineResultsBox.removeAllViews();
        List<String> history = loadHistory();
        if (!history.isEmpty()) {
            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);
            head.addView(sectionHead("搜索历史"),
                new LinearLayout.LayoutParams(0, -2, 1f));
            TextView clear = tv("清空", 13, MUTED, false);
            clear.setPadding(dp(10), dp(14), dp(2), dp(6));
            clear.setOnClickListener(v -> {
                getSharedPreferences("online_search", MODE_PRIVATE).edit()
                    .remove("history").apply();
                showOnlineHome();
            });
            head.addView(clear);
            onlineResultsBox.addView(head);
            for (String q : history) {
                final String query = q;
                LinearLayout row = new LinearLayout(this);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER_VERTICAL);
                row.setPadding(dp(6), dp(11), dp(6), dp(11));
                row.addView(tv("◷", 15, MUTED, false));
                TextView qt = tv(query, 15, INK, false);
                qt.setPadding(dp(12), 0, 0, 0);
                qt.setMaxLines(1);
                qt.setEllipsize(TextUtils.TruncateAt.END);
                row.addView(qt, new LinearLayout.LayoutParams(0, -2, 1f));
                row.setOnClickListener(v -> {
                    searchInput.setText(query);
                    searchInput.setSelection(query.length());
                    handler.removeCallbacks(searchDebounce);
                    doSearch();
                });
                onlineResultsBox.addView(row);
            }
        }
        List<Song> favs = loadFavorites();
        if (!favs.isEmpty()) {
            onlineResultsBox.addView(sectionHead("我的收藏"));
            for (Song s : favs) onlineResultsBox.addView(songRow(s, ""));
        }
        if (history.isEmpty() && favs.isEmpty()) {
            TextView hint = tv("搜一首歌开始听。在线歌曲会进统一播放队列，"
                + "点底部播放条回播放器看歌词", 14, MUTED, false);
            hint.setGravity(Gravity.CENTER);
            hint.setLineSpacing(dp(4), 1f);
            hint.setPadding(dp(20), dp(48), dp(20), dp(20));
            onlineResultsBox.addView(hint);
        }
    }

    JSONObject fetchJson(String url) throws Exception {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(url).openConnection();
            c.setConnectTimeout(15000);
            c.setReadTimeout(45000);
            c.setRequestProperty("User-Agent", AppVersion.userAgent(this));
            int code = c.getResponseCode();
            String body = new String(readAll(code >= 200 && code < 300
                ? c.getInputStream() : c.getErrorStream()), StandardCharsets.UTF_8);
            if (code < 200 || code >= 300)
                throw new Exception("服务器返回 " + code + "，稍后再试");
            JSONObject o = new JSONObject(body);
            if (o.has("ok") && !o.optBoolean("ok", true)) {
                String msg = firstNonEmpty(o.optString("error", ""),
                    o.optString("message", ""));
                throw new Exception(msg != null ? msg : "服务器没查到结果");
            }
            return o;
        } finally { if (c != null) c.disconnect(); }
    }

    static String enc(String s) {
        try { return URLEncoder.encode(s, "UTF-8").replace("+", "%20"); }
        catch (Exception e) { return s; }
    }

    void doSearch() { doSearch(true); }

    void doSearch(boolean recordHistory) {
        if (searchInput == null) return;
        String q = searchInput.getText().toString().trim();
        if (q.isEmpty()) { showOnlineHome(); return; }
        onlineQuery = q;
        if (recordHistory) saveHistory(q);
        closeDetailAll();
        final int gen = ++searchGen;
        final String filter = onlineFilter;
        onlineProgress.setVisibility(View.VISIBLE);
        onlineStatusTv.setText("正在搜「" + q + "」…");
        onlineResultsBox.removeAllViews();
        new Thread(() -> {
            JSONObject result = null;
            String err = null;
            try {
                result = fetchJson(MainActivity.API_BASE + "/ytmusic/search?q=" + enc(q)
                    + "&filter=" + filter);
            } catch (Exception e) {
                err = e.getMessage() != null ? e.getMessage() : "搜索失败，检查网络再试";
            }
            final JSONObject fr = result;
            final String fe = err;
            runOnUiThread(() -> {
                if (gen != searchGen) return; // 已有更新的搜索，旧结果丢弃
                onlineProgress.setVisibility(View.GONE);
                if (fe != null) {
                    onlineStatusTv.setText("");
                    showOnlineMessage("搜索失败：" + fe, true);
                } else {
                    renderSearch(fr, q, filter);
                }
            });
        }).start();
    }

    void showOnlineMessage(String msg, boolean retry) {
        onlineResultsBox.removeAllViews();
        TextView t = tv(msg, 14, MUTED, false);
        t.setGravity(Gravity.CENTER);
        t.setLineSpacing(dp(4), 1f);
        t.setPadding(dp(20), dp(48), dp(20), dp(12));
        t.setOnClickListener(v -> { if (msg.length() > 24) showErrorDialog("全文", msg); });
        onlineResultsBox.addView(t);
        if (retry) {
            Button b = pillBtn("重试", AMBER);
            b.setOnClickListener(v -> doSearch());
            LinearLayout wrap = new LinearLayout(this);
            wrap.setGravity(Gravity.CENTER);
            wrap.addView(b, new LinearLayout.LayoutParams(-2, dp(40)));
            onlineResultsBox.addView(wrap);
        }
    }

    List<Song> parseSongs(JSONArray arr, String defArtist, String defAlbum, String defThumb) {
        List<Song> out = new ArrayList<>();
        if (arr == null) return out;
        for (int i = 0; i < arr.length(); i++) {
            Song s = parseSong(arr.optJSONObject(i), defArtist, defAlbum, defThumb);
            if (s != null) out.add(s);
        }
        return out;
    }

    void renderSearch(JSONObject o, String q, String filter) {
        onlineResultsBox.removeAllViews();
        List<Song> songs = parseSongs(o.optJSONArray("songs"), null, null, null);
        List<AlbumItem> albums = new ArrayList<>();
        JSONArray aa = o.optJSONArray("albums");
        if (aa != null) for (int i = 0; i < aa.length(); i++) {
            AlbumItem a = parseAlbum(aa.optJSONObject(i));
            if (a != null) albums.add(a);
        }
        List<ArtistItem> artists = new ArrayList<>();
        JSONArray ar = o.optJSONArray("artists");
        if (ar != null) for (int i = 0; i < ar.length(); i++) {
            ArtistItem a = parseArtist(ar.optJSONObject(i));
            if (a != null) artists.add(a);
        }
        List<PlaylistItem> playlists = new ArrayList<>();
        JSONArray pa = o.optJSONArray("playlists");
        if (pa != null) for (int i = 0; i < pa.length(); i++) {
            PlaylistItem pl = parsePlaylist(pa.optJSONObject(i));
            if (pl != null) playlists.add(pl);
        }
        boolean any = !songs.isEmpty() || !albums.isEmpty()
            || !artists.isEmpty() || !playlists.isEmpty();
        if (!any) {
            onlineStatusTv.setText("");
            showOnlineMessage("没找到和「" + q + "」相关的结果，换个词试试", false);
            return;
        }
        onlineStatusTv.setText("「" + q + "」的结果");
        // 综合页顺序：歌手 → 专辑 → 歌单 → 单曲；单分类只显示该类
        if (("all".equals(filter) || "artists".equals(filter)) && !artists.isEmpty()) {
            if ("all".equals(filter)) onlineResultsBox.addView(sectionHead("歌手"));
            for (ArtistItem a : artists) onlineResultsBox.addView(artistRow(a));
        }
        if (("all".equals(filter) || "albums".equals(filter)) && !albums.isEmpty()) {
            if ("all".equals(filter)) onlineResultsBox.addView(sectionHead("专辑"));
            for (AlbumItem a : albums) onlineResultsBox.addView(albumRow(a));
        }
        if (("all".equals(filter) || "playlists".equals(filter)) && !playlists.isEmpty()) {
            if ("all".equals(filter)) onlineResultsBox.addView(sectionHead("歌单"));
            for (PlaylistItem pl : playlists) onlineResultsBox.addView(playlistRow(pl));
        }
        if (("all".equals(filter) || "songs".equals(filter)) && !songs.isEmpty()) {
            if ("all".equals(filter)) onlineResultsBox.addView(sectionHead("单曲"));
            for (Song s : songs) onlineResultsBox.addView(songRow(s, q));
        }
    }

    CharSequence highlight(String text, String q) {
        if (text == null) return "";
        if (q == null || q.trim().isEmpty()) return text;
        SpannableString sp = new SpannableString(text);
        String lower = text.toLowerCase(Locale.ROOT);
        for (String w : q.trim().toLowerCase(Locale.ROOT).split("\\s+")) {
            if (w.isEmpty()) continue;
            int from = 0;
            while (true) {
                int i = lower.indexOf(w, from);
                if (i < 0) break;
                sp.setSpan(new ForegroundColorSpan(AMBER), i, i + w.length(),
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                sp.setSpan(new StyleSpan(Typeface.BOLD), i, i + w.length(),
                    Spannable.SPAN_EXCLUSIVE_EXCLUSIVE);
                from = i + w.length();
            }
        }
        return sp;
    }

    LinearLayout baseRow() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(dp(6), dp(8), dp(6), dp(8));
        return row;
    }

    LinearLayout textsBox() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(12), 0, dp(6), 0);
        return box;
    }

    TextView oneLine(CharSequence s, float size, int color, boolean bold) {
        TextView t = tv("", size, color, bold);
        t.setText(s);
        t.setMaxLines(1);
        t.setEllipsize(TextUtils.TruncateAt.END);
        return t;
    }

    View songRow(final Song s, String q) {
        LinearLayout row = baseRow();
        ImageView cover = coverImage(10, false);
        ImageCache.loadInto(this, cover, s.thumbnail, dp(52));
        row.addView(cover, new LinearLayout.LayoutParams(dp(52), dp(52)));
        LinearLayout texts = textsBox();
        texts.addView(oneLine(highlight(s.title, q), 15.5f, INK, false));
        // 真实标签行：E（explicit）/ 时长，只显示后端给了的
        StringBuilder tag = new StringBuilder();
        if (s.explicit) tag.append("E");
        if (s.durationText != null && !s.durationText.isEmpty()) {
            if (tag.length() > 0) tag.append(" · ");
            tag.append(s.durationText);
        }
        if (tag.length() > 0) {
            TextView tagTv = tv(tag.toString(), 11, AMBER, true);
            tagTv.setPadding(0, dp(2), 0, 0);
            texts.addView(tagTv);
        }
        String sub = (s.artist == null ? "" : s.artist)
            + (s.album != null && !s.album.isEmpty() ? " - " + s.album : "");
        if (!sub.trim().isEmpty()) {
            TextView subTv = oneLine(sub, 12.5f, MUTED, false);
            subTv.setPadding(0, dp(2), 0, 0);
            texts.addView(subTv);
        }
        // 播放状态标签（加载中/播放中/播不了原因），由 updateOnlineRowStates 刷
        TextView stateTag = tv("", 11.5f, AMBER, true);
        stateTag.setPadding(0, dp(2), 0, 0);
        stateTag.setVisibility(View.GONE);
        texts.addView(stateTag);
        registerRowView(songStateTvs, s.videoId, stateTag);
        row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
        // 保存到本地：⬇ -> 下载中 42%（点取消）-> 已保存（点播本地版）/ 重试
        final TextView save = tv("⬇", 18, MUTED, false);
        save.setGravity(Gravity.CENTER);
        save.setPadding(dp(6), dp(8), dp(4), dp(8));
        save.setContentDescription("保存到本地");
        save.setOnClickListener(v -> onSaveSongClicked(s));
        registerRowView(songSaveTvs, s.videoId, save);
        applySaveBtnText(save, s.videoId);
        row.addView(save);
        final TextView heart = tv(isFavorite(s.videoId) ? "♥" : "♡", 20,
            isFavorite(s.videoId) ? AMBER : MUTED, false);
        heart.setGravity(Gravity.CENTER);
        heart.setPadding(dp(8), dp(8), dp(4), dp(8));
        heart.setContentDescription("收藏");
        heart.setOnClickListener(v -> {
            boolean fav = toggleFavorite(s);
            heart.setText(fav ? "♥" : "♡");
            heart.setTextColor(fav ? AMBER : MUTED);
            toast(fav ? "已收藏" : "已取消收藏");
        });
        row.addView(heart);
        TextView add = tv("＋", 20, MUTED, false);
        add.setGravity(Gravity.CENTER);
        add.setPadding(dp(6), dp(8), dp(4), dp(8));
        add.setContentDescription("加入队列");
        add.setOnClickListener(v -> addSongToQueue(s, false));
        row.addView(add);
        TextView more = tv("⋯", 20, MUTED, true);
        more.setGravity(Gravity.CENTER);
        more.setPadding(dp(6), dp(8), dp(4), dp(8));
        more.setContentDescription("更多");
        more.setOnClickListener(v -> showSongMenu(s));
        row.addView(more);
        row.setOnClickListener(v -> {
            row.setBackground(bg(Color.parseColor("#26200f"), 12, AMBER, 1)); // 点击瞬间高亮
            playSong(s);
        });
        return row;
    }

    View artistRow(final ArtistItem a) {
        LinearLayout row = baseRow();
        ImageView avatar = coverImage(999, true);
        ImageCache.loadInto(this, avatar, a.thumbnail, dp(56));
        row.addView(avatar, new LinearLayout.LayoutParams(dp(56), dp(56)));
        LinearLayout texts = textsBox();
        texts.addView(oneLine(a.name, 16, INK, true));
        String sub = "歌手" + (a.subscribers != null && !a.subscribers.isEmpty()
            ? " · " + a.subscribers : "");
        TextView subTv = oneLine(sub, 12.5f, MUTED, false);
        subTv.setPadding(0, dp(3), 0, 0);
        texts.addView(subTv);
        row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
        row.addView(tv("›", 22, MUTED, false));
        row.setOnClickListener(v -> openArtist(a.browseId, a.name));
        return row;
    }

    View albumRow(final AlbumItem a) {
        LinearLayout row = baseRow();
        ImageView cover = coverImage(10, false);
        ImageCache.loadInto(this, cover, a.thumbnail, dp(56));
        row.addView(cover, new LinearLayout.LayoutParams(dp(56), dp(56)));
        LinearLayout texts = textsBox();
        texts.addView(oneLine(a.title, 15.5f, INK, false));
        StringBuilder sub = new StringBuilder();
        if (a.artist != null && !a.artist.isEmpty()) sub.append(a.artist);
        if (a.year != null && !a.year.isEmpty()) {
            if (sub.length() > 0) sub.append(" · ");
            sub.append(a.year);
        }
        if (a.type != null && !a.type.isEmpty()) {
            if (sub.length() > 0) sub.append(" · ");
            sub.append(a.type);
        }
        if (sub.length() > 0) {
            TextView subTv = oneLine(sub.toString(), 12.5f, MUTED, false);
            subTv.setPadding(0, dp(3), 0, 0);
            texts.addView(subTv);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
        row.addView(tv("›", 22, MUTED, false));
        row.setOnClickListener(v -> openAlbum(a.browseId, a.title));
        return row;
    }

    View playlistRow(final PlaylistItem pl) {
        LinearLayout row = baseRow();
        ImageView cover = coverImage(10, false);
        ImageCache.loadInto(this, cover, pl.thumbnail, dp(56));
        row.addView(cover, new LinearLayout.LayoutParams(dp(56), dp(56)));
        LinearLayout texts = textsBox();
        texts.addView(oneLine(pl.title, 15.5f, INK, false));
        StringBuilder sub = new StringBuilder();
        if (pl.author != null && !pl.author.isEmpty()) sub.append(pl.author);
        if (pl.count != null && !pl.count.isEmpty()) {
            if (sub.length() > 0) sub.append(" · ");
            sub.append(pl.count).append(" 首");
        }
        if (sub.length() > 0) {
            TextView subTv = oneLine(sub.toString(), 12.5f, MUTED, false);
            subTv.setPadding(0, dp(3), 0, 0);
            texts.addView(subTv);
        }
        row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
        row.addView(tv("›", 22, MUTED, false));
        row.setOnClickListener(v -> openPlaylist(pl.playlistId, pl.title));
        return row;
    }

    void playSong(Song s) {
        if (svc == null) { toast("播放器还没准备好，稍等一下"); return; }
        PlaybackService.Track cur = svc.current();
        if (cur != null && cur.isOnline() && s.videoId.equals(cur.videoId)) {
            if (svc.loading) { toast("正在加载这首，稍等一下"); return; }
            if (svc.playing) { toast("正在播放这首"); return; }
        }
        svc.enqueue(s.toTrack(), true, false);
        if (!onlineQuery.isEmpty()) saveHistory(onlineQuery);
        toast("加载中：" + s.title + "（在线流解析稍等）");
        refresh(); // 行上立刻标加载中，出声变播放中，失败 toast+行上标原因
    }

    void addSongToQueue(Song s, boolean playNext) {
        if (svc == null) { toast("播放器还没准备好，稍等一下"); return; }
        int exist = -1;
        for (int i = 0; i < svc.playlist.size(); i++) {
            PlaybackService.Track e = svc.playlist.get(i);
            if (e.isOnline() && s.videoId.equals(e.videoId)) { exist = i; break; }
        }
        int at = svc.enqueue(s.toTrack(), false, playNext);
        toast(exist >= 0 && !playNext
            ? "已在队列第 " + (at + 1) + " 首：" + s.title
            : playNext ? "下一首播放：" + s.title : "已加入队列（第 " + (at + 1) + " 首）：" + s.title);
        refresh();
    }

    void showSongMenu(final Song s) {
        List<String> items = new ArrayList<>();
        items.add("立即播放");
        items.add("下一首播放");
        items.add("加入队列");
        items.add(saveMenuLabel(s.videoId));
        items.add(isFavorite(s.videoId) ? "取消收藏" : "收藏");
        if (s.artistBrowseId != null) items.add("看歌手");
        if (s.albumBrowseId != null) items.add("看专辑");
        new AlertDialog.Builder(this)
            .setTitle(s.title)
            .setItems(items.toArray(new String[0]), (d, which) -> {
                String item = items.get(which);
                if ("立即播放".equals(item)) playSong(s);
                else if ("下一首播放".equals(item)) addSongToQueue(s, true);
                else if ("加入队列".equals(item)) addSongToQueue(s, false);
                else if (item.startsWith("保存到本地") || item.startsWith("下载中")
                        || item.startsWith("已保存") || item.startsWith("保存失败")) onSaveSongClicked(s);
                else if ("收藏".equals(item) || "取消收藏".equals(item)) {
                    toast(toggleFavorite(s) ? "已收藏" : "已取消收藏");
                    if (onlineQuery.isEmpty() && !detailOpen) showOnlineHome();
                } else if ("看歌手".equals(item)) openArtist(s.artistBrowseId, s.artist);
                else if ("看专辑".equals(item)) openAlbum(s.albumBrowseId, s.album);
            })
            .show();
    }


    // ================= 在线歌曲保存到本地 =================
    // 从大阪 /ytmusic/stream/<videoId> 下载音频到 Download/Yousj音乐转换器，
    // 进度实时刷在行内按钮/播放页按钮上，可取消，失败可重试，存好加入本地队列。
    static class DlState {
        static final int IDLE = 0, DOWNLOADING = 1, SAVED = 2, FAILED = 3;
        int status = IDLE;
        int pct = -1; long bytes = 0, total = -1;
        String error = null; Uri uri = null;
        Song song = null;
        volatile boolean cancel = false;
        volatile HttpURLConnection conn = null;
    }
    final java.util.Map<String, DlState> downloads = new java.util.HashMap<>();

    DlState dlState(String videoId) {
        DlState d = downloads.get(videoId);
        if (d == null) { d = new DlState(); downloads.put(videoId, d); }
        return d;
    }

    void registerRowView(java.util.Map<String, java.util.List<TextView>> map,
                         String videoId, TextView tv) {
        if (videoId == null) return;
        java.util.List<TextView> list = map.get(videoId);
        if (list == null) { list = new ArrayList<>(); map.put(videoId, list); }
        list.add(tv);
    }

    String saveBtnLabel(DlState d) {
        if (d == null) return "⬇";
        switch (d.status) {
            case DlState.DOWNLOADING:
                return d.pct >= 0 ? "下载中 " + d.pct + "% ✕"
                    : "下载中 " + MainActivity.humanSize(d.bytes) + " ✕";
            case DlState.SAVED: return "已保存";
            case DlState.FAILED: return "重试";
            default: return "⬇";
        }
    }
    String saveMenuLabel(String videoId) {
        DlState d = downloads.get(videoId);
        if (d == null) return "保存到本地";
        switch (d.status) {
            case DlState.DOWNLOADING: return saveBtnLabel(d).replace(" ✕", "") + "（点取消）";
            case DlState.SAVED: return "已保存到本地（播放本地版）";
            case DlState.FAILED: return "保存失败，点重试";
            default: return "保存到本地";
        }
    }
    void applySaveBtnText(TextView tv, String videoId) {
        DlState d = downloads.get(videoId);
        tv.setText(saveBtnLabel(d));
        tv.setTextSize(d != null && d.status == DlState.DOWNLOADING ? 12 : 18);
        tv.setTextColor(d == null ? MUTED
            : d.status == DlState.SAVED ? AMBER
            : d.status == DlState.FAILED ? ERR
            : d.status == DlState.DOWNLOADING ? AMBER : MUTED);
    }
    // 进度/状态变化时刷所有还挂在界面上的同歌按钮 + 播放页按钮
    void updateSaveUi(String videoId) {
        java.util.List<TextView> list = songSaveTvs.get(videoId);
        if (list != null) {
            for (TextView tv : list) applySaveBtnText(tv, videoId);
            while (list.size() > 12) list.remove(0); // 旧搜索结果的行标签防无限堆积
        }
        updatePlayerSaveBtn();
    }
    void updatePlayerSaveBtn() {
        if (playerSaveBtn == null) return;
        PlaybackService.Track t = svc != null ? svc.current() : null;
        if (t != null && t.extractedFromVideo) {
            playerSaveBtn.setVisibility(View.VISIBLE);
            playerSaveBtn.setText("⬇ 保存到本地");
            playerSaveBtn.setTextColor(AMBER);
            return;
        }
        String vid = t == null ? null : t.isOnline() ? t.videoId : t.sourceVideoId;
        if (vid == null) { playerSaveBtn.setVisibility(View.GONE); return; }
        playerSaveBtn.setVisibility(View.VISIBLE);
        DlState d = downloads.get(vid);
        if (d != null && d.status == DlState.DOWNLOADING) {
            playerSaveBtn.setText(d.pct >= 0 ? "下载中 " + d.pct + "%（点取消）"
                : "下载中 " + MainActivity.humanSize(d.bytes) + "（点取消）");
            playerSaveBtn.setTextColor(AMBER);
        } else if (d != null && d.status == DlState.SAVED) {
            playerSaveBtn.setText("✓ 已保存到本地");
            playerSaveBtn.setTextColor(AMBER);
        } else if (d != null && d.status == DlState.FAILED) {
            playerSaveBtn.setText("保存失败，点重试");
            playerSaveBtn.setTextColor(ERR);
        } else {
            playerSaveBtn.setText("⬇ 保存到本地");
            playerSaveBtn.setTextColor(AMBER);
        }
    }
    // 在线行状态标签：当前曲标加载/播放/缓冲/播不了原因，其余清掉
    void updateOnlineRowStates() {
        PlaybackService.Track cur = svc != null ? svc.current() : null;
        for (java.util.Map.Entry<String, java.util.List<TextView>> e : songStateTvs.entrySet()) {
            boolean isCur = cur != null && cur.isOnline() && e.getKey().equals(cur.videoId);
            String lbl = null; int color = AMBER;
            if (isCur) {
                if (svc.loading || svc.buffering || svc.playing) lbl = playStateLabel();
                else if (svc.error != null) { lbl = svc.error; color = ERR; }
            }
            for (TextView tv : e.getValue()) {
                if (lbl == null) tv.setVisibility(View.GONE);
                else {
                    tv.setText(lbl); tv.setTextColor(color);
                    tv.setVisibility(View.VISIBLE);
                }
            }
            while (e.getValue().size() > 12) e.getValue().remove(0);
        }
    }

    void onPlayerSaveClicked() {
        PlaybackService.Track t = svc != null ? svc.current() : null;
        if (t == null) { toast("还没有选歌"); return; }
        if (t.extractedFromVideo) { saveExtractedToLocal(t); return; }
        if (!t.isOnline()) {
            toast(t.sourceVideoId != null ? "这首已经保存到本地了" : "本地歌曲不用再保存");
            return;
        }
        Song s = new Song();
        s.videoId = t.videoId; s.title = t.title; s.artist = t.artist;
        s.album = t.album; s.thumbnail = t.coverUrl;
        onSaveSongClicked(s);
    }

    // 视频提取的音频保存到 Download/Yousj音乐转换器，同名覆盖
    void saveExtractedToLocal(PlaybackService.Track t) {
        new Thread(() -> {
            try {
                File src = new File(t.uri.getPath());
                String name = src.getName();
                String ext = name.contains(".")
                    ? name.substring(name.lastIndexOf('.') + 1).toLowerCase(java.util.Locale.ROOT)
                    : "m4a";
                String mime = "mp3".equals(ext) ? "audio/mpeg"
                    : "ogg".equals(ext) ? "audio/ogg" : "audio/mp4";
                android.content.ContentResolver cr = getContentResolver();
                String rel = android.os.Environment.DIRECTORY_DOWNLOADS + "/Yousj音乐转换器";
                // 同名旧文件先删，保证覆盖不生成副本
                try (Cursor c = cr.query(
                        android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                        new String[]{android.provider.MediaStore.Downloads._ID},
                        android.provider.MediaStore.Downloads.DISPLAY_NAME + "=? AND "
                            + android.provider.MediaStore.Downloads.RELATIVE_PATH + "=?",
                        new String[]{name, rel + "/"}, null)) {
                    if (c != null) while (c.moveToNext()) {
                        cr.delete(Uri.withAppendedPath(
                            android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            String.valueOf(c.getLong(0))), null, null);
                    }
                } catch (Exception ignored) {}
                ContentValues cv = new ContentValues();
                cv.put(android.provider.MediaStore.Downloads.DISPLAY_NAME, name);
                cv.put(android.provider.MediaStore.Downloads.MIME_TYPE, mime);
                cv.put(android.provider.MediaStore.Downloads.RELATIVE_PATH, rel);
                Uri dest = cr.insert(
                    android.provider.MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
                if (dest == null) throw new Exception("创建文件失败");
                try (java.io.InputStream in = new java.io.FileInputStream(src);
                     java.io.OutputStream os = cr.openOutputStream(dest)) {
                    byte[] buf = new byte[262144]; int n;
                    while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                }
                runOnUiThread(() -> toast("已保存到 Download/Yousj音乐转换器/" + name));
            } catch (Exception e) {
                runOnUiThread(() -> toast("保存失败：" + e.getMessage()));
            }
        }).start();
    }

    // 已损坏的本地歌：点行给一键删除文件 / 重新获取（在线来源）/ 只移出列表
    void showBadTrackDialog(final int idx, final PlaybackService.Track tr) {
        java.util.List<String> items = new ArrayList<>();
        items.add("删除这个坏文件");
        if (tr.sourceVideoId != null && !tr.sourceVideoId.isEmpty())
            items.add("重新获取（在线重新保存）");
        items.add("只从列表去掉（文件还在）");
        new android.app.AlertDialog.Builder(this)
            .setTitle("这首已损坏")
            .setMessage(tr.title + "\n" + tr.badReason)
            .setItems(items.toArray(new String[0]), (dlg, which) -> {
                String pick = items.get(which);
                if (pick.startsWith("删除")) {
                    new Thread(() -> {
                        boolean deleted = false;
                        try {
                            if ("file".equals(tr.uri.getScheme()))
                                deleted = new File(tr.uri.getPath()).delete();
                            else deleted = getContentResolver().delete(tr.uri, null, null) > 0;
                        } catch (Exception ignored) {}
                        final boolean okDel = deleted;
                        runOnUiThread(() -> {
                            if (svc != null) svc.removeAt(idx);
                            toast(okDel ? "坏文件已删除" : "文件删不掉，已从列表去掉");
                            refresh();
                        });
                    }).start();
                } else if (pick.startsWith("重新获取")) {
                    Song s = new Song();
                    s.videoId = tr.sourceVideoId;
                    s.title = splitTitle(tr.title)[0];
                    s.artist = tr.artist;
                    s.album = tr.album;
                    s.thumbnail = tr.coverUrl;
                    // 先删坏文件再重新保存，保存完验证通过才进列表
                    new Thread(() -> {
                        try {
                            if ("file".equals(tr.uri.getScheme()))
                                new File(tr.uri.getPath()).delete();
                            else getContentResolver().delete(tr.uri, null, null);
                        } catch (Exception ignored) {}
                    }).start();
                    if (svc != null) svc.removeAt(idx);
                    DlState d = dlState(s.videoId);
                    d.status = DlState.IDLE; d.uri = null;
                    startSaveSong(s, d);
                    refresh();
                } else {
                    if (svc != null) svc.removeAt(idx);
                    toast("已从播放列表去掉（文件还在）");
                    refresh();
                }
            })
            .setNeutralButton("复制报错", (dlg, which) ->
                copyText(tr.title + "\n已损坏：" + tr.badReason))
            .setNegativeButton("取消", null)
            .show();
    }

    void onSaveSongClicked(Song s) {
        if (s == null || s.videoId == null || s.videoId.isEmpty()) return;
        DlState d = dlState(s.videoId);
        if (d.status == DlState.DOWNLOADING) {
            d.cancel = true;
            HttpURLConnection c = d.conn;
            if (c != null) new Thread(c::disconnect).start();
            toast("正在取消下载：" + s.title);
            return;
        }
        if (d.status == DlState.SAVED && d.uri != null) {
            if (svc == null) { toast("已保存到本地，播放器准备好后在本地版列表里播"); return; }
            PlaybackService.Track local = savedLocalTrack(s, d.uri);
            svc.enqueue(local, true, false);
            toast("已保存到本地，播放本地版：" + s.title);
            refresh();
            return;
        }
        startSaveSong(s, d);
    }

    PlaybackService.Track savedLocalTrack(Song s, Uri uri) {
        PlaybackService.Track t = new PlaybackService.Track(uri, s.title, s.artist);
        t.album = s.album; t.coverUrl = s.thumbnail; t.sourceVideoId = s.videoId;
        return t;
    }

    /** "4:44" / "1:02:03" -> 毫秒，解析不出返回 0（不做时长判定）。 */
    static long parseDurationTextMs(String t) {
        if (t == null) return 0;
        try {
            String[] parts = t.trim().split(":");
            long sec = 0;
            for (String part : parts) sec = sec * 60 + Long.parseLong(part.trim());
            return sec * 1000;
        } catch (Exception e) { return 0; }
    }

    void startSaveSong(final Song s, final DlState d) {
        d.status = DlState.DOWNLOADING;
        d.pct = -1; d.bytes = 0; d.total = -1; d.error = null;
        d.cancel = false; d.song = s;
        updateSaveUi(s.videoId); // 点击瞬间按钮变下载中
        toast("开始下载到本地：" + s.title);
        new Thread(() -> {
            Uri outUri = null;
            try {
                // 保存后验证：先下到临时文件验好坏（moov/faststart/时长/解码器），
                // 坏了自动重新下载一次，验过才写入输出文件夹，不留播不了的文件
                File tmp = null; String ext = "m4a";
                for (int attempt = 0; attempt < 2; attempt++) {
                    Object[] got = downloadSongTemp(s, d);
                    tmp = (File) got[0]; ext = (String) got[1];
                    AudioCheck.Result chk = AudioCheck.checkFile(tmp, "m4a".equals(ext),
                        parseDurationTextMs(s.durationText));
                    if (chk.ok) break;
                    tmp.delete(); tmp = null;
                    if (attempt == 1)
                        throw new Exception("保存的音频验证没通过，已删掉坏文件：" + chk.reason);
                    runOnUiThread(() -> toast("保存的音频是坏的，自动重新下载：" + s.title));
                }
                if (d.cancel) { if (tmp != null) tmp.delete(); throw new Exception("已取消"); }
                String base = MainActivity.safeName(
                    (s.artist != null && !s.artist.isEmpty() ? s.artist + " - " : "") + s.title);
                if (base.isEmpty()) base = "song-" + s.videoId;
                String fileName = base + "." + ext;
                outUri = writeToOutputDir(tmp, fileName);
                tmp.delete();
                // 写入输出文件夹后回读再验一遍
                AudioCheck.Result post = AudioCheck.checkUri(this, outUri, fileName,
                    parseDurationTextMs(s.durationText));
                if (!post.ok) {
                    try {
                        if ("file".equals(outUri.getScheme()))
                            new java.io.File(outUri.getPath()).delete();
                        else getContentResolver().delete(outUri, null, null);
                    } catch (Exception ignored) {}
                    outUri = null;
                    throw new Exception("保存后验证没通过，已删掉坏副本：" + post.reason);
                }
                d.status = DlState.SAVED; d.uri = outUri; d.pct = 100;
                persistSavedSong(s, outUri);
                final Uri savedUri = outUri;
                runOnUiThread(() -> {
                    updateSaveUi(s.videoId);
                    if (svc != null) svc.enqueue(savedLocalTrack(s, savedUri), false, false);
                    toast("已保存到本地（已验证可播）：" + s.title);
                    refresh();
                });
            } catch (Exception e) {
                if (outUri != null) {
                    try {
                        if ("file".equals(outUri.getScheme()))
                            new java.io.File(outUri.getPath()).delete();
                        else getContentResolver().delete(outUri, null, null);
                    } catch (Exception ignored) {}
                }
                boolean cancelled = d.cancel;
                d.status = cancelled ? DlState.IDLE : DlState.FAILED;
                d.error = e.getMessage() == null ? "网络问题" : e.getMessage();
                runOnUiThread(() -> {
                    updateSaveUi(s.videoId);
                    if (cancelled) toast("已取消下载：" + s.title);
                    else showErrorDialog("保存失败", s.title + "\n" + d.error
                        + "\n点保存按钮上的「重试」再试");
                });
            } finally {
                d.conn = null;
            }
        }).start();
    }

    // 下载在线音频到临时文件，返回 {File, ext}；进度刷在保存按钮上
    Object[] downloadSongTemp(final Song s, final DlState d) throws Exception {
        // 保存走 meta=1：后端把标题/歌手/专辑/1080 高清封面嵌进 m4a
        String url = MainActivity.API_BASE + "/ytmusic/stream/" + Uri.encode(s.videoId)
            + "?meta=1&title=" + Uri.encode(s.title == null ? "" : s.title)
            + "&artist=" + Uri.encode(s.artist == null ? "" : s.artist)
            + "&album=" + Uri.encode(s.album == null ? "" : s.album)
            + "&cover=" + Uri.encode(s.thumbnail == null ? "" : s.thumbnail);
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        d.conn = conn;
        conn.setConnectTimeout(20000);
        conn.setReadTimeout(60000);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", AppVersion.userAgent(this));
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300)
            throw new Exception("服务器返回 " + code + "，这首可能暂时下不了");
        d.total = conn.getContentLengthLong();
        String ext = extFromResponse(conn);
        File dir = new File(getCacheDir(), "online-save");
        if (!dir.exists()) dir.mkdirs();
        File tmp = new File(dir, System.nanoTime() + "." + ext);
        d.bytes = 0; d.pct = -1;
        try (InputStream is = conn.getInputStream();
             OutputStream out = new java.io.FileOutputStream(tmp)) {
            byte[] buf = new byte[65536]; int n;
            long lastAt = 0; int lastPct = -1;
            while ((n = is.read(buf)) > 0) {
                if (d.cancel) throw new Exception("已取消");
                out.write(buf, 0, n);
                d.bytes += n;
                d.pct = d.total > 0 ? (int) Math.min(100, d.bytes * 100 / d.total) : -1;
                long now = System.currentTimeMillis();
                if (d.pct != lastPct || now - lastAt >= 200) {
                    lastPct = d.pct; lastAt = now;
                    runOnUiThread(() -> updateSaveUi(s.videoId));
                }
            }
            out.flush();
        } catch (Exception e) {
            tmp.delete();
            throw e;
        }
        if (d.cancel) { tmp.delete(); throw new Exception("已取消"); }
        if (d.bytes == 0) { tmp.delete(); throw new Exception("下到的是空文件，服务器没给音频"); }
        return new Object[]{tmp, ext};
    }

    // 写入输出文件夹：与 NCM 转换/分轨保存同一口径——用户选过输出文件夹就写那里，
    // 没选过默认 Download/Yousj音乐转换器
    Uri writeToOutputDir(File tmp, String fileName) throws Exception {
        String savedTree = getSharedPreferences("ncm", MODE_PRIVATE)
            .getString("out_tree_uri", null);
        if (savedTree != null) {
            Uri tree = Uri.parse(savedTree);
            if ("file".equals(tree.getScheme())) {
                File dir = new File(tree.getPath());
                if (!dir.exists()) dir.mkdirs();
                File f = new File(dir, fileName);
                try (InputStream is = new java.io.FileInputStream(tmp);
                     OutputStream os = new java.io.FileOutputStream(f)) {
                    byte[] buf = new byte[65536]; int n;
                    while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                }
                return Uri.fromFile(f);
            }
            String rootId = android.provider.DocumentsContract.getTreeDocumentId(tree);
            Uri rootDoc = android.provider.DocumentsContract
                .buildDocumentUriUsingTree(tree, rootId);
            // 重复保存同名覆盖：先删同名旧文件，防生成「歌名 (1)」副本
            try {
                Uri children = android.provider.DocumentsContract
                    .buildChildDocumentsUriUsingTree(tree, rootId);
                try (android.database.Cursor c = getContentResolver().query(children,
                        new String[]{android.provider.DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                            android.provider.DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                        null, null, null)) {
                    if (c != null) while (c.moveToNext()) {
                        if (fileName.equals(c.getString(1))) {
                            Uri old = android.provider.DocumentsContract
                                .buildDocumentUriUsingTree(tree, c.getString(0));
                            try { android.provider.DocumentsContract
                                .deleteDocument(getContentResolver(), old); }
                            catch (Exception ignored) {}
                        }
                    }
                }
            } catch (Exception ignored) {}
            Uri created = android.provider.DocumentsContract.createDocument(
                getContentResolver(), rootDoc, MainActivity.mimeOf(fileName), fileName);
            if (created == null) throw new Exception("在输出文件夹建不了文件");
            try (OutputStream os = getContentResolver().openOutputStream(created);
                 InputStream is = new java.io.FileInputStream(tmp)) {
                if (os == null) throw new Exception("写不进输出文件夹");
                byte[] buf = new byte[65536]; int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            }
            return created;
        }
        if (Build.VERSION.SDK_INT >= 29) {
            // 重复保存同名覆盖：先删同名旧文件，防「歌名 (1)」副本
            try {
                getContentResolver().delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    MediaStore.Downloads.DISPLAY_NAME + "=? AND "
                        + MediaStore.Downloads.RELATIVE_PATH + " LIKE ?",
                    new String[]{fileName,
                        Environment.DIRECTORY_DOWNLOADS + "/Yousj音乐转换器%"});
            } catch (Exception ignored) {}
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.DISPLAY_NAME, fileName);
            cv.put(MediaStore.Downloads.MIME_TYPE, MainActivity.mimeOf(fileName));
            cv.put(MediaStore.Downloads.RELATIVE_PATH,
                Environment.DIRECTORY_DOWNLOADS + "/Yousj音乐转换器");
            cv.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = getContentResolver().insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new Exception("建不了保存文件");
            try (OutputStream os = getContentResolver().openOutputStream(uri);
                 InputStream is = new java.io.FileInputStream(tmp)) {
                if (os == null) throw new Exception("写不进保存目录");
                byte[] buf = new byte[65536]; int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            }
            cv.clear(); cv.put(MediaStore.Downloads.IS_PENDING, 0);
            getContentResolver().update(uri, cv, null, null);
            return uri;
        }
        File dir = getExternalFilesDir(Environment.DIRECTORY_MUSIC);
        if (dir == null) dir = getFilesDir();
        if (!dir.exists()) dir.mkdirs();
        File f = new File(dir, fileName);
        try (InputStream is = new java.io.FileInputStream(tmp);
             OutputStream os = new java.io.FileOutputStream(f)) {
            byte[] buf = new byte[65536]; int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
        }
        return Uri.fromFile(f);
    }

    static String extFromResponse(HttpURLConnection conn) {
        String disp = conn.getHeaderField("Content-Disposition");
        if (disp != null) {
            java.util.regex.Matcher m = java.util.regex.Pattern
                .compile("filename[^=]*=([^;]+)").matcher(disp);
            if (m.find()) {
                String fn = Uri.decode(m.group(1).trim()
                    .replace("UTF-8''", "").replace("\"", "").trim());
                String ext = MainActivity.extOf(fn);
                if (!ext.isEmpty() && ext.length() <= 5) return ext;
            }
        }
        String ct = conn.getContentType();
        if (ct != null) {
            ct = ct.toLowerCase(Locale.ROOT);
            if (ct.contains("mpeg") || ct.contains("mp3")) return "mp3";
            if (ct.contains("flac")) return "flac";
            if (ct.contains("webm")) return "webm";
            if (ct.contains("opus")) return "opus";
            if (ct.contains("ogg")) return "ogg";
            if (ct.contains("wav")) return "wav";
            if (ct.contains("mp4") || ct.contains("m4a") || ct.contains("aac")) return "m4a";
        }
        return "m4a";
    }

    void persistSavedSong(Song s, Uri uri) {
        try {
            JSONObject all = new JSONObject(getSharedPreferences("online_saved", MODE_PRIVATE)
                .getString("songs", "{}"));
            JSONObject o = s.toJson();
            o.put("uri", uri.toString());
            all.put(s.videoId, o);
            getSharedPreferences("online_saved", MODE_PRIVATE).edit()
                .putString("songs", all.toString()).apply();
        } catch (Exception ignored) {}
    }
    void loadSavedSongs() {
        try {
            JSONObject all = new JSONObject(getSharedPreferences("online_saved", MODE_PRIVATE)
                .getString("songs", "{}"));
            java.util.Iterator<String> keys = all.keys();
            while (keys.hasNext()) {
                String vid = keys.next();
                JSONObject o = all.optJSONObject(vid);
                if (o == null) continue;
                String u = o.optString("uri", "");
                if (u.isEmpty()) continue;
                DlState d = dlState(vid);
                d.status = DlState.SAVED;
                d.uri = Uri.parse(u);
                d.song = parseSong(o, null, null, null);
            }
        } catch (Exception ignored) {}
    }

    // ---------- 歌手 / 专辑 / 歌单详情页 ----------
    void pushDetailIfNested() {
        if (detailOpen && detailKind != null && detailId != null)
            detailStack.add(new String[]{detailKind, detailId, detailTitle});
    }

    void closeDetail() {
        if (!detailStack.isEmpty()) {
            String[] prev = detailStack.remove(detailStack.size() - 1);
            detailOpen = false; detailKind = null; detailId = null;
            if ("artist".equals(prev[0])) openArtist(prev[1], prev[2]);
            else if ("album".equals(prev[0])) openAlbum(prev[1], prev[2]);
            else openPlaylist(prev[1], prev[2]);
            return;
        }
        closeDetailAll();
    }

    void closeDetailAll() {
        detailOpen = false;
        detailKind = null;
        detailId = null;
        detailStack.clear();
        if (detailScroll != null) detailScroll.setVisibility(View.GONE);
        if (onlineResultsBox != null && onlineResultsBox.getParent() instanceof View)
            ((View) onlineResultsBox.getParent()).setVisibility(View.VISIBLE);
    }

    void openDetailShell(String kind, String title) {
        detailOpen = true;
        detailKind = kind;
        if (onlineResultsBox != null && onlineResultsBox.getParent() instanceof View)
            ((View) onlineResultsBox.getParent()).setVisibility(View.GONE);
        detailScroll.setVisibility(View.VISIBLE);
        detailScroll.scrollTo(0, 0);
        detailBox.removeAllViews();
        LinearLayout back = new LinearLayout(this);
        back.setOrientation(LinearLayout.HORIZONTAL);
        back.setGravity(Gravity.CENTER_VERTICAL);
        back.setPadding(0, dp(8), 0, dp(8));
        back.addView(tv("‹ 返回", 15, AMBER, true));
        TextView t = oneLine(title == null ? "" : title, 15, MUTED, false);
        t.setPadding(dp(14), 0, 0, 0);
        back.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
        back.setOnClickListener(v -> closeDetail());
        detailBox.addView(back);
        TextView loading = tv("正在加载…", 14, MUTED, false);
        loading.setGravity(Gravity.CENTER);
        loading.setPadding(0, dp(40), 0, dp(40));
        detailBox.addView(loading);
    }

    void detailError(String msg, Runnable retry) {
        // 保留返回行，替换加载区
        while (detailBox.getChildCount() > 1) detailBox.removeViewAt(1);
        TextView t = tv(msg, 14, MUTED, false);
        t.setGravity(Gravity.CENTER);
        t.setLineSpacing(dp(4), 1f);
        t.setPadding(dp(20), dp(40), dp(20), dp(12));
        t.setOnClickListener(v -> { if (msg.length() > 24) showErrorDialog("全文", msg); });
        detailBox.addView(t);
        Button b = pillBtn("重试", AMBER);
        b.setOnClickListener(v -> retry.run());
        LinearLayout wrap = new LinearLayout(this);
        wrap.setGravity(Gravity.CENTER);
        wrap.addView(b, new LinearLayout.LayoutParams(-2, dp(40)));
        detailBox.addView(wrap);
    }

    LinearLayout detailHeader(String thumb, boolean circle, String title,
                              String meta, String desc) {
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(0, dp(10), 0, dp(6));
        ImageView cover = coverImage(14, circle);
        ImageCache.loadInto(this, cover, thumb, dp(96));
        head.addView(cover, new LinearLayout.LayoutParams(dp(96), dp(96)));
        LinearLayout texts = textsBox();
        TextView titleTv2 = tv(title == null ? "" : title, 20, INK, true);
        titleTv2.setMaxLines(2);
        titleTv2.setEllipsize(TextUtils.TruncateAt.END);
        texts.addView(titleTv2);
        if (meta != null && !meta.isEmpty()) {
            TextView m = tv(meta, 13, MUTED, false);
            m.setPadding(0, dp(5), 0, 0);
            texts.addView(m);
        }
        head.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
        LinearLayout wrap = new LinearLayout(this);
        wrap.setOrientation(LinearLayout.VERTICAL);
        wrap.addView(head);
        if (desc != null && !desc.trim().isEmpty()) {
            TextView d = tv(desc.trim(), 13, MUTED, false);
            d.setLineSpacing(dp(3), 1f);
            d.setMaxLines(4);
            d.setEllipsize(TextUtils.TruncateAt.END);
            d.setPadding(0, dp(8), 0, 0);
            wrap.addView(d);
        }
        return wrap;
    }

    Button playAllBtn(final List<Song> songs) {
        Button b = pillBtn("▶ 播放全部（" + songs.size() + " 首）", BG);
        b.setBackground(bg(AMBER, 999, 0, 0));
        b.setOnClickListener(v -> {
            if (svc == null) { toast("播放器还没准备好，稍等一下"); return; }
            List<PlaybackService.Track> tracks = new ArrayList<>();
            for (Song s : songs) tracks.add(s.toTrack());
            svc.enqueueAllPlayFirst(tracks);
            toast("加载中：" + songs.get(0).title + "（共 " + songs.size() + " 首已入队）");
            refresh();
        });
        return b;
    }

    void openArtist(final String browseId, String name) {
        if (browseId == null || browseId.isEmpty()) return;
        pushDetailIfNested();
        detailId = browseId; detailTitle = name;
        openDetailShell("artist", name);
        new Thread(() -> {
            JSONObject o = null;
            String err = null;
            try {
                o = fetchJson(MainActivity.API_BASE + "/ytmusic/artist/" + enc(browseId));
            } catch (Exception e) {
                err = e.getMessage() != null ? e.getMessage() : "加载歌手失败";
            }
            final JSONObject fo = o;
            final String fe = err;
            runOnUiThread(() -> {
                if (!detailOpen || !"artist".equals(detailKind) || !browseId.equals(detailId)) return;
                if (fe != null) { detailError("加载失败：" + fe, () -> openArtist(browseId, name)); return; }
                while (detailBox.getChildCount() > 1) detailBox.removeViewAt(1);
                String artistName = firstNonEmpty(fo.optString("name", ""), name);
                String meta = fo.optString("subscribers", "");
                detailBox.addView(detailHeader(thumbOf(fo), true, artistName,
                    meta.isEmpty() ? "歌手" : meta, fo.optString("description", "")));
                List<Song> songs = parseSongs(fo.optJSONArray("songs"),
                    artistName, null, thumbOf(fo));
                if (!songs.isEmpty()) {
                    LinearLayout btnWrap = new LinearLayout(this);
                    btnWrap.setPadding(0, dp(12), 0, 0);
                    btnWrap.addView(playAllBtn(songs),
                        new LinearLayout.LayoutParams(-2, dp(42)));
                    detailBox.addView(btnWrap);
                    detailBox.addView(sectionHead("热门单曲"));
                    for (Song s : songs) detailBox.addView(songRow(s, ""));
                }
                JSONArray aa = fo.optJSONArray("albums");
                List<AlbumItem> albums = new ArrayList<>();
                if (aa != null) for (int i = 0; i < aa.length(); i++) {
                    AlbumItem a = parseAlbum(aa.optJSONObject(i));
                    if (a != null) {
                        if (a.artist == null || a.artist.isEmpty()) a.artist = artistName;
                        albums.add(a);
                    }
                }
                if (!albums.isEmpty()) {
                    detailBox.addView(sectionHead("专辑"));
                    for (AlbumItem a : albums) detailBox.addView(albumRow(a));
                }
                if (songs.isEmpty() && albums.isEmpty()) {
                    TextView empty = tv("这位歌手暂时没有可显示的歌曲", 14, MUTED, false);
                    empty.setGravity(Gravity.CENTER);
                    empty.setPadding(0, dp(32), 0, dp(32));
                    detailBox.addView(empty);
                }
            });
        }).start();
    }

    void openAlbum(final String browseId, String title) {
        if (browseId == null || browseId.isEmpty()) return;
        pushDetailIfNested();
        detailId = browseId; detailTitle = title;
        openDetailShell("album", title);
        new Thread(() -> {
            JSONObject o = null;
            String err = null;
            try {
                o = fetchJson(MainActivity.API_BASE + "/ytmusic/album/" + enc(browseId));
            } catch (Exception e) {
                err = e.getMessage() != null ? e.getMessage() : "加载专辑失败";
            }
            final JSONObject fo = o;
            final String fe = err;
            runOnUiThread(() -> {
                if (!detailOpen || !"album".equals(detailKind) || !browseId.equals(detailId)) return;
                if (fe != null) { detailError("加载失败：" + fe, () -> openAlbum(browseId, title)); return; }
                while (detailBox.getChildCount() > 1) detailBox.removeViewAt(1);
                String albumTitle = firstNonEmpty(fo.optString("title", ""), title);
                String artist = fo.optString("artist", "");
                String year = fo.optString("year", "");
                String meta = artist + (!year.isEmpty()
                    ? (artist.isEmpty() ? "" : " · ") + year : "");
                detailBox.addView(detailHeader(thumbOf(fo), false, albumTitle, meta, null));
                List<Song> tracks = parseSongs(fo.optJSONArray("tracks"),
                    artist, albumTitle, thumbOf(fo));
                if (!tracks.isEmpty()) {
                    LinearLayout btnWrap = new LinearLayout(this);
                    btnWrap.setPadding(0, dp(12), 0, 0);
                    btnWrap.addView(playAllBtn(tracks),
                        new LinearLayout.LayoutParams(-2, dp(42)));
                    detailBox.addView(btnWrap);
                    detailBox.addView(sectionHead("曲目"));
                    for (Song s : tracks) detailBox.addView(songRow(s, ""));
                } else {
                    TextView empty = tv("这张专辑暂时没有可显示的曲目", 14, MUTED, false);
                    empty.setGravity(Gravity.CENTER);
                    empty.setPadding(0, dp(32), 0, dp(32));
                    detailBox.addView(empty);
                }
            });
        }).start();
    }

    void openPlaylist(final String playlistId, String title) {
        if (playlistId == null || playlistId.isEmpty()) return;
        pushDetailIfNested();
        detailId = playlistId; detailTitle = title;
        openDetailShell("playlist", title);
        new Thread(() -> {
            JSONObject o = null;
            String err = null;
            try {
                o = fetchJson(MainActivity.API_BASE + "/ytmusic/playlist/" + enc(playlistId));
            } catch (Exception e) {
                err = e.getMessage() != null ? e.getMessage() : "加载歌单失败";
            }
            final JSONObject fo = o;
            final String fe = err;
            runOnUiThread(() -> {
                if (!detailOpen || !"playlist".equals(detailKind) || !playlistId.equals(detailId)) return;
                if (fe != null) { detailError("加载失败：" + fe, () -> openPlaylist(playlistId, title)); return; }
                while (detailBox.getChildCount() > 1) detailBox.removeViewAt(1);
                String plTitle = firstNonEmpty(fo.optString("title", ""), title);
                detailBox.addView(detailHeader(thumbOf(fo), false, plTitle,
                    fo.optString("author", ""), null));
                List<Song> tracks = parseSongs(fo.optJSONArray("tracks"),
                    null, null, thumbOf(fo));
                if (!tracks.isEmpty()) {
                    LinearLayout btnWrap = new LinearLayout(this);
                    btnWrap.setPadding(0, dp(12), 0, 0);
                    btnWrap.addView(playAllBtn(tracks),
                        new LinearLayout.LayoutParams(-2, dp(42)));
                    detailBox.addView(btnWrap);
                    detailBox.addView(sectionHead("歌曲"));
                    for (Song s : tracks) detailBox.addView(songRow(s, ""));
                } else {
                    TextView empty = tv("这个歌单暂时没有可显示的歌曲", 14, MUTED, false);
                    empty.setGravity(Gravity.CENTER);
                    empty.setPadding(0, dp(32), 0, dp(32));
                    detailBox.addView(empty);
                }
            });
        }).start();
    }

    // ---------- 底部悬浮播放条（本地/在线都常驻）+ 队列面板 ----------
    void buildBottomBar(FrameLayout frame) {
        bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.VERTICAL);
        bottomBar.setBackground(bg(Color.parseColor("#262114"), 18, AMBER_DIM, 1));
        bottomBar.setPadding(dp(12), dp(8), dp(12), dp(10));
        bottomBar.setElevation(dp(8));
        barProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        barProgress.setMax(1000);
        barProgress.setProgressTintList(android.content.res.ColorStateList.valueOf(AMBER));
        barProgress.setProgressBackgroundTintList(
            android.content.res.ColorStateList.valueOf(LINE));
        bottomBar.addView(barProgress, new LinearLayout.LayoutParams(-1, dp(3)));
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(8), 0, 0);
        barCover = coverImage(10, false);
        row.addView(barCover, new LinearLayout.LayoutParams(dp(48), dp(48)));
        LinearLayout texts = textsBox();
        barTitle = oneLine("还没选歌", 15, INK, true);
        barArtist = oneLine("点这里回播放器", 12.5f, MUTED, false);
        barArtist.setPadding(0, dp(2), 0, 0);
        texts.addView(barTitle);
        texts.addView(barArtist);
        row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
        barPlayBtn = tv("▶", 18, BG, true);
        barPlayBtn.setGravity(Gravity.CENTER);
        GradientDrawable playBg = new GradientDrawable();
        playBg.setShape(GradientDrawable.OVAL);
        playBg.setColor(AMBER);
        barPlayBtn.setBackground(playBg);
        barPlayBtn.setContentDescription("播放或暂停");
        barPlayBtn.setOnClickListener(v -> onTogglePlay());
        row.addView(barPlayBtn, new LinearLayout.LayoutParams(dp(46), dp(46)));
        TextView queueBtn = tv("☰", 20, INK, false);
        queueBtn.setGravity(Gravity.CENTER);
        queueBtn.setPadding(dp(12), dp(8), dp(4), dp(8));
        queueBtn.setContentDescription("播放队列");
        queueBtn.setOnClickListener(v -> {
            refreshQueue();
            queueBox.setVisibility(View.VISIBLE);
        });
        row.addView(queueBtn);
        bottomBar.addView(row);
        // 点播放条展开回播放器主体（本地版顶部）
        bottomBar.setOnClickListener(v -> {
            setOnlineMode(false);
            if (localScroll != null) localScroll.smoothScrollTo(0, 0);
        });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(-1, -2);
        lp.gravity = Gravity.BOTTOM;
        lp.leftMargin = dp(14); lp.rightMargin = dp(14); lp.bottomMargin = dp(14);
        frame.addView(bottomBar, lp);
    }

    void updateBottomBar() {
        if (bottomBar == null) return;
        PlaybackService.Track t = svc != null ? svc.current() : null;
        if (t == null) {
            barTitle.setText("还没选歌");
            barArtist.setText(onlineMode ? "搜一首歌开始听" : "添加文件或切到在线版搜歌");
            barPlayBtn.setText("▶");
            if (barCoverKey != null) { barCoverKey = null; barCover.setImageBitmap(null); }
            return;
        }
        String[] parts = splitTitle(t.title);
        barTitle.setText(t.isOnline() ? t.title
            : (parts[0].isEmpty() ? t.title : parts[0]));
        String artist = t.artist != null && !t.artist.isEmpty() ? t.artist : parts[1];
        String stateLbl = playStateLabel();
        barArtist.setText((artist != null && !artist.isEmpty() ? artist : "未知歌手")
            + (t.isOnline() ? " · 在线" : "")
            + (svc.loading || svc.buffering || "播不了".equals(stateLbl)
                ? " · " + stateLbl : ""));
        barArtist.setTextColor("播不了".equals(stateLbl) ? ERR : MUTED);
        barPlayBtn.setText(svc.loading ? "…" : svc.playing || svc.buffering ? "❚❚" : "▶");
        if (barProgress != null) barProgress.setIndeterminate(svc.loading);
        String key = trackKey(t);
        if (!key.equals(barCoverKey)) {
            barCoverKey = key;
            if (t.isOnline()) {
                ImageCache.loadInto(this, barCover, t.coverUrl, dp(48));
            } else {
                barCover.setTag(null);
                barCover.setImageBitmap(null);
                // 本地歌用唱片同源封面逻辑的轻量版：只取内嵌图/NCM 元信息图
                final String k = key;
                new Thread(() -> {
                    Bitmap bmp = null;
                    try {
                        if (t.isNcm()) {
                            InputStream in = "file".equals(t.uri.getScheme())
                                ? new FileInputStream(new File(t.uri.getPath()))
                                : getContentResolver().openInputStream(t.uri);
                            if (in != null) {
                                ByteArrayOutputStream out = new ByteArrayOutputStream();
                                byte[] buf = new byte[65536];
                                int n;
                                while ((n = in.read(buf)) > 0) {
                                    out.write(buf, 0, n);
                                    if (out.size() >= 4 * 1024 * 1024) break;
                                }
                                in.close();
                                MainActivity.Ncm.Meta m =
                                    MainActivity.Ncm.parseMeta(out.toByteArray());
                                if (m != null && m.cover != null)
                                    bmp = ImageCache.decodeDownsampled(m.cover, dp(96));
                            }
                        } else {
                            MediaMetadataRetriever mmr = new MediaMetadataRetriever();
                            try {
                                mmr.setDataSource(PlayerActivity.this, t.uri);
                                byte[] pic = mmr.getEmbeddedPicture();
                                if (pic != null)
                                    bmp = ImageCache.decodeDownsampled(pic, dp(96));
                                if (bmp == null) {
                                    AudioTags.Meta am = readTagsFallback(t.uri);
                                    if (am != null && am.cover != null)
                                        bmp = ImageCache.decodeDownsampled(am.cover, dp(96));
                                }
                            } finally { try { mmr.release(); } catch (Exception ignored) {} }
                        }
                    } catch (Exception ignored) {}
                    final Bitmap fb = bmp;
                    runOnUiThread(() -> {
                        if (k.equals(barCoverKey) && fb != null)
                            barCover.setImageBitmap(fb);
                    });
                }).start();
            }
        }
    }

    void buildQueueUi(FrameLayout frame) {
        queueBox = new LinearLayout(this);
        queueBox.setOrientation(LinearLayout.VERTICAL);
        queueBox.setBackgroundColor(Color.parseColor("#e6131209"));
        queueBox.setPadding(dp(18), dp(20), dp(18), dp(110));
        queueBox.setVisibility(View.GONE);
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.addView(tv("播放队列", 18, INK, true),
            new LinearLayout.LayoutParams(0, -2, 1f));
        TextView close = tv("✕", 20, MUTED, false);
        close.setPadding(dp(12), dp(8), dp(4), dp(8));
        close.setContentDescription("关闭队列");
        close.setOnClickListener(v -> queueBox.setVisibility(View.GONE));
        head.addView(close);
        queueBox.addView(head);
        TextView hint = tv("本地和在线歌曲在同一个队列里，播完自动下一首。点歌切换，✕ 移出队列（不删文件）",
            12.5f, MUTED, false);
        hint.setLineSpacing(dp(3), 1f);
        hint.setPadding(0, dp(6), 0, dp(10));
        queueBox.addView(hint);
        ScrollView scroll = new ScrollView(this);
        scroll.setVerticalScrollBarEnabled(false);
        queueListBox = new LinearLayout(this);
        queueListBox.setOrientation(LinearLayout.VERTICAL);
        queueListBox.setBackground(bg(CARD, 18, LINE, 1));
        queueListBox.setPadding(0, dp(6), 0, dp(6));
        scroll.addView(queueListBox, new ViewGroup.LayoutParams(-1, -2));
        queueBox.addView(scroll, new LinearLayout.LayoutParams(-1, 0, 1f));
        frame.addView(queueBox, new FrameLayout.LayoutParams(-1, -1));
    }

    void refreshQueue() {
        if (queueListBox == null || svc == null) return;
        queueListBox.removeAllViews();
        if (svc.playlist.isEmpty()) {
            TextView empty = tv("队列是空的，去在线版搜歌或本地添加文件", 14, MUTED, false);
            empty.setGravity(Gravity.CENTER);
            empty.setPadding(dp(16), dp(24), dp(16), dp(24));
            queueListBox.addView(empty);
            return;
        }
        for (int i = 0; i < svc.playlist.size(); i++) {
            final int idx = i;
            PlaybackService.Track tr = svc.playlist.get(i);
            boolean cur = i == svc.index;
            LinearLayout row = baseRow();
            if (cur) row.setBackground(bg(Color.parseColor("#26200f"), 12, 0, 0));
            if (tr.isOnline() && tr.coverUrl != null && !tr.coverUrl.isEmpty()) {
                ImageView thumb = coverImage(8, false);
                ImageCache.loadInto(this, thumb, tr.coverUrl, dp(44));
                row.addView(thumb, new LinearLayout.LayoutParams(dp(44), dp(44)));
            } else {
                TextView mark = tv(cur ? "▂▄▆" : String.format(Locale.ROOT, "%02d", i + 1),
                    cur ? 11 : 13, cur ? AMBER : MUTED, cur);
                mark.setGravity(Gravity.CENTER);
                row.addView(mark, new LinearLayout.LayoutParams(dp(44), -2));
            }
            LinearLayout texts = textsBox();
            String[] parts = splitTitle(tr.title);
            texts.addView(oneLine(tr.isOnline() ? tr.title
                : (parts[0].isEmpty() ? tr.title : parts[0]),
                15, cur ? AMBER : INK, cur));
            String sub = (tr.isOnline() ? "在线 · " : tr.isAv3a ? "三维声 · " : tr.isNcm() ? "NCM · " : "")
                + (tr.artist != null && !tr.artist.isEmpty() ? tr.artist
                    : parts[1] != null ? parts[1] : "");
            boolean showErr = tr.playError != null && !(cur && svc.playing);
            if (tr.badReason != null) { sub = "已损坏：" + tr.badReason; showErr = true; }
            else if (showErr) sub = tr.playError;
            else if (tr.invalid) sub = "文件没了" + (sub.trim().isEmpty() ? "" : " · " + sub);
            if (!sub.trim().isEmpty() && !"在线 · ".equals(sub) && !"NCM · ".equals(sub)) {
                TextView subTv;
                if (showErr || tr.invalid) {
                    subTv = tv(sub, 12.5f, ERR, false); // 报错完整换行
                    subTv.setLineSpacing(dp(2), 1f);
                    final String errFull = sub;
                    subTv.setOnClickListener(v -> {
                        if (tr.badReason != null) showBadTrackDialog(idx, tr);
                        else showErrorDialog("报错全文", tr.title + "\n" + errFull);
                    });
                } else {
                    subTv = oneLine(sub, 12.5f, MUTED, false);
                }
                subTv.setPadding(0, dp(2), 0, 0);
                texts.addView(subTv);
            }
            row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
            if (cur) {
                String lbl = playStateLabel();
                row.addView(tv(lbl, 11,
                    "播不了".equals(lbl) ? ERR : svc.playing || svc.loading ? AMBER : MUTED, false));
            }
            TextView del = tv("✕", 16, MUTED, false);
            del.setGravity(Gravity.CENTER);
            del.setPadding(dp(10), dp(8), dp(4), dp(8));
            del.setContentDescription("移出队列");
            del.setOnClickListener(v -> {
                if (svc != null) { svc.removeAt(idx); toast("已移出队列（文件还在）"); refresh(); }
            });
            row.addView(del);
            row.setOnClickListener(v -> {
                if (svc == null) { toast("播放器还没准备好，稍等一下"); return; }
                if (idx == svc.index && svc.loading) { toast("正在加载这首，稍等一下"); return; }
                if (idx == svc.index && svc.playing) { toast("正在播放这首"); return; }
                row.setBackground(bg(Color.parseColor("#26200f"), 12, AMBER, 1));
                svc.playAt(idx); refresh();
            });
            queueListBox.addView(row);
        }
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
