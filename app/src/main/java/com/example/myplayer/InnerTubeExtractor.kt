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
    private const val UA_IOS =
        "com.google.ios.youtube/21.03.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X)"
    private const val UA_MWEB =
        "Mozilla/5.0 (Linux; Android 14; SM-S918N) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/133.0.0.0 Mobile Safari/537.36"

    /** 1MB 403 캡을 확인하는 지점 (1.5MiB) */
    private const val CAP_PROBE_OFFSET = 1572864L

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
        val debug: String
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
    private val CLIENTS = listOf(
        ClientInfo("ANDROID_VR", "1.62.27", UA_VR, "28", keyless = true),
        ClientInfo("ANDROID", "20.10.38", UA_ANDROID, "3"),
        ClientInfo("IOS", "21.03.4", UA_IOS, "5", keyless = true),
        ClientInfo("MWEB", "2.20250101.00.00", UA_MWEB, "2")
    )

    private fun emptyStream(debug: String, client: String = "-") = StreamData(
        audioUrl = null, audioBitrate = 0, audioItag = 0,
        muxedUrl = null, muxedItag = 0, muxedHeight = 0,
        videoStreams = emptyList(), title = "", channel = "", durationMs = 0,
        client = client, debug = debug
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
    private fun probeRange(url: String, range: String, ua: String): Int {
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
            c.connectTimeout = 1500
            c.readTimeout = 2000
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
    suspend fun validateStream(url: String, ua: String): Pair<Boolean, String> = coroutineScope {
        val head = async(Dispatchers.IO) { probeRange(url, "bytes=0-1", ua) }
        val deep = async(Dispatchers.IO) {
            probeRange(url, "bytes=$CAP_PROBE_OFFSET-${CAP_PROBE_OFFSET + 1}", ua)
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
     */
    suspend fun extract(videoId: String, budgetMs: Long = 4000L): StreamData =
        withContext(Dispatchers.IO) {
            val t0 = System.currentTimeMillis()
            val sb = StringBuilder()
            val deadline = t0 + budgetMs
            for (client in CLIENTS) {
                if (deadline - System.currentTimeMillis() < 500L) {
                    sb.append("budget out before ${client.name}\n")
                    break
                }
                val d = tryClient(videoId, client, sb) ?: continue
                if (d.debug.startsWith("HARD_FAIL:")) {
                    sb.append("hard fail ${d.debug} (${client.name})\n")
                    return@withContext emptyStream(sb.toString(), client.name)
                }
                if (!d.hasAny) continue
                val probeUrl = d.audioUrl ?: d.muxedUrl
                if (probeUrl.isNullOrBlank()) continue
                // muxed만 있으면 그 URL로 검증
                val chk = validateStream(probeUrl, client.ua)
                sb.append("validate ${client.name}: ${chk.second}\n")
                if (chk.first) {
                    val ms = System.currentTimeMillis() - t0
                    flog("OK phone ${client.name} itag=${d.audioItag} ${ms}ms $videoId")
                    sb.append("phone OK ${client.name} in ${ms}ms\n")
                    return@withContext d.copy(debug = sb.toString())
                }
                sb.append("✗ ${client.name} URL 무효 → 다음 클라이언트\n")
            }
            flog("FAIL phone $videoId :: ${sb.toString().take(400)}")
            emptyStream(sb.toString())
        }

    private fun tryClient(videoId: String, client: ClientInfo, sb: StringBuilder): StreamData? {
        sb.append("--- ${client.name} ---\n")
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
            val visitor = if (client.name == "ANDROID_VR") "" else getVisitorData()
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
            conn.setRequestProperty("Origin", "https://www.youtube.com")
            conn.setRequestProperty("X-YouTube-Client-Name", client.nameHeader)
            conn.setRequestProperty("X-YouTube-Client-Version", client.version)
            if (visitor.isNotBlank()) conn.setRequestProperty("X-Goog-Visitor-Id", visitor)
            conn.connectTimeout = 1300
            conn.readTimeout = 2200
            conn.doOutput = true
            conn.outputStream.use { it.write(body.toString().toByteArray()) }

            val code = conn.responseCode
            sb.append("  HTTP $code\n")
            if (code !in 200..299) return null
            val response = conn.inputStream.bufferedReader().use(BufferedReader::readText)
            val json = JSONObject(response)

            val playability = json.optJSONObject("playabilityStatus")
            val status = playability?.optString("status") ?: "?"
            if (status != "OK") {
                val reason = playability?.optString("reason") ?: ""
                sb.append("  status=$status ${reason.take(60)}\n")
                val botFlag = status == "LOGIN_REQUIRED" &&
                    (reason.contains("봇") || reason.lowercase().contains("bot"))
                if (botFlag) {
                    return emptyStream("HARD_FAIL:$status", client.name)
                }
                return null
            }

            val videoDetails = json.optJSONObject("videoDetails")
            val title = videoDetails?.optString("title") ?: ""
            val channel = videoDetails?.optString("author") ?: ""
            val durationMs = (videoDetails?.optLong("lengthSeconds", 0L) ?: 0L) * 1000L

            val streaming = json.optJSONObject("streamingData") ?: run {
                sb.append("  no streamingData\n")
                return null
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

            sb.append("  audio itag=$audioItag br=$audioBitrate / muxed itag=$muxedItag ${muxedHeight}p\n")
            StreamData(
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
                debug = sb.toString()
            )
        } catch (e: Exception) {
            sb.append("  err: ${e.javaClass.simpleName}: ${e.message?.take(100)}\n")
            null
        }
    }
}
