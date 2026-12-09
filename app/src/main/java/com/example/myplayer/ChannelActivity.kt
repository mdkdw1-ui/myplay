package com.example.myplayer

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ChannelActivity : AppCompatActivity() {

    private fun cdiag(msg: String) {
        android.util.Log.d("ChannelDiag", msg)
        try {
            val f = java.io.File(applicationContext.filesDir, "channel_diag.log")
            if (f.exists() && f.length() > 200_000) f.writeText("")
            val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US).format(java.util.Date())
            f.appendText("[$ts] $msg\n")
        } catch (_: Exception) {}
    }


    private lateinit var adapter: SearchAdapter
    private val loadedVideos = mutableListOf<VideoItem>()
    private var nextContinuation: String? = null
    private var loadingMore = false
    private var channelId: String = ""
    private var channelName: String = ""
    private var channelAvatar: String = ""
    private var channelSubs: String = ""
    private var isSearchMode = false
    private var currentSearchResults: List<VideoItem> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_channel)

        channelId = intent.getStringExtra("CHANNEL_ID") ?: ""
        channelName = intent.getStringExtra("CHANNEL_NAME") ?: ""

        cdiag("ChannelActivity onCreate: id=$channelId name=$channelName")

        if (channelId.isNotBlank() && !channelId.startsWith("UC")) {
            cdiag("channelId가 이름 형식 → resolve 필요")
            lifecycleScope.launch {
                try {
                    cdiag("YouTubeChannels.search 호출: $channelName")
                    val results = YouTubeChannels.search(channelName.ifBlank { channelId })
                    cdiag("search 결과: ${results.size}개 ids=${results.map { it.channelId.take(12) }}")
                    val match = results.firstOrNull { it.name == channelName || it.name == channelId }
                        ?: results.firstOrNull()
                    if (match != null && match.channelId.startsWith("UC")) {
                        cdiag("resolve 성공: ${match.channelId}")
                        val intent = intent.apply { putExtra("CHANNEL_ID", match.channelId) }
                        finish()
                        startActivity(intent)
                    } else {
                        cdiag("resolve 실패")
                    }
                } catch (e: Exception) {
                    cdiag("resolve err: ${e.message}")
                }
            }
        }
        val ivAvatar = findViewById<ImageView>(R.id.ivAvatar)
        val tvChannelName = findViewById<TextView>(R.id.tvChannelName)
        val tvSubscribers = findViewById<TextView>(R.id.tvSubscribers)
        val progress = findViewById<ProgressBar>(R.id.progress)
        val tvStatus = findViewById<TextView>(R.id.tvStatus)
        val recycler = findViewById<RecyclerView>(R.id.recycler)
        val btnSubscribe = findViewById<MaterialButton>(R.id.btnSubscribe)

        tvChannelName.text = channelName
        
        // ★ 롱프레스 → 진단 로그 보기
        tvChannelName.setOnLongClickListener {
            val f = java.io.File(applicationContext.filesDir, "channel_diag.log")
            val content = if (f.exists()) f.readText() else "(로그 없음)"
            val lines = content.lines().takeLast(100).joinToString("\n")
            androidx.appcompat.app.AlertDialog.Builder(this@ChannelActivity)
                .setTitle("채널 진단 로그 (마지막 100줄)")
                .setMessage(lines)
                .setPositiveButton("📋 복사") { _, _ ->
                    val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                        as android.content.ClipboardManager
                    cm.setPrimaryClip(android.content.ClipData.newPlainText("channel_log", content))
                    android.widget.Toast.makeText(this@ChannelActivity,
                        "로그가 클립보드에 복사됨", android.widget.Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("닫기", null)
                .setNeutralButton("🗑 지우기") { _, _ -> f.delete() }
                .show()
            true
        }

        adapter = SearchAdapter { item ->
            // ★ 동영상/음악 모드 선택 다이얼로그
            PlayModeChooser.show(this, item)
        }
        recycler.layoutManager = GridLayoutManager(this, 2)
        recycler.adapter = adapter

        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0) return
                val lm = rv.layoutManager as GridLayoutManager
                val lastVisible = lm.findLastVisibleItemPosition()
                val total = adapter.itemCount
                if (!isSearchMode && !loadingMore && nextContinuation != null && lastVisible >= total - 3) {
                    loadMore()
                }
            }
        })

        if (channelId.isBlank()) {
            tvStatus.text = "채널 ID 없음"
            tvStatus.visibility = View.VISIBLE
            btnSubscribe.visibility = View.GONE
            return
        }

        // 구독 상태 반영
        refreshSubscribeButton(btnSubscribe)

        btnSubscribe.setOnClickListener {
            toggleSubscribe()
        }

        // ★ 전체 재생
        findViewById<MaterialButton>(R.id.btnPlayAll)?.setOnClickListener {
            playAll()
        }
        setupChannelSearch()

        progress.visibility = View.VISIBLE
        tvStatus.visibility = View.VISIBLE
        tvStatus.text = "채널 정보 불러오는 중..."

        lifecycleScope.launch {
            val (info, page) = YouTubeChannel.fetch(channelId, channelName)
            progress.visibility = View.GONE

            if (info != null) {
                channelName = info.name.ifBlank { channelName }
                channelAvatar = info.avatar
                channelSubs = info.subscribers
                tvChannelName.text = channelName
                tvSubscribers.text = listOf(info.subscribers, info.videoCount)
                    .filter { it.isNotBlank() }.joinToString(" · ")
                if (info.avatar.isNotBlank()) {
                    Glide.with(ivAvatar).load(info.avatar).circleCrop().into(ivAvatar)
                }
            }

            nextContinuation = page.continuation
            cdiag("첫 페이지 저장: next=${nextContinuation?.take(50) ?: "null"}")
            // ★ 로그: 첫 페이지 결과 + continuation 유무
            android.util.Log.d("Channel", "fetch: videos=${page.videos.size} cont=${page.continuation?.take(40)} debug=${YouTubeChannel.lastDebug}")
            val status = if (page.videos.isEmpty()) "영상 없음"
                         else "${page.videos.size}개 (더: ${page.continuation != null})"
            tvStatus.text = status
            cdiag("fetch 결과: id=$channelId videos=${page.videos.size} cont=${page.continuation != null} debug=${YouTubeChannel.lastDebug}")
            adapter.submit(page.videos)
            loadedVideos.clear()
            loadedVideos.addAll(page.videos)
            android.util.Log.d("Channel",
                "초기 로드: ${page.videos.size}개, next=${page.continuation?.take(50)}")
        }
    }

    private fun refreshSubscribeButton(btn: MaterialButton) {
        if (channelId.isBlank()) return
        lifecycleScope.launch {
            val sub = withContext(Dispatchers.IO) {
                try {
                    HistoryDatabase.get(applicationContext).subscriptionDao()
                        .isSubscribed(channelId)
                } catch (e: Exception) { false }
            }
            if (sub) {
                btn.text = "구독중 ✓"
                btn.setBackgroundColor(0xFF26262A.toInt())
                btn.setTextColor(0xFFAAAAAA.toInt())
            } else {
                btn.text = "구독"
                btn.setBackgroundColor(0xFFFF2D55.toInt())
                btn.setTextColor(0xFFFFFFFF.toInt())
            }
        }
    }

    private fun toggleSubscribe() {
        if (channelId.isBlank()) return
        val btn = findViewById<MaterialButton>(R.id.btnSubscribe)
        lifecycleScope.launch {
            try {
                val dao = HistoryDatabase.get(applicationContext).subscriptionDao()
                val sub = withContext(Dispatchers.IO) { dao.isSubscribed(channelId) }
                if (sub) {
                    withContext(Dispatchers.IO) { dao.delete(channelId) }
                    Toast.makeText(this@ChannelActivity, "구독 해제", Toast.LENGTH_SHORT).show()
                } else {
                    withContext(Dispatchers.IO) {
                        dao.insert(
                            SubscriptionEntity(
                                channelId = channelId,
                                name = channelName,
                                avatar = channelAvatar,
                                subscribers = channelSubs,
                                subscribedAt = System.currentTimeMillis()
                            )
                        )
                    }
                    Toast.makeText(this@ChannelActivity, "구독! 홈에서 확인하세요", Toast.LENGTH_SHORT).show()
                }
                refreshSubscribeButton(btn)
            } catch (e: Exception) {
                Toast.makeText(this@ChannelActivity, "실패: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun playAll() {
        val list = if (isSearchMode) currentSearchResults else loadedVideos.toList()
        if (list.isEmpty()) {
            Toast.makeText(this, "재생할 영상이 없습니다", Toast.LENGTH_SHORT).show()
            return
        }

        QueueManager.clear(this)
        for (v in list) {
            QueueManager.add(this, HomeVideo(v.videoId, v.title, v.channel, v.thumbnail))
        }
        val first = list.first()
        QueueManager.setCurrent(this, first.videoId)

        startActivity(Intent(this, AudioPlayerActivity::class.java).apply {
            putExtra("VIDEO_ID", first.videoId)
            putExtra("VIDEO_TITLE", first.title)
            putExtra("VIDEO_CHANNEL", first.channel)
            putExtra("VIDEO_THUMB", first.thumbnail)
            putExtra("FROM_PLAYLIST", true)
        })
    }

    private fun loadMore() {
        val token = nextContinuation ?: return
        cdiag("loadMore 시작: token=${token.take(50)}")
        loadingMore = true
        lifecycleScope.launch {
            android.util.Log.d("Channel", "loadMore: token=${token.take(60)}...")
            val page = YouTubeChannel.fetchMore(token)
                cdiag("fetchMore 응답: videos=${page.videos.size}, next=${page.continuation?.take(50)}")
            nextContinuation = page.continuation

            // ★ 중복 제거 (같은 영상 여러 번 로드 방지)
            val existingIds = loadedVideos.map { it.videoId }.toSet()
            val newVideos = page.videos.filter { it.videoId !in existingIds }

            if (newVideos.isNotEmpty()) {
                adapter.append(newVideos)
                loadedVideos.addAll(newVideos)
            }

            loadingMore = false

            // ★★★ tvStatus 업데이트 (총 로드 개수 표시)
            val tvStatus = findViewById<TextView>(R.id.tvStatus)
            if (tvStatus != null) {
                val hasMore = page.continuation != null
                tvStatus.text = "${loadedVideos.size}개 (더: $hasMore)"
            }

            android.util.Log.d("Channel",
                "loadMore 완료: 신규=${newVideos.size}개, 총=${loadedVideos.size}개, " +
                "next=${page.continuation?.take(50)}")
        }
    }

    private fun setupChannelSearch() {
        val et = findViewById<android.widget.EditText>(R.id.etChannelSearch) ?: return
        val btn = findViewById<TextView>(R.id.btnChannelSearch) ?: return
        val clear = findViewById<TextView>(R.id.btnChannelSearchClear) ?: return

        et.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val q = s?.toString()?.trim().orEmpty()
                clear.visibility = if (q.isEmpty()) View.GONE else View.VISIBLE
                if (q.isEmpty()) {
                    isSearchMode = false
                    currentSearchResults = emptyList()
                    findViewById<TextView>(R.id.tvSectionTitle)?.text = "동영상"
                    findViewById<TextView>(R.id.tvStatus)?.text = "${loadedVideos.size}개 (더: ${nextContinuation != null})"
                    adapter.submit(loadedVideos.toList())
                } else {
                    isSearchMode = true
                    val local = loadedVideos.filter { it.title.contains(q, ignoreCase = true) }
                    currentSearchResults = local
                    findViewById<TextView>(R.id.tvSectionTitle)?.text = "채널 내 검색"
                    findViewById<TextView>(R.id.tvStatus)?.text = "불러온 영상 중 ${local.size}개 (검색 버튼으로 전체 탐색)"
                    adapter.submit(local)
                }
            }
        })

        et.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == android.view.inputmethod.EditorInfo.IME_ACTION_SEARCH) {
                runChannelSearch(et.text.toString().trim())
                true
            } else false
        }
        btn.setOnClickListener { runChannelSearch(et.text.toString().trim()) }
        clear.setOnClickListener { et.setText("") }
    }

    private fun runChannelSearch(query: String) {
        if (query.isBlank()) return
        val progress = findViewById<ProgressBar>(R.id.progress)
        val tvStatus = findViewById<TextView>(R.id.tvStatus)
        val imm = getSystemService(android.content.Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        imm?.hideSoftInputFromWindow(findViewById<View>(R.id.etChannelSearch)?.windowToken, 0)

        isSearchMode = true
        progress?.visibility = View.VISIBLE
        tvStatus?.visibility = View.VISIBLE
        tvStatus?.text = "'$query' 채널 내 검색 중..."

        lifecycleScope.launch {
            val merged = withContext(Dispatchers.IO) {
                val seen = linkedSetOf<String>()
                val out = mutableListOf<VideoItem>()
                for (v in loadedVideos) {
                    if (v.title.contains(query, ignoreCase = true) && seen.add(v.videoId)) out.add(v)
                }
                if (channelName.isNotBlank()) {
                    val searchRes = try { YouTubeSearch.search("$channelName $query") } catch (_: Exception) { emptyList() }
                    for (v in searchRes) {
                        if (v.isPlaylist || v.videoId.isBlank()) continue
                        if (isSameChannelName(v.channel, channelName) && seen.add(v.videoId)) out.add(v)
                    }
                }
                var pages = 0
                while (out.size < 15 && nextContinuation != null && pages < 4) {
                    pages++
                    val page = try { YouTubeChannel.fetchMore(nextContinuation!!) } catch (_: Exception) { break }
                    nextContinuation = page.continuation
                    val existing = loadedVideos.map { it.videoId }.toSet()
                    val added = page.videos.filter { it.videoId !in existing }
                    if (added.isNotEmpty()) loadedVideos.addAll(added)
                    for (v in page.videos) {
                        if (v.title.contains(query, ignoreCase = true) && seen.add(v.videoId)) out.add(v)
                    }
                }
                out
            }
            progress?.visibility = View.GONE
            if (!isSearchMode) return@launch
            currentSearchResults = merged
            findViewById<TextView>(R.id.tvSectionTitle)?.text = "채널 내 검색: \"$query\""
            tvStatus?.text = if (merged.isEmpty()) "'$query' 검색 결과 없음" else "채널 내 검색 결과 ${merged.size}개"
            adapter.submit(merged)
        }
    }

    private fun isSameChannelName(a: String, b: String): Boolean {
        fun norm(s: String) = s.lowercase()
            .replace(" - topic", "").replace("official", "")
            .replace(Regex("\\s+"), "").trim()
        val na = norm(a); val nb = norm(b)
        if (na.isBlank() || nb.isBlank()) return false
        return na == nb || (na.length >= 2 && nb.length >= 2 && (na.contains(nb) || nb.contains(na)))
    }
}
