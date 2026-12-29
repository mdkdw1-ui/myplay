package com.example.myplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.984: 수면 타이머 정책(순수 규칙) + 플레이어 배선 점검.
 */
class SleepTimerPolicyTest {

    @Test
    fun optionLabelForMinutesAndEndOfTrack() {
        assertEquals("⏰ 30분 후", SleepTimerPolicy.optionLabel(30))
        assertEquals("🎵 이 영상·곡이 끝나면", SleepTimerPolicy.optionLabel(SleepTimerPolicy.END_OF_TRACK))
        assertEquals(listOf(10, 20, 30, 60, 90), SleepTimerPolicy.MINUTE_OPTIONS.toList())
    }

    @Test
    fun remainingLabelFormatsSecondsMinutesHours() {
        assertEquals("곧 정지", SleepTimerPolicy.remainingLabel(0L))
        assertEquals("곧 정지", SleepTimerPolicy.remainingLabel(-1000L))
        assertEquals("45초 남음", SleepTimerPolicy.remainingLabel(45_000L))
        assertEquals("1분 남음", SleepTimerPolicy.remainingLabel(60_000L))
        assertEquals("2분 남음", SleepTimerPolicy.remainingLabel(90_000L))
        assertEquals("30분 남음", SleepTimerPolicy.remainingLabel(30 * 60_000L))
        assertEquals("1시간 5분 남음", SleepTimerPolicy.remainingLabel(65 * 60_000L))
        assertEquals("1시간 남음", SleepTimerPolicy.remainingLabel(60 * 60_000L))
    }

    @Test
    fun titleReflectsActiveState() {
        val now = 1_000_000L
        assertEquals("수면 타이머", SleepTimerPolicy.title(0L, false, now))
        assertEquals("수면 타이머 · 이 곡이 끝나면 정지", SleepTimerPolicy.title(0L, true, now))
        assertEquals("수면 타이머 · 24분 남음", SleepTimerPolicy.title(now + 24 * 60_000L, false, now))
        // 시간이 지나면 '곧 정지'
        assertEquals("수면 타이머 · 곧 정지", SleepTimerPolicy.title(now - 1L, false, now))
    }

    @Test
    fun optionLabelsIncludeCancelOnlyWhenActive() {
        val inactive = SleepTimerPolicy.optionLabels(false)
        assertEquals(6, inactive.size)
        assertEquals("⏰ 10분 후", inactive[0])
        assertEquals("🎵 이 영상·곡이 끝나면", inactive[5])

        val active = SleepTimerPolicy.optionLabels(true)
        assertEquals(7, active.size)
        assertEquals("✖ 수면 타이머 끄기", active[0])
        assertEquals("⏰ 10분 후", active[1])
        assertEquals("🎵 이 영상·곡이 끝나면", active[6])
    }

    @Test
    fun optionMinutesMapsIndexesWithAndWithoutCancel() {
        // 비활성: [10,20,30,60,90,END]
        assertEquals(10, SleepTimerPolicy.optionMinutes(false, 0))
        assertEquals(90, SleepTimerPolicy.optionMinutes(false, 4))
        assertEquals(SleepTimerPolicy.END_OF_TRACK, SleepTimerPolicy.optionMinutes(false, 5))
        // 활성: [끄기,10,20,30,60,90,END]
        assertEquals(0, SleepTimerPolicy.optionMinutes(true, 0))
        assertEquals(10, SleepTimerPolicy.optionMinutes(true, 1))
        assertEquals(90, SleepTimerPolicy.optionMinutes(true, 5))
        assertEquals(SleepTimerPolicy.END_OF_TRACK, SleepTimerPolicy.optionMinutes(true, 6))
        // 목록 길이와 인덱스 범위가 항상 맞습니다.
        assertEquals(6, SleepTimerPolicy.optionLabels(false).size)
        assertEquals(7, SleepTimerPolicy.optionLabels(true).size)
    }

    @Test
    fun confirmMessagesExplainWhatHappens() {
        assertEquals("수면 타이머를 껐습니다", SleepTimerPolicy.confirmMessage(0))
        assertEquals("이 영상·곡이 끝나면 재생을 멈춥니다", SleepTimerPolicy.confirmMessage(SleepTimerPolicy.END_OF_TRACK))
        assertEquals("30분 후 재생을 멈춥니다", SleepTimerPolicy.confirmMessage(30))
    }

    @Test
    fun serviceAndBothPlayersWireSleepTimer() {
        val service = source("src/main/java/com/example/myplayer/PlaybackService.kt")
        for (token in listOf(
            "fun setSleepTimer(minutes: Int)",
            "fun cancelSleepTimer()",
            "val isSleepTimerActive: Boolean",
            "sleepRunnable",
            "sleepEndOfTrack = false",
            "Player.MEDIA_ITEM_TRANSITION_REASON_AUTO",
            "STATE_ENDED & sleepEndOfTrack"
        )) {
            assertTrue("PlaybackService.kt 에 '$token' 배선이 필요합니다", service.contains(token))
        }
        val video = source("src/main/java/com/example/myplayer/PlayerActivity.kt")
        assertTrue(video.contains("⏰ 수면 타이머"))
        assertTrue(video.contains("9 -> SleepTimerDialog.show(this)"))
        val audio = source("src/main/java/com/example/myplayer/AudioPlayerActivity.kt")
        assertTrue(audio.contains("⏰ 수면 타이머"))
        assertTrue(audio.contains("13 -> SleepTimerDialog.show(this)"))
        // 기존 메뉴 항목 번호가 밀리지 않았는지 확인합니다.
        assertTrue(video.contains("8 -> toggleLiveSubtitle()"))
        assertTrue(audio.contains("12 -> openGoogleSongSearch()"))
        assertFalse(video.contains("10 -> SleepTimerDialog"))
    }

    private fun source(relative: String): String {
        var current: File? = File(".").absoluteFile
        var guard = 0
        while (current != null && guard < 6) {
            val candidate = File(current, relative)
            if (candidate.exists()) return candidate.readText()
            val nested = File(current, "app/$relative")
            if (nested.exists()) return nested.readText()
            current = current.parentFile
            guard++
        }
        return ""
    }
}
