package com.example.myplayer

import android.app.Activity
import android.widget.Toast
import androidx.appcompat.app.AlertDialog

/**
 * v1.984: 수면 타이머 — 정해진 시간이 지나거나 지금 보는 영상·곡이 끝나면 재생을 멈춥니다.
 *
 * [SleepTimerPolicy] 는 Android 클래스에 기대지 않는 순수 규칙(시간 계산·문구)이라 JVM 테스트로 검증합니다.
 * 타이머 자체는 [PlaybackService] 가 들고 있어 화면을 바꾸거나 앱을 백그라운드로 보내도 유지됩니다.
 */
object SleepTimerPolicy {
    /** 종료 시점 옵션: 지금 듣는 트랙이 끝나면 정지. */
    const val END_OF_TRACK = -1
    /** 분 단위 옵션. */
    val MINUTE_OPTIONS = intArrayOf(10, 20, 30, 60, 90)

    fun optionLabel(minutes: Int): String =
        if (minutes == END_OF_TRACK) "🎵 이 영상·곡이 끝나면" else "⏰ ${minutes}분 후"

    /** 남은 시간 문구: "1시간 5분 남음", "45초 남음", 이미 지났으면 "곧 정지". */
    fun remainingLabel(remainingMs: Long): String {
        if (remainingMs <= 0L) return "곧 정지"
        val totalSec = remainingMs / 1000L
        if (totalSec < 60L) return "${totalSec}초 남음"
        val totalMin = (totalSec + 59L) / 60L
        val h = totalMin / 60L
        val m = totalMin % 60L
        return if (h > 0L) {
            if (m > 0L) "${h}시간 ${m}분 남음" else "${h}시간 남음"
        } else "${m}분 남음"
    }

    /** 대화상자 제목: 활성 상태에 따라 남은 시간이나 '이 곡이 끝나면 정지'를 보여 줍니다. */
    fun title(sleepAtMs: Long, endOfTrack: Boolean, nowMs: Long): String = when {
        endOfTrack -> "수면 타이머 · 이 곡이 끝나면 정지"
        sleepAtMs > 0L -> "수면 타이머 · " + remainingLabel(sleepAtMs - nowMs)
        else -> "수면 타이머"
    }

    /** 대화상자 항목 목록(활성 상태면 맨 위에 '끄기'가 붙습니다). */
    fun optionLabels(active: Boolean): Array<String> {
        val out = ArrayList<String>()
        if (active) out.add("✖ 수면 타이머 끄기")
        for (m in MINUTE_OPTIONS) out.add(optionLabel(m))
        out.add(optionLabel(END_OF_TRACK))
        return out.toTypedArray()
    }

    /** 고른 항목 인덱스 → 설정할 분(END_OF_TRACK 포함) 또는 해제(0). */
    fun optionMinutes(active: Boolean, index: Int): Int {
        if (active) {
            if (index == 0) return 0
            if (index <= MINUTE_OPTIONS.size) return MINUTE_OPTIONS[index - 1]
            return END_OF_TRACK
        }
        return if (index in MINUTE_OPTIONS.indices) MINUTE_OPTIONS[index] else END_OF_TRACK
    }

    /** 설정 후 안내 문구. minutes == 0 이면 해제, END_OF_TRACK 이면 트랙 끝 정지. */
    fun confirmMessage(minutes: Int): String = when (minutes) {
        0 -> "수면 타이머를 껐습니다"
        END_OF_TRACK -> "이 영상·곡이 끝나면 재생을 멈춥니다"
        else -> "${minutes}분 후 재생을 멈춥니다"
    }
}

/** 플레이어 두 화면(영상·오디오)에서 함께 쓰는 수면 타이머 대화상자. */
object SleepTimerDialog {
    fun show(activity: Activity) {
        val active = PlaybackService.isSleepTimerActive
        val labels = SleepTimerPolicy.optionLabels(active)
        val title = SleepTimerPolicy.title(
            PlaybackService.sleepAtMs,
            PlaybackService.sleepEndOfTrack,
            System.currentTimeMillis()
        )
        AlertDialog.Builder(activity)
            .setTitle(title)
            .setItems(labels) { _, index ->
                val minutes = SleepTimerPolicy.optionMinutes(active, index)
                PlaybackService.setSleepTimer(minutes)
                Toast.makeText(activity, "⏰ " + SleepTimerPolicy.confirmMessage(minutes), Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("닫기", null)
            .show()
    }
}
