#!/usr/bin/env bash
set -euo pipefail
cd ~/myplayer
PKG=app/src/main/java/com/example/myplayer
STAMP=$(date +%Y%m%d_%H%M%S)
mkdir -p "_backup_app_fast_$STAMP"
for f in PlaybackService.kt PlaybackWarmup.kt PlayModeChooser.kt SearchActivity.kt AudioPlayerActivity.kt; do
  [ -f "$PKG/$f" ] && cp "$PKG/$f" "_backup_app_fast_$STAMP/$f"
done

python3 - <<'PY'
from pathlib import Path
import re
pkg = Path('app/src/main/java/com/example/myplayer')

# 1) PlaybackWarmup: dl=0 / dl=1 분리
p = pkg / 'PlaybackWarmup.kt'
s = p.read_text(encoding='utf-8')
if 'dl: Int' not in s:
    s = s.replace('requestServerWarm(id)', 'requestServerWarm(id, dl = 0)')
    parts = s.rsplit('requestServerWarm(id, dl = 0)', 1)
    assert len(parts) == 2, 'cancelAndWarmNow requestServerWarm not found'
    s = 'requestServerWarm(id, dl = 1)'.join(parts)
    s = s.replace('private fun requestServerWarm(id: String)', 'private fun requestServerWarm(id: String, dl: Int = 0)')
    s = re.sub(r'(/warm\?v=\$id&token=[^"\s]+)', r'\1&dl=$dl', s)
    p.write_text(s, encoding='utf-8')
    print('PlaybackWarmup dl split applied')

# 2) PlayModeChooser: show / showHomeVideo 선제 dl=0 warm + openAudio에서 dl=1 전환
p = pkg / 'PlayModeChooser.kt'
if p.exists():
    s = p.read_text(encoding='utf-8')
    if 'PlaybackWarmup.cancelAndWarmNow' not in s:
        s = s.replace(
            '    fun show(ctx: Context, video: VideoItem) {',
            '    fun show(ctx: Context, video: VideoItem) {\n        PlaybackWarmup.warm(video.videoId)',
            1,
        )
        s = s.replace(
            '    fun showHomeVideo(ctx: Context, video: HomeVideo) {',
            '    fun showHomeVideo(ctx: Context, video: HomeVideo) {\n        PlaybackWarmup.warm(video.videoId)',
            1,
        )
        s = s.replace(
            '    private fun openAudio(ctx: Context, video: VideoItem) {\n        PlaybackWarmup.warm(video.videoId)',
            '    private fun openAudio(ctx: Context, video: VideoItem) {\n        PlaybackWarmup.cancelAndWarmNow(video.videoId)',
            1,
        )
        p.write_text(s, encoding='utf-8')
        print('PlayModeChooser prewarm applied')

# 3) SearchActivity: 상위 3곡 선제 warm (dl=0)
p = pkg / 'SearchActivity.kt'
if p.exists():
    s = p.read_text(encoding='utf-8')
    if 'PlaybackWarmup.warm' not in s and '            adapter.submit(page.videos)' in s:
        s = s.replace(
            '            adapter.submit(page.videos)',
            '            adapter.submit(page.videos)\n            page.videos.take(3).forEach { PlaybackWarmup.warm(it.videoId) }',
            1,
        )
        p.write_text(s, encoding='utf-8')
        print('SearchActivity prewarm applied')

# 4) PlaybackService: ConnectionPool 추가 + 195행(okHttpClient) 및 1178행(companion 안전 참조) 연결
p = pkg / 'PlaybackService.kt'
s = p.read_text(encoding='utf-8')
changed = False
if 'ConnectionPool(10, 5, java.util.concurrent.TimeUnit.MINUTES)' not in s:
    old_conn = '        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)'
    assert old_conn in s, 'connectTimeout anchor not found'
    s = s.replace(
        old_conn,
        '        .connectionPool(okhttp3.ConnectionPool(10, 5, java.util.concurrent.TimeUnit.MINUTES))\n'
        '        .retryOnConnectionFailure(true)\n'
        '        .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)',
        1,
    )
    changed = True

old_195 = 'val httpDataSourceFactory = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(okhttp3.OkHttpClient())'
if old_195 in s:
    s = s.replace(old_195, 'val httpDataSourceFactory = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(okHttpClient)', 1)
    changed = True

old_1178 = 'val dataSourceFactory = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(okhttp3.OkHttpClient())'
if old_1178 in s:
    s = s.replace(old_1178, 'val dataSourceFactory = androidx.media3.datasource.okhttp.OkHttpDataSource.Factory(instance?.okHttpClient ?: okhttp3.OkHttpClient())', 1)
    changed = True

if changed:
    p.write_text(s, encoding='utf-8')
    print('PlaybackService ConnectionPool + okHttpClient wiring applied')
PY

git diff --stat
