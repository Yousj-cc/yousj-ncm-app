package cc.yousj.ncm;

import android.app.Activity;
import android.graphics.Color;
import android.graphics.Typeface;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.Window;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.TextView;

/**
 * 自家背屏歌词页（小米17 Pro 妙享背屏）。
 * 官方「沉浸式歌词」模板有包名白名单（QQ音乐/网易云/酷狗/小米音乐），
 * 我们不在名单里，官方模板不会给我们显示；歌词已按官方要求送进
 * MediaSession 的 android.media.metadata.LYRIC，白名单放行后官方
 * 模板可直接读。这页是保证能看的兜底：投到背屏（displayId 非 0）
 * 全屏逐句显示，数据读 PlaybackService 里同一份歌词。
 */
public class RearLyricActivity extends Activity {
    final Handler h = new Handler(Looper.getMainLooper());
    TextView titleTv, prevTv, curTv, nextTv, next2Tv;
    int lastIdx = Integer.MIN_VALUE;
    String lastTitle = null;

    final Runnable tick = new Runnable() {
        @Override public void run() {
            refresh();
            h.postDelayed(this, 200);
        }
    };

    TextView line(float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setTextSize(sp);
        t.setTextColor(color);
        t.setGravity(Gravity.CENTER);
        t.setPadding(24, 6, 24, 6);
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD);
        return t;
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        requestWindowFeature(Window.FEATURE_NO_TITLE);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setGravity(Gravity.CENTER);
        root.setBackgroundColor(Color.parseColor("#131209"));
        titleTv = line(15, Color.parseColor("#f0b429"), true);
        prevTv = line(17, Color.parseColor("#8a8271"), false);
        curTv = line(30, Color.parseColor("#f5efe0"), true);
        nextTv = line(19, Color.parseColor("#c9c0a8"), false);
        next2Tv = line(16, Color.parseColor("#8a8271"), false);
        root.addView(titleTv);
        root.addView(prevTv);
        root.addView(curTv);
        root.addView(nextTv);
        root.addView(next2Tv);
        setContentView(root);
    }

    void refresh() {
        PlaybackService s = PlaybackService.instance;
        if (s == null) {
            curTv.setText("Yousj 播放器");
            nextTv.setText("先在主屏播放一首歌");
            return;
        }
        String title = s.rearTitle == null ? "" : s.rearTitle;
        if (!title.equals(lastTitle)) {
            lastTitle = title;
            titleTv.setText(s.rearArtist == null || s.rearArtist.isEmpty()
                ? title : title + " · " + s.rearArtist);
            lastIdx = Integer.MIN_VALUE;
        }
        int idx = s.rearLineIndex();
        if (idx == lastIdx) return;
        lastIdx = idx;
        prevTv.setText(at(s, idx - 1));
        curTv.setText(idx >= 0 ? at(s, idx)
            : (s.rearTexts.isEmpty() ? "暂无歌词" : title));
        nextTv.setText(at(s, idx + 1));
        next2Tv.setText(at(s, idx + 2));
    }

    String at(PlaybackService s, int i) {
        if (i < 0 || i >= s.rearTexts.size()) return "";
        return s.rearTexts.get(i).replace("\n", " ");
    }

    @Override protected void onResume() {
        super.onResume();
        lastIdx = Integer.MIN_VALUE;
        h.post(tick);
    }

    @Override protected void onPause() {
        h.removeCallbacks(tick);
        super.onPause();
    }
}
