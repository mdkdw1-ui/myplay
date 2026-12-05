package com.example.myplayer

import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch

class PlaylistActivity : AppCompatActivity() {

    private lateinit var adapter: TrackAdapter
    private lateinit var btnPlayAll: MaterialButton
    private var nextContinuation: String? = null
    private var loadingMore = false
    private var playlistId: String = ""
    private var startVideoId: String = ""

    private val currentList = mutableListOf<VideoItem>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_playlist)

        // "VL…" 이중 접두·URL 형태로 들어와도 한 번에 정리한다
        playlistId = YouTubePlaylist.normalizePlaylistId(intent.getStringExtra("PLAYLIST_ID") ?: "")
        startVideoId = intent.getStringExtra("VIDEO_ID") ?: ""
        val tvTitle = findViewById<TextView>(R.id.tvTitle)
        val tvStatus = findViewById<TextView>(R.id.tvStatus)
        val progress = findViewById<ProgressBar>(R.id.progress)
        val recycler = findViewById<RecyclerView>(R.id.recycler)
        btnPlayAll = findViewById(R.id.btnPlayAll)

        findViewById<View>(R.id.btnBack)?.setOnClickListener { finish() }

        // 불러오기 전에는 전체 재생 비활성
        btnPlayAll.isEnabled = false
        btnPlayAll.alpha = 0.5f
        btnPlayAll.setOnClickListener { playAllInMusicMode() }

        if (playlistId.isBlank()) {
            tvStatus.text = "재생목록 ID 없음"
            return
        }

        adapter = TrackAdapter { item ->
            // ★ 개별 영상 탭 → 비디오/음악 모드 선택 (재생목록 전체를 큐 컨텍스트로 전달)
            PlayModeChooser.show(this, item, currentList.toList())
        }
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        recycler.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy <= 0) return
                val lm = rv.layoutManager as LinearLayoutManager
                if (!loadingMore && nextContinuation != null && lm.findLastVisibleItemPosition() >= adapter.itemCount - 3) {
                    loadMore()
                }
            }
        })

        progress.visibility = View.VISIBLE
        tvStatus.text = "재생목록 불러오는 중..."

        lifecycleScope.launch {
            // RD…믹스 재생목록은 시작 영상이 있어야 목록을 가져올 수 있음
            val page = try {
                if (playlistId.startsWith("RD") && startVideoId.isNotBlank()) {
                    YouTubePlaylist.fetchMix(startVideoId, playlistId)
                } else {
                    YouTubePlaylist.fetch(playlistId)
                }
            } catch (e: Exception) {
                YouTubePlaylist.PlaylistPage("", emptyList(), null, "불러오기 실패: ${e.message}")
            }
            progress.visibility = View.GONE
            tvTitle.text = page.title.ifBlank { "재생목록" }
            // 0개일 때는 이유를 보여 준다 (네트워크/볼 수 없는 재생목록 등)
            tvStatus.text = when {
                page.videos.isNotEmpty() -> "${page.videos.size}개"
                !page.error.isNullOrBlank() -> page.error
                else -> "표시할 영상이 없습니다"
            }
            nextContinuation = page.continuation
            currentList.clear()
            currentList.addAll(page.videos)
            adapter.submit(page.videos)

            // 로딩이 끝나면 전체 재생 활성 (빈 목록은 탭 시 토스트 안내)
            btnPlayAll.isEnabled = true
            btnPlayAll.alpha = 1f
        }
    }

    /** 재생목록 전체를 음악 모드 대기열에 넣고 첫 곡부터 재생 */
    private fun playAllInMusicMode() {
        val items = currentList.toList()
        if (items.isEmpty()) {
            Toast.makeText(this, "재생할 곡이 없습니다", Toast.LENGTH_SHORT).show()
            return
        }
        val first = items.first()
        // 기존 재생목록 재생 방식과 동일: 큐에 전체 곡 저장 후 현재 곡 지정
        QueueManager.replace(
            this,
            items.map { HomeVideo(it.videoId, it.title, it.channel, it.thumbnail) },
            first.videoId
        )
        PlaybackWarmup.cancelAndWarmNow(first.videoId)
        try {
            startActivity(Intent(this, AudioPlayerActivity::class.java).apply {
                putExtra("VIDEO_ID", first.videoId)
                putExtra("VIDEO_TITLE", first.title)
                putExtra("VIDEO_CHANNEL", first.channel)
                putExtra("VIDEO_THUMB", first.thumbnail)
                putExtra("FROM_PLAYLIST", true)
            })
        } catch (e: Exception) {
            Toast.makeText(this, "음악 모드 실패: ${e.message}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadMore() {
        val token = nextContinuation ?: return
        loadingMore = true
        lifecycleScope.launch {
            val page = try {
                YouTubePlaylist.fetchMore(token)
            } catch (e: Exception) {
                YouTubePlaylist.PlaylistPage("", emptyList(), null, e.message ?: "")
            }
            nextContinuation = page.continuation
            currentList.addAll(page.videos)
            adapter.append(page.videos)
            loadingMore = false
        }
    }
}
