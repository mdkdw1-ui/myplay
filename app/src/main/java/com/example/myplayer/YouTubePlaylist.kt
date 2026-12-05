package com.example.myplayer

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object YouTubePlaylist {

    private const val TAG = "YouTubePlaylist"
    private const val API_KEY = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8"
    private const val BROWSE = "https://www.youtube.com/youtubei/v1/browse"
    private const val NEXT = "https://www.youtube.com/youtubei/v1/next"

    data class PlaylistPage(
        val title: String,
        val videos: List<VideoItem>,
        val continuation: String?
    )

    private fun context(): JSONObject = JSONObject().apply {
        put("client", JSONObject().apply {
            put("clientName", "WEB")
            put("clientVersion", "2.20240101.00.00")
            put("clientScreen", "WATCH")
            put("hl", "ko")
            put("gl", "KR")
            put("userAgent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                "AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/120.0.0.0 Safari/537.36")
        })
    }

    /**
     * 믹스 재생목록(RD…) 조회.
     * VL 바이오브는 "볼 수 없는 재생목록 유형"을 내려주므로 watch next 엔드포인트를 쓴다.
     * 시작 영상(videoId)이 필요하다.
     */
    suspend fun fetchMix(videoId: String, playlistId: String): PlaylistPage = withContext(Dispatchers.IO) {
        val videos = mutableListOf<VideoItem>()
        var title = ""
        try {
            val body = JSONObject().apply {
                put("context", context())
                put("videoId", videoId)
                put("playlistId", playlistId)
            }
            val response = post(NEXT, body.toString())
            if (response != null) {
                val json = JSONObject(response)
                val mixTitle: Any? = json.optJSONObject("contents")
                    ?.optJSONObject("twoColumnWatchNextResults")
                    ?.optJSONObject("playlist")?.optJSONObject("playlist")
                    ?.opt("title")
                title = when (mixTitle) {
                    is String -> mixTitle
                    is JSONObject -> extractText(mixTitle)
                    else -> ""
                }
                collectPanel(json, videos)
            }
        } catch (e: Exception) { Log.e(TAG, "mix err: ${e.message}", e) }
        PlaylistPage(title, videos, null)
    }

    suspend fun fetch(playlistId: String): PlaylistPage = withContext(Dispatchers.IO) {
        val videos = mutableListOf<VideoItem>()
        var title = ""
        var cont: String? = null
        try {
            val body = JSONObject().apply {
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "WEB")
                        put("clientVersion", "2.20240101.00.00")
                        put("clientScreen", "WATCH")
                        put("hl", "ko")
                        put("gl", "KR")
                        put("userAgent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                            "AppleWebKit/537.36 (KHTML, like Gecko) " +
                            "Chrome/120.0.0.0 Safari/537.36")
                    })
                })
                put("browseId", "VL$playlistId")
            }
            val response = post(BROWSE, body.toString())
            if (response != null) {
                val json = JSONObject(response)
                title = json.optJSONObject("metadata")
                    ?.optJSONObject("playlistMetadataRenderer")
                    ?.optString("title") ?: ""
                collect(json, videos)
                cont = findContinuation(json)
            }
        } catch (e: Exception) { Log.e(TAG, "err: ${e.message}", e) }
        PlaylistPage(title, videos, cont)
    }

    suspend fun fetchMore(continuation: String): PlaylistPage = withContext(Dispatchers.IO) {
        val videos = mutableListOf<VideoItem>()
        var cont: String? = null
        try {
            val body = JSONObject().apply {
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "WEB")
                        put("clientVersion", "2.20240101.00.00")
                        put("clientScreen", "WATCH")
                        put("hl", "ko")
                        put("gl", "KR")
                        put("userAgent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                            "AppleWebKit/537.36 (KHTML, like Gecko) " +
                            "Chrome/120.0.0.0 Safari/537.36")
                    })
                })
                put("continuation", continuation)
            }
            val response = post(BROWSE, body.toString())
                ?: return@withContext PlaylistPage("", emptyList(), null)
            val json = JSONObject(response)
            collect(json, videos)
            cont = findContinuation(json)
        } catch (e: Exception) { }
        PlaylistPage("", videos, cont)
    }

    private fun post(urlStr: String, bodyStr: String): String? {
        val fullUrl = "$urlStr?key=$API_KEY&prettyPrint=false"
        // ★ IPv4 강제
        val conn = try {
            val parsedUrl = java.net.URL(fullUrl)
            val host = parsedUrl.host
            val port = if (parsedUrl.port > 0) parsedUrl.port
                       else if (parsedUrl.protocol == "https") 443 else 80
            val ipv4 = java.net.InetAddress.getAllByName(host)
                .filterIsInstance<java.net.Inet4Address>()
                .firstOrNull()
            if (ipv4 != null) {
                val newUrl = java.net.URL(parsedUrl.protocol, ipv4.hostAddress, port, parsedUrl.file)
                val c = newUrl.openConnection() as HttpURLConnection
                c.setRequestProperty("Host", host)
                c
            } else {
                java.net.URL(fullUrl).openConnection() as HttpURLConnection
            }
        } catch (e: Exception) {
            java.net.URL(fullUrl).openConnection() as HttpURLConnection
        }
            CookieUtil.apply(conn)
        conn.requestMethod = "POST"
        conn.setRequestProperty("Content-Type", "application/json")
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
        conn.setRequestProperty("Accept-Language", "ko-KR,ko;q=0.9")
        conn.setRequestProperty("Origin", "https://www.youtube.com")
        conn.doOutput = true
        conn.connectTimeout = 15000
        conn.readTimeout = 15000
        conn.outputStream.use { it.write(bodyStr.toByteArray()) }
        if (conn.responseCode !in 200..299) return null
        return conn.inputStream.bufferedReader().use(BufferedReader::readText)
    }

    private fun collect(node: Any?, out: MutableList<VideoItem>) {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("playlistVideoRenderer")?.let { pvr ->
                    parsePlaylistVideo(pvr)?.let { v -> out.add(v) }
                }
                // 2025년 이후 재생목록 화면은 lockupViewModel로 내려온다
                node.optJSONObject("lockupViewModel")?.let { lv ->
                    parseLockupVideo(lv)?.let { v ->
                        if (out.none { it.videoId == v.videoId }) out.add(v)
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val k = keys.next()
                    if (k == "playlistVideoRenderer") continue
                    collect(node.opt(k), out)
                }
            }
            is JSONArray -> for (i in 0 until node.length()) collect(node.opt(i), out)
        }
    }

    /** 믹스 재생목록 패널(playlistPanelVideoRenderer) 수집 */
    private fun collectPanel(node: Any?, out: MutableList<VideoItem>) {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("playlistPanelVideoRenderer")?.let { p ->
                    val videoId = p.optString("videoId", "")
                    if (videoId.isNotBlank() && out.none { it.videoId == videoId }) {
                        val title = extractText(p.optJSONObject("title"))
                        val channel = extractText(p.optJSONObject("shortBylineText"))
                            .ifBlank { extractText(p.optJSONObject("longBylineText")) }
                        val thumb = p.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                            ?.let { it.optJSONObject(it.length() - 1)?.optString("url", "") }
                            ?.takeIf { it.isNotBlank() }
                            ?: "https://i.ytimg.com/vi/$videoId/mqdefault.jpg"
                        val duration = extractText(p.optJSONObject("lengthText"))
                        out.add(VideoItem(videoId, title, channel, thumb, duration, "", ""))
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) collectPanel(node.opt(keys.next()), out)
            }
            is JSONArray -> for (i in 0 until node.length()) collectPanel(node.opt(i), out)
        }
    }

    /** 재생목록 화면의 lockupViewModel(영상) 파싱 */
    private fun parseLockupVideo(lv: JSONObject): VideoItem? {
        val videoId = lv.optString("contentId", "")
        if (videoId.length != 11) return null
        if (lv.optString("contentType", "").contains("PLAYLIST")) return null
        val meta = lv.optJSONObject("metadata")?.optJSONObject("lockupMetadataViewModel")
        val title = meta?.optJSONObject("title")?.optString("content", "") ?: ""
        val parts = metadataParts(meta?.optJSONObject("metadata")
            ?.optJSONObject("contentMetadataViewModel")
            ?.optJSONArray("metadataRows"))
        val channel = parts.getOrNull(0) ?: ""
        val viewCount = parts.getOrNull(1) ?: ""
        val uploadDate = parts.getOrNull(2) ?: ""
        val thumbView = lv.optJSONObject("contentImage")?.optJSONObject("thumbnailViewModel")
        val duration = thumbView?.optJSONArray("overlays")
            ?.optJSONObject(0)
            ?.optJSONObject("thumbnailBottomOverlayViewModel")
            ?.optJSONArray("badges")?.optJSONObject(0)
            ?.optJSONObject("thumbnailBadgeViewModel")?.optString("text", "") ?: ""
        val thumbnail = thumbView?.optJSONObject("image")?.optJSONArray("sources")
            ?.let { it.optJSONObject(it.length() - 1)?.optString("url", "") }
            ?.takeIf { it.isNotBlank() }
            ?: "https://i.ytimg.com/vi/$videoId/mqdefault.jpg"
        return VideoItem(videoId, title, channel, thumbnail, duration, viewCount, uploadDate)
    }

    /** metadataRows의 모든 metadataParts 텍스트를 순서대로 평탄화 ([채널, 조회수, 업로드일] 형태) */
    private fun metadataParts(rows: JSONArray?): List<String> {
        val out = mutableListOf<String>()
        if (rows == null) return out
        for (i in 0 until rows.length()) {
            val parts = rows.optJSONObject(i)?.optJSONArray("metadataParts") ?: continue
            for (j in 0 until parts.length()) {
                val text = parts.optJSONObject(j)?.optJSONObject("text")
                    ?.optString("content", "") ?: ""
                if (text.isNotBlank()) out.add(text)
            }
        }
        return out
    }

    private fun extractText(obj: JSONObject?): String {
        if (obj == null) return ""
        val simple = obj.optString("simpleText")
        if (simple.isNotBlank()) return simple
        return obj.optJSONArray("runs")?.optJSONObject(0)?.optString("text") ?: ""
    }

    private fun parsePlaylistVideo(v: JSONObject): VideoItem? {
        val videoId = v.optString("videoId").takeIf { it.isNotEmpty() } ?: return null
        val title = v.optJSONObject("title")?.optJSONArray("runs")
            ?.optJSONObject(0)?.optString("text") ?: ""
        val channel = v.optJSONObject("shortBylineText")?.optJSONArray("runs")
            ?.optJSONObject(0)?.optString("text") ?: ""
        val thumbnail = v.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
            ?.let { it.optJSONObject(it.length() - 1)?.optString("url") }
            ?: "https://i.ytimg.com/vi/$videoId/mqdefault.jpg"
        val duration = v.optJSONObject("lengthText")?.optString("simpleText") ?: ""
        return VideoItem(videoId, title, channel, thumbnail, duration, "", "")
    }

    private fun findContinuation(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("continuationItemRenderer")?.let { cir ->
                    val token = cir.optJSONObject("continuationEndpoint")
                        ?.optJSONObject("continuationCommand")?.optString("token")
                    if (!token.isNullOrEmpty()) return token
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val r = findContinuation(node.opt(keys.next()))
                    if (r != null) return r
                }
            }
            is JSONArray -> for (i in 0 until node.length()) {
                val r = findContinuation(node.opt(i))
                if (r != null) return r
            }
        }
        return null
    }

    fun extractPlaylistId(url: String): String? {
        val m = Regex("[?&]list=([A-Za-z0-9_-]+)").find(url)
        return m?.groupValues?.get(1)
    }
}
