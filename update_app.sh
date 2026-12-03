#!/usr/bin/env bash
set -euo pipefail

PROJECT_DIR="${1:-$(pwd)}"
PKG_DIR="$PROJECT_DIR/app/src/main/java/com/example/myplayer"
[ -d "$PKG_DIR" ] || { echo "❌ 패키지 폴더를 찾을 수 없습니다: $PKG_DIR"; exit 1; }

STAMP="$(date +%Y%m%d_%H%M%S)"
BACKUP_DIR="$PROJECT_DIR/_backup_app_$STAMP"
mkdir -p "$BACKUP_DIR"

for f in PlaybackService.kt AudioPlayerActivity.kt PlaybackWarmup.kt; do
    [ -f "$PKG_DIR/$f" ] && cp "$PKG_DIR/$f" "$BACKUP_DIR/$f"
done

echo "📦 앱 백업 완료: $BACKUP_DIR"

python3 - "$PKG_DIR" <<'PYEOF'
import sys, pathlib, re

pkg = pathlib.Path(sys.argv[1])

# 1. PlaybackService.kt: okHttpClient 연결 + 45초 타임아웃
ps_path = pkg / "PlaybackService.kt"
ps = ps_path.read_text(encoding="utf-8")
changed = False

if ".readTimeout(35, java.util.concurrent.TimeUnit.SECONDS)" in ps:
    ps = ps.replace(
        ".readTimeout(35, java.util.concurrent.TimeUnit.SECONDS)",
        ".readTimeout(45, java.util.concurrent.TimeUnit.SECONDS)",
    )
    changed = True

if "OkHttpDataSource.Factory(okhttp3.OkHttpClient())" in ps:
    ps = ps.replace(
        "OkHttpDataSource.Factory(okhttp3.OkHttpClient())",
        "OkHttpDataSource.Factory(okHttpClient)",
    )
    changed = True

if changed:
    ps_path.write_text(ps, encoding="utf-8")
    print("✅ PlaybackService.kt 패치 완료")
else:
    print("ℹ️ PlaybackService.kt 이미 패치됨")

# 2. AudioPlayerActivity.kt: prefetchRadio5 GET → HEAD, 10→5곡, audio 전용 (4칸 들여쓰기 대응)
ap_path = pkg / "AudioPlayerActivity.kt"
ap = ap_path.read_text(encoding="utf-8")

m = re.search(
    r'(private fun prefetchRadio5\(videoIds: List<String>\).*?\n    \})',
    ap,
    re.S,
)

if m:
    fn = m.group(1)
    fn_new = fn
    fn_new = fn_new.replace("videoIds.take(10).forEach", "videoIds.take(5).forEach")
    fn_new = fn_new.replace(
        'for (ep in listOf("media_audio_only", "media_video_only")) {',
        'for (ep in listOf("media_audio_only")) {',
    )
    fn_new = fn_new.replace('conn.requestMethod = "GET"', 'conn.requestMethod = "HEAD"')
    fn_new = fn_new.replace("conn.connectTimeout = 3000", "conn.connectTimeout = 5000")
    fn_new = fn_new.replace("conn.readTimeout = 10000", "conn.readTimeout = 15000")

    if fn_new != fn:
        ap = ap[:m.start(1)] + fn_new + ap[m.end(1):]
        ap_path.write_text(ap, encoding="utf-8")
        print("✅ AudioPlayerActivity.kt prefetchRadio5 패치 완료")
    else:
        print("ℹ️ AudioPlayerActivity.kt 이미 패치됨")
else:
    print("⚠️ prefetchRadio5 함수를 찾지 못했습니다.")

# 3. PlaybackWarmup.kt: warm / cancelAndWarmNow 내부의 중복 extractLocalAudio(id) 호출 제거 + local: 통일
pw_path = pkg / "PlaybackWarmup.kt"
pw = pw_path.read_text(encoding="utf-8")
pw_new = pw

pw_new = pw_new.replace(
    'if (id.startsWith("local") || id.startsWith("localdownload")) return',
    'if (id.startsWith("local:") || id.startsWith("local:download:")) return',
)

pw_new = re.sub(
    r'(\n\s*requestServerWarm\(id\))\s*\n\s*extractLocalAudio\(id\)',
    r'\1',
    pw_new,
)

if pw_new != pw:
    pw_path.write_text(pw_new, encoding="utf-8")
    print("✅ PlaybackWarmup.kt 패치 완료")
else:
    print("ℹ️ PlaybackWarmup.kt 이미 패치됨")
PYEOF

echo "🎉 앱 패치 완료"

if [ -x "$PROJECT_DIR/gradlew" ]; then
    echo "🔍 빌드 검사: ./gradlew compileDebugKotlin"
    cd "$PROJECT_DIR"
    ./gradlew compileDebugKotlin
fi
