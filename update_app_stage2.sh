#!/usr/bin/env bash
set -euo pipefail
cd ~/myplayer
PKG=app/src/main/java/com/example/myplayer
STAMP=$(date +%Y%m%d_%H%M%S)
mkdir -p "_backup_app_s2_$STAMP"
for f in PlaybackService.kt PlaybackWarmup.kt PlayModeChooser.kt SearchActivity.kt AudioPlayerActivity.kt; do
  [ -f "$PKG/$f" ] && cp "$PKG/$f" "_backup_app_s2_$STAMP/$f"
done

python3 - <<'PY'
from pathlib import Path
import re
pkg = Path('app/src/main/java/com/example/myplayer')

# 1) Stage1 보정: PlayModeChooser
pm_path = pkg / 'PlayModeChooser.kt'
if pm_path.exists():
    pm = pm_path.read_text(encoding='utf-8')
    if 'PlaybackWarmup.cancelAndWarmNow' not in pm:
        pm, _ = re.compile(r'^([ \t]+)(fun show\(ctx: Context, video: VideoItem\) \{)$', re.M).subn(
            r'\1\2\n\1    PlaybackWarmup.warm(video.videoId)', pm, count=1)
        pm, _ = re.compile(r'^([ \t]+)(fun showHomeVideo\(ctx: Context, video: HomeVideo\) \{)$', re.M).subn(
            r'\1\2\n\1    PlaybackWarmup.warm(video.videoId)', pm, count=1)
        pm, _ = re.compile(
            r'^([ \t]+)(private fun openAudio\(ctx: Context, video: VideoItem\) \{\n)\1([ \t]+)PlaybackWarmup\.warm\(video\.videoId\)',
            re.M).subn(r'\1\2\1\3PlaybackWarmup.cancelAndWarmNow(video.videoId)', pm, count=1)
        pm_path.write_text(pm, encoding='utf-8')
        print('PlayModeChooser prewarm applied')

# 2) Stage1 보정: SearchActivity
sa_path = pkg / 'SearchActivity.kt'
if sa_path.exists():
    sa = sa_path.read_text(encoding='utf-8')
    if 'PlaybackWarmup.warm' not in sa:
        sa, n_sa = re.compile(r'^([ \t]+)(adapter\.submit\(page\.videos\))$', re.M).subn(
            r'\1\2\n\1page.videos.take(3).forEach { PlaybackWarmup.warm(it.videoId) }', sa, count=1)
        if n_sa == 1:
            sa_path.write_text(sa, encoding='utf-8')
            print('SearchActivity prewarm applied')

# 3) PlaybackService: ConnectionPool + okHttpClient 연결 + @androidx.annotation.OptIn + LoadControl + SimpleCache
ps_path = pkg / 'PlaybackService.kt'
ps = ps_path.read_text(encoding='utf-8')

if 'ConnectionPool(' not in ps:
    ps, n_cp = re.compile(r'^([ \t]+)(\.connectTimeout\(15, java\.util\.concurrent\.TimeUnit\.SECONDS\))$', re.M).subn(
        r'\1.connectionPool(okhttp3.ConnectionPool(10, 5, java.util.concurrent.TimeUnit.MINUTES))\n'
        r'\1.retryOnConnectionFailure(true)\n'
        r'\1.connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)', ps, count=1)
    if n_cp == 1:
        print('PlaybackService ConnectionPool applied')

if 'OkHttpDataSource.Factory(okHttpClient)' not in ps:
    ps = ps.replace('OkHttpDataSource.Factory(okhttp3.OkHttpClient())', 'OkHttpDataSource.Factory(okHttpClient)', 1)
    print('PlaybackService line 195 wired')

if 'instance?.okHttpClient' not in ps:
    ps = ps.replace('OkHttpDataSource.Factory(okhttp3.OkHttpClient())', 'OkHttpDataSource.Factory(instance?.okHttpClient ?: okhttp3.OkHttpClient())', 1)
    print('PlaybackService line 1178 wired')

if '@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)' not in ps:
    ps, n_opt = re.compile(r'^class PlaybackService : MediaSessionService\(\) \{$', re.M).subn(
        '@androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)\nclass PlaybackService : MediaSessionService() {', ps, count=1)
    if n_opt == 1:
        print('PlaybackService @androidx.annotation.OptIn applied')

pat_lc = re.compile(r'(2_000,[^\n]*\n[ \t]*60_000,[^\n]*\n[ \t]*)100(,[^\n]*\n[ \t]*)1_000')
ps, n_lc = pat_lc.subn(r'\g<1>50\g<2>500', ps, count=1)
print('LoadControl 50ms/500ms applied' if n_lc == 1 else 'LoadControl target not found; skipped')

if 'getOrCreateCache' not in ps:
    pat_comp = re.compile(r'^([ \t]+)(companion object \{)$', re.M)
    helper = (
        r'\1\2\n'
        r'\1    @Volatile private var mediaCache: androidx.media3.datasource.cache.SimpleCache? = null\n'
        r'\1    @Volatile private var cacheDbProvider: androidx.media3.database.StandaloneDatabaseProvider? = null\n'
        r'\1    fun getOrCreateCache(context: Context): androidx.media3.datasource.cache.SimpleCache {\n'
        r'\1        return mediaCache ?: synchronized(this) {\n'
        r'\1            mediaCache ?: run {\n'
        r'\1                val dir = java.io.File(context.cacheDir, "media_audio_cache")\n'
        r'\1                val evictor = androidx.media3.datasource.cache.LeastRecentlyUsedCacheEvictor(150L * 1024L * 1024L)\n'
        r'\1                val db = cacheDbProvider ?: androidx.media3.database.StandaloneDatabaseProvider(context.applicationContext).also { cacheDbProvider = it }\n'
        r'\1                androidx.media3.datasource.cache.SimpleCache(dir, evictor, db).also { mediaCache = it }\n'
        r'\1            }\n'
        r'\1        }\n'
        r'\1    }'
    )
    ps, n_ch = pat_comp.subn(helper, ps, count=1)
    assert n_ch == 1, 'companion object not found'
    print('SimpleCache helper added')

if 'CacheDataSource.Factory()' not in ps:
    pat_ds = re.compile(r'^([ \t]+)(val dataSourceFactory = androidx\.media3\.datasource\.DefaultDataSource\.Factory\(this, httpDataSourceFactory\))$', re.M)
    rep_ds = (
        r'\1val stableCacheKeyFactory = androidx.media3.datasource.cache.CacheKeyFactory { dataSpec ->\n'
        r'\1    val uri = dataSpec.uri\n'
        r'\1    val v = uri.getQueryParameter("v")\n'
        r'\1    if (uri.path?.startsWith("/media") == true && !v.isNullOrBlank()) "${uri.path}?v=$v" else uri.toString()\n'
        r'\1}\n'
        r'\1val cacheDataSourceFactory = androidx.media3.datasource.cache.CacheDataSource.Factory()\n'
        r'\1    .setCache(getOrCreateCache(applicationContext))\n'
        r'\1    .setUpstreamDataSourceFactory(httpDataSourceFactory)\n'
        r'\1    .setCacheKeyFactory(stableCacheKeyFactory)\n'
        r'\1    .setFlags(androidx.media3.datasource.cache.CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)\n'
        r'\1val dataSourceFactory = androidx.media3.datasource.DefaultDataSource.Factory(this, cacheDataSourceFactory)'
    )
    ps, n_ds = pat_ds.subn(rep_ds, ps, count=1)
    assert n_ds == 1, 'dataSourceFactory anchor not found'
    print('SimpleCache 150MB applied')

ps_path.write_text(ps, encoding='utf-8')

# 4) AudioPlayerActivity: 버퍼링 가드 + 프리페치 상한
ap_path = pkg / 'AudioPlayerActivity.kt'
ap = ap_path.read_text(encoding='utf-8')
changed = False
if 'Player.STATE_BUFFERING' not in ap:
    pat_rm = re.compile(r'^([ \t]+)(val item = mc\.currentMediaItem \?: return@runOnUiThread)$', re.M)
    rep_rm = (
        r'\1if (mc.playbackState == androidx.media3.common.Player.STATE_BUFFERING) {\n'
        r'\1    android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({\n'
        r'\1        if (!isFinishing && !isDestroyed) refreshMediaMetadata()\n'
        r'\1    }, 800)\n'
        r'\1    return@runOnUiThread\n'
        r'\1}\n'
        r'\1\2'
    )
    ap, n_rm = pat_rm.subn(rep_rm, ap, count=1)
    if n_rm == 1:
        changed = True
        print('AudioPlayerActivity buffering guard applied')

if 'if (prefetchedStreams.size >= 5) return@async null' in ap:
    ap = ap.replace('if (prefetchedStreams.size >= 5) return@async null', 'if (prefetchedStreams.size >= 15) return@async null', 1)
    changed = True
    print('AudioPlayerActivity prefetch limit 5 -> 15 applied')

if changed:
    ap_path.write_text(ap, encoding='utf-8')
PY

git diff --stat
