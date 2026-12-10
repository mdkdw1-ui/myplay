package com.example.myplayer

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object LocalTasteRecommender {

    private const val TAG = "LocalTasteRec"
    private const val CACHE_PREFS = "local_rec_cache"
    private const val CACHE_TTL_MS = 6L * 3600 * 1000

    data class SeedTrack(
        val videoId: String,
        val rawTitle: String,
        val artist: String,
        val cleanTitle: String,
        val channel: String,
        val score: Double
    )

    data class CandidateTrack(
        val artist: String,
        val title: String,
        val reason: String,
        val score: Double
    )

    private val NON_MUSIC_WORDS = listOf(
        "브이로그", "vlog", "일상", "게임", "game", "먹방", "mukbang",
        "리뷰", "review", "언박싱", "unboxing", "뉴스", "news", "시사", "정치",
        "강의", "강연", "스터디", "요리", "레시피", "다큐", "documentary",
        "인터뷰", "interview", "토크", "예능", "드라마", "하이라이트", "썰",
        "부동산", "주식", "코인", "축구", "야구", "shorts"
    )

    private val COMPILATION_WORDS = listOf(
        "1시간", "2시간", "3시간", "hours", "1hour", "모음", "노래모음", "노래 모음",
        "곡 모음", "플레이리스트", "playlist", "메들리", "medley", "연속듣기", "연속 재생", "전곡"
    )

    private val VERSION_NOISE_WORDS = listOf(
        "karaoke", "instrumental", "inst.", "mr ", " mr", "노래방", "반주",
        "piano cover", "피아노 커버", "8-bit", "lullaby", "sped up", "slowed", "reverb"
    )

    suspend fun recommend(
        context: Context,
        max: Int = 18,
        forceRefresh: Boolean = false
    ): List<VideoItem> = withContext(Dispatchers.IO) {
        val db = HistoryDatabase.get(context.applicationContext)
        val history = try { db.historyDao().getAllOnce() } catch (_: Exception) { emptyList() }
        if (history.isEmpty()) return@withContext emptyList()

        val bookmarks = try { db.bookmarkDao().getAll().first() } catch (_: Exception) { emptyList() }
        val disliked = context.getSharedPreferences("audio_prefs", Context.MODE_PRIVATE)
            .getStringSet("disliked_ids", emptySet()) ?: emptySet()

        val playedIds = history.map { it.videoId }.toSet() + disliked
        val playedKeys = buildPlayedKeys(history, bookmarks)

        if (!forceRefresh) {
            loadValidCache(context, playedIds, playedKeys)?.let { cached ->
                if (cached.size >= minOf(6, max)) {
                    Log.d(TAG, "cache hit: ${cached.size}")
                    return@withContext cached.take(max)
                }
            }
        }

        val seeds = buildTopSeeds(history, bookmarks, disliked)
        if (seeds.isEmpty()) return@withContext emptyList()

        val collectedArtists = linkedSetOf<String>()
        val candidates = collectExternalCandidates(seeds, playedKeys, collectedArtists, forceRefresh)
        val resolved = resolveCandidatesToYouTube(candidates, seeds, playedIds, playedKeys, max, forceRefresh)
        if (resolved.isNotEmpty()) saveCache(context, resolved, collectedArtists.toList())
        resolved.take(max)
    }

    enum class TrackLang { KR, EN, OTHER }

    private fun detectTrackLang(artist: String, title: String, channel: String = ""): TrackLang {
        val text = "$artist $title"
        if (text.any { it in '\uAC00'..'\uD7AF' || it in '\u3130'..'\u318F' }) return TrackLang.KR
        val otherScript = text.any { c ->
            c in '\u3040'..'\u30FF' || c in '\u4E00'..'\u9FFF' ||
            c in '\u0900'..'\u0D7F' || c in '\u0600'..'\u06FF' ||
            c in '\u0400'..'\u04FF' || c in '\u0E00'..'\u0E7F'
        }
        if (otherScript) return TrackLang.OTHER
        val lower = "$artist $title $channel".lowercase()
        if (Regex("[àâæçéèêëîïôœùûüÿñãõß]").containsMatchIn(lower)) return TrackLang.OTHER
        val foreignWord = Regex("\\b(amour|chanson|coeur|soleil|nuit|fleur|c'est|dans|pour|avec|vous|sans|dil|pyaar|ishq|tera|mera|mere|tum|kahani|mohabbat|zindagi|bollywood|sanam|corazon|amor|vida|quiero|siempre|noche|cancion|bailar|ciao|amore|bella|ti amo|liebe)\\b")
        if (foreignWord.containsMatchIn(lower)) return TrackLang.OTHER
        return TrackLang.EN
    }

    private fun buildTopSeeds(
        history: List<HistoryEntity>,
        bookmarks: List<BookmarkEntity>,
        disliked: Set<String>
    ): List<SeedTrack> {
        val now = System.currentTimeMillis()
        val bookmarkIds = bookmarks.map { it.videoId }.toSet()
        val artistFreq = mutableMapOf<String, Int>()
        val parsed = mutableListOf<SeedTrack>()

        for (h in history) {
            if (h.videoId in disliked) continue
            if (h.durationMs > 60_000L && h.positionMs in 1L..20_000L) continue
            if (isNonMusicVideo(h.title, h.channel)) continue
            val (artist, song) = extractArtistAndTitle(h.title, h.channel)
            if (artist.isBlank() && song.isBlank()) continue
            val artKey = normalizeText(artist)
            if (artKey.isNotBlank()) artistFreq[artKey] = (artistFreq[artKey] ?: 0) + 1

            var score = 1.0
            if ((h.durationMs > 0 && h.progressPercent >= 65) || h.positionMs >= 120_000L) score += 3.0
            else if (h.durationMs > 0 && h.progressPercent < 25) score -= 0.4
            if (h.videoId in bookmarkIds) score += 4.0
            val ageDays = (now - h.watchedAt) / (24.0 * 3600 * 1000)
            score += when { ageDays <= 7.0 -> 2.0; ageDays <= 30.0 -> 1.0; else -> 0.4 }
            val lowerTitle = h.title.lowercase()
            if (h.durationMs > 18 * 60_000L || COMPILATION_WORDS.any { lowerTitle.contains(it) }) score *= 0.35

            parsed.add(SeedTrack(h.videoId, h.title, artist, song, h.channel, score))
        }

        val boosted = parsed.map { s ->
            val freq = artistFreq[normalizeText(s.artist)] ?: 1
            s.copy(score = s.score + minOf(freq - 1, 5) * 0.6)
        }.sortedByDescending { it.score }

        val picked = mutableListOf<SeedTrack>()
        val perArtistCount = mutableMapOf<String, Int>()
        for (s in boosted) {
            val k = normalizeText(s.artist.ifBlank { s.cleanTitle })
            val cnt = perArtistCount[k] ?: 0
            if (cnt >= 2) continue
            perArtistCount[k] = cnt + 1
            picked.add(s)
            if (picked.size >= 6) break
        }
        return picked
    }

    private suspend fun collectExternalCandidates(
        seeds: List<SeedTrack>,
        playedKeys: Set<String>,
        collectedArtists: MutableSet<String>,
        shuffle: Boolean
    ): List<CandidateTrack> = coroutineScope {
        val candidateMap = linkedMapOf<String, CandidateTrack>()
        val seedArtistsNorm = seeds.map { normalizeText(it.artist) }.filter { it.isNotBlank() }.toSet()

        val perSeedLists = seeds.take(5).map { seed ->
            async {
                withTimeoutOrNull(4500L) { fetchDeezerForSeed(seed, shuffle) }
                    ?: (emptyList<String>() to emptyList())
            }
        }.awaitAll()

        for ((relArtists, tracks) in perSeedLists) {
            for (ra in relArtists) if (normalizeText(ra) !in seedArtistsNorm) collectedArtists.add(ra)
            for (c in tracks) {
                if (isNoiseTrack(c.title, "")) continue
                if (isAlreadyPlayedSong(c.artist, c.title, playedKeys)) continue
                val key = "${normalizeText(c.artist)}|${normalizeText(c.title)}"
                if (key.length < 3) continue
                val prev = candidateMap[key]
                if (prev == null || c.score > prev.score) candidateMap[key] = c
            }
        }

        val grouped = candidateMap.values.sortedByDescending { c -> c.score + if (detectTrackLang(c.artist, c.title) == TrackLang.OTHER) -50.0 else 0.0 }
            .groupBy { normalizeText(it.artist) }.values.map { it.toMutableList() }.toMutableList()
        if (shuffle) grouped.shuffle()

        val interleaved = mutableListOf<CandidateTrack>()
        while (grouped.isNotEmpty() && interleaved.size < 36) {
            val it = grouped.iterator()
            while (it.hasNext()) {
                val bucket = it.next()
                if (bucket.isNotEmpty()) interleaved.add(bucket.removeAt(0))
                if (bucket.isEmpty()) it.remove()
            }
        }
        interleaved
    }

    private fun fetchDeezerForSeed(seed: SeedTrack, shuffle: Boolean): Pair<List<String>, List<CandidateTrack>> {
        val seedWantNoise = VERSION_NOISE_WORDS.any { seed.rawTitle.lowercase().contains(it) }
        var matchedArtistId = 0L
        var matchedArtistName = seed.artist
        val queries = linkedSetOf<String>()
        if (seed.artist.isNotBlank() && seed.cleanTitle.isNotBlank()) queries.add("${seed.artist} ${seed.cleanTitle}")
        if (seed.cleanTitle.isNotBlank()) queries.add(seed.cleanTitle)

        for (q in queries) {
            val encoded = URLEncoder.encode(q, "UTF-8")
            val data = httpGetJson("https://api.deezer.com/search/track?q=$encoded&limit=5")?.optJSONArray("data") ?: continue
            for (i in 0 until data.length()) {
                val t = data.optJSONObject(i) ?: continue
                if (!seedWantNoise && isNoiseTrack(t.optString("title"), seed.rawTitle)) continue
                val art = t.optJSONObject("artist") ?: continue
                val aid = art.optLong("id", 0L)
                val aname = art.optString("name")
                if (aid > 0L && aname.isNotBlank()) { matchedArtistId = aid; matchedArtistName = aname; break }
            }
            if (matchedArtistId > 0L) break
        }

        if (matchedArtistId == 0L && seed.artist.isNotBlank()) {
            val candName = resolveMusicBrainzAlias(seed.artist) ?: seed.artist
            val encoded = URLEncoder.encode(candName, "UTF-8")
            val aData = httpGetJson("https://api.deezer.com/search/artist?q=$encoded&limit=5")?.optJSONArray("data")
            if (aData != null) {
                var bestFans = -1L
                for (i in 0 until aData.length()) {
                    val a = aData.optJSONObject(i) ?: continue
                    val nm = a.optString("name")
                    val fans = a.optLong("nb_fan", 0L)
                    if (nm.equals(candName, ignoreCase = true)) {
                        matchedArtistId = a.optLong("id", 0L); matchedArtistName = nm; break
                    }
                    if (fans > bestFans && nm.contains(candName, ignoreCase = true)) {
                        bestFans = fans; matchedArtistId = a.optLong("id", 0L); matchedArtistName = nm
                    }
                }
            }
        }
        if (matchedArtistId == 0L) return emptyList<String>() to emptyList()

        val relNames = mutableListOf<String>()
        val candidates = mutableListOf<CandidateTrack>()
        httpGetJson("https://api.deezer.com/artist/$matchedArtistId/top?limit=8")?.optJSONArray("data")?.let { arr ->
            for (i in 0 until arr.length()) {
                val t = arr.optJSONObject(i) ?: continue
                val title = t.optString("title")
                val artName = t.optJSONObject("artist")?.optString("name")?.ifBlank { matchedArtistName } ?: matchedArtistName
                if (title.isNotBlank()) candidates.add(CandidateTrack(artName, title, "$matchedArtistName 다른 곡", seed.score + 2.0 - i * 0.15))
            }
        }

        val relArr = httpGetJson("https://api.deezer.com/artist/$matchedArtistId/related?limit=8")?.optJSONArray("data")
        if (relArr != null) {
            val relList = mutableListOf<Pair<Long, String>>()
            for (i in 0 until relArr.length()) {
                val r = relArr.optJSONObject(i) ?: continue
                val rid = r.optLong("id", 0L); val rname = r.optString("name")
                if (rid > 0L && rname.isNotBlank()) { relNames.add(rname); relList.add(rid to rname) }
            }
            if (shuffle && relList.size > 3) relList.shuffle()
            for ((idx, pair) in relList.take(3).withIndex()) {
                val topArr = httpGetJson("https://api.deezer.com/artist/${pair.first}/top?limit=5")?.optJSONArray("data") ?: continue
                for (j in 0 until topArr.length()) {
                    val title = topArr.optJSONObject(j)?.optString("title") ?: ""
                    if (title.isNotBlank()) candidates.add(CandidateTrack(pair.second, title, "$matchedArtistName 스타일", seed.score + 2.5 - idx * 0.35 - j * 0.15))
                }
            }
        }
        return relNames to candidates
    }

    private fun resolveMusicBrainzAlias(artist: String): String? = try {
        val enc = URLEncoder.encode(artist, "UTF-8")
        val json = httpGetJson("https://musicbrainz.org/ws/2/artist/?query=$enc&fmt=json&limit=2", "MyPlayer/1.0 (https://github.com/mdkdw1-ui/myplay)")
        json?.optJSONArray("artists")?.optJSONObject(0)?.optString("name")?.takeIf { it.isNotBlank() }
    } catch (_: Exception) { null }

    private suspend fun resolveCandidatesToYouTube(
        candidates: List<CandidateTrack>,
        seeds: List<SeedTrack>,
        playedIds: Set<String>,
        playedKeys: Set<String>,
        max: Int,
        shuffle: Boolean
    ): List<VideoItem> = coroutineScope {
        val out = mutableListOf<VideoItem>()
        val usedIds = playedIds.toMutableSet()
        val usedKeys = playedKeys.toMutableSet()
        val otherSeeds = seeds.count { detectTrackLang(it.artist, it.cleanTitle, it.channel) == TrackLang.OTHER }
        val maxOther = if (otherSeeds >= maxOf(2, (seeds.size + 1) / 2)) max else 1
        var otherCount = 0
        val candidateList = (if (shuffle) candidates.take(max + 10).shuffled() else candidates)
            .sortedBy { if (detectTrackLang(it.artist, it.title) == TrackLang.OTHER) 1 else 0 }

        for (chunk in candidateList.take(max + 12).chunked(5)) {
            if (out.size >= max) break
            val found = chunk.map { cand ->
                async {
                    val res = withTimeoutOrNull(4500L) {
                        try { YouTubeSearch.search("${cand.artist} ${cand.title}") } catch (_: Exception) { emptyList() }
                    } ?: emptyList()
                    pickBestSingleTrack(res, cand.title, usedIds, usedKeys)
                }
            }.awaitAll()

            for (v in found) {
                if (v == null || v.videoId in usedIds) continue
                val (vArt, vTitle) = extractArtistAndTitle(v.title, v.channel)
                if (isAlreadyPlayedSong(vArt, vTitle, usedKeys)) continue
                val lang = detectTrackLang(vArt.ifBlank { v.channel }, vTitle.ifBlank { v.title }, v.channel)
                if (lang == TrackLang.OTHER) {
                    if (otherCount >= maxOther) continue
                    otherCount++
                }
                usedIds.add(v.videoId); addSongKeys(vArt, vTitle, usedKeys); out.add(v)
                if (out.size >= max) break
            }
        }

        if (out.size < minOf(8, max)) {
            val queries = linkedSetOf<String>()
            for (s in seeds.take(4)) {
                if (s.artist.isNotBlank()) { queries.add("${s.artist} 대표곡"); queries.add("${s.artist} 라이브") }
                for (kw in DiversityRadio.inferKeywords(s.rawTitle, s.channel).take(2)) queries.add("$kw 명곡")
            }
            val fallbackResults = queries.take(6).map { q ->
                async { withTimeoutOrNull(4500L) { try { YouTubeSearch.search(q) } catch (_: Exception) { emptyList() } } ?: emptyList() }
            }.awaitAll()

            for (list in fallbackResults) {
                for (v in list) {
                    if (out.size >= max) break
                    if (v.isPlaylist || v.videoId in usedIds || isNonMusicVideo(v.title, v.channel)) continue
                    val durSec = parseDurationSeconds(v.duration)
                    if (durSec in 1..44 || durSec > 660) continue
                    val lower = v.title.lowercase()
                    if (COMPILATION_WORDS.any { lower.contains(it) }) continue
                    val (vArt, vTitle) = extractArtistAndTitle(v.title, v.channel)
                    if (isAlreadyPlayedSong(vArt, vTitle, usedKeys)) continue
                    val lang = detectTrackLang(vArt.ifBlank { v.channel }, vTitle.ifBlank { v.title }, v.channel)
                    if (lang == TrackLang.OTHER) {
                        if (otherCount >= maxOther) continue
                        otherCount++
                    }
                    usedIds.add(v.videoId); addSongKeys(vArt, vTitle, usedKeys); out.add(v)
                }
                if (out.size >= max) break
            }
        }
        out
    }

    private fun pickBestSingleTrack(
        results: List<VideoItem>,
        targetTitle: String,
        usedIds: Set<String>,
        usedKeys: Set<String>
    ): VideoItem? {
        val normTitle = normalizeText(targetTitle)
        var best: VideoItem? = null
        var bestScore = Int.MIN_VALUE
        for (v in results.take(8)) {
            if (v.isPlaylist || v.videoId.isBlank() || v.videoId in usedIds || isNonMusicVideo(v.title, v.channel)) continue
            val lower = v.title.lowercase()
            if (COMPILATION_WORDS.any { lower.contains(it) }) continue
            val durSec = parseDurationSeconds(v.duration)
            if (durSec in 1..44 || durSec > 660) continue
            val (vArt, vTitle) = extractArtistAndTitle(v.title, v.channel)
            if (isAlreadyPlayedSong(vArt, vTitle, usedKeys)) continue

            var s = 0
            if (normTitle.isNotBlank() && normalizeText(v.title).contains(normTitle)) s += 5
            if (v.channel.contains("- Topic")) s += 4
            if (lower.contains("official") || lower.contains("audio") || lower.contains("가사") || lower.contains("lyrics")) s += 2
            if (isNoiseTrack(v.title, targetTitle)) s -= 6
            if (durSec in 90..420) s += 2
            if (s > bestScore) { bestScore = s; best = v }
        }
        return best
    }

    private fun buildPlayedKeys(history: List<HistoryEntity>, bookmarks: List<BookmarkEntity>): MutableSet<String> {
        val keys = mutableSetOf<String>()
        for (h in history) { val (a, t) = extractArtistAndTitle(h.title, h.channel); addSongKeys(a, t, keys) }
        for (b in bookmarks) { val (a, t) = extractArtistAndTitle(b.title, b.channel); addSongKeys(a, t, keys) }
        return keys
    }

    private fun addSongKeys(artist: String, title: String, out: MutableSet<String>) {
        val nt = normalizeText(title); val na = normalizeText(artist)
        if (nt.length >= 2) out.add("t:$nt")
        if (na.isNotBlank() && nt.isNotBlank()) out.add("at:$na|$nt")
    }

    private fun isAlreadyPlayedSong(artist: String, title: String, playedKeys: Set<String>): Boolean {
        val nt = normalizeText(title); val na = normalizeText(artist)
        return (nt.length >= 2 && "t:$nt" in playedKeys) || (na.isNotBlank() && nt.isNotBlank() && "at:$na|$nt" in playedKeys)
    }

    fun extractArtistAndTitle(rawTitle: String, rawChannel: String): Pair<String, String> {
        val t = rawTitle.trim()
            .replace(Regex("^\\[[^\\]]*\\]\\s*"), "").replace(Regex("^【[^】]*】\\s*"), "")
            .replace(Regex("(?i)^MV\\s*[:\\-]\\s*"), "").replace(Regex("\\[[^\\]]*\\]"), " ").replace(Regex("【[^】]*】"), " ")
            .replace(Regex("(?i)\\((official|mv|music video|lyric|lyrics|가사|live|audio|remaster[^)]*|ver\\.?[^)]*|m/v)[^)]*\\)"), " ")
            .replace(Regex("(?i)\\s+(official\\s*(music\\s*)?(video|audio)|lyrics?|가사\\s*포함|m/v)\\b.*"), "")
            .replace(Regex("\\s+"), " ").trim()
        val channelClean = cleanChannel(rawChannel)
        val dash = Regex("^(.+?)\\s*[-–—]\\s*(.+)$").find(t)
        if (dash != null) {
            val left = cleanArtistPiece(dash.groupValues[1]); val right = cleanTitlePiece(dash.groupValues[2])
            if (left.isNotBlank() && right.isNotBlank()) {
                return if (channelClean.isNotBlank() && normalizeText(right).contains(normalizeText(channelClean)) && !normalizeText(left).contains(normalizeText(channelClean)))
                    cleanArtistPiece(dash.groupValues[2]) to cleanTitlePiece(dash.groupValues[1])
                else left to right
            }
        }
        return channelClean to cleanTitlePiece(t)
    }

    private fun cleanArtistPiece(s: String): String = s.trim()
        .split(Regex("(?i)\\s+(feat\\.?|ft\\.?|with|x)\\s+"))[0].trim()
        .replace(Regex("\\([^)]*\\)"), "").trim().let { if (it.length in 1..45) it else "" }

    private fun cleanTitlePiece(s: String): String = s.trim()
        .replace(Regex("(?i)\\((feat\\.?|ft\\.?|prod\\.?)[^)]*\\)"), "")
        .replace(Regex("(?i)\\s+(feat\\.?|ft\\.?)\\s+.*$"), "")
        .replace(Regex("\\([^)]*\\)"), "").replace(Regex("\\s+"), " ").trim()

    private fun cleanChannel(channel: String): String {
        var c = channel.trim()
        for (s in listOf(" - Topic", " Official", " OFFICIAL", " VEVO", " Music", " MUSIC", " Official Channel", " Official YouTube Channel")) {
            if (c.endsWith(s)) c = c.removeSuffix(s).trim()
        }
        return if (c.equals("Various Artists", ignoreCase = true)) "" else c
    }

    private fun normalizeText(s: String): String =
        s.lowercase().replace(Regex("\\([^)]*\\)"), "").replace(Regex("\\[[^\\]]*\\]"), "").replace(Regex("[^a-z0-9가-힣]"), "")

    private fun isNonMusicVideo(title: String, channel: String): Boolean {
        val text = "$title $channel".lowercase()
        if (!NON_MUSIC_WORDS.any { text.contains(it) }) return false
        return listOf("가사", "lyrics", "lyric", "m/v", "mv", "official audio", "ost", "- topic").none { text.contains(it) }
    }

    private fun isNoiseTrack(title: String, seedRaw: String): Boolean {
        val lower = title.lowercase(); val seedLower = seedRaw.lowercase()
        return VERSION_NOISE_WORDS.any { w -> lower.contains(w) && !seedLower.contains(w) }
    }

    private fun parseDurationSeconds(dur: String): Int {
        val parts = dur.trim().split(":").mapNotNull { it.toIntOrNull() }
        return when (parts.size) { 2 -> parts[0] * 60 + parts[1]; 3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]; else -> -1 }
    }

    private fun httpGetJson(urlStr: String, userAgent: String = "MyPlayer/1.0"): JSONObject? {
        var conn: HttpURLConnection? = null
        return try {
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"; connectTimeout = 3500; readTimeout = 4000
                setRequestProperty("User-Agent", userAgent); setRequestProperty("Accept", "application/json")
            }
            if (conn.responseCode !in 200..299) null else JSONObject(conn.inputStream.bufferedReader().use(BufferedReader::readText))
        } catch (_: Exception) { null } finally { try { conn?.disconnect() } catch (_: Exception) {} }
    }

    private fun loadValidCache(context: Context, playedIds: Set<String>, playedKeys: Set<String>): List<VideoItem>? {
        val prefs = context.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE)
        if (System.currentTimeMillis() - prefs.getLong("cached_at", 0L) > CACHE_TTL_MS) return null
        val raw = prefs.getString("items_json_v2", null) ?: return null
        return try {
            val arr = JSONArray(raw); val list = mutableListOf<VideoItem>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val vid = o.optString("videoId"); val title = o.optString("title"); val ch = o.optString("channel")
                if (vid.isBlank() || vid in playedIds) continue
                val (a, t) = extractArtistAndTitle(title, ch)
                if (isAlreadyPlayedSong(a, t, playedKeys)) continue
                list.add(VideoItem(vid, title, ch, o.optString("thumbnail"), o.optString("duration")))
            }
            list
        } catch (_: Exception) { null }
    }

    private fun saveCache(context: Context, items: List<VideoItem>, artists: List<String>) {
        try {
            val arr = JSONArray()
            for (v in items) arr.put(JSONObject().apply {
                put("videoId", v.videoId); put("title", v.title); put("channel", v.channel)
                put("thumbnail", v.thumbnail); put("duration", v.duration)
            })
            val artArr = JSONArray(); artists.take(20).forEach { artArr.put(it) }
            context.getSharedPreferences(CACHE_PREFS, Context.MODE_PRIVATE).edit()
                .putLong("cached_at", System.currentTimeMillis())
                .putString("items_json_v2", arr.toString())
                .putString("similar_artists_json", artArr.toString()).apply()
        } catch (_: Exception) {}
    }
}
