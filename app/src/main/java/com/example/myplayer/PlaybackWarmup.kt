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
        if (id.startsWith("local") || id.startsWith("localdownload")) return

        if (lastWarmId.getAndSet(id) == id) return
        if (!warmedIds.add(id)) return

        scope.launch {
            requestServerWarm(id)
            extractLocalAudio(id)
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
        if (id.startsWith("local") || id.startsWith("localdownload")) return

        warmedIds.remove(id)
        lastWarmId.set(id)

        scope.launch {
            requestServerWarm(id)
            extractLocalAudio(id)
        }
    }

    private fun requestServerWarm(id: String) {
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
                val url = "${ServerConfig.get()}/warm?v=$id&token=$token"
                val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 3000
                conn.readTimeout = 5000
                conn.requestMethod = "GET"
                val code = conn.responseCode
                conn.disconnect()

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

    private suspend fun extractLocalAudio(id: String) {
        try {
            YouTubeStream.extractAudioOnly(id)
        } catch (_: Exception) {
        }
    }
}
