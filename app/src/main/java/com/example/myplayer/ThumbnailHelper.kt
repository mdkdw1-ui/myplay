package com.example.myplayer

import android.content.Context
import android.graphics.drawable.Drawable
import android.net.Uri
import android.widget.ImageView
import com.bumptech.glide.Glide
import com.bumptech.glide.RequestBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

object ThumbnailHelper {
    private val YT_ID_RE = Regex("^[A-Za-z0-9_-]{11}$")
    private val BRACKET_YT_RE = Regex("\\[([A-Za-z0-9_-]{11})\\]")
    private val checkedIds = ConcurrentHashMap.newKeySet<String>()

    fun extractYoutubeId(rawId: String?): String? {
        val s = rawId?.trim()?.removePrefix("local:download:")?.removePrefix("local:")?.trim()
        if (s.isNullOrBlank()) return null
        if (YT_ID_RE.matches(s)) return s
        val m = BRACKET_YT_RE.find(s)
        return m?.groupValues?.getOrNull(1)
    }

    fun ytHqUrl(ytId: String): String = "https://i.ytimg.com/vi/$ytId/hqdefault.jpg"
    fun ytMqUrl(ytId: String): String = "https://i.ytimg.com/vi/$ytId/mqdefault.jpg"

    fun normalizeUrl(rawThumb: String?): String {
        val t = rawThumb?.trim().orEmpty()
        if (t.isBlank()) return ""
        if (t.startsWith("http://")) {
            return "https://" + t.removePrefix("http://")
        }
        if (t.startsWith("/")) {
            return if (File(t).exists()) t else ""
        }
        if (t.startsWith("file://")) {
            val path = Uri.parse(t).path
            return if (!path.isNullOrBlank() && File(path).exists()) t else ""
        }
        return t
    }

    fun resolveForSave(rawThumb: String?, rawVideoId: String?): String {
        val norm = normalizeUrl(rawThumb)
        if (norm.isNotBlank()) return norm
        val ytId = extractYoutubeId(rawVideoId)
        return if (ytId != null) ytHqUrl(ytId) else ""
    }

    fun bestModelForHome(item: DownloadEntity): String {
        val resolved = resolveForSave(item.thumbnail, item.videoId)
        if (resolved.isNotBlank()) return resolved
        val vf = localVideoFile(item.filePath, item.isAudioOnly)
        return if (vf != null) Uri.fromFile(vf).toString() else ""
    }

    private fun localVideoFile(localFilePath: String?, isAudioOnly: Boolean): File? {
        if (isAudioOnly || localFilePath.isNullOrBlank()) return null
        val lower = localFilePath.lowercase()
        if (!lower.endsWith(".mp4") && !lower.endsWith(".mkv") && !lower.endsWith(".webm") && !lower.endsWith(".mov")) {
            return null
        }
        return File(localFilePath).takeIf { it.exists() && it.length() > 0L }
    }

    fun loadThumb(
        imageView: ImageView,
        rawThumb: String?,
        rawVideoId: String?,
        localFilePath: String? = null,
        isAudioOnly: Boolean = false
    ) {
        val primary = normalizeUrl(rawThumb)
        val ytId = extractYoutubeId(rawVideoId)
        val candidates = linkedSetOf<String>()
        if (primary.isNotBlank()) candidates.add(primary)
        if (ytId != null) {
            candidates.add(ytHqUrl(ytId))
            candidates.add(ytMqUrl(ytId))
        }
        val videoFile = localVideoFile(localFilePath, isAudioOnly)

        val rm = try {
            Glide.with(imageView)
        } catch (_: Throwable) {
            return
        }

        var chain: RequestBuilder<Drawable>? = if (videoFile != null) {
            rm.load(videoFile).error(R.color.bg_elevated)
        } else {
            null
        }

        for (url in candidates.toList().asReversed()) {
            chain = if (chain == null) {
                rm.load(url).error(R.color.bg_elevated)
            } else {
                rm.load(url).error(chain)
            }
        }

        if (chain == null) {
            rm.clear(imageView)
            imageView.setImageResource(R.color.bg_elevated)
        } else {
            chain.placeholder(R.color.bg_elevated).into(imageView)
        }
    }

    suspend fun healDownloads(ctx: Context, list: List<DownloadEntity>) = withContext(Dispatchers.IO) {
        val dao = HistoryDatabase.get(ctx.applicationContext).downloadDao()
        for (item in list) {
            if (!checkedIds.add(item.videoId)) continue
            val ytId = extractYoutubeId(item.videoId) ?: continue
            val norm = normalizeUrl(item.thumbnail)
            val hq = ytHqUrl(ytId)

            if (norm.isBlank()) {
                try { dao.updateThumbnail(item.videoId, hq) } catch (_: Throwable) {}
                continue
            }
            if (norm != item.thumbnail) {
                try { dao.updateThumbnail(item.videoId, norm) } catch (_: Throwable) {}
            }
            if (norm.startsWith("https://") &&
                !norm.contains("/hqdefault.jpg") &&
                !norm.contains("/mqdefault.jpg")
            ) {
                val code = headStatus(norm)
                if (code in 400..499 && code != 405 && code != 429) {
                    val replacement = listOf(hq, ytMqUrl(ytId)).firstOrNull { headStatus(it) in 200..299 }
                    if (replacement != null) {
                        try { dao.updateThumbnail(item.videoId, replacement) } catch (_: Throwable) {}
                    }
                }
            }
        }
    }

    private fun headStatus(urlStr: String): Int {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                connectTimeout = 3000
                readTimeout = 3000
                instanceFollowRedirects = true
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            conn.responseCode
        } catch (_: Throwable) {
            -1
        } finally {
            try { conn?.disconnect() } catch (_: Throwable) {}
        }
    }
}
