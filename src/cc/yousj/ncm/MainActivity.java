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
import android.database.Cursor;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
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
    Button convertEnhanceBtn, updateBtn;
    final List<Job> jobs = new ArrayList<>();
    LinearLayout listBox;
    TextView statusTv, countTv;
    Button pickBtn, startBtn;
    ProgressBar progress;
    final List<Button> chipBtns = new ArrayList<>();
    final ExecutorService exec = Executors.newSingleThreadExecutor();
    volatile boolean running = false;
    ScrollView scrollView;
    Button tab1Btn, tab2Btn, tab3Btn;
    LinearLayout pageConvert, pageStems, pagePlayer, stemsSongBox, playerListBox;
    TextView stemsOutDirTv;
    int currentTab = 0;
    boolean pickForStems = false;
    LinearLayout stemsBox, stemsResultsBox;
    TextView stemsSelTv, stemsStatusTv;
    ProgressBar stemsProgress;
    Button stemsStartBtn, stemsSaveAllBtn, convertSurroundBtn;
    Job stemsSelected;
    int stemsFormat = 0; // STEM_FMTS 下标
    int stemsQuality = 0; //0 standard 1 max
    boolean stemsEnhance = true;
    boolean convertSurround = false;
    volatile boolean stemsRunning = false;
    final List<StemFile> stemFiles = new ArrayList<>();
    static final String API_BASE = "https://yousj.cc/tools/audio/api";

    static class StemFile {
        String jobId, name, label; long size;
        Uri outUri; File tmp; boolean saved;
        Button saveBtn; TextView stateTv;
    }

    static class Job {
        Uri uri; String name; long size;
        String title, artist, album, fmt;
        byte[] cover;
        int state = 0; //0待处理 1处理中 2完成 3失败
        String msg = "等待转换";
        Uri outUri; String outName; File tmpResult; boolean saved; Button saveBtn;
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
        TextView ver = tv("v1.4.1", 12, MUTED, false);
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

        TextView h1 = tv("音频工坊", 24, INK, true);
        h1.setIncludeFontPadding(false);
        h1.setPadding(0, dp(16), 0, 0);
        root.addView(h1);
        TextView sub = tv("NCM 解密在手机本地完成，AI 分轨走云端。保留歌名、歌手、专辑和封面。", 13, MUTED, false);
        sub.setLineSpacing(dp(3), 1f); sub.setPadding(0, dp(7), 0, 0);
        root.addView(sub);

        // 分段页签：点击真切换，只显示当前页
        LinearLayout menu = new LinearLayout(this);
        menu.setOrientation(LinearLayout.HORIZONTAL);
        menu.setBackground(bg(CARD, 14, LINE, 1));
        menu.setPadding(dp(4), dp(4), dp(4), dp(4));
        tab1Btn = segTab("NCM 解密", 0);
        tab2Btn = segTab("AI 分轨", 1);
        tab3Btn = segTab("播放器", 2);
        menu.addView(tab1Btn, new LinearLayout.LayoutParams(0, dp(42), 1f));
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
        TextView dropBig = tv("把 .ncm 或音频文件扔进来", 16, INK, true); dropBig.setGravity(Gravity.CENTER); info.addView(dropBig);
        TextView infoSub = tv("自动扫描 Download/netease/cloudmusic/Music/ 里的 .ncm，也可打开系统文件管理器手动多选", 13f, MUTED, false); infoSub.setGravity(Gravity.CENTER);
        infoSub.setPadding(0, dp(5), 0, 0); infoSub.setLineSpacing(dp(2), 1f);
        info.addView(infoSub);
        pageConvert.addView(info, marginTop(14));

        // 格式选择（跟电脑版一样齐全，3 列网格不挤）
        pageConvert.addView(sectionLabel("输出格式"), marginTop(18));
        String[] chipSubs = {"MP3/FLAC直出","无损","AAC","320k","无损","带封面视频","Vorbis","192k","VP9视频"};
        for (int r = 0; r < 3; r++) {
            LinearLayout chips = new LinearLayout(this);
            chips.setOrientation(LinearLayout.HORIZONTAL);
            for (int col = 0; col < 3; col++) {
                final int idx = r * 3 + col;
                Button c = new Button(this);
                c.setText(CONVERT_FMTS[idx] + "\n" + chipSubs[idx]);
                c.setTextSize(13.5f); c.setAllCaps(false);
                c.setOnClickListener(v -> { if (!running) { formatMode = idx; refreshChips(); } });
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, dp(52), 1f);
                if (col > 0) lp.leftMargin = dp(8);
                chips.addView(c, lp);
                chipBtns.add(c);
            }
            pageConvert.addView(chips, marginTop(r == 0 ? 10 : 8));
        }
        refreshChips();
        // 增强 + 环绕：开关行（默认关）
        convertEnhanceBtn = toggleRow("音质增强", "Yousj Enhance · 开了多给一份增强版，原版保留");
        convertEnhanceBtn.setOnClickListener(v -> { if (!running) { convertEnhance = !convertEnhance; refreshConvertToggles(); } });
        pageConvert.addView(convertEnhanceBtn, marginTop(14));
        convertSurroundBtn = toggleRow("360° 环绕声", "声音在耳边绕转 · 单独出一份环绕版");
        convertSurroundBtn.setOnClickListener(v -> { if (!running) { convertSurround = !convertSurround; refreshConvertToggles(); } });
        pageConvert.addView(convertSurroundBtn, marginTop(8));
        refreshConvertToggles();

        // 操作按钮
        scanBtn = bigButton("扫描网易云目录找 NCM", CARD2, AMBER);
        scanBtn.setOnClickListener(v -> scanNetease(true));
        pageConvert.addView(scanBtn, marginTop(14));

        pickBtn = bigButton("＋  用系统文件管理器选择 NCM / 音频（可多选）", CARD2, INK);
        pickBtn.setOnClickListener(v -> pickFiles(false));
        pageConvert.addView(pickBtn, marginTop(8));

        pageConvert.addView(sectionLabel("输出目录"), marginTop(16));
        outDirTv = tv(outDirDisplay(), 13.5f, AMBER, false);
        outDirTv.setPadding(0, dp(6), 0, 0);
        pageConvert.addView(outDirTv);
        Button outDirBtn = bigButton("用系统文件管理器选择输出目录（记住）", CARD2, INK);
        outDirBtn.setOnClickListener(v -> requestOutTree());
        pageConvert.addView(outDirBtn, marginTop(10));

        startBtn = bigButton("开始转换", AMBER, BG);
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

        buildStemsSection(pageStems);
        buildPlayerSection(pagePlayer);
        showPage(0);

        TextView foot = tv("仅处理你自己拥有的文件 · 分轨/环绕走云端，处理完自动删除\n闽ICP备2024081644号-2 · yousj@yousj.cc", 12, MUTED, false);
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
    }


    // 默认扫描网易云目录：直读能读就直读；否则用记住的 SAF 授权；都没有时引导授权一次
    void scanNetease(boolean userTapped) {
        exec.execute(() -> {
            // 1) 直读默认目录（部分机型/已授权时可用）
            List<Uri> found = new ArrayList<>();
            scanDirDirect(new File(NETEASE_DIR), 0, found);
            if (!found.isEmpty()) {
                runOnUiThread(() -> {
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
        exec.execute(() -> {
            List<Uri> found = new ArrayList<>();
            try {
                if ("file".equals(tree.getScheme())) {
                    // 厂商文件管理器回传的本地目录
                    scanDirDirect(new File(tree.getPath()), 0, found);
                    runOnUiThread(() -> {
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
                runOnUiThread(() -> statusTv.setText("记住的目录授权失效了，点「扫描网易云目录找 NCM」重新授权一次。"));
                getSharedPreferences("ncm", MODE_PRIVATE).edit().remove("tree_uri").apply();
                return;
            }
            runOnUiThread(() -> {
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
        // 优先拉起系统文件管理器（小米澎湃/华为等）选文件，拉不起回退原生 SAF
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
                try {
                    getContentResolver().takePersistableUriPermission(tree,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
                } catch (Exception ignored) {}
                getSharedPreferences("ncm", MODE_PRIVATE).edit()
                    .putString("out_tree_uri", tree.toString()).apply();
                outDirTv.setText(outDirDisplay());
                toast("输出目录记住了");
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
        if (added > 0 && pickForStems && jobs.size() > before) {
            selectForStems(jobs.get(before));
        } else if (added > 0) statusTv.setText("已加入 " + added + " 个文件，选好格式点「开始转换」。");
        else toast("没有可加入的文件");
        pickForStems = false;
        refreshStemsSongList(); refreshPlayerList();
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
        jobs.add(j);
        listBox.addView(buildRow(j), marginTop(jobs.size() > 1 ? 10 : 0));
        countTv.setText("共 " + jobs.size() + " 个");
        // 后台读 NCM 元信息显示封面歌名
        exec.execute(() -> {
            try {
                if (j.name.toLowerCase(Locale.ROOT).endsWith(".ncm")) {
                    byte[] head = readAll(uri, 4 * 1024 * 1024);
                    Ncm.Meta m = Ncm.parseMeta(head);
                    if (m != null) {
                        j.title = m.title != null ? m.title : j.title;
                        j.artist = m.artist; j.album = m.album; j.fmt = m.format; j.cover = m.cover;
                        runOnUiThread(() -> refreshRow(j));
                    }
                }
            } catch (Exception ignored) {}
        });
        refreshStemsSongList();
        return true;
    }

    View buildRow(Job j) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setBackground(bg(CARD, 14, LINE, 1));
        row.setPadding(dp(12), dp(11), dp(12), dp(11));
        j.row = row;
        ImageView iv = new ImageView(this);
        iv.setScaleType(ImageView.ScaleType.CENTER_CROP);
        iv.setBackground(bg(CARD2, 12, LINE, 1));
        j.coverIv = iv;
        row.addView(iv, new LinearLayout.LayoutParams(dp(46), dp(46)));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setPadding(dp(12), 0, dp(8), 0);
        j.titleTv = tv(j.title, 14, INK, true);
        j.titleTv.setMaxLines(1); j.titleTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        j.subTv = tv(subText(j), 12.5f, MUTED, false);
        j.subTv.setMaxLines(1); j.subTv.setEllipsize(android.text.TextUtils.TruncateAt.END);
        texts.addView(j.titleTv); texts.addView(j.subTv);
        row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
        j.stateTv = tv(j.msg, 12.5f, MUTED, false);
        j.stateTv.setGravity(Gravity.END);
        row.addView(j.stateTv);
        Button playBtn = new Button(this);
        playBtn.setText("播放");
        playBtn.setTextSize(13); playBtn.setAllCaps(false);
        playBtn.setTextColor(AMBER); playBtn.setTypeface(Typeface.DEFAULT_BOLD);
        playBtn.setBackground(bg(CARD2, 12, LINE, 1));
        playBtn.setOnClickListener(v -> playJobDirect(j));
        LinearLayout.LayoutParams plLp = new LinearLayout.LayoutParams(dp(52), dp(36));
        plLp.leftMargin = dp(10);
        row.addView(playBtn, plLp);
        Button stemBtn = new Button(this);
        stemBtn.setText("分轨");
        stemBtn.setTextSize(13); stemBtn.setAllCaps(false);
        stemBtn.setTextColor(AMBER); stemBtn.setTypeface(Typeface.DEFAULT_BOLD);
        stemBtn.setBackground(bg(CARD2, 12, LINE, 1));
        stemBtn.setOnClickListener(v -> selectForStems(j));
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(dp(52), dp(36));
        stLp.leftMargin = dp(10);
        row.addView(stemBtn, stLp);
        j.saveBtn = new Button(this);
        j.saveBtn.setText("保存");
        j.saveBtn.setTextSize(13); j.saveBtn.setAllCaps(false);
        j.saveBtn.setTextColor(BG); j.saveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        j.saveBtn.setBackground(bg(AMBER, 12, 0, 0));
        j.saveBtn.setVisibility(View.GONE);
        j.saveBtn.setOnClickListener(v -> saveOne(j));
        LinearLayout.LayoutParams sbLp = new LinearLayout.LayoutParams(dp(56), dp(36));
        sbLp.leftMargin = dp(10);
        row.addView(j.saveBtn, sbLp);
        row.setOnClickListener(v -> {
            if (j.state == 2 && j.outUri != null) openOut(j);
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
        j.titleTv.setText(j.title);
        j.subTv.setText(subText(j));
        j.stateTv.setText(j.msg);
        j.stateTv.setTextColor(j.state == 2 ? GREEN : j.state == 3 ? RED : j.state == 1 ? AMBER : MUTED);
        if (j.saveBtn != null) {
            j.saveBtn.setVisibility(j.state == 2 && !j.saved ? View.VISIBLE : View.GONE);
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

    void startConvert() {
        if (running) return;
        List<Job> todo = new ArrayList<>();
        for (Job j : jobs) if (j.state != 2) todo.add(j);
        if (todo.isEmpty()) { toast(jobs.isEmpty() ? "先选文件" : "都转换完了"); return; }
        running = true;
        pickBtn.setEnabled(false); startBtn.setEnabled(false);
        startBtn.setText("转换中…");
        progress.setVisibility(View.VISIBLE);
        progress.setMax(todo.size()); progress.setProgress(0);
        final int mode = formatMode;
        exec.execute(() -> {
            int done = 0, ok = 0;
            for (Job j : todo) {
                j.state = 1; j.msg = "转换中";
                runOnUiThread(() -> refreshRow(j));
                try {
                    if (convertEnhance || convertSurround || mode >= 3) convertCloudOne(j, mode);
                    else convertOne(j, mode);
                    j.state = 2; j.msg = "完成 · 待保存"; ok++;
                } catch (Exception e) {
                    j.state = 3; j.msg = "失败";
                    final String em = e.getMessage();
                    runOnUiThread(() -> toast(j.name + "：" + (em == null ? "转换失败" : em)));
                }
                done++;
                final int d = done;
                runOnUiThread(() -> { refreshRow(j); progress.setProgress(d); });
            }
            final int okF = ok, total = todo.size();
            runOnUiThread(() -> {
                running = false;
                pickBtn.setEnabled(true); startBtn.setEnabled(true);
                startBtn.setText("开始转换");
                progress.setVisibility(View.GONE);
                statusTv.setText("转换完成 " + okF + "/" + total + "。不会自动保存，点每行「保存」存单个，或点「全部保存到输出目录」。");
                saveAllBtn.setVisibility(okF > 0 ? View.VISIBLE : View.GONE);
            });
        });
    }

    void convertOne(Job j, int mode) throws Exception {
        boolean isNcm = j.name.toLowerCase(Locale.ROOT).endsWith(".ncm");
        byte[] audio; String srcFmt;
        if (isNcm) {
            byte[] data = readAll(j.uri, -1);
            Ncm.Result r = Ncm.decrypt(data);
            audio = r.audio; srcFmt = r.format;
            if (r.meta != null) {
                if (r.meta.title != null) j.title = r.meta.title;
                j.artist = r.meta.artist; j.album = r.meta.album; j.cover = r.meta.cover;
            }
        } else {
            audio = readAll(j.uri, -1);
            srcFmt = extOf(j.name);
            if (srcFmt.isEmpty()) srcFmt = sniff(audio);
        }
        String base = safeName(j.title != null && !j.title.isEmpty() ? j.title : stripExt(j.name));
        if (j.artist != null && !j.artist.isEmpty() && !base.contains(j.artist)) base = safeName(j.artist + " - " + base);

        File tmpIn = null, tmpOut = null;
        try {
            byte[] outBytes; String outExt;
            if (mode == 0) {
                outExt = srcFmt;
                outBytes = audio;
                if ("mp3".equals(srcFmt)) outBytes = Id3.embed(audio, j.title, j.artist, j.album, j.cover);
            } else {
                tmpIn = writeTemp(audio, "." + srcFmt);
                outExt = mode == 1 ? "wav" : "m4a";
                tmpOut = new File(getCacheDir(), "out_" + System.nanoTime() + "." + outExt);
                if (mode == 1) Transcoder.toWav(tmpIn, tmpOut);
                else Transcoder.toM4a(tmpIn, tmpOut);
                outBytes = readFile(tmpOut);
            }
            String outName = base + "." + outExt;
            File resDir = new File(getCacheDir(), "results");
            if (!resDir.exists()) resDir.mkdirs();
            File rf = new File(resDir, System.nanoTime() + "_" + outName);
            try (FileOutputStream fos = new FileOutputStream(rf)) { fos.write(outBytes); }
            j.tmpResult = rf;
            j.outName = outName;
            j.saved = false; j.outUri = null;
        } finally {
            if (tmpIn != null) tmpIn.delete();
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
        if (j.tmpResult == null || j.saved) return;
        j.saveBtn.setEnabled(false);
        exec.execute(() -> {
            try {
                int n = saveJobResults(j);
                j.saved = true; j.msg = "已保存 · 点开播放";
                runOnUiThread(() -> { refreshRow(j); toast("已保存 " + n + " 个文件"); });
            } catch (Exception e) {
                runOnUiThread(() -> { j.saveBtn.setEnabled(true); toast("保存失败：" + e.getMessage()); });
            }
        });
    }

    int saveJobResults(Job j) throws Exception {
        String savedTree = getSharedPreferences("ncm", MODE_PRIVATE).getString("out_tree_uri", null);
        int n = 0;
        if (!j.resultFiles.isEmpty()) {
            for (int i = 0; i < j.resultFiles.size(); i++) {
                byte[] bytes = readFile(j.resultFiles.get(i));
                String name = j.resultNames.get(i);
                Uri uri = savedTree != null ? saveToTree(Uri.parse(savedTree), name, bytes)
                    : saveToDownloads(name, bytes, mimeOf(name));
                if (n == 0) j.outUri = uri;
                n++;
            }
        } else {
            byte[] bytes = readFile(j.tmpResult);
            j.outUri = savedTree != null ? saveToTree(Uri.parse(savedTree), j.outName, bytes)
                : saveToDownloads(j.outName, bytes, mimeOf(j.outName));
            n = 1;
        }
        return n;
    }

    void saveAll() {
        List<Job> todo = new ArrayList<>();
        for (Job j : jobs) if (j.state == 2 && !j.saved) todo.add(j);
        if (todo.isEmpty()) { toast("没有待保存的"); return; }
        saveAllBtn.setEnabled(false);
        exec.execute(() -> {
            int ok = 0;
            for (Job j : todo) {
                try {
                    saveJobResults(j);
                    j.saved = true; j.msg = "已保存 · 点开播放"; ok++;
                } catch (Exception ignored) {}
                runOnUiThread(() -> refreshRow(j));
            }
            final int okF = ok;
            runOnUiThread(() -> {
                saveAllBtn.setEnabled(true);
                statusTv.setText("已保存 " + okF + "/" + todo.size() + " 到 " + outDirDisplay());
            });
        });
    }

    Uri saveToTree(Uri tree, String name, byte[] bytes) throws Exception {
        if ("file".equals(tree.getScheme())) {
            // 厂商文件管理器选的本地目录，直接写文件
            File dir = new File(tree.getPath());
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, name);
            try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(bytes); }
            return Uri.fromFile(f);
        }
        String rootId = DocumentsContract.getTreeDocumentId(tree);
        Uri rootDoc = DocumentsContract.buildDocumentUriUsingTree(tree, rootId);
        Uri created = DocumentsContract.createDocument(
            getContentResolver(), rootDoc, mimeOf(name), name);
        if (created == null) throw new Exception("在输出目录建不了文件");
        try (OutputStream os = getContentResolver().openOutputStream(created)) {
            if (os == null) throw new Exception("写不进输出目录");
            os.write(bytes);
        }
        return created;
    }

    Uri saveToDownloads(String name, byte[] bytes, String mime) throws Exception {
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
            cv.put(MediaStore.Downloads.MIME_TYPE, mime);
            cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Yousj音乐转换器");
            cv.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new Exception("保存失败");
            try (OutputStream os = getContentResolver().openOutputStream(uri)) {
                if (os == null) throw new Exception("保存失败");
                os.write(bytes);
            }
            cv.clear(); cv.put(MediaStore.Downloads.IS_PENDING, 0);
            getContentResolver().update(uri, cv, null, null);
            return uri;
        } else {
            File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Yousj音乐转换器");
            if (!dir.exists()) dir.mkdirs();
            File f = new File(dir, name);
            try (FileOutputStream fos = new FileOutputStream(f)) { fos.write(bytes); }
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

    // ---------- ② AI 分轨（云端后端）+ 360° 环绕声 ----------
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
        if (pageStems != null) pageStems.setVisibility(idx == 1 ? View.VISIBLE : View.GONE);
        if (pagePlayer != null) pagePlayer.setVisibility(idx == 2 ? View.VISIBLE : View.GONE);
        Button[] tabs = {tab1Btn, tab2Btn, tab3Btn};
        for (int i = 0; i < tabs.length; i++) {
            if (tabs[i] == null) continue;
            boolean sel = i == idx;
            tabs[i].setBackground(bg(sel ? AMBER : Color.TRANSPARENT, 11, 0, 0));
            tabs[i].setTextColor(sel ? BG : MUTED);
            tabs[i].setTypeface(sel ? Typeface.DEFAULT_BOLD : Typeface.DEFAULT);
        }
        if (idx == 1) { refreshStemsSongList(); if (stemsOutDirTv != null) stemsOutDirTv.setText("保存到：" + outDirDisplay()); }
        if (idx == 2) refreshPlayerList();
        if (scrollView != null) scrollView.post(() -> scrollView.scrollTo(0, 0));
    }

    void setTabStyle(boolean first) { showPage(first ? 0 : 1); }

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
        styleToggle(convertSurroundBtn, convertSurround);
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

    void buildStemsSection(LinearLayout root) {
        stemsBox = new LinearLayout(this);
        stemsBox.setOrientation(LinearLayout.VERTICAL);
        TextView h = tv("AI 人声分轨", 22, INK, true);
        h.setIncludeFontPadding(false);
        stemsBox.addView(h, marginTop(16));
        TextView d = tv("选一首歌，云端 AI 分出原曲 / 人声 / 鼓点 / 贝斯 / 伴奏乐器 / 纯伴奏。NCM 会先解密，再分轨。4 分钟歌约 25–30 分钟，结果手动逐条保存。", 13, MUTED, false);
        d.setLineSpacing(dp(3), 1f); d.setPadding(0, dp(7), 0, 0);
        stemsBox.addView(d);

        stemsBox.addView(sectionLabel("选歌"), marginTop(16));
        stemsSongBox = new LinearLayout(this);
        stemsSongBox.setOrientation(LinearLayout.VERTICAL);
        stemsBox.addView(stemsSongBox, marginTop(8));
        stemsSelTv = tv("还没选歌，点上面一首，或手动选文件", 13.5f, AMBER, false);
        stemsSelTv.setPadding(0, dp(10), 0, 0);
        stemsBox.addView(stemsSelTv);
        Button pick = bigButton("＋  用系统文件管理器选择要分轨的歌曲", CARD2, INK);
        pick.setOnClickListener(v -> pickFiles(true));
        stemsBox.addView(pick, marginTop(10));
        Button scan2 = bigButton("扫描网易云目录找 NCM", CARD, MUTED);
        scan2.setOnClickListener(v -> scanNetease(true));
        stemsBox.addView(scan2, marginTop(8));

        stemsBox.addView(sectionLabel("输出格式"), marginTop(16));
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
        enhBtn.setOnClickListener(v -> { if (!stemsRunning) { stemsEnhance = !stemsEnhance; refreshEnh.run(); } });
        refreshEnh.run();
        stemsBox.addView(enhBtn, marginTop(12));

        stemsOutDirTv = tv("保存到：" + outDirDisplay(), 12.5f, MUTED, false);
        stemsBox.addView(stemsOutDirTv, marginTop(14));
        stemsStartBtn = bigButton("开始 AI 分轨", AMBER, BG);
        stemsStartBtn.setOnClickListener(v -> startStems());
        stemsBox.addView(stemsStartBtn, marginTop(16));

        stemsProgress = new ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal);
        stemsProgress.setMax(100);
        stemsProgress.setVisibility(View.GONE);
        stemsBox.addView(stemsProgress, marginTop(14));

        stemsStatusTv = tv("", 13, MUTED, false);
        stemsStatusTv.setLineSpacing(dp(3), 1f);
        stemsBox.addView(stemsStatusTv, marginTop(10));

        stemsSaveAllBtn = bigButton("全部保存到输出目录", CARD2, AMBER);
        stemsSaveAllBtn.setVisibility(View.GONE);
        stemsSaveAllBtn.setOnClickListener(v -> saveAllStems());
        stemsBox.addView(stemsSaveAllBtn, marginTop(12));

        stemsResultsBox = new LinearLayout(this);
        stemsResultsBox.setOrientation(LinearLayout.VERTICAL);
        stemsBox.addView(stemsResultsBox, marginTop(12));

        root.addView(stemsBox);
    }

    void refreshStemsSongList() {
        if (stemsSongBox == null) return;
        stemsSongBox.removeAllViews();
        if (jobs.isEmpty()) {
            TextView e = tv("还没有歌。先扫描网易云目录，或手动选一首。", 13, MUTED, false);
            stemsSongBox.addView(e);
            return;
        }
        for (Job j : jobs) {
            final Job job = j;
            boolean sel = stemsSelected == j;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setBackground(bg(sel ? CARD2 : CARD, 13, sel ? AMBER : LINE, 1));
            row.setPadding(dp(14), dp(11), dp(14), dp(11));
            LinearLayout texts = new LinearLayout(this);
            texts.setOrientation(LinearLayout.VERTICAL);
            TextView t = tv(j.title != null ? j.title : j.name, 14, INK, sel);
            t.setMaxLines(1); t.setEllipsize(android.text.TextUtils.TruncateAt.END);
            TextView sub2 = tv(j.name + (j.size > 0 ? " · " + humanSize(j.size) : ""), 12, MUTED, false);
            sub2.setMaxLines(1); sub2.setEllipsize(android.text.TextUtils.TruncateAt.END);
            texts.addView(t); texts.addView(sub2);
            row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
            TextView mark = tv(sel ? "已选" : "选这首", 12.5f, sel ? AMBER : MUTED, sel);
            row.addView(mark);
            row.setOnClickListener(v -> selectForStems(job));
            stemsSongBox.addView(row, marginTop(stemsSongBox.getChildCount() > 0 ? 8 : 0));
        }
    }

    void buildPlayerSection(LinearLayout root) {
        TextView h = tv("音乐播放器", 22, INK, true);
        h.setIncludeFontPadding(false);
        root.addView(h, marginTop(16));
        TextView d = tv("NCM 可直接播放（不用先转换），也播 MP4 / MP3 / FLAC / WAV / M4A。可暂停、单曲循环、列表循环，播放列表关掉 App 再打开还在，每首可去掉。", 13, MUTED, false);
        d.setLineSpacing(dp(3), 1f); d.setPadding(0, dp(7), 0, 0);
        root.addView(d);
        Button open = bigButton("打开播放器", AMBER, BG);
        open.setOnClickListener(v -> startActivity(new Intent(this, PlayerActivity.class)));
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
            row.addView(tv("播放", 12.5f, AMBER, true));
            row.setOnClickListener(v -> {
                if (job.outUri != null) openOut(job);
                else if (job.name.toLowerCase(Locale.ROOT).endsWith(".ncm")) playJobDirect(job);
                else toast("先在 NCM 页点保存，再播放");
            });
            playerListBox.addView(row, marginTop(shown > 0 ? 8 : 0));
            shown++;
        }
        if (shown == 0) playerListBox.addView(tv("还没有歌。NCM 页扫描到的 .ncm 会出现在这里点开直接播，或点上面打开播放器选文件。", 13, MUTED, false));
    }

    void selectForStems(Job j) {
        stemsSelected = j;
        if (stemsSelTv != null)
            stemsSelTv.setText("已选：" + (j.title != null ? j.title : j.name)
                + (j.name.toLowerCase(Locale.ROOT).endsWith(".ncm") ? "（NCM，分轨前先解密）" : ""));
        showPage(1);
    }

    String stemsFmtName() { return STEM_FMTS[Math.max(0, Math.min(stemsFormat, STEM_FMTS.length - 1))]; }

    void startStems() {
        if (stemsRunning) return;
        Job sel = stemsSelected;
        if (sel == null && !jobs.isEmpty()) sel = jobs.get(0);
        if (sel == null) { toast("先选一首歌"); return; }
        if (sel.size > 80L * 1024 * 1024) { toast("文件超过 80MB，分轨上限 80MB"); return; }
        stemsSelected = sel;
        stemsRunning = true;
        stemsStartBtn.setEnabled(false);
        stemsStartBtn.setText("分轨中…（可以切后台，别杀 App）");
        stemsProgress.setVisibility(View.VISIBLE);
        stemsProgress.setProgress(0);
        stemsSaveAllBtn.setVisibility(View.GONE);
        stemsResultsBox.removeAllViews();
        stemFiles.clear();
        final Job job = sel;
        final String fmt = stemsFmtName();
        exec.execute(() -> {
            File decryptedTmp = null;
            try {
                Map<String, String> fields = new LinkedHashMap<>();
                fields.put("format", fmt);
                fields.put("enhance", stemsEnhance ? "1" : "0");
                fields.put("quality", stemsQuality == 1 ? "max" : "standard");
                fields.put("surround", "0"); // 360环绕只在转换页，分轨不出环绕版
                String jid;
                if (job.name.toLowerCase(Locale.ROOT).endsWith(".ncm")) {
                    runOnUiThread(() -> {
                        stemsProgress.setProgress(4);
                        stemsStatusTv.setText("第 1 步：NCM 解密中（手机本地）…");
                    });
                    byte[] data = readAll(job.uri, -1);
                    Ncm.Result r = Ncm.decrypt(data);
                    String title = r.meta != null && r.meta.title != null ? r.meta.title : stripExt(job.name);
                    String artist = r.meta != null ? r.meta.artist : job.artist;
                    if (r.meta != null) { job.title = title; job.artist = artist; job.album = r.meta.album; job.cover = r.meta.cover; }
                    String base = safeName(artist != null && !artist.isEmpty() ? artist + " - " + title : title);
                    decryptedTmp = writeTemp(r.audio, "." + r.format);
                    runOnUiThread(() -> {
                        stemsProgress.setProgress(10);
                        stemsStatusTv.setText("NCM 解密完成，第 2 步：上传并 AI 分轨中…");
                        refreshRow(job);
                    });
                    jid = uploadJobFile("/stems", decryptedTmp, base + "." + r.format, fields);
                } else {
                    runOnUiThread(() -> stemsStatusTv.setText("上传中，第 2 步：AI 分轨…"));
                    jid = uploadJob("/stems", job.uri, job.name, fields);
                }
                JSONObject done = pollJob(jid, (pct, msg) -> runOnUiThread(() -> {
                    stemsProgress.setProgress(Math.max(10, pct));
                    stemsStatusTv.setText(msg + "（" + pct + "%）");
                }));
                JSONArray files = done.optJSONArray("files");
                if (files == null || files.length() == 0) throw new Exception("分轨没有产出文件，换首歌再试");
                List<StemFile> list = new ArrayList<>();
                for (int i = 0; i < files.length(); i++) {
                    JSONObject f = files.getJSONObject(i);
                    StemFile sf = new StemFile();
                    sf.jobId = jid;
                    sf.name = f.optString("name");
                    sf.label = f.optString("label", sf.name);
                    sf.size = f.optLong("size");
                    list.add(sf);
                }
                runOnUiThread(() -> {
                    stemFiles.addAll(list);
                    for (StemFile sf : list) stemsResultsBox.addView(buildStemRow(sf), marginTop(10));
                    stemsStatusTv.setText("分轨完成，共 " + list.size() + " 条（含原曲）。点「保存」逐条存到输出目录，或点行播放。结果云端保留约 2 小时。");
                    stemsSaveAllBtn.setVisibility(View.VISIBLE);
                });
            } catch (Exception e) {
                final String em = e.getMessage();
                runOnUiThread(() -> stemsStatusTv.setText(em == null ? "分轨没成功：网络或服务器问题，稍后再试" : em));
            } finally {
                if (decryptedTmp != null) decryptedTmp.delete();
                stemsRunning = false;
                runOnUiThread(() -> {
                    stemsStartBtn.setEnabled(true);
                    stemsStartBtn.setText("开始 AI 分轨");
                    stemsProgress.setVisibility(View.GONE);
                });
            }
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
        texts.addView(t); texts.addView(sf.stateTv);
        row.addView(texts, new LinearLayout.LayoutParams(0, -2, 1f));
        sf.saveBtn = new Button(this);
        sf.saveBtn.setText("保存");
        sf.saveBtn.setTextSize(13); sf.saveBtn.setAllCaps(false);
        sf.saveBtn.setTextColor(BG); sf.saveBtn.setTypeface(Typeface.DEFAULT_BOLD);
        sf.saveBtn.setBackground(bg(AMBER, 12, 0, 0));
        sf.saveBtn.setOnClickListener(v -> saveStem(sf));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(56), dp(36));
        lp.leftMargin = dp(10);
        row.addView(sf.saveBtn, lp);
        row.setOnClickListener(v -> playStem(sf));
        return row;
    }

    File ensureStemTmp(StemFile sf) throws Exception {
        if (sf.tmp != null && sf.tmp.exists()) return sf.tmp;
        sf.tmp = downloadJobFile(sf.jobId, sf.name);
        return sf.tmp;
    }

    void saveStem(StemFile sf) {
        if (sf.saved) return;
        sf.saveBtn.setEnabled(false);
        exec.execute(() -> {
            try {
                File tmp = ensureStemTmp(sf);
                sf.outUri = saveFileToOutput(tmp, sf.name);
                sf.saved = true;
                runOnUiThread(() -> {
                    sf.saveBtn.setVisibility(View.GONE);
                    sf.stateTv.setText("已保存 · 点行播放");
                    toast("已保存 " + sf.name);
                });
            } catch (Exception e) {
                runOnUiThread(() -> { sf.saveBtn.setEnabled(true); toast("保存失败：" + e.getMessage()); });
            }
        });
    }

    void saveAllStems() {
        List<StemFile> todo = new ArrayList<>();
        for (StemFile sf : stemFiles) if (!sf.saved) todo.add(sf);
        if (todo.isEmpty()) { toast("没有待保存的"); return; }
        stemsSaveAllBtn.setEnabled(false);
        exec.execute(() -> {
            int ok = 0;
            for (StemFile sf : todo) {
                try {
                    File tmp = ensureStemTmp(sf);
                    sf.outUri = saveFileToOutput(tmp, sf.name);
                    sf.saved = true; ok++;
                    runOnUiThread(() -> {
                        sf.saveBtn.setVisibility(View.GONE);
                        sf.stateTv.setText("已保存 · 点行播放");
                    });
                } catch (Exception ignored) {}
            }
            final int okF = ok;
            runOnUiThread(() -> {
                stemsSaveAllBtn.setEnabled(true);
                stemsStatusTv.setText("已保存 " + okF + "/" + todo.size() + " 到 " + outDirDisplay());
            });
        });
    }

    void playStem(StemFile sf) {
        exec.execute(() -> {
            try {
                Uri uri = sf.outUri;
                if (uri == null) uri = Uri.fromFile(ensureStemTmp(sf));
                final Uri playUri = uri;
                runOnUiThread(() -> {
                    Intent it = new Intent(this, PlayerActivity.class);
                    it.setData(playUri);
                    it.putExtra("title", sf.name);
                    it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
                    startActivity(it);
                });
            } catch (Exception e) {
                runOnUiThread(() -> toast("下载失败：" + e.getMessage()));
            }
        });
    }

    Uri saveFileToOutput(File tmp, String name) throws Exception {
        String savedTree = getSharedPreferences("ncm", MODE_PRIVATE).getString("out_tree_uri", null);
        if (savedTree != null) {
            Uri tree = Uri.parse(savedTree);
            String rootId = DocumentsContract.getTreeDocumentId(tree);
            Uri rootDoc = DocumentsContract.buildDocumentUriUsingTree(tree, rootId);
            Uri created = DocumentsContract.createDocument(getContentResolver(), rootDoc, mimeOf(name), name);
            if (created == null) throw new Exception("在输出目录建不了文件");
            try (OutputStream os = getContentResolver().openOutputStream(created);
                 InputStream is = new FileInputStream(tmp)) {
                if (os == null) throw new Exception("写不进输出目录");
                byte[] buf = new byte[65536]; int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            }
            return created;
        }
        if (Build.VERSION.SDK_INT >= 29) {
            ContentValues cv = new ContentValues();
            cv.put(MediaStore.Downloads.DISPLAY_NAME, name);
            cv.put(MediaStore.Downloads.MIME_TYPE, mimeOf(name));
            cv.put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/Yousj音乐转换器");
            cv.put(MediaStore.Downloads.IS_PENDING, 1);
            Uri uri = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv);
            if (uri == null) throw new Exception("保存失败");
            try (OutputStream os = getContentResolver().openOutputStream(uri);
                 InputStream is = new FileInputStream(tmp)) {
                if (os == null) throw new Exception("保存失败");
                byte[] buf = new byte[65536]; int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
            }
            cv.clear(); cv.put(MediaStore.Downloads.IS_PENDING, 0);
            getContentResolver().update(uri, cv, null, null);
            return uri;
        }
        File dir = new File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "Yousj音乐转换器");
        if (!dir.exists()) dir.mkdirs();
        File f = new File(dir, name);
        try (OutputStream os = new FileOutputStream(f); InputStream is = new FileInputStream(tmp)) {
            byte[] buf = new byte[65536]; int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
        }
        return Uri.fromFile(f);
    }

    // 云端转换：新格式(MP3/FLAC/MP4/OGG/OPUS/WEBM)或开增强/环绕时走后端
    // 结果原版+增强版+环绕版全部下载，手动保存时一起存
    void convertCloudOne(Job j, int mode) throws Exception {
        String fmt;
        if (mode == 1) fmt = "wav";
        else if (mode == 2) fmt = "m4a";
        else if (mode >= 3) fmt = CONVERT_FMTS[mode].toLowerCase(Locale.ROOT);
        else {
            fmt = "mp3";
            if (j.fmt != null && !j.fmt.isEmpty()) fmt = j.fmt.toLowerCase(Locale.ROOT);
            else if ("flac".equals(extOf(j.name))) fmt = "flac";
        }
        Map<String, String> fields = new LinkedHashMap<>();
        fields.put("format", fmt);
        fields.put("enhance", convertEnhance ? "1" : "0");
        fields.put("surround", convertSurround ? "1" : "0");
        runOnUiThread(() -> { j.msg = "上传云端转换中"; refreshRow(j); });
        String jid = uploadJob("/convert", j.uri, j.name, fields);
        JSONObject done = pollJob(jid, (pct, msg) -> runOnUiThread(() -> {
            j.msg = msg; refreshRow(j);
        }));
        JSONArray files = done.optJSONArray("files");
        if (files == null || files.length() == 0) throw new Exception("云端没产出文件");
        j.resultFiles.clear(); j.resultNames.clear();
        for (int i = 0; i < files.length(); i++) {
            String n = files.getJSONObject(i).optString("name");
            if (n == null || n.isEmpty() || n.equals("cover.jpg")) continue;
            File tmp = downloadJobFile(jid, n);
            j.resultFiles.add(tmp); j.resultNames.add(n);
        }
        if (j.resultFiles.isEmpty()) throw new Exception("云端没产出文件");
        j.tmpResult = j.resultFiles.get(0);
        j.outName = j.resultNames.get(0);
        j.saved = false; j.outUri = null;
    }

    interface ProgressCb { void onProgress(int pct, String msg); }

    String uploadJob(String endpoint, Uri uri, String name, Map<String, String> fields) throws Exception {
        String boundary = "----yousj" + System.nanoTime();
        HttpURLConnection conn = (HttpURLConnection) new URL(API_BASE + endpoint).openConnection();
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(300000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setChunkedStreamingMode(65536);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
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
                byte[] buf = new byte[65536]; int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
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
        String boundary = "----yousj" + System.nanoTime();
        HttpURLConnection conn = (HttpURLConnection) new URL(API_BASE + endpoint).openConnection();
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(300000);
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setChunkedStreamingMode(65536);
        conn.setRequestProperty("Content-Type", "multipart/form-data; boundary=" + boundary);
        try (OutputStream os = conn.getOutputStream()) {
            for (Map.Entry<String, String> e : fields.entrySet()) {
                os.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + e.getKey()
                    + "\"\r\n\r\n" + e.getValue() + "\r\n").getBytes(StandardCharsets.UTF_8));
            }
            String safeFile = name.replace("\"", "_");
            os.write(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"file\"; filename=\""
                + safeFile + "\"\r\nContent-Type: application/octet-stream\r\n\r\n").getBytes(StandardCharsets.UTF_8));
            try (InputStream is = new FileInputStream(file)) {
                byte[] buf = new byte[65536]; int n;
                while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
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
        long start = System.currentTimeMillis();
        int transientFails = 0;
        while (System.currentTimeMillis() - start < 100L * 60 * 1000) {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(API_BASE + "/job/" + jid).openConnection();
                conn.setConnectTimeout(20000);
                conn.setReadTimeout(30000);
                int code = conn.getResponseCode();
                String body = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
                if (code == 404) throw new Exception("服务器刚重启/更新，这次处理被中断了。重新点开始再来一次就好。");
                if (code < 200 || code >= 300) throw new java.io.IOException("HTTP " + code);
                JSONObject j = new JSONObject(body);
                transientFails = 0;
                String status = j.optString("status");
                if (cb != null) cb.onProgress(j.optInt("progress"), j.optString("message", "处理中"));
                if ("done".equals(status)) return j;
                if ("error".equals(status)) throw new Exception(j.optString("message", "处理失败，换首歌再试"));
            } catch (java.io.IOException e) {
                // 网络抖动/服务器短暂不可达：重试几次再报人话原因
                if (++transientFails > 10)
                    throw new Exception("网络连不上服务器（" + e.getMessage() + "），检查网络后重新开始。任务可能还在云端跑，稍等再试。");
                if (cb != null) cb.onProgress(-1, "网络抖动，正在重连服务器（" + transientFails + "/10）…");
            }
            Thread.sleep(3000);
        }
        throw new Exception("等太久了（超过 100 分钟），服务器可能还在处理。稍后再重新开始，或换首短一点的歌。");
    }

    File downloadJobFile(String jid, String name) throws Exception {
        String url = API_BASE + "/download/" + jid + "/" + URLEncoder.encode(name, "UTF-8").replace("+", "%20");
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(30000);
        conn.setReadTimeout(300000);
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) throw new Exception("下载失败（" + code + "），结果可能已过期，重新分轨");
        File dir = new File(getCacheDir(), "results");
        if (!dir.exists()) dir.mkdirs();
        File f = new File(dir, System.nanoTime() + "_" + safeName(name));
        try (InputStream is = conn.getInputStream(); OutputStream os = new FileOutputStream(f)) {
            byte[] buf = new byte[65536]; int n;
            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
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

    // 检查更新：查 yousj.cc 版本接口，有新版下载 APK 覆盖安装（固定签名）
    void checkUpdate() {
        updateBtn.setEnabled(false);
        updateBtn.setText("检查中…");
        exec.execute(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(API_BASE + "/app-version").openConnection();
                conn.setConnectTimeout(15000); conn.setReadTimeout(15000);
                int code = conn.getResponseCode();
                String body = readStream(code >= 200 && code < 300 ? conn.getInputStream() : conn.getErrorStream());
                if (code < 200 || code >= 300) throw new Exception("检查失败，稍后再试");
                JSONObject v = new JSONObject(body);
                int latest = v.optInt("version_code", 0);
                String verName = v.optString("version", "");
                String url = v.optString("url", "");
                String notes = v.optString("notes", "");
                int mine = getPackageManager().getPackageInfo(getPackageName(), 0).versionCode;
                runOnUiThread(() -> {
                    updateBtn.setEnabled(true); updateBtn.setText("检查更新");
                    if (latest > mine && !url.isEmpty()) {
                        new android.app.AlertDialog.Builder(this)
                            .setTitle("有新版 v" + verName)
                            .setMessage(notes.isEmpty() ? "点更新下载新版，覆盖安装不用卸载。" : notes)
                            .setPositiveButton("立即更新", (d, w) -> downloadUpdate(url))
                            .setNegativeButton("以后再说", null)
                            .show();
                    } else {
                        toast("已是最新版" + (verName.isEmpty() ? "" : " v" + verName));
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> {
                    updateBtn.setEnabled(true); updateBtn.setText("检查更新");
                    toast(e.getMessage() == null ? "检查失败，稍后再试" : e.getMessage());
                });
            }
        });
    }

    void downloadUpdate(String url) {
        toast("正在下载新版…");
        exec.execute(() -> {
            try {
                HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
                conn.setConnectTimeout(20000); conn.setReadTimeout(300000);
                conn.setInstanceFollowRedirects(true);
                int code = conn.getResponseCode();
                if (code < 200 || code >= 300) throw new Exception("下载失败（" + code + "）");
                File apk = new File(getCacheDir(), "YousjNCM-update.apk");
                try (InputStream is = conn.getInputStream(); OutputStream os = new FileOutputStream(apk)) {
                    byte[] buf = new byte[65536]; int n;
                    while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                }
                runOnUiThread(() -> {
                    try {
                        Uri uri = Uri.parse("content://cc.yousj.ncmconverter.apkprovider/" + apk.getName());
                        Intent it = new Intent(Intent.ACTION_VIEW);
                        it.setDataAndType(uri, "application/vnd.android.package-archive");
                        it.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(it);
                    } catch (Exception e) {
                        toast("下载好了，但打开安装失败：" + e.getMessage());
                    }
                });
            } catch (Exception e) {
                runOnUiThread(() -> toast(e.getMessage() == null ? "下载失败，稍后再试" : e.getMessage()));
            }
        });
    }

    void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }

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

        static class Meta { String title, artist, album, format; byte[] cover; }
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
            if (data.length < 14 || !"CTENFDAM".equals(new String(data, 0, 8, StandardCharsets.US_ASCII)))
                throw new Exception("不是有效的 NCM 文件");
            Head h = new Head();
            h.meta = new Meta();
            int off = 10;
            int klen = u32(data, off); off += 4;
            byte[] kdata = new byte[klen];
            for (int i = 0; i < klen; i++) kdata[i] = (byte) (data[off + i] ^ 0x64);
            off += klen;
            byte[] plainKey = aesEcbDecrypt(CORE_KEY, kdata);
            h.rc4Key = new byte[plainKey.length - 17];
            System.arraycopy(plainKey, 17, h.rc4Key, 0, h.rc4Key.length);
            int mlen = u32(data, off); off += 4;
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
            off += 4; // crc
            off += 5; // gap
            int clen = u32(data, off); off += 4;
            if (clen > 0 && off + clen <= data.length) {
                h.meta.cover = new byte[clen];
                System.arraycopy(data, off, h.meta.cover, 0, clen);
            }
            off += clen;
            h.audioOff = off;
            return h;
        }

        static Meta parseMeta(byte[] headBytes) {
            try { return parseHead(headBytes).meta; } catch (Exception e) { return null; }
        }

        static Result decrypt(byte[] data) throws Exception {
            Head h = parseHead(data);
            byte[] audio = new byte[data.length - h.audioOff];
            System.arraycopy(data, h.audioOff, audio, 0, audio.length);
            int[] box = new int[256];
            for (int i = 0; i < 256; i++) box[i] = i;
            int j = 0;
            for (int i = 0; i < 256; i++) {
                j = (j + box[i] + (h.rc4Key[i % h.rc4Key.length] & 0xFF)) & 0xFF;
                int t = box[i]; box[i] = box[j]; box[j] = t;
            }
            for (int i = 0; i < audio.length; i++) {
                int jj = (i + 1) & 0xFF;
                audio[i] ^= (byte) box[(box[jj] + box[(box[jj] + jj) & 0xFF]) & 0xFF];
            }
            Result r = new Result();
            r.audio = audio; r.meta = h.meta;
            String fmt = h.meta.format == null ? "" : h.meta.format.toLowerCase(Locale.ROOT);
            if (fmt.isEmpty()) fmt = sniff(audio);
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
