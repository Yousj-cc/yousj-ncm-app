#!/usr/bin/env python3
"""Whisper lyrics transcription: audio file -> LRC with timestamps.
Run with the audio-tools venv python (faster-whisper installed there).
Usage: lyrics.py <audio> <out.lrc>
Prints JSON meta line to stdout: {"language":..., "lines":N}
"""
import json, os, sys

MODEL_DIR = os.environ.get('WHISPER_MODEL', '/opt/yousj-audio-tools/models/faster-whisper-small')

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
    segments, info = model.transcribe(
        audio, beam_size=5, vad_filter=True,
        vad_parameters={'min_silence_duration_ms': 500},
        condition_on_previous_text=False)
    lines = []
    for seg in segments:
        text = (seg.text or '').strip()
        if text:
            lines.append(fmt_ts(seg.start) + text)
    if not lines:
        raise SystemExit('no speech recognized')
    with open(out, 'w', encoding='utf-8') as f:
        f.write('\n'.join(lines) + '\n')
    print(json.dumps({'language': info.language, 'lines': len(lines)}))

if __name__ == '__main__':
    main()
