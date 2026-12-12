package com.example.myplayer

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL

object InnerTubeExtractor {

    private const val TAG = "InnerTube"
    private const val API_KEY = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8"
    private const val PLAYER_ENDPOINT = "https://www.youtube.com/youtubei/v1/player"
    private const val VISITOR_ENDPOINT = "https://www.youtube.com/youtubei/v1/visitor_id?prettyPrint=false"
    private const val IOS_UA = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X)"

    @Volatile private var cachedVisitorData: String = ""
    @Volatile private var cachedVisitorAt: Long = 0L

    private fun flog(msg: String) {
        Log.d(TAG, msg)
        try {
            val f = java.io.File(MyApp.instance.filesDir, "audio_diag.log")
            if (f.exists() && f.length() > 500_000) f.writeText("")
            val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
            f.appendText("[$ts] [IT] $msg\n")
        } catch (_: Exception) {}
    }

    data class StreamData(
        val audioUrl: String?,
        val audioBitrate: Int,
        val audioItag: Int,
        val muxedUrl: String?,
        val muxedItag: Int,
        val title: String,
        val channel: String,
        val durationMs: Long,
        val debug: String
    ) {
        val hasAny: Boolean
            get() = audioUrl != null || muxedUrl != null
    }

    private data class ClientInfo(
        val name: String,
        val version: String,
        val userAgent: String,
        val clientNameHeader: String,
        val keyless: Boolean = false,
        val skipCookies: Boolean = false
    )

    private val CLIENTS = listOf(
        ClientInfo(
            name = "IOS",
            version = "20.10.4",
            userAgent = IOS_UA,
            clientNameHeader = "5",
            keyless = true,
            skipCookies = true
        ),
        ClientInfo(
            name = "ANDROID_VR",
            version = "1.62.27",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.62.27 (Linux; U; Android 12; en_US; Quest 3; Build/SQ3A.220605.009.A1) gzip",
            clientNameHeader = "28",
            keyless = true,
            skipCookies = true
        )
    )

    private fun getVisitorData(): String {
        val now = System.currentTimeMillis()
        if (cachedVisitorData.isNotBlank() && (now - cachedVisitorAt) < 30 * 60 * 1000L) {
            return cachedVisitorData
        }
        try {
            val conn = URL(VISITOR_ENDPOINT).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.connectTimeout = 2500
            conn.readTimeout = 3000
            conn.doOutput = true
            val payload = "{\"context\":{\"client\":{\"clientName\":\"WEB\",\"clientVersion\":\"2.20250101.00.00\"}}}"
            conn.outputStream.use { it.write(payload.toByteArray()) }
            if (conn.responseCode in 200..299) {
                val txt = conn.inputStream.bufferedReader().use(BufferedReader::readText)
                val vd = JSONObject(txt).optJSONObject("responseContext")?.optString("visitorData", "") ?: ""
                if (vd.isNotBlank()) {
                    cachedVisitorData = vd
                    cachedVisitorAt = System.currentTimeMillis()
                    return vd
                }
            }
        } catch (_: Exception) {}
        return try {
            YouTubeVisitorData.load(MyApp.instance)
        } catch (_: Exception) {
            ""
        }
    }

    suspend fun extract(videoId: String): StreamData = withContext(Dispatchers.IO) {
        flog("C1 InnerTube.extract IO 진입: $videoId")
        val sb = StringBuilder()
        for ((idx, client) in CLIENTS.withIndex()) {
            sb.append("try client[$idx]: ${client.name}\n")
            val result = tryClient(videoId, client, sb)
            if (result != null && result.hasAny) {
                flog("OK ${client.name} itag=${result.audioItag} $videoId")
                return@withContext result
            }
        }
        StreamData(
            audioUrl = null, audioBitrate = 0, audioItag = 0,
            muxedUrl = null, muxedItag = 0,
            title = "", channel = "", durationMs = 0,
            debug = sb.toString()
        )
    }

    private fun tryClient(videoId: String, client: ClientInfo, sb: StringBuilder): StreamData? {
        return try {
            val vd = getVisitorData()
            val clientContext = JSONObject().apply {
                put("clientName", client.name)
                put("clientVersion", client.version)
                put("hl", "ko")
                put("gl", "KR")
                if (client.name == "IOS") {
                    put("deviceMake", "Apple")
                    put("deviceModel", "iPhone16,2")
                    put("osName", "iPhone")
                    put("osVersion", "18.3.2.22D82")
                }
                if (vd.isNotBlank()) {
                    put("visitorData", vd)
                }
            }
            val body = JSONObject().apply {
                put("context", JSONObject().apply { put("client", clientContext) })
                put("videoId", videoId)
                put("contentCheckOk", true)
                put("racyCheckOk", true)
            }
            val fullUrl = if (client.keyless) "$PLAYER_ENDPOINT?prettyPrint=false" else "$PLAYER_ENDPOINT?key=$API_KEY&prettyPrint=false"
            val conn = URL(fullUrl).openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("User-Agent", client.userAgent)
            conn.setRequestProperty("Accept-Language", "ko-KR,ko;q=0.9")
            conn.setRequestProperty("X-YouTube-Client-Name", client.clientNameHeader)
            conn.setRequestProperty("X-YouTube-Client-Version", client.version)
            if (vd.isNotBlank()) {
                conn.setRequestProperty("X-Goog-Visitor-Id", vd)
            }
            if (!client.skipCookies) {
                try { CookieUtil.apply(conn) } catch (_: Exception) {}
                conn.setRequestProperty("User-Agent", client.userAgent)
            }
            conn.doOutput = true
            conn.connectTimeout = 2500
            conn.readTimeout = 4000
            conn.outputStream.use { it.write(body.toString().toByteArray()) }

            val code = conn.responseCode
            sb.append("  HTTP $code\n")
            if (code !in 200..299) return null
            val response = conn.inputStream.bufferedReader().use(BufferedReader::readText)
            val json = JSONObject(response)
            val playability = json.optJSONObject("playabilityStatus")
            val status = playability?.optString("status") ?: "?"
            sb.append("  status: $status\n")
            if (status != "OK") {
                sb.append("  reason: ${playability?.optString("reason")?.take(80)}\n")
                if (status == "LOGIN_REQUIRED") cachedVisitorAt = 0L
                return null
            }

            val videoDetails = json.optJSONObject("videoDetails")
            val title = videoDetails?.optString("title") ?: ""
            val channel = videoDetails?.optString("author") ?: ""
            val durationMs = (videoDetails?.optLong("lengthSeconds", 0) ?: 0) * 1000
            val streaming = json.optJSONObject("streamingData") ?: return null

            var bestAudioUrl: String? = null
            var bestAudioBitrate = 0
            var bestAudioItag = 0
            var itag140Url: String? = null
            var itag140Bitrate = 0
            var bestMuxedUrl: String? = null
            var bestMuxedItag = 0

            streaming.optJSONArray("formats")?.let { formats ->
                for (i in 0 until formats.length()) {
                    val f = formats.getJSONObject(i)
                    val mime = f.optString("mimeType", "")
                    val u = f.optString("url", "")
                    if (u.isBlank() || u.contains(".m3u8")) continue
                    if (mime.startsWith("video/") && bestMuxedUrl == null) {
                        bestMuxedUrl = u
                        bestMuxedItag = f.optInt("itag", 0)
                    }
                }
            }

            streaming.optJSONArray("adaptiveFormats")?.let { adaptive ->
                for (i in 0 until adaptive.length()) {
                    val f = adaptive.getJSONObject(i)
                    val mime = f.optString("mimeType", "")
                    val u = f.optString("url", "")
                    if (u.isBlank() || u.contains(".m3u8")) continue
                    if (mime.startsWith("audio/")) {
                        val itag = f.optInt("itag", 0)
                        val br = f.optInt("bitrate", 0)
                        if (itag == 140) {
                            itag140Url = u
                            itag140Bitrate = br
                        }
                        if (br > bestAudioBitrate) {
                            bestAudioBitrate = br
                            bestAudioUrl = u
                            bestAudioItag = itag
                        }
                    }
                }
            }

            if (itag140Url != null) {
                bestAudioUrl = itag140Url
                bestAudioBitrate = itag140Bitrate
                bestAudioItag = 140
            } else if (bestAudioUrl == null && bestMuxedUrl != null) {
                bestAudioUrl = bestMuxedUrl
                bestAudioItag = bestMuxedItag
            }

            StreamData(
                audioUrl = bestAudioUrl,
                audioBitrate = bestAudioBitrate,
                audioItag = bestAudioItag,
                muxedUrl = bestMuxedUrl,
                muxedItag = bestMuxedItag,
                title = title,
                channel = channel,
                durationMs = durationMs,
                debug = sb.toString()
            )
        } catch (e: Exception) {
            sb.append("  err: ${e.javaClass.simpleName}: ${e.message?.take(100)}\n")
            null
        }
    }
}
