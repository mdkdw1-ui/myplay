package com.example.myplayer

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class VideoItem(
    val videoId: String,
    val title: String,
    val channel: String,
    val thumbnail: String,
    val duration: String = "",
    val viewCount: String = "",
    val uploadDate: String = "",
    /** true면 검색 결과의 재생목록(커뮤니티 재생목록) 항목 */
    val isPlaylist: Boolean = false,
    /** 재생목록 항목일 때의 재생목록 ID (PL…, OLAK…, RD… 등) */
    val playlistId: String = "",
    /** 믹스 재생목록(RD…)을 불러올 때 필요한 시작 영상 ID */
    val playlistStartVideoId: String = ""
)

data class SearchPage(
    val videos: List<VideoItem>,
    val continuation: String?
)

/** 검색 필터 */
data class SearchFilter(
    val sort: SortBy = SortBy.RELEVANCE,
    val uploadDate: UploadDate = UploadDate.ALL,
    val duration: Duration = Duration.ALL,
    val type: Type = Type.ALL
) {
    /** 결과 유형: 전체(영상+재생목록) / 동영상 / 재생목록 */
    enum class Type(val label: String, val params: String) {
        ALL("전체", ""),
        VIDEO("동영상", "EgIQAQ%3D%3D"),
        PLAYLIST("재생목록", "EgIQAw%3D%3D")
    }

    enum class SortBy(val label: String, val params: String) {
        RELEVANCE("관련성", "EgIQAQ%3D%3D"),
        UPLOAD_DATE("업로드 날짜", "CAI%3D"),
        VIEW_COUNT("조회수", "CAM%3D"),
        RATING("평점", "CAE%3D")
    }

    enum class UploadDate(val label: String, val params: String) {
        ALL("전체", ""),
        HOUR("1시간 이내", "EgIIAQ%3D%3D"),
        TODAY("오늘", "EgIIAg%3D%3D"),
        WEEK("이번 주", "EgIIAw%3D%3D"),
        MONTH("이번 달", "EgIIBA%3D%3D"),
        YEAR("올해", "EgIIBQ%3D%3D")
    }

    enum class Duration(val label: String, val params: String) {
        ALL("전체", ""),
        SHORT("4분 이하", "EgIYAQ%3D%3D"),
        MEDIUM("4~20분", "EgIYAw%3D%3D"),
        LONG("20분 이상", "EgIYAg%3D%3D")
    }
}

object YouTubeSearch {

    private const val TAG = "YouTubeSearch"
    private const val API_KEY = "AIzaSyAO_FJ2SlqU8Q4STEHLGCilw_Y9_11qcW8"
    private const val ENDPOINT = "https://www.youtube.com/youtubei/v1/search"

    suspend fun search(query: String): List<VideoItem> = withContext(Dispatchers.IO) {
        val fromInvidious = YouTubeApiHelper.searchVideos(query)
        if (fromInvidious.isNotEmpty()) return@withContext fromInvidious
        // 폴백: 기존 NewPipe 구현 (이 경로는 영상만 필요로 하므로 동영상 유형으로 고정)
        try {
            searchPage(query, SearchFilter(type = SearchFilter.Type.VIDEO)).videos
                .filter { !it.isPlaylist }
        } catch (e: Exception) {
            emptyList()
        }
    }
    suspend fun searchPage(query: String, filter: SearchFilter? = null): SearchPage = withContext(Dispatchers.IO) {
        try {
            val result = youTubeApiSearch(query, null, filter)
            if (result.videos.isNotEmpty()) {
                return@withContext result
            }
        } catch (e: Exception) {
            Log.e(TAG, "YouTube API 검색 실패: ${e.message}")
        }
        // 폴백: Piped
        val page = YouTubeApiHelper.searchVideosPage(query, null)
        SearchPage(page.videos, page.continuation)
    }

    /** YouTube API 직접 검색 (youtubei/v1/search) */
    private fun youTubeApiSearch(query: String, continuation: String?, filter: SearchFilter? = null): SearchPage {
        try {
            val body = JSONObject().apply {
                put("context", JSONObject().apply {
                    put("client", JSONObject().apply {
                        put("clientName", "WEB")
                        put("clientVersion", "2.20250101.00.00")
                        put("hl", "ko")
                        put("gl", "KR")
                    })
                })
                if (continuation != null) {
                    put("continuation", continuation)
                } else {
                    put("query", query)
                    if (filter != null) {
                        // 전체+전체+전체+전체 조합이면 params를 보내지 않아
                        // YouTube가 영상과 재생목록을 함께 내려주도록 한다.
                        val params = java.net.URLDecoder.decode(buildFilterParams(filter), "UTF-8")
                        if (params.isNotBlank()) put("params", params)
                    }
                }
            }

            val conn = URL("$ENDPOINT?key=$API_KEY&prettyPrint=false").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.setRequestProperty("User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/130.0.0.0 Safari/537.36")
            conn.setRequestProperty("Accept-Language", "ko-KR,ko;q=0.9")
            conn.setRequestProperty("Origin", "https://www.youtube.com")
            conn.doOutput = true
            conn.connectTimeout = 15000
            conn.readTimeout = 15000
            conn.outputStream.use { it.write(body.toString().toByteArray()) }

            if (conn.responseCode !in 200..299) return SearchPage(emptyList(), null)

            val response = conn.inputStream.bufferedReader().use(BufferedReader::readText)
            val json = JSONObject(response)

            val videos = mutableListOf<VideoItem>()
            extractVideosFromSearch(json, videos)
            val nextCont = findContinuation(json)

            Log.d(TAG, "YouTube API 검색: ${videos.size}개, next=${nextCont?.take(20)}")
            return SearchPage(videos, nextCont)
        } catch (e: Exception) {
            Log.e(TAG, "youTubeApiSearch err: ${e.message}", e)
            return SearchPage(emptyList(), null)
        }
    }

    /** 검색 응답에서 영상 추출 */
    private fun extractVideosFromSearch(node: Any?, out: MutableList<VideoItem>) {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("videoRenderer")?.let { v ->
                    val vid = v.optString("videoId", "")
                    if (vid.isNotBlank() && out.none { it.videoId == vid }) {
                        val title = extractText(v.optJSONObject("title"))
                        val channel = extractText(v.optJSONObject("ownerText"))
                            .ifBlank { extractText(v.optJSONObject("longBylineText")) }
                            .ifBlank { extractText(v.optJSONObject("shortBylineText")) }
                        val thumb = v.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                            ?.let { it.optJSONObject(it.length() - 1)?.optString("url", "") }
                            ?: "https://i.ytimg.com/vi/$vid/mqdefault.jpg"
                        val dur = v.optJSONObject("lengthText")?.optString("simpleText", "") ?: ""
                        val views = v.optJSONObject("viewCountText")?.optString("simpleText", "") ?: ""
                        val upload = v.optJSONObject("publishedTimeText")?.optString("simpleText", "") ?: ""
                        out.add(VideoItem(vid, title, channel, thumb, dur, views, upload))
                    }
                }
                node.optJSONObject("playlistRenderer")?.let { p ->
                    val pid = p.optString("playlistId", "")
                    if (pid.isNotBlank() && out.none { it.playlistId == pid }) {
                        val title = extractText(p.optJSONObject("title"))
                        val channel = extractText(p.optJSONObject("shortBylineText"))
                            .ifBlank { extractText(p.optJSONObject("longBylineText")) }
                        val thumb = p.optJSONObject("thumbnail")?.optJSONArray("thumbnails")
                            ?.let { it.optJSONObject(it.length() - 1)?.optString("url", "") }
                            ?.takeIf { it.isNotBlank() } ?: ""
                        val countText = extractText(p.optJSONObject("videoCountShortText"))
                            .ifBlank { p.optString("videoCount", "") }
                        out.add(VideoItem(
                            videoId = pid,
                            title = title,
                            channel = channel,
                            thumbnail = thumb,
                            duration = playlistBadge(countText),
                            isPlaylist = true,
                            playlistId = pid,
                            playlistStartVideoId = if (pid.startsWith("RD")) findWatchVideoId(p, pid) else ""
                        ))
                    }
                }
                node.optJSONObject("lockupViewModel")?.let { lv ->
                    val vid = lv.optString("contentId", "")
                    val contentType = lv.optString("contentType", "")
                    val meta = lv.optJSONObject("metadata")?.optJSONObject("lockupMetadataViewModel")
                    val isPlaylistLockup = contentType.contains("PLAYLIST") ||
                        (vid.isNotBlank() && looksLikePlaylistId(vid))
                    if (isPlaylistLockup) {
                        if (vid.isNotBlank() && out.none { it.playlistId == vid }) {
                            val title = meta?.optJSONObject("title")?.optString("content", "") ?: ""
                            val channel = meta?.optJSONObject("metadata")
                                ?.optJSONObject("contentMetadataViewModel")
                                ?.optJSONArray("metadataRows")?.optJSONObject(0)
                                ?.optJSONArray("metadataParts")?.optJSONObject(0)
                                ?.optJSONObject("text")?.optString("content", "") ?: ""
                            val thumbView = lv.optJSONObject("contentImage")
                                ?.optJSONObject("collectionThumbnailViewModel")
                                ?.optJSONObject("primaryThumbnail")
                                ?.optJSONObject("thumbnailViewModel")
                            val thumb = thumbView?.optJSONObject("image")?.optJSONArray("sources")
                                ?.let { it.optJSONObject(it.length() - 1)?.optString("url", "") }
                                ?.takeIf { it.isNotBlank() } ?: ""
                            // 썸네일 배지("동영상 27개")에서 곡/영상 개수 추출
                            val badgeText = thumbView?.optJSONArray("overlays")
                                ?.optJSONObject(0)
                                ?.optJSONObject("thumbnailOverlayBadgeViewModel")
                                ?.optJSONArray("thumbnailBadges")?.optJSONObject(0)
                                ?.optJSONObject("thumbnailBadgeViewModel")?.optString("text", "") ?: ""
                            out.add(VideoItem(
                                videoId = vid,
                                title = title,
                                channel = channel,
                                thumbnail = thumb,
                                duration = playlistBadge(badgeText),
                                isPlaylist = true,
                                playlistId = vid,
                                playlistStartVideoId = if (vid.startsWith("RD")) findWatchVideoId(lv, vid) else ""
                            ))
                        }
                    } else if (vid.length == 11 && out.none { it.videoId == vid }) {
                        val title = meta?.optJSONObject("title")?.optString("content", "") ?: ""
                        val rows = meta?.optJSONObject("metadata")
                            ?.optJSONObject("contentMetadataViewModel")
                            ?.optJSONArray("metadataRows")
                        val channel = rows?.optJSONObject(0)
                            ?.optJSONArray("metadataParts")?.optJSONObject(0)
                            ?.optJSONObject("text")?.optString("content", "") ?: ""
                        val row1 = rows?.optJSONObject(1)?.optJSONArray("metadataParts")
                        val views = row1?.optJSONObject(0)?.optJSONObject("text")?.optString("content", "") ?: ""
                        val upload = row1?.optJSONObject(1)?.optJSONObject("text")?.optString("content", "") ?: ""
                        val tv = lv.optJSONObject("contentImage")?.optJSONObject("thumbnailViewModel")
                        val dur = tv?.optJSONArray("overlays")?.let { ov ->
                            var d = ""
                            for (k in 0 until ov.length()) {
                                val b = ov.optJSONObject(k)
                                    ?.optJSONObject("thumbnailOverlayBadgeViewModel")
                                    ?.optJSONArray("thumbnailBadges")?.optJSONObject(0)
                                    ?.optJSONObject("thumbnailBadgeViewModel")?.optString("text", "")
                                    ?: ov.optJSONObject(k)
                                        ?.optJSONObject("thumbnailBottomOverlayViewModel")
                                        ?.optJSONArray("badges")?.optJSONObject(0)
                                        ?.optJSONObject("thumbnailBadgeViewModel")?.optString("text", "")
                                    ?: ""
                                if (b.isNotBlank()) { d = b; break }
                            }
                            d
                        } ?: ""
                        val thumb = tv?.optJSONObject("image")?.optJSONArray("sources")
                            ?.let { it.optJSONObject(it.length() - 1)?.optString("url", "") }
                            ?.takeIf { it.isNotBlank() }
                            ?: "https://i.ytimg.com/vi/$vid/mqdefault.jpg"
                        out.add(VideoItem(vid, title, channel, thumb, dur, views, upload))
                    }
                }
                val keys = node.keys()
                while (keys.hasNext()) {
                    extractVideosFromSearch(node.opt(keys.next()), out)
                }
            }
            is JSONArray -> for (i in 0 until node.length()) extractVideosFromSearch(node.opt(i), out)
        }
    }

    /** 재생목록 ID 형태인지 (11자리 영상 ID가 아니면서 PL·OLAK·RD·UU 등으로 시작) */
    private fun looksLikePlaylistId(id: String): Boolean =
        id.length != 11 && listOf("PL", "OLAK", "RD", "UU", "VL", "FL", "LL", "TL")
            .any { id.startsWith(it) }

    /** 재생목록 항목 안의 watchEndpoint에서 시작 영상 ID 찾기 (믹스 재생목록용) */
    private fun findWatchVideoId(node: Any?, playlistId: String): String {
        when (node) {
            is JSONObject -> {
                val videoId = node.optString("videoId", "")
                val pid = node.optString("playlistId", "")
                if (pid == playlistId && videoId.length == 11) return videoId
                val keys = node.keys()
                while (keys.hasNext()) {
                    val r = findWatchVideoId(node.opt(keys.next()), playlistId)
                    if (r.isNotBlank()) return r
                }
            }
            is JSONArray -> for (i in 0 until node.length()) {
                val r = findWatchVideoId(node.opt(i), playlistId)
                if (r.isNotBlank()) return r
            }
        }
        return ""
    }

    /**
     * 재생목록 항목의 썸네일 배지 문구.
     * "동영상 27개" / "27" / "42 videos" 같은 문자열에서 숫자만 뽑아 "재생목록 · 27개"로 만든다.
     */
    private fun playlistBadge(countText: String): String {
        val count = Regex("(\\d+)").find(countText)?.groupValues?.get(1)?.toIntOrNull()
        return if (count != null && count > 0) "재생목록 · ${count}개" else "재생목록"
    }

    /** continuation 추출 */
    private fun findContinuation(node: Any?): String? {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("continuationItemRenderer")?.let { cir ->
                    val token = cir.optJSONObject("continuationEndpoint")
                        ?.optJSONObject("continuationCommand")
                        ?.optString("token")
                    if (!token.isNullOrBlank()) return token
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
     * YouTube 검색 필터 params는 base64 인코딩된 protobuf 조합.
     * 여기서는 몇 가지 유효한 조합을 미리 정의해 사용.
     */
    private fun buildFilterParams(f: SearchFilter): String {
        if (f.type == SearchFilter.Type.PLAYLIST) return SearchFilter.Type.PLAYLIST.params
        if (f.type == SearchFilter.Type.ALL &&
            f.sort == SearchFilter.SortBy.RELEVANCE &&
            f.uploadDate == SearchFilter.UploadDate.ALL &&
            f.duration == SearchFilter.Duration.ALL
        ) return ""

        val inner = java.io.ByteArrayOutputStream()
        if (f.type == SearchFilter.Type.VIDEO) {
            inner.write(0x08); inner.write(0x01)
        }
        val dateCode = when (f.uploadDate) {
            SearchFilter.UploadDate.HOUR -> 1
            SearchFilter.UploadDate.TODAY -> 2
            SearchFilter.UploadDate.WEEK -> 3
            SearchFilter.UploadDate.MONTH -> 4
            SearchFilter.UploadDate.YEAR -> 5
            SearchFilter.UploadDate.ALL -> 0
        }
        if (dateCode > 0) {
            inner.write(0x10); inner.write(dateCode)
        }
        val durCode = when (f.duration) {
            SearchFilter.Duration.SHORT -> 1
            SearchFilter.Duration.LONG -> 2
            SearchFilter.Duration.MEDIUM -> 3
            SearchFilter.Duration.ALL -> 0
        }
        if (durCode > 0) {
            inner.write(0x18); inner.write(durCode)
        }
        val outer = java.io.ByteArrayOutputStream()
        val sortCode = when (f.sort) {
            SearchFilter.SortBy.RATING -> 1
            SearchFilter.SortBy.UPLOAD_DATE -> 2
            SearchFilter.SortBy.VIEW_COUNT -> 3
            SearchFilter.SortBy.RELEVANCE -> 0
        }
        if (sortCode > 0) {
            outer.write(0x08); outer.write(sortCode)
        }
        if (inner.size() > 0) {
            val ib = inner.toByteArray()
            outer.write(0x12); outer.write(ib.size); outer.write(ib)
        }
        if (outer.size() == 0) return ""
        val b64 = android.util.Base64.encodeToString(outer.toByteArray(), android.util.Base64.NO_WRAP)
        return java.net.URLEncoder.encode(b64, "UTF-8")
    }
    suspend fun searchMore(query: String, continuation: String): SearchPage = withContext(Dispatchers.IO) {
        try {
            val result = youTubeApiSearch(query, continuation)
            if (result.videos.isNotEmpty() || result.continuation != null) {
                return@withContext result
            }
        } catch (e: Exception) {
            Log.e(TAG, "YouTube API 다음페이지 실패: ${e.message}")
        }
        // 폴백: Piped
        val page = YouTubeApiHelper.searchVideosPage(query, continuation)
        SearchPage(page.videos, page.continuation)
    }

    private fun collectVideos(node: Any?, out: MutableList<VideoItem>) {
        when (node) {
            is JSONObject -> {
                node.optJSONObject("videoRenderer")?.let { parseVideo(it)?.let { v -> out.add(v) } }
                val keys = node.keys()
                while (keys.hasNext()) collectVideos(node.opt(keys.next()), out)
            }
            is JSONArray -> for (i in 0 until node.length()) collectVideos(node.opt(i), out)
        }
    }

    private fun extractText(obj: JSONObject?): String {
        if (obj == null) return ""
        val simple = obj.optString("simpleText")
        if (simple.isNotBlank()) return simple
        val runs = obj.optJSONArray("runs") ?: return ""
        val sb = StringBuilder()
        for (i in 0 until runs.length()) {
            sb.append(runs.optJSONObject(i)?.optString("text", "") ?: "")
        }
        return sb.toString()
    }
    private fun parseVideo(v: JSONObject): VideoItem? {
        val videoId = v.optString("videoId").takeIf { it.isNotEmpty() } ?: return null
        val title = extractText(v.optJSONObject("title"))
        val channel = extractText(v.optJSONObject("ownerText"))
            .ifBlank { extractText(v.optJSONObject("longBylineText")) }
            .ifBlank { extractText(v.optJSONObject("shortBylineText")) }
        var rawThumb = v.optJSONObject("thumbnail")
            ?.optJSONArray("thumbnails")
            ?.let { it.optJSONObject(it.length() - 1)?.optString("url") }
            ?.takeIf { it.isNotBlank() }
            ?: "https://i.ytimg.com/vi/$videoId/mqdefault.jpg"
        val thumbnail = YouTubeApiHelper.normalizeThumb(rawThumb, videoId)
        val duration = extractText(v.optJSONObject("lengthText"))
        val viewCount = extractText(v.optJSONObject("viewCountText"))
            .ifBlank { extractText(v.optJSONObject("shortViewCountText")) }
        val uploadDate = extractText(v.optJSONObject("publishedTimeText"))
        return VideoItem(videoId, title, channel, thumbnail, duration, viewCount, uploadDate)
    }
}
