package com.example.myplayer

/**
 * v1.985: 내 플레이리스트를 공유·링크 복사용 글로 정리합니다.
 *
 * Android 클래스에 기대지 않는 순수 Kotlin 이라 JVM 단위 테스트로 검증합니다.
 * 공유 본문은 머리글("🎵 이름 (N곡)") + 번호·제목 + 유튜브 링크 순서입니다.
 */
object PlaylistShare {

    data class Track(val title: String, val videoId: String)

    /** 유튜브 링크. 영상 ID 가 비어 있으면 빈 문자열. */
    fun url(videoId: String): String {
        val id = videoId.trim()
        return if (id.isEmpty()) "" else "https://www.youtube.com/watch?v=$id"
    }

    /** 줄바꿈(CRLF 포함)을 공백 하나로 합칩니다. */
    private fun flatten(raw: String): String =
        raw.replace("\r\n", " ").replace('\n', ' ').replace('\r', ' ').trim()

    /** 공유 시트에 넣을 본문. 트랙이 없으면 머리글만 남깁니다. */
    fun formatText(name: String, tracks: List<Track>): String {
        val safeName = flatten(name).ifEmpty { "플레이리스트" }
        val sb = StringBuilder()
        sb.append("🎵 ").append(safeName).append(" (").append(tracks.size).append("곡)")
        tracks.forEachIndexed { index, track ->
            val title = flatten(track.title).ifEmpty { "제목 없음" }
            sb.append('\n').append(index + 1).append(". ").append(title)
            val link = url(track.videoId)
            if (link.isNotEmpty()) sb.append('\n').append("   ").append(link)
        }
        return sb.toString()
    }

    /** 클립보드용 링크 목록: 한 줄에 하나씩. 링크가 없으면 빈 문자열. */
    fun linksOnly(tracks: List<Track>): String =
        tracks.map { url(it.videoId) }.filter { it.isNotEmpty() }.joinToString("\n")
}
