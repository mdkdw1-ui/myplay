package com.example.myplayer

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * 폰(사용자 기기) IP에서 YouTube InnerTube player API를 직접 호출해 googlevideo 스트림 URL을 얻는다.
 *
 * 2026-12-13 실측 기준:
 *  - ANDROID_VR / ANDROID / IOS 클라이언트가 audio itag 140(m4a)·251(opus)과 muxed itag 18을
 *    돌려주고, URL에 n(스로틀) 파라미터가 없으며 1MB 이후 Range 요청도 206으로 통과한다.
 *  - MWEB / TVHTML5 / TVHTML5_SIMPLY_EMBEDDED_PLAYER / WEB_REMIX / ANDROID_TESTSUITE는
 *    UNPLAYABLE 또는 ERROR(지원 종료) → 순위에서 제외.
 *  - 어제 iOS 비인증 추출이 1MB에서 403으로 막힌 원인을 피하려고
 *      (1) 로그인 쿠키를 섞지 않는다(클라이언트 신원과 세션 불일치 방지),
 *      (2) URL을 받은 뒤 0바이트와 1MB 이후 지점을 Range로 찔러 보고, 403이면 그 URL을 버리고
 *          다음 클라이언트로 넘어간다.
 *
 * 2026-12-13 v1.975 변경:
 *  - 한 클라이언트가 LOGIN_REQUIRED(봇 판정)를 받아도 즉시 포기하지 않고 다음 클라이언트
 *    (ANDROID → IOS)를 계속 시도한다. 모두 막혔을 때만 blocked=true로 돌려준다.
 *  - 클라이언트별 시도 결과를 한 줄 요약("ANDROID_VR=bot ANDROID=HTTP403 IOS=ok itag=140")으로
 *    남겨 [IT] 로그만 보고도 어디서 왜 막혔는지 알 수 있게 한다.
 *  - 네이티브 앱(VR/ANDROID/IOS)에는 Origin 헤더를 보내지 않는다(실제 앱도 보내지 않는다).
 *    Origin은 브라우저 클라이언트용이라 모바일 클라이언트 신원과 섞이면 봇 점수에 불리할 수 있다.
 *    ※ 이 환경(데이터센터 IP)은 현재 youtubei player가 IP 단위 403("Sorry...")이라
 *      헤더 유무별 봇 판정 차이를 실측하지 못했다. 그래서 '자연스러운 헤더' 쪽으로만 맞췄다.
 */
object InnerTubeExtractor {

    private const val TAG = "InnerTube"
    private const val API_KEY = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8"
    private const val PLAYER_ENDPOINT = "https://www.youtube.com/youtubei/v1/player"
    private const val VISITOR_ENDPOINT = "https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false"

    private const val UA_VR =
        "com.google.android.apps.youtube.vr.oculus/1.62.27 (Linux; U; Android 12; en_US; Quest 3; Build/SQ3A.220605.009.A1) gzip"
    private const val UA_ANDROID =
        "com.google.android.youtube/20.10.38 (Linux; U; Android 14; en_US) gzip"
    private const val UA_IOS_PRODUCER =
        "com.google.android.apps.youtube.producer/0.10 (iPhone16,2; U; CPU iOS 17_5_1 like Mac OS X; en_US)"
    private const val UA_IOS =
        "com.google.ios.youtube/21.03.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X)"
    private const val UA_MWEB =
        "Mozilla/5.0 (Linux; Android 14; SM-S918N) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"

    /** 1MB 403 캡을 확인하는 지점 (1.5MiB) */
    private const val CAP_PROBE_OFFSET = 1572864L

    /** player 요청 타임아웃 — 한 클라이언트가 오래 붙잡지 않게 짧게 (모바일망 지연은 감안) */
    private const val CONNECT_TIMEOUT_MS = 1100
    private const val READ_TIMEOUT_MS = 1900
    private const val PROBE_CONNECT_MS = 1100
    private const val PROBE_READ_MS = 1400

    @Volatile private var cachedVisitorData: String = ""
    @Volatile private var cachedVisitorAt: Long = 0L

    private fun flog(msg: String) {
        Log.d(TAG, msg)
        try {
            val f = java.io.File(MyApp.instance.filesDir, "audio_diag.log")
            if (f.exists() && f.length() > 500_000) f.writeText("")
            val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
                .format(java.util.Date())
            f.appendText("[$ts] [IT] $msg\n")
        } catch (_: Exception) {}
    }

    data class VideoStream(
        val url: String,
        val height: Int,
        val itag: Int,
        val isVideoOnly: Boolean
    )

    data class StreamData(
        val audioUrl: String?,
        val audioBitrate: Int,
        val audioItag: Int,
        val muxedUrl: String?,
        val muxedItag: Int,
        val muxedHeight: Int,
        val videoStreams: List<VideoStream>,
        val title: String,
        val channel: String,
        val durationMs: Long,
        val client: String,
        val debug: String,
        /** 모든 클라이언트가 봇 판정(LOGIN_REQUIRED)으로 막혔을 때만 true */
        val blocked: Boolean = false
    ) {
        val hasAny: Boolean
            get() = audioUrl != null || muxedUrl != null
    }

    private data class ClientInfo(
        val name: String,
        val version: String,
        val ua: String,
        val nameHeader: String,
        val keyless: Boolean = false
    )

    // 순위: 봇 판정에 가장 강하고 서명 해독이 필요 없는 순서
    // MWEB는 2026-12-13 실측에서 항상 UNPLAYABLE이라 사다리에서 뺐다(실패 시 시간만 쓴다).
    private val CLIENTS = listOf(
        ClientInfo("IOS_PRODUCER", "0.10", UA_IOS_PRODUCER, "92"),
        ClientInfo("ANDROID_VR", "1.62.27", UA_VR, "28", keyless = true),
        ClientInfo("ANDROID", "20.10.38", UA_ANDROID, "3"),
        ClientInfo("IOS", "21.03.4", UA_IOS, "5", keyless = true)
    )

    /** 클라이언트 한 번 시도 결과 — why는 로그용 짧은 사유 */
    private class Attempt(
        val data: StreamData?,
        val blocked: Boolean,
        val why: String
    )

    private fun emptyStream(debug: String, client: String = "-", blocked: Boolean = false) = StreamData(
        audioUrl = null, audioBitrate = 0, audioItag = 0,
        muxedUrl = null, muxedItag = 0, muxedHeight = 0,
        videoStreams = emptyList(), title = "", channel = "", durationMs = 0,
        client = client, debug = debug, blocked = blocked
    )

    // ── visitorData (봇 판정 완화용, 30분 캐시) ────────────────────────────
    private fun getVisitorData(): String {
        val now = System.currentTimeMillis()
        if (cachedVisitorData.isNotBlank() && (now - cachedVisitorAt) < 30 * 60 * 1000L) {
            return cachedVisitorData
        }
        try {
            val fromStore = YouTubeVisitorData.load(MyApp.instance)
            if (fromStore.isNotBlank()) {
                cachedVisitorData = fromStore
                cachedVisitorAt = now
                return fromStore
            }
        } catch (_: Exception) {}
        try {
            val conn = URL(VISITOR_ENDPOINT).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("User-Agent", UA_MWEB)
            conn.connectTimeout = 1200
            conn.readTimeout = 1800
            conn.doOutput = true
            val payload = "{\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\"2.20250101.00.00\"}}}"
            conn.outputStream.use { it.write(payload.toByteArray()) }
            if (conn.responseCode in 200..299) {
                val txt = conn.inputStream.bufferedReader().use(BufferedReader::readText)
                val vd = JSONObject(txt).optJSONObject("responseContext")
                    ?.optString("visitorData", "") ?: ""
                if (vd.isNotBlank()) {
                    cachedVisitorData = vd
                    cachedVisitorAt = System.currentTimeMillis()
                    return vd
                }
            }
        } catch (_: Exception) {}
        return ""
    }

    // ── 스트림 URL 유효성 (0바이트 + 1MB 이후 지점 동시 확인) ────────────────
    private fun probeRange(url: String, range: String, ua: String, budgetMs: Long = 3000L): Int {
        val c = try {
            URL(url).openConnection() as HttpURLConnection
        } catch (_: Exception) {
            return -1
        }
        return try {
            c.requestMethod = "GET"
            c.setRequestProperty("Range", range)
            c.setRequestProperty("User-Agent", ua)
            c.setRequestProperty("Accept-Encoding", "identity")
            c.connectTimeout = minOf(PROBE_CONNECT_MS.toLong(), budgetMs).coerceAtLeast(400L).toInt()
            c.readTimeout = minOf(PROBE_READ_MS.toLong(), budgetMs).coerceAtLeast(400L).toInt()
            c.instanceFollowRedirects = true
            c.responseCode
        } catch (_: Exception) {
            -1
        } finally {
            try { c.disconnect() } catch (_: Exception) {}
        }
    }

    /**
     * 직접 URL이 실제로 재생 가능한지 확인한다.
     *  - head: bytes=0-1 → 200/206
     *  - deep: 1.5MB 지점 → 206/200 (416은 파일이 그보다 짧다는 뜻이므로 정상)
     *  - 403이면 어제처럼 "1MB 캡" → 쓸 수 없는 URL
     */
    suspend fun validateStream(url: String, ua: String, budgetMs: Long = 3000L): Pair<Boolean, String> =
        coroutineScope {
            val head = async(Dispatchers.IO) { probeRange(url, "bytes=0-1", ua, budgetMs) }
            val deep = async(Dispatchers.IO) {
                probeRange(url, "bytes=$CAP_PROBE_OFFSET-${CAP_PROBE_OFFSET + 1}", ua, budgetMs)
            }
            val h = head.await()
            val d = deep.await()
            val okHead = h == 200 || h == 206
            val okDeep = d == 200 || d == 206 || d == 416
            val why = "head=$h deep1MB=$d"
            (okHead && okDeep) to why
        }

    /**
     * 폰 IP에서 직접 추출. budgetMs 안에서 클라이언트를 차례로 시도하고,
     * URL이 검증되면 즉시 돌려준다. 실패 시 debug에 이유가 담긴 빈 결과.
     *
     * ★ 봇 판정(LOGIN_REQUIRED)이 나온 클라이언트가 있어도 다음 클라이언트를 계속 시도한다.
     *   모든 클라이언트가 막혔을 때만 blocked=true.
     */
    suspend fun extract(videoId: String, budgetMs: Long = 3000L): StreamData =
        withContext(Dispatchers.IO) {
            val t0 = System.currentTimeMillis()
            val deadline = t0 + budgetMs
            val tokens = mutableListOf<String>()
            val detail = StringBuilder()
            var sawNonBlockedFailure = false

            for (client in CLIENTS) {
                val remaining = deadline - System.currentTimeMillis()
                if (remaining < 400L) {
                    tokens.add("${client.name}=budget")
                    sawNonBlockedFailure = true
                    detail.append("budget out before ${client.name} (${remaining}ms left)\n")
                    continue
                }
                val a = tryClient(videoId, client, remaining, detail)
                tokens.add("${client.name}=${a.why}")
                if (!a.blocked) sawNonBlockedFailure = true

                val d = a.data
                if (d == null || !d.hasAny) continue

                val probeUrl = d.audioUrl ?: d.muxedUrl
                if (probeUrl.isNullOrBlank()) continue
                val remainForProbe = deadline - System.currentTimeMillis()
                val chk = if (remainForProbe > 250L) {
                    validateStream(probeUrl, client.ua, minOf(remainForProbe, 2600L))
                } else {
                    false to "budget"
                }
                detail.append("validate ${client.name}: ${chk.second}\n")
                if (chk.first) {
                    val ms = System.currentTimeMillis() - t0
                    tokens[tokens.lastIndex] = "${client.name}=ok itag=${d.audioItag}"
                    val summary = tokens.joinToString(" ")
                    flog("OK phone ${client.name} itag=${d.audioItag} ${ms}ms $videoId")
                    return@withContext d.copy(
                        debug = "phone OK ${client.name} ${ms}ms | $summary\n" + detail.toString(),
                        blocked = false
                    )
                }
                // URL이 1MB에서 403이면 그 클라이언트는 버리고 다음으로
                tokens[tokens.lastIndex] = "${client.name}=urlcap(${chk.second})"
                sawNonBlockedFailure = true
                detail.append("✗ ${client.name} URL 무효 → 다음 클라이언트\n")
            }

            val summary = tokens.joinToString(" ")
            val allBlocked = tokens.isNotEmpty() && tokens.none { it.endsWith("=budget") } &&
                !sawNonBlockedFailure
            if (allBlocked) {
                flog("FAIL phone(전 클라이언트 봇 판정) $videoId :: $summary")
                emptyStream("BLOCKED all clients | $summary\n$detail", blocked = true)
            } else {
                flog("FAIL phone $videoId :: $summary")
                emptyStream("ALL_FAIL | $summary\n$detail")
            }
        }

    private fun tryClient(
        videoId: String,
        client: ClientInfo,
        remainingMs: Long,
        detail: StringBuilder
    ): Attempt {
        detail.append("--- ${client.name} ---\n")
        val connectMs = minOf(CONNECT_TIMEOUT_MS.toLong(), remainingMs).coerceAtLeast(400L).toInt()
        val readMs = minOf(READ_TIMEOUT_MS.toLong(), remainingMs).coerceAtLeast(400L).toInt()
        return try {
            val clientContext = JSONObject().apply {
                put("clientName", client.name)
                put("clientVersion", client.version)
                put("hl", "ko")
                put("gl", "KR")
                when (client.name) {
                    "ANDROID_VR" -> {
                        put("androidSdkVersion", 32)
                        put("osName", "Android")
                        put("osVersion", "12")
                        put("deviceMake", "Oculus")
                        put("deviceModel", "Quest 3")
                    }
                    "ANDROID" -> {
                        put("androidSdkVersion", 34)
                        put("osName", "Android")
                        put("osVersion", "14")
                        put("deviceMake", "samsung")
                        put("deviceModel", "SM-S918N")
                    }
                    "IOS_PRODUCER" -> {
                        put("osName", "iOS")
                        put("osVersion", "17.5.1.21F90")
                        put("deviceMake", "Apple")
                        put("deviceModel", "iPhone16,2")
                    }
                    "IOS" -> {
                        put("osName", "iPhone")
                        put("osVersion", "18.3.2.22D82")
                        put("deviceMake", "Apple")
                        put("deviceModel", "iPhone16,2")
                    }
                    else -> {
                        put("platform", "MOBILE")
                        put("clientFormFactor", "SMALL_FACTOR")
                    }
                }
            }

            // 쿠키는 일부러 넣지 않는다: 로그인 세션과 비인증 클라이언트 신원이 섞이면
            // googlevideo URL이 1MB에서 403이 되는 원인이 된다(2026-12-12 실패 사례).
            val visitor = if (client.name == "ANDROID_VR" || client.name == "IOS_PRODUCER") "" else getVisitorData()
            if (visitor.isNotBlank()) clientContext.put("visitorData", visitor)

            val body = JSONObject().apply {
                put("context", JSONObject().apply { put("client", clientContext) })
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
            }

            val fullUrl = if (client.keyless) {
                "$PLAYER_ENDPOINT?prettyPrint=false"
            } else {
                "$PLAYER_ENDPOINT?key=$API_KEY&prettyPrint=false"
            }
            val conn = URL(fullUrl).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("User-Agent", client.ua)
            conn.setRequestProperty("Accept-Language", "ko-KR,ko;q=0.9")
            // 네이티브 앱은 Origin을 보내지 않는다 (브라우저 클라이언트만 보냄)
            conn.setRequestProperty("X-YouTube-Client-Name", client.nameHeader)
            conn.setRequestProperty("X-YouTube-Client-Version", client.version)
            if (visitor.isNotBlank()) conn.setRequestProperty("X-Goog-Visitor-Id", visitor)
            conn.connectTimeout = connectMs
            conn.readTimeout = readMs
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toString().toByteArray()) }

            val code = conn.responseCode
            detail.append("  HTTP $code\n")
            if (code !in 200..299) return Attempt(null, false, "HTTP$code")
            val response = conn.inputStream.bufferedReader().use(BufferedReader::readText)
            val json = JSONObject(response)

            val playability = json.optJSONObject("playabilityStatus")
            val status = playability?.optString("status") ?: "?"
            if (status != "OK") {
                val reason = playability?.optString("reason") ?: ""
                detail.append("  status=$status ${reason.take(60)}\n")
                val botFlag = status == "LOGIN_REQUIRED" &&
                    (reason.contains("봇") || reason.lowercase().contains("bot"))
                if (botFlag) return Attempt(null, true, "bot")
                return Attempt(null, false, "st=$status".take(40))
            }

            val videoDetails = json.optJSONObject("videoDetails")
            val title = videoDetails?.optString("title") ?: ""
            val channel = videoDetails?.optString("author") ?: ""
            val durationMs = (videoDetails?.optLong("lengthSeconds", 0L) ?: 0L) * 1000L

            val streaming = json.optJSONObject("streamingData") ?: run {
                detail.append("  no streamingData\n")
                return Attempt(null, false, "noStream")
            }

            // ── 오디오: itag 140(m4a) 우선, 없으면 mp4a, 그다음 opus ──────
            var audioUrl: String? = null
            var audioItag = 0
            var audioBitrate = 0
            var bestMp4aUrl: String? = null
            var bestMp4aItag = 0
            var bestMp4aBitrate = 0
            var bestAnyUrl: String? = null
            var bestAnyItag = 0
            var bestAnyBitrate = 0

            streaming.optJSONArray("adaptiveFormats")?.let { adaptive ->
                for (i in 0 until adaptive.length()) {
                    val f = adaptive.optJSONObject(i) ?: continue
                    val mime = f.optString("mimeType", "")
                    if (!mime.startsWith("audio/")) continue
                    val u = f.optString("url", "")
                    if (u.isBlank() || u.contains(".m3u8")) continue
                    val itag = f.optInt("itag", 0)
                    val br = f.optInt("bitrate", 0)
                    if (itag == 140) {
                        audioUrl = u; audioItag = 140; audioBitrate = br
                    } else if (mime.contains("mp4a") && br > bestMp4aBitrate) {
                        bestMp4aUrl = u; bestMp4aItag = itag; bestMp4aBitrate = br
                    }
                    if (br > bestAnyBitrate) {
                        bestAnyUrl = u; bestAnyItag = itag; bestAnyBitrate = br
                    }
                }
            }
            if (audioUrl == null && bestMp4aUrl != null) {
                audioUrl = bestMp4aUrl; audioItag = bestMp4aItag; audioBitrate = bestMp4aBitrate
            }
            if (audioUrl == null && bestAnyUrl != null) {
                audioUrl = bestAnyUrl; audioItag = bestAnyItag; audioBitrate = bestAnyBitrate
            }

            // ── muxed(영상+음성): 즉시 재생용. itag 18 우선 ────────────────
            var muxedUrl: String? = null
            var muxedItag = 0
            var muxedHeight = 0
            streaming.optJSONArray("formats")?.let { formats ->
                for (i in 0 until formats.length()) {
                    val f = formats.optJSONObject(i) ?: continue
                    val mime = f.optString("mimeType", "")
                    if (!mime.startsWith("video/")) continue
                    val u = f.optString("url", "")
                    if (u.isBlank() || u.contains(".m3u8")) continue
                    val itag = f.optInt("itag", 0)
                    val h = f.optInt("height", 0)
                    if (itag == 18) {
                        muxedUrl = u; muxedItag = 18; muxedHeight = if (h > 0) h else 360
                    } else if (muxedUrl == null || h > muxedHeight) {
                        muxedUrl = u; muxedItag = itag; muxedHeight = h
                    }
                }
            }

            // ── video-only(화질 목록) ──────────────────────────────────
            val videos = mutableListOf<VideoStream>()
            streaming.optJSONArray("adaptiveFormats")?.let { adaptive ->
                for (i in 0 until adaptive.length()) {
                    val f = adaptive.optJSONObject(i) ?: continue
                    val mime = f.optString("mimeType", "")
                    if (!mime.startsWith("video/")) continue
                    val u = f.optString("url", "")
                    if (u.isBlank() || u.contains(".m3u8")) continue
                    val h = f.optInt("height", 0)
                    if (h <= 0) continue
                    videos.add(VideoStream(u, h, f.optInt("itag", 0), true))
                }
            }
            val muxedForList = muxedUrl
            if (muxedForList != null && muxedHeight > 0) {
                videos.add(VideoStream(muxedForList, muxedHeight, muxedItag, false))
            }

            if (audioUrl == null && muxedUrl != null) {
                audioUrl = muxedUrl
                audioItag = muxedItag
                audioBitrate = 0
            }

            detail.append("  audio itag=$audioItag br=$audioBitrate / muxed itag=$muxedItag ${muxedHeight}p\n")
            if (audioUrl == null && muxedUrl == null) {
                return Attempt(null, false, "noAudio")
            }
            Attempt(
                data = StreamData(
                    audioUrl = audioUrl,
                    audioBitrate = audioBitrate,
                    audioItag = audioItag,
                    muxedUrl = muxedUrl,
                    muxedItag = muxedItag,
                    muxedHeight = muxedHeight,
                    videoStreams = videos,
                    title = title,
                    channel = channel,
                    durationMs = durationMs,
                    client = client.name,
                    debug = "",
                    blocked = false
                ),
                blocked = false,
                why = "ok itag=$audioItag"
            )
        } catch (e: Exception) {
            detail.append("  err: ${e.javaClass.simpleName}: ${e.message?.take(100)}\n")
            Attempt(null, false, "err:${e.javaClass.simpleName}")
        }
    }
}
