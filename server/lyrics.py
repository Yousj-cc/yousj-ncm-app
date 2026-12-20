#!/usr/bin/env python3
"""Whisper lyrics transcription: audio file -> LRC with timestamps.
Run with the audio-tools venv python (faster-whisper installed there).
Usage: lyrics.py <audio> <out.lrc>
Prints JSON meta line to stdout: {"language":..., "lines":N}
"""
import json, os, sys

MODEL_DIR = os.environ.get('WHISPER_MODEL', '/opt/yousj-audio-tools/models/faster-whisper-small')
# faster-whisper 词级时间戳的 start 通常落在发声后约0.1~0.3s（DTW对齐偏晚），
# 行首时间统一提前0.12s补偿。这是零点几秒级修正，不是几秒级：
# 若整首晚几秒，多半是云端歌词版本/前奏差，不是转写时间戳的问题。
WORD_LEAD_SEC = float(os.environ.get('LYRICS_WORD_LEAD_SEC', '0.12'))

def fmt_ts(sec):
    if sec < 0: sec = 0
    m = int(sec // 60); s = sec - m * 60
    return f'[{m:02d}:{s:05.2f}]'

def load_audio(src):
    """ffmpeg decode to 16k mono float32 (avoids PyAV version issues)."""
    import subprocess, tempfile
    import numpy as np
    with tempfile.NamedTemporaryFile(suffix='.raw', delete=False) as tf:
        tmp = tf.name
    try:
        subprocess.run(['ffmpeg', '-y', '-v', 'error', '-i', src,
                        '-map', '0:a:0', '-ar', '16000', '-ac', '1',
                        '-f', 'f32le', tmp], check=True, timeout=600)
        return np.fromfile(tmp, dtype=np.float32)
    finally:
        try: os.unlink(tmp)
        except Exception: pass

def main():
    src, out = sys.argv[1], sys.argv[2]
    from faster_whisper import WhisperModel
    audio = load_audio(src)
    if audio.size < 16000:
        raise SystemExit('audio too short')
    model = WhisperModel(MODEL_DIR, device='cpu', compute_type='int8', cpu_threads=4)
    # 保留伴唱/语气词（oh/ow/ooh/yeah）：关 VAD 防短语气词被切掉，
    # 提示词明说要逐字转写伴唱，词级时间戳让每行跟演唱对齐
    segments, info = model.transcribe(
        audio, beam_size=5, vad_filter=False,
        condition_on_previous_text=False,
        word_timestamps=True,
        no_speech_threshold=0.3,
        log_prob_threshold=-1.5,
        initial_prompt=('Song lyrics transcribed word for word, including '
                        'backing vocals and interjections like oh, ooh, ow, '
                        'yeah, uh, ah, hey.'))
    lines = []
    for seg in segments:
        words = getattr(seg, 'words', None) or []
        if words:
            # 按词切行：停顿超过 0.9 秒或一行满 9 个词就换行，时间戳取首词
            cur, cur_start, prev_end = [], None, None
            for w in words:
                token = (w.word or '').strip()
                if not token:
                    continue
                if cur and (w.start - prev_end > 0.9 or len(cur) >= 9):
                    lines.append(fmt_ts(cur_start) + ' '.join(cur))
                    cur, cur_start = [], None
                if cur_start is None:
                    cur_start = max(0.0, w.start - WORD_LEAD_SEC)
                cur.append(token)
                prev_end = w.end
            if cur:
                lines.append(fmt_ts(cur_start) + ' '.join(cur))
        else:
            text = (seg.text or '').strip()
            if text:
                lines.append(fmt_ts(seg.start) + text)
    if not lines:
        raise SystemExit('no speech recognized')
    with open(out, 'w', encoding='utf-8') as f:
        f.write('\n'.join(lines) + '\n')
    print(json.dumps({'language': info.language, 'lines': len(lines), 'word_lead_sec': WORD_LEAD_SEC}))

if __name__ == '__main__':
    main()
