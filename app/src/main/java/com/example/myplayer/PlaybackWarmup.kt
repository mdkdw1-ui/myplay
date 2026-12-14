package com.example.myplayer

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicReference

object PlaybackWarmup {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val lastWarmId = AtomicReference<String?>(null)
    private val warmedIds = java.util.Collections.synchronizedSet(mutableSetOf<String>())

    /** 일반 프리패치: 중복 방지 */
    fun warm(videoId: String?) {
        val id = videoId?.takeIf { it.isNotBlank() } ?: return
        if (id.startsWith("local:") || id.startsWith("local:download:")) return

        if (lastWarmId.getAndSet(id) == id) return
        if (warmedIds.size > 200) warmedIds.clear()
        if (!warmedIds.add(id)) return

        scope.launch {
            if (YouTubeStream.phoneAttemptAllowed()) {
                extractLocalAudio(id)
            } else {
                requestServerWarm(id, dl = 0)
            }
        }
    }

    /**
     * 사용자가 새 곡을 직접 누른 경우:
     * 1) 기존 warm 상태를 초기화
     * 2) 새 곡을 즉시 warm
     * 3) 새 곡은 즉시 재생 가능하도록 우선 처리
     */
    fun cancelAndWarmNow(videoId: String?) {
        val id = videoId?.takeIf { it.isNotBlank() } ?: return
        if (id.startsWith("local:") || id.startsWith("local:download:")) return

        warmedIds.remove(id)
        lastWarmId.set(id)

        scope.launch {
            if (YouTubeStream.phoneAttemptAllowed()) {
                if (!extractLocalAudio(id)) requestServerWarm(id, dl = 1)
            } else {
                requestServerWarm(id, dl = 1)
            }
        }
    }

    private fun requestServerWarm(id: String, dl: Int = 0) {
        try {
            val token = try {
                MyApp.instance.getSharedPreferences(
                    "server_auth",
                    android.content.Context.MODE_PRIVATE
                ).getString("jwt", null)
            } catch (_: Exception) {
                null
            }

            if (!token.isNullOrBlank()) {
                val url = "${ServerConfig.get()}/preload?v=$id&token=$token&dl=$dl"
                val client = MyApp.sharedHttpClient.newBuilder()
                    .connectTimeout(3, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                val req = okhttp3.Request.Builder().url(url).get().build()
                val code = client.newCall(req).execute().use { it.code }

                android.util.Log.d(
                    "PlaybackWarmup",
                    "server /warm: $id code=$code"
                )
            }
        } catch (e: Exception) {
            android.util.Log.w(
                "PlaybackWarmup",
                "/warm failed: ${e.message}"
            )
        }
    }

    private suspend fun extractLocalAudio(id: String): Boolean {
        return try {
            YouTubeStream.extract(id).hasAny
        } catch (_: Exception) {
            false
        }
    }
}
