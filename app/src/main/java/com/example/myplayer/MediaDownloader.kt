package com.example.myplayer

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.concurrent.TimeUnit

/**
 * 다운로드 전담. 재생(PlayerActivity → PlaybackService)과 같은 서버 엔드포인트를 쓴다.
 *
 * 경로 선택
 *  1) 새 서버 패치(`/download_info` + `/media_download?...&merge=1`): 영상+음성이
 *     이미 합쳐진 mp4를 한 번에 받는다. (가장 빠름)
 *  2) 360p: `/media_merged` — 서버가 ffmpeg로 합쳐 주는 mp4 한 파일.
 *  3) 그 외 화질: `/media_video_only` + `/media_audio_only`를 받아 기기에서
 *     [VideoMuxer]로 합친다. 두 응답 모두 Content-Length가 있어 진행률이 실제로 움직인다.
 */
object MediaDownloader {

    private const val TAG = "MediaDownloader"
    private const val MIN_BYTES = 80_000L

    enum class Phase { PREPARING, VIDEO, AUDIO, MUXING, SAVING }

    data class State(
        val phase: Phase,
        val percent: Int,          // -1 = 진행률 미상(불확정 바)
        val bytes: Long = 0,
        val total: Long = -1
    )

    sealed class Outcome {
        data class Ok(val file: File, val note: String = "") : Outcome()
        data class Failed(val message: String) : Outcome()
    }

    private class StreamResult(
        val ok: Boolean,
        val bytes: Long = 0,
        val total: Long = -1,
        val code: Int = -1,
        val error: String = ""
    )

    fun dir(ctx: Context): File = AppDownloader.dir(ctx)

    private fun base(): String = ServerConfig.get().trim().removeSuffix("/")

    private fun token(): String? = try {
        MyApp.instance.getSharedPreferences("server_auth", Context.MODE_PRIVATE)
            .getString("jwt", null)?.takeIf { it.isNotBlank() }
    } catch (_: Exception) {
        null
    }

    // 서버는 요청을 받은 뒤 yt-dlp 추출(봇 우회·PO 토큰)에 30~60초를 쓸 수 있고
    // 그동안 바이트가 하나도 오지 않는다. 읽기 타임아웃을 넉넉히 준다.
    private val http: OkHttpClient by lazy {
        MyApp.sharedHttpClient.newBuilder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(300, TimeUnit.SECONDS)
            .writeTimeout(60, TimeUnit.SECONDS)
            .retryOnConnectionFailure(true)
            .build()
    }

    /** 진행률 폴링용 (짧은 타임아웃) */
    private val pollHttp: OkHttpClient by lazy {
        MyApp.sharedHttpClient.newBuilder()
            .connectTimeout(5, TimeUnit.SECONDS)
            .readTimeout(5, TimeUnit.SECONDS)
            .build()
    }

    private fun client(): OkHttpClient = http

    // ──────────────────────────────────────────────
    // 영상(음성 포함) 다운로드
    // ──────────────────────────────────────────────
    suspend fun downloadVideo(
        ctx: Context,
        videoId: String,
        quality: String,
        onState: (State) -> Unit
    ): Outcome = withContext(Dispatchers.IO) {
        if (base().isBlank()) {
            return@withContext Outcome.Failed("서버 주소가 설정되지 않았습니다 (설정 → 서버 주소)")
        }
        val tok = token() ?: return@withContext Outcome.Failed("서버 로그인이 필요합니다 (설정 → 서버 연결)")

        val d = dir(ctx)
        val q = quality.ifBlank { "720" }
        onState(State(Phase.PREPARING, -1))

        // 1) 서버가 병합 다운로드를 지원하면 단일 스트림으로 받는다.
        val mergedUrls = probeMergedUrls(videoId, q)
        // 서버 준비(0~45%) → 파일 전송(45~98%) 로 나눠 진행률이 이어지게 한다.
        if (mergedUrls != null && prepareOnServer(videoId, q) { pct ->
                onState(State(Phase.PREPARING, if (pct < 0) -1 else pct * 45 / 100))
            }) {
            val finalFile = File(d, "$videoId.mp4")
            val tmp = File(d, "$videoId.merged.part")
            try {
                var r = streamToFile(
                    url = mergedUrls,
                    tok = tok,
                    dest = tmp,
                    phase = Phase.VIDEO,
                    pctFrom = 45,
                    pctTo = 98,
                    onState = onState
                )
                var retry = 0
                while (!r.ok && r.code == 202 && retry < 20 && currentCoroutineContext().isActive) {
                    retry++
                    kotlinx.coroutines.delay(1500)
                    r = streamToFile(
                        url = mergedUrls,
                        tok = tok,
                        dest = tmp,
                        phase = Phase.VIDEO,
                        pctFrom = 45,
                        pctTo = 98,
                        onState = onState
                    )
                }
                if (r.ok) {
                    val p = VideoMuxer.probe(tmp)
                    val good = tmp.length() >= MIN_BYTES && (p == null || (p.hasVideo && p.hasAudio))
                    if (good) {
                        onState(State(Phase.SAVING, 100, r.bytes, r.total))
                        if (finalFile.exists()) finalFile.delete()
                        if (tmp.renameTo(finalFile)) {
                            return@withContext Outcome.Ok(finalFile, "")
                        }
                    }
                    Log.w(TAG, "병합 스트림 검증 실패 (size=${tmp.length()}, probe=$p)")
                    tmp.delete()
                } else {
                    Log.w(TAG, "병합 스트림 실패 code=${r.code} ${r.error}")
                    tmp.delete()
                    if (r.code == 401 || r.code == 403) {
                        return@withContext Outcome.Failed("서버 인증이 만료되었습니다 (설정에서 다시 연결해 주세요)")
                    }
                }
            } finally {
                if (tmp.exists()) tmp.delete()
            }
        }

        // 2) 360p는 서버가 합쳐 주는 /media_merged 한 파일로.
        if (q == "360") {
            onState(State(Phase.PREPARING, -1))
            val finalFile = File(d, "$videoId.mp4")
            val tmp = File(d, "$videoId.merged360.part")
            val r = streamToFile(
                url = "${base()}/media_merged?v=$videoId&token=$tok",
                tok = tok, dest = tmp, phase = Phase.VIDEO, pctFrom = 0, pctTo = 98, onState = onState
            )
            if (r.ok && tmp.length() >= MIN_BYTES) {
                val p = VideoMuxer.probe(tmp)
                if (p == null || (p.hasVideo && p.hasAudio)) {
                    onState(State(Phase.SAVING, 100, r.bytes, r.total))
                    if (finalFile.exists()) finalFile.delete()
                    if (tmp.renameTo(finalFile)) return@withContext Outcome.Ok(finalFile, "")
                } else {
                    Log.w(TAG, "/media_merged 트랙 부족: $p")
                }
            }
            tmp.delete()
        }

        // 3) 영상 + 음성을 따로 받아 기기에서 합친다.
        val vTmp = File(d, "$videoId.video.part")
        val aTmp = File(d, "$videoId.audio.part")
        try {
            val vr = streamToFile(
                url = "${base()}/media_video_only?v=$videoId&h=$q&token=$tok",
                tok = tok, dest = vTmp, phase = Phase.VIDEO, pctFrom = 0, pctTo = 60, onState = onState
            )
            if (!vr.ok || vTmp.length() < MIN_BYTES) {
                vTmp.delete()
                return@withContext Outcome.Failed(describe("영상 스트림", vr))
            }
            val ar = streamToFile(
                url = "${base()}/media_audio_only?v=$videoId&token=$tok",
                tok = tok, dest = aTmp, phase = Phase.AUDIO, pctFrom = 60, pctTo = 80, onState = onState
            )
            if (!ar.ok || aTmp.length() < MIN_BYTES) {
                aTmp.delete()
            } else {
                onState(State(Phase.MUXING, 80))
                val out = File(d, "$videoId.mp4")
                val merged = VideoMuxer.mux(vTmp, aTmp, out) { p ->
                    onState(State(Phase.MUXING, 80 + (p * 20 / 100)))
                }
                if (merged) {
                    onState(State(Phase.SAVING, 100))
                    // 서버 영상 캐시가 낮은 화질이면 실제 화질을 알려 준다.
                    val actualH = VideoMuxer.probe(out)?.height ?: 0
                    val wantH = q.toIntOrNull() ?: 0
                    val note = if (actualH in 1..2000 && wantH > 0 && actualH < wantH - 60)
                        "실제 ${actualH}p" else ""
                    return@withContext Outcome.Ok(out, note)
                }
                Log.w(TAG, "로컬 병합 실패 → 360p 병합본으로 폴백")
            }
        } finally {
            try { vTmp.delete() } catch (_: Exception) {}
            try { aTmp.delete() } catch (_: Exception) {}
        }

        // 4) 마지막 폴백: 서버 병합 360p
        onState(State(Phase.PREPARING, -1))
        val finalFile = File(d, "$videoId.mp4")
        val tmp = File(d, "$videoId.fallback.part")
        val r = streamToFile(
            url = "${base()}/media_merged?v=$videoId&token=$tok",
            tok = tok, dest = tmp, phase = Phase.VIDEO, pctFrom = 0, pctTo = 98, onState = onState
        )
        if (r.ok && tmp.length() >= MIN_BYTES) {
            onState(State(Phase.SAVING, 100, r.bytes, r.total))
            if (finalFile.exists()) finalFile.delete()
            if (tmp.renameTo(finalFile)) {
                return@withContext Outcome.Ok(finalFile, "360p로 저장했습니다 (원본 화질 병합 실패)")
            }
        }
        tmp.delete()
        Outcome.Failed(describe("다운로드", r))
    }

    // ──────────────────────────────────────────────
    // 음악만(m4a) 다운로드
    // ──────────────────────────────────────────────
    suspend fun downloadAudio(
        ctx: Context,
        videoId: String,
        onState: (State) -> Unit
    ): Outcome = withContext(Dispatchers.IO) {
        if (base().isBlank()) {
            return@withContext Outcome.Failed("서버 주소가 설정되지 않았습니다 (설정 → 서버 주소)")
        }
        val tok = token() ?: return@withContext Outcome.Failed("서버 로그인이 필요합니다 (설정 → 서버 연결)")
        onState(State(Phase.PREPARING, -1))
        val d = dir(ctx)
        val tmp = File(d, "$videoId.a.part")
        val r = streamToFile(
            url = "${base()}/media_audio_only?v=$videoId&token=$tok",
            tok = tok, dest = tmp, phase = Phase.VIDEO, pctFrom = 0, pctTo = 98, onState = onState
        )
        if (!r.ok || tmp.length() < MIN_BYTES) {
            tmp.delete()
            return@withContext Outcome.Failed(describe("음악 스트림", r))
        }
        onState(State(Phase.SAVING, 100, r.bytes, r.total))
        val out = File(d, "$videoId.m4a")
        if (out.exists()) out.delete()
        if (tmp.renameTo(out)) Outcome.Ok(out, "") else {
            tmp.delete()
            Outcome.Failed("파일 저장에 실패했습니다")
        }
    }

    // ──────────────────────────────────────────────
    // 내부
    // ──────────────────────────────────────────────

    /** 새 서버 패치가 있으면 병합 다운로드 URL을, 없으면 null. */
    private fun probeMergedUrls(videoId: String, quality: String): String? {
        val b = base()
        if (b.isBlank()) return null
        val tok = token() ?: return null
        return try {
            val req = Request.Builder()
                .url("$b/download_info?v=$videoId&q=$quality&token=$tok")
                .header("Authorization", "Bearer $tok")
                .get().build()
            client().newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) return null
                val body = resp.body?.string() ?: return null
                val json = JSONObject(body)
                if (json.optBoolean("merged_supported", false)) {
                    "$b/media_download?v=$videoId&q=$quality&merge=1&token=$tok"
                } else null
            }
        } catch (_: Exception) {
            null
        }
    }

    /**
     * 서버 패치(#2) 환경: 서버가 영상+음성을 미리 합쳐 두게 하고 진행률을 받는다.
     * 이미 준비돼 있으면 즉시 true.
     */
    private suspend fun prepareOnServer(
        videoId: String,
        quality: String,
        onPercent: (Int) -> Unit
    ): Boolean {
        val b = base()
        val tok = token() ?: return false
        try {
            val req = Request.Builder()
                .url("$b/download_prepare?v=$videoId&q=$quality&token=$tok")
                .header("Authorization", "Bearer $tok").get().build()
            pollHttp.newCall(req).execute().use { resp -> resp.body?.string() }
        } catch (_: Exception) {
            return false
        }
        val deadline = System.currentTimeMillis() + 15 * 60 * 1000L
        while (currentCoroutineContext().isActive) {
            var phase = ""
            var pct = -1
            try {
                val req = Request.Builder()
                    .url("$b/download_progress?v=$videoId&q=$quality&token=$tok")
                    .header("Authorization", "Bearer $tok").get().build()
                pollHttp.newCall(req).execute().use { resp ->
                        if (resp.isSuccessful) {
                            val json = JSONObject(resp.body?.string() ?: "{}")
                            phase = json.optString("phase", "")
                            pct = json.optInt("percent", -1)
                        }
                    }
            } catch (_: Exception) {
            }
            when (phase) {
                "done", "cached" -> {
                    onPercent(100)
                    return true
                }
                "error" -> return false
                "downloading", "merging", "extracting" -> onPercent(if (pct in 0..100) pct else -1)
                else -> onPercent(-1)
            }
            if (System.currentTimeMillis() > deadline) return false
            kotlinx.coroutines.delay(800)
        }
        return false
    }

    /**
     * url을 dest로 받는다. Content-Length가 있으면 pctFrom..pctTo 구간으로 환산해
     * 실제 %를 보고하고, 없으면 percent = -1(불확정)로 보고한다.
     */
    private suspend fun streamToFile(
        url: String,
        tok: String,
        dest: File,
        phase: Phase,
        pctFrom: Int,
        pctTo: Int,
        onState: (State) -> Unit
    ): StreamResult {
        if (!url.startsWith("http")) {
            return StreamResult(false, error = "서버 주소가 올바르지 않습니다")
        }
        var call: okhttp3.Call? = null
        var knownTotal = -1L
        var sum = 0L
        var lastErr = StreamResult(false, error = "다운로드 실패")
        try {
            if (dest.exists()) dest.delete()
            for (attempt in 1..3) {
                currentCoroutineContext().ensureActive()
                val resumeFrom = if (attempt > 1 && knownTotal > 0 && dest.exists() && dest.length() in 1 until knownTotal) {
                    dest.length()
                } else {
                    0L
                }
                if (resumeFrom == 0L && dest.exists()) dest.delete()
                val rb = Request.Builder()
                    .url(url)
                    .header("Authorization", "Bearer $tok")
                    .header("Accept-Encoding", "identity")
                if (resumeFrom > 0L) rb.header("Range", "bytes=$resumeFrom-")
                val c = client().newCall(rb.get().build())
                call = c

                val job = currentCoroutineContext()[Job]
                job?.invokeOnCompletion { cause -> if (cause != null) c.cancel() }

                try {
                    val resp = c.execute()
                    if (!resp.isSuccessful) {
                        val snippet = try {
                            resp.body?.string()?.take(200)?.replace("\n", " ") ?: ""
                        } catch (_: Exception) { "" }
                        val code = resp.code
                        resp.close()
                        if (code == 401 || code == 403 || code == 404 || attempt == 3) {
                            try { dest.delete() } catch (_: Exception) {}
                            return StreamResult(false, code = code, error = if (snippet.isBlank()) "HTTP $code" else "HTTP $code · $snippet")
                        }
                        lastErr = StreamResult(false, code = code, error = "HTTP $code")
                        kotlinx.coroutines.delay(1000L * attempt)
                        continue
                    }

                    val body = resp.body ?: run {
                        resp.close()
                        return StreamResult(false, error = "응답 본문 없음")
                    }
                    val isPartial = resp.code == 206 && resumeFrom > 0L
                    val respLen = body.contentLength()
                    val total = if (isPartial && knownTotal > 0L) knownTotal else if (!isPartial && respLen > 0L) respLen else knownTotal
                    if (total > 0L) knownTotal = total
                    val appendMode = isPartial
                    sum = if (appendMode) resumeFrom else 0L
                    val input: InputStream = body.byteStream()

                    val initPct = if (total > 0L) (pctFrom + (sum * (pctTo - pctFrom) / total)).toInt().coerceIn(pctFrom, pctTo) else pctFrom
                    onState(State(phase, initPct, sum, total))

                    var lastPct = Int.MIN_VALUE
                    var lastReport = 0L
                    FileOutputStream(dest, appendMode).use { out ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val read = input.read(buf)
                            if (read <= 0) break
                            out.write(buf, 0, read)
                            sum += read
                            val now = System.currentTimeMillis()
                            if (total > 0L) {
                                val pct = (pctFrom + (sum * (pctTo - pctFrom) / total)).toInt().coerceIn(pctFrom, pctTo)
                                if (pct != lastPct || now - lastReport > 500) {
                                    lastPct = pct
                                    lastReport = now
                                    onState(State(phase, pct, sum, total))
                                }
                            } else if (now - lastReport > 400) {
                                lastReport = now
                                onState(State(phase, -1, sum, -1))
                            }
                        }
                    }
                    try { input.close() } catch (_: Exception) {}
                    resp.close()
                    if (total > 0L && sum < total) {
                        lastErr = StreamResult(false, sum, total, error = "전송이 중간에 끊겼습니다 (${sum}/${total})")
                        if (attempt < 3) {
                            kotlinx.coroutines.delay(1000L * attempt)
                            continue
                        }
                        try { dest.delete() } catch (_: Exception) {}
                        return lastErr
                    }
                    if (sum < 1024) {
                        try { dest.delete() } catch (_: Exception) {}
                        return StreamResult(false, sum, total, error = "서버가 빈 응답을 보냈습니다")
                    }
                    return StreamResult(true, sum, total)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    lastErr = StreamResult(false, sum, knownTotal, error = e.javaClass.simpleName + ": " + (e.message ?: ""))
                    if (attempt < 3 && knownTotal > 0L && dest.exists() && dest.length() > 0L) {
                        Log.w(TAG, "stream retry $attempt ($sum/$knownTotal): ${e.message}")
                        kotlinx.coroutines.delay(1000L * attempt)
                        continue
                    }
                    throw e
                }
            }
            try { dest.delete() } catch (_: Exception) {}
            return lastErr
        } catch (e: kotlinx.coroutines.CancellationException) {
            try { dest.delete() } catch (_: Exception) {}
            throw e
        } catch (e: Exception) {
            try { dest.delete() } catch (_: Exception) {}
            Log.e(TAG, "stream err: ${e.message}", e)
            return StreamResult(false, error = e.javaClass.simpleName + ": " + (e.message ?: ""))
        }
    }
    private fun describe(what: String, r: StreamResult): String = when {
        r.code == 401 || r.code == 403 -> "서버 인증이 만료되었습니다 (설정에서 다시 연결해 주세요)"
        r.code == 502 || r.code == 503 -> "$what 실패: 서버가 유튜브 영상을 받아오지 못했습니다 (HTTP ${r.code})"
        r.code > 0 -> "$what 실패: HTTP ${r.code}"
        r.error.isNotBlank() -> "$what 실패: ${r.error}"
        else -> "$what 실패"
    }
}
