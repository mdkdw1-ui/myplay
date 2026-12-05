package com.example.myplayer

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.widget.Toast

/**
 * 영상 탭 시 재생 모드 선택 다이얼로그
 * - 동영상 모드 → PlayerActivity
 * - 음악 모드 → AudioPlayerActivity
 *
 * queue 를 넘기면(재생목록 화면 등) 선택한 곡 + 나머지 곡을 그대로 대기열에 넣어
 * 두 모드 모두 순차 재생이 이어진다. 넘기지 않으면 기존과 동일하게 단일 재생.
 */
object PlayModeChooser {

    fun show(ctx: Context, video: VideoItem, queue: List<VideoItem> = emptyList()) {
        PlaybackWarmup.warm(video.videoId)
        val titleShort = video.title.take(50)
        AlertDialog.Builder(ctx)
            .setTitle(titleShort)
            .setItems(arrayOf("▶ 동영상 모드", "🎵 음악 모드")) { _, which ->
                when (which) {
                    0 -> openVideo(ctx, video, queue)
                    1 -> openAudio(ctx, video, queue)
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    fun showHomeVideo(ctx: Context, video: HomeVideo) {
        PlaybackWarmup.warm(video.videoId)
        val titleShort = video.title.take(50)
        AlertDialog.Builder(ctx)
            .setTitle(titleShort)
            .setItems(arrayOf("▶ 동영상 모드", "🎵 음악 모드")) { _, which ->
                val v = VideoItem(video.videoId, video.title, video.channel, video.thumbnail)
                when (which) {
                    0 -> openVideo(ctx, v, emptyList())
                    1 -> openAudio(ctx, v, emptyList())
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun openVideo(ctx: Context, video: VideoItem, queue: List<VideoItem>) {
        try {
            // 재생목록에서 진입한 경우: 전체 목록을 큐에 넣어 다음 곡도 이어서 재생
            if (queue.size > 1) {
                QueueManager.replace(
                    ctx,
                    queue.map { HomeVideo(it.videoId, it.title, it.channel, it.thumbnail) },
                    video.videoId
                )
            }
            ctx.startActivity(Intent(ctx, PlayerActivity::class.java).apply {
                putExtra("VIDEO_ID", video.videoId)
                putExtra("VIDEO_TITLE", video.title)
                putExtra("VIDEO_CHANNEL", video.channel)
                putExtra("VIDEO_THUMB", video.thumbnail)
            })
        } catch (e: Exception) {
            Toast.makeText(ctx, "동영상 모드 실패: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun openAudio(ctx: Context, video: VideoItem, queue: List<VideoItem>) {
        PlaybackWarmup.cancelAndWarmNow(video.videoId)
        try {
            if (queue.size > 1) {
                // 재생목록 전체를 음악 모드 대기열로 (FROM_PLAYLIST 방식 유지)
                QueueManager.replace(
                    ctx,
                    queue.map { HomeVideo(it.videoId, it.title, it.channel, it.thumbnail) },
                    video.videoId
                )
                ctx.startActivity(Intent(ctx, AudioPlayerActivity::class.java).apply {
                    putExtra("VIDEO_ID", video.videoId)
                    putExtra("VIDEO_TITLE", video.title)
                    putExtra("VIDEO_CHANNEL", video.channel)
                    putExtra("VIDEO_THUMB", video.thumbnail)
                    putExtra("FROM_PLAYLIST", true)
                })
            } else {
                QueueManager.clear(ctx)
                ctx.startActivity(Intent(ctx, AudioPlayerActivity::class.java).apply {
                    putExtra("VIDEO_ID", video.videoId)
                    putExtra("VIDEO_TITLE", video.title)
                    putExtra("VIDEO_CHANNEL", video.channel)
                    putExtra("VIDEO_THUMB", video.thumbnail)
                    putExtra("FROM_PLAYLIST", false)
                })
            }
        } catch (e: Exception) {
            Toast.makeText(ctx, "음악 모드 실패: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }
}
