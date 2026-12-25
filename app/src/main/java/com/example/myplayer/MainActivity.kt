package com.example.myplayer

import android.Manifest
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class MainActivity : AppCompatActivity() {

    private lateinit var historyAdapter: HorizontalVideoAdapter
    private lateinit var relatedAdapter: HorizontalVideoAdapter
    private lateinit var channelAdapter: ChannelAdapter
    private lateinit var bookmarkAdapter: HorizontalVideoAdapter
    private lateinit var downloadsAdapter: HorizontalVideoAdapter
    private val downloadsMap = mutableMapOf<String, DownloadEntity>()
    private var currentRecommended: List<VideoItem> = emptyList()
    private var isLoadingRecommendations = false
    private lateinit var subAdapter: ChannelAdapter
    private lateinit var etHomeSearch: EditText

    private fun ensureServerAuthGate(): Boolean {
        // ★ 1.478: prefs 예외 대비 try-catch
        try {
            val prefs = getSharedPreferences("server_auth", MODE_PRIVATE)
            val existing = prefs.getString("jwt", null)
            android.util.Log.d("MainAuth", "gate: existing jwt len=${existing?.length ?: 0}")
            if (!existing.isNullOrBlank()) return true
        } catch (e: Throwable) {
            android.util.Log.e("MainAuth", "gate err: ${e.message}")
        }
        android.os.Handler(android.os.Looper.getMainLooper()).post { if (!isFinishing && !isDestroyed) showPinDialog() }
        return false
    }

    private fun showPinDialog() {
        if (isFinishing || isDestroyed) return
        val input = android.widget.EditText(this).apply {
            hint = "서버 PIN 입력"
            setPadding(40, 30, 40, 30)
        }
        val dialog = androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("🔐 서버 인증")
            .setMessage("WARP+POT 서버 PIN을 입력하세요")
            .setView(input)
            .setCancelable(false)
            .create()

        dialog.setButton(
            android.content.DialogInterface.BUTTON_POSITIVE, "확인"
        ) { _, _ ->
            val pin = input.text.toString().trim()
            if (pin.isEmpty()) return@setButton
            lifecycleScope.launch {
                val ok = requestJwtForPin(pin)
                runOnUiThread {
                    try { dialog.dismiss() } catch (_: Throwable) {}
                    if (ok) {
                        Toast.makeText(this@MainActivity, "✅ 인증 완료", Toast.LENGTH_SHORT).show()
                        // recreate() 대신 명시적 재시작 (생명주기 안전)
                        val intent = this@MainActivity.intent
                        finish()
                        overridePendingTransition(0, 0)
                        startActivity(intent)
                        overridePendingTransition(0, 0)
                    } else {
                        Toast.makeText(this@MainActivity, "❌ PIN 오류", Toast.LENGTH_LONG).show()
                        // dialog 닫은 후 다음 프레임에서 새로 띄움
                        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                            if (!isFinishing && !isDestroyed) showPinDialog()
                        }, 300)
                    }
                }
            }
        }
        dialog.show()
    }

    private suspend fun requestJwtForPin(pin: String): Boolean = withContext(Dispatchers.IO) {
        try {
            val conn = java.net.URL("${ServerConfig.get()}/auth").openConnection() as java.net.HttpURLConnection
            conn.connectTimeout = 10000
            conn.readTimeout = 15000
            conn.requestMethod = "POST"
            conn.setRequestProperty("Content-Type", "application/json")
            conn.doOutput = true
            conn.outputStream.use { it.write(org.json.JSONObject().apply { put("pin", pin) }.toString().toByteArray()) }
            if (conn.responseCode !in 200..299) {
                android.util.Log.w("MainAuth", "auth HTTP ${conn.responseCode}")
                return@withContext false
            }
            val token = org.json.JSONObject(conn.inputStream.bufferedReader().use { it.readText() }).optString("token", "")
            if (token.isBlank()) return@withContext false
            getSharedPreferences("server_auth", MODE_PRIVATE).edit().putString("jwt", token).apply()
            android.util.Log.d("MainAuth", "jwt saved len=${token.length}")
            true
        } catch (e: Exception) {
            android.util.Log.e("MainAuth", "auth err: ${e.message}", e)
            false
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // ★ MyPlayer 텍스트 그라디에이션 적용
        try {
            val tvTitle = findViewById<android.widget.TextView>(R.id.tvMyPlayerTitle)
            tvTitle?.let { tv ->
                val paint = tv.paint
                val width = paint.measureText(tv.text.toString())
                val colors = intArrayOf(
                    0xFFFFD700.toInt(), // 골드(밝은 노랑)
                    0xFFFF69B4.toInt(), // 핫핑크
                    0xFF9370DB.toInt()  // 미디엄 퍼플
                )
                val shader = android.graphics.LinearGradient(
                    0f, 0f, width, tv.textSize,
                    colors, null,
                    android.graphics.Shader.TileMode.CLAMP
                )
                tv.paint.shader = shader
                tv.invalidate()
            }
        } catch (e: Exception) {
            android.util.Log.e("MainActivity", "그라디에이션 적용 실패: ${e.message}")
        }


        val authed = ensureServerAuthGate()
        // early return 제거 — lateinit 미초기화로 인한 onResume NPE 방지
        // (authed=false여도 모든 adapter/뷰 초기화는 진행, 데이터 로드만 스킵)

        BottomNavHelper.setup(this, BottomNavHelper.TAB_VIDEO)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED) {
                ActivityCompat.requestPermissions(
                    this, arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
            }
        }

        etHomeSearch = findViewById(R.id.etHomeSearch)
        etHomeSearch.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEARCH) {
                val q = etHomeSearch.text.toString().trim()
                if (q.isEmpty()) {
                    Toast.makeText(this, "검색어를 입력하세요", Toast.LENGTH_SHORT).show()
                } else {
                    RecentSearches.add(this, q)
                    etHomeSearch.setText("")
                    startActivity(Intent(this, SearchActivity::class.java).putExtra("QUERY", q))
                }
                true
            } else false
        }
        findViewById<View>(R.id.btnStartSearch).setOnClickListener { etHomeSearch.requestFocus() }
        // 배경 그라데이션
        val rootLayout = findViewById<View>(R.id.rootScroll)
        val appPref = getSharedPreferences("app_prefs", MODE_PRIVATE)
        val savedGrad = appPref.getString("home_gradient", "red") ?: "red"
        applyHomeGradient(rootLayout, savedGrad)

        findViewById<View>(R.id.btnTheme).setOnClickListener {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("🎨 디자인 설정")
                .setItems(arrayOf("배경 테마", "카드 크기")) { _, which ->
                    when (which) {
                        0 -> {
                            val options = arrayOf("🔴 빨강 (기본)", "🔵 파랑", "🟢 초록", "🟣 보라")
                            val keys = arrayOf("red", "blue", "green", "purple")
                            androidx.appcompat.app.AlertDialog.Builder(this)
                                .setItems(options) { _, i ->
                                    appPref.edit().putString("home_gradient", keys[i]).apply()
                                    applyHomeGradient(rootLayout, keys[i])
                                }.show()
                        }
                        1 -> {
                            androidx.appcompat.app.AlertDialog.Builder(this)
                                .setItems(arrayOf("작게", "보통 (기본)", "크게")) { _, i ->
                                    val key = when (i) { 0 -> "small"; 2 -> "large"; else -> "medium" }
                                    appPref.edit().putString("card_size", key).apply()
                                    recreate()
                                }.show()
                        }
                    }
                }
                .show()
        }
        findViewById<View>(R.id.btnSmartPlaylist).setOnClickListener {
            startActivity(Intent(this, SmartPlaylistActivity::class.java))
        }
        try {
            findViewById<View>(R.id.btnLocalMedia)?.setOnClickListener {
                startActivity(Intent(this, LocalMediaActivity::class.java))
            }
        } catch (e: Exception) { }

        findViewById<View>(R.id.btnAudioHome).setOnClickListener {
            startActivity(Intent(this, AudioHomeActivity::class.java))
        }
        findViewById<View>(R.id.btnPlaylist).setOnClickListener {
            val input = android.widget.EditText(this).apply {
                hint = "재생목록 URL"
                setPadding(40, 30, 40, 30)
            }
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("📃 YouTube 재생목록")
                .setMessage("playlist?list=... 형식 URL")
                .setView(input)
                .setPositiveButton("열기") { _, _ ->
                    val url = input.text.toString().trim()
                    val pid = YouTubePlaylist.extractPlaylistId(url)
                    if (pid == null) {
                        Toast.makeText(this, "재생목록 ID를 찾을 수 없음", Toast.LENGTH_SHORT).show()
                    } else {
                        startActivity(Intent(this, PlaylistActivity::class.java)
                            .putExtra("PLAYLIST_ID", pid))
                    }
                }
                .setNegativeButton("취소", null)
                .show()
        }
        try {
            findViewById<View>(R.id.btnMyPlaylists)?.setOnClickListener {
                startActivity(Intent(this, MyPlaylistsActivity::class.java))
            }
        } catch (e: Exception) { }

        try {
            findViewById<View>(R.id.btnSettings)?.setOnClickListener {
                startActivity(Intent(this, SettingsActivity::class.java))
            }
        } catch (e: Exception) { }

        findViewById<View>(R.id.btnStats).setOnClickListener {
            startActivity(Intent(this, StatsActivity::class.java))
        }
        findViewById<View>(R.id.tvHistoryMore).setOnClickListener {
            startActivity(Intent(this, HistoryActivity::class.java))
        }
        findViewById<View>(R.id.tvDownloadsMore).setOnClickListener {
            startActivity(Intent(this, DownloadsActivity::class.java))
        }
        findViewById<View>(R.id.tvRelatedPlayAll).setOnClickListener { playRecommendedAll() }
        findViewById<View>(R.id.tvRelatedSave).setOnClickListener { saveRecommendedPlaylist() }
        findViewById<View>(R.id.tvRelatedRefresh).setOnClickListener {
            Toast.makeText(this, "추천 플레이리스트 새로 만드는 중...", Toast.LENGTH_SHORT).show()
            loadRecommended(forceRefresh = true)
        }
        findViewById<View>(R.id.tvClearSearches).setOnClickListener {
            AlertDialog.Builder(this)
                .setTitle("최근 검색어")
                .setMessage("모두 삭제할까요?")
                .setPositiveButton("삭제") { _, _ ->
                    RecentSearches.clear(this)
                    loadRecentSearches()

        // ★ visitorData 1회 획득 (봇 차단 우회)
        lifecycleScope.launch {
            try {
                YouTubeVisitorFetcher.ensure(applicationContext)
            } catch (_: Exception) {}
        }
                }
                .setNegativeButton("취소", null)
                .show()
        }

        historyAdapter = HorizontalVideoAdapter { v -> openPlayer(v) }
        relatedAdapter = HorizontalVideoAdapter { v -> openPlayer(v) }
        channelAdapter = ChannelAdapter(onClick = { c -> openChannel(c) })
        bookmarkAdapter = HorizontalVideoAdapter { v -> openPlayer(v) }
        downloadsAdapter = HorizontalVideoAdapter { v -> openDownloadItem(v) }
        subAdapter = ChannelAdapter(
            onClick = { c -> openChannel(c) },
            onLongClick = { c -> playChannelAll(c) }
        )

        findViewById<RecyclerView>(R.id.rvHistory).apply {
            layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = historyAdapter
        }
        findViewById<RecyclerView>(R.id.rvRelated).apply {
            layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = relatedAdapter
        }
        findViewById<RecyclerView>(R.id.rvChannels).apply {
            // 2행 그리드 (가로 스크롤)
            layoutManager = androidx.recyclerview.widget.GridLayoutManager(
                this@MainActivity, 2,
                androidx.recyclerview.widget.GridLayoutManager.HORIZONTAL, false
            )
            adapter = channelAdapter
        }
        findViewById<RecyclerView>(R.id.rvBookmarks).apply {
            layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = bookmarkAdapter
        }
        findViewById<RecyclerView>(R.id.rvDownloads).apply {
            layoutManager = LinearLayoutManager(this@MainActivity, LinearLayoutManager.HORIZONTAL, false)
            adapter = downloadsAdapter
        }
        findViewById<RecyclerView>(R.id.rvSubscriptions).apply {
            layoutManager = androidx.recyclerview.widget.GridLayoutManager(
                this@MainActivity, 2,
                androidx.recyclerview.widget.GridLayoutManager.HORIZONTAL, false
            )
            adapter = subAdapter
        }

        loadRecentSearches()
        loadBookmarks()
        loadDownloads()
        loadSubscriptions()
        loadHistory()

        // ★ 구독 알림 스케줄
        scheduleSubscriptionWorker()

        // ★ 서버 헬스체크 스케줄 (12시간 간격)
        scheduleServerHealthWorker()

        // ★ #13: 이전 세션 복원 (마지막 오디오 재생)
        tryRestoreLastAudioSession()

        // ★ 봇 감지 상태 확인 (앱 시작 시)
        checkBotDetectionStatus()
    }

    // ★ #13: 이전 오디오 세션 복원 다이얼로그
    private fun tryRestoreLastAudioSession() {
        try {
            val pref = getSharedPreferences("audio_prefs", MODE_PRIVATE)
            val lastId = pref.getString("current_video_id", null)
            val lastTitle = pref.getString("current_title", null)
            val lastChannel = pref.getString("current_channel", null)
            val lastThumb = pref.getString("current_thumbnail", null)
            val lastPosition = pref.getLong("current_position_ms", 0L)

            if (lastId.isNullOrBlank() || lastId.startsWith("local:")) return

            val titleShort = lastTitle?.take(40) ?: lastId
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("🎵 이어서 재생?")
                .setMessage("마지막 재생: $titleShort\n" +
                        "채널: ${lastChannel ?: ""}\n" +
                        "위치: ${formatTimeForRestore(lastPosition)}")
                .setPositiveButton("이어 재생") { _, _ ->
                    startActivity(android.content.Intent(this, AudioPlayerActivity::class.java).apply {
                        putExtra("VIDEO_ID", lastId)
                        putExtra("VIDEO_TITLE", lastTitle ?: "")
                        putExtra("VIDEO_CHANNEL", lastChannel ?: "")
                        putExtra("VIDEO_THUMB", lastThumb ?: "")
                        putExtra("FROM_PLAYLIST", false)
                    })
                }
                .setNegativeButton("닫기", null)
                .show()
        } catch (_: Exception) {}
    }


    private fun checkBotDetectionStatus() {
        val tvStatus = findViewById<android.widget.TextView>(R.id.tvServerStatus)
        tvStatus?.text = "🟡" // 확인 중

        lifecycleScope.launch(Dispatchers.IO) {
            try {
                val prefs = getSharedPreferences("server_auth", MODE_PRIVATE)
                val token = prefs.getString("jwt", "") ?: ""
                if (token.isBlank()) {
                    withContext(Dispatchers.Main) { tvStatus?.text = "⚪" }
                    return@launch
                }

                val url = java.net.URL("${ServerConfig.get()}/health_check")
                val conn = url.openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "GET"
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.connectTimeout = 5000
                conn.readTimeout = 10000
                conn.doInput = true

                if (conn.responseCode in 200..299) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = org.json.JSONObject(body)
                    
                    val isBotDetected = json.optBoolean("bot_detected", false)
                    val isIpChanged = json.optBoolean("ip_changed", false)
                    
                    withContext(Dispatchers.Main) {
                        if (isBotDetected) {
                            if (isIpChanged) {
                                tvStatus?.text = "🔵"
                                tvStatus?.contentDescription = "봇 감지 후 IP 변경됨"
                            } else {
                                tvStatus?.text = "🔴"
                                tvStatus?.contentDescription = "봇 감지됨"
                                
                                val hasShown = prefs.getBoolean("bot_alert_shown", false)
                                if (!hasShown) {
                                    android.app.AlertDialog.Builder(this@MainActivity)
                                        .setTitle("⚠️ YouTube 봇 감지됨")
                                        .setMessage("현재 서버 IP가 YouTube에 의해 일시적으로 차단되었습니다. 잠시 후 다시 시도해주세요.")
                                        .setPositiveButton("확인", null)
                                        .show()
                                    prefs.edit().putBoolean("bot_alert_shown", true).apply()
                                }
                            }
                        } else {
                            tvStatus?.text = "🟢"
                            tvStatus?.contentDescription = "서버 정상"
                            prefs.edit().putBoolean("bot_alert_shown", false).apply()
                        }
                    }
                } else {
                    withContext(Dispatchers.Main) { tvStatus?.text = "⚪" }
                }
            } catch (e: Exception) {
                android.util.Log.e("BotCheck", "err: ${e.message}")
                withContext(Dispatchers.Main) { tvStatus?.text = "⚪" }
            }
        }
    }

    private fun formatTimeForRestore(ms: Long): String {
        if (ms <= 0) return "처음부터"
        val s = ms / 1000
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, sec) else "%d:%02d".format(m, sec)
    }

    override fun onResume() {
        super.onResume()
        // lateinit 초기화 전이면 스킵 (PIN 미인증 상태)
        val jwt = try {
            getSharedPreferences("server_auth", MODE_PRIVATE).getString("jwt", null)
        } catch (_: Throwable) { null }
        if (jwt.isNullOrBlank()) return
        try {
            loadRecentSearches()
            loadBookmarks()
            loadDownloads()
            loadHistory()
        } catch (t: Throwable) {
            android.util.Log.e("MainAuth", "onResume load err", t)
        }
    }



    private fun loadSubscriptions() {
        if (!::subAdapter.isInitialized) return
        lifecycleScope.launch {
            val section = findViewById<View>(R.id.sectionSubscriptions)
            try {
                HistoryDatabase.get(applicationContext).subscriptionDao().getAll().collect { list ->
                    if (list.isEmpty()) {
                        section.visibility = View.GONE
                    } else {
                        section.visibility = View.VISIBLE
                        subAdapter.submit(list.map {
                            ChannelItem(it.channelId, it.name, it.avatar, it.subscribers)
                        })
                    }
                }
            } catch (e: Exception) {
                section.visibility = View.GONE
            }
        }
    }

    private fun playRecommendedAll() {
        val list = currentRecommended
        if (list.isEmpty()) { Toast.makeText(this, "추천 목록이 아직 없습니다", Toast.LENGTH_SHORT).show(); return }
        PlaybackWarmup.cancelAndWarmNow(list.first().videoId)
        QueueManager.clear(this)
        for (v in list.drop(1)) QueueManager.add(this, HomeVideo(v.videoId, v.title, v.channel, v.thumbnail))
        val first = list.first()
        QueueManager.setCurrent(this, first.videoId)
        startActivity(Intent(this, AudioPlayerActivity::class.java).apply {
            putExtra("VIDEO_ID", first.videoId); putExtra("VIDEO_TITLE", first.title)
            putExtra("VIDEO_CHANNEL", first.channel); putExtra("VIDEO_THUMB", first.thumbnail)
            putExtra("FROM_PLAYLIST", true)
        })
    }

    private fun saveRecommendedPlaylist() {
        val list = currentRecommended
        if (list.isEmpty()) { Toast.makeText(this, "저장할 추천 곡이 없습니다", Toast.LENGTH_SHORT).show(); return }
        lifecycleScope.launch {
            withContext(Dispatchers.IO) {
                val dao = HistoryDatabase.get(applicationContext).savedPlaylistDao()
                val dt = java.text.SimpleDateFormat("MM/dd HH:mm", java.util.Locale.KOREA).format(java.util.Date())
                val pid = dao.insertPlaylist(SavedPlaylistEntity(name = "내 취향 추천 ($dt)", createdAt = System.currentTimeMillis(), itemCount = list.size))
                list.forEachIndexed { idx, v -> dao.insertItem(SavedPlaylistItemEntity(playlistId = pid, videoId = v.videoId, title = v.title, channel = v.channel, thumbnail = v.thumbnail, position = idx)) }
            }
            Toast.makeText(this@MainActivity, "내 플레이리스트에 저장했습니다 (${list.size}곡)", Toast.LENGTH_SHORT).show()
        }
    }

    private fun loadDownloads() {
        if (!::downloadsAdapter.isInitialized) return
        lifecycleScope.launch {
            val section = findViewById<View>(R.id.sectionDownloads)
            try {
                HistoryDatabase.get(applicationContext).downloadDao().getAll().collect { list ->
                    // ★ 다운로드 map 채우기 (filePath 조회용)
                    downloadsMap.clear()
                    for (item in list) downloadsMap[item.videoId] = item

                    if (list.isEmpty()) {
                        section.visibility = View.GONE
                    } else {
                        section.visibility = View.VISIBLE
                        launch(Dispatchers.IO) { ThumbnailHelper.healDownloads(applicationContext, list) }
                        downloadsAdapter.submit(list.take(10).map {
                            HomeVideo(it.videoId, it.title, it.channel, ThumbnailHelper.bestModelForHome(it))
                        })
                    }
                }
            } catch (e: Exception) {
                section.visibility = View.GONE
            }
        }
    }

    /** ★ 홈 다운로드 클릭: 로컬 파일 있으면 로컬 재생, 없으면 스트리밍 */
    private fun openDownloadItem(v: HomeVideo) {
        val item = downloadsMap[v.videoId]
        val f = item?.let { java.io.File(it.filePath) }
        if (item != null && f != null && f.exists()) {
            // 로컬 재생
            if (item.isAudioOnly) {
                startActivity(android.content.Intent(this, AudioPlayerActivity::class.java).apply {
                    putExtra("VIDEO_ID", "local:download:${item.videoId}")
                    putExtra("FILE_URI", android.net.Uri.fromFile(f).toString())
                    putExtra("VIDEO_TITLE", item.title)
                    putExtra("VIDEO_CHANNEL", item.channel)
                    putExtra("VIDEO_THUMB", ThumbnailHelper.resolveForSave(item.thumbnail, item.videoId))
                    putExtra("FROM_PLAYLIST", true)
                    putExtra("LOCAL_MODE", true)
                })
            } else {
                startActivity(android.content.Intent(this, PlayerActivity::class.java).apply {
                    putExtra("VIDEO_URI", android.net.Uri.fromFile(f).toString())
                    putExtra("VIDEO_TITLE", item.title)
                    putExtra("VIDEO_CHANNEL", item.channel)
                    putExtra("VIDEO_THUMB", ThumbnailHelper.resolveForSave(item.thumbnail, item.videoId))
                })
            }
        } else {
            // 파일 없음 → 스트리밍 (기존)
            openPlayer(v)
        }
    }


    private fun applyHomeGradient(view: View, key: String) {
        val res = when (key) {
            "blue" -> R.drawable.bg_gradient_blue
            "green" -> R.drawable.bg_gradient_green
            "purple" -> R.drawable.bg_gradient_purple
            else -> R.drawable.bg_gradient_red
        }
        view.setBackgroundResource(res)
    }

    
    private fun scheduleServerHealthWorker() {
        try {
            val req = androidx.work.PeriodicWorkRequestBuilder<ServerHealthWorker>(
                12, java.util.concurrent.TimeUnit.HOURS
            ).build()
            androidx.work.WorkManager.getInstance(applicationContext)
                .enqueueUniquePeriodicWork(
                    "server_health",
                    androidx.work.ExistingPeriodicWorkPolicy.KEEP,
                    req
                )
        } catch (e: Exception) { }
    }

    private fun scheduleSubscriptionWorker() {
        try {
            val req = androidx.work.PeriodicWorkRequestBuilder<SubscriptionWorker>(
                6, java.util.concurrent.TimeUnit.HOURS
            ).build()
            androidx.work.WorkManager.getInstance(applicationContext)
                .enqueueUniquePeriodicWork(
                    "sub_check",
                    androidx.work.ExistingPeriodicWorkPolicy.KEEP,
                    req
                )
        } catch (e: Exception) { }
    }

        private fun loadRecentSearches() {
        val section = findViewById<View>(R.id.sectionRecent)
        val container = findViewById<LinearLayout>(R.id.chipsContainer)
        container.removeAllViews()

        val list = RecentSearches.get(this)
        if (list.isEmpty()) { section.visibility = View.GONE; return }
        section.visibility = View.VISIBLE

        for (q in list) {
            val chip = TextView(this).apply {
                text = q
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                setBackgroundResource(R.drawable.bg_chip)
                minHeight = (40 * resources.displayMetrics.density).toInt()
                val p = (16 * resources.displayMetrics.density).toInt()
                setPadding(p, 0, p, 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (8 * resources.displayMetrics.density).toInt() }
                gravity = Gravity.CENTER
                setOnClickListener {
                    RecentSearches.add(this@MainActivity, q)
                    startActivity(Intent(this@MainActivity, SearchActivity::class.java).putExtra("QUERY", q))
                }
                setOnLongClickListener {
                    AlertDialog.Builder(this@MainActivity)
                        .setTitle("검색어 삭제")
                        .setMessage("\"$q\" 삭제할까요?")
                        .setPositiveButton("삭제") { _, _ ->
                            RecentSearches.remove(this@MainActivity, q)
                            loadRecentSearches()
                        }
                        .setNegativeButton("취소", null)
                        .show()
                    true
                }
            }
            container.addView(chip)
        }
    }

    private fun loadBookmarks() {
        if (!::bookmarkAdapter.isInitialized) return
        lifecycleScope.launch {
            val section = findViewById<View>(R.id.sectionBookmarks)
            try {
                HistoryDatabase.get(applicationContext).bookmarkDao().getAll().collect { list ->
                    if (list.isEmpty()) {
                        section.visibility = View.GONE
                    } else {
                        section.visibility = View.VISIBLE
                        bookmarkAdapter.submit(list.take(10).map {
                            HomeVideo(it.videoId, it.title, it.channel, it.thumbnail)
                        })
                    }
                }
            } catch (e: Exception) {
                section.visibility = View.GONE
            }
        }
    }

    private fun loadHistory() {
        lifecycleScope.launch {
            HistoryDatabase.get(applicationContext).historyDao().getAll().collect { list ->
                if (!::historyAdapter.isInitialized) return@collect  // ★ 초기화 전 접근 방지
                val section = findViewById<View>(R.id.sectionHistory)
                val emptyState = findViewById<View>(R.id.emptyState)

                if (list.isEmpty()) {
                    section.visibility = View.GONE
                    emptyState.visibility = View.VISIBLE
                    findViewById<View>(R.id.sectionRelated).visibility = View.GONE
                    findViewById<View>(R.id.sectionChannels).visibility = View.GONE
                    return@collect
                }

                section.visibility = View.VISIBLE
                emptyState.visibility = View.GONE

                historyAdapter.submit(list.take(10).map {
                    HomeVideo(it.videoId, it.title, it.channel, it.thumbnail)
                })

                loadRecommended(forceRefresh = false)

                // ★ 상위 5개 서로 다른 채널로 다양화
                val topChannels = list.map { it.channel }
                    .filter { it.isNotBlank() }
                    .groupingBy { it }.eachCount()
                    .entries.sortedByDescending { it.value }
                    .take(5).map { it.key }
                if (topChannels.isNotEmpty()) loadChannelsMulti(topChannels)
            }
        }
    }

    private fun loadRecommended(forceRefresh: Boolean = false) {
        if (isLoadingRecommendations && !forceRefresh) return
        isLoadingRecommendations = true
        lifecycleScope.launch {
            try {
                val recs = LocalTasteRecommender.recommend(applicationContext, max = 15, forceRefresh = forceRefresh)
                currentRecommended = recs
                val sec = findViewById<View>(R.id.sectionRelated)
                if (recs.isEmpty()) { sec.visibility = View.GONE; return@launch }
                sec.visibility = View.VISIBLE
                relatedAdapter.submit(recs.map { HomeVideo(it.videoId, it.title, it.channel, it.thumbnail) })
            } finally { isLoadingRecommendations = false }
        }
    }

    private fun loadChannelsMulti(baseChannelNames: List<String>) {
        lifecycleScope.launch {
            val all = mutableListOf<ChannelItem>()
            val seen = mutableSetOf<String>()
            val knownNames = baseChannelNames.toSet()

            // ===== 1) 내가 본 채널 (최대 5개) =====
            for (name in baseChannelNames) {
                if (all.size >= 5) break
                val res = YouTubeChannels.search(name)
                for (c in res) {
                    if (c.channelId.isBlank() || c.channelId in seen) continue
                    seen.add(c.channelId)
                    all.add(c)
                    if (all.size >= 5) break
                }
            }

            // ===== 2) 연관 채널 (관련 영상 + 제목 키워드) =====
            try {
                val history = withContext(Dispatchers.IO) {
                    HistoryDatabase.get(applicationContext).historyDao().getAll().first()
                }

                val relatedNames = mutableSetOf<String>()

                // (a) 관련 영상 (next) 의 채널
                for (h in history.take(5)) {
                    if (relatedNames.size >= 20) break
                    val related = YouTubeRelated.fetch(h.videoId)
                    for (v in related) {
                        if (v.channel.isNotBlank()) relatedNames.add(v.channel)
                    }
                }

                // (b) ★ next가 부족하면 제목 키워드 검색
                if (relatedNames.size < 10) {
                    for (h in history.take(5)) {
                        if (relatedNames.size >= 20) break
                        val kw = h.title.split(" ")
                            .filter { it.isNotBlank() && it.length >= 2 }
                            .take(3).joinToString(" ")
                        if (kw.isBlank()) continue
                        try {
                            val res = YouTubeSearch.search(kw)
                            for (v in res) {
                                if (v.channel.isNotBlank()) relatedNames.add(v.channel)
                            }
                        } catch (e: Exception) { }
                    }
                }

                // (c) 이미 본 채널 제외 + 검색
                val candidates = relatedNames
                    .filter { it !in knownNames }
                    .take(10)

                for (name in candidates) {
                    if (all.size >= 10) break
                    val res = YouTubeChannels.search(name)
                    for (c in res) {
                        if (c.channelId.isBlank() || c.channelId in seen) continue
                        seen.add(c.channelId)
                        all.add(c)
                        if (all.size >= 10) break
                    }
                }
            } catch (e: Exception) {
                e.printStackTrace()
            }

            val filtered = all.distinctBy { it.channelId }.take(10)
            if (filtered.isEmpty()) {
                findViewById<View>(R.id.sectionChannels).visibility = View.GONE
                return@launch
            }
            findViewById<View>(R.id.sectionChannels).visibility = View.VISIBLE
            channelAdapter.submit(filtered)
        }
    }

    private fun openPlayer(v: HomeVideo) {
        PlayModeChooser.showHomeVideo(this, v)
    }

    // ★ 채널 페이지로 이동
    private fun playChannelAll(c: ChannelItem) {
        lifecycleScope.launch {
            try {
                val (info, page) = YouTubeChannel.fetch(c.channelId, c.name)
                val list = page.videos
                if (list.isEmpty()) {
                    Toast.makeText(this@MainActivity, "영상 없음", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                QueueManager.clear(this@MainActivity)
                for (v in list) {
                    QueueManager.add(this@MainActivity,
                        HomeVideo(v.videoId, v.title, v.channel, v.thumbnail))
                }
                val first = list.first()
                QueueManager.setCurrent(this@MainActivity, first.videoId)
                startActivity(Intent(this@MainActivity, AudioPlayerActivity::class.java).apply {
                    putExtra("VIDEO_ID", first.videoId)
                    putExtra("VIDEO_TITLE", first.title)
                    putExtra("VIDEO_CHANNEL", first.channel)
                    putExtra("VIDEO_THUMB", first.thumbnail)
                    putExtra("FROM_PLAYLIST", true)
                })
            } catch (e: Exception) {
                Toast.makeText(this@MainActivity, "실패: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun openChannel(c: ChannelItem) {
        val intent = Intent(this, ChannelActivity::class.java).apply {
            putExtra("CHANNEL_ID", c.channelId)
            putExtra("CHANNEL_NAME", c.name)
        }
        startActivity(intent)
    }
}
