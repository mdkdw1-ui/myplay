package com.example.myplayer

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object QueueManager {

    private const val PREF = "queue_pref"
    private const val KEY = "list"

    fun get(ctx: Context): MutableList<HomeVideo> {
        val raw = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString(KEY, "[]") ?: "[]"
        val out = mutableListOf<HomeVideo>()
        try {
            val arr = JSONArray(raw)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    HomeVideo(
                        videoId = o.optString("videoId"),
                        title = o.optString("title"),
                        channel = o.optString("channel"),
                        thumbnail = o.optString("thumbnail")
                    )
                )
            }
        } catch (e: Exception) { }
        return out
    }

    fun save(ctx: Context, list: List<HomeVideo>) {
        val arr = JSONArray()
        for (v in list) {
            val o = JSONObject().apply {
                put("videoId", v.videoId)
                put("title", v.title)
                put("channel", v.channel)
                put("thumbnail", v.thumbnail)
            }
            arr.put(o)
        }
        val prefs = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val editor = prefs.edit()
        editor.putString(KEY, arr.toString())
        // ★★★ [수정] current_id가 비어있으면 리스트의 첫 번째 곡으로 강제 설정 ★★★
        val current = prefs.getString("current_id", null)
        if (current.isNullOrBlank() && list.isNotEmpty()) {
            editor.putString("current_id", list[0].videoId)
        }
        editor.apply()
    }

    fun add(ctx: Context, video: HomeVideo): Boolean {
        val list = get(ctx)
        if (list.any { it.videoId == video.videoId }) return false
        list.add(video)
        save(ctx, list)
        return true
    }

    fun remove(ctx: Context, videoId: String) {
        val list = get(ctx)
        list.removeAll { it.videoId == videoId }
        save(ctx, list)
    }

    fun clear(ctx: Context) {
        save(ctx, emptyList())
    }

    /** 리스트를 한 번에 교체하고 현재 곡을 지정한다 (대량 재생목록용, 저장 1회) */
    fun replace(ctx: Context, list: List<HomeVideo>, currentId: String) {
        save(ctx, list)
        setCurrent(ctx, currentId)
    }

    fun moveToTop(ctx: Context, videoId: String) {
        val list = get(ctx)
        val idx = list.indexOfFirst { it.videoId == videoId }
        if (idx <= 0) return
        val item = list.removeAt(idx)
        list.add(0, item)
        save(ctx, list)
    }

    
    /** 로컬 파일 큐 추가 */
    fun addLocal(ctx: Context, media: LocalMedia) {
        val list = get(ctx)
        if (list.any { it.videoId == "local:${media.id}" }) return
        list.add(
            HomeVideo(
                videoId = "local:${media.id}",
                title = media.title,
                channel = media.artist,
                thumbnail = ""
            )
        )
        save(ctx, list)
    }

    /** ★ 다운로드 파일 큐 추가 (filePath 사용) */
    fun addLocalDownload(ctx: Context, download: DownloadEntity) {
        val list = get(ctx)
        val id = "local:download:${download.videoId}"
        if (list.any { it.videoId == id }) return
        list.add(
            HomeVideo(
                videoId = id,
                title = download.title,
                channel = download.channel,
                thumbnail = ThumbnailHelper.resolveForSave(download.thumbnail, download.videoId)
            )
        )
        save(ctx, list)
    }

    fun size(ctx: Context): Int = get(ctx).size

    fun setCurrent(ctx: Context, videoId: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putString("current_id", videoId).apply()
    }

    fun getCurrent(ctx: Context): String? =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString("current_id", null)

    fun move(ctx: Context, from: Int, to: Int) {
        val list = get(ctx)
        if (from !in list.indices || to !in list.indices || from == to) return
        val item = list.removeAt(from)
        list.add(to, item)
        save(ctx, list)
    }
}
