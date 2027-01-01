package cc.yousj.ncm;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.MediaMetadata;
import android.media.MediaPlayer;
import android.media.AudioManager;
import android.media.audiofx.Equalizer;
import android.media.audiofx.LoudnessEnhancer;
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.view.Surface;

import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class PlaybackService extends Service {
    public static class Track {
        public Uri uri; public String title; public String artist;
        // 在线曲（YouTube Music 经大阪后端）：uri 是合成的 ytmusic://<videoId>，
        // 真正的流地址每次播放时按 videoId 现拼，不存可能过期的直链
        public String videoId; public String coverUrl; public String album;
        public String sourceVideoId; // 在线歌保存到本地后的来源 videoId（本身是本地文件，不走在线流）
        public boolean extractedFromVideo = false; // 视频提取的音频（缓存文件，可保存到本地）
        public boolean isVideo = false; // MP4 等视频文件本身：可看视频/只听背景音双模式（v1.8.4）
        public boolean isVideoFile() {
            if (isOnline() || isAv3a || extractedFromVideo) return false;
            if (isVideo) return true;
            String t = title == null ? "" : title;
            String u = uri == null ? "" : Uri.decode(uri.toString());
            return VideoAudio.isVideoName(t) || VideoAudio.isVideoName(u);
        }
        public String playError = null; // 这首最近一次播不了的原因，行上标出来，播成功清掉
        public boolean invalid = false; // 文件被删/权限没了，行上标记不崩溃
        public String badReason = null; // 列表扫描检测出的损坏原因，非空=已损坏
        public boolean isAv3a = false; // 自动识别出的三维声 av3a：本地解码播，列表标徽章
        public Track(Uri u, String t) { uri = u; title = t; }
        public Track(Uri u, String t, String a) { uri = u; title = t; artist = a; }
        public boolean isOnline() { return videoId != null && !videoId.isEmpty(); }
        public static Track online(String videoId, String title, String artist,
                                   String album, String coverUrl) {
            Track t = new Track(Uri.parse("ytmusic://" + videoId), title, artist);
            t.videoId = videoId; t.album = album; t.coverUrl = coverUrl;
            return t;
        }
        // 在线流地址：播放时现拼（后端契约 API_BASE + /ytmusic/stream/<videoId>）
        public String streamUrl() { return streamUrl(0); }
        public String streamUrl(int retry) {
            String u = MainActivity.API_BASE + "/ytmusic/stream/" + Uri.encode(videoId);
            return retry > 0 ? u + "?retry=" + retry : u;
        }
        public boolean isNcm() {
            if (isOnline()) return false;
            String t = title == null ? "" : title.toLowerCase(Locale.ROOT);
            String u = uri == null ? "" : Uri.decode(uri.toString()).toLowerCase(Locale.ROOT);
            return t.endsWith(".ncm") || u.endsWith(".ncm") || u.contains(".ncm?");
        }
        // QQ/酷狗/酷我加密格式：本地解密到缓存后播（v1.6.0）
        public boolean isEncrypted() {
            if (isOnline()) return false;
            String t = title == null ? "" : title;
            String u = uri == null ? "" : Uri.decode(uri.toString());
            return EncryptedAudio.isEncrypted(t) || EncryptedAudio.isEncrypted(u);
        }
    }
    public interface Listener { void onChanged(); }

    public final List<Track> playlist = new ArrayList<>();
    public int index = -1;
    public int loopMode = 1; // 0关 1列表循环 2单曲循环
    public boolean playing = false;
    public boolean prepared = false; // 当前曲是否已成功 prepared
    public volatile boolean loading = false; // 已点播放、还没出声（解密/联网 prepare 中）
    public volatile boolean buffering = false; // 已出声后中途缓冲
    public volatile int bufferPercent = -1; // 在线流缓冲百分比，-1=拿不到
    public String error = null;
    public int errorSeq = 0; // 每报一次新错误自增，界面据此只 toast 一次
    Listener listener;
    int savedPosition = 0; // 持久化的上次进度（毫秒）
    boolean restored = false;

    MediaPlayer player;
    // MP4 双模式（v1.8.4）：同一个 MediaPlayer，看视频时挂界面 Surface 出画面，
    // 只听音乐时摘掉 Surface，音频/进度都不中断；息屏/切后台 Surface 被系统
    // 回收也只摘画面，音频走前台服务继续播。模式选择持久化。
    public boolean videoWatchMode = true;
    Surface videoSurface;
    public int videoWidth = 0, videoHeight = 0;
    public void setVideoSurface(Surface s) {
        videoSurface = s;
        applyVideoSurface();
    }
    public void setVideoWatchMode(boolean watch) {
        videoWatchMode = watch;
        getSharedPreferences("player", MODE_PRIVATE).edit()
            .putBoolean("video_watch", watch).apply();
        applyVideoSurface();
        if (listener != null) listener.onChanged();
    }
    void applyVideoSurface() {
        if (player == null) return;
        Track t = current();
        try {
            player.setSurface(videoWatchMode && t != null && t.isVideoFile()
                ? videoSurface : null);
        } catch (Exception ignored) {}
    }
    MediaSession session;
    // 小米耳机专用音效（v1.7.1，v1.7.4 修音量变低）：开关持久化。
    // v1.7.1 真机反馈开了音量更低、无提升，根因：Virtualizer 拉满 1000
    // 把中心人声抵消、声场糊；厅堂混响 aux 送湿声压干声；EQ 全频段正增益
    // 触发 HAL 防削波整体衰减；而响度只给了 +2dB 补不回来。
    // v1.7.4 改法（用户补充：要音质清晰不糊、音量不降）：混响、Virtualizer
    // 虚拟环绕、BassBoost 全部砍掉——这三样都是糊音质/吃音量的元凶；
    // 只留干净 EQ（砍 250Hz 浑浊区、提人声与高频清晰度）+ 增益级
    // DynamicsProcessing inputGain +4dB + Limiter 防削波（API 28+），
    // 老系统回退 LoudnessEnhancer +7dB；音效优先级 0->100 压过系统音效抢控制。
    // 音效挂在当前 MediaPlayer 的 audioSession 上，切歌新建 player 时自动重挂；
    // 关开关立即释放全部音效，恢复原声。不改音频文件本身。
    public boolean xiaomiFx = false;
    public String xiaomiFxStatus = "";
    Equalizer fxEq;
    LoudnessEnhancer fxLoud;
    int fxSessionId = -1; int fxGen = 0;
    // v1.8.0 专属耳机适配：每型号一条曲线。频点 62/125/250/500/1k/2k/4k/8k/12k/16k，
    // 数值 dB，末位为 LoudnessEnhancer 增益 mB。依据：旗舰哈曼调音只微调；
    // 半入耳漏音低频弱补低频；入门入耳低频轰、250Hz 浑浊重砍；
    // REDMI Buds 8 Pro 按机构频响 60Hz -4 贴目标曲线（EQ 粗粒度取 -3 防薄）。
    // 全部增益克制（<=+1.8dB）+ EQ 峰值 <=+2dB，保留 v1.7.5 防滋啦。
    public static final String[] EARPHONE_MODELS = {
        "REDMI Buds 8 Pro","REDMI Buds 8","REDMI Buds 8 青春版","REDMI Buds 8 活力版",
        "Xiaomi Buds 6","Xiaomi Buds 5 Pro","Xiaomi Buds 5","Xiaomi Buds 4 Pro",
        "Xiaomi Buds 4","Xiaomi Buds 3 Pro","Xiaomi Buds 3",
        "REDMI Buds 6 Pro","REDMI Buds 6","REDMI Buds 6 青春版","REDMI Buds 6 活力版",
        "REDMI Buds 5 Pro","REDMI Buds 5","REDMI Buds 4 Pro","REDMI Buds 4",
        "REDMI Buds 4 青春版","REDMI Buds 4 活力版","REDMI Buds 3","通用清晰"};
    static final int[][] EARPHONE_CURVES = {
        {-3,-1,-1,0,1,1,1,1,0,0,180}, // 8 Pro 机构60Hz-4
        {-2,-1,-1,0,1,1,1,1,0,0,160}, // 8 低频偏多
        {-1,-1,-2,-1,1,1,1,1,0,0,150}, // 8青春 入门轰
        {2,1,-1,0,1,1,1,1,0,0,180},   // 8活力 半入耳补低
        {0,0,-1,0,0,1,1,1,0,0,120},   // Buds6 三磁均衡微调
        {0,0,-1,0,0,1,1,0,0,0,120},   // Buds5Pro 哈曼微调
        {2,1,-1,0,0,1,1,1,0,0,170},   // Buds5 半入耳补低
        {-1,0,-1,0,0,1,1,1,0,0,140},  // Buds4Pro
        {2,1,-1,0,1,1,1,0,0,0,170},   // Buds4 半入耳
        {-1,0,-1,0,1,1,1,1,0,0,140},  // Buds3Pro
        {1,1,-1,0,1,1,1,1,0,0,160},   // Buds3
        {-2,-1,-1,0,1,1,1,1,0,0,160}, // R6Pro 同轴低频多
        {-1,-1,-1,0,1,1,1,1,0,0,150}, // R6
        {-1,-1,-2,-1,1,1,1,1,0,0,150},// R6青春
        {2,1,-1,0,1,1,1,0,0,0,180},   // R6活力 半入耳
        {-2,-1,-1,0,1,1,1,1,0,0,150}, // R5Pro
        {-1,-1,-2,0,1,1,1,1,0,0,150}, // R5
        {-2,-1,-1,0,1,1,1,0,0,0,150}, // R4Pro 低频轰
        {1,0,-1,0,1,1,1,1,0,0,160},   // R4 半入耳
        {-1,-1,-2,-1,1,1,1,0,0,150},  // R4青春
        {2,1,-1,0,1,1,0,0,0,0,180},   // R4活力 半入耳高频弱
        {0,0,-2,-1,1,1,1,1,0,0,160},  // R3 老款浑浊
        {0,0,-1,0,1,1,1,1,0,0,150}};  // 通用
    public int earphoneModel = 0;
    public String earphoneModelName() { return EARPHONE_MODELS[earphoneModel]; }
    public String setEarphoneModel(int idx) {
        if (idx < 0 || idx >= EARPHONE_MODELS.length) idx = 0;
        earphoneModel = idx;
        getSharedPreferences("player", MODE_PRIVATE).edit()
            .putInt("earphone_model", idx).apply();
        if (xiaomiFx) { releaseXiaomiFx(); applyXiaomiFx(); }
        if (listener != null) listener.onChanged();
        return "已切换专属适配：" + EARPHONE_MODELS[idx]
            + (xiaomiFx ? "，曲线已生效" : "，打开耳机音效后生效");
    }
    boolean fxSpatialWeEnabled = false;

    public boolean isXiaomiFx() { return xiaomiFx; }

    public String setXiaomiFx(boolean on) {
        xiaomiFx = on;
        getSharedPreferences("player", MODE_PRIVATE).edit()
            .putBoolean("xiaomi_fx", on).apply();
        if (!on) {
            releaseXiaomiFx();
            setSpatializer(false);
            xiaomiFxStatus = "小米耳机音效已关，恢复原声";
        } else {
            applyXiaomiFx();
        }
        if (listener != null) listener.onChanged();
        return xiaomiFxStatus;
    }

    // 不做虚拟环绕/混响：糊音质。空间感交给用户耳机侧自己的空间音频。
    void setSpatializer(boolean on) { }

    void releaseXiaomiFx() {
        fxGen++; // 作废一切待执行的延迟挂载/淡入步进，防旧挂载叠加
        try { if (fxEq != null) fxEq.release(); } catch (Exception ignored) {}
        try { if (fxLoud != null) fxLoud.release(); } catch (Exception ignored) {}
        fxEq = null; fxLoud = null; fxSessionId = -1;
    }

    // v1.7.5：起播后延迟 500ms 再挂载并淡入。旧版在 prepare 前就挂
    // DynamicsProcessing，起播瞬间参数突变爆音；单曲循环 seek 重播时
    // 旧限幅器状态不清，第二遍起全程滋啦。现已砍 DynamicsProcessing，
    // 只剩 EQ + LoudnessEnhancer，且每次挂载先释放旧的、单例防叠加。
    void applyXiaomiFxDelayed() {
        if (!xiaomiFx) return;
        final int gen = ++fxGen;
        syncHandler.postDelayed(() -> {
            if (gen != fxGen || !xiaomiFx || player == null || !prepared) return;
            applyXiaomiFx(gen);
        }, 500);
    }

    // 目标 EQ 曲线（Hz -> dB）：清晰优先。250Hz 是浑浊区砍 1dB，
    // 低频只微提不轰头，人声区（1-4kHz）和高频提亮；增益整体收敛，
    // 全频段大正增益会让 HAL 为防削波把整链衰减，听感反而更小声；
    // 响度提升交给后面的增益级 + 限幅器。
    static final int[][] FX_CURVE = {
        {62,0},{125,0},{250,-1},{500,0},{1000,1},
        {2000,1},{4000,1},{8000,1},{12000,0},{16000,0}};
    int fxGainDb(int freqHz) {
        if (freqHz <= FX_CURVE[0][0]) return EARPHONE_CURVES[earphoneModel][0];
        for (int i = 1; i < FX_CURVE.length; i++) {
            if (freqHz <= FX_CURVE[i][0]) {
                double t = (Math.log(freqHz) - Math.log(FX_CURVE[i-1][0]))
                    / (Math.log(FX_CURVE[i][0]) - Math.log(FX_CURVE[i-1][0]));
                int[] c = EARPHONE_CURVES[earphoneModel];
                return (int) Math.round(c[i-1] + t * (c[i] - c[i-1]));
            }
        }
        return EARPHONE_CURVES[earphoneModel][9];
    }

    void applyXiaomiFx() { applyXiaomiFxDelayed(); }

    void applyXiaomiFx(final int gen) {
        if (!xiaomiFx) return;
        setSpatializer(true);
        if (player == null) {
            xiaomiFxStatus = "专属适配已开：" + earphoneModelName() + "，播放时自动生效";
            return;
        }
        int sessionId;
        try { sessionId = player.getAudioSessionId(); }
        catch (Exception e) { xiaomiFxStatus = "小米耳机音效已开，下一首生效"; return; }
        if (sessionId == fxSessionId && fxEq != null) return; // 同会话已挂，防叠加
        try { if (fxEq != null) fxEq.release(); } catch (Exception ignored) {}
        try { if (fxLoud != null) fxLoud.release(); } catch (Exception ignored) {}
        fxEq = null; fxLoud = null; fxSessionId = sessionId;
        int ok = 0;
        // 优先级 100：压过系统/其他 App 在同一会话上的音效控制，
        // 避免参数被系统音效覆盖或两条链互相打架导致衰减。
        try {
            fxEq = new Equalizer(100, sessionId);
            short[] range = fxEq.getBandLevelRange();
            final short[] target = new short[fxEq.getNumberOfBands()];
            for (short b = 0; b < fxEq.getNumberOfBands(); b++) {
                int freqHz = fxEq.getCenterFreq(b) / 1000;
                int mb = fxGainDb(freqHz) * 100;
                mb = Math.max(range[0], Math.min(range[1], mb));
                target[b] = (short) mb;
                fxEq.setBandLevel(b, (short) 0); // 淡入起点：参数不突变
            }
            fxEq.setEnabled(true); ok++;
            final Equalizer eqRef = fxEq;
            for (int step = 1; step <= 5; step++) {
                final int st = step;
                syncHandler.postDelayed(() -> {
                    if (gen != fxGen || fxEq != eqRef) return;
                    try {
                        for (short b = 0; b < target.length; b++)
                            eqRef.setBandLevel(b, (short) (target[b] * st / 5));
                    } catch (Exception ignored) {}
                }, st * 120L);
            }
        } catch (Exception ignored) {}
        // 增益级 v1.7.5：砍 DynamicsProcessing（inputGain+4dB+硬限幅
        // 是滋啦主因，实测 Billie Jean 源峰值已 +1.2dBFS，再叠 +6dB
        // 限幅器 1.23% 采样在硬压）。只用 LoudnessEnhancer +1.5dB
        // 并淡入，EQ 最高 +1dB，总增益约 +2.5dB，RMS 仍升约 +2dB
        // 音量不降，峰值不进硬削波区。
        try {
            fxLoud = new LoudnessEnhancer(sessionId);
            fxLoud.setTargetGain(0);
            fxLoud.setEnabled(true); ok++;
            final LoudnessEnhancer loudRef = fxLoud;
            for (int step = 1; step <= 5; step++) {
                final int st = step;
                syncHandler.postDelayed(() -> {
                    if (gen != fxGen || fxLoud != loudRef) return;
                    try { loudRef.setTargetGain(EARPHONE_CURVES[earphoneModel][10] * st / 5); }
                    catch (Exception ignored) {}
                }, st * 120L);
            }
        } catch (Exception ignored) {}
        xiaomiFxStatus = ok > 0
            ? "专属适配已开：" + earphoneModelName() + "（防破音）"
            : "小米耳机音效已开，但这台设备音效挂载失败";
    }

    // 小米背屏「沉浸式歌词」：背屏 com.xiaomi.subscreencenter 的音乐控件读
    // MediaSession 元数据 android.media.metadata.LYRIC（整首 LRC 全文，含
    // [offset:]），按 music_position 逐句同步。官方模板另有包名白名单
    // （QQ音乐/网易云/酷狗/小米音乐），白名单外靠 REAREye 等模块放行或
    // 用我们自己的背屏歌词页（RearLyricActivity）显示。机制出处：
    // github.com/killerprojecte/REAREye 的 ImmersiveLyricApps/LyriconHook。
    static final String META_LYRIC = "android.media.metadata.LYRIC";
    static PlaybackService instance;
    String rearLrc = null;
    String rearLrcUri = null;
    final List<Long> rearTimes = new ArrayList<>();
    final List<String> rearTexts = new ArrayList<>();
    String rearTitle = "", rearArtist = "";
    long rearOffsetMs = 0;

    /** PlayerActivity 歌词解析完（或切歌清空）时把整首歌词送进来。 */
    public void setRearLyrics(String uri, String lrc,
                              List<Long> times, List<String> texts, long offsetMs) {
        rearLrcUri = uri;
        rearLrc = (lrc == null || lrc.trim().isEmpty()) ? null : lrc;
        rearTimes.clear(); rearTexts.clear();
        if (times != null && texts != null) {
            rearTimes.addAll(times); rearTexts.addAll(texts);
        }
        rearOffsetMs = offsetMs;
        syncMediaState();
    }
    /** 当前句下标（背屏歌词页用），无歌词返回 -1。 */
    public int rearLineIndex() {
        if (rearTimes.isEmpty()) return -1;
        long pos = getPosition() + rearOffsetMs;
        int idx = -1;
        for (int i = 0; i < rearTimes.size(); i++) {
            long t = rearTimes.get(i);
            if (t >= 0 && t <= pos) idx = i;
            else if (t > pos) break;
        }
        return idx;
    }
    Bitmap artBitmap; Uri artUri;
    final Handler syncHandler = new Handler(Looper.getMainLooper());
    final Runnable syncTicker = new Runnable() {
        @Override public void run() {
            if (playing) {
                // 三维声流式：之前 seek 到没解出区域被延后，解够了补跳
                if (pendingSeekMs >= 0 && (streamDecodeDone
                        || Av3aDecoder.decodedMs(streamPartFile) > pendingSeekMs + 2000)) {
                    int target = pendingSeekMs; pendingSeekMs = -1;
                    try { if (player != null && prepared) player.seekTo(target); } catch (Exception ignored) {}
                }
                savedPosition = getPosition(); saveState(); syncMediaState(); syncHandler.postDelayed(this, 1000);
            }
        }
    };
    // 代次号：每次 playAt 自增。旧 player 的异步回调（尤其 release 后迟到的
    // onError）带着旧代次，一律丢弃，避免「明明在播却报播不了」。
    int generation = 0;
    int onlineRetry = 0; // 在线曲自动重试次数，成功/切歌清零
    boolean fallbackTried = false; // 本地播放失败后解码转WAV兜底只试一次
    static final String CH = "yousj-player";
    static final int NOTI_ID = 7001;
    public static final String ACT_TOGGLE = "cc.yousj.ncm.TOGGLE";
    public static final String ACT_NEXT = "cc.yousj.ncm.NEXT";
    public static final String ACT_PREV = "cc.yousj.ncm.PREV";

    public class LocalBinder extends Binder {
        PlaybackService get() { return PlaybackService.this; }
    }
    final IBinder binder = new LocalBinder();

    @Override public IBinder onBind(Intent i) { return binder; }

    @Override public void onCreate() {
        super.onCreate();
        instance = this;
        NotificationManager nm = getSystemService(NotificationManager.class);
        if (nm != null && Build.VERSION.SDK_INT >= 26) {
            NotificationChannel c = new NotificationChannel(CH, "Yousj 播放器", NotificationManager.IMPORTANCE_LOW);
            nm.createNotificationChannel(c);
        }
        session = new MediaSession(this, "YousjPlayer");
        session.setCallback(new MediaSession.Callback() {
            @Override public void onPlay() { resume(); }
            @Override public void onPause() { pause(); }
            @Override public void onSkipToNext() { next(true); }
            @Override public void onSkipToPrevious() { prev(); }
            @Override public void onSeekTo(long pos) { seekTo((int) pos); }
            @Override public void onStop() { pause(); }
        });
        session.setActive(true);
        xiaomiFx = getSharedPreferences("player", MODE_PRIVATE)
            .getBoolean("xiaomi_fx", false);
        earphoneModel = getSharedPreferences("player", MODE_PRIVATE)
            .getInt("earphone_model", 0);
        videoWatchMode = getSharedPreferences("player", MODE_PRIVATE)
            .getBoolean("video_watch", true);
        if (earphoneModel < 0 || earphoneModel >= EARPHONE_MODELS.length)
            earphoneModel = 0;
        restoreState();
    }

    // ---------- 播放列表持久化：关掉 App 再打开保持上次的样子 ----------
    public void saveState() {
        try {
            JSONArray arr = new JSONArray();
            for (Track t : playlist) {
                JSONObject o = new JSONObject();
                o.put("uri", t.uri.toString());
                o.put("title", t.title == null ? "" : t.title);
                if (t.artist != null) o.put("artist", t.artist);
                if (t.isOnline()) o.put("videoId", t.videoId);
                // 封面/专辑/来源不只在线曲要存：保存到本地的歌重开 App 也留住元数据
                if (t.coverUrl != null) o.put("coverUrl", t.coverUrl);
                if (t.album != null) o.put("album", t.album);
                if (t.sourceVideoId != null) o.put("sourceVideoId", t.sourceVideoId);
                if (t.badReason != null) o.put("badReason", t.badReason);
                if (t.isAv3a) o.put("isAv3a", true);
                if (t.isVideo) o.put("isVideo", true);
                if (t.extractedFromVideo) o.put("extractedFromVideo", true);
                arr.put(o);
            }
            int pos = prepared ? getPosition() : savedPosition;
            getSharedPreferences("player", MODE_PRIVATE).edit()
                .putString("playlist", arr.toString())
                .putInt("index", index)
                .putInt("loop", loopMode)
                .putInt("position", pos)
                .apply();
        } catch (Exception ignored) {}
    }

    void restoreState() {
        if (restored) return;
        restored = true;
        try {
            SharedPreferences sp = getSharedPreferences("player", MODE_PRIVATE);
            loopMode = sp.getInt("loop", 1);
            savedPosition = sp.getInt("position", 0);
            String json = sp.getString("playlist", null);
            if (json != null) {
                JSONArray arr = new JSONArray(json);
                for (int i = 0; i < arr.length(); i++) {
                    JSONObject o = arr.optJSONObject(i);
                    if (o == null) continue;
                    String u = o.optString("uri", "");
                    if (u.isEmpty()) continue;
                    Track tr = new Track(Uri.parse(u), o.optString("title", "未知文件"),
                        o.optString("artist", null));
                    tr.coverUrl = o.optString("coverUrl", null);
                    tr.album = o.optString("album", null);
                    tr.sourceVideoId = o.optString("sourceVideoId", null);
                    tr.badReason = o.optString("badReason", null);
                    tr.isAv3a = o.optBoolean("isAv3a", false);
                    tr.isVideo = o.optBoolean("isVideo", false);
                    tr.extractedFromVideo = o.optBoolean("extractedFromVideo", false);
                    String vid = o.optString("videoId", "");
                    if (!vid.isEmpty()) {
                        tr.videoId = vid;
                        tr.uri = Uri.parse("ytmusic://" + vid);
                    }
                    playlist.add(tr);
                }
            }
            index = sp.getInt("index", -1);
            if (index >= playlist.size()) index = playlist.size() - 1;
        } catch (Exception ignored) {}
        validateTracksAsync();
        if (index >= 0 && index < playlist.size() && playlist.get(index).isOnline()) {
            // 在线曲恢复：只恢复队列和位置显示，不自动联网 prepare（没网也不会一打开就报错），
            // 用户点播放时 resume() 按 savedPosition 现拼流地址续播
            prepared = false; playing = false; loading = false; buffering = false;
            syncMediaState();
            try { startForeground(NOTI_ID, buildNotification()); } catch (Exception ignored) {}
        } else if (index >= 0 && index < playlist.size()) {
            // 恢复上次那首：准备好停在上次进度，不自动出声
            playAt(index, false, savedPosition);
        } else {
            try { startForeground(NOTI_ID, buildNotification()); } catch (Exception ignored) {}
        }
    }

    // 列表扫描：文件没了标 invalid，文件坏了标 badReason「已损坏」，界面给删除/重新获取入口
    public void validateTracksAsync() {
        final List<Track> copy = new ArrayList<>(playlist);
        if (copy.isEmpty()) return;
        new Thread(() -> {
            boolean changed = false;
            for (Track t : copy) {
                if (t.isOnline()) {
                    if (t.invalid || t.badReason != null) { t.invalid = false; t.badReason = null; changed = true; }
                    continue; // 在线曲没有本地文件可验
                }
                if (t.isVideoFile()) {
                    // 视频文件可能几百 MB，不能走 AudioCheck 整读；只确认文件还在，
                    // 能不能播由 MediaPlayer 说了算（播不了走解码兜底/报错）
                    boolean gone = "file".equals(t.uri.getScheme())
                        && !new File(t.uri.getPath()).exists();
                    if (t.invalid != gone) { t.invalid = gone; changed = true; }
                    if (!gone && t.badReason != null) { t.badReason = null; changed = true; }
                    continue;
                }
                AudioCheck.Result chk = AudioCheck.checkUri(this, t.uri, t.title);
                // 自动识别三维声：标徽章，清掉旧版误报的损坏/找不到轨道
                if (chk.ok && "av3a".equals(chk.format)) {
                    if (!t.isAv3a) { t.isAv3a = true; changed = true; }
                    if (t.badReason != null) { t.badReason = null; changed = true; }
                    if (t.playError != null) { t.playError = null; changed = true; }
                    continue;
                }
                boolean missing = !chk.ok && chk.reason != null
                    && (chk.reason.contains("文件没了") || chk.reason.contains("打不开"));
                boolean newInvalid = missing;
                String newBad = (!chk.ok && !missing) ? chk.reason : null;
                if (t.invalid != newInvalid) { t.invalid = newInvalid; changed = true; }
                if ((t.badReason == null) != (newBad == null)
                        || (newBad != null && !newBad.equals(t.badReason))) {
                    t.badReason = newBad; changed = true;
                }
                if (newBad != null && t.playError == null) {
                    t.playError = AudioCheck.isAv3aMsg(newBad) ? newBad : "已损坏：" + newBad;
                    changed = true;
                }
                if (chk.ok && t.playError != null && t.playError.startsWith("已损坏")) {
                    t.playError = null; changed = true;
                }
            }
            if (changed) syncHandler.post(() -> { saveState(); if (listener != null) listener.onChanged(); });
        }).start();
    }


    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        if (intent != null && intent.getAction() != null) {
            switch (intent.getAction()) {
                case ACT_TOGGLE: toggle(); break;
                case ACT_NEXT: next(true); break;
                case ACT_PREV: prev(); break;
            }
        }
        return START_STICKY;
    }

    public void setListener(Listener l) { listener = l; }
    void notifyChanged() {
        saveState();
        // 先同步 MediaSession 状态再发通知，小米超级岛/媒体中心读的是 session
        syncMediaState();
        updateNotification();
        syncHandler.removeCallbacks(syncTicker);
        if (playing) syncHandler.postDelayed(syncTicker, 1000);
        if (listener != null) listener.onChanged();
    }

    Bitmap defaultArt;
    // 没封面的歌用我们自己的占位图显式占位，绝不让超级岛残留上一首封面
    Bitmap defaultArt() {
        if (defaultArt != null) return defaultArt;
        int size = 512;
        Bitmap b = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        c.drawColor(Color.parseColor("#1c1a12"));
        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        ring.setStyle(Paint.Style.STROKE); ring.setStrokeWidth(10f);
        ring.setColor(Color.parseColor("#f0b429"));
        c.drawCircle(size/2f, size/2f, size*0.34f, ring);
        Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        dot.setColor(Color.parseColor("#f0b429"));
        c.drawCircle(size/2f, size/2f, size*0.07f, dot);
        Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
        bar.setColor(Color.parseColor("#f5efe0"));
        float[] hs = {0.16f, 0.30f, 0.22f, 0.36f, 0.18f};
        for (int i = 0; i < hs.length; i++) {
            float x = size * (0.30f + i * 0.10f);
            float h = size * hs[i];
            c.drawRoundRect(x, size/2f - h/2f, x + size*0.045f, size/2f + h/2f,
                size*0.02f, size*0.02f, bar);
        }
        defaultArt = b;
        return b;
    }
    Bitmap currentArt(Track t) {
        return (artBitmap != null && t != null && t.uri.equals(artUri))
            ? artBitmap : defaultArt();
    }

    // 播放/暂停/进度/歌名/封面实时同步到系统媒体中心（小米超级岛读这里）
    void syncMediaState() {
        if (session == null) return;
        Track t = current();
        try {
            String title = t != null ? t.title : "Yousj 播放器";
            String artist = t != null && t.artist != null ? t.artist : "";
            String clean = title.replaceAll("(?i)\\.(mp3|flac|wav|m4a|mp4|mov|mkv|m4v|3gp|ogg|opus|webm|ncm)$", "");
            int sep = clean.indexOf(" - ");
            if (sep > 0) {
                if (artist.isEmpty()) artist = clean.substring(0, sep);
                title = clean.substring(sep + 3);
            } else title = clean;
            MediaMetadata.Builder mb = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST, artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM,
                    t != null && t.album != null ? t.album : "")
                .putLong(MediaMetadata.METADATA_KEY_DURATION, getDuration());
            // 永远显式给封面：有真封面给真封面，没有给占位图，清掉上一首残留
            mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, currentArt(t));
            mb.putBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON, currentArt(t));
            mb.putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title);
            mb.putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, artist);
            rearTitle = title; rearArtist = artist;
            // 背屏沉浸式歌词：整首 LRC 塞进小米读的 LYRIC 元数据。
            // 只给当前这首的歌词，切歌没查到新词前不串上一首。
            if (rearLrc != null && t != null && rearLrcUri != null
                    && rearLrcUri.equals(t.uri.toString())) {
                mb.putString(META_LYRIC, rearLrc);
                int li = rearLineIndex();
                if (li >= 0 && li < rearTexts.size())
                    mb.putString(MediaMetadata.METADATA_KEY_DISPLAY_DESCRIPTION,
                        rearTexts.get(li));
            }
            session.setMetadata(mb.build());
            // 准备中报 BUFFERING 不是 PAUSED，免得岛上播着却显示已暂停
            int state = (loading || buffering) ? PlaybackState.STATE_BUFFERING
                : playing ? PlaybackState.STATE_PLAYING
                : PlaybackState.STATE_PAUSED;
            session.setPlaybackState(new PlaybackState.Builder()
                .setState(state, getPosition(), playing ? 1f : 0f)
                .setActions(PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PAUSE
                    | PlaybackState.ACTION_PLAY_PAUSE | PlaybackState.ACTION_STOP
                    | PlaybackState.ACTION_SKIP_TO_NEXT | PlaybackState.ACTION_SKIP_TO_PREVIOUS
                    | PlaybackState.ACTION_SEEK_TO)
                .build());
        } catch (Exception ignored) {}
    }

    void loadArtAsync(final Track t, final int gen) {
        if (t == null) return;
        new Thread(() -> {
            Bitmap bmp = null;
            if (t.isOnline() || (t.coverUrl != null && !t.coverUrl.isEmpty())) {
                bmp = ImageCache.loadBitmapSync(PlaybackService.this, t.coverUrl, 800);
            } else if (t.isNcm()) {
                try {
                    MainActivity.Ncm.Meta m = MainActivity.Ncm.parseMeta(readHead(t.uri, 4 * 1024 * 1024));
                    if (m != null) {
                        if (m.cover != null) bmp = BitmapFactory.decodeByteArray(m.cover, 0, m.cover.length);
                        if (m.title != null && !m.title.isEmpty()) t.title = m.title;
                        if (m.artist != null && !m.artist.isEmpty()) t.artist = m.artist;
                    }
                } catch (Exception ignored) {}
            } else if (t.isVideoFile()) {
                byte[] frame = VideoAudio.coverFrame(PlaybackService.this, t.uri);
                if (frame != null)
                    bmp = BitmapFactory.decodeByteArray(frame, 0, frame.length);
            } else {
                MediaMetadataRetriever r = new MediaMetadataRetriever();
                try {
                    r.setDataSource(this, t.uri);
                    byte[] pic = r.getEmbeddedPicture();
                    if (pic != null) bmp = BitmapFactory.decodeByteArray(pic, 0, pic.length);
                    if (bmp == null && "file".equals(t.uri.getScheme())) {
                        AudioTags.Meta am = AudioTags.readMeta(new java.io.File(t.uri.getPath()));
                        if (am.cover != null)
                            bmp = BitmapFactory.decodeByteArray(am.cover, 0, am.cover.length);
                    }
                } catch (Exception ignored) {
                } finally { try { r.release(); } catch (Exception ignored) {} }
            }
            final Bitmap fb = bmp;
            syncHandler.post(() -> {
                if (gen != generation) return;
                artBitmap = fb; artUri = t.uri;
                syncMediaState(); updateNotification();
            });
        }).start();
    }

    public void setPlaylist(List<Track> tracks, int start) {
        playlist.clear(); playlist.addAll(tracks);
        if (!playlist.isEmpty()) playAt(Math.max(0, Math.min(start, playlist.size() - 1)));
        else { index = -1; notifyChanged(); }
    }

    public void addTracks(List<Track> tracks, boolean playFirstAdded) {
        int firstNew = -1;
        for (Track t : tracks) {
            int exist = -1;
            for (int i = 0; i < playlist.size(); i++)
                if (playlist.get(i).uri.toString().equals(t.uri.toString())) { exist = i; break; }
            if (exist >= 0) {
                if (firstNew < 0) firstNew = exist;
            } else {
                if (firstNew < 0) firstNew = playlist.size();
                playlist.add(t);
            }
        }
        validateTracksAsync();
        if (playFirstAdded && firstNew >= 0) playAt(firstNew);
        else notifyChanged();
    }

    // 在线/本地统一队列：加入（去重）、下一首播放、立即播放
    // 返回该曲在队列中的下标
    public int enqueue(Track t, boolean playNow, boolean playNext) {
        int exist = -1;
        for (int i = 0; i < playlist.size(); i++) {
            Track e = playlist.get(i);
            boolean same = t.isOnline() && e.isOnline()
                ? t.videoId.equals(e.videoId)
                : e.uri.toString().equals(t.uri.toString());
            if (same) { exist = i; break; }
        }
        int at;
        if (exist >= 0) {
            // 已在队列：补齐可能缺的封面/专辑信息，不重复加
            Track e = playlist.get(exist);
            if (e.coverUrl == null) e.coverUrl = t.coverUrl;
            if (e.album == null) e.album = t.album;
            if ((e.artist == null || e.artist.isEmpty()) && t.artist != null) e.artist = t.artist;
            at = exist;
            if (playNext && !playNow && index >= 0 && at != index) {
                playlist.remove(at);
                if (at < index) index--;
                at = Math.min(index + 1, playlist.size());
                playlist.add(at, e);
            }
        } else if (playNext && index >= 0 && !playlist.isEmpty()) {
            at = Math.min(index + 1, playlist.size());
            playlist.add(at, t);
        } else {
            at = playlist.size();
            playlist.add(t);
        }
        if (playNow) playAt(at);
        else notifyChanged();
        return at;
    }

    // 批量加入队列（专辑/歌单/歌手热门「播放全部」）：全部入队，从第一首开始播
    public void enqueueAllPlayFirst(java.util.List<Track> tracks) {
        if (tracks == null || tracks.isEmpty()) return;
        int first = -1;
        for (Track t : tracks) {
            int exist = -1;
            for (int i = 0; i < playlist.size(); i++) {
                Track e = playlist.get(i);
                boolean same = t.isOnline() && e.isOnline()
                    ? t.videoId.equals(e.videoId)
                    : e.uri.toString().equals(t.uri.toString());
                if (same) { exist = i; break; }
            }
            if (exist >= 0) { if (first < 0) first = exist; }
            else {
                if (first < 0) first = playlist.size();
                playlist.add(t);
            }
        }
        if (first >= 0) playAt(first);
    }

    // 从播放列表去掉一首（只移出列表，不删手机里的文件）
    public void removeAt(int i) {
        if (i < 0 || i >= playlist.size()) return;
        boolean wasCurrent = i == index;
        boolean wasPlaying = playing;
        playlist.remove(i);
        if (playlist.isEmpty()) {
            generation++;
            releasePlayer();
            index = -1; prepared = false; error = null; savedPosition = 0;
            loading = false; buffering = false; bufferPercent = -1;
            artBitmap = null; artUri = null;
            saveState();
            try { stopForeground(true); } catch (Exception ignored) {}
            syncMediaState();
            if (listener != null) listener.onChanged();
            return;
        }
        if (wasCurrent) {
            int n = Math.min(i, playlist.size() - 1); // 切下一首，删的是最后一首就切新的最后一首
            playAt(n, wasPlaying, 0);
        } else {
            if (i < index) index--;
            notifyChanged();
        }
    }

    public Track current() {
        return index >= 0 && index < playlist.size() ? playlist.get(index) : null;
    }

    byte[] readHead(Uri uri, int max) throws Exception {
        InputStream in = "file".equals(uri.getScheme())
            ? new FileInputStream(new File(uri.getPath()))
            : getContentResolver().openInputStream(uri);
        if (in == null) throw new Exception("打不开文件");
        try {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int n;
            while ((n = in.read(buf)) > 0) {
                out.write(buf, 0, n);
                if (max > 0 && out.size() >= max) break;
            }
            return out.toByteArray();
        } finally { in.close(); }
    }

    // 本地文件播放前自动识别：探文件头，三维声 av3a（裸 .m4a/.mp4 容器，
    // 扩展名看不出来）/ NCM 内芯一律走本地解码，不先让 MediaPlayer 撞
    // 「找不到音频轨道」；普通音频探完直接播。用户不用手动选、不用先转。
    void probeLocalAsync(final Track t, final int gen, final boolean autoplay, final int seekMs) {
        new Thread(() -> {
            boolean av3a = false, ncm = false;
            try {
                byte[] head = readHead(t.uri, 1024 * 1024);
                av3a = AudioCheck.isAv3a(head);
                ncm = head.length >= 8 && head[0] == 'C' && head[1] == 'T'
                    && head[2] == 'E' && head[3] == 'N' && head[4] == 'F'
                    && head[5] == 'D' && head[6] == 'A' && head[7] == 'M';
            } catch (Exception ignored) {}
            final boolean fAv3a = av3a, fNcm = ncm;
            syncHandler.post(() -> {
                if (gen != generation) return;
                if (fAv3a) { t.isAv3a = true; t.badReason = null; t.playError = null; }
                if (fAv3a || fNcm) {
                    armLoadTimeout(t);
                    resolveNcmAsync(t, gen, autoplay, seekMs);
                } else startPlayer(t, t.uri, gen, autoplay, seekMs);
            });
        }).start();
    }

    // NCM 直接播放：本地解密到缓存后播，不改原文件；歌名/歌手/封面读 NCM 元信息
    void resolveNcmAsync(final Track t, final int gen, final boolean autoplay, final int seekMs) {
        new Thread(() -> {
            try {
                File dir = new File(getCacheDir(), "ncm-play");
                if (!dir.exists()) dir.mkdirs();
                String key = Integer.toHexString(t.uri.toString().hashCode());
                File cached = null;
                File[] exist = dir.listFiles((d, name) -> name.startsWith(key + "."));
                MainActivity.Ncm.Meta meta = null;
                if (exist != null && exist.length > 0 && exist[0].length() > 0
                        && AudioCheck.checkFile(exist[0]).ok) {
                    cached = exist[0];
                    try { meta = MainActivity.Ncm.parseMeta(readHead(t.uri, 4 * 1024 * 1024)); }
                    catch (Exception ignored) {}
                } else {
                    // 本地解密到缓存：ncm（含三维声解码）/QQ/酷狗/酷我统一入口
                    File tmpDec = new File(dir, key + ".tmp");
                    MainActivity.Ncm.Meta[] metaOut = new MainActivity.Ncm.Meta[1];
                    String fmt;
                    try {
                        String nm = t.title == null ? "" : t.title;
                        if (!EncryptedAudio.isEncrypted(nm)
                                && !nm.toLowerCase(Locale.ROOT).endsWith(".ncm"))
                            nm = Uri.decode(t.uri.toString());
                        // 三维声流式：解出约 6 秒就先开播，后台继续解完
                        // 进缓存；不用整首解完（旧版等几分钟还被看门狗判超时）
                        final boolean[] streamStarted = {false};
                        fmt = EncryptedAudio.decryptAny(this, t.uri, nm, tmpDec, metaOut, null,
                            partWav -> {
                                streamStarted[0] = true;
                                streamPartFile = partWav;
                                streamDecodeDone = false;
                                t.isAv3a = true; t.invalid = false;
                                syncHandler.post(() -> {
                                    if (gen != generation) return;
                                    startPlayer(t, Uri.fromFile(partWav), gen, autoplay,
                                        Math.min(seekMs, 3000));
                                    saveState();
                                });
                            });
                        if (streamStarted[0]) streamDecodeDone = true;
                    } catch (Exception e) {
                        tmpDec.delete();
                        throw e;
                    }
                    meta = metaOut[0];
                    if (fmt == null || fmt.isEmpty()) fmt = "mp3";
                    cached = new File(dir, key + "." + fmt);
                    if (!tmpDec.renameTo(cached)) {
                        try (InputStream is = new FileInputStream(tmpDec);
                             OutputStream os = new FileOutputStream(cached)) {
                            byte[] buf = new byte[262144]; int n;
                            while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                        }
                        tmpDec.delete();
                    }
                }
                if (meta != null) {
                    if (meta.title != null && !meta.title.isEmpty()) t.title = meta.title;
                    if (meta.artist != null && !meta.artist.isEmpty()) t.artist = meta.artist;
                    if (meta.cover != null) {
                        Bitmap bmp = BitmapFactory.decodeByteArray(meta.cover, 0, meta.cover.length);
                        syncHandler.post(() -> {
                            if (gen == generation) { artBitmap = bmp; artUri = t.uri; }
                        });
                    }
                }
                t.invalid = false;
                if (streamPartFile != null && streamDecodeDone) {
                    // 已在边解边播，解码完成只更新状态，不重启播放器打断
                    syncHandler.post(() -> { if (gen == generation) saveState(); });
                    return;
                }
                final Uri playUri = Uri.fromFile(cached);
                syncHandler.post(() -> {
                    if (gen != generation) return;
                    startPlayer(t, playUri, gen, autoplay, seekMs);
                    saveState();
                });
            } catch (Throwable e) {
                syncHandler.post(() -> {
                    if (gen != generation) return;
                    prepared = false;
                    String em = e.getMessage();
                    reportError(t, t.isAv3a
                        ? "三维声本地解码失败" + (em == null ? "" : "：" + em) + "，点这首可重试"
                        : t.badReason != null && AudioCheck.isAv3aMsg(t.badReason)
                        ? t.badReason
                        : "这首解密/播放失败，文件可能没了或已损坏，点这首可重试");
                    t.invalid = true;
                });
            }
        }).start();
    }

    public void playAt(int i) { playAt(i, true, 0); }

    // 统一报错出口：清 loading、记到这首行上、errorSeq 自增让界面 toast 一次
    void reportError(Track t, String msg) {
        playing = false; loading = false; buffering = false;
        error = msg;
        if (t != null) t.playError = msg;
        errorSeq++;
        notifyChanged();
    }

    // 加载看门狗：prepareAsync 对挂死的流可能永远不回调，不设超时就是点了没反应
    final Runnable loadTimeout = () -> {
        Track t = current();
        if (!loading || prepared || t == null) return;
        generation++; // 作废迟到的 prepared/error 回调
        releasePlayer();
        if (t.isOnline() && onlineRetry < 2) {
            onlineRetry++;
            loading = true; notifyChanged();
            final int idx = index;
            syncHandler.postDelayed(() -> { if (idx == index) playAt(idx, true, savedPosition, true); }, 1200);
            return;
        }
        reportError(t, t.isOnline()
            ? "在线歌曲加载超时（服务器或网络太慢），点这首重试"
            : "这首加载超时，文件可能损坏或读不到，点这首重试");
    };
    void armLoadTimeout(Track t) {
        syncHandler.removeCallbacks(loadTimeout);
        // 在线 90 秒；本地加密解密/三维声解码整首约 1 分钟，给 240 秒；普通本地 20 秒
        long ms = t != null && t.isOnline() ? 90000
            : t != null && (t.isNcm() || t.isEncrypted() || t.isAv3a) ? 240000 : 20000;
        syncHandler.postDelayed(loadTimeout, ms);
    }
    void disarmLoadTimeout() { syncHandler.removeCallbacks(loadTimeout); }

    // 加载中再点播放键 = 取消加载（防重复点把 prepare 反复重启）
    public void cancelLoading() {
        if (!loading) return;
        generation++;
        disarmLoadTimeout();
        releasePlayer();
        loading = false; buffering = false; bufferPercent = -1; error = null;
        notifyChanged();
    }

    public void playAt(int i, boolean autoplay, int seekMs) {
        playAt(i, autoplay, seekMs, false);
    }

    void playAt(int i, boolean autoplay, int seekMs, boolean keepRetry) {
        if (i < 0 || i >= playlist.size()) return;
        if (!keepRetry) { onlineRetry = 0; fallbackTried = false; streamPartFile = null; streamDecodeDone = true; pendingSeekMs = -1; }
        index = i; error = null; prepared = false;
        videoWidth = 0; videoHeight = 0;
        loading = autoplay; buffering = false; bufferPercent = -1;
        savedPosition = seekMs;
        final int gen = ++generation; // 先升代次，旧 player 的迟到回调全部作废
        disarmLoadTimeout();
        releasePlayer();
        Track t = playlist.get(i);
        t.playError = null;
        // 已检测出损坏：点击瞬间明确报已损坏，不进 MediaPlayer 撞 -38
        if (t.isAv3a) { t.badReason = null; t.playError = null; }
        if (t.badReason != null && !t.isOnline()) {
            loading = false;
            reportError(t, "已损坏：" + t.badReason + "，点这行可删除/重新获取");
            return;
        }
        artBitmap = null; artUri = null; // 切歌瞬间清旧封面，同步时显式占位
        // 本地文件已删：点击瞬间就明确报错，不等 MediaPlayer 异步失败
        if (!t.isOnline() && "file".equals(t.uri.getScheme())
                && !new File(t.uri.getPath()).exists()) {
            t.invalid = true;
            reportError(t, "文件没了（已被删除或移动），从列表去掉或重新添加");
            return;
        }
        loadArtAsync(t, gen);
        if (autoplay) armLoadTimeout(t);
        // 点击瞬间先把「加载中」推给界面，再开始解密/联网
        syncMediaState();
        try { startForeground(NOTI_ID, buildNotification()); } catch (Exception ignored) {}
        notifyChanged();
        if (t.isOnline()) {
            // 播过的在线歌本地有缓存就直接播文件，秒出声不联网；
            // 没缓存才走大阪流，播上后后台把整首下进本地缓存。
            File oc = onlineCacheFile(t.videoId);
            if (oc != null && oc.isFile() && oc.length() > 10000) {
                oc.setLastModified(System.currentTimeMillis());
                startPlayer(t, Uri.fromFile(oc), gen, autoplay, seekMs);
            } else {
                startPlayer(t, Uri.parse(t.streamUrl(onlineRetry)), gen, autoplay, seekMs);
            }
        } else if (t.isNcm() || t.isEncrypted() || t.isAv3a) {
            resolveNcmAsync(t, gen, autoplay, seekMs);
        } else {
            probeLocalAsync(t, gen, autoplay, seekMs);
        }
    }

    // 本地播放兜底：探明音轨格式，自家 MediaCodec 解码转 WAV 再播；
    // 转码也失败就报具体格式和原因，不只甩错误码
    void tryFallbackDecode(final Track t, final Uri playUri, final int gen,
                           final boolean autoplay, final int seekMs,
                           final int what, final int extra) {
        new Thread(() -> {
            File tmpIn = null;
            String mime = null;
            try {
                File in;
                if ("file".equals(playUri.getScheme())) {
                    in = new File(playUri.getPath());
                } else {
                    tmpIn = new File(getCacheDir(), "fb_in_" + System.nanoTime() + ".bin");
                    try (InputStream is = getContentResolver().openInputStream(playUri);
                         OutputStream os = new FileOutputStream(tmpIn)) {
                        if (is == null) throw new Exception("文件读不到（权限或已被删除）");
                        byte[] buf = new byte[262144]; int n;
                        while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                    }
                    in = tmpIn;
                }
                // 兜底也自动识别三维声：av3a 系统解码器不认是正常的，
                // 直接本地 Rust 解码成 WAV 再播，不报损坏
                byte[] fbHead = new byte[1024 * 1024];
                int fbN = 0;
                try (InputStream his = new FileInputStream(in)) {
                    int n;
                    while (fbN < fbHead.length && (n = his.read(fbHead, fbN, fbHead.length - fbN)) > 0) fbN += n;
                }
                if (AudioCheck.isAv3a(java.util.Arrays.copyOf(fbHead, fbN))) {
                    t.isAv3a = true;
                    File avWav = new File(getCacheDir(), "av3a_fb_" + System.nanoTime() + ".wav");
                    Av3aDecoder.decode(this, in, avWav, null);
                    if (!avWav.exists() || avWav.length() < 1024)
                        throw new Exception("三维声解码没产出声音");
                    syncHandler.post(() -> {
                        if (gen != generation) { avWav.delete(); return; }
                        releasePlayer();
                        startPlayer(t, Uri.fromFile(avWav), gen, autoplay, seekMs);
                    });
                    return;
                }
                android.media.MediaExtractor ex = new android.media.MediaExtractor();
                try {
                    ex.setDataSource(in.getAbsolutePath());
                    for (int i = 0; i < ex.getTrackCount(); i++) {
                        String m = ex.getTrackFormat(i)
                            .getString(android.media.MediaFormat.KEY_MIME);
                        if (m != null && m.startsWith("audio/")) { mime = m; break; }
                    }
                } catch (Exception ignored) {
                } finally { ex.release(); }
                if (mime == null)
                    throw new Exception("文件里找不到音频轨道，可能已损坏或不是音频文件");
                File wav = new File(getCacheDir(), "fb_" + System.nanoTime() + ".wav");
                MainActivity.Transcoder.toWav(in, wav);
                if (!wav.exists() || wav.length() < 1024)
                    throw new Exception("解码没产出声音，文件可能已损坏");
                syncHandler.post(() -> {
                    if (gen != generation) { wav.delete(); return; }
                    releasePlayer();
                    startPlayer(t, Uri.fromFile(wav), gen, autoplay, seekMs);
                });
            } catch (Exception e) {
                final String fmt = mime == null ? "" : "（音轨格式 " + mime + "）";
                final String msg = e.getMessage() == null ? "解码失败" : e.getMessage();
                syncHandler.post(() -> {
                    if (gen != generation) return;
                    loading = false;
                    reportError(t, "这首播不了" + fmt + "：" + msg
                        + "。可到转换页转成 MP3/M4A 再播");
                });
            } finally {
                if (tmpIn != null) tmpIn.delete();
            }
        }).start();
    }

    void startPlayer(final Track t, Uri playUri, final int gen, final boolean autoplay, final int seekMs) {
        final MediaPlayer mp = new MediaPlayer();
        player = mp;
        // 音效不在 prepare 前挂（起播爆音），prepared 起播后延迟淡入挂载
        mp.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
        mp.setAudioAttributes(new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
        mp.setOnBufferingUpdateListener((p, percent) -> {
            if (gen != generation || p != player) return;
            if (percent != bufferPercent) {
                bufferPercent = percent;
                if (loading || buffering) notifyChanged();
            }
        });
        mp.setOnInfoListener((p, what, extra) -> {
            if (gen != generation || p != player) return false;
            if (what == MediaPlayer.MEDIA_INFO_BUFFERING_START) {
                if (prepared) { buffering = true; notifyChanged(); }
                return true;
            }
            if (what == MediaPlayer.MEDIA_INFO_BUFFERING_END) {
                if (buffering) { buffering = false; notifyChanged(); }
                return true;
            }
            return false;
        });
        mp.setOnPreparedListener(p -> {
            if (gen != generation || p != player) return;
            prepared = true;
            onlineRetry = 0;
            loading = false; buffering = false;
            disarmLoadTimeout();
            error = null; // 成功 prepared 就清掉任何残留错误
            t.playError = null;
            t.invalid = false;
            t.badReason = null;
            if (seekMs > 0) { try { p.seekTo(seekMs); } catch (Exception ignored) {} }
            if (autoplay) {
                try { p.start(); playing = true; } catch (Exception e) { playing = false; }
            } else playing = false;
            try {
                int vw = p.getVideoWidth(), vh = p.getVideoHeight();
                if (vw > 0 && vh > 0) { videoWidth = vw; videoHeight = vh; }
            } catch (Exception ignored) {}
            applyVideoSurface();
            applyXiaomiFxDelayed();
            prefetchNextOnline();
            cacheOnlineAsync(t);
            notifyChanged();
        });
        mp.setOnCompletionListener(p -> {
            if (gen != generation || p != player) return;
            playing = false; loading = false; buffering = false; savedPosition = 0;
            if (loopMode == 2) {
                releaseXiaomiFx(); // 循环重播先释放旧音效，防状态残留/叠加滋啦
                try { p.seekTo(0); p.start(); playing = true; } catch (Exception ignored) {}
                applyXiaomiFxDelayed();
                notifyChanged();
            } else if (index + 1 < playlist.size()) playAt(index + 1);
            else if (loopMode == 1 && !playlist.isEmpty()) playAt(0);
            else notifyChanged();
        });
        mp.setOnErrorListener((p, what, extra) -> {
            if (gen != generation || p != player) return true; // 旧 player 的迟到错误，丢弃
            disarmLoadTimeout();
            if (prepared) {
                // 已出声后出错（多半断网/流断）：还在出声就别打断，真停了必须明确报错
                boolean stillPlaying = false;
                try { stillPlaying = p.isPlaying(); } catch (Exception ignored) {}
                if (stillPlaying) return true;
                prepared = false;
                reportError(t, t.isOnline()
                    ? "在线播放中断了（网络或服务器问题），点这首重试"
                    : "播放中断了，点这首重试");
                return true;
            }
            if (t.isOnline() && onlineRetry < 2) {
                onlineRetry++;
                loading = true; error = null; notifyChanged();
                final int idx = index;
                syncHandler.postDelayed(() -> { if (idx == index) playAt(idx, true, seekMs, true); }, 1200);
                return true;
            }
            if (!t.isOnline() && !fallbackTried) {
                // 本地文件 MediaPlayer 播不了（FLAC/m4a标签/采样率等兼容问题）：
                // 先自家解码转 WAV 再播，救不回来才报具体原因
                fallbackTried = true;
                loading = true; error = null; notifyChanged();
                tryFallbackDecode(t, playUri, gen, autoplay, seekMs, what, extra);
                return true;
            }
            reportError(t, t.isOnline()
                ? "这首在线歌曲播不了（已自动重试2次，错误码 " + what + "/" + extra + "），点这首重试或换一首"
                : "这首播不了（文件损坏或格式不支持，错误码 " + what + "/" + extra + "），换一首或换个文件试试");
            return true;
        });
        mp.setOnVideoSizeChangedListener((p, w, h) -> {
            if (gen != generation || p != player) return;
            if (w > 0 && h > 0 && (w != videoWidth || h != videoHeight)) {
                videoWidth = w; videoHeight = h;
                if (listener != null) listener.onChanged();
            }
        });
        try {
            // 看视频模式：prepare 前就挂上界面 Surface，画面和背景音一起出；
            // 只听模式不挂，纯音频播（切模式只摘/挂 Surface，不重启播放器）
            if (t.isVideoFile() && videoWatchMode && videoSurface != null) {
                try { mp.setSurface(videoSurface); } catch (Exception ignored) {}
            }
            String scheme = playUri.getScheme();
            if ("http".equals(scheme) || "https".equals(scheme)) {
                java.util.Map<String, String> headers = new java.util.HashMap<>();
                headers.put("User-Agent", AppVersion.userAgent(this));
                mp.setDataSource(this, playUri, headers);
            } else {
                mp.setDataSource(this, playUri);
            }
            mp.prepareAsync();
            syncMediaState();
            startForeground(NOTI_ID, buildNotification());
        } catch (Exception e) {
            if (gen == generation) {
                disarmLoadTimeout();
                prepared = false;
                reportError(t, "这个文件打不开（可能已被删除或没权限），换个文件试试");
                return;
            }
        }
        notifyChanged();
    }

    // 在线预取接下来三首：当前这首播上后就让大阪后台把后面几首
    // 解析+下载进缓存，切歌/自动下一首时直接供流。失败静默，播时正常走。
    final java.util.Set<String> prefetchedIds =
        java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    void prefetchNextOnline() {
        if (playlist.isEmpty() || index < 0) return;
        StringBuilder ids = new StringBuilder();
        for (int k = 1; k <= 3; k++) {
            int n = index + k;
            if (n >= playlist.size()) {
                if (loopMode != 1) break;
                n = n % playlist.size();
            }
            if (n == index) continue;
            Track next = playlist.get(n);
            if (!next.isOnline() || !prefetchedIds.add(next.videoId)) continue;
            File oc = onlineCacheFile(next.videoId);
            if (oc != null && oc.isFile() && oc.length() > 10000) continue;
            if (ids.length() > 0) ids.append(",");
            ids.append(Uri.encode(next.videoId));
        }
        if (ids.length() == 0) return;
        final String url = MainActivity.API_BASE + "/ytmusic/prefetch?ids=" + ids;
        new Thread(() -> {
            try {
                java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                    new java.net.URL(url).openConnection();
                c.setConnectTimeout(8000);
                c.setReadTimeout(8000);
                c.getResponseCode();
                c.disconnect();
            } catch (Exception ignored) {}
        }).start();
    }

    // 在线歌本地缓存：播上后后台整首下载到 cacheDir/online-cache，
    // 下次播同一首直接播文件。总量上限 600MB，超了删最久没播的。
    File onlineCacheFile(String videoId) {
        if (videoId == null || videoId.isEmpty()) return null;
        File dir = new File(getCacheDir(), "online-cache");
        return new File(dir, videoId.replaceAll("[^A-Za-z0-9_-]", "_") + ".m4a");
    }

    final java.util.Set<String> cachingIds =
        java.util.Collections.synchronizedSet(new java.util.HashSet<>());
    void cacheOnlineAsync(final Track t) {
        if (t == null || !t.isOnline()) return;
        final File oc = onlineCacheFile(t.videoId);
        if (oc == null || (oc.isFile() && oc.length() > 10000)) return;
        if (!cachingIds.add(t.videoId)) return;
        new Thread(() -> {
            File tmp = new File(oc.getParentFile(), oc.getName() + ".part");
            try {
                oc.getParentFile().mkdirs();
                java.net.HttpURLConnection c = (java.net.HttpURLConnection)
                    new java.net.URL(t.streamUrl()).openConnection();
                c.setConnectTimeout(15000);
                c.setReadTimeout(60000);
                c.setRequestProperty("User-Agent", AppVersion.userAgent(this));
                if (c.getResponseCode() != 200) throw new Exception("http");
                try (InputStream is = c.getInputStream();
                     OutputStream os = new FileOutputStream(tmp)) {
                    byte[] buf = new byte[262144]; int n;
                    while ((n = is.read(buf)) > 0) os.write(buf, 0, n);
                }
                c.disconnect();
                if (tmp.length() > 10000) {
                    if (oc.exists()) oc.delete();
                    tmp.renameTo(oc);
                    pruneOnlineCache();
                } else tmp.delete();
            } catch (Exception ignored) {
                tmp.delete();
            } finally {
                cachingIds.remove(t.videoId);
            }
        }).start();
    }

    void pruneOnlineCache() {
        try {
            File dir = new File(getCacheDir(), "online-cache");
            File[] fs = dir.listFiles((d, n) -> n.endsWith(".m4a"));
            if (fs == null) return;
            long total = 0;
            for (File f : fs) total += f.length();
            long cap = 600L * 1024 * 1024;
            if (total <= cap) return;
            java.util.Arrays.sort(fs, (a, b) ->
                Long.compare(a.lastModified(), b.lastModified()));
            for (File f : fs) {
                if (total <= cap) break;
                total -= f.length();
                f.delete();
            }
        } catch (Exception ignored) {}
    }

    public void toggle() {
        if (loading) { cancelLoading(); return; }
        if (playing) pause(); else resume();
    }

    public void pause() {
        if (player != null && playing) {
            savedPosition = getPosition();
            try { player.pause(); } catch (Exception ignored) {}
            playing = false; notifyChanged();
        }
    }

    public void resume() {
        if (loading) return; // 正在加载，重复点不重启 prepare
        if (player != null && !playing) {
            if (!prepared || error != null) { // 没成功 prepared 过就重新走一遍（带上次进度）
                if (index >= 0) { playAt(index, true, savedPosition); return; }
            }
            try { player.start(); playing = true; error = null; } catch (Exception e) {
                if (index >= 0) { playAt(index); return; }
            }
            notifyChanged();
        } else if (player == null && !playlist.isEmpty()) {
            playAt(index >= 0 ? index : 0);
        }
    }

    public void next(boolean manual) {
        if (playlist.isEmpty()) return;
        int n = index + 1;
        if (n >= playlist.size()) n = 0;
        playAt(n);
    }

    public void prev() {
        if (playlist.isEmpty()) return;
        if (player != null && prepared && getPosition() > 3000) { seekTo(0); return; }
        int n = index - 1;
        if (n < 0) n = playlist.size() - 1;
        playAt(n);
    }

    public int cycleLoop() {
        loopMode = (loopMode + 1) % 3;
        notifyChanged();
        return loopMode;
    }

    public int getPosition() {
        try { return player != null && prepared ? player.getCurrentPosition() : savedPosition; }
        catch (Exception e) { return savedPosition; }
    }
    public int getDuration() {
        try { return player != null && prepared ? player.getDuration() : 0; }
        catch (Exception e) { return 0; }
    }
    // 三维声流式播放状态：part 文件还在长，seek 不能跳进没解出的区域
    volatile File streamPartFile = null;
    volatile boolean streamDecodeDone = true;
    volatile int pendingSeekMs = -1;

    public void seekTo(int ms) {
        if (streamPartFile != null && !streamDecodeDone) {
            long decoded = Av3aDecoder.decodedMs(streamPartFile);
            if (ms > decoded - 2000) {
                // 先记下，等解到够了由 sync 循环补跳；界面不卡死
                pendingSeekMs = ms;
                return;
            }
        }
        pendingSeekMs = -1;
        savedPosition = ms;
        try { if (player != null && prepared) player.seekTo(ms); } catch (Exception ignored) {}
        saveState();
        syncMediaState(); updateNotification();
        if (listener != null) listener.onChanged();
    }

    void releasePlayer() {
        releaseXiaomiFx();
        if (player != null) {
            try { player.stop(); } catch (Exception ignored) {}
            try { player.release(); } catch (Exception ignored) {}
            player = null;
        }
        playing = false;
    }

    Notification buildNotification() {
        Track t = current();
        Intent open = new Intent(this, PlayerActivity.class);
        PendingIntent openPi = PendingIntent.getActivity(this, 0, open,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26
            ? new Notification.Builder(this, CH) : new Notification.Builder(this);
        String nTitle = t != null ? t.title.replaceAll("(?i)\\.(mp3|flac|wav|m4a|mp4|mov|mkv|m4v|3gp|ogg|opus|webm|ncm)$", "") : "Yousj 播放器";
        b.setContentTitle(nTitle)
         .setContentText(error != null && !playing && !loading ? error
             : (t != null && t.artist != null && !t.artist.isEmpty() ? t.artist + " · " : "")
               + (loading ? "加载中…" : buffering ? "缓冲中…"
                  : playing ? "播放中" : "已暂停"))
         .setSmallIcon(smallIcon()) // 小图标不用播放三角，免得小米超级岛把它叠在封面右下角
         .setContentIntent(openPi)
         .setOngoing(true)
         .setOnlyAlertOnce(true)
         .setShowWhen(false)
         .setCategory(Notification.CATEGORY_TRANSPORT)
         .setVisibility(Notification.VISIBILITY_PUBLIC);
        b.setLargeIcon(currentArt(t)); // 没封面也显式给占位图，不残留上一首
        b.addAction(android.R.drawable.ic_media_previous, "上一首", actionPi(ACT_PREV, 1));
        b.addAction(playing ? android.R.drawable.ic_media_pause : android.R.drawable.ic_media_play,
            playing ? "暂停" : "播放", actionPi(ACT_TOGGLE, 2));
        b.addAction(android.R.drawable.ic_media_next, "下一首", actionPi(ACT_NEXT, 3));
        try {
            b.setStyle(new Notification.MediaStyle()
                .setMediaSession(session.getSessionToken())
                .setShowActionsInCompactView(0, 1, 2));
        } catch (Exception ignored) {}
        return b.build();
    }

    int smallIcon() {
        int id = getResources().getIdentifier("ic_launcher", "mipmap", getPackageName());
        return id != 0 ? id : android.R.drawable.stat_sys_headset;
    }

    PendingIntent actionPi(String action, int code) {
        Intent i = new Intent(this, PlaybackService.class).setAction(action);
        return PendingIntent.getService(this, code, i,
            PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }

    void updateNotification() {
        if (current() == null) return;
        try {
            // 暂停也保持前台媒体通知，岛/媒体中心状态才不会停在旧的已暂停
            startForeground(NOTI_ID, buildNotification());
        } catch (Exception ignored) {}
    }

    @Override public void onDestroy() {
        savedPosition = getPosition();
        saveState();
        generation++; // 让所有在途回调作废
        disarmLoadTimeout();
        syncHandler.removeCallbacks(syncTicker);
        releasePlayer();
        if (session != null) { session.setActive(false); session.release(); }
        super.onDestroy();
    }
}
