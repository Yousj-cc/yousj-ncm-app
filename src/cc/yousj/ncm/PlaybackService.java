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
import android.media.session.MediaSession;
import android.media.session.PlaybackState;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.Binder;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;

import android.content.SharedPreferences;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public class PlaybackService extends Service {
    public static class Track {
        public Uri uri; public String title; public String artist;
        public boolean invalid = false; // 文件被删/权限没了，行上标记不崩溃
        public Track(Uri u, String t) { uri = u; title = t; }
        public Track(Uri u, String t, String a) { uri = u; title = t; artist = a; }
        public boolean isNcm() {
            String t = title == null ? "" : title.toLowerCase(Locale.ROOT);
            String u = uri == null ? "" : Uri.decode(uri.toString()).toLowerCase(Locale.ROOT);
            return t.endsWith(".ncm") || u.endsWith(".ncm") || u.contains(".ncm?");
        }
    }
    public interface Listener { void onChanged(); }

    public final List<Track> playlist = new ArrayList<>();
    public int index = -1;
    public int loopMode = 1; // 0关 1列表循环 2单曲循环
    public boolean playing = false;
    public boolean prepared = false; // 当前曲是否已成功 prepared
    public String error = null;
    Listener listener;
    int savedPosition = 0; // 持久化的上次进度（毫秒）
    boolean restored = false;

    MediaPlayer player;
    MediaSession session;
    Bitmap artBitmap; Uri artUri;
    final Handler syncHandler = new Handler(Looper.getMainLooper());
    final Runnable syncTicker = new Runnable() {
        @Override public void run() {
            if (playing) { savedPosition = getPosition(); saveState(); syncMediaState(); syncHandler.postDelayed(this, 1000); }
        }
    };
    // 代次号：每次 playAt 自增。旧 player 的异步回调（尤其 release 后迟到的
    // onError）带着旧代次，一律丢弃，避免「明明在播却报播不了」。
    int generation = 0;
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
                    playlist.add(new Track(Uri.parse(u), o.optString("title", "未知文件"),
                        o.optString("artist", null)));
                }
            }
            index = sp.getInt("index", -1);
            if (index >= playlist.size()) index = playlist.size() - 1;
        } catch (Exception ignored) {}
        validateTracksAsync();
        if (index >= 0 && index < playlist.size()) {
            // 恢复上次那首：准备好停在上次进度，不自动出声
            playAt(index, false, savedPosition);
        } else {
            try { startForeground(NOTI_ID, buildNotification()); } catch (Exception ignored) {}
        }
    }

    // 文件被删/权限失效的行标记 invalid，界面显示「文件没了」，不崩溃
    void validateTracksAsync() {
        final List<Track> copy = new ArrayList<>(playlist);
        if (copy.isEmpty()) return;
        new Thread(() -> {
            boolean changed = false;
            for (Track t : copy) {
                boolean ok;
                try {
                    if ("file".equals(t.uri.getScheme())) {
                        ok = new File(t.uri.getPath()).exists();
                    } else {
                        InputStream in = getContentResolver().openInputStream(t.uri);
                        ok = in != null;
                        if (in != null) in.close();
                    }
                } catch (Exception e) { ok = false; }
                if (t.invalid == ok) { t.invalid = !ok; changed = true; }
            }
            if (changed) syncHandler.post(() -> { if (listener != null) listener.onChanged(); });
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

    // 播放/暂停/进度/歌名/封面实时同步到系统媒体中心（小米超级岛读这里）
    void syncMediaState() {
        if (session == null) return;
        Track t = current();
        try {
            String title = t != null ? t.title : "Yousj 播放器";
            String artist = t != null && t.artist != null ? t.artist : "";
            String clean = title.replaceAll("(?i)\\.(mp3|flac|wav|m4a|mp4|ogg|opus|webm|ncm)$", "");
            int sep = clean.indexOf(" - ");
            if (sep > 0) {
                if (artist.isEmpty()) artist = clean.substring(0, sep);
                title = clean.substring(sep + 3);
            } else title = clean;
            MediaMetadata.Builder mb = new MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST, artist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, getDuration());
            if (artBitmap != null && t != null && t.uri.equals(artUri))
                mb.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, artBitmap);
            session.setMetadata(mb.build());
            // 准备中报 BUFFERING 不是 PAUSED，免得岛上播着却显示已暂停
            int state = playing ? PlaybackState.STATE_PLAYING
                : (!prepared && error == null && t != null) ? PlaybackState.STATE_BUFFERING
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
            if (t.isNcm()) {
                try {
                    MainActivity.Ncm.Meta m = MainActivity.Ncm.parseMeta(readHead(t.uri, 4 * 1024 * 1024));
                    if (m != null) {
                        if (m.cover != null) bmp = BitmapFactory.decodeByteArray(m.cover, 0, m.cover.length);
                        if (m.title != null && !m.title.isEmpty()) t.title = m.title;
                        if (m.artist != null && !m.artist.isEmpty()) t.artist = m.artist;
                    }
                } catch (Exception ignored) {}
            } else {
                MediaMetadataRetriever r = new MediaMetadataRetriever();
                try {
                    r.setDataSource(this, t.uri);
                    byte[] pic = r.getEmbeddedPicture();
                    if (pic != null) bmp = BitmapFactory.decodeByteArray(pic, 0, pic.length);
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
                if (exist != null && exist.length > 0 && exist[0].length() > 0) {
                    cached = exist[0];
                    try { meta = MainActivity.Ncm.parseMeta(readHead(t.uri, 4 * 1024 * 1024)); }
                    catch (Exception ignored) {}
                } else {
                    byte[] data = readHead(t.uri, -1);
                    MainActivity.Ncm.Result r = MainActivity.Ncm.decrypt(data);
                    meta = r.meta;
                    String fmt = r.format == null || r.format.isEmpty() ? "mp3" : r.format;
                    cached = new File(dir, key + "." + fmt);
                    try (FileOutputStream fos = new FileOutputStream(cached)) { fos.write(r.audio); }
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
                final Uri playUri = Uri.fromFile(cached);
                syncHandler.post(() -> {
                    if (gen != generation) return;
                    startPlayer(t, playUri, gen, autoplay, seekMs);
                    saveState();
                });
            } catch (Exception e) {
                syncHandler.post(() -> {
                    if (gen != generation) return;
                    playing = false; prepared = false;
                    error = "这首 NCM 解密/播放失败，文件可能没了或已损坏";
                    notifyChanged();
                });
            }
        }).start();
    }

    public void playAt(int i) { playAt(i, true, 0); }

    public void playAt(int i, boolean autoplay, int seekMs) {
        if (i < 0 || i >= playlist.size()) return;
        index = i; error = null; prepared = false;
        savedPosition = seekMs;
        final int gen = ++generation; // 先升代次，旧 player 的迟到回调全部作废
        releasePlayer();
        Track t = playlist.get(i);
        loadArtAsync(t, gen);
        if (t.isNcm()) {
            syncMediaState();
            try { startForeground(NOTI_ID, buildNotification()); } catch (Exception ignored) {}
            notifyChanged();
            resolveNcmAsync(t, gen, autoplay, seekMs);
        } else {
            startPlayer(t, t.uri, gen, autoplay, seekMs);
        }
    }

    void startPlayer(final Track t, Uri playUri, final int gen, final boolean autoplay, final int seekMs) {
        final MediaPlayer mp = new MediaPlayer();
        player = mp;
        mp.setWakeMode(getApplicationContext(), PowerManager.PARTIAL_WAKE_LOCK);
        mp.setAudioAttributes(new AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build());
        mp.setOnPreparedListener(p -> {
            if (gen != generation || p != player) return;
            prepared = true;
            error = null; // 成功 prepared 就清掉任何残留错误
            t.invalid = false;
            if (seekMs > 0) { try { p.seekTo(seekMs); } catch (Exception ignored) {} }
            if (autoplay) {
                try { p.start(); playing = true; } catch (Exception e) { playing = false; }
            } else playing = false;
            notifyChanged();
        });
        mp.setOnCompletionListener(p -> {
            if (gen != generation || p != player) return;
            playing = false; savedPosition = 0;
            if (loopMode == 2) {
                try { p.seekTo(0); p.start(); playing = true; } catch (Exception ignored) {}
                notifyChanged();
            } else if (index + 1 < playlist.size()) playAt(index + 1);
            else if (loopMode == 1 && !playlist.isEmpty()) playAt(0);
            else notifyChanged();
        });
        mp.setOnErrorListener((p, what, extra) -> {
            if (gen != generation || p != player) return true; // 旧 player 的迟到错误，丢弃
            if (prepared) return true; // 已成功播起来，杂散错误不报、不打断
            playing = false;
            error = "这首暂时播不了，换一首或换个文件试试";
            notifyChanged();
            return true;
        });
        try {
            mp.setDataSource(this, playUri);
            mp.prepareAsync();
            syncMediaState();
            startForeground(NOTI_ID, buildNotification());
        } catch (Exception e) {
            if (gen == generation) {
                playing = false; prepared = false;
                error = "这个文件打不开，换个文件试试";
            }
        }
        notifyChanged();
    }

    public void toggle() { if (playing) pause(); else resume(); }

    public void pause() {
        if (player != null && playing) {
            savedPosition = getPosition();
            try { player.pause(); } catch (Exception ignored) {}
            playing = false; notifyChanged();
        }
    }

    public void resume() {
        if (player != null && !playing) {
            if (!prepared || error != null) { // 没成功 prepared 过就重新走一遍
                if (index >= 0) { playAt(index); return; }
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
    public void seekTo(int ms) {
        savedPosition = ms;
        try { if (player != null && prepared) player.seekTo(ms); } catch (Exception ignored) {}
        saveState();
        syncMediaState(); updateNotification();
        if (listener != null) listener.onChanged();
    }

    void releasePlayer() {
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
        String nTitle = t != null ? t.title.replaceAll("(?i)\\.(mp3|flac|wav|m4a|mp4|ogg|opus|webm|ncm)$", "") : "Yousj 播放器";
        b.setContentTitle(nTitle)
         .setContentText(error != null && !playing ? error
             : (t != null && t.artist != null && !t.artist.isEmpty() ? t.artist + " · " : "")
               + (playing ? "播放中" : "已暂停"))
         .setSmallIcon(smallIcon()) // 小图标不用播放三角，免得小米超级岛把它叠在封面右下角
         .setContentIntent(openPi)
         .setOngoing(true)
         .setOnlyAlertOnce(true)
         .setShowWhen(false)
         .setCategory(Notification.CATEGORY_TRANSPORT)
         .setVisibility(Notification.VISIBILITY_PUBLIC);
        if (artBitmap != null && t != null && t.uri.equals(artUri)) b.setLargeIcon(artBitmap);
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
        syncHandler.removeCallbacks(syncTicker);
        releasePlayer();
        if (session != null) { session.setActive(false); session.release(); }
        super.onDestroy();
    }
}
