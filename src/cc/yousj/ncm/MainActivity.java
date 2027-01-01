package cc.yousj.ncm;

import android.app.Activity;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.content.res.ColorStateList;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.provider.OpenableColumns;
import android.provider.DocumentsContract;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.text.InputType;
import android.widget.Button;
import android.widget.EditText;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.BufferedOutputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.Executors;

import java.security.MessageDigest;
import javax.crypto.Cipher;
import javax.crypto.spec.SecretKeySpec;

public class MainActivity extends Activity {
    static final int BG = Color.parseColor("#131209");
    static final int CARD = Color.parseColor("#1c1a12");
    static final int CARD2 = Color.parseColor("#242114");
    static final int AMBER = Color.parseColor("#f0b429");
    static final int INK = Color.parseColor("#f5efe0");
    static final int MUTED = Color.parseColor("#a89f88");
    static final int LINE = Color.parseColor("#332e1d");
    static final int GREEN = Color.parseColor("#7bc47f");
    static final int RED = Color.parseColor("#e06c5a");

    static final int REQ_PICK = 1001;
    static final int REQ_TREE = 1002;
    static final String NETEASE_DIR = "/storage/emulated/0/Download/netease/cloudmusic/Music";
    Button scanBtn;
    static final int REQ_OUT_TREE = 1003;
    TextView outDirTv; Button saveAllBtn;
    // 转换格式：0原格式 1WAV 2M4A 3MP3 4FLAC 5MP4 6OGG 7OPUS 8WEBM（3起走云端）
    static final String[] CONVERT_FMTS = {"原格式","WAV","M4A","MP3","FLAC","MP4","OGG","OPUS","WEBM"};
    static final String[] STEM_FMTS = {"flac","wav","mp3","m4a","mp4","ogg","opus","webm"};
    int formatMode = 0;
    boolean convertEnhance = false;
    Button convertEnhanceBtn, updateBtn, accountBtn, myJobsBtn;
    TextView accountTv;
    volatile boolean updateCancelled = false;
    volatile HttpURLConnection updateConn;
    volatile boolean jobWatchRunning = false;
    final List<Job> jobs = new ArrayList<>();
    LinearLayout listBox;
    TextView statusTv, countTv;
    Button pickBtn, startBtn;
    ProgressBar progress;
    final List<Button> chipBtns = new ArrayList<>();
    // exec 只跑转换/分轨这类长任务（云端轮询可达几十分钟）；
    // 保存/下载/扫描/检查更新走 ioExec，绝不排在长任务后面静默等待
    final ExecutorService exec = Executors.newSingleThreadExecutor();
    final ExecutorService ioExec = Executors.newCachedThreadPool();
    volatile boolean saveAllRunning = false, stemsSaveAllRunning = false, updating = false;
    volatile boolean running = false;
    ScrollView scrollView;
    Button tab1Btn, tab2Btn, tab3Btn, tab4Btn;
    LinearLayout pageConvert, pageRepair, pageStems, pagePlayer, stemsSongBox, playerListBox, repairSongBox;
    final List<Job> repairQueue = new ArrayList<>();
    TextView repairSelTv, repairStatusTv, repairOutDirTv;
    Button repairStartBtn, repairSaveAllBtn;
    ProgressBar repairProgress;
    int repairFormat = 0; // 0 FLAC 1 WAV 2 MP3 3 M4A
    volatile boolean repairRunning = false;
    volatile Job repairCurrent = null;
    boolean pickForRepair = false;
    TextView stemsOutDirTv;
    int currentTab = 0;
    boolean pickForStems = false;
    LinearLayout stemsBox, stemsResultsBox;
    TextView stemsSelTv, stemsStatusTv, stemsElapsedTv;
    volatile JSONObject stemsLastJob; volatile long stemsJobFetchedAtMs; volatile boolean stemsTickerOn;
    ProgressBar stemsProgress;
    Button stemsStartBtn, stemsSaveAllBtn;
    final List<Job> stemsQueue = new ArrayList<>(); // 多选分轨队列，逐首排队分
    int stemsFormat = 0; // STEM_FMTS 下标
    int stemsQuality = 0; //0 standard 1 max
    boolean stemsEnhance = true;
    volatile boolean stemsRunning = false;
    volatile Job convertCurrent = null, stemsCurrent = null; // 当前真正在跑的那首，状态显示/取消以此为准
    final List<StemFile> stemFiles = new ArrayList<>();
    static final String API_BASE = "https://yousj.cc/tools/audio/api";

    static class StemFile {
        String jobId, name, label; long size;
        String title, artist, album; byte[] cover;
        Uri outUri; File tmp; boolean saved;
        boolean dead = false; String deadNote = null; // 云端已过期/失败，明说原因不静默消失
        volatile boolean busy = false; // 保存/下载播放进行中，防重复点
        Button saveBtn; TextView stateTv;
    }

    static class Job {
        Uri uri; String name; long size;
        String title, artist, album, fmt, albumPic;
        byte[] cover;
        int state = 0; //0待处理 1处理中 2完成 3失败
        String msg = "等待转换";
        Uri outUri; String outName; File tmpResult; boolean saved; Button saveBtn;
        volatile boolean saving = false;
        volatile boolean cancelled = false; // 点✕取消移除后置位，后台线程看到就丢弃结果不再复活
        boolean isVideo = false; // 视频文件：转换=提取音频
        String badReason = null; // 入库检测出的损坏原因，非空=已损坏不可转换/播放
        String verifyNote = null; // 降级验证（头部解析）通过时的原因记录，显示在完成行
        long metaDurationMs = 0; // 元信息时长，转换后验证按 ±5 秒口径对比
        final List<File> resultFiles = new ArrayList<>();
        final List<String> resultNames = new ArrayList<>();
        LinearLayout row; ImageView coverIv; TextView titleTv, subTv, stateTv;
    }

    int dp(float v) { return (int) (v * getResources().getDisplayMetrics().density + 0.5f); }

    GradientDrawable bg(int color, float radius, int strokeColor, int strokeW) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(color); d.setCornerRadius(dp(radius));
        if (strokeW > 0) d.setStroke(dp(strokeW), strokeColor);
        return d;
    }

    TextView tv(String s, float size, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s); t.setTextSize(size); t.setTextColor(color);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        // 格式选择持久化：界面重建/切后台回来不许悄悄变回「原格式」
        // （旧版选了 MP3、回来变原格式，三维声原格式默认转 M4A，
        // 用户选 MP3 拿到 M4A 就是这么来的）
        formatMode = getSharedPreferences("ncm", MODE_PRIVATE).getInt("format_mode", 0);
        if (formatMode < 0 || formatMode >= CONVERT_FMTS.length) formatMode = 0;
        ScrollView scroll = new ScrollView(this);
        scrollView = scroll;
        GradientDrawable pageBg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{Color.parseColor("#1d190d"), BG, Color.parseColor("#0e0d07")});
        scroll.setBackground(pageBg);
        scroll.setFillViewport(true);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(18), dp(20), dp(18), dp(30));
        scroll.addView(root, new ViewGroup.LayoutParams(-1, -2));

        // 头部（照电脑版音频工坊）
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        ImageView logo = new ImageView(this);
        // 电脑版 app.ico 原图（drawable-nodpi 256 方图），等比居中、宽高相等，不拉伸
        logo.setImageResource(cc.yousj.ncmconverter.R.drawable.ic_launcher);
        logo.setScaleType(ImageView.ScaleType.FIT_CENTER);
        logo.setAdjustViewBounds(false);
        head.addView(logo, new LinearLayout.LayoutParams(dp(36), dp(36)));
        LinearLayout brandBox = new LinearLayout(this);
        brandBox.setOrientation(LinearLayout.VERTICAL);
        brandBox.setPadding(dp(10), 0, 0, 0);
        brandBox.setGravity(Gravity.CENTER_VERTICAL);
        TextView brand = tv("Yousj Tools", 16, INK, true);
        brand.setIncludeFontPadding(false);
        brandBox.addView(brand);
        TextView brandSub = tv("音频工坊", 12, MUTED, false);
        brandSub.setIncludeFontPadding(false);
        brandSub.setPadding(0, dp(3), 0, 0);
        brandBox.addView(brandSub);
        head.addView(brandBox);
        LinearLayout headRight = new LinearLayout(this);
        headRight.setOrientation(LinearLayout.HORIZONTAL);
        headRight.setGravity(Gravity.END | Gravity.CENTER_VERTICAL);
        TextView ver = tv(AppVersion.label(this), 12, MUTED, false);
        headRight.addView(ver);
        updateBtn = new Button(this);
        updateBtn.setText("检查更新");
        updateBtn.setTextSize(12.5f); updateBtn.setAllCaps(false);
        updateBtn.setTextColor(AMBER); updateBtn.setTypeface(Typeface.DEFAULT_BOLD);
        updateBtn.setMinHeight(0); updateBtn.setMinimumHeight(0);
        updateBtn.setMinWidth(0); updateBtn.setMinimumWidth(0);
        updateBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        updateBtn.setBackground(bg(CARD2, 999, LINE, 1));
        updateBtn.setOnClickListener(v -> checkUpdate());
        LinearLayout.LayoutParams upLp = new LinearLayout.LayoutParams(-2, dp(34));
        upLp.leftMargin = dp(10);
        headRight.addView(updateBtn, upLp);
        head.addView(headRight, new LinearLayout.LayoutParams(0, -2, 1f));
        root.addView(head);

        // 统一账号条：登录后任务绑账号，重启不丢、完成有通知
        LinearLayout acctBar = new LinearLayout(this);
        acctBar.setOrientation(LinearLayout.HORIZONTAL);
        acctBar.setGravity(Gravity.CENTER_VERTICAL);
        acctBar.setBackground(bg(CARD, 14, LINE, 1));
        acctBar.setPadding(dp(14), dp(10), dp(10), dp(10));
        accountTv = tv("未登录 · 登录后转换/分轨任务重启不丢", 12.5f, MUTED, false);
        acctBar.addView(accountTv, new LinearLayout.LayoutParams(0, -2, 1f));
        myJobsBtn = new Button(this);
        myJobsBtn.setText("我的任务"); myJobsBtn.setTextSize(12.5f); myJobsBtn.setAllCaps(false);
        myJobsBtn.setTextColor(AMBER); myJobsBtn.setTypeface(Typeface.DEFAULT_BOLD);
        myJobsBtn.setMinHeight(0); myJobsBtn.setMinimumHeight(0);
        myJobsBtn.setMinWidth(0); myJobsBtn.setMinimumWidth(0);
        myJobsBtn.setPadding(dp(12), dp(6), dp(12), dp(6));
        myJobsBtn.setBackground(bg(CARD2, 999, LINE, 1));
        myJobsBtn.setOnClickListener(v -> showMyJobs());
        acctBar.addView(myJobsBtn, new LinearLayout.LayoutParams(-2, dp(34)));
        accountBtn = new Button(this);
        accountBtn.setText("登录"); accountBtn.setTextSize(12.5f); accountBtn.setAllCaps(false);
        accountBtn.setTextColor(BG); accountBtn.setTypeface(Typeface.DEFAULT_BOLD);
        accountBtn.setMinHeight(0); accountBtn.setMinimumHeight(0);
        accountBtn.setMinWidth(0); accountBtn.setMinimumWidth(0);
        accountBtn.setPadding(dp(14), dp(6), dp(14), dp(6));
        accountBtn.setBackground(bg(AMBER, 999, AMBER, 1));
        accountBtn.setOnClickListener(v -> onAccountClick());
        LinearLayout.LayoutParams acctLp = new LinearLayout.LayoutParams(-2, dp(34));
        acctLp.leftMargin = dp(8);
        acctBar.addView(accountBtn, acctLp);
        root.addView(acctBar, marginTop(14));
        refreshAccountUi();
        startJobWatcher();
        if (getIntent() != null && getIntent().getBooleanExtra("open_my_jobs", false))
            scroll.postDelayed(this::showMyJobs, 600);

        TextView h1 = tv("音频工坊", 24, INK, true);
        h1.setIncludeFontPadding(false);
        h1.setPadding(0, dp(16), 0, 0);
        root.addView(h1);
        TextView sub = tv("网易云 ncm（含三维声）/ QQ音乐 / 酷狗 / 酷我加密格式都在手机本地解密，老歌修复和 AI 分轨走云端。", 13, MUTED, false);
        sub.setLineSpacing(dp(3), 1f); sub.setPadding(0, dp(7), 0, 0);
        root.addView(sub);

        // 分段页签：点击真切换，只显示当前页
        LinearLayout menu = new LinearLayout(this);
        menu.setOrientation(LinearLayout.HORIZONTAL);
        menu.setBackground(bg(CARD, 14, LINE, 1));
        menu.setPadding(dp(4), dp(4), dp(4), dp(4));
        tab1Btn = segTab("NCM 解密", 0);
        tab4Btn = segTab("老歌修复", 1);
        tab2Btn = segTab("AI 分轨", 2);
        tab3Btn = segTab("播放器", 3);
        menu.addView(tab1Btn, new LinearLayout.LayoutParams(0, dp(42), 1f));
        LinearLayout.LayoutParams segLp0 = new LinearLayout.LayoutParams(0, dp(42), 1f);
        segLp0.leftMargin = dp(4);
        menu.addView(tab4Btn, segLp0);
        LinearLayout.LayoutParams segLp = new LinearLayout.LayoutParams(0, dp(42), 1f);
        segLp.leftMargin = dp(4);
        menu.addView(tab2Btn, segLp);
        LinearLayout.LayoutParams segLp2 = new LinearLayout.LayoutParams(0, dp(42), 1f);
        segLp2.leftMargin = dp(4);
        menu.addView(tab3Btn, segLp2);
        root.addView(menu, marginTop(16));

        pageConvert = new LinearLayout(this);
        pageConvert.setOrientation(LinearLayout.VERTICAL);
        root.addView(pageConvert);
        pageRepair = new LinearLayout(this);
        pageRepair.setOrientation(LinearLayout.VERTICAL);
        pageRepair.setVisibility(View.GONE);
        root.addView(pageRepair);
        pageStems = new LinearLayout(this);
        pageStems.setOrientation(LinearLayout.VERTICAL);
        pageStems.setVisibility(View.GONE);
        root.addView(pageStems);
        pagePlayer = new LinearLayout(this);
        pagePlayer.setOrientation(LinearLayout.VERTICAL);
        pagePlayer.setVisibility(View.GONE);
        root.addView(pagePlayer);

        // 说明卡
        LinearLayout info = card();
        TextView dropBig = tv("把 .ncm / .mflac / .kgm / .kwm 或音频文件扔进来", 16, INK, true); dropBig.setGravity(Gravity.CENTER); info.addView(dropBig);
        TextView infoSub = tv("自动扫描 Download/netease/cloudmusic/Music/ 里的 .ncm，也可打开系统文件管理器手动多选", 13f, MUTED, false); infoSub.setGravity(Gravity.CENTER);
        infoSub.setPadding(0, dp(5), 0, 0); infoSub.setLineSpacing(dp(2), 1f);
        info.addView(infoSub);
        pageConvert.addView(info, marginTop(14));

        // 格式选择（跟电脑版一样齐全，3 列网格不挤）
        pageConvert.addView(sectionLabel("转换输出格式（只管转换）"), marginTop(18));
        String[] chipSubs = {"MP3/FLAC直出","无损","AAC","320k","无损","带封面视频","Vorbis","192k","VP9视频"};
        for (int r = 0; r < 3; r++) {
            LinearLayout chips = new LinearLayout(this);
            chips.setOrientation(LinearLayout.HORIZONTAL);
            for (int col = 0; col < 3; col++) {
                final int idx = r * 3 + col;
                Button c = new Button(this);
                c.setText(CONVERT_FMTS[idx] + "\n" + chipSubs[idx]);
                c.setTextSize(13.5f); c.setAllCaps(false);
                c.setOnClickListener(v -> { formatMode = idx; getSharedPreferences("ncm", MODE_PRIVATE).edit().putInt("format_mode", idx).apply(); refreshChips(); if (running) toast("本批已在转换中，格式改动下一批生效：输出 " + CONVERT_FMTS[idx]); });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(52), 1f);
                if (col > 0) lp.leftMargin = dp(8);
                chips.addView(c, lp);
                chipBtns.add(c);
            }
            pageConvert.addView(chips, marginTop(r == 0 ? 10 : 8));
        }
        refreshChips();
        // 老歌修复已单独成栏（上方「老歌修复」页签），转换页不再塞开关
        TextView repairHint = tv("老歌音质修复在上方「老歌修复」栏：MP3 / NCM 直接放进去就能修，不用先解密转换。", 13, AMBER, false);
        repairHint.setLineSpacing(dp(3), 1f);
        pageConvert.addView(repairHint, marginTop(14));

        // 操作按钮
        scanBtn = bigButton("扫描网易云目录找 NCM", CARD2, AMBER);
        scanBtn.setOnClickListener(v -> scanNetease(true));
        pageConvert.addView(scanBtn, marginTop(14));

        pickBtn = bigButton("＋  用系统文件管理器选择 NCM / 音频（可多选）", CARD2, INK);
        pickBtn.setOnClickListener(v -> pickFiles(false));
        pageConvert.addView(pickBtn, marginTop(8));

        Button videoBtn = bigButton("🎬  上传视频提取音频（MP4/MOV/MKV/WEBM）", CARD2, AMBER);
        videoBtn.setOnClickListener(v -> {
            if (running) { toast("正在转换，稍等一下"); return; }
            FilePicker.pickFiles(this, REQ_PICK, new String[]{"video/*"});
        });
        pageConvert.addView(videoBtn, marginTop(8));

        pageConvert.addView(sectionLabel("输出目录"), marginTop(16));
        outDirTv = tv("输出文件夹：" + outDirDisplay(), 13.5f, AMBER, false);
        outDirTv.setPadding(0, dp(6), 0, 0);
        pageConvert.addView(outDirTv);
        Button outDirBtn = bigButton("选择输出文件夹（记住）", CARD2, INK);
        outDirBtn.setOnClickListener(v -> requestOutTree());
        pageConvert.addView(outDirBtn, marginTop(10));

        startBtn = bigButton("开始转换（输出 " + CONVERT_FMTS[formatMode] + "）", AMBER, BG);
        startBtn.setOnClickListener(v -> startConvert());
        pageConvert.addView(startBtn, marginTop(16));

        saveAllBtn = bigButton("全部保存到输出目录", CARD2, AMBER);
        saveAllBtn.setVisibility(View.GONE);
        saveAllBtn.setOnClickListener(v -> saveAll());
        pageConvert.addView(saveAllBtn, marginTop(12));

        progress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        progress.setProgressTintList(ColorStateList.valueOf(AMBER));
        progress.setProgressBackgroundTintList(ColorStateList.valueOf(LINE));
        progress.setVisibility(View.GONE);
        pageConvert.addView(progress, marginTop(14));

        statusTv = tv("正在找网易云下载目录 Download/netease/cloudmusic/Music 里的 .ncm…", 13, MUTED, false);
        statusTv.setLineSpacing(dp(3), 1f);
        statusTv.setOnClickListener(v -> {
            CharSequence cur = statusTv.getText();
            if (cur != null && cur.length() > 24) showErrorDialog("状态全文", cur.toString());
        });
        pageConvert.addView(statusTv, marginTop(12));

        LinearLayout listHead = new LinearLayout(this);
        listHead.setOrientation(LinearLayout.HORIZONTAL);
        listHead.setGravity(Gravity.CENTER_VERTICAL);
        listHead.addView(sectionLabel("文件列表"));
        countTv = tv("", 13, MUTED, false);
        countTv.setPadding(dp(10), 0, 0, 0);
        listHead.addView(countTv);
        pageConvert.addView(listHead, marginTop(16));

        listBox = new LinearLayout(this);
        listBox.setOrientation(LinearLayout.VERTICAL);
        pageConvert.addView(listBox, marginTop(10));

        buildRepairSection(pageRepair);
        buildStemsSection(pageStems);
        buildPlayerSection(pagePlayer);
        showPage(0);

        TextView foot = tv("仅处理你自己拥有的文件 · 分轨走云端，处理完自动删除\n闽ICP备2024081644号-2 · yousj@yousj.cc", 12, MUTED, false);
        foot.setGravity(Gravity.CENTER);
        root.addView(foot, marginTop(24));

        setContentView(scroll);
        try { handleIncoming(getIntent()); } catch (Exception ignored) {}
        scroll.postDelayed(() -> { try { scanNetease(false); } catch (Exception ignored) {} }, 350);
    }

    LinearLayout card() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        GradientDrawable cg = new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
            new int[]{Color.parseColor("#221e13"), CARD});
        cg.setCornerRadius(dp(16)); cg.setStroke(dp(1), LINE);
        c.setBackground(cg);
        c.setPadding(dp(16), dp(16), dp(16), dp(16));
        return c;
    }

    TextView sectionLabel(String s) { TextView t = tv(s, 12.5f, MUTED, true); t.setLetterSpacing(0.06f); return t; }

    LinearLayout.LayoutParams marginTop(int dpv) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(dpv);
        return lp;
    }

    Button bigButton(String s, int bgColor, int fg) {
        Button btn = new Button(this);
        btn.setText(s); btn.setTextSize(14.5f); btn.setTextColor(fg);
        btn.setTypeface(Typeface.DEFAULT_BOLD); btn.setAllCaps(false);
        btn.setMinHeight(0); btn.setMinimumHeight(0); btn.setMinWidth(0); btn.setMinimumWidth(0);
        btn.setPadding(dp(18), 0, dp(18), 0); btn.setLetterSpacing(0.02f);
        GradientDrawable base = bg(bgColor, 13, bgColor == AMBER ? 0 : LINE, bgColor == AMBER ? 0 : 1);
        btn.setBackground(new RippleDrawable(ColorStateList.valueOf(
            bgColor == AMBER ? Color.parseColor("#33ffffff") : Color.parseColor("#33f0b429")), base, null));
        btn.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(50)));
        return btn;
    }
    void styleChip(Button c, boolean sel) {
        c.setMinHeight(0); c.setMinimumHeight(0); c.setMinWidth(0); c.setMinimumWidth(0);
        c.setPadding(dp(8), dp(6), dp(8), dp(6)); c.setLineSpacing(dp(2), 1f);
        GradientDrawable base = bg(sel ? CARD2 : CARD, 12, sel ? AMBER : LINE, 1);
        c.setBackground(new RippleDrawable(ColorStateList.valueOf(
            Color.parseColor("#33f0b429")), base, null));
        c.setTextColor(sel ? AMBER : MUTED);
        c.setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
    }

    void refreshChips() {
        for (int i = 0; i < chipBtns.size(); i++) {
            Button c = chipBtns.get(i);
            styleChip(c, i == formatMode);
        }
        // 开始按钮直接写清将输出什么格式，选什么给什么一目了然
        if (startBtn != null)
            startBtn.setText(running ? "转换中…（下一批输出 " + CONVERT_FMTS[formatMode] + "）"
                : "开始转换（输出 " + CONVERT_FMTS[formatMode] + "）");
    }


    // 默认扫描网易云目录：直读能读就直读；否则用记住的 SAF 授权；都没有时引导授权一次
    void scanNetease(boolean userTapped) {
        if (userTapped) {
            statusTv.setText("正在扫描网易云目录…");
            if (scanBtn != null) btnBusy(scanBtn, "扫描中…");
        }
        ioExec.execute(() -> {
            // 1) 直读默认目录（部分机型/已授权时可用）
            List<Uri> found = new ArrayList<>();
            scanDirDirect(new File(NETEASE_DIR), 0, found);
            if (!found.isEmpty()) {
                runOnUiThread(() -> {
                    if (scanBtn != null) btnReady(scanBtn, "扫描网易云目录找 NCM");
                    int added = 0;
                    for (Uri u : found) if (addJob(u)) added++;
                    statusTv.setText("已在网易云目录找到 " + found.size() + " 个 NCM" +
                        (added < found.size() ? "（新增 " + added + " 个）" : "") + "，选好格式点「开始转换」。");
                });
                return;
            }
            // 2) 记住的 SAF 目录授权
            SharedPreferences sp = getSharedPreferences("ncm", MODE_PRIVATE);
            String saved = sp.getString("tree_uri", null);
            if (saved != null) {
                scanTree(Uri.parse(saved));
                return;
            }
            // 3) 首次：引导授权（打开选择器时直达网易云目录）
            runOnUiThread(() -> {
                if (scanBtn != null) btnReady(scanBtn, "扫描网易云目录找 NCM");
                if (userTapped) requestTree();
                else statusTv.setText("网易云的歌在 Download/netease/cloudmusic/Music。点「扫描网易云目录找 NCM」授权一次，以后打开就自动列出来，不用每次翻文件夹。");
            });
        });
    }

    void scanDirDirect(File dir, int depth, List<Uri> out) {
        if (depth > 3 || out.size() > 2000) return;
        File[] files = null;
        try { files = dir.listFiles(); } catch (Exception ignored) {}
        if (files == null) return;
        for (File f : files) {
            if (f.isDirectory()) scanDirDirect(f, depth + 1, out);
            else if (f.getName().toLowerCase(Locale.ROOT).endsWith(".ncm")) out.add(Uri.fromFile(f));
        }
    }

    void requestTree() {
        // 优先拉起系统文件管理器（小米澎湃/华为等）选目录，拉不起回退原生 SAF 并直达网易云目录
        FilePicker.pickDirectory(this, REQ_TREE, false,
            "primary:Download/netease/cloudmusic/Music");
    }

    void scanTree(Uri tree) {
        statusTv.setText("正在扫描目录…");
        ioExec.execute(() -> {
            List<Uri> found = new ArrayList<>();
            try {
                if ("file".equals(tree.getScheme())) {
                    // 厂商文件管理器回传的本地目录
                    scanDirDirect(new File(tree.getPath()), 0, found);
                    runOnUiThread(() -> {
                        if (scanBtn != null) btnReady(scanBtn, "扫描网易云目录找 NCM");
                        int added = 0;
                        for (Uri u : found) if (addJob(u)) added++;
                        statusTv.setText(found.isEmpty()
                            ? "选的目录里没找到 .ncm。确认选的是 Download/netease/cloudmusic/Music，或先在网易云里下载几首歌再扫。"
                            : "已在网易云目录找到 " + found.size() + " 个 NCM" +
                              (added < found.size() ? "（新增 " + added + " 个）" : "") + "，选好格式点「开始转换」。");
                    });
                    return;
                }
                String rootId = DocumentsContract.getTreeDocumentId(tree);
                scanTreeRec(tree, rootId, 0, found);
            } catch (Exception e) {
                runOnUiThread(() -> {
                    if (scanBtn != null) btnReady(scanBtn, "扫描网易云目录找 NCM");
                    statusTv.setText("记住的目录授权失效了，点「扫描网易云目录找 NCM」重新授权一次。");
                });
                getSharedPreferences("ncm", MODE_PRIVATE).edit().remove("tree_uri").apply();
                return;
            }
            runOnUiThread(() -> {
                if (scanBtn != null) btnReady(scanBtn, "扫描网易云目录找 NCM");
                int added = 0;
                for (Uri u : found) if (addJob(u)) added++;
                if (found.isEmpty())
                    statusTv.setText("授权的目录里没找到 .ncm。确认选的是 Download/netease/cloudmusic/Music，或先在网易云里下载几首歌再扫。");
                else
                    statusTv.setText("已在网易云目录找到 " + found.size() + " 个 NCM" +
                        (added < found.size() ? "（新增 " + added + " 个）" : "") + "，选好格式点「开始转换」。");
            });
        });
    }

    void scanTreeRec(Uri tree, String docId, int depth, List<Uri> out) {
        if (depth > 4 || out.size() > 2000) return;
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, docId);
        String[] cols = {DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE};
        try (Cursor c = getContentResolver().query(children, cols, null, null, null)) {
            if (c == null) return;
            while (c.moveToNext()) {
                String id = c.getString(0), name = c.getString(1), mime = c.getString(2);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    scanTreeRec(tree, id, depth + 1, out);
                } else if (name != null && name.toLowerCase(Locale.ROOT).endsWith(".ncm")) {
                    out.add(DocumentsContract.buildDocumentUriUsingTree(tree, id));
                }
            }
        } catch (Exception ignored) {}
    }

    void pickFiles() { pickFiles(false); }
    void pickFiles(boolean forStems) {
        pickForStems = forStems;
        pickForRepair = false;
        // 优先拉起系统文件管理器（小米澎湃/华为等）选文件，拉不起回退原生 SAF
        FilePicker.pickFiles(this, REQ_PICK, new String[]{"*/*"});
    }

    void pickFilesForRepair() {
        pickForRepair = true;
        pickForStems = false;
        FilePicker.pickFiles(this, REQ_PICK, new String[]{"*/*"});
    }

    void handleIncoming(Intent it) {
        if (it == null) return;
        Uri u = it.getData();
        if (u != null && Intent.ACTION_VIEW.equals(it.getAction())) addJob(u);
    }

    @Override protected void onNewIntent(Intent it) { super.onNewIntent(it); handleIncoming(it); }

    @Override protected void onActivityResult(int req, int res, Intent data) {
        super.onActivityResult(req, res, data);
        if (req == REQ_TREE) {
            if (res == RESULT_OK && data != null && data.getData() != null) {
                Uri tree = data.getData();
                try {
                    getContentResolver().takePersistableUriPermission(tree,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION);
                } catch (Exception ignored) {}
                getSharedPreferences("ncm", MODE_PRIVATE).edit()
                    .putString("tree_uri", tree.toString()).apply();
                scanTree(tree);
            } else {
                statusTv.setText("没授权就扫不了网易云目录。点「扫描网易云目录找 NCM」授权一次，以后打开自动扫。也可以手动选文件。");
            }
            return;
        }
        if (req == REQ_OUT_TREE) {
            if (res == RESULT_OK && data != null && data.getData() != null) {
                Uri tree = data.getData();
                // 只认文件夹：回传的不是目录树就拒绝，不把文件当输出目录存
                boolean isDir = DocumentsContract.isTreeUri(tree);
                if (!isDir && "file".equals(tree.getScheme()))
                    isDir = new File(tree.getPath()).isDirectory();
                if (!isDir) {
                    toast("选的不是文件夹，请进到目标文件夹后点「使用此文件夹」");
                    return;
                }
                try {
                    int takeFlags = data.getFlags()
                        & (Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                    if (takeFlags == 0) takeFlags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                        | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
                    getContentResolver().takePersistableUriPermission(tree, takeFlags);
                } catch (Exception ignored) {}
                getSharedPreferences("ncm", MODE_PRIVATE).edit()
                    .putString("out_tree_uri", tree.toString()).apply();
                if (stemsOutDirTv != null) stemsOutDirTv.setText("保存到：" + outDirDisplay());
                outDirTv.setText("输出文件夹：" + outDirDisplay());
                toast("输出文件夹记住了：" + outDirDisplay());
            }
            return;
        }
        if (req != REQ_PICK || res != RESULT_OK || data == null) return;
        int before = jobs.size();
        int added = 0;
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                if (addJob(data.getClipData().getItemAt(i).getUri())) added++;
            }
        } else if (data.getData() != null) {
            if (addJob(data.getData())) added++;
        }
        if (added > 0 && pickForRepair && jobs.size() > before) {
            for (int i = before; i < jobs.size(); i++)
                if (!repairQueue.contains(jobs.get(i))) repairQueue.add(jobs.get(i));
            refreshRepairSelText(); refreshRepairSongList(); showPage(1);
            toast("已加入老歌修复队列 " + added + " 首，队列共 " + repairQueue.size() + " 首，点「开始修复」");
        } else if (added > 0 && pickForStems && jobs.size() > before) {
            for (int i = before; i < jobs.size(); i++)
                if (!stemsQueue.contains(jobs.get(i))) stemsQueue.add(jobs.get(i));
            refreshStemsSelText(); showPage(2);
            toast("已加入分轨队列 " + added + " 首，队列共 " + stemsQueue.size() + " 首");
        } else if (added > 0) statusTv.setText("已加入 " + added + " 个文件到转换队列（共 " + jobs.size() + " 个），误加的点行上 ✕ 移除，选好格式点「开始转换」逐个解密。");
        else toast("没有可加入的文件");
        pickForStems = false;
        pickForRepair = false;
        refreshStemsSongList(); refreshPlayerList(); refreshRepairSongList();
    }

    boolean addJob(Uri uri) {
        if (uri == null) return false;
        for (Job old : jobs) if (old.uri.toString().equals(uri.toString())) return false;
        try { getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION); } catch (Exception ignored) {}
        Job j = new Job();
        j.uri = uri;
        j.name = queryName(uri);
        j.size = querySize(uri);
        j.title = stripExt(j.name);
        j.isVideo = VideoAudio.isVideoName(j.name);
        if (j.isVideo) j.msg = "等待提取音频";
        jobs.add(j);
        listBox.addView(buildRow(j), marginTop(jobs.size() > 1 ? 10 : 0));
        countTv.setText("共 " + jobs.size() + " 个");
        // 后台读 NCM 元信息显示封面歌名 + 入库前文件好坏检测（ioExec，不排转换/分轨的队）
        ioExec.execute(() -> {
            if (j.isVideo) {
                // 视频：封面取中间帧，不做音频坏文件检测（提取时再验音轨）
                j.cover = VideoAudio.coverFrame(this, uri);
                runOnUiThread(() -> refreshRow(j));
                return;
            }
            try {
                if (j.name.toLowerCase(Locale.ROOT).endsWith(".ncm")) {
                    byte[] head = readAll(uri, 16 * 1024 * 1024);
                    Ncm.Meta m = Ncm.parseMeta(head);
                    if (m != null) {
                        j.title = m.title != null ? m.title : j.title;
                        j.artist = m.artist; j.album = m.album; j.fmt = m.format; j.cover = m.cover; j.albumPic = m.albumPic;
                        j.metaDurationMs = m.durationMs;
                    }
                }
            } catch (Exception ignored) {}
            // 坏文件入库就标出来，不要混进正常列表点开才报错
            try {
                AudioCheck.Result chk = AudioCheck.checkUri(this, uri, j.name);
                if (chk.ok && "av3a".equals(chk.format)) {
                    // 自动识别三维声：标出来，转换强制走本地解码（不走云端）
                    j.fmt = "av3a";
                    j.msg = "三维声 · 已自动识别，转换时本地解码";
                }
                if (!chk.ok) {
                    j.badReason = chk.reason;
                    j.state = 3;
                    boolean av3a = AudioCheck.isAv3aMsg(chk.reason);
                    j.msg = av3a ? chk.reason : "已损坏：" + chk.reason;
                    runOnUiThread(() -> {
                        refreshRow(j);
                        toast(av3a ? j.name + " 是三维声版本，点播放看解决办法"
                                   : j.name + " 已损坏，原因看这一行，不会转换");
                    });
                    return;
                }
            } catch (Exception ignored) {}
            runOnUiThread(() -> refreshRow(j));
        });
        refreshStemsSongList(); refreshRepairSongList();
        return true;
    }

    // 状态一致性：没有转换在跑却还标着「处理中」(state=1) 是残留误报，
    // 当场复位。旧版分轨页队列为空、没点开始分轨，点✕却提示正在处理，
    // 就是转换批量把扫描到的歌逐首标 state=1、分轨页又不显示这个状态，
    // 加上 removeJob 见 state=1 就拦死不让移除。
    void normalizeStaleStates() {
        if (running) return;
        for (Job j : jobs) if (j.state == 1 && j != convertCurrent) {
            j.state = 0; j.msg = "等待转换";
            if (j.row != null) refreshRow(j);
        }
    }

    void removeJob(Job j) {
        normalizeStaleStates();
        boolean wasProcessing = j.state == 1 || j.saving
            || (stemsRunning && (j == stemsCurrent || stemsQueue.contains(j)));
        // 正在处理也能取消移除：置 cancelled，后台转换/分轨/保存看到就
        // 丢弃这首的结果，不再把已移除的歌复活回列表
        j.cancelled = true;
        jobs.remove(j);
        stemsQueue.remove(j);
        repairQueue.remove(j);
        if (j.row != null && listBox != null) listBox.removeView(j.row);
        if (!wasProcessing) {
            if (j.tmpResult != null) j.tmpResult.delete();
            for (File f : j.resultFiles) f.delete();
        }
        countTv.setText("共 " + jobs.size() + " 个");
        refreshStemsSongList(); refreshPlayerList(); refreshStemsSelText(); refreshRepairSongList(); refreshRepairSelText();
        toast(wasProcessing
            ? "已取消并移除「" + j.name + "」，不会继续转换/分轨"
            : "已移除「" + j.name + "」，不会转换/分轨");
    }

    View buildRow(Job j) {
        // 行改上下两层：上层封面+歌名+按钮，下层状态/报错整行宽完整换行，
        // 长报错不再和按钮挤一行被顶出屏幕截断
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setBackground(bg(CARD, 14, LINE, 1));
        row.setPadding(dp(12), dp(11), dp(12), dp(11));
        j.row = row;
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setBackground(bg(CARD2, 12, LINE, 1));
        j.coverIv = iv;
        top.addView(iv, new LinearLayout.LayoutParams(dp(46), dp(46)));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(12), 0, dp(8), 0);
        j.titleTv = tv(j.title, 14, INK, true);
        j.titleTv.setMaxLines(1); j.titleTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        j.subTv = tv(subText(j), 12.5f, MUTED, false);
        j.subTv.setMaxLines(1); j.subTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(j.titleTv); texts.addView(j.subTv);
        top.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
        Button playBtn = new Button(this);
        playBtn.setText("播放");
        playBtn.setTextSize(13); playBtn.setAllCaps(false);
        playBtn.setTextColor(AMBER); playBtn.setTypeface(Typeface.DEFAULT_BOLD);
        playBtn.setBackground(bg(CARD2, 12, LINE, 1));
        playBtn.setOnClickListener(v -> {
            if (j.badReason != null) { showBadDialog(j, "建议删除后重新下载"); return; }
            btnBusy(playBtn, "打开中…");
            playBtn.postDelayed(() -> btnReady(playBtn, "播放"), 1200);
            playJobDirect(j);
        });
        LinearLayout.LayoutParams plLp = new LinearLayout.LayoutParams(dp(52), dp(36));
        plLp.leftMargin = dp(10);
        top.addView(playBtn, plLp);
        Button stemBtn = new Button(this);
        stemBtn.setText("分轨");
        stemBtn.setTextSize(13); stemBtn.setAllCaps(false);
        stemBtn.setTextColor(AMBER); stemBtn.setTypeface(Typeface.DEFAULT_BOLD);
        stemBtn.setBackground(bg(CARD2, 12, LINE, 1));
        stemBtn.setOnClickListener(v -> {
            if (j.badReason != null) { showBadDialog(j, "不能分轨，建议删除后重新下载"); return; }
            selectForStems(j);
        });
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(dp(52), dp(36));
        stLp.leftMargin = dp(10);
        top.addView(stemBtn, stLp);
        j.saveBtn = new Button(this);
        j.saveBtn.setText("保存");
        j.saveBtn.setTextSize(13); j.saveBtn.setAllCaps(false);
        j.saveBtn.setTextColor(BG); j.saveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        j.saveBtn.setBackground(bg(AMBER, 12, 0, 0));
        j.saveBtn.setVisibility(View.GONE);
        j.saveBtn.setOnClickListener(v -> saveOne(j));
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(-2, dp(36));
        j.saveBtn.setMinWidth(dp(56)); j.saveBtn.setPadding(dp(10), 0, dp(10), 0);
        sbLp.leftMargin = dp(10);
        top.addView(j.saveBtn, sbLp);
        Button rmBtn = new Button(this);
        rmBtn.setText("✕");
        rmBtn.setTextSize(15); rmBtn.setAllCaps(false);
        rmBtn.setTextColor(RED); rmBtn.setTypeface(Typeface.DEFAULT_BOLD);
        rmBtn.setBackground(bg(CARD2, 12, LINE, 1));
        rmBtn.setMinWidth(0); rmBtn.setMinimumWidth(0);
        rmBtn.setPadding(0, 0, 0, 0);
        rmBtn.setContentDescription("移除这个文件，不转换");
        rmBtn.setOnClickListener(v -> removeJob(j));
        LinearLayout.LayoutParams rmLp = new LinearLayout.LayoutParams(dp(36), dp(36));
        rmLp.leftMargin = dp(8);
        top.addView(rmBtn, rmLp);
        row.addView(top);
        // 状态/报错：整行宽、完整换行不截断，行高自适应；点开看全文弹窗可复制
        j.stateTv = tv(j.msg, 12.5f, MUTED, false);
        j.stateTv.setLineSpacing(dp(2), 1f);
        j.stateTv.setPadding(0, dp(8), 0, 0);
        j.stateTv.setOnClickListener(v -> {
            if (j.state == 3 || (j.msg != null && j.msg.length() > 24))
                showErrorDialog(j.state == 3 ? "报错全文" : "状态全文",
                    j.name + "\n" + j.msg);
        });
        row.addView(j.stateTv, new LinearLayout.LayoutParams(-1, -2));
        row.setOnClickListener(v -> {
            if (j.state == 3 && j.msg != null) showErrorDialog("报错全文", j.name + "\n" + j.msg);
            else if (j.state == 2 && j.outUri != null) { toast("正在打开播放器…"); openOut(j); }
            else if (j.saving) toast("正在保存，稍等一下");
            else if (j.state == 2) toast("还没保存，点右边「保存」存好就能播");
        });
        return row;
    }

    String subText(Job j) {
        StringBuilder s = new StringBuilder();
        if (j.artist != null && !j.artist.isEmpty()) s.append(j.artist);
        if (j.album != null && !j.album.isEmpty()) { if (s.length() > 0) s.append(" · "); s.append(j.album); }
        if (s.length() == 0) s.append(j.name);
        if (j.size > 0) s.append(" · ").append(humanSize(j.size));
        return s.toString();
    }

    void refreshRow(Job j) {
        if (repairRunning && j == repairCurrent && repairStatusTv != null)
            repairStatusTv.setText("「" + (j.title != null ? j.title : j.name) + "」" + j.msg);
        j.titleTv.setText(j.title);
        j.subTv.setText(subText(j));
        j.stateTv.setText(j.state == 3 && j.msg != null
            ? j.msg + "\n（点这里看全文，可复制）" : j.msg);
        j.stateTv.setTextColor(j.state == 2 ? GREEN : j.state == 3 ? RED : j.state == 1 ? AMBER : MUTED);
        if (j.saveBtn != null && !j.saving) {
            // 已保存也留按钮：二次转换/再次保存同名覆盖旧文件
            j.saveBtn.setVisibility(j.state == 2 ? View.VISIBLE : View.GONE);
            if (j.state == 2) btnReady(j.saveBtn, j.saved ? "覆盖保存" : "保存");
        }
        if (j.cover != null) {
            try {
                Bitmap bmp = BitmapFactory.decodeByteArray(j.cover, 0, j.cover.length);
                if (bmp != null) j.coverIv.setImageBitmap(bmp);
            } catch (Exception ignored) {}
        }
    }

    // 扫描到的 NCM 直接进播放器播（本地解密到缓存，不用先转换）
    void playJobDirect(Job j) {
        Intent it = new Intent(this, PlayerActivity.class);
        it.setData(j.uri);
        String t = j.title != null && !j.title.isEmpty() ? j.title : stripExt(j.name);
        it.putExtra("title", j.name.toLowerCase(Locale.ROOT).endsWith(".ncm") ? t + ".ncm" : j.name);
        it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(it);
    }

    void openOut(Job j) {
        Intent it = new Intent(this, PlayerActivity.class);
        it.setData(j.outUri);
        it.putExtra("title", j.outName);
        it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        startActivity(it);
    }

    /** 是否走大阪服务器转换：三维声 av3a 解码已搬服务器（整首约 23 秒），
     *  手机只上传原文件、下载所选格式成品，不再本地解码等 10 分钟。
     *  原格式的普通 NCM 本地直出（快且原样）；原格式三维声服务器转
     *  普通 M4A（原文件普通播放器播不了，界面明说）。QQ/酷狗/酷我
     *  服务器解不了，本地解密后再按格式决定。 */
    boolean useServerConvert(Job j, int mode) {
        if (convertEnhance || mode >= 3) return true;
        boolean isNcm = j.name.toLowerCase(Locale.ROOT).endsWith(".ncm");
        boolean isAv3a = "av3a".equals(j.fmt);
        if (isAv3a) return true;
        if (isNcm && mode != 0) return true;
        return false;
    }

    void startConvert() {
        if (running) { toast("正在转换，稍等一下"); return; }
        List<Job> todo = new ArrayList<>();
        int badCount = 0;
        for (Job j : jobs) {
            if (j.badReason != null) { badCount++; continue; } // 坏文件转换前就拦下
            if (j.state != 2) todo.add(j);
        }
        // 二次转换：全部已转换时再点开始转换 = 全部重新转换，
        // 保存时同名覆盖第一次的文件（封面歌手标签照样嵌齐）
        boolean reconvert = false;
        if (todo.isEmpty() && !jobs.isEmpty() && badCount < jobs.size()) {
            for (Job j : jobs) if (j.badReason == null) todo.add(j);
            reconvert = !todo.isEmpty();
        }
        if (todo.isEmpty()) {
            toast(jobs.isEmpty() ? "先选文件"
                : "剩下的 " + badCount + " 个文件已损坏，已跳过，建议删除后重新下载");
            return;
        }
        if (reconvert) toast("二次转换 " + todo.size() + " 首，保存时覆盖第一次的文件");
        running = true;
        pickBtn.setEnabled(false); startBtn.setEnabled(false);
        startBtn.setText("转换中…");
        progress.setVisibility(View.VISIBLE);
        progress.setMax(todo.size()); progress.setProgress(0);
        final int mode = formatMode;
        exec.execute(() -> {
            int done = 0, ok = 0;
            for (Job j : todo) {
                if (j.cancelled) continue; // 已点✕取消移除，绝不自动转
                convertCurrent = j;
                j.state = 1; j.msg = "转换中";
                runOnUiThread(() -> refreshRow(j));
                try {
                    // 转换后验证没通过会自动重试一次，源文件本身坏的不重试
                    // 各平台加密格式/三维声服务器没解码器，强制本地解密/解码
                    // MP3/FLAC 等本地没编码器的格式走云端；加密/三维声
                    // 先本地解密/解码（走缓存）再上传普通音频转码，
                    // 不再像旧版选 MP3 实际拿到 M4A。
                    try {
                        if (j.isVideo) extractVideoOne(j);
                        else if (useServerConvert(j, mode)) convertCloudOne(j, mode);
                        else convertOne(j, mode);
                    } catch (Exception first) {
                        // 只有验证没通过才重试；解码/网络失败重试只会
                        // 整首重解一遍（旧版转换等 10 分钟的元凶之一）
                        String fm = first.getMessage();
                        if (j.badReason != null || fm == null || !fm.contains("验证")) throw first;
                        runOnUiThread(() -> { j.msg = "验证没通过，自动重试中"; refreshRow(j); });
                        if (j.isVideo) extractVideoOne(j);
                        else if (useServerConvert(j, mode)) convertCloudOne(j, mode);
                        else convertOne(j, mode);
                    }
                    if (j.cancelled) { // 转换中被取消移除：丢弃结果不复活
                        if (j.tmpResult != null) j.tmpResult.delete();
                        for (File f : j.resultFiles) f.delete();
                        j.state = 0;
                    } else {
                        j.state = 2; j.msg = "完成 · " + (j.outName == null ? "" : extOf(j.outName).toUpperCase(Locale.ROOT) + " · ") + "已验证可播 · 待保存"
                            + (j.verifyNote == null ? "" : "（" + j.verifyNote + "）"); ok++;
                    }
                } catch (OutOfMemoryError e) {
                    System.gc();
                    if (j.cancelled) { j.state = 0; }
                    else {
                    j.state = 3;
                    j.msg = "失败：文件太大内存不足，已跳过这首（其它首继续）";
                    runOnUiThread(() -> toast(j.name + " 太大内存不足，已跳过"));
                    }
                } catch (Exception e) {
                    if (j.cancelled) { j.state = 0; }
                    else {
                    j.state = 3;
                    final String em = e.getMessage();
                    j.msg = "失败：" + (em == null ? "转换失败" : em);
                    runOnUiThread(() -> toast(j.name + " 转换失败，原因看这一行"));
                    }
                }
                if (convertCurrent == j) convertCurrent = null;
                done++;
                final int d = done;
                runOnUiThread(() -> { refreshRow(j); progress.setProgress(d); });
            }
            final int okF = ok, total = todo.size();
            runOnUiThread(() -> {
                running = false; convertCurrent = null;
                normalizeStaleStates(); refreshStemsSongList();
                pickBtn.setEnabled(true); startBtn.setEnabled(true);
                startBtn.setText("开始转换（输出 " + CONVERT_FMTS[formatMode] + "）");
                progress.setVisibility(View.GONE);
                statusTv.setText("转换完成 " + okF + "/" + total + "。不会自动保存，点每行「保存」存单个，或点「全部保存到输出目录」。");
                btnReady(saveAllBtn, "全部保存到输出目录");
                saveAllBtn.setVisibility(okF > 0 ? View.VISIBLE : View.GONE);
            });
        });
    }

    void extractVideoOne(Job j) throws Exception {
        File resDir = new File(getCacheDir(), "results");
        VideoAudio.Result r = VideoAudio.extract(this, j.uri, resDir,
            (pct, msg) -> runOnUiThread(() -> { j.msg = msg; refreshRow(j); }));
        if (r.cover != null && r.cover.length > 0) j.cover = r.cover;
        if (r.durationMs > 0) j.metaDurationMs = r.durationMs;
        String base = safeName(j.title != null && !j.title.isEmpty()
            ? j.title : stripExt(j.name));
        String outName0 = base + "." + r.ext;
        File rf = new File(resDir, System.nanoTime() + "_" + outName0);
        copyFile(r.file, rf);
        r.file.delete();
        // 歌名写视频名、封面用视频帧，统一嵌标签
        AudioTags.embedInPlace(rf, r.ext, base, j.artist, j.album, j.cover);
        AudioCheck.Result post = AudioCheck.checkFile(rf, false, j.metaDurationMs);
        if (!post.ok) {
            rf.delete();
            throw new Exception("提取后验证没通过：" + post.reason);
        }
        j.verifyNote = (r.lossless ? "音轨无损直出" : "音轨转码提取")
            + (post.note == null ? "" : " · " + post.note);
        j.outName = outName0;
        j.tmpResult = rf;
        j.saved = false; j.outUri = null;
        runOnUiThread(() -> refreshRow(j));
    }

    void convertOne(Job j, int mode) throws Exception {
        // 全流式：超清母带几百 MB 也不整文件进内存（旧版 readAll+validate整拷贝+decrypt整拷贝爆内存闪退）
        boolean isNcm = j.name.toLowerCase(Locale.ROOT).endsWith(".ncm")
            || "av3a".equals(j.fmt) && EncryptedAudio.isEncrypted(j.name);
        // 扩展名被改/没扩展名的 NCM 与裸三维声：按文件头自动识别
        if (!isNcm && !EncryptedAudio.isEncrypted(j.name)) {
            try {
                byte[] h = readAll(j.uri, 1024 * 1024);
                if (h.length >= 8 && h[0] == 'C' && h[1] == 'T' && h[2] == 'E'
                        && h[3] == 'N' && h[4] == 'F' && h[5] == 'D'
                        && h[6] == 'A' && h[7] == 'M') isNcm = true;
                else if (AudioCheck.isAv3a(h)) j.fmt = "av3a";
            } catch (Exception ignored) {}
        }
        File tmpIn = new File(getCacheDir(), "in_" + System.nanoTime() + ".bin");
        File tmpOut = null;
        String srcFmt;
        try {
            if (isNcm || EncryptedAudio.isEncrypted(j.name)) {
                // ncm（含三维声 av3a 本地解码）/ QQ / 酷狗 / 酷我：统一本地解密
                Ncm.Meta[] metaOut = new Ncm.Meta[1];
                srcFmt = EncryptedAudio.decryptAny(this, j.uri, j.name, tmpIn, metaOut,
                    (pct, msg) -> runOnUiThread(() -> { j.msg = msg; refreshRow(j); }));
                Ncm.Meta m = metaOut[0];
                if (m != null) {
                    if (m.title != null) j.title = m.title;
                    if (m.artist != null) j.artist = m.artist;
                    if (m.album != null) j.album = m.album;
                    if (m.cover != null) j.cover = m.cover;
                    if (m.albumPic != null) j.albumPic = m.albumPic;
                    j.metaDurationMs = m.durationMs;
                }
                fillMetaFromAudio(j, tmpIn);
            } else {
                byte[] head = readAll(j.uri, 1024 * 1024);
                AudioCheck.Result pre = AudioCheck.checkHeader(head, j.size > 0 ? j.size : head.length, j.name);
                if (!pre.ok) {
                    j.badReason = pre.reason;
                    throw new Exception(AudioCheck.isAv3aMsg(pre.reason)
                        ? pre.reason : "这个文件已损坏：" + pre.reason);
                }
                srcFmt = pre.format;
                try (InputStream in = openUri(j.uri);
                     OutputStream os = new BufferedOutputStream(new FileOutputStream(tmpIn), 262144)) {
                    byte[] buf = new byte[262144]; int n;
                    while ((n = in.read(buf)) > 0) os.write(buf, 0, n);
                }
                if ("av3a".equals(srcFmt)) {
                    File wav = new File(getCacheDir(), "av3a_" + System.nanoTime() + ".wav");
                    try {
                        Av3aDecoder.decode(this, tmpIn, wav,
                            (pct, msg) -> runOnUiThread(() -> { j.msg = msg; refreshRow(j); }));
                        copyFile(wav, tmpIn);
                        srcFmt = "wav";
                    } finally { wav.delete(); }
                }
            }
            if (j.cover == null || j.cover.length == 0) {
                fillMetaFromAudio(j, tmpIn);
                if ((j.cover == null || j.cover.length == 0) && j.albumPic != null)
                    j.cover = downloadCover(j.albumPic);
            }
            String base = safeName(j.title != null && !j.title.isEmpty() ? j.title : stripExt(j.name));
            if (j.artist != null && !j.artist.isEmpty() && !base.contains(j.artist)) base = safeName(j.artist + " - " + base);
            File resDir = new File(getCacheDir(), "results");
            if (!resDir.exists()) resDir.mkdirs();
            String outExt; File rf;
            boolean wasAv3a = Boolean.TRUE.equals(EncryptedAudio.lastWasAv3a.get())
                || "av3a".equals(j.fmt);
            if (mode == 0 && wasAv3a) {
                // 普通播放器没有 av3a 解码器、播不了三维声原文件；
                // 原格式转换默认出普通 M4A（嵌封面标签），哪都能播
                outExt = "m4a";
                tmpOut = new File(getCacheDir(), "out_" + System.nanoTime() + ".m4a");
                runOnUiThread(() -> { j.msg = "三维声转普通 M4A 中（普通播放器可播）"; refreshRow(j); });
                Transcoder.toM4a(tmpIn, tmpOut);
                String outName0 = base + ".m4a";
                rf = new File(resDir, System.nanoTime() + "_" + outName0);
                copyFile(tmpOut, rf);
                j.outName = outName0;
                j.verifyNote = "三维声已转普通 M4A，普通播放器可播";
            } else if (mode == 0) {
                outExt = srcFmt == null || srcFmt.isEmpty() ? extOf(j.name) : srcFmt;
                String outName0 = base + "." + outExt;
                rf = new File(resDir, System.nanoTime() + "_" + outName0);
                copyFile(tmpIn, rf);
                j.outName = outName0;
            } else {
                outExt = mode == 1 ? "wav" : "m4a";
                tmpOut = new File(getCacheDir(), "out_" + System.nanoTime() + "." + outExt);
                if (mode == 1) Transcoder.toWav(tmpIn, tmpOut);
                else Transcoder.toM4a(tmpIn, tmpOut);
                String outName0 = base + "." + outExt;
                rf = new File(resDir, System.nanoTime() + "_" + outName0);
                copyFile(tmpOut, rf);
                j.outName = outName0;
            }
            // 所有输出统一嵌歌名/歌手/专辑/封面（原格式直出也不例外，
            // 以前只有 MP3 嵌、FLAC 直出封面全丢）
            AudioTags.embedInPlace(rf, outExt, j.title, j.artist, j.album, j.cover);
            AudioCheck.Result post = AudioCheck.checkFile(rf, false, j.metaDurationMs);
            if (!post.ok) {
                rf.delete();
                throw new Exception("转换后验证没通过：" + post.reason);
            }
            if (post.note != null)
                j.verifyNote = j.verifyNote == null ? post.note
                    : j.verifyNote + " · " + post.note;
            j.tmpResult = rf;
            j.saved = false; j.outUri = null;
        } finally {
            tmpIn.delete();
            if (tmpOut != null) tmpOut.delete();
        }
    }

    String outDirDisplay() {
        String saved = getSharedPreferences("ncm", MODE_PRIVATE).getString("out_tree_uri", null);
        if (saved == null) return "Download/Yousj音乐转换器/（默认）";
        if (saved.startsWith("file://")) {
            String path = Uri.parse(saved).getPath();
            if (path != null) {
                int i = path.indexOf("/Download/");
                return (i >= 0 ? path.substring(i + 1) : path) + "/";
            }
        }
        try {
            String docId = DocumentsContract.getTreeDocumentId(Uri.parse(saved));
            String path = docId.contains(":") ? docId.substring(docId.indexOf(':') + 1) : docId;
            return path + "/";
        } catch (Exception e) { return "已选目录"; }
    }

    void requestOutTree() {
        // 优先拉起系统文件管理器选输出目录，拉不起回退原生 SAF
        FilePicker.pickDirectory(this, REQ_OUT_TREE, true, null);
    }

    void saveOne(Job j) {
        if (j.saving) return; // 已保存可再次保存，同名覆盖
        if (j.tmpResult == null) { toast("还没有可保存的结果，先转换"); return; }
        j.saving = true;
        btnBusy(j.saveBtn, "保存中…");
        j.msg = "保存中…"; j.stateTv.setText(j.msg); j.stateTv.setTextColor(AMBER);
        ioExec.execute(() -> {
            try {
                int n = saveJobResults(j, (done, total) -> runOnUiThread(() -> {
                    String t = progressText("保存中", done, total);
                    j.saveBtn.setText(t); j.stateTv.setText(t);
                }));
                j.saved = true; j.msg = "已保存 · 点开播放";
                runOnUiThread(() -> {
                    j.saving = false;
                    btnReady(j.saveBtn, "覆盖保存");
                    refreshRow(j); toast("已保存 " + n + " 个文件到 " + outDirDisplay());
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    j.saving = false;
                    j.msg = "保存失败：" + errMsg(e) + "，点「重试保存」再试";
                    j.stateTv.setText(j.msg); j.stateTv.setTextColor(RED);
                    btnReady(j.saveBtn, "重试保存");
                    toast("保存失败：" + errMsg(e) + "，点「重试保存」再试");
                });
            }
        });
    }

    // 流式拷贝保存（不再整文件读进内存），cb 报累计进度
    int saveJobResults(Job j, BytesCb cb) throws Exception {
        String savedTree = getSharedPreferences("ncm", MODE_PRIVATE).getString("out_tree_uri", null);
        List<File> files = !j.resultFiles.isEmpty() ? j.resultFiles
            : java.util.Collections.singletonList(j.tmpResult);
        List<String> names = !j.resultFiles.isEmpty() ? j.resultNames
            : java.util.Collections.singletonList(j.outName);
        long total = 0;
        for (File f : files) total += f.length();
        final long totalF = total;
        long[] base = {0};
        int n = 0;
        for (int i = 0; i < files.size(); i++) {
            File src = files.get(i); String name = names.get(i);
            final long b = base[0];
            BytesCb sub = cb == null ? null : (done, t) -> cb.onBytes(b + done, totalF);
            Uri uri = savedTree != null ? saveFileToTree(Uri.parse(savedTree), name, src, sub)
                : saveFileToDownloads(name, src, sub);
            // 保存后回读验证，坏了删掉已存副本明确报错，不留播不了的文件
            AudioCheck.Result post = AudioCheck.checkUri(this, uri, name);
            if (!post.ok) {
                try {
                    if ("file".equals(uri.getScheme())) new File(uri.getPath()).delete();
                    else getContentResolver().delete(uri, null, null);
                } catch (Exception ignored) {}
                throw new Exception("保存后验证没通过，已删掉坏副本：" + post.reason);
            }
            if (n == 0) j.outUri = uri;
            base[0] += src.length();
            n++;
        }
        return n;
    }

    void saveAll() {
        if (saveAllRunning) { toast("正在全部保存，稍等一下"); return; }
        List<Job> todo = new ArrayList<>();
        for (Job j : jobs) if (j.state == 2 && !j.saving) todo.add(j); // 已保存的也覆盖重存
        if (todo.isEmpty()) { toast("没有待保存的"); return; }
        saveAllRunning = true;
        btnBusy(saveAllBtn, "保存中 0/" + todo.size());
        statusTv.setText("正在保存 " + todo.size() + " 首到 " + outDirDisplay() + "…");
        ioExec.execute(() -> {
            int ok = 0; String firstErr = null;
            for (int i = 0; i < todo.size(); i++) {
                Job j = todo.get(i);
                final int idx = i;
                j.saving = true;
                runOnUiThread(() -> {
                    btnBusy(j.saveBtn, "保存中…");
                    j.msg = "保存中…"; j.stateTv.setText(j.msg); j.stateTv.setTextColor(AMBER);
                    saveAllBtn.setText("保存中 " + idx + "/" + todo.size());
                });
                try {
                    saveJobResults(j, (done, total) -> runOnUiThread(() -> {
                        String t = progressText("保存中", done, total);
                        j.saveBtn.setText(t); j.stateTv.setText(t);
                        saveAllBtn.setText("保存中 " + idx + "/" + todo.size()
                            + (total > 0 ? " · " + Math.min(100, done * 100 / total) + "%" : ""));
                    }));
                    j.saved = true; j.msg = "已保存 · 点开播放"; ok++;
                } catch (Exception e) {
                    if (firstErr == null) firstErr = errMsg(e);
                    j.msg = "保存失败：" + errMsg(e) + "，点「重试保存」再试";
                    runOnUiThread(() -> {
                        j.stateTv.setText(j.msg); j.stateTv.setTextColor(RED);
                        btnReady(j.saveBtn, "重试保存");
                    });
                }
                j.saving = false;
                final int okNow = ok;
                runOnUiThread(() -> {
                    if (j.saved) { btnReady(j.saveBtn, "覆盖保存"); refreshRow(j); }
                    saveAllBtn.setText("保存中 " + okNow + "/" + todo.size());
                });
            }
            final int okF = ok; final String errF = firstErr;
            runOnUiThread(() -> {
                saveAllRunning = false;
                boolean allDone = okF == todo.size();
                btnReady(saveAllBtn, "全部保存到输出目录");
                saveAllBtn.setEnabled(true);
                statusTv.setText("已保存 " + okF + "/" + todo.size() + " 到 " + outDirDisplay()
                    + (errF == null ? "" : "，失败原因：" + errF + "（失败行可点重试）"));
                toast(allDone ? "全部保存好了（" + okF + " 首）"
                    : "保存了 " + okF + "/" + todo.size() + "，失败的点行上「重试保存」");
            });
        });
    }

    Uri saveFileToTree(Uri tree, String name, File src, BytesCb cb) throws Exception {
        if ("file".equals(tree.getScheme())) {
            // 厂商文件管理器选的本地目录，直接写文件
            File dir = new File(tree.getPath());
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, name);
            try (InputStream is = new FileInputStream(src);
                 OutputStream os = new FileOutputStream(f)) {
                copyWithProgress(is, os, src.length(), cb);
            }
            return Uri.fromFile(f);
        }
        String rootId = DocumentsContract.getTreeDocumentId(tree);
        Uri rootDoc = DocumentsContract.buildDocumentUriUsingTree(tree, rootId);
        // 二次转换覆盖：先删输出目录里同名旧文件，否则 createDocument
        // 会生成「歌名 (1).mp3」副本，旧文件还留着没封面那份
        try {
            Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(tree, rootId);
            try (Cursor c = getContentResolver().query(children,
                    new String[]{DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                    null, null, null)) {
                if (c != null) while (c.moveToNext()) {
                    if (name.equals(c.getString(1))) {
                        Uri old = DocumentsContract.buildDocumentUriUsingTree(tree, c.getString(0));
                        try { DocumentsContract.deleteDocument(getContentResolver(), old); }
                        catch (Exception ignored) {}
                    }
                }
            }
        } catch (Exception ignored) {}
        Uri created = DocumentsContract.createDocument(
            getContentResolver(), rootDoc, mimeOf(name), name);
        if (created == null) throw new Exception("在输出目录建不了文件");
        try (OutputStream os = getContentResolver().openOutputStream(created);
             InputStream is = new FileInputStream(src)) {
            if (os == null) throw new Exception("写不进输出目录");
            copyWithProgress(is, os, src.length(), cb);
        }
        return created;
    }

    Uri saveFileToDownloads(String name, File src, BytesCb cb) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            // 二次转换覆盖：先删 Download/Yousj音乐转换器 里同名旧文件，
            // 否则 MediaStore insert 会生成「歌名 (1).mp3」副本
            try {
                getContentResolver().delete(MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    MediaStore.Downloads.DISPLAY_NAME + "=? AND "
                        + MediaStore.Downloads.RELATIVE_PATH + " LIKE ?",
                    new String[]{name, Environment.DIRECTORY_DOWNLOADS + "/Yousj音乐转换器%"});
            } catch (Exception ignored) {}
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
            cv.put(MediaStore.Downloads.MIME_TYPE, mimeOf(name));
            cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Yousj音乐转换器");
            cv.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new Exception("保存失败（建不了文件）");
            try (OutputStream os = getContentResolver().openOutputStream(uri);
                 InputStream is = new FileInputStream(src)) {
                if (os == null) throw new Exception("保存失败（写不进去）");
                copyWithProgress(is, os, src.length(), cb);
            } catch (Exception e) {
                try { getContentResolver().delete(uri, null, null); } catch (Exception ignored) {}
                throw e;
            }
            cv.clear(); cv.put(MediaStore.Downloads.IS_PENDING, 0);
            getContentResolver().update(uri, cv, null, null);
            return uri;
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Yousj音乐转换器");
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, name);
            try (InputStream is = new FileInputStream(src);
                 OutputStream os = new FileOutputStream(f)) {
                copyWithProgress(is, os, src.length(), cb);
            }
            return Uri.fromFile(f);
        }
    }

    byte[] readAll(Uri uri, int limit) throws Exception {
        try (InputStream is = getContentResolver().openInputStream(uri)) {
            if (is == null) throw new Exception("读不到文件");
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[65536]; int n;
            while ((n = is.read(buf)) > 0) {
                bos.write(buf, 0, n);
                if (limit > 0 && bos.size() >= limit) break;
            }
            return bos.toByteArray();
        }
    }

    InputStream openUri(Uri uri) throws Exception {
        InputStream in = "file".equals(uri.getScheme())
            ? new FileInputStream(new File(uri.getPath()))
            : getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("读不到文件");
        return in;
    }
    static void copyFile(File src, File dst) throws Exception {
        try (InputStream is = new FileInputStream(src);
             OutputStream os = new BufferedOutputStream(new FileOutputStream(dst), 262144)) {
            byte[] buf = new byte[262144]; int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
        }
    }

    File writeTemp(byte[] bytes, String suffix) throws Exception {
        File f = new File(getCacheDir(), "in_" + System.nanoTime() + suffix);
        try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(bytes); }
        return f;
    }

    static byte[] readFile(File f) throws Exception {
        try (FileInputStream is = new FileInputStream(f)) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[65536]; int n;
            while ((n = is.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toByteArray();
        }
    }

    String queryName(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (i >= 0 && c.getString(i) != null) return c.getString(i);
            }
        } catch (Exception ignored) {}
        String p = uri.getLastPathSegment();
        if (p == null) return "未知文件";
        try { p = Uri.decode(p); } catch (Exception ignored) {}
        int slash = p.lastIndexOf('/');
        return slash >= 0 ? p.substring(slash + 1) : p;
    }

    long querySize(Uri uri) {
        try (Cursor c = getContentResolver().query(uri, null, null, null, null)) {
            if (c != null && c.moveToFirst()) {
                int i = c.getColumnIndex(OpenableColumns.SIZE);
                if (i >= 0) return c.getLong(i);
            }
        } catch (Exception ignored) {}
        return 0;
    }

    // ---------- ② AI 分轨（云端后端） ----------
    Button segTab(String label, int idx) {
        Button b = new Button(this);
        b.setText(label); b.setTextSize(14); b.setAllCaps(false);
        b.setMinHeight(0); b.setMinimumHeight(0); b.setMinWidth(0); b.setMinimumWidth(0);
        b.setPadding(0, 0, 0, 0);
        b.setOnClickListener(v -> showPage(idx));
        return b;
    }

    void showPage(int idx) {
        currentTab = idx;
        if (pageConvert != null) pageConvert.setVisibility(idx == 0 ? View.VISIBLE : View.GONE);
        if (pageRepair != null) pageRepair.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        if (pageStems != null) pageStems.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        if (pagePlayer != null) pagePlayer.setVisibility(idx == 3 ? View.VISIBLE : View.GONE);
        Button[] tabs = {tab1Btn, tab4Btn, tab2Btn, tab3Btn};
        for (int i = 0; i < tabs.length; i++) {
            if (tabs[i] == null) continue;
            boolean sel = i == idx;
            tabs[i].setBackground(bg(sel ? AMBER : Color.TRANSPARENT, 11, 0, 0));
            tabs[i].setTextColor(sel ? BG : MUTED);
            tabs[i].setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
        if (idx == 1) { refreshRepairSongList(); refreshRepairSelText(); if (repairOutDirTv != null) repairOutDirTv.setText("保存到：" + outDirDisplay()); }
        if (idx == 2) { refreshStemsSongList(); if (stemsOutDirTv != null) stemsOutDirTv.setText("保存到：" + outDirDisplay()); }
        if (idx == 3) refreshPlayerList();
        if (scrollView != null) scrollView.post(() -> scrollView.scrollTo(0, 0));
    }

    void setTabStyle(boolean first) { showPage(first ? 0 : 2); }

    Button toggleRow(String title, String desc) {
        Button b = new Button(this);
        b.setTag(new String[]{title, desc});
        b.setTextSize(14); b.setAllCaps(false);
        b.setGravity(Gravity.START | Gravity.CENTER_VERTICAL);
        b.setMinHeight(0); b.setMinimumHeight(0);
        b.setPadding(dp(16), dp(10), dp(16), dp(10));
        b.setLineSpacing(dp(3), 1f);
        b.setLayoutParams(new LinearLayout.LayoutParams(-1, dp(58)));
        return b;
    }
    void styleToggle(Button b, boolean on) {
        if (b == null) return;
        String[] t = (String[]) b.getTag();
        b.setText(t[0] + "　" + (on ? "● 开" : "○ 关") + "\n" + t[1]);
        b.setTextColor(on ? AMBER : INK);
        b.setBackground(bg(on ? CARD2 : CARD, 14, on ? AMBER : LINE, 1));
    }
    void refreshConvertToggles() {
        styleToggle(convertEnhanceBtn, convertEnhance);
    }

    interface IntSetter { void set(int v); }
    LinearLayout chipRow(String[] names, String[] subs, int[] holder, IntSetter setter) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        List<Button> btns = new ArrayList<>();
        for (int i = 0; i < names.length; i++) {
            final int idx = i;
            Button c = new Button(this);
            c.setText(names[i]);
            c.setTextSize(14); c.setAllCaps(false);
            c.setOnClickListener(v -> {
                if (stemsRunning) return;
                holder[0] = idx; setter.set(idx);
                for (int k = 0; k < btns.size(); k++) {
                    styleChip(btns.get(k), k == holder[0]);
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(46), 1f);
            if (i > 0) lp.leftMargin = dp(8);
            row.addView(c, lp);
            btns.add(c);
        }
        // initial style
        for (int k = 0; k < btns.size(); k++) {
            styleChip(btns.get(k), k == holder[0]);
        }
        return row;
    }

    LinearLayout chipGrid(String[] names, int[] holder, IntSetter setter) {
        LinearLayout grid = new LinearLayout(this);
        grid.setOrientation(LinearLayout.VERTICAL);
        List<Button> btns = new ArrayList<>();
        for (int r = 0; r < (names.length + 3) / 4; r++) {
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            for (int col = 0; col < 4; col++) {
                int idx = r * 4 + col;
                if (idx >= names.length) { row.addView(new View(this), new LinearLayout.LayoutParams(0, dp(46), 1f)); continue; }
                final int ii = idx;
                Button c = new Button(this);
                c.setText(names[idx]); c.setTextSize(13.5f); c.setAllCaps(false);
                c.setOnClickListener(v -> {
                    if (stemsRunning) return;
                    holder[0] = ii; setter.set(ii);
                    for (int k = 0; k < btns.size(); k++) styleChip(btns.get(k), k == holder[0]);
                });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(46), 1f);
                if (col > 0) lp.leftMargin = dp(8);
                row.addView(c, lp);
                btns.add(c);
            }
            if (r > 0) row.setPadding(0, dp(8), 0, 0);
            grid.addView(row);
        }
        for (int k = 0; k < btns.size(); k++) styleChip(btns.get(k), k == holder[0]);
        return grid;
    }

    // ---------- 老歌修复（单独一栏：MP3/NCM 直接放进来修，不用先解密转换） ----------
    void buildRepairSection(LinearLayout root) {
        TextView h = tv("老歌修复", 22, INK, true);
        h.setIncludeFontPadding(false);
        root.addView(h, marginTop(16));
        TextView d = tv("把 MP3 / FLAC / WAV / M4A，或者网易云 .ncm（QQ / 酷狗 / 酷我加密格式也行）直接放进来，Apollo AI 在云端把老歌模糊、发闷的音质修清晰，不用先解密、不用先转换。可多选排队逐首修，4 分钟歌约 50 分钟/首，结果给原版 + 修复版两份，手动保存。没点「开始修复」绝不自动处理。", 13, MUTED, false);
        d.setLineSpacing(dp(3), 1f); d.setPadding(0, dp(7), 0, 0);
        root.addView(d);

        Button pick = bigButton("＋  选择要修复的歌（MP3 / NCM，可多选）", CARD2, INK);
        pick.setOnClickListener(v -> pickFilesForRepair());
        root.addView(pick, marginTop(14));
        Button scan = bigButton("扫描网易云目录找 NCM", CARD, MUTED);
        scan.setOnClickListener(v -> scanNetease(true));
        root.addView(scan, marginTop(8));

        root.addView(sectionLabel("选歌（点选加入修复队列）"), marginTop(16));
        repairSongBox = new LinearLayout(this);
        repairSongBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(repairSongBox, marginTop(8));
        repairSelTv = tv("还没选歌，点上面选 MP3 / NCM，或点列表里的歌加入队列", 13.5f, AMBER, false);
        repairSelTv.setPadding(0, dp(10), 0, 0);
        repairSelTv.setLineSpacing(dp(3), 1f);
        root.addView(repairSelTv);

        root.addView(sectionLabel("修复版输出格式（只管老歌修复）"), marginTop(16));
        final int[] fmtHolder = {repairFormat};
        root.addView(chipRow(new String[]{"FLAC", "WAV", "MP3", "M4A"},
            new String[]{"无损", "无损", "320k", "AAC"}, fmtHolder, v -> repairFormat = v), marginTop(10));
        TextView fmtNote = tv("默认 FLAC：修复补回的细节不被二次压缩吃掉。选 MP3 就是 320k。", 12.5f, MUTED, false);
        fmtNote.setPadding(0, dp(8), 0, 0);
        root.addView(fmtNote);

        repairOutDirTv = tv("保存到：" + outDirDisplay(), 12.5f, MUTED, false);
        root.addView(repairOutDirTv, marginTop(14));
        repairStartBtn = bigButton("开始修复（队列逐首）", AMBER, BG);
        repairStartBtn.setOnClickListener(v -> startRepair());
        root.addView(repairStartBtn, marginTop(16));

        repairProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        repairProgress.setProgressTintList(ColorStateList.valueOf(AMBER));
        repairProgress.setProgressBackgroundTintList(ColorStateList.valueOf(LINE));
        repairProgress.setVisibility(View.GONE);
        root.addView(repairProgress, marginTop(14));

        repairStatusTv = tv("", 13, MUTED, false);
        repairStatusTv.setLineSpacing(dp(3), 1f);
        repairStatusTv.setOnClickListener(v -> {
            CharSequence cur = repairStatusTv.getText();
            if (cur != null && cur.length() > 24) showErrorDialog("修复状态全文", cur.toString());
        });
        root.addView(repairStatusTv, marginTop(10));

        repairSaveAllBtn = bigButton("全部保存到输出目录（原版 + 修复版）", CARD2, AMBER);
        repairSaveAllBtn.setVisibility(View.GONE);
        repairSaveAllBtn.setOnClickListener(v -> saveAllRepair());
        root.addView(repairSaveAllBtn, marginTop(12));
        refreshRepairSongList();
    }

    void refreshRepairSelText() {
        if (repairSelTv == null) return;
        if (repairQueue.isEmpty()) {
            repairSelTv.setText("还没选歌，点上面选 MP3 / NCM，或点列表里的歌加入队列");
        } else {
            StringBuilder sb = new StringBuilder("修复队列 " + repairQueue.size() + " 首：");
            for (int i = 0; i < repairQueue.size(); i++) {
                if (i > 0) sb.append("、");
                Job q = repairQueue.get(i);
                sb.append(q.title != null ? q.title : q.name);
            }
            repairSelTv.setText(sb.toString());
        }
    }

    void refreshRepairSongList() {
        if (repairSongBox == null) return;
        repairSongBox.removeAllViews();
        if (jobs.isEmpty()) {
            repairSongBox.addView(tv("还没有歌。点上面选 MP3 / NCM，或扫描网易云目录。", 13, MUTED, false));
            return;
        }
        for (Job j : jobs) {
            final Job job = j;
            int qi = repairQueue.indexOf(j);
            boolean sel = qi >= 0;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(bg(sel ? CARD2 : CARD, 13, sel ? AMBER : LINE, 1));
            row.setPadding(dp(14), dp(11), dp(10), dp(11));
            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView t = tv(j.title != null ? j.title : j.name, 14, INK, sel);
            t.setMaxLines(1); t.setEllipsize(android.text.TextUtils.TruncateAt.END);
            String note = j == repairCurrent && repairRunning ? " · 修复中"
                : j.state == 2 && sel ? " · 已修复待保存"
                : j.badReason != null ? " · 已损坏" : "";
            TextView sub2 = tv(j.name + (j.size > 0 ? " · " + humanSize(j.size) : "") + note,
                12, note.isEmpty() ? MUTED : AMBER, false);
            sub2.setMaxLines(1); sub2.setEllipsize(android.text.TextUtils.TruncateAt.END);
            texts.addView(t); texts.addView(sub2);
            row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
            TextView mark = tv(j == repairCurrent && repairRunning ? "修复中"
                : sel ? "队列第" + (qi + 1) + "首" : "点选加入", 12.5f, sel ? AMBER : MUTED, sel);
            row.addView(mark);
            Button rm = new Button(this);
            rm.setText("✕"); rm.setTextSize(14); rm.setAllCaps(false);
            rm.setTextColor(RED); rm.setTypeface(Typeface.DEFAULT_BOLD);
            rm.setBackground(bg(CARD2, 10, LINE, 1));
            rm.setMinWidth(0); rm.setMinimumWidth(0); rm.setPadding(0, 0, 0, 0);
            rm.setContentDescription("移除这个文件");
            rm.setOnClickListener(v -> removeJob(job));
            LinearLayout.LayoutParams rmLp = new LinearLayout.LayoutParams(dp(34), dp(34));
            rmLp.leftMargin = dp(8);
            row.addView(rm, rmLp);
            row.setOnClickListener(v -> toggleRepair(job));
            repairSongBox.addView(row, marginTop(repairSongBox.getChildCount() > 0 ? 8 : 0));
        }
    }

    void toggleRepair(Job j) {
        if (repairRunning && j == repairCurrent) { toast("这首正在修复，点✕可取消移除"); return; }
        if (repairRunning && !repairQueue.contains(j)) { toast("正在修复，先等这批修完再加歌"); return; }
        if (j.badReason != null) { showBadDialog(j, "不能修复，建议删除后重新下载"); return; }
        if (j.isVideo) { toast("视频先去 NCM 解密栏提取音频，再拿音频来修复"); return; }
        if (repairQueue.contains(j)) repairQueue.remove(j); else repairQueue.add(j);
        refreshRepairSelText(); refreshRepairSongList();
    }

    void startRepair() {
        if (repairRunning) { toast("正在修复，稍等一下"); return; }
        if (running) { toast("正在转换，等转换完再修复"); return; }
        if (stemsRunning) { toast("正在分轨，等分轨完再修复"); return; }
        List<Job> todo = new ArrayList<>();
        int badCount = 0;
        for (Job j : repairQueue) {
            if (j.badReason != null || j.isVideo) { badCount++; continue; }
            todo.add(j);
        }
        if (todo.isEmpty()) {
            toast(repairQueue.isEmpty() ? "先选要修复的歌（MP3 / NCM 都行）"
                : "队列里剩下的 " + badCount + " 个文件已损坏或为视频，已跳过");
            return;
        }
        final int[] modeMap = {4, 1, 3, 2}; // FLAC/WAV/MP3/M4A -> CONVERT_FMTS 下标
        final int mode = modeMap[Math.max(0, Math.min(repairFormat, 3))];
        repairRunning = true;
        repairStartBtn.setEnabled(false);
        repairStartBtn.setText("修复中…");
        repairProgress.setVisibility(View.VISIBLE);
        repairProgress.setMax(todo.size()); repairProgress.setProgress(0);
        repairStatusTv.setText("开始修复 " + todo.size() + " 首，云端 Apollo 逐首处理，4 分钟歌约 50 分钟/首");
        exec.execute(() -> {
            int done = 0, ok = 0;
            for (Job j : todo) {
                if (j.cancelled) continue;
                repairCurrent = j;
                j.state = 1; j.msg = "修复中：上传并云端修复";
                runOnUiThread(() -> { refreshRow(j); refreshRepairSongList(); });
                try {
                    convertCloudOne(j, mode, true);
                    if (j.cancelled) {
                        if (j.tmpResult != null) j.tmpResult.delete();
                        for (File f : j.resultFiles) f.delete();
                        j.state = 0;
                    } else {
                        j.state = 2;
                        j.msg = "修复完成 · 原版 + 修复版（" + CONVERT_FMTS[mode]
                            + "）已验证可播 · 待保存";
                        ok++;
                    }
                } catch (OutOfMemoryError e) {
                    System.gc();
                    if (j.cancelled) j.state = 0;
                    else { j.state = 3; j.msg = "修复失败：文件太大内存不足，已跳过这首"; }
                } catch (Exception e) {
                    if (j.cancelled) j.state = 0;
                    else {
                        j.state = 3;
                        String em = e.getMessage();
                        j.msg = "修复失败：" + (em == null ? "云端修复失败" : em);
                    }
                }
                if (repairCurrent == j) repairCurrent = null;
                done++;
                final int d = done;
                runOnUiThread(() -> { refreshRow(j); refreshRepairSongList(); repairProgress.setProgress(d); });
            }
            final int okF = ok, total = todo.size();
            runOnUiThread(() -> {
                repairRunning = false; repairCurrent = null;
                repairStartBtn.setEnabled(true);
                repairStartBtn.setText("开始修复（队列逐首）");
                repairProgress.setVisibility(View.GONE);
                repairStatusTv.setText("修复完成 " + okF + "/" + total
                    + "。不会自动保存，点下面「全部保存」把原版 + 修复版一起存到输出目录。");
                btnReady(repairSaveAllBtn, "全部保存到输出目录（原版 + 修复版）");
                repairSaveAllBtn.setVisibility(okF > 0 ? View.VISIBLE : View.GONE);
                refreshRepairSongList();
            });
        });
    }

    void saveAllRepair() {
        List<Job> todo = new ArrayList<>();
        for (Job j : repairQueue) if (j.state == 2 && !j.saving) todo.add(j);
        if (todo.isEmpty()) { toast("没有待保存的修复结果"); return; }
        btnBusy(repairSaveAllBtn, "保存中 0/" + todo.size());
        repairStatusTv.setText("正在保存 " + todo.size() + " 首（原版 + 修复版）到 " + outDirDisplay() + "…");
        ioExec.execute(() -> {
            int ok = 0; String firstErr = null;
            for (int i = 0; i < todo.size(); i++) {
                Job j = todo.get(i);
                final int idx = i;
                j.saving = true;
                runOnUiThread(() -> repairSaveAllBtn.setText("保存中 " + idx + "/" + todo.size()));
                try {
                    saveJobResults(j, (doneB, totalB) -> runOnUiThread(() ->
                        repairStatusTv.setText(progressText("保存中", doneB, totalB))));
                    j.saved = true; j.msg = "已保存 · 原版 + 修复版"; ok++;
                } catch (Exception e) {
                    if (firstErr == null) firstErr = errMsg(e);
                    j.msg = "保存失败：" + errMsg(e);
                }
                j.saving = false;
                runOnUiThread(() -> refreshRow(j));
            }
            final int okF = ok; final String errF = firstErr;
            runOnUiThread(() -> {
                btnReady(repairSaveAllBtn, "全部保存到输出目录（原版 + 修复版）");
                repairSaveAllBtn.setEnabled(true);
                repairStatusTv.setText("已保存 " + okF + "/" + todo.size() + " 到 " + outDirDisplay()
                    + (errF == null ? "" : "，失败原因：" + errF));
                toast(okF == todo.size() ? "全部保存好了（" + okF + " 首，原版 + 修复版）"
                    : "保存了 " + okF + "/" + todo.size() + "，失败原因看状态行");
                refreshRepairSongList();
            });
        });
    }

    void buildStemsSection(LinearLayout root) {
        stemsBox = new LinearLayout(this);
        stemsBox.setOrientation(LinearLayout.VERTICAL);
        TextView h = tv("AI 人声分轨", 22, INK, true);
        h.setIncludeFontPadding(false);
        stemsBox.addView(h, marginTop(16));
        TextView d = tv("可多选排队：点选多首加入队列，一次开始逐首分轨。云端 AI 分出原曲 / 人声 / 鼓点 / 贝斯 / 伴奏乐器 / 纯伴奏。NCM 会先解密，再分轨。4 分钟歌约 25–30 分钟/首，结果手动逐条保存。", 13, MUTED, false);
        d.setLineSpacing(dp(3), 1f); d.setPadding(0, dp(7), 0, 0);
        stemsBox.addView(d);

        stemsBox.addView(sectionLabel("选歌"), marginTop(16));
        stemsSongBox = new LinearLayout(this);
        stemsSongBox.setOrientation(LinearLayout.VERTICAL);
        stemsBox.addView(stemsSongBox, marginTop(8));
        stemsSelTv = tv("还没选歌，点上面多选加入队列，或手动选文件（可多选）", 13.5f, AMBER, false);
        stemsSelTv.setPadding(0, dp(10), 0, 0);
        stemsBox.addView(stemsSelTv);
        Button pick = bigButton("＋  用系统文件管理器多选要分轨的歌曲", CARD2, INK);
        pick.setOnClickListener(v -> pickFiles(true));
        stemsBox.addView(pick, marginTop(10));
        Button scan2 = bigButton("扫描网易云目录找 NCM", CARD, MUTED);
        scan2.setOnClickListener(v -> scanNetease(true));
        stemsBox.addView(scan2, marginTop(8));

        stemsBox.addView(sectionLabel("分轨输出格式（只管分轨，不管转换）"), marginTop(16));
        final int[] fmtHolder = {stemsFormat};
        stemsBox.addView(chipGrid(new String[]{"FLAC","WAV","MP3","M4A","MP4","OGG","OPUS","WEBM"},
            fmtHolder, v -> stemsFormat = v), marginTop(10));

        stemsBox.addView(sectionLabel("质量"), marginTop(14));
        final int[] qHolder = {stemsQuality};
        stemsBox.addView(chipRow(new String[]{"标准", "最高质量"},
            new String[]{"约25–30分钟", "约40–45分钟"}, qHolder, v -> stemsQuality = v), marginTop(10));

        final Button enhBtn = bigButton("", CARD, INK);
        Runnable refreshEnh = () -> {
            enhBtn.setText(stemsEnhance ? "Yousj Enhance 音质增强 · 开" : "Yousj Enhance 音质增强 · 关");
            enhBtn.setBackground(bg(stemsEnhance ? CARD2 : CARD, 13, stemsEnhance ? AMBER : LINE, 1));
            enhBtn.setTextColor(stemsEnhance ? AMBER : INK);
        };
        enhBtn.setOnClickListener(v -> { if (stemsRunning) toast("正在分轨，分轨完再改增强"); else { stemsEnhance = !stemsEnhance; refreshEnh.run(); } });
        refreshEnh.run();
        stemsBox.addView(enhBtn, marginTop(12));

        stemsOutDirTv = tv("保存到：" + outDirDisplay(), 12.5f, MUTED, false);
        stemsBox.addView(stemsOutDirTv, marginTop(14));
        stemsStartBtn = bigButton("开始 AI 分轨（队列逐首）", AMBER, BG);
        stemsStartBtn.setOnClickListener(v -> startStems());
        stemsBox.addView(stemsStartBtn, marginTop(16));

        stemsProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        stemsProgress.setMax(100);
        stemsProgress.setVisibility(View.GONE);
        stemsBox.addView(stemsProgress, marginTop(14));

        stemsStatusTv = tv("", 13, MUTED, false);
        stemsStatusTv.setLineSpacing(dp(3), 1f);
        stemsStatusTv.setOnClickListener(v -> {
            CharSequence cur = stemsStatusTv.getText();
            if (cur != null && cur.length() > 24) showErrorDialog("分轨状态全文", cur.toString());
        });
        stemsBox.addView(stemsStatusTv, marginTop(10));
        stemsElapsedTv = tv("", 14, AMBER, true);
        stemsBox.addView(stemsElapsedTv, marginTop(6));

        stemsSaveAllBtn = bigButton("全部保存到输出目录", CARD2, AMBER);
        stemsSaveAllBtn.setVisibility(View.GONE);
        stemsSaveAllBtn.setOnClickListener(v -> saveAllStems());
        stemsBox.addView(stemsSaveAllBtn, marginTop(12));

        stemsResultsBox = new LinearLayout(this);
        stemsResultsBox.setOrientation(LinearLayout.VERTICAL);
        stemsBox.addView(stemsResultsBox, marginTop(12));

        root.addView(stemsBox);
        restoreStemResults(); // 关 App 重开分轨结果还在（旧版只存内存，重启就消失）
    }

    // 分轨结果持久化：完成即落盘记录（jobId+文件名），重开恢复列表并核对云端状态；
    // 已过期/失败的行明说原因，不静默消失。未登录也保（旧版未登录重启必丢）。
    void persistStemResults() {
        try {
            JSONArray arr = new JSONArray();
            for (StemFile sf : stemFiles) {
                JSONObject o = new JSONObject();
                o.put("jobId", sf.jobId); o.put("name", sf.name);
                o.put("label", sf.label); o.put("size", sf.size);
                o.put("title", sf.title == null ? "" : sf.title);
                o.put("artist", sf.artist == null ? "" : sf.artist);
                o.put("album", sf.album == null ? "" : sf.album);
                o.put("saved", sf.saved);
                arr.put(o);
            }
            getSharedPreferences("stems_results", MODE_PRIVATE).edit()
                .putString("files", arr.toString()).apply();
        } catch (Exception ignored) {}
    }

    void persistPendingStem(String jid, String song) {
        try {
            SharedPreferences sp = getSharedPreferences("stems_results", MODE_PRIVATE);
            JSONArray arr = new JSONArray(sp.getString("pending", "[]"));
            JSONObject o = new JSONObject();
            o.put("jobId", jid); o.put("song", song);
            o.put("created", System.currentTimeMillis());
            arr.put(o);
            sp.edit().putString("pending", arr.toString()).apply();
        } catch (Exception ignored) {}
    }

    void clearPendingStem(String jid) {
        try {
            SharedPreferences sp = getSharedPreferences("stems_results", MODE_PRIVATE);
            JSONArray arr = new JSONArray(sp.getString("pending", "[]"));
            JSONArray keep = new JSONArray();
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o != null && !jid.equals(o.optString("jobId"))) keep.put(o);
            }
            sp.edit().putString("pending", keep.toString()).apply();
        } catch (Exception ignored) {}
    }

    void restoreStemResults() {
        try {
            SharedPreferences sp = getSharedPreferences("stems_results", MODE_PRIVATE);
            JSONArray arr = new JSONArray(sp.getString("files", "[]"));
            for (int i = 0; i < arr.length(); i++) {
                JSONObject o = arr.optJSONObject(i);
                if (o == null) continue;
                StemFile sf = new StemFile();
                sf.jobId = o.optString("jobId"); sf.name = o.optString("name");
                sf.label = o.optString("label", sf.name); sf.size = o.optLong("size");
                sf.title = o.optString("title"); sf.artist = o.optString("artist");
                sf.album = o.optString("album"); sf.saved = o.optBoolean("saved");
                stemFiles.add(sf);
                stemsResultsBox.addView(buildStemRow(sf), marginTop(10));
                if (sf.saved && sf.saveBtn != null) sf.saveBtn.setVisibility(View.GONE);
                if (sf.saved && sf.stateTv != null) sf.stateTv.setText("已保存 · 点行播放");
            }
            if (!stemFiles.isEmpty()) {
                btnReady(stemsSaveAllBtn, "全部保存到输出目录");
                stemsSaveAllBtn.setVisibility(View.VISIBLE);
                stemsStatusTv.setText("上次分轨结果已恢复 " + stemFiles.size()
                    + " 条，点「保存」逐条存。云端结果保留 24 小时。");
                verifyRestoredStems();
            }
            JSONArray pend = new JSONArray(sp.getString("pending", "[]"));
            for (int i = 0; i < pend.length(); i++) {
                JSONObject o = pend.optJSONObject(i);
                if (o != null) watchPendingStem(o.optString("jobId"), o.optString("song", "歌曲"));
            }
        } catch (Exception ignored) {}
    }

    // 恢复后逐个任务核对云端：过期/失败明说，保存按钮收起
    void verifyRestoredStems() {
        ioExec.execute(() -> {
            java.util.Set<String> checked = new java.util.HashSet<>();
            for (StemFile sf : new ArrayList<>(stemFiles)) {
                if (sf.saved || sf.jobId == null || !checked.add(sf.jobId)) continue;
                try {
                    HttpURLConnection conn = (HttpURLConnection)
                        new URL(API_BASE + "/job/" + sf.jobId).openConnection();
                    addAuth(conn);
                    conn.setConnectTimeout(10000); conn.setReadTimeout(15000);
                    int code = conn.getResponseCode();
                    String body = readStream(code >= 200 && code < 300
                        ? conn.getInputStream() : conn.getErrorStream());
                    JSONObject j = new JSONObject(body);
                    String st = j.optString("status", "");
                    String note = null;
                    if (code == 404 || "expired".equals(st) || "deleted".equals(st)
                            || j.optBoolean("expired"))
                        note = "云端已过期删除（结果保留 24 小时），重新分轨即可";
                    else if ("error".equals(st))
                        note = "分轨失败：" + j.optString("message", "服务器没给原因");
                    if (note != null) {
                        final String n = note;
                        runOnUiThread(() -> {
                            for (StemFile x : stemFiles)
                                if (sf.jobId.equals(x.jobId) && !x.saved) {
                                    x.dead = true; x.deadNote = n;
                                    if (x.stateTv != null) x.stateTv.setText(n);
                                    if (x.saveBtn != null) x.saveBtn.setVisibility(View.GONE);
                                }
                        });
                    }
                } catch (Exception ignored) {}
            }
        });
    }

    // App 被杀时还在云端跑的分轨：重开后接着等，完成自动进列表
    void watchPendingStem(final String jid, final String song) {
        if (jid == null || jid.isEmpty()) return;
        ioExec.execute(() -> {
            try {
                JSONObject done = pollJobJson(jid, null);
                JSONArray files = done.optJSONArray("files");
                clearPendingStem(jid);
                if (files == null || files.length() == 0) return;
                List<StemFile> list = new ArrayList<>();
                for (int i = 0; i < files.length(); i++) {
                    JSONObject f = files.getJSONObject(i);
                    StemFile sf = new StemFile();
                    sf.jobId = jid; sf.name = f.optString("name");
                    sf.label = f.optString("label", sf.name);
                    sf.size = f.optLong("size"); sf.title = stripExt(sf.name);
                    list.add(sf);
                }
                runOnUiThread(() -> {
                    for (StemFile sf : list) {
                        boolean dup = false;
                        for (StemFile x : stemFiles)
                            if (jid.equals(x.jobId) && sf.name.equals(x.name)) dup = true;
                        if (!dup) {
                            stemFiles.add(sf);
                            stemsResultsBox.addView(buildStemRow(sf), marginTop(10));
                        }
                    }
                    btnReady(stemsSaveAllBtn, "全部保存到输出目录");
                    stemsSaveAllBtn.setVisibility(View.VISIBLE);
                    stemsStatusTv.setText("「" + song + "」分轨完成，结果已恢复到列表，点「保存」逐条存。");
                    persistStemResults();
                    toast("分轨完成：" + song);
                });
            } catch (Exception e) {
                clearPendingStem(jid);
                runOnUiThread(() -> stemsStatusTv.setText(
                    "上次分轨「" + song + "」没完成：" + errMsg(e)));
            }
        });
    }

    void refreshStemsSelText() {
        if (stemsSelTv == null) return;
        if (stemsQueue.isEmpty()) {
            stemsSelTv.setText("还没选歌，点上面多选加入队列，或手动选文件（可多选）"
                + (running ? "。另有转换在跑，歌行标「转换中」的那是转换、不是分轨，点✕可取消" : ""));
        } else {
            StringBuilder sb = new StringBuilder("分轨队列 " + stemsQueue.size() + " 首：");
            for (int i = 0; i < stemsQueue.size(); i++) {
                if (i > 0) sb.append("、");
                Job q = stemsQueue.get(i);
                sb.append(q.title != null ? q.title : q.name);
            }
            stemsSelTv.setText(sb.toString());
        }
        refreshStemsSongListMarksOnly();
    }
    void refreshStemsSongListMarksOnly() { /* 列表重绘由 refreshStemsSongList 负责，避免递归 */ }

    void refreshStemsSongList() {
        if (stemsSongBox == null) return;
        normalizeStaleStates();
        stemsSongBox.removeAllViews();
        if (jobs.isEmpty()) {
            TextView e = tv("还没有歌。先扫描网易云目录，或手动多选。", 13, MUTED, false);
            stemsSongBox.addView(e);
            return;
        }
        for (Job j : jobs) {
            final Job job = j;
            int qi = stemsQueue.indexOf(j);
            boolean sel = qi >= 0;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(bg(sel ? CARD2 : CARD, 13, sel ? AMBER : LINE, 1));
            row.setPadding(dp(14), dp(11), dp(10), dp(11));
            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView t = tv(j.title != null ? j.title : j.name, 14, INK, sel);
            t.setMaxLines(1); t.setEllipsize(android.text.TextUtils.TruncateAt.END);
            String stateNote = j == stemsCurrent && stemsRunning ? " · 分轨中，点✕可取消"
                : j.state == 1 ? " · 转换中（不是分轨），点✕可取消"
                : j.saving ? " · 保存中，点✕可取消" : "";
            TextView sub2 = tv(j.name + (j.size > 0 ? " · " + humanSize(j.size) : "") + stateNote,
                12, stateNote.isEmpty() ? MUTED : AMBER, false);
            sub2.setMaxLines(1); sub2.setEllipsize(android.text.TextUtils.TruncateAt.END);
            texts.addView(t); texts.addView(sub2);
            row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
            TextView mark = tv(j == stemsCurrent && stemsRunning ? "分轨中"
                : sel ? "队列第" + (qi + 1) + "首" : "点选加入", 12.5f, sel ? AMBER : MUTED, sel);
            row.addView(mark);
            Button rm = new Button(this);
            rm.setText("✕"); rm.setTextSize(14); rm.setAllCaps(false);
            rm.setTextColor(RED); rm.setTypeface(Typeface.DEFAULT_BOLD);
            rm.setBackground(bg(CARD2, 10, LINE, 1));
            rm.setMinWidth(0); rm.setMinimumWidth(0); rm.setPadding(0, 0, 0, 0);
            rm.setContentDescription("移除这个文件");
            rm.setOnClickListener(v -> removeJob(job));
            LinearLayout.LayoutParams rmLp = new LinearLayout.LayoutParams(dp(34), dp(34));
            rmLp.leftMargin = dp(8);
            row.addView(rm, rmLp);
            row.setOnClickListener(v -> toggleStems(job));
            stemsSongBox.addView(row, marginTop(stemsSongBox.getChildCount() > 0 ? 8 : 0));
        }
    }

    void buildPlayerSection(LinearLayout root) {
        TextView h = tv("音乐播放器", 22, INK, true);
        h.setIncludeFontPadding(false);
        root.addView(h, marginTop(16));
        TextView d = tv("本地版：NCM 可直接播放（不用先转换），也播 MP4 / MP3 / FLAC / WAV / M4A，播放列表关掉 App 再打开还在。在线版：搜歌、歌手、专辑、歌单在线听，本地和在线同一个队列，歌词有云端版和模型识别版。", 13, MUTED, false);
        d.setLineSpacing(dp(3), 1f); d.setPadding(0, dp(7), 0, 0);
        root.addView(d);
        Button open = bigButton("打开播放器", AMBER, BG);
        open.setOnClickListener(v -> {
            btnBusy(open, "打开中…");
            open.postDelayed(() -> btnReady(open, "打开播放器"), 1200);
            startActivity(new Intent(this, PlayerActivity.class));
        });
        root.addView(open, marginTop(14));
        root.addView(sectionLabel("已转换的歌 / 扫描到的 NCM"), marginTop(16));
        playerListBox = new LinearLayout(this);
        playerListBox.setOrientation(LinearLayout.VERTICAL);
        root.addView(playerListBox, marginTop(8));
    }

    void refreshPlayerList() {
        if (playerListBox == null) return;
        playerListBox.removeAllViews();
        int shown = 0;
        for (Job j : jobs) {
            boolean isNcmJob = j.name.toLowerCase(Locale.ROOT).endsWith(".ncm");
            if (j.state != 2 && !isNcmJob) continue;
            final Job job = j;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(bg(CARD, 13, LINE, 1));
            row.setPadding(dp(14), dp(11), dp(14), dp(11));
            TextView t = tv(j.state == 2 && j.outName != null ? j.outName
                : (j.title != null ? j.title : j.name) + (isNcmJob && j.state != 2 ? "（NCM 直接播）" : ""), 14, INK, false);
            t.setMaxLines(1); t.setEllipsize(android.text.TextUtils.TruncateAt.END);
            row.addView(t, new LinearLayout.LayoutParams(0, -2, 1f));
            TextView playTv = tv("播放", 12.5f, AMBER, true);
            row.addView(playTv);
            row.setOnClickListener(v -> {
                if (job.outUri != null || job.name.toLowerCase(Locale.ROOT).endsWith(".ncm")) {
                    playTv.setText("打开中…");
                    row.setBackground(bg(Color.parseColor("#26200f"), 13, AMBER, 1));
                    if (job.outUri != null) openOut(job); else playJobDirect(job);
                } else toast("先在 NCM 页点保存，再播放");
            });
            playerListBox.addView(row, marginTop(shown > 0 ? 8 : 0));
            shown++;
        }
        if (shown == 0) playerListBox.addView(tv("还没有歌。NCM 页扫描到的 .ncm 会出现在这里点开直接播，或点上面打开播放器选文件。", 13, MUTED, false));
    }

    void toggleStems(Job j) {
        if (stemsRunning && j == stemsCurrent) { toast("这首正在分轨，点✕可取消移除"); return; }
        if (stemsRunning && !stemsQueue.contains(j)) { toast("正在分轨，先等这批分完再加歌"); return; }
        if (j.badReason != null) { showBadDialog(j, "不能分轨，建议删除后重新下载"); return; }
        if (stemsQueue.contains(j)) stemsQueue.remove(j); else stemsQueue.add(j);
        refreshStemsSelText(); refreshStemsSongList();
    }
    void selectForStems(Job j) {
        // 只加入队列、绝不自动开始分轨；开始只能点「开始 AI 分轨」
        if (stemsRunning) { toast("正在分轨，先等这批分完再加歌"); showPage(2); return; }
        if (!stemsQueue.contains(j)) stemsQueue.add(j);
        refreshStemsSelText();
        showPage(2);
    }

    String stemsFmtName() { return STEM_FMTS[Math.max(0, Math.min(stemsFormat, STEM_FMTS.length - 1))]; }

    static String fmtDur(long sec) {
        if (sec < 0) sec = 0;
        return (sec / 60) + " 分 " + (sec % 60) + " 秒";
    }
    // 用服务器时间算用时：server_now + 本地单调流逝，手机改时间不影响
    String stemsElapsedText(JSONObject j) {
        if (j == null) return "";
        long serverNow = j.optLong("server_now", 0);
        if (serverNow > 0 && stemsJobFetchedAtMs > 0)
            serverNow += (System.currentTimeMillis() - stemsJobFetchedAtMs) / 1000;
        else serverNow = System.currentTimeMillis() / 1000;
        String st = j.optString("status", "");
        long queuedAt = j.optLong("queued_at", j.optLong("created_at", serverNow));
        long startedAt = j.optLong("started_at", 0);
        long queueSec = j.optLong("queue_seconds", -1);
        boolean cache = j.optBoolean("cache_hit", false);
        if ("queued".equals(st)) return "排队中已等 " + fmtDur(serverNow - queuedAt);
        if ("running".equals(st)) {
            String t = "分轨中已用 " + fmtDur(serverNow - (startedAt > 0 ? startedAt : queuedAt));
            if (queueSec >= 5) t += "（排队等了 " + fmtDur(queueSec) + "）";
            if (cache) t += " · 命中缓存";
            return t;
        }
        if ("done".equals(st) || "error".equals(st)) {
            long total = j.has("duration_seconds") && !j.isNull("duration_seconds")
                ? j.optLong("duration_seconds") : j.optLong("total_seconds", 0);
            String t = "本次分轨用时 " + fmtDur(total);
            if (queueSec >= 5) t += "（含排队 " + fmtDur(queueSec)
                + "，实际计算 " + fmtDur(j.optLong("run_seconds", 0)) + "）";
            if (cache) t += " · 命中缓存";
            return t;
        }
        return "";
    }
    void startStemsTicker() {
        if (stemsTickerOn || stemsElapsedTv == null) return;
        stemsTickerOn = true;
        stemsElapsedTv.post(new Runnable() {
            @Override public void run() {
                if (!stemsRunning) { stemsTickerOn = false; return; }
                if (stemsLastJob != null) stemsElapsedTv.setText(stemsElapsedText(stemsLastJob));
                stemsElapsedTv.postDelayed(this, 1000);
            }
        });
    }
    void startStems() {
        if (stemsRunning) { toast("正在分轨，稍等一下"); return; }
        List<Job> queue = new ArrayList<>();
        int skipped = 0;
        for (Job q : stemsQueue) {
            if (q.badReason != null) skipped++; // 不再设大小上限，大文件照常分轨
            else queue.add(q);
        }
        if (queue.isEmpty()) {
            toast(stemsQueue.isEmpty() ? "先点选歌加入分轨队列（可多选）"
                : "队列里的歌都不能分轨（已损坏）");
            return;
        }
        stemsRunning = true;
        stemsStartBtn.setEnabled(false);
        stemsStartBtn.setText("分轨中…（可以切后台，别杀 App）");
        stemsProgress.setVisibility(View.VISIBLE);
        stemsProgress.setProgress(0);
        // 不清旧结果：新一批分轨追加到列表，旧结果没保存前不许消失（旧bug）
        stemsLastJob = null;
        if (stemsElapsedTv != null) stemsElapsedTv.setText("");
        final String fmt = stemsFmtName();
        final int skipF = skipped;
        exec.execute(() -> {
            int okCount = 0;
            StringBuilder failNote = new StringBuilder();
            for (int qi = 0; qi < queue.size(); qi++) {
                Job job = queue.get(qi);
                if (job.cancelled) continue; // 已取消移除，绝不自动分轨
                stemsCurrent = job;
                final int qn = qi + 1, qTotal = queue.size();
                final String songName = job.title != null ? job.title : job.name;
                File decryptedTmp = null;
                try {
                    Map<String, String> fields = new LinkedHashMap<>();
                    fields.put("format", fmt);
                    fields.put("enhance", stemsEnhance ? "1" : "0");
                    fields.put("quality", stemsQuality == 1 ? "max" : "standard");
                    String jid;
                    if (job.name.toLowerCase(Locale.ROOT).endsWith(".ncm")
                            || EncryptedAudio.isEncrypted(job.name)) {
                        runOnUiThread(() -> {
                            stemsProgress.setProgress(4);
                            stemsStatusTv.setText("队列第 " + qn + "/" + qTotal + " 首「" + songName + "」：解密中（手机本地）…");
                        });
                        decryptedTmp = new File(getCacheDir(), "stems_in_" + System.nanoTime() + ".bin");
                        Ncm.Meta[] metaOut = new Ncm.Meta[1];
                        String decFmt = EncryptedAudio.decryptAny(this, job.uri, job.name,
                            decryptedTmp, metaOut,
                            (pct, msg) -> runOnUiThread(() ->
                                stemsStatusTv.setText("队列第 " + qn + "/" + qTotal + " 首「" + songName + "」：" + msg)));
                        Ncm.Meta meta = metaOut[0];
                        String title = meta != null && meta.title != null ? meta.title : stripExt(job.name);
                        String artist = meta != null ? meta.artist : job.artist;
                        if (meta != null) { job.title = title; job.artist = artist; job.album = meta.album;
                            if (meta.cover != null) job.cover = meta.cover;
                            if (meta.albumPic != null) job.albumPic = meta.albumPic; }
                        if ((job.cover == null || job.cover.length == 0) && job.albumPic != null)
                            job.cover = downloadCover(job.albumPic);
                        String base = safeName(artist != null && !artist.isEmpty() ? artist + " - " + title : title);
                        runOnUiThread(() -> {
                            stemsProgress.setProgress(10);
                            stemsStatusTv.setText("队列第 " + qn + "/" + qTotal + " 首「" + songName + "」：解密完成，上传并 AI 分轨中…");
                            refreshRow(job);
                        });
                        jid = uploadJobFile("/stems", decryptedTmp, base + "." + decFmt, fields);
                    } else {
                        runOnUiThread(() -> stemsStatusTv.setText("队列第 " + qn + "/" + qTotal + " 首「" + songName + "」：上传中，AI 分轨…"));
                        jid = uploadJob("/stems", job.uri, job.name, fields);
                    }
                    persistPendingStem(jid, songName); // App 被杀重开也能找回这个任务
                    runOnUiThread(this::startStemsTicker);
                    JSONObject done = pollJobJson(jid, j -> {
                        if (job.cancelled) throw new RuntimeException("已取消");
                        stemsLastJob = j; stemsJobFetchedAtMs = System.currentTimeMillis();
                        runOnUiThread(() -> {
                            int pct = j.optInt("progress");
                            stemsProgress.setProgress(Math.max(10, pct));
                            stemsStatusTv.setText("队列第 " + qn + "/" + qTotal + " 首「" + songName + "」："
                                + j.optString("message", "处理中") + "（" + pct + "%）");
                            stemsElapsedTv.setText(stemsElapsedText(j));
                        });
                    });
                    JSONArray files = done.optJSONArray("files");
                    if (files == null || files.length() == 0) throw new Exception("分轨没有产出文件，换首歌再试");
                    List<StemFile> list = new ArrayList<>();
                    for (int i = 0; i < files.length(); i++) {
                        JSONObject f = files.getJSONObject(i);
                        StemFile sf = new StemFile();
                        sf.jobId = jid;
                        sf.name = f.optString("name");
                        sf.label = (qTotal > 1 ? "第" + qn + "首 " : "") + f.optString("label", sf.name);
                        sf.size = f.optLong("size");
                        sf.title = stripExt(sf.name);
                        sf.artist = job.artist; sf.album = job.album; sf.cover = job.cover;
                        list.add(sf);
                    }
                    okCount++;
                    clearPendingStem(jid);
                    runOnUiThread(() -> {
                        stemFiles.addAll(list);
                        for (StemFile sf : list) stemsResultsBox.addView(buildStemRow(sf), marginTop(10));
                        btnReady(stemsSaveAllBtn, "全部保存到输出目录");
                        stemsSaveAllBtn.setVisibility(View.VISIBLE);
                        persistStemResults();
                    });
                } catch (OutOfMemoryError e) {
                    System.gc();
                    if (!job.cancelled) failNote.append("「").append(songName).append("」内存不足；");
                } catch (Exception e) {
                    if (!job.cancelled) {
                        String em = e.getMessage();
                        failNote.append("「").append(songName).append("」")
                            .append(em == null ? "网络或服务器问题" : em).append("；");
                    }
                } finally {
                    if (stemsCurrent == job) stemsCurrent = null;
                    if (decryptedTmp != null) decryptedTmp.delete();
                }
            }
            final int okF = okCount;
            stemsRunning = false; stemsCurrent = null;
            runOnUiThread(() -> {
                stemsStartBtn.setEnabled(true);
                stemsStartBtn.setText("开始 AI 分轨（队列逐首）");
                stemsProgress.setVisibility(View.GONE);
                String msg = "分轨队列完成 " + okF + "/" + queue.size() + " 首，共 " + stemFiles.size()
                    + " 条（含原曲）。点「保存」逐条存，或全部保存。结果云端保留 24 小时。";
                if (skipF > 0) msg += "跳过 " + skipF + " 首（已损坏）。";
                if (failNote.length() > 0) msg += "失败：" + failNote;
                stemsStatusTv.setText(msg);
                refreshStemsSongList(); refreshStemsSelText();
                toast("分轨完成 " + okF + "/" + queue.size() + " 首");
            });
        });
    }

    View buildStemRow(StemFile sf) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(bg(CARD, 13, LINE, 1));
        row.setPadding(dp(14), dp(11), dp(12), dp(11));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        TextView t = tv(sf.name, 13.5f, INK, true);
        t.setMaxLines(2); t.setEllipsize(android.text.TextUtils.TruncateAt.END);
        sf.stateTv = tv(sf.label + (sf.size > 0 ? " · " + humanSize(sf.size) : "") + " · 点行播放", 12.5f, MUTED, false);
        sf.stateTv.setLineSpacing(dp(2), 1f);
        sf.stateTv.setOnClickListener(v -> {
            CharSequence cur = sf.stateTv.getText();
            if (cur != null && cur.toString().contains("失败"))
                showErrorDialog("报错全文", sf.name + "\n" + cur);
            else playStem(sf);
        });
        texts.addView(t); texts.addView(sf.stateTv);
        row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
        sf.saveBtn = new Button(this);
        sf.saveBtn.setText("保存");
        sf.saveBtn.setTextSize(13); sf.saveBtn.setAllCaps(false);
        sf.saveBtn.setTextColor(BG); sf.saveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        sf.saveBtn.setBackground(bg(AMBER, 12, 0, 0));
        sf.saveBtn.setOnClickListener(v -> saveStem(sf));
        sf.saveBtn.setMinWidth(dp(56)); sf.saveBtn.setPadding(dp(10), 0, dp(10), 0);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(36));
        lp.leftMargin = dp(10);
        row.addView(sf.saveBtn, lp);
        row.setOnClickListener(v -> playStem(sf));
        return row;
    }

    File ensureStemTmp(StemFile sf, BytesCb cb) throws Exception {
        if (sf.tmp != null && sf.tmp.exists() && sf.tmp.length() > 0
                && AudioCheck.checkFile(sf.tmp).ok) return sf.tmp;
        // 下载后验证，坏了自动重新下载一次
        for (int attempt = 0; attempt < 2; attempt++) {
            sf.tmp = downloadJobFile(sf.jobId, sf.name, cb);
            AudioTags.embedInPlace(sf.tmp, extOf(sf.name), sf.title, sf.artist, sf.album, sf.cover);
            AudioCheck.Result post = AudioCheck.checkFile(sf.tmp);
            if (post.ok) return sf.tmp;
            sf.tmp.delete(); sf.tmp = null;
            if (attempt == 1)
                throw new Exception("分轨成品验证没通过，已删掉坏文件：" + post.reason);
        }
        throw new Exception("分轨成品验证没通过");
    }

    void saveStem(StemFile sf) {
        if (sf.saved) { toast("已经保存好了，点行播放"); return; }
        if (sf.busy) { toast("正在下载/保存，稍等一下"); return; }
        sf.busy = true;
        boolean needDownload = sf.tmp == null || !sf.tmp.exists();
        btnBusy(sf.saveBtn, needDownload ? "下载中…" : "保存中…");
        sf.stateTv.setText(needDownload ? "下载中…（从云端取文件）" : "保存中…");
        sf.stateTv.setTextColor(AMBER);
        ioExec.execute(() -> {
            try {
                File tmp = ensureStemTmp(sf, (done, total) -> runOnUiThread(() -> {
                    String t = progressText("下载中", done, total);
                    sf.saveBtn.setText(t); sf.stateTv.setText(t);
                }));
                runOnUiThread(() -> { sf.saveBtn.setText("保存中…"); sf.stateTv.setText("保存中…"); });
                sf.outUri = saveFileToOutput(tmp, sf.name, (done, total) -> runOnUiThread(() -> {
                    String t = progressText("保存中", done, total);
                    sf.saveBtn.setText(t); sf.stateTv.setText(t);
                }));
                sf.saved = true;
                runOnUiThread(() -> {
                    sf.busy = false;
                    sf.saveBtn.setVisibility(View.GONE);
                    sf.stateTv.setText("已保存 · 点行播放");
                    sf.stateTv.setTextColor(MUTED);
                    persistStemResults();
                    toast("已保存 " + sf.name + " 到 " + outDirDisplay());
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    sf.busy = false;
                    sf.stateTv.setText("保存失败：" + errMsg(e) + " · 点重试");
                    sf.stateTv.setTextColor(RED);
                    btnReady(sf.saveBtn, "重试保存");
                    toast("保存失败：" + errMsg(e) + "，点「重试保存」再试");
                });
            }
        });
    }

    void saveAllStems() {
        if (stemsSaveAllRunning) { toast("正在全部保存，稍等一下"); return; }
        List<StemFile> todo = new ArrayList<>();
        for (StemFile sf : stemFiles) if (!sf.saved && !sf.busy && !sf.dead) todo.add(sf);
        if (todo.isEmpty()) { toast("没有待保存的"); return; }
        stemsSaveAllRunning = true;
        btnBusy(stemsSaveAllBtn, "保存中 0/" + todo.size());
        stemsStatusTv.setText("正在下载并保存 " + todo.size() + " 条到 " + outDirDisplay() + "…");
        ioExec.execute(() -> {
            int ok = 0; String firstErr = null;
            for (int i = 0; i < todo.size(); i++) {
                StemFile sf = todo.get(i);
                final int idx = i;
                sf.busy = true;
                runOnUiThread(() -> {
                    btnBusy(sf.saveBtn, "下载中…");
                    sf.stateTv.setText("下载中…"); sf.stateTv.setTextColor(AMBER);
                    stemsSaveAllBtn.setText("保存中 " + idx + "/" + todo.size());
                });
                try {
                    File tmp = ensureStemTmp(sf, (done, total) -> runOnUiThread(() -> {
                        String t = progressText("下载中", done, total);
                        sf.saveBtn.setText(t); sf.stateTv.setText(t);
                        stemsSaveAllBtn.setText("保存中 " + idx + "/" + todo.size()
                            + (total > 0 ? " · " + Math.min(100, done * 100 / total) + "%" : ""));
                    }));
                    sf.outUri = saveFileToOutput(tmp, sf.name, (done, total) -> runOnUiThread(() -> {
                        String t = progressText("保存中", done, total);
                        sf.saveBtn.setText(t); sf.stateTv.setText(t);
                    }));
                    sf.saved = true; ok++;
                    runOnUiThread(() -> {
                        sf.saveBtn.setVisibility(View.GONE);
                        sf.stateTv.setText("已保存 · 点行播放");
                        sf.stateTv.setTextColor(MUTED);
                    });
                } catch (Exception e) {
                    if (firstErr == null) firstErr = errMsg(e);
                    runOnUiThread(() -> {
                        sf.stateTv.setText("保存失败：" + errMsg(e) + " · 点重试");
                        sf.stateTv.setTextColor(RED);
                        btnReady(sf.saveBtn, "重试保存");
                    });
                }
                sf.busy = false;
                final int okNow = ok;
                runOnUiThread(() -> stemsSaveAllBtn.setText("保存中 " + okNow + "/" + todo.size()));
            }
            final int okF = ok; final String errF = firstErr;
            runOnUiThread(() -> {
                stemsSaveAllRunning = false;
                boolean allDone = okF == todo.size();
                btnReady(stemsSaveAllBtn, allDone ? "全部已保存" : "全部保存到输出目录");
                if (allDone) stemsSaveAllBtn.setEnabled(false);
                stemsStatusTv.setText("已保存 " + okF + "/" + todo.size() + " 到 " + outDirDisplay()
                    + (errF == null ? "" : "，失败原因：" + errF + "（失败行可点重试）"));
                toast(allDone ? "分轨全部保存好了（" + okF + " 条）"
                    : "保存了 " + okF + "/" + todo.size() + "，失败的点行上「重试保存」");
            });
        });
    }

    void playStem(StemFile sf) {
        if (sf.busy) { toast("正在下载/保存这条，稍等一下"); return; }
        if (sf.outUri != null || (sf.tmp != null && sf.tmp.exists())) {
            sf.stateTv.setText("打开播放器…");
            Uri uri = sf.outUri != null ? sf.outUri : Uri.fromFile(sf.tmp);
            Intent it = new Intent(this, PlayerActivity.class);
            it.setData(uri);
            it.putExtra("title", sf.name);
            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(it);
            return;
        }
        // 还没下载到本地：点击瞬间先出下载状态，进度实时刷，失败行上标原因可点行重试
        sf.busy = true;
        btnBusy(sf.saveBtn, "下载中…");
        sf.stateTv.setText("下载中…（从云端取文件，好了自动打开播放器）");
        sf.stateTv.setTextColor(AMBER);
        ioExec.execute(() -> {
            try {
                File tmp = ensureStemTmp(sf, (done, total) -> runOnUiThread(() -> {
                    String t = progressText("下载中", done, total);
                    sf.saveBtn.setText(t); sf.stateTv.setText(t + " · 好了自动播放");
                }));
                runOnUiThread(() -> {
                    sf.busy = false;
                    btnReady(sf.saveBtn, "保存");
                    sf.stateTv.setText("下载好了 · 打开播放器…");
                    sf.stateTv.setTextColor(MUTED);
                    Intent it = new Intent(this, PlayerActivity.class);
                    it.setData(Uri.fromFile(tmp));
                    it.putExtra("title", sf.name);
                    it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(it);
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    sf.busy = false;
                    btnReady(sf.saveBtn, "保存");
                    sf.stateTv.setText("下载失败：" + errMsg(e) + " · 点行重试");
                    sf.stateTv.setTextColor(RED);
                    toast("下载失败：" + errMsg(e) + "，点这行重试");
                });
            }
        });
    }

    Uri saveFileToOutput(File tmp, String name, BytesCb cb) throws Exception {
        String savedTree = getSharedPreferences("ncm", MODE_PRIVATE).getString("out_tree_uri", null);
        Uri uri = savedTree != null ? saveFileToTree(Uri.parse(savedTree), name, tmp, cb)
            : saveFileToDownloads(name, tmp, cb);
        // 保存后回读验证（分轨保存走这里），坏了删掉坏副本报错
        AudioCheck.Result post = AudioCheck.checkUri(this, uri, name);
        if (!post.ok) {
            try {
                if ("file".equals(uri.getScheme())) new File(uri.getPath()).delete();
                else getContentResolver().delete(uri, null, null);
            } catch (Exception ignored) {}
            throw new Exception("保存后验证没通过，已删掉坏副本：" + post.reason);
        }
        return uri;
    }

    // 云端转换：新格式(MP3/FLAC/MP4/OGG/OPUS/WEBM)或开增强时走后端
    // 结果原版+增强版全部下载，手动保存时一起存
    /** 转换前补齐歌名/歌手/专辑/封面：NCM 元信息、源文件内嵌标签、albumPic 下载。 */
    void ensureJobMeta(Job j) {
        try {
            if (j.name.toLowerCase(Locale.ROOT).endsWith(".ncm")
                    && (j.cover == null || j.artist == null)) {
                byte[] head = readAll(j.uri, 16 * 1024 * 1024);
                Ncm.Meta m = Ncm.parseMeta(head);
                if (m != null) {
                    if (j.title == null || j.title.equals(stripExt(j.name))) j.title = m.title;
                    if (j.artist == null) j.artist = m.artist;
                    if (j.album == null) j.album = m.album;
                    if (j.cover == null) j.cover = m.cover;
                    if (j.albumPic == null) j.albumPic = m.albumPic;
                    if (j.fmt == null) j.fmt = m.format;
                }
            }
        } catch (Exception ignored) {}
        if ((j.cover == null || j.cover.length == 0) && j.albumPic != null)
            j.cover = downloadCover(j.albumPic);
    }
    void fillMetaFromAudio(Job j, File audio) {
        try {
            AudioTags.Meta am = AudioTags.readMeta(audio);
            if ((j.title == null || j.title.isEmpty()) && am.title != null) j.title = am.title;
            if ((j.artist == null || j.artist.isEmpty()) && am.artist != null) j.artist = am.artist;
            if ((j.album == null || j.album.isEmpty()) && am.album != null) j.album = am.album;
            if ((j.cover == null || j.cover.length == 0) && am.cover != null) j.cover = am.cover;
        } catch (Exception ignored) {}
    }
    byte[] downloadCover(String url) {
        if (url == null || url.isEmpty()) return null;
        java.net.HttpURLConnection c = null;
        try {
            c = (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
            c.setConnectTimeout(10000); c.setReadTimeout(20000);
            c.setRequestProperty("User-Agent", AppVersion.userAgent(this));
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                byte[] buf = new byte[65536]; int n;
                while ((n = in.read(buf)) > 0) {
                    o.write(buf, 0, n);
                    if (o.size() > 16 * 1024 * 1024) return null;
                }
                byte[] b = o.toByteArray();
                return b.length > 0 ? b : null;
            }
        } catch (Exception e) { return null; }
        finally { if (c != null) c.disconnect(); }
    }

    void convertCloudOne(Job j, int mode) throws Exception { convertCloudOne(j, mode, convertEnhance); }
    void convertCloudOne(Job j, int mode, boolean enhance) throws Exception {
        // 选什么格式就给什么格式：原格式只有三维声会走到这里
        // （普通播放器播不了 av3a 原文件，明说转普通 M4A）
        String fmt;
        if (mode == 0) fmt = "m4a";
        else if (mode == 1) fmt = "wav";
        else if (mode == 2) fmt = "m4a";
        else fmt = CONVERT_FMTS[mode].toLowerCase(Locale.ROOT);
        // 云端转换前同样先验源文件，坏文件不上传
        AudioCheck.Result pre = AudioCheck.checkUri(this, j.uri, j.name);
        if (!pre.ok) {
            j.badReason = pre.reason;
            throw new Exception(AudioCheck.isAv3aMsg(pre.reason)
                ? pre.reason : "这个文件已损坏：" + pre.reason);
        }
        ensureJobMeta(j);
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("format", fmt);
        fields.put("enhance", enhance ? "1" : "0");
        String jid;
        // 只有 QQ/酷狗/酷我服务器解不了、要先本地解密；
        // NCM（含三维声 av3a）原文件直传大阪，服务器解密+解码+转码
        boolean needLocal = EncryptedAudio.isEncrypted(j.name);
        if (needLocal) {
            File decTmp = new File(getCacheDir(), "cloud_in_" + System.nanoTime() + ".bin");
            try {
                Ncm.Meta[] metaOut = new Ncm.Meta[1];
                String decFmt = EncryptedAudio.decryptAny(this, j.uri, j.name, decTmp, metaOut,
                    (pct, msg) -> runOnUiThread(() -> { j.msg = msg; refreshRow(j); }));
                Ncm.Meta m = metaOut[0];
                if (m != null) {
                    if (m.title != null) j.title = m.title;
                    if (m.artist != null) j.artist = m.artist;
                    if (m.album != null) j.album = m.album;
                    if (m.cover != null) j.cover = m.cover;
                    if (m.albumPic != null) j.albumPic = m.albumPic;
                    j.metaDurationMs = m.durationMs;
                }
                if ((j.cover == null || j.cover.length == 0) && j.albumPic != null)
                    j.cover = downloadCover(j.albumPic);
                String upName = stripExt(j.name) + "." + decFmt;
                final String fmtUp = fmt.toUpperCase(Locale.ROOT);
                final long upTotal = decTmp.length();
                jid = uploadJobFile("/convert", decTmp, upName, fields,
                    (got, total) -> runOnUiThread(() -> {
                        j.msg = "上传中 " + (upTotal > 0 ? got * 100 / upTotal : 0)
                            + "%（转 " + fmtUp + "）"; refreshRow(j); }));
            } finally { decTmp.delete(); }
        } else {
            final String fmtUp = fmt.toUpperCase(Locale.ROOT);
            final boolean av3a = "av3a".equals(j.fmt) || "av3a".equals(pre.format)
                || j.name.toLowerCase(Locale.ROOT).endsWith(".ncm");
            jid = uploadJob("/convert", j.uri, j.name, fields,
                (got, total) -> runOnUiThread(() -> {
                    j.msg = "上传原文件 " + (j.size > 0 ? got * 100 / j.size : 0) + "%"
                        + (av3a ? "（三维声在服务器解码转 " + fmtUp + "）" : "（转 " + fmtUp + "）");
                    refreshRow(j); }));
        }
        JSONObject done = pollJob(jid, (pct, msg) -> runOnUiThread(() -> {
            j.msg = msg; refreshRow(j);
        }));
        JSONArray files = done.optJSONArray("files");
        if (files == null || files.length() == 0) throw new Exception("云端没产出文件");
        j.resultFiles.clear(); j.resultNames.clear();
        for (int i = 0; i < files.length(); i++) {
            String n = files.getJSONObject(i).optString("name");
            if (n == null || n.isEmpty() || n.equals("cover.jpg")) continue;
            // 选什么给什么：服务器返回的不是所选格式就报错，绝不偷换
            if (!fmt.equals(extOf(n))) { // 增强版也必须同格式，选 MP3 只出 .mp3
                throw new Exception("服务器返回的是 " + extOf(n).toUpperCase(Locale.ROOT)
                    + "，不是你选的 " + fmt.toUpperCase(Locale.ROOT) + "，已拦下不保存");
            }
            File tmp = downloadJobFile(jid, n, (got, total) -> runOnUiThread(() -> {
                j.msg = progressText("下载结果中", got, total);
                j.stateTv.setText(j.msg); j.stateTv.setTextColor(AMBER);
            }));
            // 云端成品同样统一嵌标签封面（服务器产出不保证带）
            AudioTags.embedInPlace(tmp, extOf(n),
                j.title != null && !j.title.isEmpty() ? j.title : stripExt(n),
                j.artist, j.album, j.cover);
            // 云端成品下载后逐个验证，坏的删掉报错（上层自动重试一次）
            AudioCheck.Result post = AudioCheck.checkFile(tmp, false, j.metaDurationMs);
            if (!post.ok) {
                tmp.delete();
                throw new Exception("云端成品验证没通过（" + n + "）：" + post.reason);
            }
            if (post.note != null) j.verifyNote = post.note;
            j.resultFiles.add(tmp); j.resultNames.add(n);
        }
        if (j.resultFiles.isEmpty()) throw new Exception("云端没产出文件");
        j.tmpResult = j.resultFiles.get(0);
        j.outName = j.resultNames.get(0);
        j.saved = false; j.outUri = null;
    }

    interface ProgressCb { void onProgress(int pct, String msg); }
    interface JobCb { void onJob(JSONObject j); }

    String uploadJob(String endpoint, Uri uri, String name, Map<String, String> fields) throws Exception {
        return uploadJob(endpoint, uri, name, fields, null);
    }
    String uploadJob(String endpoint, Uri uri, String name, Map<String, String> fields, BytesCb cb) throws Exception {
        String boundary = "----yousj" + System.nanoTime();
        HttpURLConnection conn = (HttpURLConnection) new URL(API_BASE + endpoint).openConnection();
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(300000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setChunkedStreamingMode(65536);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        addAuth(conn);
        try (OutputStream os = conn.getOutputStream()) {
            for (Map.Entry<String, String> e : fields.entrySet()) {
                os.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + e.getKey()
                    + "\"\r\n\r\n" + e.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
            }
            String safeFile = name.replace("\"", "_");
            os.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                + safeFile + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            try (InputStream is = getContentResolver().openInputStream(uri)) {
                if (is == null) throw new Exception("读不到文件");
                byte[] buf = new byte[65536]; int n; long got = 0; long lastCb = 0;
                while ((n = is.read(buf)) > 0) {
                    os.write(buf, 0, n); got += n;
                    if (cb != null && got - lastCb >= 1048576) { lastCb = got; cb.onBytes(got, 0); }
                }
                if (cb != null) cb.onBytes(got, 0);
            }
            os.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        String body = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (code < 200 || code >= 300) {
            String err = body;
            try { err = new JSONObject(body).optString("error", body); } catch (Exception ignored) {}
            throw new Exception(err == null || err.isEmpty() ? "上传失败（" + code + "）" : err);
        }
        String id = new JSONObject(body).optString("id");
        if (id == null || id.isEmpty()) throw new Exception("服务器没返回任务号");
        return id;
    }

    String uploadJobFile(String endpoint, File file, String name, Map<String, String> fields) throws Exception {
        return uploadJobFile(endpoint, file, name, fields, null);
    }
    String uploadJobFile(String endpoint, File file, String name, Map<String, String> fields, BytesCb cb) throws Exception {
        String boundary = "----yousj" + System.nanoTime();
        HttpURLConnection conn = (HttpURLConnection) new URL(API_BASE + endpoint).openConnection();
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(300000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setChunkedStreamingMode(65536);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        addAuth(conn);
        try (OutputStream os = conn.getOutputStream()) {
            for (Map.Entry<String, String> e : fields.entrySet()) {
                os.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + e.getKey()
                    + "\"\r\n\r\n" + e.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
            }
            String safeFile = name.replace("\"", "_");
            os.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                + safeFile + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            try (InputStream is = new FileInputStream(file)) {
                byte[] buf = new byte[65536]; int n; long got = 0; long lastCb = 0;
                while ((n = is.read(buf)) > 0) {
                    os.write(buf, 0, n); got += n;
                    if (cb != null && got - lastCb >= 1048576) { lastCb = got; cb.onBytes(got, 0); }
                }
                if (cb != null) cb.onBytes(got, 0);
            }
            os.write(("\r\n--" + boundary + "--\r\n").getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        String body = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
        if (code < 200 || code >= 300) {
            String err = body;
            try { err = new JSONObject(body).optString("error", body); } catch (Exception ignored) {}
            throw new Exception(err == null || err.isEmpty() ? "上传失败（" + code + "）" : err);
        }
        String id = new JSONObject(body).optString("id");
        if (id == null || id.isEmpty()) throw new Exception("服务器没返回任务号");
        return id;
    }

    JSONObject pollJob(String jid, ProgressCb cb) throws Exception {
        return pollJobJson(jid, cb == null ? null
            : j -> cb.onProgress(j.optInt("progress"), j.optString("message", "处理中")));
    }
    JSONObject pollJobJson(String jid, JobCb cb) throws Exception {
        long start = System.currentTimeMillis();
        int transientFails = 0;
        while (System.currentTimeMillis() - start < 100L * 60 * 1000) {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(API_BASE + "/job/" + jid).openConnection();
                addAuth(conn);
                conn.setConnectTimeout(20000);
                conn.setReadTimeout(30000);
                int code = conn.getResponseCode();
                String body = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
                if (code == 404) throw new Exception("服务器刚重启/更新，这次处理被中断了。重新点开始再来一次就好。");
                if (code < 200 || code >= 300) throw new java.io.IOException("HTTP " + code);
                JSONObject j = new JSONObject(body);
                transientFails = 0;
                String status = j.optString("status");
                if (cb != null) cb.onJob(j);
                if ("done".equals(status)) { notifyJobDone(jid, j.optString("message", "处理完成")); return j; }
                if ("error".equals(status)) throw new Exception(j.optString("message", "处理失败，换首歌再试"));
            } catch (java.io.IOException e) {
                // 网络抖动/服务器短暂不可达：重试几次再报人话原因
                if (++transientFails > 10)
                    throw new Exception("网络连不上服务器（" + e.getMessage() + "），检查网络后重新开始。任务可能还在云端跑，稍等再试。");
                if (cb != null) { JSONObject nj = new JSONObject();
                    try { nj.put("status", "running"); nj.put("progress", -1);
                        nj.put("message", "网络抖动，正在重连服务器（" + transientFails + "/10）…");
                    } catch (Exception ignored) {}
                    cb.onJob(nj); }
            }
            Thread.sleep(3000);
        }
        throw new Exception("等太久了（超过 100 分钟），服务器可能还在处理。稍后再重新开始，或换首短一点的歌。");
    }

    File downloadJobFile(String jid, String name, BytesCb cb) throws Exception {
        String url = API_BASE + "/download/" + jid + "/" + URLEncoder.encode(name, "UTF-8").replace("+", "%20");
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        addAuth(conn);
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(300000);
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) throw new Exception("下载失败（" + code + "），结果可能已过期，重新分轨");
        long total = conn.getContentLengthLong();
        File dir = new File(getCacheDir(), "results");
        if (!dir.exists()) dir.mkdirs();
        File f = new File(dir, System.nanoTime() + "_" + safeName(name));
        try (InputStream is = conn.getInputStream(); OutputStream os = new FileOutputStream(f)) {
            copyWithProgress(is, os, total, cb);
        } catch (Exception e) {
            f.delete(); // 半截文件不能留着冒充下载完成
            throw e;
        }
        return f;
    }

    static String readStream(InputStream is) throws Exception {
        if (is == null) return "";
        try (InputStream in = is) {
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            byte[] buf = new byte[8192]; int n;
            while ((n = in.read(buf)) > 0) bos.write(buf, 0, n);
            return bos.toString("UTF-8");
        }
    }

    // ---------- 统一账号（yousj.cc 主站同一后端，注册一次全产品通用） ----------
    static final String AUTH_BASE = "https://yousj.cc/auth";
    SharedPreferences authPrefs() { return getSharedPreferences("auth", MODE_PRIVATE); }
    String authCookie() { return authPrefs().getString("cookie", ""); }
    String authEmail() { return authPrefs().getString("email", ""); }
    void addAuth(HttpURLConnection conn) {
        String c = authCookie();
        if (c != null && !c.isEmpty()) conn.setRequestProperty("Cookie", c);
    }
    void refreshAccountUi() {
        if (accountTv == null) return;
        String email = authEmail();
        if (email == null || email.isEmpty()) {
            accountTv.setText("未登录 · 登录后转换/分轨任务重启不丢");
            accountBtn.setText("登录");
        } else {
            accountTv.setText("已登录：" + email);
            accountBtn.setText("退出");
        }
    }
    void onAccountClick() {
        if (!authEmail().isEmpty()) {
            new android.app.AlertDialog.Builder(this)
                .setTitle("退出登录？")
                .setMessage("退出后云端任务记录还在账号里，重新登录就能拉回来。")
                .setPositiveButton("退出", (d, w) -> {
                    authPrefs().edit().clear().apply();
                    refreshAccountUi(); toast("已退出登录");
                })
                .setNegativeButton("取消", null).show();
        } else showAuthDialog(false);
    }
    EditText authField(String hint, boolean password) {
        EditText e = new EditText(this);
        e.setHint(hint); e.setTextColor(INK); e.setHintTextColor(MUTED);
        e.setTextSize(15f); e.setSingleLine(true);
        e.setBackground(bg(CARD2, 12, LINE, 1));
        e.setPadding(dp(14), dp(12), dp(14), dp(12));
        if (password) e.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        return e;
    }
    void showAuthDialog(boolean register) {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(20), dp(8), dp(20), dp(4));
        EditText emailEt = authField("邮箱", false);
        EditText pwEt = authField(register ? "设置密码（至少6位）" : "密码", true);
        EditText codeEt = authField("邮箱验证码", false);
        codeEt.setInputType(InputType.TYPE_CLASS_NUMBER);
        box.addView(emailEt);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.topMargin = dp(10);
        box.addView(pwEt, lp);
        if (register) {
            LinearLayout codeRow = new LinearLayout(this);
            codeRow.setOrientation(LinearLayout.HORIZONTAL);
            codeRow.setGravity(Gravity.CENTER_VERTICAL);
            codeRow.addView(codeEt, new LinearLayout.LayoutParams(0, -2, 1f));
            Button sendBtn = new Button(this);
            sendBtn.setText("发送验证码"); sendBtn.setTextColor(AMBER);
            sendBtn.setAllCaps(false); sendBtn.setBackground(bg(CARD2, 999, LINE, 1));
            LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(-2, dp(44));
            slp.leftMargin = dp(8);
            codeRow.addView(sendBtn, slp);
            box.addView(codeRow, lp);
            sendBtn.setOnClickListener(v -> {
                String email = emailEt.getText().toString().trim();
                if (email.isEmpty()) { toast("先填邮箱"); return; }
                sendBtn.setEnabled(false); sendBtn.setText("发送中…");
                ioExec.execute(() -> {
                    try {
                        authPost("/api/send-code", new JSONObject()
                            .put("email", email).put("purpose", "register"), null);
                        runOnUiThread(() -> { toast("验证码已发送，10分钟内有效");
                            sendBtn.setText("已发送"); });
                    } catch (Exception e) {
                        runOnUiThread(() -> { toast(errMsg(e));
                            sendBtn.setEnabled(true); sendBtn.setText("发送验证码"); });
                    }
                });
            });
        }
        TextView tip = tv(register ? "注册的是 yousj.cc 统一账号，网站和其他产品通用"
            : "用 yousj.cc 统一账号登录，没有账号点「去注册」", 12, MUTED, false);
        tip.setPadding(0, dp(10), 0, 0);
        box.addView(tip);
        android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
            .setTitle(register ? "注册 Yousj 账号" : "登录 Yousj")
            .setView(box)
            .setPositiveButton(register ? "注册并登录" : "登录", null)
            .setNeutralButton(register ? "去登录" : "去注册", (d, w) -> showAuthDialog(!register))
            .setNegativeButton("取消", null)
            .create();
        dlg.setOnShowListener(d -> dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE)
            .setOnClickListener(v -> {
                String email = emailEt.getText().toString().trim();
                String pw = pwEt.getText().toString();
                String code = codeEt.getText().toString().trim();
                if (email.isEmpty() || pw.isEmpty()) { toast("邮箱和密码都要填"); return; }
                if (register && code.isEmpty()) { toast("先填邮箱验证码"); return; }
                Button ok = dlg.getButton(android.app.AlertDialog.BUTTON_POSITIVE);
                ok.setEnabled(false); ok.setText("请稍等…");
                ioExec.execute(() -> {
                    try {
                        JSONObject body = new JSONObject().put("email", email).put("password", pw);
                        if (register) body.put("code", code);
                        String[] cookieOut = new String[1];
                        authPost(register ? "/api/register" : "/api/login", body, cookieOut);
                        if (cookieOut[0] == null || cookieOut[0].isEmpty())
                            throw new Exception("登录成功但没拿到登录态，换个网络重试");
                        authPrefs().edit().putString("cookie", cookieOut[0])
                            .putString("email", email).apply();
                        runOnUiThread(() -> {
                            dlg.dismiss(); refreshAccountUi();
                            toast("登录成功，任务会绑到你的账号");
                            startJobWatcher();
                        });
                    } catch (Exception e) {
                        runOnUiThread(() -> { toast(errMsg(e));
                            ok.setEnabled(true);
                            ok.setText(register ? "注册并登录" : "登录"); });
                    }
                });
            }));
        dlg.show();
    }
    // 统一账号 POST；cookieOut 非空时回填 Set-Cookie 拼成的 Cookie 头
    JSONObject authPost(String path, JSONObject body, String[] cookieOut) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(AUTH_BASE + path).openConnection();
        conn.setConnectTimeout(10000); conn.setReadTimeout(10000);
        conn.setRequestMethod("POST"); conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        try (OutputStream os = conn.getOutputStream()) {
            os.write(body.toString().getBytes(StandardCharsets.UTF_8));
        }
        int code = conn.getResponseCode();
        String resp = readStream(code >= 200 && code < 300
            ? conn.getInputStream() : conn.getErrorStream());
        JSONObject j;
        try { j = new JSONObject(resp); } catch (Exception e) { j = new JSONObject(); }
        if (code < 200 || code >= 300) {
            String err = j.optString("error", "");
            throw new Exception(err.isEmpty() ? "请求失败（" + code + "）" : err);
        }
        if (cookieOut != null) {
            StringBuilder sb = new StringBuilder();
            java.util.List<String> cookies = conn.getHeaderFields().get("Set-Cookie");
            if (cookies != null) for (String c : cookies) {
                String pair = c.split(";", 2)[0].trim();
                if (pair.contains("=") && !pair.endsWith("=")) {
                    if (sb.length() > 0) sb.append("; ");
                    sb.append(pair);
                }
            }
            cookieOut[0] = sb.toString();
        }
        return j;
    }

    // ---------- 我的任务（绑账号，重启/重装登录后拉回） ----------
    void showMyJobs() {
        if (authEmail().isEmpty()) {
            toast("先登录，任务记录绑账号后重启不丢");
            showAuthDialog(false);
            return;
        }
        toast("正在拉取你的任务…");
        ioExec.execute(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection)
                    new URL(API_BASE + "/my-jobs").openConnection();
                addAuth(conn);
                conn.setConnectTimeout(10000); conn.setReadTimeout(15000);
                int code = conn.getResponseCode();
                String body = readStream(code >= 200 && code < 300
                    ? conn.getInputStream() : conn.getErrorStream());
                if (code == 401) throw new Exception("登录过期了，重新登录一下");
                if (code < 200 || code >= 300) throw new Exception("拉取失败（" + code + "）");
                JSONArray jobsArr = new JSONObject(body).optJSONArray("jobs");
                runOnUiThread(() -> showMyJobsDialog(jobsArr));
            } catch (Exception e) {
                runOnUiThread(() -> showErrorDialog("拉取任务失败", errMsg(e)));
            }
        });
    }
    void showMyJobsDialog(JSONArray jobsArr) {
        if (jobsArr == null || jobsArr.length() == 0) {
            new android.app.AlertDialog.Builder(this).setTitle("我的任务")
                .setMessage("还没有云端任务。做一次 NCM 云端转换或 AI 分轨，就会记录在这里，重启也不丢。")
                .setPositiveButton("好", null).show();
            return;
        }
        String[] labels = new String[jobsArr.length()];
        for (int i = 0; i < jobsArr.length(); i++) {
            JSONObject j = jobsArr.optJSONObject(i);
            if (j == null) { labels[i] = "任务"; continue; }
            String st = j.optString("status", "");
            String stCn = "done".equals(st) ? "已完成，点下载结果"
                : "error".equals(st) ? "失败"
                : ("expired".equals(st) || "deleted".equals(st)) ? "已过期删除"
                : "处理中 " + j.optInt("progress") + "%";
            String nm = j.optString("orig_name", "");
            if (nm.isEmpty()) nm = j.optString("name", "任务");
            String durTxt = "";
            if ("stems".equals(j.optString("kind")) || "stems".equals(j.optString("type"))) {
                if ("done".equals(st) || "error".equals(st) || "deleted".equals(st)) {
                    if (j.has("duration_seconds") && !j.isNull("duration_seconds"))
                        durTxt = " · 本次分轨用时 " + fmtDur(j.optLong("duration_seconds"))
                            + (j.optBoolean("cache_hit") ? " · 命中缓存" : "");
                } else if ("queued".equals(st)) {
                    durTxt = " · 排队中已等 " + fmtDur(j.optLong("queue_seconds", 0));
                } else if ("running".equals(st)) {
                    durTxt = " · 分轨中已用 " + fmtDur(j.optLong("run_seconds", 0));
                }
            }
            String errTxt = j.optString("error", "");
            if (errTxt.isEmpty()) errTxt = j.optString("message", "");
            labels[i] = nm + "\n" + stCn
                + ("error".equals(st) && !errTxt.isEmpty() ? "：" + errTxt : "") + durTxt
                + (j.optString("expires_text", "").isEmpty() ? ""
                    : " · " + j.optString("expires_text"));
        }
        new android.app.AlertDialog.Builder(this).setTitle("我的任务")
            .setItems(labels, (d, which) -> {
                JSONObject j = jobsArr.optJSONObject(which);
                if (j == null) return;
                if ("done".equals(j.optString("status"))) downloadMyJob(j);
                else if ("error".equals(j.optString("status"))) {
                    String err = j.optString("error", "");
                    if (err.isEmpty()) err = j.optString("message", "任务失败，服务器没给原因");
                    showErrorDialog("任务失败", j.optString("orig_name", "任务") + "\n" + err);
                } else toast("这个任务还没完成，好了会通知你");
            })
            .setNegativeButton("关闭", null).show();
    }
    void downloadMyJob(JSONObject job) {
        String jid = job.optString("id");
        JSONArray files = job.optJSONArray("files");
        if (jid.isEmpty() || files == null || files.length() == 0) {
            toast("这个任务没有可下载的结果"); return;
        }
        toast("正在下载任务结果…");
        ioExec.execute(() -> {
            int okCount = 0;
            try {
                for (int i = 0; i < files.length(); i++) {
                    JSONObject f = files.optJSONObject(i);
                    String name = f != null ? f.optString("name")
                        : files.optString(i);
                    if (name == null || name.isEmpty() || name.equals("cover.jpg")) continue;
                    File tmp = downloadJobFile(jid, name, null);
                    saveFileToOutput(tmp, name, null);
                    okCount++;
                }
                final int n = okCount;
                runOnUiThread(() -> toast(n > 0
                    ? "已下载 " + n + " 个文件到保存目录" : "没有可下载的文件"));
            } catch (Exception e) {
                runOnUiThread(() -> showErrorDialog("下载失败", errMsg(e)));
            }
        });
    }

    // 任务完成通知（轮询+本地通知，无第三方推送通道）
    void notifyJobDone(String jid, String msg) {
        try {
            SharedPreferences sp = getSharedPreferences("job_notify", MODE_PRIVATE);
            if (sp.getBoolean("n_" + jid, false)) return;
            sp.edit().putBoolean("n_" + jid, true).apply();
            NotificationManager nm = getSystemService(NotificationManager.class);
            if (nm == null) return;
            String ch = "yousj_jobs";
            if (Build.VERSION.SDK_INT >= 26)
                nm.createNotificationChannel(new NotificationChannel(
                    ch, "任务完成", NotificationManager.IMPORTANCE_DEFAULT));
            Intent open = new Intent(this, MainActivity.class)
                .putExtra("open_my_jobs", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
            PendingIntent pi = PendingIntent.getActivity(this, jid.hashCode(), open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
            Notification.Builder b = Build.VERSION.SDK_INT >= 26
                ? new Notification.Builder(this, ch) : new Notification.Builder(this);
            b.setContentTitle("Yousj 任务完成")
             .setContentText(msg == null || msg.isEmpty() ? "点开下载结果" : msg)
             .setSmallIcon(android.R.drawable.stat_sys_download_done)
             .setContentIntent(pi).setAutoCancel(true);
            nm.notify(7000 + Math.abs(jid.hashCode() % 1000), b.build());
        } catch (Exception ignored) {}
    }
    // 登录后后台轮询我的任务，完成就通知（App 被杀时下次打开也会补通知未读完成任务）
    void startJobWatcher() {
        if (jobWatchRunning || authEmail().isEmpty()) return;
        jobWatchRunning = true;
        ioExec.execute(() -> {
            try {
                while (!authEmail().isEmpty()) {
                    try {
                        HttpURLConnection conn = (HttpURLConnection)
                            new URL(API_BASE + "/my-jobs").openConnection();
                        addAuth(conn);
                        conn.setConnectTimeout(10000); conn.setReadTimeout(15000);
                        if (conn.getResponseCode() == 200) {
                            JSONArray arr = new JSONObject(readStream(conn.getInputStream()))
                                .optJSONArray("jobs");
                            if (arr != null) for (int i = 0; i < arr.length(); i++) {
                                JSONObject j = arr.optJSONObject(i);
                                if (j != null && "done".equals(j.optString("status")))
                                    notifyJobDone(j.optString("id"),
                                        j.optString("name", "任务") + " 已完成，点开下载结果");
                            }
                        }
                    } catch (Exception ignored) {}
                    Thread.sleep(30000);
                }
            } catch (InterruptedException ignored) {
            } finally { jobWatchRunning = false; }
        });
    }

    // 检查更新：短超时+自动重试一次，任何路径都复位按钮，失败给重试入口
    void checkUpdate() {
        if (updating) { toast("正在检查/下载更新，稍等一下"); return; }
        updating = true;
        btnBusy(updateBtn, "检查中…");
        ioExec.execute(() -> {
            Exception lastErr = null;
            try {
                JSONObject v = null;
                for (int attempt = 0; attempt < 2 && v == null; attempt++) {
                    try {
                        HttpURLConnection conn = (HttpURLConnection)
                            new URL(API_BASE + "/app-version").openConnection();
                        conn.setConnectTimeout(6000); conn.setReadTimeout(6000);
                        conn.setRequestProperty("Cache-Control", "no-cache");
                        int code = conn.getResponseCode();
                        String body = readStream(code >= 200 && code < 300
                            ? conn.getInputStream() : conn.getErrorStream());
                        if (code < 200 || code >= 300)
                            throw new Exception("服务器返回 " + code);
                        v = new JSONObject(body);
                    } catch (Exception e) {
                        lastErr = e;
                        if (attempt == 0) Thread.sleep(800);
                    }
                }
                if (v == null) throw lastErr != null ? lastErr
                    : new Exception("连不上服务器");
                final int latest = v.optInt("version_code", 0);
                final String verName = v.optString("version", "");
                final String url = v.optString("url", "");
                final String backup = v.optString("url_backup", "");
                final String notes = v.optString("notes", "");
                int mine = AppVersion.code(this);
                runOnUiThread(() -> {
                    updating = false;
                    btnReady(updateBtn, "检查更新");
                    if (latest > mine && !url.isEmpty()) {
                        // v1.7.6：本地已有同版本完整安装包就直接装，绝不重新下载
                        boolean cached = cachedUpdateValid(latest);
                        new android.app.AlertDialog.Builder(this)
                            .setTitle("有新版 v" + verName + (cached ? "（已下载好）" : ""))
                            .setMessage(cached
                                ? "安装包已经下载好了，直接安装，不用重新下载。"
                                : (notes.isEmpty()
                                    ? "点更新下载新版，覆盖安装不用卸载。" : notes))
                            .setPositiveButton(cached ? "直接安装" : "立即更新",
                                (d, w) -> downloadUpdate(url, backup, latest))
                            .setNegativeButton("以后再说", (d, w) ->
                                getSharedPreferences("ncm", MODE_PRIVATE).edit()
                                    .putInt("upd_dismissed_code", latest)
                                    .putLong("upd_dismissed_at", System.currentTimeMillis())
                                    .apply())
                            .show();
                    } else {
                        clearCachedUpdateIfInstalled(mine);
                        toast("已是最新版 " + AppVersion.label(this));
                    }
                });
            } catch (Exception e) {
                final String msg = errMsg(e);
                runOnUiThread(() -> {
                    updating = false;
                    btnReady(updateBtn, "检查更新");
                    new android.app.AlertDialog.Builder(this)
                        .setTitle("检查更新失败")
                        .setMessage("连不上更新服务器（" + msg + "）。检查网络后重试。")
                        .setPositiveButton("重试", (d, w) -> checkUpdate())
                        .setNeutralButton("复制报错", (d, w) -> copyText("检查更新失败：" + msg))
                        .setNegativeButton("取消", null)
                        .show();
                });
            }
        });
    }

    // 下载更新：自有源优先、备用源自动切换，大进度条+百分比+大小，可取消
    void downloadUpdate(String url, String backup, int latestCode) {
        if (updating) { toast("正在下载更新，稍等一下"); return; }
        // v1.7.6：已下载的同版本包校验通过就直接拉起安装器，不重新下载
        File cachedApk = new File(getCacheDir(), "YousjNCM-update.apk");
        if (cachedUpdateValid(latestCode)) {
            toast("安装包已下载好，直接安装");
            installUpdateApk(cachedApk);
            return;
        }
        updating = true;
        updateCancelled = false;
        btnBusy(updateBtn, "下载中…");
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setPadding(dp(22), dp(14), dp(22), dp(6));
        TextView pctTv = tv("准备下载…", 26, AMBER, true);
        pctTv.setGravity(Gravity.CENTER);
        box.addView(pctTv);
        ProgressBar bar = new ProgressBar(this, null,
            android.R.attr.progressBarStyleHorizontal);
        bar.setMax(100); bar.setProgress(0);
        LinearLayout.LayoutParams barLp = new LinearLayout.LayoutParams(-1, dp(14));
        barLp.topMargin = dp(12);
        box.addView(bar, barLp);
        TextView sizeTv = tv("", 13, MUTED, false);
        sizeTv.setGravity(Gravity.CENTER);
        sizeTv.setPadding(0, dp(8), 0, 0);
        box.addView(sizeTv);
        android.app.AlertDialog dlg = new android.app.AlertDialog.Builder(this)
            .setTitle("正在下载新版")
            .setView(box)
            .setNegativeButton("取消下载", (d, w) -> {
                updateCancelled = true;
                HttpURLConnection c = updateConn;
                if (c != null) c.disconnect();
            })
            .setCancelable(false)
            .create();
        dlg.show();
        ioExec.execute(() -> {
            String[] sources = (backup != null && !backup.isEmpty()
                && !backup.equals(url)) ? new String[]{url, backup} : new String[]{url};
            Exception lastErr = null;
            File apk = new File(getCacheDir(), "YousjNCM-update.apk");
            boolean ok = false;
            for (int si = 0; si < sources.length && !ok && !updateCancelled; si++) {
                final int srcIdx = si;
                try {
                    HttpURLConnection conn = (HttpURLConnection)
                        new URL(sources[si]).openConnection();
                    updateConn = conn;
                    conn.setConnectTimeout(10000); conn.setReadTimeout(20000);
                    conn.setInstanceFollowRedirects(true);
                    int code = conn.getResponseCode();
                    if (code < 200 || code >= 300)
                        throw new Exception("下载源返回 " + code);
                    long total = conn.getContentLengthLong();
                    try (InputStream is = conn.getInputStream();
                         OutputStream os = new FileOutputStream(apk)) {
                        copyWithProgress(is, os, total, (done, t) -> runOnUiThread(() -> {
                            int pct = t > 0 ? (int) Math.min(100, done * 100 / t) : 0;
                            bar.setProgress(pct);
                            pctTv.setText(t > 0 ? pct + "%" : humanSize(done));
                            sizeTv.setText(humanSize(done)
                                + (t > 0 ? " / " + humanSize(t) : "")
                                + (srcIdx > 0 ? " · 备用源" : " · yousj.cc"));
                            updateBtn.setText("下载中 " + pct + "%");
                        }));
                    }
                    if (updateCancelled) break;
                    if (total > 0 && apk.length() != total)
                        throw new Exception("文件不完整（" + apk.length() + "/" + total + "）");
                    try (InputStream fis = new FileInputStream(apk)) {
                        if (fis.read() != 'P' || fis.read() != 'K')
                            throw new Exception("下载到的不是安装包");
                    }
                    ok = true;
                } catch (Exception e) {
                    lastErr = e;
                    if (!updateCancelled && si + 1 < sources.length)
                        runOnUiThread(() -> {
                            pctTv.setText("换备用源…");
                            sizeTv.setText("主源失败，正在切换");
                            bar.setProgress(0);
                        });
                } finally { updateConn = null; }
            }
            final boolean success = ok;
            final String failMsg = lastErr != null ? errMsg(lastErr) : "下载失败";
            runOnUiThread(() -> {
                updating = false;
                btnReady(updateBtn, "检查更新");
                try { dlg.dismiss(); } catch (Exception ignored) {}
                if (updateCancelled) { toast("已取消下载"); return; }
                if (!success) {
                    new android.app.AlertDialog.Builder(this)
                        .setTitle("下载更新失败")
                        .setMessage(failMsg + "。检查网络后重试。")
                        .setPositiveButton("重试", (d, w) -> downloadUpdate(url, backup, latestCode))
                        .setNeutralButton("复制报错", (d, w) -> copyText("下载更新失败：" + failMsg))
                        .setNegativeButton("取消", null)
                        .show();
                    return;
                }
                recordCachedUpdate(apk, latestCode);
                toast("新版下载好了，正在打开安装…");
                installUpdateApk(apk);
            });
        });
    }

    // ---- v1.7.6 更新包缓存：下载一次，装不上第二次直接装本地包 ----
    void installUpdateApk(File apk) {
        try {
            Uri uri = Uri.parse("content://cc.yousj.ncmconverter.apkprovider/"
                + apk.getName());
            Intent it = new Intent(Intent.ACTION_VIEW);
            it.setDataAndType(uri, "application/vnd.android.package-archive");
            it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(it);
        } catch (Exception e) {
            showErrorDialog("打开安装失败", "安装包在本地，但打开安装失败：" + errMsg(e));
        }
    }
    static String sha256Of(File f) {
        try (InputStream is = new FileInputStream(f)) {
            MessageDigest md = MessageDigest.getInstance("SHA-256");
            byte[] buf = new byte[65536]; int n;
            while ((n = is.read(buf)) > 0) md.update(buf, 0, n);
            StringBuilder sb = new StringBuilder();
            for (byte b : md.digest()) sb.append(String.format(Locale.US, "%02x", b));
            return sb.toString();
        } catch (Exception e) { return ""; }
    }
    void recordCachedUpdate(File apk, int code) {
        getSharedPreferences("ncm", MODE_PRIVATE).edit()
            .putInt("upd_dl_code", code)
            .putLong("upd_dl_size", apk.length())
            .putString("upd_dl_sha256", sha256Of(apk))
            .apply();
    }
    /** 本地包完整性：记录版本/大小/hash 对得上，且包内 versionCode 正是目标版本、包名是自家，才算可用；坏了删掉走重下。 */
    boolean cachedUpdateValid(int latestCode) {
        File apk = new File(getCacheDir(), "YousjNCM-update.apk");
        if (!apk.isFile() || apk.length() <= 0) return false;
        SharedPreferences sp = getSharedPreferences("ncm", MODE_PRIVATE);
        // 旧版（1.7.5前）下载没记版本：靠包内 versionCode 认，认对了补记，下次直接装
        try {
            PackageInfo pi = getPackageManager().getPackageArchiveInfo(apk.getAbsolutePath(), 0);
            if (pi == null || !"cc.yousj.ncmconverter".equals(pi.packageName)) return false;
            long vc = Build.VERSION.SDK_INT >= 28 ? pi.getLongVersionCode() : pi.versionCode;
            if (vc != latestCode) return false;
        } catch (Exception e) { return false; }
        int recCode = sp.getInt("upd_dl_code", 0);
        if (recCode == latestCode) {
            long recSize = sp.getLong("upd_dl_size", -1);
            String recSha = sp.getString("upd_dl_sha256", "");
            if (recSize > 0 && apk.length() != recSize) { apk.delete(); return false; }
            if (recSha != null && !recSha.isEmpty() && !recSha.equals(sha256Of(apk))) {
                apk.delete(); return false;
            }
        } else {
            recordCachedUpdate(apk, latestCode);
        }
        return true;
    }
    void clearCachedUpdateIfInstalled(int mine) {
        SharedPreferences sp = getSharedPreferences("ncm", MODE_PRIVATE);
        int recCode = sp.getInt("upd_dl_code", 0);
        if (recCode > 0 && recCode <= mine) {
            new File(getCacheDir(), "YousjNCM-update.apk").delete();
            sp.edit().remove("upd_dl_code").remove("upd_dl_size")
                .remove("upd_dl_sha256").apply();
        }
    }

    // ---- 保存/下载进度：点击瞬间先变状态，后台分块拷贝/下载时回调百分比 ----
    interface BytesCb { void onBytes(long done, long total); }
    static String progressText(String verb, long done, long total) {
        if (total > 0) return verb + " " + Math.min(100, done * 100 / total) + "%";
        return verb + " " + humanSize(done);
    }
    // 分块拷贝并回调进度（节流：百分比变化或 150ms 才回调，避免刷爆主线程）
    static void copyWithProgress(InputStream is, OutputStream os, long total, BytesCb cb) throws Exception {
        byte[] buf = new byte[65536]; int n; long done = 0;
        long lastAt = 0; int lastPct = -1;
        while ((n = is.read(buf)) > 0) {
            os.write(buf, 0, n); done += n;
            if (cb != null) {
                int pct = total > 0 ? (int) (done * 100 / total) : -1;
                long now = System.currentTimeMillis();
                if (pct != lastPct || now - lastAt >= 150) {
                    lastPct = pct; lastAt = now; cb.onBytes(done, total);
                }
            }
        }
        os.flush();
        if (cb != null) cb.onBytes(done, total > 0 ? total : done);
    }
    void btnBusy(Button b, String text) {
        if (b == null) return;
        b.setEnabled(false); b.setAlpha(0.75f); b.setText(text);
    }
    void btnReady(Button b, String text) {
        if (b == null) return;
        b.setEnabled(true); b.setAlpha(1f); b.setText(text);
    }
    static String errMsg(Exception e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

    void copyText(String s) {
        try {
            android.content.ClipboardManager cm =
                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
            cm.setPrimaryClip(android.content.ClipData.newPlainText("yousj", s));
            toast("已复制");
        } catch (Exception ignored) {}
    }

    /** 长报错全文弹窗：可滚动、可选中、带复制按钮，方便发给助手看。 */
    void showErrorDialog(String title, String msg) {
        String full = msg == null ? "" : msg;
        TextView t = tv(full, 14.5f, INK, false);
        t.setLineSpacing(dp(4), 1f);
        t.setTextIsSelectable(true);
        t.setPadding(dp(22), dp(16), dp(22), dp(8));
        ScrollView sv = new ScrollView(this);
        sv.addView(t);
        new android.app.AlertDialog.Builder(this)
            .setTitle(title)
            .setView(sv)
            .setPositiveButton("复制全文", (d, w) -> copyText(full))
            .setNegativeButton("关闭", null)
            .show();
    }

    /** 坏文件弹窗；av3a 三维声给「去在线版找这首」入口，不当损坏。 */
    void showBadDialog(Job j, String tail) {
        if (AudioCheck.isAv3aMsg(j.badReason)) {
            String q = ((j.artist == null ? "" : j.artist + " ")
                + (j.title == null ? stripExt(j.name) : j.title)).trim();
            new android.app.AlertDialog.Builder(this)
                .setTitle("三维声版本播不了")
                .setMessage(j.name + "\n" + j.badReason)
                .setPositiveButton("去在线版找这首", (d, w) -> {
                    Intent it = new Intent(this, PlayerActivity.class);
                    it.putExtra("online_query", q);
                    startActivity(it);
                })
                .setNegativeButton("关闭", null)
                .show();
            return;
        }
        showErrorDialog("这个文件已损坏", j.name + "\n已损坏：" + j.badReason + "\n" + tail);
    }

    static String stripExt(String n) {
        int i = n.lastIndexOf('.');
        return i > 0 ? n.substring(0, i) : n;
    }
    static String extOf(String n) {
        int i = n.lastIndexOf('.');
        return i > 0 ? n.substring(i + 1).toLowerCase(Locale.ROOT) : "";
    }
    static String safeName(String n) {
        return n.replaceAll("[\\\\/:*?\"<>|]", "_").trim();
    }
    static String humanSize(long s) {
        if (s < 1024) return s + " B";
        if (s < 1024 * 1024) return String.format(Locale.ROOT, "%.0f KB", s / 1024.0);
        return String.format(Locale.ROOT, "%.1f MB", s / 1048576.0);
    }
    static String mimeOf(String name) {
        String e = extOf(name);
        switch (e) {
            case "mp3": return "audio/mpeg";
            case "flac": return "audio/flac";
            case "wav": return "audio/wav";
            case "m4a": return "audio/mp4";
            case "ogg": return "audio/ogg";
            case "opus": return "audio/opus";
            case "mp4": return "video/mp4";
            case "webm": return "video/webm";
            default: return "audio/*";
        }
    }
    static String sniff(byte[] a) {
        if (a.length > 4 && a[0] == 'f' && a[1] == 'L' && a[2] == 'a' && a[3] == 'C') return "flac";
        return "mp3";
    }

    // ---------- NCM 解密（与音频工坊 app/ncm.py 同逻辑） ----------
    static class Ncm {
        static final byte[] CORE_KEY = {0x68,0x7A,0x48,0x52,0x41,0x6D,0x73,0x6F,0x35,0x6B,0x49,0x6E,0x62,0x61,0x78,0x57};
        static final byte[] META_KEY = {0x23,0x31,0x34,0x6C,0x6A,0x6B,0x5F,0x21,0x5C,0x5D,0x26,0x30,0x55,0x3C,0x27,0x28};

        static class Meta { String title, artist, album, format, albumPic; byte[] cover; long durationMs = -1; long bitrate = -1; }
        static class Result { byte[] audio; String format; Meta meta; }

        static byte[] aesEcbDecrypt(byte[] key, byte[] data) throws Exception {
            Cipher c = Cipher.getInstance("AES/ECB/NoPadding");
            c.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"));
            byte[] out = c.doFinal(data);
            int pad = out[out.length - 1] & 0xFF;
            if (pad > 0 && pad <= 16 && pad <= out.length) {
                byte[] t = new byte[out.length - pad];
                System.arraycopy(out, 0, t, 0, t.length);
                return t;
            }
            return out;
        }

        static int u32(byte[] d, int off) {
            return (d[off] & 0xFF) | ((d[off+1] & 0xFF) << 8) | ((d[off+2] & 0xFF) << 16) | ((d[off+3] & 0xFF) << 24);
        }

        static class Head { Meta meta; byte[] rc4Key; int audioOff; }

        static Head parseHead(byte[] data) throws Exception {
            if (data.length < 14)
                throw new Exception("文件太小（只有 " + data.length + " 字节），不像完整的 NCM");
            if (!"CTENFDAM".equals(new String(data, 0, 8, StandardCharsets.US_ASCII)))
                throw new Exception("文件头不是 NCM（CTENFDAM），文件已损坏或不是 NCM");
            Head h = new Head();
            h.meta = new Meta();
            int off = 10;
            int klen = u32(data, off); off += 4;
            if (klen <= 0 || klen > 4096 || off + klen > data.length)
                throw new Exception("密钥段损坏（声明 " + klen + " 字节，文件只有 " + data.length + " 字节），文件可能被截断");
            byte[] kdata = new byte[klen];
            for (int i = 0; i < klen; i++) kdata[i] = (byte) (data[off + i] ^ 0x64);
            off += klen;
            byte[] plainKey = aesEcbDecrypt(CORE_KEY, kdata);
            if (plainKey.length <= 17)
                throw new Exception("密钥解密失败，文件已损坏");
            h.rc4Key = new byte[plainKey.length - 17];
            System.arraycopy(plainKey, 17, h.rc4Key, 0, h.rc4Key.length);
            if (off + 4 > data.length)
                throw new Exception("元信息段缺失，文件被截断");
            int mlen = u32(data, off); off += 4;
            if (mlen < 0 || off + mlen > data.length)
                throw new Exception("元信息段损坏（声明 " + mlen + " 字节，文件只有 " + data.length + " 字节），文件可能被截断");
            if (mlen > 0) {
                byte[] mdata = new byte[mlen];
                for (int i = 0; i < mlen; i++) mdata[i] = (byte) (data[off + i] ^ 0x63);
                off += mlen;
                try {
                    String b64 = new String(mdata, 22, mdata.length - 22, StandardCharsets.US_ASCII);
                    byte[] raw = Base64.getDecoder().decode(b64);
                    byte[] plain = aesEcbDecrypt(META_KEY, raw);
                    String json = new String(plain, 6, plain.length - 6, StandardCharsets.UTF_8);
                    JSONObject o = new JSONObject(json);
                    h.meta.title = o.optString("musicName", null);
                    h.meta.album = o.optString("album", null);
                    h.meta.format = o.optString("format", null);
                    h.meta.albumPic = o.optString("albumPic", null);
                    h.meta.durationMs = o.optLong("duration", -1);
                    h.meta.bitrate = o.optLong("bitrate", -1);
                    JSONArray artists = o.optJSONArray("artist");
                    if (artists != null && artists.length() > 0) {
                        StringBuilder sb = new StringBuilder();
                        for (int i = 0; i < artists.length(); i++) {
                            JSONArray a = artists.optJSONArray(i);
                            if (a != null && a.length() > 0) {
                                if (sb.length() > 0) sb.append(" / ");
                                sb.append(a.optString(0));
                            }
                        }
                        h.meta.artist = sb.toString();
                    }
                } catch (Exception ignored) {}
            }
            if (off + 4 + 5 + 4 > data.length)
                throw new Exception("封面段缺失，文件被截断");
            off += 4; // crc
            off += 5; // gap
            int clen = u32(data, off); off += 4;
            if (clen < 0 || off + clen > data.length)
                throw new Exception("封面段损坏（声明 " + clen + " 字节，文件只有 " + data.length + " 字节），文件可能被截断");
            if (clen > 0) {
                h.meta.cover = new byte[clen];
                System.arraycopy(data, off, h.meta.cover, 0, clen);
            }
            off += clen;
            h.audioOff = off;
            if (data.length - off < 4096)
                throw new Exception("音频数据太少（只有 " + (data.length - off) + " 字节），文件被截断");
            return h;
        }

        static Meta parseMeta(byte[] headBytes) {
            try { return parseHead(headBytes).meta; } catch (Exception e) { return null; }
        }

        static int[] keyBox(byte[] rc4Key) {
            int[] box = new int[256];
            for (int i = 0; i < 256; i++) box[i] = i;
            int j = 0;
            for (int i = 0; i < 256; i++) {
                j = (j + box[i] + (rc4Key[i % rc4Key.length] & 0xFF)) & 0xFF;
                int t = box[i]; box[i] = box[j]; box[j] = t;
            }
            return box;
        }

        /** 转换前完整性检测：结构 + 解密音频头 + 实际时长对比。
         *  口径：以实际解码时长为准，与元信息时长差 ≤5 秒正常（283/284 没事），
         *  实际短超 5 秒才判截断；大小估算（时长×码率）不单独判死，
         *  VBR/码率标注不准/封面标签占比都会让估算偏差。返回 null=好文件。 */
        static String validate(byte[] data) {
            Head h;
            try { h = parseHead(data); }
            catch (Exception e) { return e.getMessage(); }
            int audioLen = data.length - h.audioOff;
            // 只解密音频头验格式/三维声：超清母带整段拷贝会爆内存闪退。
            // FLAC/WAV/M4A 时长在头里；MP3 逐帧时长只在整段都在时算，大文件跳过不判死
            int headLen = Math.min(audioLen, 2 * 1024 * 1024);
            byte[] audio = new byte[headLen];
            System.arraycopy(data, h.audioOff, audio, 0, headLen);
            int[] box = keyBox(h.rc4Key);
            for (int i = 0; i < headLen; i++) {
                int jj = (i + 1) & 0xFF;
                audio[i] ^= (byte) box[(box[jj] + box[(box[jj] + jj) & 0xFF]) & 0xFF];
            }
            String fmt = AudioCheck.sniff(audio);
            // Audio Vivid 三维声：v1.6.0 起本地解码（Av3aDecoder），不当损坏报
            if ("av3a".equals(fmt)) return null;
            if (fmt.isEmpty())
                return "解密出的不是音频数据，文件已损坏";
            long actualMs = (("mp3".equals(fmt) || "aac".equals(fmt) || "ogg".equals(fmt))
                    && headLen < audioLen) ? -1 : AudioCheck.actualDurationMs(audio, fmt);
            String dp = AudioCheck.durationProblem(actualMs, h.meta.durationMs);
            if (dp != null) return dp;
            return null;
        }


        static class Probe { Meta meta; String format; String problem; }
        static class StreamHead { Meta meta; byte[] rc4Key; }

        static byte[] readExact(InputStream in, int n) throws Exception {
            byte[] b = new byte[n]; int off = 0;
            while (off < n) {
                int r = in.read(b, off, n - off);
                if (r < 0) throw new Exception("文件被截断（读到一半没了）");
                off += r;
            }
            return b;
        }
        static void skipExact(InputStream in, long n) throws Exception {
            byte[] buf = new byte[65536];
            while (n > 0) {
                int r = in.read(buf, 0, (int) Math.min(buf.length, n));
                if (r < 0) throw new Exception("文件被截断（读到一半没了）");
                n -= r;
            }
        }
        static void parseMetaData(byte[] mdata, Meta meta) {
            try {
                String b64 = new String(mdata, 22, mdata.length - 22, StandardCharsets.US_ASCII);
                byte[] raw = Base64.getDecoder().decode(b64);
                byte[] plain = aesEcbDecrypt(META_KEY, raw);
                String json = new String(plain, 6, plain.length - 6, StandardCharsets.UTF_8);
                JSONObject o = new JSONObject(json);
                meta.title = o.optString("musicName", null);
                meta.album = o.optString("album", null);
                meta.format = o.optString("format", null);
                meta.albumPic = o.optString("albumPic", null);
                meta.durationMs = o.optLong("duration", -1);
                meta.bitrate = o.optLong("bitrate", -1);
                JSONArray artists = o.optJSONArray("artist");
                if (artists != null && artists.length() > 0) {
                    StringBuilder sb = new StringBuilder();
                    for (int i = 0; i < artists.length(); i++) {
                        JSONArray a = artists.optJSONArray(i);
                        if (a != null && a.length() > 0) {
                            if (sb.length() > 0) sb.append(" / ");
                            sb.append(a.optString(0));
                        }
                    }
                    meta.artist = sb.toString();
                }
            } catch (Exception ignored) {}
        }

        /** 流式解析 NCM 头（密钥/元信息/封面），读完正好停在音频数据起点。
         *  超清母带几百 MB 也只占几 MB 内存，不整文件进内存。 */
        static StreamHead parseStreamHead(InputStream in) throws Exception {
            byte[] magic = readExact(in, 8);
            if (!"CTENFDAM".equals(new String(magic, StandardCharsets.US_ASCII)))
                throw new Exception("文件头不是 NCM（CTENFDAM），文件已损坏或不是 NCM");
            readExact(in, 2);
            int klen = u32(readExact(in, 4), 0);
            if (klen <= 0 || klen > 4096) throw new Exception("密钥段损坏，文件可能被截断");
            byte[] kdata = readExact(in, klen);
            for (int i = 0; i < klen; i++) kdata[i] ^= 0x64;
            byte[] plainKey = aesEcbDecrypt(CORE_KEY, kdata);
            if (plainKey.length <= 17) throw new Exception("密钥解密失败，文件已损坏");
            StreamHead h = new StreamHead();
            h.meta = new Meta();
            h.rc4Key = new byte[plainKey.length - 17];
            System.arraycopy(plainKey, 17, h.rc4Key, 0, h.rc4Key.length);
            int mlen = u32(readExact(in, 4), 0);
            if (mlen < 0 || mlen > 4 * 1024 * 1024) throw new Exception("元信息段损坏，文件可能被截断");
            if (mlen > 0) {
                byte[] mdata = readExact(in, mlen);
                for (int i = 0; i < mlen; i++) mdata[i] ^= 0x63;
                parseMetaData(mdata, h.meta);
            }
            readExact(in, 4); readExact(in, 5);
            int clen = u32(readExact(in, 4), 0);
            if (clen < 0 || clen > 64 * 1024 * 1024) throw new Exception("封面段损坏，文件可能被截断");
            if (clen > 0 && clen <= 8 * 1024 * 1024) h.meta.cover = readExact(in, clen);
            else if (clen > 0) skipExact(in, clen);
            return h;
        }

        static byte[] keystream(byte[] rc4Key) {
            int[] box = keyBox(rc4Key);
            byte[] ks = new byte[256];
            for (int i = 0; i < 256; i++) {
                int jj = (i + 1) & 0xFF;
                ks[i] = (byte) box[(box[jj] + box[(box[jj] + jj) & 0xFF]) & 0xFF];
            }
            return ks;
        }

        /** 只读头+音频头 1MB 判定：三维声 av3a 在这里拦，超清母带 FLAC 正常放行。 */
        static Probe probeStream(InputStream in) {
            Probe pr = new Probe();
            try {
                StreamHead h = parseStreamHead(in);
                pr.meta = h.meta;
                byte[] head = new byte[1024 * 1024];
                int n = 0, r;
                while (n < head.length && (r = in.read(head, n, head.length - n)) > 0) n += r;
                if (n < 4096) { pr.problem = "音频数据太少，文件被截断"; return pr; }
                byte[] ks = keystream(h.rc4Key);
                for (int i = 0; i < n; i++) head[i] ^= ks[i & 0xFF];
                byte[] exact = n == head.length ? head : java.util.Arrays.copyOf(head, n);
                String fmt = AudioCheck.sniff(exact);
                if ("av3a".equals(fmt)) { pr.format = "av3a"; return pr; }
                if (fmt.isEmpty()) { pr.problem = "解密出的不是音频数据，文件已损坏"; return pr; }
                pr.format = fmt;
                return pr;
            } catch (Exception e) {
                pr.problem = e.getMessage() == null ? "NCM 结构损坏" : e.getMessage();
                return pr;
            }
        }

        /** 流式解密到文件（边读边写），返回 meta/实际内芯格式，audio 不进内存。 */
        static Result decryptStreamToFile(InputStream in, File out) throws Exception {
            StreamHead h = parseStreamHead(in);
            byte[] ks = keystream(h.rc4Key);
            byte[] headCap = new byte[8192]; int headLen = 0;
            long pos = 0;
            try (BufferedOutputStream fos = new BufferedOutputStream(new FileOutputStream(out), 262144)) {
                byte[] buf = new byte[262144]; int n;
                while ((n = in.read(buf)) > 0) {
                    for (int i = 0; i < n; i++) buf[i] ^= ks[(int) ((pos + i) & 0xFF)];
                    if (headLen < headCap.length) {
                        int c = Math.min(headCap.length - headLen, n);
                        System.arraycopy(buf, 0, headCap, headLen, c); headLen += c;
                    }
                    fos.write(buf, 0, n);
                    pos += n;
                }
            }
            if (pos < 4096) throw new Exception("音频数据太少，文件被截断");
            Result r = new Result();
            r.meta = h.meta;
            String fmt = AudioCheck.sniff(java.util.Arrays.copyOf(headCap, headLen));
            // av3a 内芯原样返回，调用方走 Av3aDecoder 本地解码成 wav
            if (fmt.isEmpty())
                fmt = h.meta.format == null ? "" : h.meta.format.toLowerCase(Locale.ROOT);
            r.format = fmt;
            return r;
        }

        static Result decrypt(byte[] data) throws Exception {
            Head h = parseHead(data);
            byte[] audio = new byte[data.length - h.audioOff];
            System.arraycopy(data, h.audioOff, audio, 0, audio.length);
            int[] box = keyBox(h.rc4Key);
            for (int i = 0; i < audio.length; i++) {
                int jj = (i + 1) & 0xFF;
                audio[i] ^= (byte) box[(box[jj] + box[(box[jj] + jj) & 0xFF]) & 0xFF];
            }
            Result r = new Result();
            r.audio = audio; r.meta = h.meta;
            // 内芯格式以实际文件头为准：元信息 format 可能与内芯不一致
            // （如写 mp3 内芯其实是 FLAC），按元信息走会把 ID3 拼到 FLAC
            // 头上，成品 MediaExtractor 找不到音频轨道。元信息只作兜底。
            String fmt = sniff(audio);
            if (fmt.isEmpty())
                fmt = h.meta.format == null ? "" : h.meta.format.toLowerCase(Locale.ROOT);
            r.format = fmt;
            return r;
        }
    }

    // ---------- ID3v2.3 写入（MP3 歌名/歌手/专辑/封面） ----------
    static class Id3 {
        static byte[] embed(byte[] mp3, String title, String artist, String album, byte[] cover) {
            try {
                int start = 0;
                if (mp3.length > 10 && mp3[0] == 'I' && mp3[1] == 'D' && mp3[2] == '3') {
                    int sz = ((mp3[6] & 0x7F) << 21) | ((mp3[7] & 0x7F) << 14) | ((mp3[8] & 0x7F) << 7) | (mp3[9] & 0x7F);
                    start = 10 + sz;
                    if ((mp3[5] & 0x10) != 0) start += 10; // ID3v2.4 footer，别把尾巴留在帧前
                    if (start > mp3.length) start = 0;
                }
                ByteArrayOutputStream frames = new ByteArrayOutputStream();
                if (title != null && !title.isEmpty()) frames.write(textFrame("TIT2", title));
                if (artist != null && !artist.isEmpty()) frames.write(textFrame("TPE1", artist));
                if (album != null && !album.isEmpty()) frames.write(textFrame("TALB", album));
                if (cover != null && cover.length > 0) frames.write(apicFrame(cover));
                if (frames.size() == 0) return mp3;
                byte[] fb = frames.toByteArray();
                ByteArrayOutputStream out = new ByteArrayOutputStream();
                out.write(new byte[]{'I','D','3',3,0,0,
                    (byte) ((fb.length >> 21) & 0x7F), (byte) ((fb.length >> 14) & 0x7F),
                    (byte) ((fb.length >> 7) & 0x7F), (byte) (fb.length & 0x7F)});
                out.write(fb);
                out.write(mp3, start, mp3.length - start);
                return out.toByteArray();
            } catch (Exception e) { return mp3; }
        }
        static byte[] textFrame(String id, String text) throws Exception {
            byte[] t = text.getBytes(StandardCharsets.UTF_16); // 带 BOM
            ByteArrayOutputStream f = new ByteArrayOutputStream();
            f.write(id.getBytes(StandardCharsets.US_ASCII));
            int len = t.length + 1;
            f.write(new byte[]{(byte)(len>>24),(byte)(len>>16),(byte)(len>>8),(byte)len,0,0,1});
            f.write(t);
            return f.toByteArray();
        }
        static byte[] apicFrame(byte[] cover) throws Exception {
            String mime = (cover.length > 8 && cover[1] == 'P' && cover[2] == 'N' && cover[3] == 'G')
                    ? "image/png" : "image/jpeg";
            ByteArrayOutputStream body = new ByteArrayOutputStream();
            body.write(0); // latin1
            body.write(mime.getBytes(StandardCharsets.US_ASCII)); body.write(0);
            body.write(3); // front cover
            body.write(0); // desc empty
            body.write(cover);
            byte[] b = body.toByteArray();
            ByteArrayOutputStream f = new ByteArrayOutputStream();
            f.write("APIC".getBytes(StandardCharsets.US_ASCII));
            f.write(new byte[]{(byte)(b.length>>24),(byte)(b.length>>16),(byte)(b.length>>8),(byte)b.length,0,0});
            f.write(b);
            return f.toByteArray();
        }
    }

    // ---------- 转码：解码到 WAV / 编码 AAC M4A ----------
    static class Transcoder {
        static class Decoded { int sampleRate; int channels; }

        interface PcmSink { void onFormat(int sampleRate, int channels) throws Exception;
                            void onPcm(byte[] data, int len, long ptsUs) throws Exception; }

        static void decode(File in, PcmSink sink) throws Exception {
            MediaExtractor ex = new MediaExtractor();
            ex.setDataSource(in.getAbsolutePath());
            int track = -1; MediaFormat fmt = null;
            for (int i = 0; i < ex.getTrackCount(); i++) {
                MediaFormat f = ex.getTrackFormat(i);
                String mime = f.getString(MediaFormat.KEY_MIME);
                if (mime != null && mime.startsWith("audio/")) { track = i; fmt = f; break; }
            }
            if (track < 0) { ex.release(); throw new Exception("找不到音频轨道"); }
            ex.selectTrack(track);
            String mime = fmt.getString(MediaFormat.KEY_MIME);
            MediaCodec dec = MediaCodec.createDecoderByType(mime);
            dec.configure(fmt, null, null, 0);
            dec.start();
            boolean inDone = false, outDone = false, fmtSent = false;
            MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
            long guard = 0;
            try {
                while (!outDone) {
                    if (++guard > 2_000_000) throw new Exception("解码超时");
                    if (!inDone) {
                        int idx = dec.dequeueInputBuffer(10000);
                        if (idx >= 0) {
                            ByteBuffer ib = dec.getInputBuffer(idx);
                            int n = ex.readSampleData(ib, 0);
                            if (n < 0) {
                                dec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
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
                        sink.onFormat(of.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                                      of.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
                        fmtSent = true;
                    } else if (oidx >= 0) {
                        if (!fmtSent) {
                            MediaFormat of = dec.getOutputFormat();
                            sink.onFormat(of.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                                          of.getInteger(MediaFormat.KEY_CHANNEL_COUNT));
                            fmtSent = true;
                        }
                        if (info.size > 0) {
                            ByteBuffer ob = dec.getOutputBuffer(oidx);
                            ob.position(info.offset); ob.limit(info.offset + info.size);
                            byte[] pcm = new byte[info.size];
                            ob.get(pcm);
                            sink.onPcm(pcm, pcm.length, info.presentationTimeUs);
                        }
                        dec.releaseOutputBuffer(oidx, false);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) outDone = true;
                    }
                }
            } finally {
                try { dec.stop(); } catch (Exception ignored) {}
                dec.release(); ex.release();
            }
        }

        static void toWav(File in, final File out) throws Exception {
            final RandomAccessFile[] raf = new RandomAccessFile[1];
            final int[] sr = {44100}, ch = {2};
            final long[] dataLen = {0};
            try {
                decode(in, new PcmSink() {
                    public void onFormat(int sampleRate, int channels) throws Exception {
                        sr[0] = sampleRate; ch[0] = channels;
                        raf[0] = new RandomAccessFile(out, "rw");
                        raf[0].write(new byte[44]);
                    }
                    public void onPcm(byte[] data, int len, long pts) throws Exception {
                        raf[0].write(data, 0, len);
                        dataLen[0] += len;
                    }
                });
                if (raf[0] == null) throw new Exception("解码失败");
                raf[0].seek(0);
                raf[0].write(wavHeader(sr[0], ch[0], dataLen[0]));
            } finally {
                if (raf[0] != null) raf[0].close();
            }
        }

        static byte[] wavHeader(int sr, int ch, long dataLen) {
            ByteBuffer b = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN);
            b.put("RIFF".getBytes(StandardCharsets.US_ASCII));
            b.putInt((int) (36 + dataLen));
            b.put("WAVE".getBytes(StandardCharsets.US_ASCII));
            b.put("fmt ".getBytes(StandardCharsets.US_ASCII));
            b.putInt(16); b.putShort((short) 1); b.putShort((short) ch);
            b.putInt(sr); b.putInt(sr * ch * 2); b.putShort((short) (ch * 2)); b.putShort((short) 16);
            b.put("data".getBytes(StandardCharsets.US_ASCII));
            b.putInt((int) dataLen);
            return b.array();
        }

        static void toM4a(File in, final File out) throws Exception {
            final MediaCodec[] enc = new MediaCodec[1];
            final MediaMuxer[] mux = new MediaMuxer[1];
            final int[] trackIdx = {-1};
            final boolean[] muxStarted = {false};
            final long[] lastPts = {0};
            try {
                decode(in, new PcmSink() {
                    public void onFormat(int sampleRate, int channels) throws Exception {
                        int ch = Math.min(channels, 2);
                        MediaFormat f = MediaFormat.createAudioFormat("audio/mp4a-latm", sampleRate, ch);
                        f.setInteger(MediaFormat.KEY_AAC_PROFILE, 2); // AAC LC
                        f.setInteger(MediaFormat.KEY_BIT_RATE, 192000);
                        f.setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 65536);
                        enc[0] = MediaCodec.createEncoderByType("audio/mp4a-latm");
                        enc[0].configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE);
                        enc[0].start();
                        mux[0] = new MediaMuxer(out.getAbsolutePath(), MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4);
                    }
                    public void onPcm(byte[] data, int len, long pts) throws Exception {
                        int off = 0;
                        while (off < len) {
                            int idx = enc[0].dequeueInputBuffer(10000);
                            if (idx < 0) { drain(false); continue; }
                            ByteBuffer ib = enc[0].getInputBuffer(idx);
                            int cap = ib.capacity();
                            int n = Math.min(cap, len - off);
                            ib.clear(); ib.put(data, off, n);
                            long p = pts + (long) off * 1_000_000L / (44100L * 4);
                            if (p <= lastPts[0]) p = lastPts[0] + 1;
                            lastPts[0] = p;
                            enc[0].queueInputBuffer(idx, 0, n, p, 0);
                            off += n;
                            drain(false);
                        }
                    }
                    void drain(boolean eos) throws Exception {
                        MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                        while (true) {
                            int idx = enc[0].dequeueOutputBuffer(info, eos ? 10000 : 0);
                            if (idx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                                trackIdx[0] = mux[0].addTrack(enc[0].getOutputFormat());
                                mux[0].start(); muxStarted[0] = true;
                            } else if (idx >= 0) {
                                if (info.size > 0 && muxStarted[0]) {
                                    ByteBuffer ob = enc[0].getOutputBuffer(idx);
                                    ob.position(info.offset); ob.limit(info.offset + info.size);
                                    mux[0].writeSampleData(trackIdx[0], ob, info);
                                }
                                enc[0].releaseOutputBuffer(idx, false);
                                if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) return;
                            } else return;
                        }
                    }
                });
                // EOS
                int idx = enc[0].dequeueInputBuffer(10000);
                if (idx >= 0) enc[0].queueInputBuffer(idx, 0, 0, lastPts[0] + 1, MediaCodec.BUFFER_FLAG_END_OF_STREAM);
                MediaCodec.BufferInfo info = new MediaCodec.BufferInfo();
                long guard = 0;
                while (++guard < 100000) {
                    int o = enc[0].dequeueOutputBuffer(info, 10000);
                    if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                        trackIdx[0] = mux[0].addTrack(enc[0].getOutputFormat());
                        mux[0].start(); muxStarted[0] = true;
                    } else if (o >= 0) {
                        if (info.size > 0 && muxStarted[0]) {
                            ByteBuffer ob = enc[0].getOutputBuffer(o);
                            ob.position(info.offset); ob.limit(info.offset + info.size);
                            mux[0].writeSampleData(trackIdx[0], ob, info);
                        }
                        enc[0].releaseOutputBuffer(o, false);
                        if ((info.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0) break;
                    }
                }
            } finally {
                if (enc[0] != null) { try { enc[0].stop(); } catch (Exception ignored) {} enc[0].release(); }
                if (mux[0] != null) { try { if (muxStarted[0]) mux[0].stop(); } catch (Exception ignored) {} mux[0].release(); }
            }
        }
    }
}
