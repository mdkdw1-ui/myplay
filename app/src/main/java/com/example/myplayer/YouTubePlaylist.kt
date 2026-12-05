package com.example.myplayer

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

object YouTubePlaylist {

    private const val TAG = "YouTubePlaylist"
    private const val API_KEY = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8"
    private const val BROWSE = "https://www.youtube.com/youtubei/v1/browse"
    private const val NEXT = "https://www.youtube.com/youtubei/v1/next"
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    data class PlaylistPage(
        val title: String,
        val videos: List<VideoItem>,
        val continuation: String?,
        /** 불러오지 못한 이유 (정상이면 null) */
        val error: String? = null
    )

    /**
     * ★ 요청은 OkHttp로 보낸다.
     * 과거에는 "IPv4 강제"를 위해 접속 URL의 호스트를 IP 주소로 바꾸고 Host 헤더만
     * www.youtube.com 으로 넣었는데, TLS SNI 까지 IP로 나가면서 Google이 자체서명
     * 인증서를 내려주고 인증서 검증에서 실패해 모든 요청이 예외로 끝났다
     * (→ 재생목록 화면이 늘 0개). IPv4 우선은 MyApp 에서
     * java.net.preferIPv4Stack=true 로 이미 전역 설정되어 있다.
     */
    private val http: OkHttpClient by lazy {
        try {
            MyApp.sharedHttpClient
        } catch (e: Exception) {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build()
        }
    }

    private fun context(): JSONObject = JSONObject().apply {
        put("client", JSONObject().apply {
            put("clientName", "WEB")
            put("clientVersion", "2.20240101.00.00")
            put("clientScreen", "WATCH")
            put("hl", "ko")
            put("gl", "KR")
            put("userAgent", UA)
        })
    }

    /**
     * 믹스 재생목록(RD…) 조회.
     * VL 바이오브는 "볼 수 없는 재생목록 유형"을 내려주므로 watch next 엔드포인트를 쓴다.
     * 시작 영상(videoId)이 없어도 playlistId 만으로 패널이 내려온다.
     */
    suspend fun fetchMix(videoId: String, playlistId: String): PlaylistPage = withContext(Dispatchers.IO) {
        val pid = normalizePlaylistId(playlistId)
        if (pid.isBlank()) return@withContext PlaylistPage("", emptyList(), null, "재생목록 주소가 비어 있습니다")

        val page = loadMix(videoId, pid)
        if (page.videos.isNotEmpty()) return@withContext page

        // 시작 영상이 잘못된 경우를 대비해 영상 없이 한 번 더
        if (videoId.isNotBlank()) {
            val withoutSeed = loadMix("", pid)
            if (withoutSeed.videos.isNotEmpty()) return@withContext withoutSeed
        }
        page.copy(error = page.error ?: "믹스 재생목록을 불러오지 못했습니다")
    }

    suspend fun fetch(playlistId: String): PlaylistPage = withContext(Dispatchers.IO) {
        val pid = normalizePlaylistId(playlistId)
        if (pid.isBlank()) {
            return@withContext PlaylistPage("", emptyList(), null, "재생목록 주소가 비어 있습니다")
        }

        // ① 믹스(RD…)는 VL browse 가 "볼 수 없는 재생목록 유형"을 주므로 next 패널로
        if (pid.startsWith("RD")) {
            val mix = loadMix("", pid)
            if (mix.videos.isNotEmpty()) return@withContext mix
        }

        // ② 일반 재생목록 browse
        val page = browsePage(pid)
        if (page.videos.isNotEmpty()) return@withContext page

        // ③ 마지막 폴백: Piped 재생목록 API
        val piped = pipedPage(pid)
        if (piped.videos.isNotEmpty()) return@withContext piped

        page.copy(
            title = page.title.ifBlank { piped.title },
            error = page.error ?: "재생목록을 불러오지 못했습니다"
        )
    }

    suspend fun fetchMore(continuation: String): PlaylistPage = withContext(Dispatchers.IO) {
        val videos = mutableListOf<VideoItem>()
        var cont: String? = null
        var error: String? = null
        try {
            val body = JSONObject().apply {
                put("context", context())
                put("continuation", continuation)
            }
            val response = post(BROWSE, body.toString())
            if (response == null) {
                error = "네트워크 오류"
            } else {
                val json = JSONObject(response)
                collect(json, videos)
                cont = findContinuation(json)
            }
        } catch (e: Exception) {
            Log.e(TAG, "more err: ${e.message}")
            error = e.message
        }
        PlaylistPage("", videos, cont, error)
    }

    /** 재생목록 화면 (browseId = VL + 재생목록 ID) */
    private fun browsePage(pid: String): PlaylistPage {
        val videos = mutableListOf<VideoItem>()
        var title = ""
        var cont: String? = null
        var error: String? = null
        try {
            val body = JSONObject().apply {
                put("context", context())
                put("browseId", "VL$pid")
            }
            val response = post(BROWSE, body.toString())
            if (response == null) {
                error = "네트워크 오류입니다. 잠시 후 다시 시도해 주세요"
            } else {
                val json = JSONObject(response)
                title = json.optJSONObject("metadata")
                    ?.optJSONObject("playlistMetadataRenderer")
                    ?.optString("title") ?: ""
                error = alertText(json)
                collect(json, videos)
                cont = findContinuation(json)
            }
        } catch (e: Exception) {
            Log.e(TAG, "browse err: ${e.message}", e)
            error = e.message
        }
        Log.d(TAG, "browse $pid → ${videos.size}개 (err=$error)")
        return PlaylistPage(title, videos, cont, if (videos.isEmpty()) error else null)
    }

    /** 믹스 재생목록 (youtubei/v1/next 패널) */
    private fun loadMix(videoId: String, pid: String): PlaylistPage {
        val videos = mutableListOf<VideoItem>()
        var title = ""
        var error: String? = null
        try {
            val body = JSONObject().apply {
                put("context", context())
                if (videoId.isNotBlank()) put("videoId", videoId)
                put("playlistId", pid)
            }
            val response = post(NEXT, body.toString())
            if (response == null) {
                error = "네트워크 오류입니다. 잠시 후 다시 시도해 주세요"
            } else {
                val json = JSONObject(response)
                title = mixTitle(json)
                error = alertText(json)
                collectPanel(json, videos)
            }
        } catch (e: Exception) {
            Log.e(TAG, "mix err: ${e.message}", e)
            error = e.message
        }
        Log.d(TAG, "mix $pid → ${videos.size}개 (err=$error)")
        return PlaylistPage(title, videos, null, if (videos.isEmpty()) error else null)
    }

    /** Piped 재생목록 API 폴백 (YouTube 응답이 비었을 때) */
    private suspend fun pipedPage(pid: String): PlaylistPage {
        val instances = try {
            ServerHealthChecker.getAlivePiped(MyApp.instance)
        } catch (e: Exception) {
            YouTubeApiHelper.PIPED
        }
        for (inst in instances) {
            // ★ Piped 는 제3자 서버이므로 YouTube 쿠키/인증은 보내지 않는다
            val text = getRaw("$inst/playlists/$pid") ?: continue
            try {
                val obj = JSONObject(text)
                val arr = obj.optJSONArray("relatedStreams") ?: continue
                val out = mutableListOf<VideoItem>()
                for (i in 0 until arr.length()) {
                    val v = arr.optJSONObject(i) ?: continue
                    val u = v.optString("url", "")
                    val id = u.substringAfter("/watch?v=", "").substringBefore("&")
                    if (id.isBlank()) continue
                    out.add(VideoItem(
                        videoId = id,
                        title = v.optString("title", ""),
                        channel = v.optString("uploaderName", ""),
                        thumbnail = YouTubeApiHelper.normalizeThumb(v.optString("thumbnail", ""), id),
                        duration = YouTubeApiHelper.fmtSec(v.optInt("duration", 0)),
                        uploadDate = v.optString("uploadedDate", "")
                    ))
                }
                if (out.isNotEmpty()) {
                    Log.d(TAG, "piped $pid → ${out.size}개 ($inst)")
                    return PlaylistPage(obj.optString("name", ""), out, null)
                }
            } catch (e: Exception) {
                Log.d(TAG, "piped parse err: ${e.message}")
            }
        }
        return PlaylistPage("", emptyList(), null, null)
    }

    private fun post(urlStr: String, bodyStr: String): String? {
        val url = "$urlStr?key=$API_KEY&prettyPrint=false"
        return try {
            val builder = Request.Builder()
                .url(url)
                .post(bodyStr.toRequestBody("application/json".toMediaType()))
                .header("Content-Type", "application/json")
                .header("Origin", "https://www.youtube.com")
                .header("Referer", "https://www.youtube.com/")
            CookieUtil.apply(builder)
            http.newCall(builder.build()).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    Log.e(TAG, "HTTP ${resp.code} $urlStr ${text.take(200)}")
                    return null
                }
                text
            }
        } catch (e: Exception) {
            Log.e(TAG, "post err ($urlStr): ${e.message}")
            null
        }
    }

    private fun getRaw(urlStr: String): String? {
        return try {
            val builder = Request.Builder()
                .url(urlStr)
                .get()
                .header("User-Agent", UA)
                .header("Accept", "application/json")
            http.newCall(builder.build()).execute().use { resp ->
                if (!resp.isSuccessful) null else resp.body?.string()
            }
        } catch (e: Exception) {
            Log.d(TAG, "get err: ${e.message}")
            null
        }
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

    /** 믹스 재생목록 제목 (twoColumnWatchNextResults.playlist.playlist.title) */
    private fun mixTitle(json: JSONObject): String {
        val node: Any? = json.optJSONObject("contents")
            ?.optJSONObject("twoColumnWatchNextResults")
            ?.optJSONObject("playlist")?.optJSONObject("playlist")
            ?.opt("title")
        return when (node) {
            is String -> node
            is JSONObject -> extractText(node)
            else -> ""
        }
    }

    /** 응답의 alertRenderer(ERROR) 문구 — 예: "볼 수 없는 재생목록 유형입니다." */
    private fun alertText(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("alertRenderer")?.let { alert ->
                    val text = alert.optJSONObject("text")
                    val msg = extractText(text)
                    if (msg.isNotBlank()) return msg
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    val r = alertText(node.opt(keys.next()))
                    if (r != null) return r
                }
            }
            is JSONArray -> for (i in 0 until node.length()) {
                val r = alertText(node.opt(i))
                if (r != null) return r
            }
        }
        return null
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

    /**
     * 재생목록 ID 정규화 — "VLPL…", 앞뒤 공백, "…list=PL…" 형태의 URL 를 모두 받아 준다.
     * (VL 이 두 번 붙어 "VLVLPL…" 이 되는 사고를 막는다)
     */
    fun normalizePlaylistId(raw: String): String {
        var id = raw.trim()
        if (id.contains("list=")) extractPlaylistId(id)?.let { id = it }
        id = id.substringAfterLast("/").substringAfter("browseId=")
        while (id.startsWith("VL")) id = id.removePrefix("VL")
        id = id.substringBefore("&").substringBefore("?").trim()
        return id
    }

    fun extractPlaylistId(url: String): String? {
        val m = Regex("[?&]list=([A-Za-z0-9_-]+)").find(url)
        return m?.groupValues?.get(1)
    }
}
