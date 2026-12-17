#!/usr/bin/env python3
"""Patch Osaka audio app.py: add /api/lyrics job (Whisper transcription). Idempotent."""
import shutil, sys, time

P = '/opt/yousj-audio-tools/app/app.py'
src = open(P, encoding='utf-8').read()
if '/api/lyrics' in src:
    print('already patched'); sys.exit(0)

shutil.copy(P, P + '.bak-' + time.strftime('%Y%m%d-lyrics'))

# 1) semaphore next to stems_sem
src = src.replace(
    "stems_sem = threading.Semaphore(1)  # one separation at a time (ARM CPU)",
    "stems_sem = threading.Semaphore(1)  # one separation at a time (ARM CPU)\n"
    "lyrics_sem = threading.Semaphore(1)  # one whisper transcription at a time")

# 2) do_lyrics before parse_multipart
do_lyrics = '''
# ---------- lyrics (whisper transcription) ----------
def do_lyrics(job, src_path, orig_name):
    got = lyrics_sem.acquire(timeout=3600)
    if not got:
        set_job(job, status='error', message='识别排队太久，稍后再试')
        return
    try:
        set_job(job, status='running', progress=10, message='解析文件中')
        work, meta, cover_path, stem = decrypt_if_ncm(job, src_path, orig_name)
        dur = duration_of(work)
        if dur and dur > 15 * 60:
            raise HumanError('这首太长了（超过 15 分钟），歌词识别先不支持。')
        set_job(job, progress=30, message='模型识别歌词中，整首要几分钟')
        out_path = os.path.join(job['dir'], 'lyrics.lrc')
        venv_py = '/opt/yousj-audio-tools/venv/bin/python'
        script = os.path.join(BASE, 'lyrics.py')
        r = subprocess.run([venv_py, script, work, out_path],
                           capture_output=True, text=True, timeout=1800)
        if r.returncode != 0 or not os.path.isfile(out_path):
            print('lyrics error:', (r.stderr or '')[-800:], flush=True)
            raise HumanError('没识别出歌词，可能是纯伴奏或人声太弱。')
        info = {}
        try: info = json.loads((r.stdout or '').strip().splitlines()[-1])
        except Exception: pass
        add_file(job, out_path, '歌词 LRC')
        m = dict(job.get('meta') or {}); m.update({'lyrics_language': info.get('language',''),
                                                   'lyrics_lines': info.get('lines', 0)})
        set_job(job, status='done', progress=100, message='歌词识别完成', meta=m)
    except Exception as e:
        set_job(job, status='error', message=humanize(e))
    finally:
        lyrics_sem.release()

'''
assert 'def parse_multipart' in src
src = src.replace('def parse_multipart', do_lyrics + 'def parse_multipart', 1)

# 3) POST route before final not-found in do_POST
route = """            if path == '/api/lyrics':
                if length > MAX_STEMS: return self.send_json({'error':'文件超过 80MB 上限'}, 413)
                fields, files = parse_multipart(self)
                if 'file' not in files: return self.send_json({'error':'没收到文件'}, 400)
                name, data = files['file']; name = safe_name(name)
                job = new_job('lyrics')
                srcp = os.path.join(job['dir'], 'src_'+name)
                with open(srcp,'wb') as f: f.write(data)
                threading.Thread(target=do_lyrics, args=(job, srcp, name), daemon=True).start()
                return self.send_json({'id': job['id']})
"""
anchor = "            self.send_json({'error':'not found'}, 404)\n        except Exception as e:"
assert anchor in src
src = src.replace(anchor, route + anchor, 1)

open(P, 'w', encoding='utf-8').write(src)
print('patched ok')
