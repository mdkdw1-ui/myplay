#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
myapi(/opt/myapi/server.py) 다운로드 패치 — 2026-12-08

무엇을 고치나
  기존 `/media_download` 의 문제
   1) `-f bestvideo[...]` 라 음성 트랙이 없는 무음 mp4가 내려간다.
   2) Content-Length 를 보내지 않아 앱이 진행률을 계산할 수 없다.
   3) yt-dlp 가 실패해도 HTTP 200 + 빈 본문이라 앱이 0바이트 파일을 성공으로 저장한다.
   4) `/download_progress` 가 없어 앱의 진행률 폴링이 404다.

  패치 후
   - `/download_prepare?v=&q=`   : 서버가 yt-dlp로 '영상+음성 병합 mp4'를 백그라운드로 만들어 캐시
   - `/download_progress?v=&q=`  : phase(extracting/downloading/merging/done/error), bytes, total, percent
   - `/download_info?v=&q=`      : merged_supported / prepared / size
   - `/media_download?v=&q=`     : 준비되면 send_file(Content-Length·Range 지원), 아니면 202 + 상태 JSON

사용법 (Termux/SSH에서)
  python3 patch_download_20261208.py --dry-run     # 무엇이 바뀌는지 먼저 확인
  python3 patch_download_20261208.py               # 적용 (.bak 자동 백업, py_compile 검증)
  sudo systemctl restart myapi
  curl -s "http://127.0.0.1:5000/download_info?v=dQw4w9WgXcQ&q=720&token=$TOKEN"
"""

import argparse
import datetime
import os
import re
import py_compile
import shutil
import sys

SERVER_PY = os.environ.get("MYAPI_SERVER_PY", "/opt/myapi/server.py")
MARKER = "# === MYPLAY_DOWNLOAD_V2 ==="

NEW_BLOCK = r'''# === MYPLAY_DOWNLOAD_V2 === (2026-12-08)
# 영상+음성 병합 다운로드: prepare(백그라운드 생성) → progress(진행률) → media_download(파일 전송)
DL_PROGRESS = {}
DL_LOCK = threading.Lock()
DL_JOBS = set()

DL_QMAP = {
    '360': 'bv*[height<=360][ext=mp4]+ba[ext=m4a]/b[height<=360][ext=mp4]/bv*[height<=360]+ba/b[height<=360]/b',
    '480': 'bv*[height<=480][ext=mp4]+ba[ext=m4a]/b[height<=480][ext=mp4]/bv*[height<=480]+ba/b[height<=480]/b',
    '720': 'bv*[height<=720][ext=mp4]+ba[ext=m4a]/b[height<=720][ext=mp4]/bv*[height<=720]+ba/b[height<=720]/b',
    '1080': 'bv*[height<=1080][ext=mp4]+ba[ext=m4a]/b[height<=1080][ext=mp4]/bv*[height<=1080]+ba/b[height<=1080]/b',
    'best': 'bv*[ext=mp4]+ba[ext=m4a]/b[ext=mp4]/bv*+ba/b',
}
DL_MIN_BYTES = 100000
DL_MAX_SECONDS = 20 * 60


def _dl_norm_quality(q):
    return q if q in DL_QMAP else '720'


def _dl_cache_path(vid, q):
    return f'{CACHE_DIR}/{vid}_dl_{_dl_norm_quality(q)}.mp4'


def _dl_update(vid, q, **kw):
    key = (vid, _dl_norm_quality(q))
    with DL_LOCK:
        cur = DL_PROGRESS.get(key) or {}
        cur.update(kw)
        cur['ts'] = time.time()
        DL_PROGRESS[key] = cur


def _dl_state(vid, q):
    key = (vid, _dl_norm_quality(q))
    with DL_LOCK:
        return dict(DL_PROGRESS.get(key) or {})


def _dl_is_ready(cp):
    try:
        return os.path.exists(cp) and os.path.getsize(cp) >= DL_MIN_BYTES
    except Exception:
        return False


def _dl_remove_parts(base):
    try:
        d = os.path.dirname(base) or '.'
        prefix = os.path.basename(base)
        for name in os.listdir(d):
            if name.startswith(prefix):
                try:
                    os.remove(os.path.join(d, name))
                except Exception:
                    pass
    except Exception:
        pass


def _dl_dir_bytes(base):
    total = 0
    try:
        d = os.path.dirname(base) or '.'
        prefix = os.path.basename(base)
        for name in os.listdir(d):
            if name.startswith(prefix):
                try:
                    total += os.path.getsize(os.path.join(d, name))
                except Exception:
                    pass
    except Exception:
        pass
    return total


def _dl_ytdlp_base_args():
    return [YTDLP, '-4', *cookie_args(), '--proxy', WARP_SOCKS,
            '--extractor-args', 'youtubepot-bgutilhttp:base_url=http' + '://127.0.0.1:9',
            '--cache-dir', '/opt/myapi/ytdlp_cache', '--no-warnings', '--no-playlist',
            '--socket-timeout', '30', '--ignore-no-formats-error',
            '--js-runtimes', 'deno:/home/ubuntu/.deno/bin/deno']


def _dl_estimate(vid, fmt):
    """yt-dlp -J 로 화질별 (영상+음성) 예상 크기를 구한다. (total, error)"""
    cmd = _dl_ytdlp_base_args() + ['--skip-download', '-J', '-f', fmt,
                                   f'https://www.youtube.com/watch?v={vid}']
    try:
        r = subprocess.run(cmd, capture_output=True, text=True, timeout=45)
    except subprocess.TimeoutExpired:
        return None, 'estimate timeout'
    except Exception as e:
        return None, f'estimate err {e}'
    if r.returncode != 0:
        return None, (r.stderr or '')[-300:]
    try:
        data = json.loads(r.stdout)
    except Exception:
        return None, 'estimate json parse'
    total = 0
    for f in (data.get('requested_formats') or [data]):
        total += int(f.get('filesize') or f.get('filesize_approx') or 0)
    return (total or None), ''


def _dl_worker(vid, q):
    q = _dl_norm_quality(q)
    cp = _dl_cache_path(vid, q)
    base = cp + '.dl'          # yt-dlp 출력 접두사 (base.f137.mp4, base.mp4 ...)
    errfile = cp + '.err'
    try:
        if _dl_is_ready(cp):
            _dl_update(vid, q, phase='done', bytes=os.path.getsize(cp),
                       total=os.path.getsize(cp), error='')
            return
        _dl_update(vid, q, phase='extracting', bytes=0, total=0, error='')
        fmt = DL_QMAP[q]
        est, err = _dl_estimate(vid, fmt)
        if est is None and err:
            _dl_update(vid, q, phase='error', error=f'extract: {err}')
            print(f'[DL] extract fail {vid} {q}: {err}', flush=True)
            return
        _dl_remove_parts(base)
        _dl_update(vid, q, phase='downloading', bytes=0, total=est or 0)

        cmd = _dl_ytdlp_base_args() + [
            '--merge-output-format', 'mp4',
            '-f', fmt,
            '-o', base + '.%(ext)s',
            f'https://www.youtube.com/watch?v={vid}',
        ]
        with open(errfile, 'wb') as ef:
            proc = subprocess.Popen(cmd, stdout=subprocess.DEVNULL, stderr=ef,
                                    start_new_session=True)
            started = time.time()
            merging = False
            while proc.poll() is None:
                got = _dl_dir_bytes(base)
                if not merging and os.path.exists(base + '.mp4') and got > DL_MIN_BYTES:
                    merging = True
                _dl_update(vid, q,
                           phase='merging' if merging else 'downloading',
                           bytes=got, total=max(est or 0, got))
                if time.time() - started > DL_MAX_SECONDS:
                    kill_proc(proc)
                    _dl_update(vid, q, phase='error', error='timeout')
                    _dl_remove_parts(base)
                    return
                time.sleep(0.7)
            rc = proc.returncode
        merged = base + '.mp4'
        if rc == 0 and _dl_is_ready(merged):
            try:
                os.replace(merged, cp)
            except Exception:
                shutil.copyfile(merged, cp)
            size = os.path.getsize(cp)
            _dl_update(vid, q, phase='done', bytes=size, total=size, error='')
            print(f'[DL] done {vid} {q} {size} bytes', flush=True)
        else:
            tail = ''
            try:
                with open(errfile, 'rb') as ef:
                    tail = ef.read()[-300:].decode('utf-8', 'ignore').replace('\n', ' ')
            except Exception:
                pass
            _dl_update(vid, q, phase='error', error=f'yt-dlp rc={rc} {tail}')
            print(f'[DL] fail {vid} {q} rc={rc} {tail}', flush=True)
        _dl_remove_parts(base)
    except Exception as e:
        _dl_update(vid, q, phase='error', error=str(e))
        print(f'[DL] worker err {vid} {q}: {e}', flush=True)
    finally:
        try:
            os.remove(errfile)
        except Exception:
            pass
        with DL_LOCK:
            DL_JOBS.discard((vid, q))


def _dl_start(vid, q):
    q = _dl_norm_quality(q)
    key = (vid, q)
    with DL_LOCK:
        st = DL_PROGRESS.get(key) or {}
        if key in DL_JOBS or st.get('phase') in ('extracting', 'downloading', 'merging'):
            return False
        DL_JOBS.add(key)
        DL_PROGRESS[key] = {'phase': 'extracting', 'bytes': 0, 'total': 0,
                            'ts': time.time(), 'error': ''}
    threading.Thread(target=_dl_worker, args=(vid, q), daemon=True).start()
    return True


@app.route('/download_info')
def download_info():
    if not check_token(request):
        return jsonify({'error': 'auth'}), 401
    vid = request.args.get('v', '')
    if not vid:
        return jsonify({'error': 'no video'}), 400
    q = _dl_norm_quality(request.args.get('q', '720'))
    cp = _dl_cache_path(vid, q)
    ready = _dl_is_ready(cp)
    return jsonify({
        'videoId': vid,
        'quality': q,
        'merged_supported': True,
        'prepared': ready,
        'size': os.path.getsize(cp) if ready else -1,
    })


@app.route('/download_prepare')
def download_prepare():
    if not check_token(request):
        return jsonify({'error': 'auth'}), 401
    vid = request.args.get('v', '')
    if not vid:
        return jsonify({'error': 'no video'}), 400
    q = _dl_norm_quality(request.args.get('q', '720'))
    cp = _dl_cache_path(vid, q)
    if _dl_is_ready(cp):
        st = _dl_state(vid, q)
        if st.get('phase') != 'done':
            _dl_update(vid, q, phase='done', bytes=os.path.getsize(cp),
                       total=os.path.getsize(cp), error='')
        return jsonify({'status': 'done', 'phase': 'done', 'percent': 100})
    st = _dl_state(vid, q)
    if st.get('phase') in ('extracting', 'downloading', 'merging'):
        return jsonify({'status': 'running', 'phase': st.get('phase')}), 202
    _dl_start(vid, q)
    return jsonify({'status': 'started', 'phase': 'extracting'}), 202


@app.route('/download_progress')
def download_progress():
    if not check_token(request):
        return jsonify({'error': 'auth'}), 401
    vid = request.args.get('v', '')
    if not vid:
        return jsonify({'error': 'no video'}), 400
    q = _dl_norm_quality(request.args.get('q', '720'))
    cp = _dl_cache_path(vid, q)
    st = _dl_state(vid, q)
    if _dl_is_ready(cp) and st.get('phase') not in ('extracting', 'downloading', 'merging'):
        st = {'phase': 'done', 'bytes': os.path.getsize(cp),
              'total': os.path.getsize(cp), 'error': ''}
    total = int(st.get('total') or 0)
    got = int(st.get('bytes') or 0)
    pct = int(got * 100 / total) if total > 0 else 0
    if st.get('phase') == 'done':
        pct = 100
    if pct > 99 and st.get('phase') != 'done':
        pct = 99
    return jsonify({
        'videoId': vid,
        'quality': q,
        'phase': st.get('phase', 'idle'),
        'bytes': got,
        'total': total,
        'percent': pct,
        'error': st.get('error', ''),
    })


@app.route('/media_download')
def media_download():
    if not check_token(request):
        return 'auth', 401
    vid = request.args.get('v')
    if not vid:
        return 'no video', 400
    q = _dl_norm_quality(request.args.get('q', '720'))
    cp = _dl_cache_path(vid, q)
    if not _dl_is_ready(cp):
        st = _dl_state(vid, q)
        if st.get('phase') not in ('extracting', 'downloading', 'merging'):
            _dl_start(vid, q)
            st = _dl_state(vid, q)
        return jsonify({
            'status': 'preparing',
            'phase': st.get('phase', 'extracting'),
            'bytes': int(st.get('bytes') or 0),
            'total': int(st.get('total') or 0),
            'error': st.get('error', ''),
        }), 202
    if _dl_state(vid, q).get('phase') != 'done':
        _dl_update(vid, q, phase='done', bytes=os.path.getsize(cp),
                   total=os.path.getsize(cp), error='')
    resp = send_file(cp, mimetype='video/mp4', conditional=True, as_attachment=True)
    try:
        resp.headers['Content-Disposition'] = f'attachment; filename="{vid}_{q}p.mp4"'
        resp.headers['Accept-Ranges'] = 'bytes'
    except Exception:
        pass
    return resp
# === /MYPLAY_DOWNLOAD_V2 ===


'''


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--file", default=SERVER_PY)
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--no-backup", action="store_true")
    args = ap.parse_args()

    path = args.file
    if not os.path.exists(path):
        print(f"❌ 파일이 없습니다: {path}")
        return 2
    src = open(path, encoding="utf-8").read()

    if MARKER in src:
        print("ℹ️  이미 패치가 적용되어 있습니다. (변경 없음)")
        return 0

    start = src.find("@app.route('/media_download')")
    if start < 0:
        start = src.find('@app.route("/media_download")')
    end = src.find('@app.route("/media_merged"')
    if end < 0:
        end = src.find("@app.route('/media_merged'")
    if start < 0 or end < 0 or end <= start:
        print("❌ /media_download ~ /media_merged 구간을 찾지 못했습니다. server.py 구조를 확인하세요.")
        return 3

    patched = src[:start] + NEW_BLOCK + src[end:]

    print("── 변경 요약 ─────────────────────────────")
    print(f"  · 교체 구간: 문자 {start} ~ {end} (기존 /media_download 라우트)")
    print("  · 추가: /download_info, /download_prepare, /download_progress")
    print("  · 변경: /media_download → 병합 mp4 캐시 전송(Content-Length/Range), 미준비 시 202")
    print("──────────────────────────────────────────")

    if args.dry_run:
        old = src[start:end]
        print("── 기존 코드(앞 40줄) ──")
        print("\n".join(old.splitlines()[:40]))
        print("── 새 코드(앞 40줄) ──")
        print("\n".join(NEW_BLOCK.splitlines()[:40]))
        print("(--dry-run 이라 파일은 쓰지 않았습니다)")
        return 0

    if not args.no_backup:
        stamp = datetime.datetime.now().strftime("%Y%m%d_%H%M%S")
        bak = f"{path}.bak_download_{stamp}"
        shutil.copyfile(path, bak)
        print(f"✅ 백업: {bak}")

    tmp = path + ".patched"
    open(tmp, "w", encoding="utf-8").write(patched)
    try:
        py_compile.compile(tmp, doraise=True)
    except Exception as e:
        print(f"❌ 문법 검증 실패 — 적용하지 않았습니다: {e}")
        os.remove(tmp)
        return 4
    os.replace(tmp, path)
    print(f"✅ 적용 완료: {path}")
    print("   다음: sudo systemctl restart myapi")
    print("   확인: curl -s '<서버>/download_info?v=영상ID&q=720&token=<TOKEN>'")
    return 0


if __name__ == "__main__":
    sys.exit(main())
