package com.example.myplayer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v1.985: 내 플레이리스트 공유 글·링크 복사(순수 규칙) + 화면 배선 점검.
 */
class PlaylistShareTest {

    private fun track(title: String, videoId: String) = PlaylistShare.Track(title, videoId)

    @Test
    fun urlBuildsCanonicalWatchLinkAndBlankForEmptyId() {
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", PlaylistShare.url("dQw4w9WgXcQ"))
        assertEquals("https://www.youtube.com/watch?v=dQw4w9WgXcQ", PlaylistShare.url("  dQw4w9WgXcQ "))
        assertEquals("", PlaylistShare.url(""))
        assertEquals("", PlaylistShare.url("   "))
    }

    @Test
    fun formatTextHasHeaderNumberedTitlesAndLinks() {
        val text = PlaylistShare.formatText(
            "제주도 드라이브",
            listOf(track("첫 번째 곡", "dQw4w9WgXcQ"), track("두 번째 곡", "9bZkp7q19f0"))
        )
        assertEquals(
            "🎵 제주도 드라이브 (2곡)\n" +
                "1. 첫 번째 곡\n" +
                "   https://www.youtube.com/watch?v=dQw4w9WgXcQ\n" +
                "2. 두 번째 곡\n" +
                "   https://www.youtube.com/watch?v=9bZkp7q19f0",
            text
        )
    }

    @Test
    fun formatTextEmptyPlaylistShowsHeaderOnly() {
        assertEquals("🎵 빈 목록 (0곡)", PlaylistShare.formatText("빈 목록", emptyList()))
    }

    @Test
    fun formatTextSanitizesNameAndTitles() {
        val text = PlaylistShare.formatText(
            "  ",
            listOf(track("줄1\n줄2", "dQw4w9WgXcQ"), track("   ", "9bZkp7q19f0"))
        )
        val lines = text.split('\n')
        assertEquals("🎵 플레이리스트 (2곡)", lines[0])
        assertEquals("1. 줄1 줄2", lines[1])
        assertEquals("2. 제목 없음", lines[3])

        assertEquals("🎵 a b (0곡)", PlaylistShare.formatText("a\r\nb", emptyList()))
    }

    @Test
    fun formatTextSkipsLinkLineWhenVideoIdMissing() {
        val text = PlaylistShare.formatText("로컬", listOf(track("로컬 곡", "")))
        assertEquals("🎵 로컬 (1곡)\n1. 로컬 곡", text)
        assertFalse(text.contains("youtube.com"))
    }

    @Test
    fun linksOnlyPrintsOneLinkPerLineAndSkipsMissingIds() {
        val links = PlaylistShare.linksOnly(
            listOf(track("a", "dQw4w9WgXcQ"), track("b", ""), track("c", "9bZkp7q19f0"))
        )
        assertEquals(
            "https://www.youtube.com/watch?v=dQw4w9WgXcQ\nhttps://www.youtube.com/watch?v=9bZkp7q19f0",
            links
        )
        assertEquals("", PlaylistShare.linksOnly(emptyList()))
    }

    @Test
    fun playlistScreensWireShareAndCopyLinks() {
        val layout = source("src/main/res/layout/activity_playlist_detail.xml")
        assertTrue(layout.isNotEmpty())
        assertTrue(layout.contains("android:id=\"@+id/btnShare\""))
        assertTrue(layout.contains("android:contentDescription=\"플레이리스트 공유\""))

        val detail = source("src/main/java/com/example/myplayer/PlaylistDetailActivity.kt")
        for (token in listOf(
            "R.id.btnShare",
            "sharePlaylist()",
            "PlaylistShare.formatText(",
            "PlaylistShare.Track(it.title, it.videoId)",
            "Intent.ACTION_SEND",
            "Intent.EXTRA_TEXT"
        )) {
            assertTrue("PlaylistDetailActivity.kt 에 '$token' 배선이 필요합니다", detail.contains(token))
        }

        val list = source("src/main/java/com/example/myplayer/MyPlaylistsActivity.kt")
        for (token in listOf(
            "onShare = { pl -> sharePlaylist(pl) }",
            "onCopyLinks = { pl -> copyPlaylistLinks(pl) }",
            "\"📤 공유\"",
            "\"🔗 링크 복사\"",
            "PlaylistShare.linksOnly(",
            "setPrimaryClip("
        )) {
            assertTrue("MyPlaylistsActivity.kt 에 '$token' 배선이 필요합니다", list.contains(token))
        }
    }

    private fun source(relative: String): String {
        val dir = moduleDir() ?: return ""
        val file = File(dir, relative)
        return if (file.exists()) file.readText() else ""
    }

    private fun moduleDir(): File? {
        var current: File? = File(".").absoluteFile
        var guard = 0
        while (current != null && guard < 8) {
            if (File(current, "src/main/AndroidManifest.xml").exists()) return current
            val nested = File(current, "app/src/main/AndroidManifest.xml")
            if (nested.exists()) return File(current, "app")
            current = current.parentFile
            guard++
        }
        return null
    }
}
