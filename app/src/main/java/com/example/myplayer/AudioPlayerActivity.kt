package com.example.myplayer

import android.content.ComponentName
import android.view.View
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.PowerManager
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.bumptech.glide.Glide
import com.google.android.material.button.MaterialButton
import com.google.android.material.switchmaterial.SwitchMaterial
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import java.net.HttpURLConnection
import java.net.URL

class AudioPlayerActivity : AppCompatActivity() {

    private lateinit var chapterTickView: ChapterTickView

    private lateinit var controllerFuture: ListenableFuture<MediaController>
    private var mediaController: MediaController? = null
    private var updateJob: Job? = null
    private var pulseAnimator: android.animation.ValueAnimator? = null
    private var isDragging = false
    // ★ Application 레벨 스코프 (onDestroy에서 취소 안 됨, prefetch 유지)
    private val bgExceptionHandler = kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
        android.util.Log.e("AudioPlayer", "Coroutine error (caught): ${e.message}", e)
    }
    private val bgScope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.Dispatchers.Main + kotlinx.coroutines.SupervisorJob() + bgExceptionHandler
    )

    private fun isActivityAlive(): Boolean =
        !isFinishing && !isDestroyed && window?.decorView?.isAttachedToWindow != false

    private fun safeRunOnUiThread(block: () -> Unit) {
        if (!isActivityAlive()) return
        runOnUiThread(block)
    }
    private fun safeMediaController(): MediaController? {
        if (!isActivityAlive()) return null
        return mediaController
    }
    private var wakeLock: PowerManager.WakeLock? = null

    private var currentVideoId: String = ""
    private var pendingStartPos: Long = 0L
    private val isLocalMode: Boolean
        get() = intent.getBooleanExtra("LOCAL_MODE", false)
            || intent.getBooleanExtra("PLAY_DOWNLOAD_QUEUE", false)
            || currentVideoId.startsWith("local:")
    private val nextPreviewList = mutableListOf<HomeVideo>()
    private var audioSwipeDetector: android.view.GestureDetector? = null   // ★ 다음 곡 미리보기용   // ★ 이어듣기 시작 위치
    private var currentTitle: String = ""
    private var currentDescription: String = ""
    private var currentChapters: List<Chapter> = emptyList()
    private var chapterWatcherJob: kotlinx.coroutines.Job? = null
    private var lastShownChapterTitle: String = ""
    private var isShowingChapterTitle = false
    private var skipReceiver: android.content.BroadcastReceiver? = null
    private var positionSaveJob: kotlinx.coroutines.Job? = null
    private var chapterTitleToShow: String = ""
    private var currentChannel: String = ""
    private var currentThumb: String = ""
    private var currentArtist: String = ""
    private var currentSubtitleUrl: String = ""
    private var sameArtistMode: Boolean = false
    private var loadingNext = false
    private var audioLiveActive = false
    private var liveSubtitleActive = false
    private var sbCategories: List<String> = SponsorBlock.DEFAULT_CATEGORIES
    private var sbEnabled: Boolean = true
    private var sponsorSegments: List<SkipSegment> = emptyList()
    private var previewShown = false
    private var abEnd: Long = -1L
    private var abStart: Long = -1L
    private var abJob: kotlinx.coroutines.Job? = null
    private var previewJob: kotlinx.coroutines.Job? = null
    private var sbCheckJob: kotlinx.coroutines.Job? = null
    private var mediaProjection: android.media.projection.MediaProjection? = null
    private var liveCaptureManager: AudioCaptureManager? = null
    private var liveGroqManager: GroqSttManager? = null
    private val liveBuilder = StringBuilder()
    private var lastLiveText = ""
    private var reuseStreamUrl: String = ""
    private var bufferingStartMs: Long = 0L
    private var bufferingWatchJob: kotlinx.coroutines.Job? = null
    private var extractInProgress: Boolean = false
    private var playNextFailCount: Int = 0
    private var prefetchJob: kotlinx.coroutines.Job? = null
    /** 서버 폴백을 이미 시도한 곡 (한 곡당 한 번만) */
    private var serverFallbackVideo: String? = null
    private val prefetchedStreams = java.util.concurrent.ConcurrentHashMap<String, YouTubeStream.StreamResult>()

    /**
     * prefetch 캐시를 꺼낸다. 쿨다운 중에 prefetch된 "서버 폴백" URL인데 지금은 폰 시도가
     * 가능하면 그 URL을 버리고 폰 IP 추출로 넘긴다(더 빠른 URL로 교체).
     * 폰 시도가 실패하면 extractAudioOnly가 같은 서버 폴백 캐시를 그대로 돌려준다.
     */
    private fun takePrefetch(videoId: String): YouTubeStream.StreamResult? {
        val cached = prefetchedStreams.remove(videoId) ?: return null
        if (cached.isServerFallback && YouTubeStream.phoneAttemptAllowed()) {
            diag("prefetch=server fallback → 폰 추출 재시도: $videoId")
            return null
        }
        return cached
    }
    private var lastRelatedCache: List<VideoItem> = emptyList()
    private var lastRelatedCacheTime: Long = 0L
    private var lastPlayNextFailMs: Long = 0L
    private var lastMediaSetMs: Long = 0L
    private var idleRepeatCount: Int = 0
    private var lastIdleMs: Long = 0L
    private var lastSkipMs: Long = 0L
    private val failedIds = mutableSetOf<String>()
    private var reuseSubtitleUrl: String = ""

    private val audioHistory = mutableListOf<AudioHistoryItem>()
    private var historyIndex = -1
    private var isPlayingFromHistory = false

    data class AudioHistoryItem(
        val videoId: String,
        val title: String,
        val channel: String,
        val thumbnail: String
    )

    private var pref: android.content.SharedPreferences? = null
    private var localOnlyMode: Boolean = false

    private lateinit var ivArt: ImageView
    private lateinit var ivBackground: ImageView
    private lateinit var tvTitle: TextView
    private lateinit var tvChannel: TextView
    private lateinit var tvPos: TextView
    private lateinit var tvDur: TextView
    private lateinit var seekBar: SeekBar
    private lateinit var btnPlay: ImageButton
    private lateinit var btnSpeed: MaterialButton
    private lateinit var btnRepeat: MaterialButton
    private lateinit var btnLiveSub: MaterialButton

    private val titleUpdateReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
            val t = intent.getStringExtra("title") ?: return
            val chaptersJson = intent.getStringExtra("chaptersJson")
            runOnUiThread {
                findViewById<android.widget.TextView>(R.id.tvTitle)?.text = t
                updateChapterMetadataAudioQuiet(t)
                lastShownChapterTitle = t

                if (!chaptersJson.isNullOrBlank()) {
                    try {
                        val arr = org.json.JSONArray(chaptersJson)
                        val parsed = mutableListOf<Chapter>()
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            parsed.add(Chapter(o.optLong("startMs", 0L), o.optString("title")))
                        }
                        if (parsed.isNotEmpty()) {
                            currentChapters = parsed
                            chapterTickView.update(currentChapters, mediaController?.duration ?: 0L)
                            val saved = org.json.JSONArray()
                            parsed.forEach { ch ->
                                saved.put(org.json.JSONObject().apply {
                                    put("startMs", ch.startMs)
                                    put("title", ch.title)
                                })
                            }
                            getSharedPreferences("chapter_prefs", MODE_PRIVATE)
                                .edit().putString("chapters", saved.toString()).apply()
                            return@runOnUiThread
                        }
                    } catch (_: Exception) {}
                }

                val posMs = mediaController?.currentPosition ?: 0L
                val idx = currentChapters.indexOfLast { it.startMs <= posMs }
                if (idx >= 0) {
                    val mutable = currentChapters.toMutableList()
                    mutable[idx] = Chapter(mutable[idx].startMs, t)
                    currentChapters = mutable
                    chapterTickView.update(currentChapters, mediaController?.duration ?: 0L)

                    val arr = org.json.JSONArray()
                    mutable.forEach { ch ->
                        arr.put(org.json.JSONObject().apply {
                            put("startMs", ch.startMs)
                            put("title", ch.title)
                        })
                    }
                    getSharedPreferences("chapter_prefs", MODE_PRIVATE)
                        .edit().putString("chapters", arr.toString()).apply()
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_audio)

        pref = getSharedPreferences("audio_prefs", MODE_PRIVATE)

        // ★★★ Activity가 다음 곡 관리 (PlaybackService 경쟁 방지)
        PlaybackService.autoNextDisabled = true
        forceUiSync()

        try {
            skipReceiver = object : android.content.BroadcastReceiver() {
                override fun onReceive(ctx: android.content.Context?, intent: android.content.Intent?) {
                    when (intent?.action) {
                        "com.example.myplayer.ACTION_SKIP_NEXT" -> {
                            diag("broadcast: ACTION_SKIP_NEXT 수신")
                            playNextManual()
                        }
                        "com.example.myplayer.ACTION_SKIP_PREV" -> {
                            diag("broadcast: ACTION_SKIP_PREV 수신")
                            playPrevious()
                        }
                    }
                }
            }
            val filter = android.content.IntentFilter().apply {
                addAction("com.example.myplayer.ACTION_SKIP_NEXT")
                addAction("com.example.myplayer.ACTION_SKIP_PREV")
            }
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(skipReceiver, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(skipReceiver, filter)
            }
            val titleFilter = android.content.IntentFilter("com.example.myplayer.ACTION_CHAPTER_TITLE_UPDATED")
            if (android.os.Build.VERSION.SDK_INT >= 33) {
                registerReceiver(titleUpdateReceiver, titleFilter, android.content.Context.RECEIVER_NOT_EXPORTED)
            } else {
                registerReceiver(titleUpdateReceiver, titleFilter)
            }
        } catch (e: Exception) {
            diag("broadcast 수신기 등록 err: ${e.message}")
        }

        // ★ 이전 종료 상태 감지 → 플래그 해제 후 계속 진행
        val wasStopped = pref?.getBoolean("service_stopped", false) == true
        if (wasStopped) {
            android.util.Log.d("AudioPlayer", "onCreate: 이전 service_stopped=true → 해제")
            pref?.edit()?.putBoolean("service_stopped", false)?.apply()
        }

        // ★ keep_bg_playback 기본값 강제 (사용자가 명시적으로 OFF 안 했으면 true)
        val userSetBg = pref?.contains("keep_bg_playback") ?: false
        if (!userSetBg) {
            pref?.edit()?.putBoolean("keep_bg_playback", true)?.apply()
            android.util.Log.d("AudioPlayer", "onCreate: keep_bg_playback=true 기본값 설정")
        }

        try {
            val keepOn = pref?.getBoolean("keep_screen_on_audio", true) ?: true
            if (keepOn) {
                window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            }
        } catch (_: Exception) {}

        try {
            pref?.edit()?.putBoolean("auto_next", true)?.apply()
        } catch (_: Exception) {}

        ivArt = findViewById(R.id.ivArt)
        ivBackground = findViewById(R.id.ivBackground)
        tvTitle = findViewById(R.id.tvTitle)
        tvChannel = findViewById(R.id.tvChannel)
        tvPos = findViewById(R.id.tvPos)
        tvDur = findViewById(R.id.tvDur)
        seekBar = findViewById(R.id.seekBar)
        seekBar.max = 1000
        chapterTickView = findViewById(R.id.chapterTicks)
        btnPlay = findViewById(R.id.btnPlay)
        btnSpeed = findViewById(R.id.btnSpeed)
        btnRepeat = findViewById(R.id.btnRepeat)
        btnLiveSub = findViewById(R.id.btnLiveSub)

        // ===== Premium UI FX =====
        try {
            UiFx.artGlow(ivArt)
            UiFx.playButton(btnPlay)
            UiFx.pressScale(btnPlay)
            UiFx.concaveTrack(seekBar)
            findViewById<android.view.View>(R.id.rvNextSongs)?.let { UiFx.softConvex(it) }
            UiFx.pressScale(btnSpeed)
            UiFx.pressScale(btnRepeat)
            UiFx.pressScale(btnLiveSub)
        } catch (e: Exception) {
            android.util.Log.e("UiFx", "apply failed: ${e.message}")
        }

        // ★ 다음 곡 미리보기 리스트 초기화 (onCreate)
        try {
            val nextRv = findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rvNextSongs)
            if (nextRv != null) {
                nextRv.layoutManager = androidx.recyclerview.widget.LinearLayoutManager(
                    this, androidx.recyclerview.widget.LinearLayoutManager.HORIZONTAL, false
                )
                nextRv.adapter = NextSongsAdapter()
                startNextSongsUpdate()
                android.util.Log.d("AudioPlayer", "다음 곡 리스트 초기화 완료")

                // ★ 스와이프 제스처 설정
                setupSwipeGestures()
            }
        } catch (e: Exception) {
            android.util.Log.e("AudioPlayer", "다음 곡 리스트 초기화 err: ${e.message}", e)
        }


        currentVideoId = intent.getStringExtra("VIDEO_ID") ?: ""
        currentTitle = intent.getStringExtra("VIDEO_TITLE") ?: ""
        currentChannel = intent.getStringExtra("VIDEO_CHANNEL") ?: ""
        currentThumb = ThumbnailHelper.resolveForSave(intent.getStringExtra("VIDEO_THUMB"), currentVideoId)

        // ★★ Activity 재생성 시 상태 복원 (로컬/YouTube 구분)
        val fromLocalIntent = intent.getBooleanExtra("LOCAL_MODE", false)
        val savedId = pref?.getString("current_video_id", null) ?: ""

        // 케이스 A: Intent에 곡 정보가 없음 → prefs에서 복원
        if (currentVideoId.isBlank()) {
            if (fromLocalIntent) {
                // 로컬 모드: prefs에서 로컬 곡만 복원
                if (savedId.startsWith("local:")) {
                    currentVideoId = savedId
                    currentTitle = pref?.getString("current_title", "") ?: ""
                    currentChannel = pref?.getString("current_channel", "") ?: ""
                    currentThumb = pref?.getString("current_thumbnail", "") ?: ""
                    diag("onCreate: 로컬 상태 복원 ${savedId.take(30)}")
                }
            } else {
                // 일반 모드: YouTube 곡만 복원
                if (savedId.isNotBlank() && !savedId.startsWith("local:")) {
                    currentVideoId = savedId
                    currentTitle = pref?.getString("current_title", "") ?: ""
                    currentChannel = pref?.getString("current_channel", "") ?: ""
                    currentThumb = pref?.getString("current_thumbnail", "") ?: ""
                    diag("onCreate: YouTube 상태 복원 ${savedId.take(30)}")
                }
            }
        }
        // 케이스 B: intent가 YouTube 곡인데 prefs는 로컬 → intent 우선 (사용자가 명시적으로 선택)

        // ★ 구독 알림에서 진입 시 처리
        val fromSubNotif = intent.getBooleanExtra("FROM_SUB_NOTIFICATION", false)
        if (fromSubNotif) {
            diag("onCreate: 구독 알림에서 진입")
            // ★ 알림 전체 제거 (그룹)
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE)
                    as android.app.NotificationManager
                nm.cancel(7000)   // 그룹 요약
                for (id in 7001..7010) nm.cancel(id)
            } catch (_: Exception) {}

            // ★ 옵션 2: QUEUE_JSON 처리 (순차 재생)
            val queueJson = intent.getStringExtra("QUEUE_JSON") ?: ""
            if (queueJson.isNotBlank() && queueJson != "[]") {
                try {
                    val arr = org.json.JSONArray(queueJson)
                    QueueManager.clear(this)
                    var added = 0
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        val videoId = o.optString("videoId", "")
                        if (videoId.isBlank()) continue
                        QueueManager.add(this,
                            HomeVideo(
                                videoId = videoId,
                                title = o.optString("title", ""),
                                channel = o.optString("channel", ""),
                                thumbnail = o.optString("thumbnail", "")
                            )
                        )
                        added++
                    }
                    // ★ 첫 곡 재생 예약
                    if (added > 0) {
                        val first = arr.getJSONObject(0)
                        currentVideoId = first.optString("videoId", currentVideoId)
                        currentTitle = first.optString("title", currentTitle)
                        currentChannel = first.optString("channel", currentChannel)
                        currentThumb = first.optString("thumbnail", currentThumb)
                        diag("onCreate: 큐에 ${added}개 추가, 첫 곡: $currentVideoId")
                    }
                } catch (e: Exception) {
                    diag("onCreate: QUEUE_JSON 파싱 err: ${e.message}")
                }
            } else {
                // 단일 재생
                QueueManager.clear(this)
            }
        }

        val fromPlaylist = intent.getBooleanExtra("FROM_PLAYLIST", false)
        if (!fromPlaylist && !fromSubNotif) {
            // ★★★ [수정] fresh selection 시 큐를 지우지 않고, 새 곡을 맨 앞에 추가 ★★★
            if (currentVideoId.isNotBlank() && !currentVideoId.startsWith("local:")) {
                val title = currentTitle.ifBlank { currentVideoId }
                val channel = currentChannel.ifBlank { "YouTube" }
                
                // 기존 큐에서 현재 곡이 있는지 확인
                val queue = QueueManager.get(this)
                val exists = queue.any { it.videoId == currentVideoId }
                
                if (!exists) {
                    // 큐에 없으면 맨 앞에 추가 (기존 순서 유지)
                    val newList = mutableListOf(HomeVideo(currentVideoId, title, channel, currentThumb))
                    newList.addAll(queue)
                    QueueManager.save(this, newList)
                }
                
                // ★★★ [수정] save 이후에 setCurrent 호출 (덮어쓰기 방지) ★★★
                QueueManager.setCurrent(this, currentVideoId)
                
                diag("onCreate: fresh selection → 큐 맨 앞에 추가 $currentVideoId")
                
                pref?.edit()
                    ?.putString("current_video_id", currentVideoId)
                    ?.putString("current_title", currentTitle)
                    ?.putString("current_channel", currentChannel)
                    ?.putString("current_thumbnail", currentThumb)
                    ?.apply()
            }
        }

        reuseStreamUrl = intent.getStringExtra("REUSE_STREAM_URL") ?: ""
        reuseSubtitleUrl = intent.getStringExtra("REUSE_SUBTITLE_URL") ?: ""

        updateUI()

        sameArtistMode = pref?.getBoolean("same_artist_mode", false) ?: false
        localOnlyMode = pref?.getBoolean("local_only_mode", false) ?: false
        val swLocalOnly = findViewById<SwitchMaterial>(R.id.swLocalOnly)
        swLocalOnly.isChecked = localOnlyMode
        swLocalOnly.setOnCheckedChangeListener { _, checked ->
            localOnlyMode = checked
            pref?.edit()?.putBoolean("local_only_mode", checked)?.apply()
            Toast.makeText(
                this,
                if (checked) "🎧 로컬 큐만 재생" else "🌐 유튜브 연관곡 사용",
                Toast.LENGTH_SHORT
            ).show()
        }

        val swArtist = findViewById<SwitchMaterial>(R.id.swSameArtist)
        swArtist.isChecked = sameArtistMode
        swArtist.setOnCheckedChangeListener { _, checked ->
            sameArtistMode = checked
            pref?.edit()?.putBoolean("same_artist_mode", checked)?.apply()
        }

        acquireWakeLock()

        updateAudioLiveSubButton()

        tvTitle.setOnClickListener {
            if (currentChapters.isNotEmpty()) {
                showChapterBottomSheet()
            }
        }

        findViewById<android.widget.TextView>(R.id.tvTitle)?.setOnLongClickListener {
            showDiagLog()
            true
        }

        findViewById<android.widget.TextView>(R.id.tvChannel)?.setOnLongClickListener {
            showSubscribeDialog()
            true
        }

        val sessionToken = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, sessionToken).buildAsync()
        controllerFuture.addListener({
            mediaController = controllerFuture.get()
            attachListeners()
            attachPlayerListener()
            startUpdateLoop()
            attachEqualizer()
            if (currentVideoId.isNotEmpty() && currentVideoId !in failedIds) {
                // ★ 다중 조건으로 이미 재생 중인지 확인
                val mc = safeMediaController()
                val prefVideoId = pref?.getString("current_video_id", null)
                val mcState = mc?.playbackState ?: -1
                val isPlayingState = mcState == Player.STATE_READY ||
                    mcState == Player.STATE_BUFFERING

                val isMediaItemCountOk = (mc?.mediaItemCount ?: 0) > 0
                // ★ 단순화: mc의 현재 아이템이 같거나, prefs와 같고 재생 상태면 skip
                val isSameTrack = mc?.currentMediaItem?.mediaId == currentVideoId
                val isPrefSameAndReady = prefVideoId == currentVideoId && isPlayingState

                val alreadyPlaying = mc != null && (isSameTrack || isPrefSameAndReady)

                diag("onCreate check: mcState=$mcState prefVideoId=$prefVideoId " +
                     "mcMediaId=${mc?.currentMediaItem?.mediaId} currentVideoId=$currentVideoId " +
                     "alreadyPlaying=$alreadyPlaying")

                if (alreadyPlaying) {
                    diag("onCreate: 이미 재생 중 → loadAudio skip (큐 보존)")
                    updateUI()
if (currentChapters.isEmpty()) {
    loadChapters(currentVideoId)
}
                    // prefetch 재예약
                    try { prefetchNext() } catch (_: Exception) {}
                } else {
                    diag("onCreate: loadAudio 호출")
                    // ★★★ 이어듣기 다이얼로그 ★★★
                    checkResumeAndPlayAudio(currentVideoId)
                }
            } else {
                diag("onCreate skip failed: $currentVideoId")
            }
        }, MoreExecutors.directExecutor())

        // ★ Bottom handle → 재생목록
        try {
            findViewById<android.view.View>(R.id.bottomHandle)?.setOnClickListener {
                diag("bottomHandle 클릭")
                showPlaylistSheet()
            }
        } catch (_: Exception) {}

        // ★ 배터리 최적화 제외 요청 (첫 실행 시)
        try { checkBatteryOptimization() } catch (_: Exception) {}


    }



    private fun checkBatteryOptimization() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) return

        val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) return

        val asked = pref?.getBoolean("battery_opt_asked", false) ?: false
        if (asked) return

        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("🔋 배터리 최적화 제외")
            .setMessage(
                "화면이 꺼져도 음악이 계속 재생되려면\n" +
                "배터리 최적화에서 이 앱을 제외해야 합니다.\n\n" +
                "설정으로 이동할까요?"
            )
            .setPositiveButton("설정 열기") { _, _ ->
                pref?.edit()?.putBoolean("battery_opt_asked", true)?.apply()
                try {
                    startActivity(Intent(
                        android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
                    ).apply {
                        data = android.net.Uri.parse("package:$packageName")
                    })
                } catch (e: Exception) {
                    try {
                        startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
                    } catch (_: Exception) {
                        Toast.makeText(this, "설정을 열 수 없습니다", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("나중에") { _, _ ->
                pref?.edit()?.putBoolean("battery_opt_asked", true)?.apply()
            }
            .show()
    }

    private val diagLines = java.util.concurrent.ConcurrentLinkedDeque<String>()
    private fun diag(msg: String) {
        android.util.Log.d("AudioPlayer", msg)
        try {
            val f = java.io.File(filesDir, "audio_diag.log")
            if (f.exists() && f.length() > 500_000) {
                f.writeText("")
            }
            val ts = java.text.SimpleDateFormat("HH:mm:ss.SSS", java.util.Locale.US)
                .format(java.util.Date())
            f.appendText("[$ts] $msg\n")
        } catch (_: Exception) {}
    }

    private fun showDiagLog() {
        try {
            val f = java.io.File(filesDir, "audio_diag.log")
            val content = if (f.exists()) f.readText() else "(로그 없음)"
            val lines = content.lines().takeLast(100).joinToString("\n")

            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("진단 로그 (마지막 100줄)")
                .setMessage(lines)
                .setPositiveButton("닫기", null)
                .setNegativeButton("📋 복사") { _, _ ->
                    try {
                        val cm = getSystemService(android.content.Context.CLIPBOARD_SERVICE)
                            as android.content.ClipboardManager
                        cm.setPrimaryClip(
                            android.content.ClipData.newPlainText("audio_diag", content)
                        )
                        android.widget.Toast.makeText(this,
                            "복사됨 (전체 로그)", android.widget.Toast.LENGTH_SHORT).show()
                    } catch (e2: Exception) {
                        android.widget.Toast.makeText(this,
                            "복사 실패: ${e2.message}", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
                .setNeutralButton("🗑 지우기") { _, _ -> f.delete() }
                .show()
        } catch (e: Exception) {
            android.widget.Toast.makeText(this, "로그 읽기 실패: ${e.message}",
                android.widget.Toast.LENGTH_LONG).show()
        }
    }

    private fun acquireWakeLock() {
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "MyPlayer::AudioPlayback").apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L)
            }
        } catch (e: Exception) { }
    }

    private fun releaseWakeLock() {
        try { wakeLock?.let { if (it.isHeld) it.release() } } catch (e: Exception) { }
        wakeLock = null
    }

    /** 재생 중 IO 오류(403 포함) 판별 */
    private fun isStreamIoError(error: androidx.media3.common.PlaybackException): Boolean =
        when (error.errorCode) {
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
            androidx.media3.common.PlaybackException.ERROR_CODE_IO_UNSPECIFIED -> true
            else -> false
        }

    /**
     * 폰 IP 직접 URL이 재생 도중 실패하면 같은 위치에서 서버 IP 스트림으로 갈아탄다.
     * (음악이 끊기지 않게)
     */
    private suspend fun switchToServerStream(videoId: String, posMs: Long) {
        try {
            YouTubeStream.invalidateCache(videoId)
            val base = ServerConfig.get()
            if (base.isBlank()) {
                diag("서버 미설정 → 폴백 불가")
                return
            }
            val token = getSharedPreferences("server_auth", MODE_PRIVATE).getString("jwt", "") ?: ""
            val url = "$base/media_audio_only?v=$videoId&token=$token"
            diag("서버 폴백 URL: ${url.take(120)}")
            withContext(Dispatchers.Main) {
                val meta = androidx.media3.common.MediaMetadata.Builder()
                    .setTitle(currentTitle)
                    .setArtist(currentArtist.ifBlank { currentChannel })
                    .setAlbumTitle(currentChannel)
                    .setArtworkUri(android.net.Uri.parse(currentThumb))
                    .build()
                val mi = androidx.media3.common.MediaItem.Builder()
                    .setUri(url)
                    .setMediaId(videoId)
                    .setMediaMetadata(meta)
                    .build()
                mediaController?.setMediaItem(mi)
                if (posMs > 0L) mediaController?.seekTo(posMs)
                mediaController?.prepare()
                mediaController?.playWhenReady = true
            }
            diag("서버 폴백 재생 시작 (pos=${posMs}ms)")
        } catch (e: Exception) {
            diag("서버 폴백 실패: ${e.message}")
        }
    }

    /** ★ 큐는 안 건드리고 다음 곡 스트림만 캐시 */
    private fun prefetchNextStreamOnly() {
        bgScope.launch {
            try {
                val q = QueueManager.get(this@AudioPlayerActivity)
                val idx = q.indexOfFirst { it.videoId == currentVideoId }
                if (idx < 0 || idx >= q.size - 1) return@launch
                val next = q[idx + 1]
                if (prefetchedStreams.containsKey(next.videoId)) return@launch
                val result = kotlinx.coroutines.withTimeoutOrNull(15_000) {
                    YouTubeStream.extractAudioOnly(next.videoId)
                } ?: return@launch
                if (result.hasAny) {
                    prefetchedStreams[next.videoId] = result
                    diag("prefetchStreamOnly: ${next.videoId} 캐시 완료")
                }
            } catch (_: Exception) {}
        }
    }

    

    /** 라디오 5곡 병렬 서버 prefetch (HEAD → 백그라운드 다운로드 트리거) */
    private fun prefetchRadio5(videoIds: List<String>) {
        // ★★★ [수정] 재생 준비 안 됐으면 프리페치 skip (자원 경쟁 방지) ★★★
        val mc = mediaController
        if (mc == null || mc.playbackState != Player.STATE_READY) {
            diag("prefetchRadio5 skip: player state=${mc?.playbackState}")
            return
        }
        val validIds = videoIds.filter { it.isNotBlank() && !it.startsWith("local:") }.take(5)
        if (validIds.isEmpty()) return
        if (YouTubeStream.phoneAttemptAllowed()) {
            diag("prefetchRadio5 skip: phone-first active")
            return
        }
        bgScope.launch(Dispatchers.IO) {
            val token = try {
                MyApp.instance.getSharedPreferences("server_auth", android.content.Context.MODE_PRIVATE)
                    .getString("jwt", null)
            } catch (_: Exception) { null } ?: return@launch
            val client = MyApp.sharedHttpClient.newBuilder()
                .connectTimeout(5, java.util.concurrent.TimeUnit.SECONDS)
                .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                .build()
            kotlinx.coroutines.coroutineScope {
                validIds.forEach { vid ->
                    launch {
                        try {
                            val url = "${ServerConfig.get()}/media_audio_only?v=$vid&token=$token"
                            val req = okhttp3.Request.Builder().url(url).head()
                                .header("Authorization", "Bearer $token").build()
                            client.newCall(req).execute().use { it.code }
                            diag("prefetchRadio5: media_audio_only $vid")
                        } catch (_: Exception) {}
                    }
                }
            }
        }
    }

    private fun prefetchNext(delayMs: Long = 0L) {
        if (isLocalMode) {
            diag("prefetch: local 모드 → skip")
            return
        }
        if (delayMs > 0) {
            bgScope.launch {
                kotlinx.coroutines.delay(delayMs)
                prefetchNext(0L)
            }
            return
        }
        val mcForReady = safeMediaController()
        if (mcForReady == null || mcForReady.playbackState != Player.STATE_READY) {
            diag("prefetch skip: player not READY (state=${mcForReady?.playbackState})")
            return
        }
        
        // ★ 다운로드된 곡은 프리페치 필요 없음 (로컬 즉시 재생)
        bgScope.launch {
            try {
                val dao = HistoryDatabase.get(applicationContext).downloadDao()
                val downloaded = dao.getAllOnce().filter { it.isAudioOnly }.map { it.videoId }.toSet()
                if (downloaded.isNotEmpty()) {
                    diag("prefetch: 다운로드된 곡 ${downloaded.size}개 (로컬 우선)")
                }
            } catch (_: Exception) {}
        }
        if (pref?.getBoolean("service_stopped", false) == true) {
            diag("prefetch: service_stopped=true → skip")
            return
        }

        // ★ 이미 실행 중이면 skip (중복 방지)
        if (prefetchJob?.isActive == true) {
            diag("prefetch: 이미 실행 중 → skip")
            return
        }
        
        prefetchJob = bgScope.launch {
            try {
                if (extractInProgress) {
                    diag("prefetch: extract 진행 중 → skip")
                    return@launch
                }

                val queue = QueueManager.get(this@AudioPlayerActivity)
                val curIdx = queue.indexOfFirst { it.videoId == currentVideoId }
                
                // ★ 큐에 다음 3곡 미리 캐시 (병렬)
                val toPrefetch = mutableListOf<HomeVideo>()
                if (curIdx >= 0) {
                    for (i in (curIdx + 1) until minOf(curIdx + 6, queue.size)) {
                        val item = queue[i]
                        if (item.videoId !in failedIds && !prefetchedStreams.containsKey(item.videoId)) {
                            toPrefetch.add(item)
                        }
                    }
                }
                
                // ★ 큐가 부족하면 라디오 검색을 병렬로 (곡 끝나기 전에 준비)
                if (toPrefetch.isEmpty() || curIdx >= queue.size - 2) {
                    diag("prefetch: 큐 부족 → 라디오 병렬 검색 시작")
                    try {
                        fillQueueFromRadio()
                    } catch (e: Exception) {
                        diag("fillQueue err: ${e.message}")
                    }
                    // ★ await 후 큐 재계산해서 toPrefetch를 실제로 채움
                    val newQ = QueueManager.get(this@AudioPlayerActivity)
                    val newCur = newQ.indexOfFirst { it.videoId == currentVideoId }
                    if (newCur >= 0) {
                        for (i in (newCur + 1) until minOf(newCur + 6, newQ.size)) {
                            val it2 = newQ[i]
                            if (it2.videoId !in failedIds && !prefetchedStreams.containsKey(it2.videoId)) {
                                toPrefetch.add(it2)
                            }
                        }
                    }
                    diag("prefetch: 라디오 후 toPrefetch.size=${toPrefetch.size}")
                }
                
                // ★ 큐의 다음 곡들 순차 캐시 (Piped 동시 요청 부담 회피)
                diag("prefetch: toPrefetch.size=${toPrefetch.size}, ids=${toPrefetch.map { it.videoId.take(11) }}")
                if (toPrefetch.isNotEmpty()) {
                    diag("prefetch: ${toPrefetch.size}곡 순차 캐시 시작")
                    kotlinx.coroutines.coroutineScope {
                        // ★ 3개 병렬 배치 (개별 timeout 30초)
                        val chunks = toPrefetch.chunked(2)
                        for ((batchIdx, batch) in chunks.withIndex()) {
                            val deferreds = batch.mapIndexed { i, item ->
                                bgScope.async(kotlinx.coroutines.Dispatchers.IO) {
                                    val idx = batchIdx * 2 + i
                                    try {
                                        if (prefetchedStreams.containsKey(item.videoId)) {
                                            diag("prefetch skip (이미 캐시): ${item.videoId}")
                                            return@async null
                                        }
                                        if (prefetchedStreams.size >= 3) return@async null
                                        diag("prefetch 시작[$idx]: ${item.videoId}")
                                        val result = kotlinx.coroutines.withTimeoutOrNull(30_000) {
                                            YouTubeStream.extractAudioOnly(item.videoId)
                                        }
                                        if (result == null) {
                                            diag("prefetch timeout[$idx]: ${item.videoId}")
                                            return@async null
                                        }
                                        if (result.hasAny) {
                                            prefetchedStreams[item.videoId] = result
                                            diag("prefetch 완료[$idx]: ${item.videoId} (cache=${prefetchedStreams.size})")
                                            result
                                        } else {
                                            diag("prefetch 실패[$idx]: ${item.videoId} (hasAny=false)")
                                            null
                                        }
                                    } catch (e: Exception) {
                                        diag("prefetch err[$idx]: ${item.videoId} - ${e.message}")
                                        null
                                    }
                                }
                            }
                            deferreds.forEach {
                                try { it.await() } catch (e: Exception) {
                                    android.util.Log.e("Prefetch", "batch await err", e)
                                }
                            }
                            diag("prefetch 배치[$batchIdx] 완료 (cache=${prefetchedStreams.size})")
                        }
                    }
                }
            } catch (e: Exception) {
                diag("prefetch err: ${e.message}")
            }
        }
    }
    
    private var fillQueueRunning = false

    /** 큐가 부족할 때 라디오에서 채우기 (병렬 소스) */
    private suspend fun fillQueueFromRadio() {
        if (fillQueueRunning) {
            diag("fillQueue: 이미 실행 중 → skip")
            return
        }
        fillQueueRunning = true
        try {
        val artistName = currentArtist.ifBlank { currentChannel }
        
        // ★★★ 다양성 라디오: 같은 분위기 + 다양한 아티스트/장르/시대 ★★★
        val existingIds = QueueManager.get(this@AudioPlayerActivity).map { it.videoId }.toSet()
        val recentArtists = lastRelatedCache
            .take(10)
            .map { it.channel }
            .filter { it.isNotBlank() }
            .toSet()
        val combined = try {
            DiversityRadio.fetch(
                videoId = currentVideoId,
                title = currentTitle,
                channel = currentChannel,
                excludeIds = existingIds + failedIds,
                recentArtists = recentArtists,
                max = 10
            )
        } catch (_: Exception) { emptyList() }
        
        if (combined.isNotEmpty()) {
            for (v in combined) {
                val hv = HomeVideo(v.videoId, v.title, v.channel, v.thumbnail)
                QueueManager.add(this@AudioPlayerActivity, hv)
            }
            diag("라디오 ${combined.size}곡 큐 추가")
            
            // ★ 5곡 병렬 HEAD → 서버 백그라운드 다운로드
            prefetchRadio5(combined.map { it.videoId })
        }
        } finally {
            fillQueueRunning = false
        }
    }


    /** ★ 비활성화: ExoPlayer 큐에 미리 추가하지 않음 (조기 재생 방지) */
    private fun addToExoQueue(target: HomeVideo, result: YouTubeStream.StreamResult) {
        diag("addToExoQueue: skip — ${target.videoId} (조기 재생 방지)")
    }

    private fun attachEqualizer() {
        val session = PlaybackService.exoPlayer?.audioSessionId ?: 0
        if (session != 0) {
            EqualizerManager.attach(session)
            val savedGain = pref?.getInt("loudness_gain_mb", 0) ?: 0
            LoudnessManager.attach(session, savedGain)
        }
        // ★ video 트랙 비활성화는 loadAudio에서 이미 처리 → 중복 제거
    }

    private fun updateUI() {
        // ★ intent에 곡이 명시됐으면 prefs 우선 로직 skip
        // (fresh selection이 prefs로 덮어씌워지는 버그 방지)
        val intentHasTrack = intent.getStringExtra("VIDEO_ID")?.isNotBlank() == true
        if (!intentHasTrack) {
            try {
                val prefId = pref?.getString("current_video_id", null)
                if (prefId != null && prefId.isNotBlank() && prefId != currentVideoId) {
                    diag("updateUI: prefs 복원 ($prefId vs $currentVideoId)")
                    currentVideoId = prefId
                    currentTitle = pref?.getString("current_title", "") ?: currentTitle
                    currentChannel = pref?.getString("current_channel", "") ?: currentChannel
                    currentThumb = pref?.getString("current_thumbnail", "") ?: currentThumb
                }
            } catch (_: Exception) {}
        }

        val isLocal = currentVideoId.startsWith("local:") || currentVideoId.isBlank()
        findViewById<View>(R.id.btnVideoMode)?.visibility = if (isLocal) View.GONE else View.VISIBLE
        if (isShowingChapterTitle) {
            tvTitle.text = chapterTitleToShow
            tvChannel.text = "🎵 챕터 이동"
        } else {
            tvTitle.text = currentTitle
            tvChannel.text = currentChannel
        }
        if (currentThumb.isNotEmpty()) {
            Glide.with(this).load(currentThumb).into(ivArt)
            Glide.with(this).load(currentThumb).into(ivBackground)
        }
        extractArtistAsync()
    }

    private fun extractArtistAsync() {
        val vid = currentVideoId
        val t = currentTitle
        val c = currentChannel
        bgScope.launch {
            try {
                val result = ArtistExtractor.extract(vid, t, c)
                if (vid == currentVideoId) {
                    currentArtist = result
                    safeRunOnUiThread { refreshMediaMetadata() }
                }
            } catch (e: Exception) { }
        }
    }

    private fun refreshMediaMetadata() {
        if (currentVideoId.startsWith("local:")) return
        runOnUiThread {
            try {
                val mc = safeMediaController() ?: return@runOnUiThread
                val item = mc.currentMediaItem ?: return@runOnUiThread
                val url = item.localConfiguration?.uri?.toString() ?: return@runOnUiThread


        val artist = currentArtist.ifBlank { currentChannel }
        val metadata = MediaMetadata.Builder()
            .setTitle(if (isShowingChapterTitle && lastShownChapterTitle.isNotBlank()) lastShownChapterTitle else currentTitle)
            .setArtist(artist)
            .setAlbumTitle(currentChannel)
            .setArtworkUri(android.net.Uri.parse(currentThumb))
            .build()

        val newItem = MediaItem.Builder()
            .setUri(url)
            .setMediaId(currentVideoId)
            .setMediaMetadata(metadata)
            .build()

        val idx = mc.currentMediaItemIndex
        if (idx >= 0 && idx < mc.mediaItemCount) {
            mc.replaceMediaItem(idx, newItem)
        } else {
            val pos = mc.currentPosition
            val wasPlaying = mc.isPlaying
            mc.setMediaItem(newItem, pos)
            mc.prepare()
            if (wasPlaying) mc.play()
        }
            } catch (e: Exception) {
                diag("refreshMetadata err: ${e.message}")
            }
        }
    }
    private fun trySkipToNextInQueue(failedVideoId: String) {
        if (isDestroyed || isFinishing) {
            diag("trySkip destroyed - skip")
            return
        }
        try {
            // ★ local 실패 시 YouTube 검색 금지 (playNextLocal로)
            if (failedVideoId.startsWith("local:") || isLocalMode) {
                diag("trySkip: local → playNextLocal (YouTube X)")
                failedIds.add(failedVideoId)
                loadingNext = false
                bgScope.launch { delay(300); playNextLocal() }
                return
            }

            failedIds.add(failedVideoId)
            diag("failedIds += $failedVideoId (총 ${failedIds.size}개)")

            val queue = QueueManager.get(this)
            val curIdx = queue.indexOfFirst { it.videoId == failedVideoId }
            diag("trySkip: queue=${queue.size} curIdx=$curIdx failed=$failedVideoId")

            if (queue.isEmpty()) {
                diag("trySkip: 큐 비었음 → playNextRelatedBg")
                playNextRelatedBg()
                return
            }
            // ★ 큐에서 제거하지 않음 (순서 유지)

            if (curIdx < 0) {
                val first = queue.firstOrNull { it.videoId !in failedIds }
                if (first != null) {
                    currentVideoId = first.videoId
                    currentTitle = first.title
                    currentChannel = first.channel
                    currentThumb = first.thumbnail
                    safeRunOnUiThread { updateUI() }
                    loadAudio(first.videoId, isInitial = false)
                }
                return
            }
            var nextIdx = curIdx + 1
            while (nextIdx < queue.size && queue[nextIdx].videoId in failedIds) {
                nextIdx++
            }
            if (nextIdx < queue.size) {
                val next = queue[nextIdx]
                currentVideoId = next.videoId
                currentTitle = next.title
                currentChannel = next.channel
                currentThumb = next.thumbnail
                QueueManager.setCurrent(this, next.videoId)
                runOnUiThread { updateUI() }
                loadAudio(next.videoId, isInitial = false)
            } else {
                diag("trySkip: 큐 마지막 곡")
            }
        } catch (e: Exception) {
            diag("trySkip err: ${e.message}")
        }
    }

        private var lastChapterVideoId: String? = null
    private var chapterLoadJob: kotlinx.coroutines.Job? = null

    private fun loadChapters(videoId: String) {
        chapterLoadJob?.cancel()
        chapterLoadJob = bgScope.launch {
            try {
                val prevChapterVideoId = lastChapterVideoId
                if (prevChapterVideoId != null && prevChapterVideoId != videoId) {
                    ServerChapterApi.cancelAnalysis(this@AudioPlayerActivity, prevChapterVideoId)
                }
                lastChapterVideoId = videoId
                // ★ 곡 전환 시 이전 챕터 즉시 초기화
                currentChapters = emptyList()
                lastShownChapterTitle = ""
                diag("챕터 초기화: $videoId")
                // ★ 서버 캐시 우선 조회
                val cachedChapters = ServerChapterApi.getCached(this@AudioPlayerActivity, videoId)
                if (cachedChapters != null) {
                    currentChapters = cachedChapters.mapIndexed { idx, it -> Chapter(it.startMs, it.title.ifBlank { "구간 ${idx + 1}" }) }
                    startChapterWatcher()
                    diag("서버 캐시 챕터 적용: ${cachedChapters.size}개")
                    val arr = org.json.JSONArray()
                    for (ch in currentChapters) {
                        val o = org.json.JSONObject()
                        o.put("startMs", ch.startMs)
                        o.put("title", ch.title)
                        arr.put(o)
                    }
                    getSharedPreferences("chapter_prefs", MODE_PRIVATE)
                        .edit().putString("chapters", arr.toString()).apply()
                    return@launch
                }
                getSharedPreferences("chapter_prefs", MODE_PRIVATE)
                    .edit().remove("chapters").apply()

                                                                        // ★ R8: YouTube 자동 챕터 fallback
                                                                        val autoChapters = YouTubeChapters.fetchAuto(videoId)
                                                                        if (autoChapters.size >= 2) {
                                                                            currentChapters = autoChapters
                                                                            startChapterWatcher()
                                                                            diag("YouTube 자동 챕터 적용: ${autoChapters.size}개")

                                                                            val autoArr = org.json.JSONArray()
                                                                            for (ch in autoChapters) {
                                                                                val o = org.json.JSONObject()
                                                                                o.put("startMs", ch.startMs)
                                                                                o.put("title", ch.title)
                                                                                autoArr.put(o)
                                                                            }
                                                                            getSharedPreferences("chapter_prefs", MODE_PRIVATE)
                                                                                .edit().putString("chapters", autoArr.toString()).apply()

                                                                            maybeSubmitServerAnalysis(videoId, autoChapters, "")
                                                                            return@launch
                                                                        }
                val (desc, _, duration) = YouTubeStream.fetchMetadata(videoId)
                if (videoId != currentVideoId) return@launch
                currentDescription = desc
                var chapters = YouTubeChapters.parse(desc)
                if (chapters.size < 2 && duration > 600) {
                    diag("Groq AI 타임스탬프 생성 시작 (duration=${duration}초)")
                    val aiTimestamps = GroqChapterExtractor.generateTimestamps(desc, duration)
                    if (aiTimestamps.isNotBlank()) {
                        chapters = YouTubeChapters.parse(aiTimestamps)
                        diag("Groq AI 타임스탬프 완료: ${chapters.size}개")
                    }
                }
                        if (chapters.isEmpty()) {
                            diag("챕터 0개 → 서버 분석 요청")
                            maybeSubmitServerAnalysis(videoId, emptyList(), desc)
                            return@launch
                        }

if (chapters.isNotEmpty()) {
                    currentChapters = chapters
                    startChapterWatcher()
                }
                diag("챕터 로드: ${chapters.size}개 (현재: ${currentChapters.size}개)")
                // ★★★ Service가 읽을 수 있도록 SharedPreferences에 저장 ★★★
                try {
                    if (chapters.isNotEmpty()) {
                        val arr = org.json.JSONArray()
                        for (ch in chapters) {
                            val o = org.json.JSONObject()
                            o.put("startMs", ch.startMs)
                            o.put("title", ch.title)
                            arr.put(o)
                        }
                        getSharedPreferences("chapter_prefs", MODE_PRIVATE)
                            .edit().putString("chapters", arr.toString()).apply()
                        diag("챕터 저장 완료 (${chapters.size}개)")
                    } else {
                        diag("챕터 0개 → 기존 prefs 유지 (서버 2차 대기)")
                    }
                    if (chapters.isNotEmpty()) {
                        maybeSubmitServerAnalysis(videoId, chapters, desc)
                    }
                } catch (e: Exception) {
                    diag("챕터 저장 err: ${e.message}")
                }
            } catch (e: Exception) {
                diag("metadata/Groq err: ${e.message}")
            }
        }
    }

    private var pendingChapterRefresh = false

    private fun openGoogleSongSearch() {
        val query = currentChapters.lastOrNull {
            it.startMs <= (mediaController?.currentPosition ?: 0L)
        }?.title ?: currentTitle
        val intent = android.content.Intent(android.content.Intent.ACTION_WEB_SEARCH).apply {
            setPackage("com.google.android.googlequicksearchbox")
            putExtra("query", query)
        }
        pendingChapterRefresh = true
        try {
            startActivity(intent)
        } catch (e: Exception) {
            try {
                startActivity(
                    android.content.Intent(android.content.Intent.ACTION_WEB_SEARCH)
                        .putExtra("query", query)
                )
            } catch (_: Exception) {
                pendingChapterRefresh = false
                android.widget.Toast.makeText(this, "Google 검색을 열 수 없습니다", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun requestChapterReidentify() {
        val videoId = currentVideoId
        if (videoId.isBlank() || videoId.startsWith("local:")) {
            android.widget.Toast.makeText(this, "재인식할 영상이 없습니다", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val token = MyApp.instance.getSharedPreferences("server_auth", android.content.Context.MODE_PRIVATE).getString("jwt", "") ?: ""
        diag("chapter identify jwt len=${token.length}")
        if (token.isBlank()) {
            android.widget.Toast.makeText(this, "서버 로그인이 필요합니다", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val streamUrl = mediaController?.currentMediaItem?.localConfiguration?.uri?.toString() ?: ""
        val durationMs = (mediaController?.duration ?: 0L).coerceAtLeast(0L)
        android.widget.Toast.makeText(this, "챕터 재인식을 요청했습니다", android.widget.Toast.LENGTH_SHORT).show()
        bgScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val url = "${ServerConfig.get()}/chapters/analyze"
                val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 10000
                conn.readTimeout = 15000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("Authorization", "Bearer $token")
                val body = org.json.JSONObject()
                    .put("videoId", videoId)
                    .put("audioUrl", streamUrl)
                    .put("durationMs", durationMs)
                    .put("force", true)
                    .toString()
                    .toByteArray(Charsets.UTF_8)
                conn.outputStream.use { it.write(body) }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                diag("chapter reidentify: code=$code resp=$text")
                val jobId = try {
                    org.json.JSONObject(text).optString("jobId", "")
                } catch (_: Exception) {
                    ""
                }
                if (code !in 200..299 || jobId.isBlank()) {
                    runOnUiThread {
                        android.widget.Toast.makeText(
                            this@AudioPlayerActivity,
                            "챕터 재인식 요청 실패: $code",
                            android.widget.Toast.LENGTH_SHORT
                        ).show()
                    }
                    return@launch
                }
                safeRunOnUiThread {
                    android.widget.Toast.makeText(
                        this@AudioPlayerActivity,
                        "챕터 재인식이 시작되었습니다",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }

                // ★ 재인식 결과 폴링 및 자동 갱신
                var attempts = 0
                while (attempts < 10) {
                    kotlinx.coroutines.delay(15000)
                    attempts++
                    try {
                        val resultUrl = "${ServerConfig.get()}/chapters/result?jobId=$jobId"
                        val rc = java.net.URL(resultUrl).openConnection() as java.net.HttpURLConnection
                        rc.requestMethod = "GET"
                        rc.connectTimeout = 5000
                        rc.readTimeout = 15000
                        rc.setRequestProperty("Authorization", "Bearer $token")
                        val rcode = rc.responseCode
                        if (rcode !in 200..299) continue
                        val rtext = rc.inputStream.bufferedReader().use { it.readText() }
                        val rjson = org.json.JSONObject(rtext)
                        val status = rjson.optString("status", "")
                        if (status != "complete") continue
                        val arr = rjson.optJSONArray("chapters") ?: continue
                        val titlesArr = rjson.optJSONArray("titles")
                        val parsed = mutableListOf<Chapter>()
                        for (i in 0 until arr.length()) {
                            val o = arr.getJSONObject(i)
                            val title = titlesArr?.optString(i, "")?.takeIf { it.isNotBlank() }
                                ?: o.optString("title", "구간 ${i + 1}")
                            parsed.add(Chapter(o.optLong("startMs", 0L), title))
                        }
                        if (parsed.size < 2 || currentVideoId != videoId) continue
                        val merged = parsed.distinctBy { it.startMs }
                        safeRunOnUiThread {
                            currentChapters = merged
                            lastShownChapterTitle = ""
                            val saved = org.json.JSONArray()
                            merged.forEach { ch ->
                                saved.put(org.json.JSONObject().apply {
                                    put("startMs", ch.startMs)
                                    put("title", ch.title)
                                })
                            }
                            getSharedPreferences("chapter_prefs", MODE_PRIVATE)
                                .edit().putString("chapters", saved.toString()).apply()
                            refreshMediaMetadata()
                            startChapterWatcher()
                            chapterTickView.update(currentChapters, mediaController?.duration ?: 0L)
                            android.widget.Toast.makeText(
                                this@AudioPlayerActivity,
                                "챕터 재인식 완료: ${merged.size}개",
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        }
                        break
                    } catch (_: Exception) {}
                }
            } catch (e: Exception) {
                diag("chapter reidentify err: ${e.message}")
                safeRunOnUiThread {
                    android.widget.Toast.makeText(
                        this@AudioPlayerActivity,
                        "챕터 재인식 오류: ${e.message}",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun maybeSubmitServerAnalysis(videoId: String, groqChapters: List<Chapter>, desc: String) {
        if (videoId.isBlank() || videoId.startsWith("local:")) return

        // ★ desc에 타임스탬프 있으면 그대로 사용 (Foote skip)
        val descChapters = YouTubeChapters.parse(desc)
        val descHasTs = descChapters.size >= 5 && desc.contains(Regex("\\d{1,2}:\\d{2}"))
        if (descHasTs) {
            diag("desc 타임스탬프 우선 사용: ${descChapters.size}개 (Foote skip)")
            val merged = descChapters.map { Chapter(it.startMs, it.title) }.distinctBy { it.startMs }
            runOnUiThread {
                currentChapters = merged
                lastShownChapterTitle = ""
                val arr = org.json.JSONArray()
                merged.forEach { arr.put(org.json.JSONObject().apply { put("startMs", it.startMs); put("title", it.title) }) }
                getSharedPreferences("chapter_prefs", MODE_PRIVATE).edit().putString("chapters", arr.toString()).apply()
                diag("desc 챕터 적용: ${merged.size}개")
            }
            // 서버 2차 분석도 진행 (챕터 캐시 생성 필요)
        }
        val streamUrl = mediaController?.currentMediaItem?.localConfiguration?.uri?.toString() ?: ""
        var dur = mediaController?.duration ?: 0L
        if (dur <= 0L) {
            dur = (groqChapters.lastOrNull()?.startMs ?: 0L) + 60_000L
            if (dur <= 0L) return
            diag("duration fallback 사용: $dur")
        }
        if (!ServerChapterApi.markSubmitted(videoId)) { diag("이미 제출됨: $videoId"); return }
        diag("서버 2차 분석 제출: $videoId")
        val groqSegments = org.json.JSONArray()
        for (c in groqChapters) {
            val o = org.json.JSONObject()
            o.put("startMs", c.startMs)
            o.put("title", c.title)
            groqSegments.put(o)
        }
        bgScope.launch {
            val result = ServerChapterApi.analyze(this@AudioPlayerActivity, videoId, streamUrl, dur, groqSegments)
            if (result == null || result.chapters.size < 2) { diag("서버 분석 실패/부족"); return@launch }
            if (currentVideoId != videoId) { diag("곡 바뀜 → skip"); return@launch }
            val server = result.chapters
            val serverTitles = result.titles
            val hasAnyServerTitle = serverTitles.any { it.isNotBlank() } || server.any { it.title.isNotBlank() }
            val groqTitles = if (!hasAnyServerTitle && desc.isNotBlank()) {
                diag("Groq retitle 호출 (서버 titles 없음)")
                val candidates = server
                    .map { it.title }
                    .filter { it.isNotBlank() }
                    .filter { !it.startsWith("구간") }
                    .filter { !it.contains("Unknown Artist") }
                    .filter { !it.contains("Various Artists") }
                GroqChapterExtractor.retitleSegments(desc, server.map { it.startMs to it.endMs }, dur / 1000, candidates)
            } else {
                emptyList()
            }
            if (groqTitles.isNotEmpty()) ServerChapterApi.saveTitles(this@AudioPlayerActivity, videoId, groqTitles)
            val merged = server.mapIndexed { idx, s ->
                val title = serverTitles.getOrNull(idx)?.takeIf { it.isNotBlank() }
                    ?: s.title.takeIf { it.isNotBlank() }
                    ?: groqTitles.getOrNull(idx)?.takeIf { it.isNotBlank() }
                    ?: "구간 ${idx + 1}"
                Chapter(s.startMs, title)
            }.distinctBy { it.startMs }
            runOnUiThread {
                currentChapters = merged
                lastShownChapterTitle = ""
                val arr = org.json.JSONArray()
                merged.forEach { arr.put(org.json.JSONObject().apply { put("startMs", it.startMs); put("title", it.title) }) }
                getSharedPreferences("chapter_prefs", MODE_PRIVATE).edit().putString("chapters", arr.toString()).apply()
                startChapterWatcher()
                diag("서버 챕터 적용: ${merged.size}개")
            }
        }
    }

    private fun startChapterWatcher() {
        chapterWatcherJob?.cancel()
        lastShownChapterTitle = ""
        chapterWatcherJob = lifecycleScope.let { scope ->
            kotlinx.coroutines.CoroutineScope(scope.coroutineContext).launch {
                while (isActive && !isDestroyed && !isFinishing) {
                    try {
                        val mc = mediaController
                        chapterTickView.update(currentChapters, mc?.duration ?: 0L)
                        if (mc != null && mc.isPlaying && currentChapters.isNotEmpty()) {
                            val pos = mc.currentPosition
                            val cur = currentChapters.lastOrNull { it.startMs <= pos }
                            val title = cur?.title ?: ""
                            if (title.isNotBlank() && title != lastShownChapterTitle) {
                                lastShownChapterTitle = title
                                updateChapterMetadataAudioQuiet(title)
                            }
                        }
                    } catch (_: Exception) {}
                    kotlinx.coroutines.delay(1000L)
                }
            }
        }
    }

    private fun stopChapterWatcher() {
        try { chapterWatcherJob?.cancel() } catch (_: Exception) {}
        chapterWatcherJob = null
    }

    private fun showChapterBottomSheet() {
        try {
            if (currentChapters.isEmpty()) {
                val vid = currentVideoId
                if (vid.isNotBlank() && !vid.startsWith("local:")) {
                    android.widget.Toast.makeText(this, "서버 챕터 확인 중...", android.widget.Toast.LENGTH_SHORT).show()
                    bgScope.launch {
                        val cached = ServerChapterApi.getCached(this@AudioPlayerActivity, vid)
                        if (cached != null && cached.size >= 2 && currentVideoId == vid) {
                            val mapped = cached.mapIndexed { idx, it ->
                                Chapter(it.startMs, it.title.ifBlank { "구간 ${idx + 1}" })
                            }.distinctBy { it.startMs }
                            runOnUiThread {
                                currentChapters = mapped
                                startChapterWatcher()
                                showChapterBottomSheet()
                            }
                        } else {
                            runOnUiThread {
                                android.widget.Toast.makeText(this@AudioPlayerActivity, "챕터가 없습니다", android.widget.Toast.LENGTH_SHORT).show()
                            }
                        }
                    }
                    return
                }
                android.widget.Toast.makeText(this, "챕터가 없습니다", android.widget.Toast.LENGTH_SHORT).show()
                return
            }

            val sheet = com.google.android.material.bottomsheet.BottomSheetDialog(this)
            val container = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                setPadding(48, 40, 48, 48)
                setBackgroundColor(0xFF121214.toInt())
            }

            val header = android.widget.TextView(this).apply {
                text = "챕터"
                textSize = 18f
                setTextColor(0xFFFFFFFF.toInt())
                setPadding(0, 0, 0, 24)
            }
            container.addView(header)

            val curPos = mediaController?.currentPosition ?: 0L
            val activeChapter = currentChapters.lastOrNull { it.startMs <= curPos }

            var activeRow: android.widget.TextView? = null
            currentChapters.forEach { chapter ->
                val isActive = chapter.startMs == activeChapter?.startMs
                val row = android.widget.TextView(this).apply {
                    text = chapterTime(chapter.startMs) + "  " + chapter.title
                    textSize = 15f
                    setTextColor(if (isActive) 0xFFFFFFFF.toInt() else 0xFFE8E8EA.toInt())
                    setBackgroundColor(if (isActive) 0xFF2A2E37.toInt() else 0x00000000)
                    setPadding(24, 24, 24, 24)
                    setOnClickListener {
                        mediaController?.seekTo(chapter.startMs)
                        sheet.dismiss()
                    }
                    setOnLongClickListener {
                        android.app.AlertDialog.Builder(this@AudioPlayerActivity)
                            .setTitle(chapter.title)
                            .setItems(arrayOf(" 제목 수정", "현재 구간 서버 재인식", "✂️ 여기서 분리", "◀ 시작 -1초", "▶ 시작 +1초", "◀ 종료 -1초", "▶ 종료 +1초")) { _, which ->
                                when (which) {
                                    0 -> {
                                        val input = android.widget.EditText(this@AudioPlayerActivity)
                                        input.setText(chapter.title)
                                        android.app.AlertDialog.Builder(this@AudioPlayerActivity)
                                            .setTitle("챕터 제목 수정")
                                            .setView(input)
                                            .setPositiveButton("저장") { _, _ ->
                                                val newTitle = input.text.toString().trim()
                                                if (newTitle.isNotEmpty()) {
                                                    saveChapterTitles(chapter.startMs, newTitle, sheet)
                                                }
                                            }
                                            .setNegativeButton("취소", null)
                                            .show()
                                    }
                                    1 -> {
                                        sheet.dismiss()
                                        requestChapterIdentify(chapter.startMs, true)
                                    }
                                    2 -> {
                                        val pos = mediaController?.currentPosition ?: 0L
                                        if (pos <= 0L) {
                                            android.widget.Toast.makeText(
                                                this@AudioPlayerActivity,
                                                "재생 위치를 확인할 수 없습니다",
                                                android.widget.Toast.LENGTH_SHORT
                                            ).show()
                                        } else {
                                            sheet.dismiss()
                                            splitChapterAt(pos)
                                        }
                                    }
                                    3 -> adjustChapterBoundary(chapter.startMs, "start", -1000L, sheet)
                                    4 -> adjustChapterBoundary(chapter.startMs, "start", 1000L, sheet)
                                    5 -> adjustChapterBoundary(chapter.startMs, "end", -1000L, sheet)
                                    6 -> adjustChapterBoundary(chapter.startMs, "end", 1000L, sheet)
                                }
                            }
                            .setNegativeButton("취소", null)
                            .show()
                        true
                    }
                }
                if (isActive) activeRow = row
                container.addView(row)
            }

            val scroll = android.widget.ScrollView(this).apply {
                addView(container)
            }
            sheet.setContentView(scroll)
            sheet.show()
            activeRow?.let { row ->
                scroll.post {
                    try {
                        scroll.scrollTo(0, row.top)
                    } catch (_: Exception) {}
                }
            }
        } catch (e: Exception) {
            diag("chapter sheet err: ${e.message}")
        }
    }

    private fun applyServerChapters(json: org.json.JSONObject) {
        val arr = json.optJSONArray("chapters") ?: return
        if (arr.length() <= 0) return
        val merged = (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Chapter(o.optLong("startMs", 0L), o.optString("title", "구간 ${i + 1}"))
        }.sortedBy { it.startMs }
        runOnUiThread {
            currentChapters = merged
            startChapterWatcher()
        }
        val out = org.json.JSONArray()
        merged.forEach { ch ->
            out.put(org.json.JSONObject().apply {
                put("startMs", ch.startMs)
                put("title", ch.title)
            })
        }
        getSharedPreferences("chapter_prefs", MODE_PRIVATE)
            .edit().putString("chapters", out.toString()).apply()
    }

    private fun postChapterAction(
        path: String,
        body: org.json.JSONObject,
        sheet: com.google.android.material.bottomsheet.BottomSheetDialog?,
        successMessage: String
    ) {
        val videoId = currentVideoId
        if (videoId.isBlank() || videoId.startsWith("local:")) {
            android.widget.Toast.makeText(this, "서버 챕터가 없습니다", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val token = MyApp.instance.getSharedPreferences("server_auth", android.content.Context.MODE_PRIVATE)
            .getString("jwt", "") ?: ""
        if (token.isBlank()) {
            android.widget.Toast.makeText(this, "서버 로그인이 필요합니다", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        body.put("videoId", videoId)
        android.widget.Toast.makeText(this, successMessage, android.widget.Toast.LENGTH_SHORT).show()
        bgScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val conn = java.net.URL("${ServerConfig.get()}$path").openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 10000
                conn.readTimeout = 120000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("Authorization", "Bearer $token")
                conn.outputStream.use { it.write(body.toString().toByteArray(Charsets.UTF_8)) }
                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""
                diag("chapter action $path: code=$code resp=$text")
                if (code in 200..299) {
                    applyServerChapters(org.json.JSONObject(text))
                    runOnUiThread {
                        android.widget.Toast.makeText(this@AudioPlayerActivity, "완료", android.widget.Toast.LENGTH_SHORT).show()
                        sheet?.dismiss()
                        if (sheet != null) {
                            showChapterBottomSheet()
                        }
                    }
                } else {
                    runOnUiThread {
                        android.widget.Toast.makeText(this@AudioPlayerActivity, "요청 실패: $code", android.widget.Toast.LENGTH_SHORT).show()
                    }
                }
            } catch (e: Exception) {
                diag("chapter action err: ${e.message}")
                runOnUiThread {
                    android.widget.Toast.makeText(this@AudioPlayerActivity, "오류: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun splitChapterAt(startMs: Long) {
        postChapterAction(
            "/chapters/split",
            org.json.JSONObject().put("startMs", startMs),
            null,
            "챕터를 분리합니다"
        )
    }

    private fun adjustChapterBoundary(
        startMs: Long,
        field: String,
        deltaMs: Long,
        sheet: com.google.android.material.bottomsheet.BottomSheetDialog?
    ) {
        val idx = currentChapters.indexOfFirst { it.startMs == startMs }
        if (idx < 0) {
            android.widget.Toast.makeText(this, "챕터를 찾을 수 없습니다", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        postChapterAction(
            "/chapters/adjust",
            org.json.JSONObject()
                .put("chapterIndex", idx)
                .put("field", field)
                .put("deltaMs", deltaMs),
            sheet,
            "챕터 경계를 조정합니다"
        )
    }

    private fun requestChapterIdentify(startMs: Long, fromChapterStart: Boolean = false) {
        val videoId = currentVideoId
        if (videoId.isBlank() || videoId.startsWith("local:")) {
            android.widget.Toast.makeText(this, "재인식 할 영상이 없습니다", android.widget.Toast.LENGTH_SHORT).show()
            return
        }

        val token = MyApp.instance.getSharedPreferences("server_auth", android.content.Context.MODE_PRIVATE).getString("jwt", "") ?: ""
        if (token.isBlank()) {
            android.widget.Toast.makeText(this, "서버 로그인이 필요합니다", android.widget.Toast.LENGTH_SHORT).show()
            return
        }

        android.widget.Toast.makeText(this, "현재 구간 재인식을 요청했습니다", android.widget.Toast.LENGTH_SHORT).show()

        bgScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                val url = "${ServerConfig.get()}/chapters/identify"
                val conn = java.net.URL(url).openConnection() as java.net.HttpURLConnection
                conn.requestMethod = "POST"
                conn.connectTimeout = 10000
                conn.readTimeout = 120000
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/json; charset=utf-8")
                conn.setRequestProperty("Authorization", "Bearer $token")

                val body = org.json.JSONObject()
                    .put("videoId", videoId)
                    .put("positionMs", startMs)
                    .put("fromChapterStart", fromChapterStart)
                    .toString()
                    .toByteArray(Charsets.UTF_8)

                conn.outputStream.use { it.write(body) }

                val code = conn.responseCode
                val text = (if (code in 200..299) conn.inputStream else conn.errorStream)
                    ?.bufferedReader()?.use { it.readText() } ?: ""

                diag("chapter identify: code=$code resp=$text")

                var updated = false
                var resultTitle = ""

                try {
                    val json = org.json.JSONObject(text)

                    // 1) 서버가 전체 챕터 배열을 주면 그대로 반영
                    val chaptersArr = json.optJSONArray("chapters")
                    if (chaptersArr != null && chaptersArr.length() > 0) {
                        val merged = (0 until chaptersArr.length()).map { i ->
                            val o = chaptersArr.getJSONObject(i)
                            Chapter(o.optLong("startMs", 0L), o.optString("title", "구간 ${i + 1}"))
                        }

                        runOnUiThread {
                            currentChapters = merged
                            startChapterWatcher()
                        }

                        val arr = org.json.JSONArray()
                        merged.forEach { ch ->
                            arr.put(org.json.JSONObject().apply {
                                put("startMs", ch.startMs)
                                put("title", ch.title)
                            })
                        }

                        getSharedPreferences("chapter_prefs", MODE_PRIVATE)
                            .edit().putString("chapters", arr.toString()).apply()

                        val serverTitle = json.optString("title")
                        resultTitle = serverTitle.ifBlank {
                            merged.firstOrNull { it.startMs >= startMs }?.title ?: ""
                        }
                        updated = true
                    } else {
                        // 2) 서버가 suggestion만 주면 전달받은 startMs 기준으로 병합
                        val suggestions = json.optJSONArray("suggestions")
                        val first = suggestions?.optJSONObject(0)
                        val title = first?.optString("title") ?: ""
                        val artist = first?.optString("artist") ?: ""
                        val durationSec = first?.optDouble("duration") ?: 0.0

                        if (title.isNotBlank() && durationSec > 0.0) {
                            val songStart = startMs.coerceAtLeast(0L)
                            val songEnd = songStart + (durationSec * 1000L).toLong()
                            val videoDuration = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                mediaController?.duration ?: 0L
                            }

                            val newChapters = mutableListOf<Chapter>()
                            newChapters.add(Chapter(songStart, title))

                            if (videoDuration <= 0L || songEnd < videoDuration - 1000L) {
                                newChapters.add(Chapter(songEnd, "다음 곡"))
                            }

                            val merged = (currentChapters + newChapters)
                                .distinctBy { it.startMs }
                                .sortedBy { it.startMs }

                            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                                currentChapters = merged
                                startChapterWatcher()
                            }

                            val arr = org.json.JSONArray()
                            merged.forEach { ch ->
                                arr.put(org.json.JSONObject().apply {
                                    put("startMs", ch.startMs)
                                    put("title", ch.title)
                                })
                            }

                            getSharedPreferences("chapter_prefs", MODE_PRIVATE)
                                .edit().putString("chapters", arr.toString()).apply()

                            resultTitle = title
                            updated = true

                            diag(
                                "chapter merge: start=$songStart end=$songEnd " +
                                        "title=$title artist=$artist total=${merged.size}"
                            )
                        } else {
                            diag("chapter merge skipped: no usable suggestion")
                        }
                    }
                } catch (e: Exception) {
                    diag("chapter merge err: ${e.message}")
                }

                runOnUiThread {
                    val msg = when {
                        updated && resultTitle.isNotBlank() -> "챕터 추가: $resultTitle"
                        code in 200..299 -> "구간 재인식 완료"
                        else -> "구간 재인식 요청 실패: $code"
                    }
                    android.widget.Toast.makeText(this@AudioPlayerActivity, msg, android.widget.Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                diag("chapter identify err: ${e.message}")
                runOnUiThread {
                    android.widget.Toast.makeText(this@AudioPlayerActivity, "구간 재인식 오류: ${e.message}", android.widget.Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun saveChapterTitles(startMs: Long, newTitle: String, sheet: com.google.android.material.bottomsheet.BottomSheetDialog) {
        if (isLocalMode || currentVideoId.isBlank() || currentVideoId.startsWith("local:")) {
            android.widget.Toast.makeText(this, "로컬 파일은 챕터 제목 수정을 지원하지 않습니다", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        val videoId = currentVideoId
        val titles = currentChapters.map { chapter ->
            if (chapter.startMs == startMs) newTitle else chapter.title
        }
        diag("chapter save start: videoId=$videoId title=$newTitle titles=${titles.size}")

        bgScope.launch {
            val savedOk = try {
                ServerChapterApi.saveTitles(this@AudioPlayerActivity, videoId, titles)
            } catch (e: Exception) {
                diag("chapter save error: ${e.javaClass.simpleName}: ${e.message}")
                false
            }
            runOnUiThread {
                if (savedOk) {
                    currentChapters.forEach { chapter ->
                        if (chapter.startMs == startMs) chapter.title = newTitle
                    }

                    val arr = org.json.JSONArray()
                    currentChapters.forEach {
                        arr.put(org.json.JSONObject().apply {
                            put("startMs", it.startMs)
                            put("title", it.title)
                        })
                    }

                    getSharedPreferences("chapter_prefs", MODE_PRIVATE)
                        .edit().putString("chapters", arr.toString()).apply()

                    val curPos = mediaController?.currentPosition ?: 0L
                    val activeChapter = currentChapters.lastOrNull { it.startMs <= curPos }
                    if (activeChapter?.startMs == startMs) {
                        updateChapterMetadataAudioQuiet(newTitle)
                    }
                    android.widget.Toast.makeText(
                        this@AudioPlayerActivity,
                        "챕터 제목이 저장되었습니다",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()

                    sheet.dismiss()
                    showChapterBottomSheet()
                } else {
                    android.widget.Toast.makeText(
                        this@AudioPlayerActivity,
                        "챕터 제목 저장 실패",
                        android.widget.Toast.LENGTH_SHORT
                    ).show()
                }
            }
        }
    }

    private fun chapterTime(ms: Long): String {
        val total = ms / 1000L
        val h = total / 3600L
        val m = (total % 3600L) / 60L
        val sec = total % 60L
        return if (h > 0L) {
            String.format("%d:%02d:%02d", h, m, sec)
        } else {
            String.format("%d:%02d", m, sec)
        }
    }

    private fun updateChapterMetadataAudioQuiet(chapterTitle: String) {
        try {
            val mc = mediaController ?: return
            val curItem = mc.currentMediaItem ?: return
            val curUrl = curItem.localConfiguration?.uri ?: return
            val curId = curItem.mediaId
            isShowingChapterTitle = true
            chapterTitleToShow = chapterTitle
            lastShownChapterTitle = chapterTitle
            runOnUiThread {
                tvTitle.text = chapterTitle
                tvChannel.text = "🎵 ${currentChannel}"
            }
            val newMeta = androidx.media3.common.MediaMetadata.Builder()
                .setTitle(chapterTitle).setArtist(currentChannel)
                .setArtworkUri(android.net.Uri.parse(currentThumb)).build()
            val newItem = androidx.media3.common.MediaItem.Builder()
                .setUri(curUrl).setMediaId(curId).setMediaMetadata(newMeta).build()
            val idx = mc.currentMediaItemIndex
            if (idx >= 0 && idx < mc.mediaItemCount) mc.replaceMediaItem(idx, newItem)
        } catch (_: Exception) {}
    }

    private fun updateChapterMetadataAudio(chapterTitle: String) {
        try {
            val mc = mediaController ?: return
            val curItem = mc.currentMediaItem ?: return
            val curUrl = curItem.localConfiguration?.uri ?: return
            val curId = curItem.mediaId

            isShowingChapterTitle = true
            chapterTitleToShow = chapterTitle
            runOnUiThread {
                tvTitle.text = chapterTitle
                tvChannel.text = "🎵 챕터 이동"
                android.widget.Toast.makeText(this, chapterTitle, android.widget.Toast.LENGTH_SHORT).show()
            }

            val newMeta = androidx.media3.common.MediaMetadata.Builder()
                .setTitle(chapterTitle).setArtist(currentChannel)
                .setArtworkUri(android.net.Uri.parse(currentThumb)).build()
            val newItem = androidx.media3.common.MediaItem.Builder()
                .setUri(curUrl).setMediaId(curId).setMediaMetadata(newMeta).build()
            val idx = mc.currentMediaItemIndex
            if (idx >= 0 && idx < mc.mediaItemCount) mc.replaceMediaItem(idx, newItem)

            // ★ 다음 곡/영상 전환 시까지 제목 유지 (복구 로직 제거)
            // postDelayed 원복 로직을 삭제하여 챕터 제목이 계속 유지되도록 합니다.
        } catch (e: Exception) {}
    }

    private fun warmUpAudio(videoId: String) {
    if (videoId.isBlank() || videoId.startsWith("local:")) return
    PlaybackWarmup.cancelAndWarmNow(videoId)
}

private fun loadAudio(videoId: String, isInitial: Boolean = false) {
        // ★ 재생 시작 전 기존 프리페치 중단 (자원 경쟁 방지)
        try {
            prefetchJob?.cancel()
            diag("loadAudio: 기존 프리페치 작업 취소, 캐시 유지")
        } catch (_: Exception) {}

        // ★★★ [최종 수정] 3곳 동시 동기화 (변수, QueueManager, prefs) ★★★
        try {
            // 1. 내부 변수 업데이트
            currentVideoId = videoId
            
            // 2. QueueManager 업데이트 (한 번에 처리)
            QueueManager.setCurrent(this, videoId)
            
            // 3. 큐에 없으면 맨 뒤에 추가
            val queue = QueueManager.get(this)
            if (queue.none { it.videoId == videoId } && !videoId.startsWith("local:")) {
                val title = currentTitle.ifBlank { videoId }
                val channel = currentChannel.ifBlank { "YouTube" }
                QueueManager.add(this, HomeVideo(videoId, title, channel, currentThumb))
                diag("loadAudio: 큐 맨 뒤에 곡 추가 ($videoId)")
            }
            
            // 4. prefs 업데이트 (transition 시 꼬임 방지)
            pref?.edit()?.putString("current_video_id", videoId)?.apply()
            
            // ★★★ [수정] 내부 변수 currentVideoId도 강제 업데이트 (스레드 동기화) ★★★
            currentVideoId = videoId
            
            diag("loadAudio 동기화 완료: $videoId")

        // ★★★ 챕터 로드 ★★★
        // ★★★ 새 영상 로드 시 챕터 제목 해제 및 원래 제목 복구 ★★★
        isShowingChapterTitle = false
        runOnUiThread {
            tvTitle.text = currentTitle
            tvChannel.text = currentChannel
        }

        if (isInitial) {
            // ★ 첫 재생은 오디오 시작 우선: 챕터 로딩은 READY 후 지연
            bgScope.launch {
                var attempts = 0
                while (attempts < 5) {
                    kotlinx.coroutines.delay(2000)
                    attempts++
                    val mc = mediaController
                    if (mc != null && mc.playbackState == Player.STATE_READY) {
                        runOnUiThread { loadChapters(videoId) }
                        break
                    }
                    if (attempts == 5) {
                        diag("첫 재생 챕터 로딩 skip: player not READY after 5 attempts")
                    }
                }
            }
        } else {
            loadChapters(videoId)
        }
        } catch (e: Exception) {
            diag("loadAudio 동기화 에러: ${e.message}")
        }

        // ★★★ prefetch 캐시 히트 시 즉시 재생 (extract 스킵) ★★★
        val cached = takePrefetch(videoId)
        diag("loadAudio 캐시 확인: videoId=$videoId, cached=${cached != null}, cacheSize=${prefetchedStreams.size + (if (cached != null) 1 else 0)}")
        if (cached != null) {
            diag("  cached.hasAny=${cached.hasAny}, muxed=${cached.muxedUrl?.take(50)}")
        }
        if (cached != null && cached.hasAny) {
            val cachedUrl = cached.audioUrlBest ?: cached.audioUrl
                ?: cached.muxedUrl ?: cached.videoUrl
            if (!cachedUrl.isNullOrBlank()) {
                diag("loadAudio: ⚡ prefetch 캐시 히트! 즉시 재생")
                val artist = currentArtist.ifBlank { currentChannel }
                val metadata = MediaMetadata.Builder()
                    .setTitle(currentTitle)
                    .setArtist(artist)
                    .setAlbumTitle(currentChannel)
                    .setArtworkUri(android.net.Uri.parse(currentThumb))
                    .build()
                val mediaItem = MediaItem.Builder()
                    .setUri(cachedUrl)
                    .setMediaId(videoId)
                    .setMediaMetadata(metadata)
                    .build()
                runOnUiThread {
                    mediaController?.setMediaItem(mediaItem)
                    mediaController?.seekTo(0)   // ★ 새 곡은 처음부터
                    mediaController?.prepare()
                    mediaController?.playWhenReady = true
                    try {
                        val mc = mediaController
                        if (mc != null) {
                            mc.trackSelectionParameters = mc.trackSelectionParameters
                                .buildUpon()
                                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                                .build()
                        }
                    } catch (_: Exception) {}
                }
                pref?.edit()
                    ?.putString("current_stream_url", cachedUrl)
                    ?.putString("current_video_id", videoId)
                    ?.apply()
                addToHistory(videoId, currentTitle, currentChannel, currentThumb)
                failedIds.remove(videoId)
                // ★ 즉시 다음 prefetch 재개
                prefetchJob = bgScope.launch {
            delay(4000) // 첫 재생 경쟁 방지
            try { prefetchNext() } catch (_: Exception) {}
        }
                return
            }
        }

        // ★ YouTube 라이브/뉴스 필터 (로컬 제외)
        if (!videoId.startsWith("local:")) {
            val lower = currentTitle.lowercase()
            // ★ 필터 최소화 (오탐 방지)
            val badTitle = listOf("뉴스", "속보", "개표", "선거").any { lower.contains(it) }
                || lower.startsWith("라이브")     // 제목이 "라이브"로 시작
                || lower.startsWith("생방송")
                || Regex("\\btv\\b").containsMatchIn(lower)   // TV 방송만
            if (badTitle) {
                diag("loadAudio skip (라이브/뉴스): ${currentTitle.take(40)}")
                runOnUiThread {
                    Toast.makeText(this@AudioPlayerActivity,
                        "라이브/뉴스 제외 → 다음 곡", Toast.LENGTH_SHORT).show()
                }
                loadingNext = false
                bgScope.launch { delay(300); trySkipToNextInQueue(videoId) }
                return
            }
        }

        if (videoId.startsWith("local:download:")) {
            // ★★★ PLAY_DOWNLOAD_QUEUE: 모든 다운로드를 ExoPlayer 큐에 한 번에 setMediaItems
            val playDownloadQueue = intent.getBooleanExtra("PLAY_DOWNLOAD_QUEUE", false)
            if (playDownloadQueue) {
                diag("loadAudio: PLAY_DOWNLOAD_QUEUE → 다운로드 전체를 ExoPlayer 큐로")
                bgScope.launch {
                    try {
                        val dao = HistoryDatabase.get(applicationContext).downloadDao()
                        val allDownloads = withContext(Dispatchers.IO) {
                            dao.getAllOnce().filter { d ->
                                d.isAudioOnly && java.io.File(d.filePath).exists()
                            }
                        }
                        if (allDownloads.isEmpty()) {
                            diag("loadAudio: 다운로드 없음")
                            return@launch
                        }

                        val items = mutableListOf<MediaItem>()
                        var startIdx = 0
                        for ((idx, d) in allDownloads.withIndex()) {
                            val file = java.io.File(d.filePath)
                            val fileUri = android.net.Uri.fromFile(file).toString()
                            val mediaId = "local:download:${d.videoId}"
                            val metadata = androidx.media3.common.MediaMetadata.Builder()
                                .setTitle(d.title)
                                .setArtist(d.channel)
                                .setArtworkUri(
                                    if (d.thumbnail.isNotBlank()) android.net.Uri.parse(d.thumbnail)
                                    else null
                                )
                                .build()
                            items.add(
                                MediaItem.Builder()
                                    .setUri(fileUri)
                                    .setMediaId(mediaId)
                                    .setMediaMetadata(metadata)
                                    .build()
                            )
                            if (d.videoId == videoId.removePrefix("local:download:")) {
                                startIdx = idx
                            }
                        }
                        diag("loadAudio: 다운로드 큐 items=${items.size} start=$startIdx")

                        runOnUiThread {
                            try {
                                mediaController?.setMediaItems(items, startIdx, 0L)
                                mediaController?.prepare()
                                mediaController?.playWhenReady = true
                            } catch (e: Exception) {
                                diag("loadAudio 다운로드 큐 err: ${e.message}")
                            }
                        }

                        // ★ prefs 업데이트
                        pref?.edit()
                            ?.putString("current_video_id", videoId)
                            ?.putString("current_title", currentTitle)
                            ?.putString("current_channel", currentChannel)
                            ?.putString("current_thumbnail", currentThumb)
                            ?.apply()
                    } catch (e: Exception) {
                        diag("loadAudio PLAY_DOWNLOAD_QUEUE err: ${e.message}")
                    }
                }
                return
            }

            val ytId = videoId.removePrefix("local:download:")
            var fileUri = intent.getStringExtra("FILE_URI")
            if (fileUri.isNullOrBlank()) {
                fileUri = pref?.getString("local_uri_$videoId", null)
                diag("local:download: prefs 복원 uri=$fileUri")
            }
            if (!fileUri.isNullOrBlank()) {
                pref?.edit()?.putString("local_uri_$videoId", fileUri)?.apply()
                diag("local:download 재생 시작 (mediaId=$videoId)")
                try {
                    val mi = MediaItem.Builder()
                        .setUri(fileUri)
                        .setMediaId(videoId)
                        .build()
                    mediaController?.setMediaItem(mi)
                    mediaController?.prepare()
                    mediaController?.playWhenReady = true
                } catch (e: Exception) {
                    diag("local:download err: ${e.message}")
                }
                return
            }

            diag("local:download: URI 없음 → DB 조회 ($ytId)")
            bgScope.launch {
                val download = withContext(Dispatchers.IO) {
                    try {
                        HistoryDatabase.get(applicationContext).downloadDao().getById(ytId)
                    } catch (e: Exception) { null }
                }
                if (download != null) {
                    val file = java.io.File(download.filePath)
                    if (file.exists()) {
                        val uri = android.net.Uri.fromFile(file).toString()
                        pref?.edit()?.putString("local_uri_$videoId", uri)?.apply()
                        diag("local:download: DB 복원 성공 → $uri")
                        runOnUiThread {
                            try {
                                val mi = MediaItem.Builder()
                                    .setUri(uri)
                                    .setMediaId(videoId)
                                    .build()
                                mediaController?.setMediaItem(mi)
                                mediaController?.prepare()
                                mediaController?.playWhenReady = true
                            } catch (e: Exception) {
                                diag("local:download err: ${e.message}")
                            }
                        }
                        return@launch
                    }
                }
                diag("local:download: 파일 없음 → playNextLocal")
                playNextLocal()
            }
            return
        }
        if (videoId.startsWith("local:")) {
            bgScope.launch {
                try {
                    val queue = QueueManager.get(this@AudioPlayerActivity)
                    val localQueue = queue.filter { it.videoId.startsWith("local:") }
                    diag("loadAudio($videoId): queue=${queue.size} localQueue=${localQueue.size}")
                    if (localQueue.size >= 1) {
                        val scan = LocalMediaScanner.scan(this@AudioPlayerActivity, forceRefresh = false)
                        val items = mutableListOf<MediaItem>()
                        var startIdx = 0
                        localQueue.forEachIndexed { idx, item ->
                            val localId = item.videoId.removePrefix("local:").toLongOrNull()
                            val found = scan.firstOrNull { it.id == localId }
                            if (found != null) {
                                val playbackUri = if (found.filePath.isNotBlank() &&
                                    java.io.File(found.filePath).exists()) {
                                    android.net.Uri.fromFile(java.io.File(found.filePath))
                                } else {
                                    found.uri
                                }
                                val meta = androidx.media3.common.MediaMetadata.Builder()
                                    .setTitle(item.title)
                                    .setArtist(item.channel)
                                    .build()
                                val mi = MediaItem.Builder()
                                    .setUri(playbackUri.toString())
                                    .setMediaId(item.videoId)
                                    .setMediaMetadata(meta)
                                    .build()
                                items.add(mi)
                                if (item.videoId == videoId) startIdx = items.size - 1
                            }
                        }
                        diag("loadAudio: items=${items.size} startIdx=$startIdx")
                        if (items.isNotEmpty()) {
                            runOnUiThread {
                                mediaController?.setMediaItems(items, startIdx, 0L)
                                mediaController?.prepare()
                                mediaController?.playWhenReady = true
                                diag("setMediaItems 호출: ${items.size}개, start=$startIdx")
                            }
                            return@launch
                        }
                    }
                    val uri = intent.getStringExtra("LOCAL_URI")
                    if (uri != null) {
                        // ★ mediaId 설정
                        val mi = MediaItem.Builder()
                            .setUri(uri)
                            .setMediaId(videoId)
                            .build()
                        runOnUiThread {
                            mediaController?.setMediaItem(mi)
                            mediaController?.prepare()
                            mediaController?.playWhenReady = true
                        }
                    }
                } catch (e: Exception) { }
            }
            return
        }
        // ★★★ local 모드인데 YouTube ID → 재생 X
        if (isLocalMode) {
            diag("loadAudio: local 모드인데 YouTube ID ($videoId) → playNextLocal")
            bgScope.launch { delay(300); playNextLocal() }
            return
        }

        bgScope.launch {
            diag("loadAudio($videoId) 시작")
                        warmUpAudio(videoId)
            if (isInitial && reuseStreamUrl.isNotBlank() && videoId == currentVideoId) {
                currentSubtitleUrl = reuseSubtitleUrl
                val artist = currentArtist.ifBlank { currentChannel }
                val metadata = MediaMetadata.Builder()
                    .setTitle(currentTitle)
                    .setArtist(artist)
                    .setAlbumTitle(currentChannel)
                    .setArtworkUri(android.net.Uri.parse(currentThumb))
                    .build()
                val startPos = intent.getLongExtra("START_POS_MS", 0L)

                val mediaItem = MediaItem.Builder()
                    .setUri(reuseStreamUrl)
                    .setMediaId(videoId)
                    .setMediaMetadata(metadata)
                    .build()
                runOnUiThread {
                    mediaController?.setMediaItem(mediaItem, startPos)  // ★ 위치 지정
                    mediaController?.prepare()
                    mediaController?.playWhenReady = true
                    // ★★★ 즉시 재생 강제
                    mediaController?.play()
                    try {
                        val mc = mediaController
                        if (mc != null) {
                            mc.trackSelectionParameters = mc.trackSelectionParameters
                                .buildUpon()
                                .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                                .build()
                            diag("video 트랙 비활성화 완료 (reuse)")
                        }
                    } catch (e: Exception) {
                        diag("track disable reuse err: ${e.message}")
                    }
                }
                addToHistory(videoId, currentTitle, currentChannel, currentThumb)
                reuseStreamUrl = ""
                reuseSubtitleUrl = ""

                // ★ prepare 완료를 기다린 후 play 재확인 (안정성)
                delay(300)
                try {
                    val mc = mediaController
                    if (mc != null && !mc.isPlaying) {
                        mc.play()
                        diag("reuse: play() 재호출 (자동 재생 보장)")
                    }
                } catch (_: Exception) {}

                delay(200)
                attachEqualizer()
                prefetchNext()
                loadingNext = false
                return@launch
            }

            if (isInitial) {
                runOnUiThread {
                    Toast.makeText(this@AudioPlayerActivity, "오디오 추출 중...", Toast.LENGTH_SHORT).show()
                }
            }

            // ★ extract 전 stop (clearMediaItems 제거 — 16초 지연 원인)
            runOnUiThread {
                try {
                    val mc = mediaController
                    mc?.playWhenReady = false
                    diag("extract 전 ExoPlayer playWhenReady=false")
                } catch (_: Exception) {}
            }

            diag("⏩ extractAudioOnly 진입: $videoId (cacheSize=${prefetchedStreams.size})")
            extractInProgress = true
            val prefetched = takePrefetch(videoId)
            val result = if (prefetched != null) {
                diag("prefetch hit: $videoId")
                prefetched
            } else {
                try {
                    val r = kotlinx.coroutines.withTimeoutOrNull(90_000) {
                        YouTubeStream.extractAudioOnly(videoId, skipHead = true)
                    }
                    if (r == null) {
                        diag("❌ extract 90초 타임아웃: $videoId")
                        runOnUiThread {
                            Toast.makeText(this@AudioPlayerActivity,
                                "스트림 추출 타임아웃 → 다음 곡", Toast.LENGTH_SHORT).show()
                        }
                        loadingNext = false
                        bgScope.launch { delay(300); trySkipToNextInQueue(videoId) }
                        return@launch
                    }
                    diag("⏪ extractAudioOnly 종료: $videoId")
                    r
                } finally {
                    extractInProgress = false
                }
            }
            extractInProgress = false
            diag("extractAudioOnly($videoId)")
            diag("  debug=${result.debug.take(800)}")
            diag("  audioUrl=${result.audioUrl?.take(80)}")
            diag("  muxedUrl=${result.muxedUrl?.take(80)}")

            if (result.isLive) {
                android.util.Log.d("AudioPlayer", "skip LIVE: $videoId")
                runOnUiThread {
                    Toast.makeText(this@AudioPlayerActivity, "라이브는 오디오 모드 제외", Toast.LENGTH_SHORT).show()
                }
                loadingNext = false
                bgScope.launch { delay(500); playNextRelatedBg() }
                return@launch
            }

            val url = result.audioUrlBest
                ?: result.audioUrl
                ?: result.muxedUrl
                ?: result.videoUrl

            val fallbackUrl = result.muxedUrl ?: result.videoUrl ?: result.audioUrlBest

            if (url.isNullOrBlank() && fallbackUrl.isNullOrBlank()) {
                runOnUiThread {
                    Toast.makeText(this@AudioPlayerActivity,
                        "이 곡 실패 → 다음 곡", Toast.LENGTH_SHORT).show()
                }
                loadingNext = false
                trySkipToNextInQueue(videoId)
                return@launch
            }

            val useUrl = url ?: fallbackUrl ?: run {
                diag("❌ useUrl 없음 - url=$url fallbackUrl=$fallbackUrl")
                runOnUiThread {
                    Toast.makeText(this@AudioPlayerActivity, "스트림 URL 없음", Toast.LENGTH_SHORT).show()
                }
                loadingNext = false
                trySkipToNextInQueue(videoId)
                return@launch
            }

            currentSubtitleUrl = result.subtitles
                .firstOrNull { it.languageCode.startsWith("ko") }?.url
                ?: result.subtitles.firstOrNull { it.languageCode.startsWith("en") }?.url
                ?: result.subtitles.firstOrNull()?.url
                ?: ""

            val artist = currentArtist.ifBlank { currentChannel }
            val metadata = MediaMetadata.Builder()
                .setTitle(currentTitle)
                .setArtist(artist)
                .setAlbumTitle(currentChannel)
                .setArtworkUri(android.net.Uri.parse(currentThumb))
                .build()

            val mediaItem = MediaItem.Builder()
                .setUri(useUrl)
                .setMediaId(videoId)
                .setMediaMetadata(metadata)
                .build()

            pref?.edit()
                ?.putString("current_video_id", videoId)
                ?.putString("current_title", currentTitle)
                ?.putString("current_channel", currentChannel)
                ?.putString("current_thumbnail", currentThumb)
                ?.putString("current_artist", currentArtist)
                ?.putString("current_subtitle_url", currentSubtitleUrl)
                ?.putString("current_stream_url", useUrl)   // ★ 재사용용
                ?.apply()

            lastMediaSetMs = System.currentTimeMillis()
            runOnUiThread {
                // ★ ExoPlayer 큐 완전히 비우기 (transition 잔재 방지)
                try {
                    val mc = mediaController
                    if (mc != null) {
                        // ★ clear/stop 제거 (setMediaItems가 자동 교체, 16초 지연 원인)
                        diag("ExoPlayer 상태: itemCount=${mc.mediaItemCount}")
                    }
                } catch (e: Exception) {
                    diag("clear skip err: ${e.message}")
                }
                // ★ setMediaItems(단일)로 큐 확실히 리셋
                // ★ 이어듣기 시작 위치 (클래스 필드)
                val startPos = if (pendingStartPos > 0) pendingStartPos else 0L
                try {
                    val mc2 = mediaController
                    if (mc2 == null) {
                        diag("loadAudio: mediaController null → skip")
                        return@runOnUiThread
                    }
                    // ★ STATE_ENDED 방어: 끝난 상태에서 setMediaItems 전에 stop/seek
                    if (mc2.playbackState == Player.STATE_ENDED) {
                        diag("loadAudio: STATE_ENDED → stop() 선행")
                        mc2.stop()
                        mc2.seekTo(0)
                    }
                    // ★ startPos가 음수거나 duration 밖이면 0으로 강제
                    val safeStart = if (startPos < 0) 0L else startPos
                    // ★★★ 스트림 로딩 속도 개선: setMediaItems 직후 즉시 prepare 및 play ★★★
                    mc2.setMediaItems(listOf(mediaItem), 0, safeStart)
                    mc2.prepare()
                    mc2.playWhenReady = true
                    mc2.play() // prepare와 동시에 재생 명령
                    if (safeStart > 0) {
                        diag("loadAudio: 시작 위치 ${safeStart / 1000}초")
                        pendingStartPos = 0L
                    }
                } catch (e: Exception) {
                    diag("loadAudio setMediaItems err: ${e.message}")
                }
                try {
                    val mc = mediaController
                    if (mc != null) {
                        mc.trackSelectionParameters = mc.trackSelectionParameters
                            .buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, true)
                            .build()
                        diag("video 트랙 비활성화 완료 (itemCount=${mc.mediaItemCount})")
                    }
                } catch (e: Exception) {
                    diag("track disable err: ${e.message}")
                }
                mediaController?.playWhenReady = true
                updateUI()
            }

            addToHistory(videoId, currentTitle, currentChannel, currentThumb)
            failedIds.remove(videoId)

            // ★★★ extract 완료 직후 prefetch (prefetchNext 하나로 통합)
            attachEqualizer()
            loadingNext = false
            // prefetchNext는 Player.STATE_READY에서 즉시 실행
        }
    }

    private fun showSubscribeDialog() {
        if (currentChannel.isBlank()) return
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(currentChannel)
            .setMessage("이 채널을 구독할까요?")
            .setPositiveButton("구독") { _, _ ->
                lifecycleScope.launch {
                    try {
                        val dao = HistoryDatabase.get(applicationContext).subscriptionDao()
                        val exists = dao.isSubscribed(currentChannel)
                        if (exists) {
                            Toast.makeText(this@AudioPlayerActivity, "이미 구독 중", Toast.LENGTH_SHORT).show()
                        } else {
                            dao.insert(
                                SubscriptionEntity(
                                    channelId = currentChannel,
                                    name = currentChannel,
                                    avatar = "",
                                    subscribers = "",
                                    subscribedAt = System.currentTimeMillis()
                                )
                            )
                            Toast.makeText(this@AudioPlayerActivity, "구독됨: $currentChannel", Toast.LENGTH_SHORT).show()
                        }
                    } catch (e: Exception) {
                        Toast.makeText(this@AudioPlayerActivity, "실패: ${e.message}", Toast.LENGTH_SHORT).show()
                    }
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    private fun attachPlayerListener() {
        mediaController?.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying) startAnimation() else stopAnimation()
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                val stateName = when (playbackState) {
                    Player.STATE_IDLE -> "IDLE"
                    Player.STATE_BUFFERING -> "BUFFERING"
                    Player.STATE_READY -> "READY"
                    Player.STATE_ENDED -> "ENDED"
                    else -> "?"
                }
                diag("state=$stateName (title prefix 제거)")
                val mc = mediaController
                diag("state=$stateName idx=${mc?.currentMediaItemIndex}/${mc?.mediaItemCount} " +
                     "next=${mc?.hasNextMediaItem()} cur=$currentVideoId")

                when (playbackState) {
                    Player.STATE_BUFFERING -> {
                        bufferingStartMs = System.currentTimeMillis()
            startBufferingWatch()
                    }
                    Player.STATE_READY -> {
                        bufferingStartMs = 0L
                        bufferingWatchJob?.cancel()
                        bufferingWatchJob = null
                        idleRepeatCount = 0
                        try { prefetchNext() } catch (_: Exception) {}

                        // ★ pending resume 처리 (duration=0 회피)
                        if (pendingResumeVideoId == currentVideoId && pendingResumePos > 3000L) {
                            try {
                                val mc2 = mediaController
                                val realDur = mc2?.duration ?: 0L
                                val canResume = realDur > 0 && pendingResumePos < realDur - 5000L
                                diag("STATE_READY pendingResume: pos=${pendingResumePos/1000}초 realDur=${realDur/1000}초 canResume=$canResume")
                                if (canResume && !isFinishing && !isDestroyed) {
                                    runOnUiThread {
                                        try {
                                            androidx.appcompat.app.AlertDialog.Builder(this@AudioPlayerActivity)
                                                .setTitle("🎵 이어 듣기")
                                                .setMessage("${formatTime(pendingResumePos)}부터 이어 들을까요?")
                                                .setPositiveButton("이어 듣기") { _, _ ->
                                                    try {
                                                        val mc3 = mediaController ?: return@setPositiveButton
                                                        if (pendingResumePos > 0 && (mc3.duration <= 0 || pendingResumePos < mc3.duration)) {
                                                            mc3.seekTo(pendingResumePos)
                                                            mc3.play()
                                                        }
                                                    } catch (e: Exception) {
                                                        diag("이어듣기2 play err: ${e.message}")
                                                    }
                                                }
                                                .setNegativeButton("처음부터") { _, _ ->
                                                    try { mediaController?.seekTo(0) } catch (e: Exception) {
                                                        diag("처음부터2 err: ${e.message}")
                                                    }
                                                }
                                                .setCancelable(false)
                                                .show()
                                        } catch (e: Exception) {
                                            diag("이어듣기2 dialog err: ${e.message}")
                                        }
                                    }
                                }
                            } catch (e: Exception) {
                                diag("pendingResume err: ${e.message}")
                            } finally {
                                pendingResumePos = 0L
                                pendingResumeVideoId = ""
                            }
                        }
                    }
                    Player.STATE_IDLE -> {
                        if (extractInProgress) {
                            diag("IDLE (extract 진행 중, 무시)")
                            return
                        }
                        val sinceSet = System.currentTimeMillis() - lastMediaSetMs
                        if (lastMediaSetMs > 0 && sinceSet < 3000) {
                            diag("IDLE (settle ${sinceSet}ms, 무시)")
                            return
                        }
                        val now = System.currentTimeMillis()
                        val gap = if (lastIdleMs > 0) now - lastIdleMs else Long.MAX_VALUE
                        val isPlayingNow = try { mediaController?.isPlaying == true } catch (_: Exception) { false }
                        if (isPlayingNow) {
                            diag("IDLE (playing=true, ignore)")
                            lastIdleMs = now
                            idleRepeatCount = 0
                        } else {
                            if (gap < 3000) idleRepeatCount++ else idleRepeatCount = 1
                            lastIdleMs = now
                            diag("IDLE count=$idleRepeatCount (gap=${gap}ms)")
                            try {
                                mediaController?.prepare()
                                mediaController?.play()
                            } catch (_: Exception) {}
                            if (idleRepeatCount >= 3) {
                                idleRepeatCount = 0
                                if (now - lastSkipMs < 5000) {
                                    diag("skip cooldown (${now - lastSkipMs}ms)")
                                } else {
                                    lastSkipMs = now
                                    diag("IDLE 3x -> next")
                                    trySkipToNextInQueue(currentVideoId)
                                }
                            }
                        }
                    }
                }

                // ★★★ STATE_ENDED: Activity가 직접 다음 곡 재생 (prefetch 캐시 활용)
                if (playbackState == Player.STATE_ENDED) {
                    diag("STATE_ENDED: Activity가 다음 곡 처리")
                    bgScope.launch {
                        delay(300)

                        // STATE_ENDED 중복 처리 방지:
                        // ExoPlayer 자동 전환으로 이미 다음 곡이 됐다면 추가 로드 금지
                        val endedNowId = mediaController?.currentMediaItem?.mediaId
                        if (endedNowId != null && endedNowId != currentVideoId) {
                            diag("STATE_ENDED already handled by transition - skip")
                            return@launch
                        }

                        // prefetch 캐시에 있으면 즉시 재생, 없으면 playNextLocal/playNextRelated
                        try {
                            val queue = QueueManager.get(this@AudioPlayerActivity)
                            val curIdx = queue.indexOfFirst { it.videoId == currentVideoId }
                            if (curIdx >= 0 && curIdx < queue.size - 1) {
                                // 큐에 다음 곡이 있음
                                val next = queue[curIdx + 1]
                                diag("ENDED → 큐 다음 곡: ${next.videoId}")
                                currentVideoId = next.videoId
                                currentTitle = next.title
                                currentChannel = next.channel
                                currentThumb = next.thumbnail
                                QueueManager.setCurrent(this@AudioPlayerActivity, next.videoId)
                                runOnUiThread { updateUI() }
                                loadAudio(next.videoId, isInitial = false)
                            } else {
                                // 큐에 없으면 라디오/로컬
                                if (currentVideoId.startsWith("local:")) {
                                    playNextLocal()
                                } else {
                                    playNextRelatedBg()
                                }
                            }
                        } catch (e: Exception) {
                            diag("ENDED 처리 err: ${e.message}")
                        }
                    }
                }
            }

            private fun startBufferingWatch() {
                bufferingWatchJob?.cancel()
                bufferingWatchJob = bgScope.launch {
                    try {
                        while (isActive && !isDestroyed && !isFinishing) {
                            delay(10_000)
                            if (bufferingStartMs > 0 &&
                                System.currentTimeMillis() - bufferingStartMs >= 30_000) {
                                diag("BUFFERING 30초 초과 → 다음 곡")
                                trySkipToNextInQueue(currentVideoId)
                                break
                            }
                        }
                    } catch (_: Exception) {}
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                diag("❌ onPlayerError: ${error.errorCodeName} - ${error.message?.take(100)}")
                val curUrl = try {
                    mediaController?.currentMediaItem?.localConfiguration?.uri?.toString() ?: ""
                } catch (_: Exception) { "" }
                diag("   url=${curUrl.take(90)}")

                // ★★ 폰 IP 직접 URL이 재생 중 막힐 때(예: 1MB 지점 403) → 서버 IP 폴백으로 이어 재생
                if (curUrl.contains("googlevideo.com") && isStreamIoError(error)) {
                    val vid = currentVideoId
                    if (vid.isNotBlank() && serverFallbackVideo != vid) {
                        serverFallbackVideo = vid
                        val pos = try { mediaController?.currentPosition ?: 0L } catch (_: Exception) { 0L }
                        diag("⚠️ 폰 직접 URL 실패(${error.errorCodeName}) → 서버 폴백 (pos=${pos}ms)")
                        bgScope.launch { switchToServerStream(vid, pos) }
                        return
                    }
                    diag("⚠️ 서버 폴백도 실패 → 다음 곡")
                }

                val mc = mediaController
                if (mc != null && mc.hasNextMediaItem()) {
                    mc.seekToNextMediaItem()
                } else {
                    val vid = currentVideoId
                    bgScope.launch {
                        delay(300)
                        trySkipToNextInQueue(vid)
                    }
                }
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                val newId = mediaItem?.mediaId
                if (newId.isNullOrBlank()) {
                    diag("transition 무시 (빈 mediaId)")
                    return
                }
                if (newId == currentVideoId) return
                diag("transition to $newId reason=$reason")

                lastMediaSetMs = System.currentTimeMillis()
                loadingNext = false

                // ★★★ 메타데이터 즉시 추출 (UI 지연 방지)
                val newTitle = mediaItem.mediaMetadata.title?.toString() ?: currentTitle
                val newChannel = mediaItem.mediaMetadata.artist?.toString() ?: currentChannel
                val newThumb = mediaItem.mediaMetadata.artworkUri?.toString() ?: currentThumb

                currentVideoId = newId
                currentTitle = newTitle
                currentChannel = newChannel
                currentThumb = newThumb
                currentArtist = ""
                serverFallbackVideo = null
                isShowingChapterTitle = false
                currentSubtitleUrl = pref?.getString("current_subtitle_url", "") ?: ""

                QueueManager.setCurrent(this@AudioPlayerActivity, newId)

                // ★★★ prefs 즉시 저장 (모든 곡 — 로컬/YouTube)
                pref?.edit()
                    ?.putString("current_video_id", newId)
                    ?.putString("current_title", newTitle)
                    ?.putString("current_channel", newChannel)
                    ?.putString("current_thumbnail", newThumb)
                    ?.apply()

                // ★★★ UI 즉시 갱신 (runOnUiThread로 바로 반영)
                runOnUiThread {
                    try {
                        tvTitle.text = newTitle
                        tvChannel.text = newChannel
                        if (newThumb.isNotBlank()) {
                            com.bumptech.glide.Glide.with(this@AudioPlayerActivity)
                                .load(newThumb).into(ivArt)
                            com.bumptech.glide.Glide.with(this@AudioPlayerActivity)
                                .load(newThumb).into(ivBackground)
                        }
                        updateLyricsButtonLabel()
                        updateNextSongs()   // ★ 다음 곡 리스트도 즉시 갱신
                        diag("transition UI 즉시 갱신: $newTitle")
                    } catch (e: Exception) {
                        diag("transition UI err: ${e.message}")
                    }
                }

                // ★ 새 곡 artist 파싱 재시작
                extractArtistAsync()

                // ★ prefetch 재예약
                try { prefetchNext() } catch (_: Exception) {}
            }
        })
    }

    /** ★ 로컬 파일 다음 곡 (YouTube 검색 없이) */
    private fun playNextLocal() {
        bgScope.launch {
            try {
                loadingNext = true

                // 1. QueueManager에서 다음 local 항목
                val queue = QueueManager.get(this@AudioPlayerActivity)
                val curIdx = queue.indexOfFirst { it.videoId == currentVideoId }
                if (curIdx >= 0 && curIdx < queue.size - 1) {
                    for (i in (curIdx + 1) until queue.size) {
                        val item = queue[i]
                        if (item.videoId.startsWith("local:")) {
                            diag("playNextLocal: 큐 다음 → ${item.videoId}")
                            QueueManager.setCurrent(this@AudioPlayerActivity, item.videoId)
                            currentVideoId = item.videoId
                            currentTitle = item.title
                            currentChannel = item.channel
                            currentThumb = item.thumbnail
                            runOnUiThread { updateUI() }
                            loadAudio(item.videoId, isInitial = false)
                            return@launch
                        }
                    }
                }

                // 2. local:download → 다음 다운로드
                if (currentVideoId.startsWith("local:download:")) {
                    val curYtId = currentVideoId.removePrefix("local:download:")
                    val dao = HistoryDatabase.get(this@AudioPlayerActivity).downloadDao()
                    val downloads = withContext(Dispatchers.IO) { dao.getAllOnce() }
                    val dIdx = downloads.indexOfFirst { it.videoId == curYtId }
                    if (dIdx >= 0 && dIdx < downloads.size - 1) {
                        val next = downloads[dIdx + 1]
                        val nextId = "local:download:${next.videoId}"
                        val file = java.io.File(next.filePath)
                        if (file.exists()) {
                            diag("playNextLocal: 다음 다운로드 → $nextId")
                            currentVideoId = nextId
                            currentTitle = next.title
                            currentChannel = next.channel
                            currentThumb = next.thumbnail
                            // 새 Activity 인스턴스로 재시작 (FILE_URI 필요)
                            runOnUiThread {
                                startActivity(Intent(this@AudioPlayerActivity, AudioPlayerActivity::class.java).apply {
                                    putExtra("VIDEO_ID", nextId)
                                    putExtra("FILE_URI", android.net.Uri.fromFile(file).toString())
                                    putExtra("VIDEO_TITLE", next.title)
                                    putExtra("VIDEO_CHANNEL", next.channel)
                                    putExtra("VIDEO_THUMB", ThumbnailHelper.resolveForSave(next.thumbnail, next.videoId))
                                    putExtra("FROM_PLAYLIST", true)
                                    putExtra("LOCAL_MODE", true)
                                })
                                finish()
                            }
                            return@launch
                        }
                    }
                }

                // 3. MediaStore 다음 곡
                val localId = currentVideoId
                    .removePrefix("local:download:")
                    .removePrefix("local:")
                    .toLongOrNull()
                if (localId != null) {
                    val all = LocalMediaScanner.scan(this@AudioPlayerActivity)
                    val idx = all.indexOfFirst { it.id == localId }
                    if (idx >= 0 && idx < all.size - 1) {
                        val next = all[idx + 1]
                        val nextId = "local:${next.id}"
                        QueueManager.addLocal(this@AudioPlayerActivity, next)
                        diag("playNextLocal: 스캔 다음 → $nextId (${next.title})")
                        currentVideoId = nextId
                        currentTitle = next.title
                        currentChannel = next.artist
                        currentThumb = ""
                        runOnUiThread { updateUI() }
                        loadAudio(nextId, isInitial = false)
                        return@launch
                    }
                }

                diag("playNextLocal: 다음 로컬 곡 없음")
                loadingNext = false
            } catch (e: Exception) {
                diag("playNextLocal err: ${e.message}")
                loadingNext = false
            }
        }
    }

    private fun playNextRelatedBg() {
        // ★★★ local 모드 → playNextLocal only (YouTube 폴백 완전 차단)
        if (isLocalMode) {
            diag("playNext: local 모드 → playNextLocal (YouTube X)")
            playNextLocal()
            return
        }
        if (currentVideoId.startsWith("local:")) {
            diag("playNext: local 파일 → playNextLocal")
            playNextLocal()
            return
        }

        // ★ service_stopped면 다음곡 로딩 금지
        val serviceStopped = pref?.getBoolean("service_stopped", false) ?: false
        if (serviceStopped) {
            diag("playNext: service_stopped=true → skip")
            loadingNext = false
            return
        }

        // ★ pause 상태면 다음곡 로딩 금지
        val mcCheck0 = mediaController
        if (mcCheck0 != null &&
            !mcCheck0.isPlaying &&
            !mcCheck0.playWhenReady &&
            mcCheck0.mediaItemCount == 0) {
            diag("playNext: paused & no items → skip")
            loadingNext = false
            return
        }

        // ★★ ExoPlayer 큐에 다음 곡 있으면 skip (자동 진행)
        val mcCheck = mediaController
        if (mcCheck != null && mcCheck.hasNextMediaItem()) {
            diag("playNext: ExoPlayer 큐 있음 → skip (자동 진행)")
            loadingNext = false
            return
        }

        val now = System.currentTimeMillis()
        if (now - lastPlayNextFailMs > 60_000) {
            playNextFailCount = 0
        }
        if (playNextFailCount >= 3) {
            diag("playNext: 60초 내 3회 실패 → 완전 정지")
            runOnUiThread {
                try {
                    mediaController?.stop()
                    mediaController?.clearMediaItems()
                } catch (_: Exception) {}
            }
            return
        }

        val mc = mediaController
        
        // ★★★ 챕터가 있으면 다음 챕터로 이동 (다음 영상 X) ★★★
        if (currentChapters.size >= 2 && mc != null) {
            val currentPos = mc.currentPosition
            val nextChapter = currentChapters.firstOrNull { it.startMs > currentPos + 1000 }
            if (nextChapter != null) {
                mc.seekTo(nextChapter.startMs)
                updateChapterMetadataAudio(nextChapter.title)
                diag("playNextRelatedBg: 챕터 이동 → ${nextChapter.startMs/1000}초 (${nextChapter.title})")
                loadingNext = false
                return
            }
        }

        diag("playNextRelatedBg: mc=${mc != null} next=${mc?.hasNextMediaItem()} " +
             "idx=${mc?.currentMediaItemIndex}/${mc?.mediaItemCount}")
        if (mc != null && mc.hasNextMediaItem()) {
            loadingNext = false
            return
        }

        // ★ 최근 3초 내 이미 처리했으면 skip (transition 중복 방지)
        val sinceLast = System.currentTimeMillis() - lastMediaSetMs
        if (lastMediaSetMs > 0 && sinceLast < 3000) {
            diag("playNext skip: transition 직후 ($sinceLast ms)")
            loadingNext = false
            return
        }

        // ★★ 큐 우선 확인 (플레이리스트 순서 유지)
        val queue = QueueManager.get(this)
        val curIdx = queue.indexOfFirst { it.videoId == currentVideoId }
        if (curIdx >= 0 && curIdx < queue.size - 1) {
            // ★ 실패/재생중 곡 건너뛰기
            var nextIdx = curIdx + 1
            while (nextIdx < queue.size && queue[nextIdx].videoId in failedIds) {
                nextIdx++
            }
            if (nextIdx >= queue.size) {
                diag("playNext: 큐 다음 곡 없음 (모두 실패)")
                // 폴백으로 진행 (아래 코드)
            } else {
                // ★ 큐에서 제거하지 않음 (순서 유지)
                val nextFromQueue = queue[nextIdx]
                diag("playNext: 큐 다음 곡 → ${nextFromQueue.videoId} (${nextFromQueue.title.take(30)})")
                currentVideoId = nextFromQueue.videoId
                currentTitle = nextFromQueue.title
                currentChannel = nextFromQueue.channel
                currentThumb = nextFromQueue.thumbnail
                QueueManager.setCurrent(this, nextFromQueue.videoId)
                runOnUiThread { updateUI() }
                loadAudio(nextFromQueue.videoId, isInitial = false)
                return
            }
        }

        // ★★ 큐가 있으면 prefetch 캐시 사용 안 함 (순서 엄수)
        val queue2 = QueueManager.get(this)
        val curIdx2 = queue2.indexOfFirst { it.videoId == currentVideoId }
        val hasNextInQueue = curIdx2 >= 0 && curIdx2 < queue2.size - 1

        if (!hasNextInQueue) {
            // 큐 끝났을 때만 prefetch 캐시 사용
            val prefetchEntry = prefetchedStreams.entries.firstOrNull { it.key != currentVideoId }
            if (prefetchEntry != null) {
                val (prefetchId, _) = prefetchEntry
                diag("playNext: prefetch 캐시 히트 → $prefetchId (큐 끝)")
                prefetchedStreams.remove(prefetchId)
                bgScope.launch {
                    val related = try {
                        kotlinx.coroutines.withTimeoutOrNull(3_000) {
                            YouTubeSearch.search(prefetchId)
                        } ?: emptyList()
                    } catch (_: Exception) { emptyList() }
                    val meta = related.firstOrNull { it.videoId == prefetchId }
                    currentVideoId = prefetchId
                    currentTitle = meta?.title ?: "다음 곡"
                    currentChannel = meta?.channel ?: ""
                    currentThumb = meta?.thumbnail ?: ""
                    runOnUiThread { updateUI() }
                    loadAudio(prefetchId, isInitial = false)
                }
                return
            }
        }

        if (!isPlayingFromHistory && historyIndex >= 0 && historyIndex < audioHistory.size - 1) {
            historyIndex++
            val next = audioHistory[historyIndex]
            currentVideoId = next.videoId
            currentTitle = next.title
            currentChannel = next.channel
            currentThumb = next.thumbnail
            runOnUiThread { updateUI() }
            loadAudio(next.videoId, isInitial = false)
            return
        }
        isPlayingFromHistory = false

        if (localOnlyMode) {
            loadingNext = false
            runOnUiThread {
                Toast.makeText(this@AudioPlayerActivity, "로컬 큐 끝", Toast.LENGTH_SHORT).show()
            }
            return
        }

        bgScope.launch {
            val disliked = pref?.getStringSet("disliked_ids", emptySet()) ?: emptySet()

            var related = emptyList<VideoItem>()

            // ★ 3-소스 병렬 (radio / artist / search 동시 실행)
            val artistName = currentArtist.ifBlank { currentChannel }
            // ★ 검색 키워드: 아티스트 우선, 뉴스/야구 등 제외
            val badKw = listOf("뉴스", "야구", "경기", "역전", "쓰리런", "불펜",
                               "특집", "광고", "라이브", "생방송", "중국", "일본",
                               "예능", "드라마", "시사", "정치", "속보", "사건",
                               "사고", "화재", "날씨", "주가", "부동산")
            val keyword = if (artistName.isNotBlank() && artistName.length >= 2) {
                artistName
            } else {
                currentTitle.split(" ")
                    .filter { it.isNotBlank() && it.length >= 2 }
                    .filter { w -> badKw.none { w.contains(it, true) } }
                    .take(3).joinToString(" ")
            }

            val radioDeferred = bgScope.async(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    kotlinx.coroutines.withTimeoutOrNull(3_000) {
                        if (sameArtistMode) {
                            YouTubeArtist.fetchSongs(artistName, currentVideoId)
                        } else {
                            YouTubeRadio.fetchRelated(currentVideoId, currentTitle, currentChannel)
                        }.filter { it.videoId !in disliked }
                         .filter { it.videoId != currentVideoId }
                    } ?: emptyList()
                } catch (e: Exception) { emptyList() }
            }
            val artistDeferred = bgScope.async(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    kotlinx.coroutines.withTimeoutOrNull(5_000) {
                        if (artistName.isNotBlank())
                            YouTubeArtist.fetchSongs(artistName, currentVideoId)
                        else emptyList<VideoItem>()
                    } ?: emptyList()
                } catch (e: Exception) { emptyList() }
            }
            val searchDeferred = bgScope.async(kotlinx.coroutines.Dispatchers.IO) {
                try {
                    kotlinx.coroutines.withTimeoutOrNull(5_000) {
                        if (keyword.isNotBlank())
                            YouTubeSearch.search(keyword)
                        else emptyList<VideoItem>()
                    } ?: emptyList()
                } catch (e: Exception) { emptyList() }
            }

            // ★ 먼저 완료되는 것부터 채택 (순서: radio → artist → search)
            val radioResult = radioDeferred.await()
            diag("playNext radio: ${radioResult.size} 개")
            if (radioResult.isNotEmpty()) {
                related = radioResult.filter { it.videoId !in disliked }.filter { it.videoId != currentVideoId }
            } else {
                val artistResult = artistDeferred.await()
                diag("playNext artist: ${artistResult.size} 개")
                if (artistResult.isNotEmpty()) {
                    related = artistResult.filter { it.videoId !in disliked }.filter { it.videoId != currentVideoId }
                } else {
                    val searchResult = searchDeferred.await()
                    diag("playNext search: ${searchResult.size} 개")
                    related = searchResult.filter { it.videoId !in disliked }.filter { it.videoId != currentVideoId }
                }
            }
            // ★ 다음 곡 후보 캐시 (수동 seek 대비)
            if (related.isNotEmpty()) {
                lastRelatedCache = related
                lastRelatedCacheTime = System.currentTimeMillis()
            }

            if (related.isEmpty()) {
                diag("playNext: 유튜브 소스 실패 → 이력 폴백 시도")
                try {
                    val history = HistoryDatabase.get(applicationContext)
                        .historyDao().getAllOnce()
                    val baseFilter = history
                        .filter { it.videoId != currentVideoId }
                        .filter { it.videoId !in failedIds }
                        .filter { it.videoId !in disliked }

                    // ★ 1순위: 같은 아티스트/채널
                    val sameArtist = baseFilter.filter {
                        (currentArtist.isNotBlank() && it.channel.contains(currentArtist, true)) ||
                        (currentChannel.isNotBlank() && it.channel == currentChannel)
                    }.sortedByDescending { it.watchedAt }

                    // ★ 2순위: 한글 제목
                    val korean = baseFilter.filter { it.title.any { c -> c in '가'..'힣' } }
                        .sortedByDescending { it.watchedAt }

                    val pick = sameArtist.firstOrNull()
                        ?: korean.firstOrNull()
                        ?: baseFilter.sortedByDescending { it.watchedAt }.firstOrNull()

                    if (pick != null) {
                        diag("playNext: 이력 폴백 → ${pick.videoId} (${pick.title.take(30)})")
                        currentVideoId = pick.videoId
                        currentTitle = pick.title
                        currentChannel = pick.channel
                        currentThumb = pick.thumbnail
                        runOnUiThread { updateUI() }
                        loadAudio(pick.videoId, isInitial = false)
                        return@launch
                    }
                } catch (e: Exception) {
                    diag("playNext 이력 폴백 err: ${e.message}")
                }

                loadingNext = false
                playNextFailCount++
                lastPlayNextFailMs = System.currentTimeMillis()
                diag("playNext: 모든 방법 실패 (failCount=$playNextFailCount)")
                runOnUiThread {
                    try {
                        mediaController?.stop()
                        mediaController?.clearMediaItems()
                    } catch (_: Exception) {}
                }
                return@launch
            }

            val next = related.first()
            currentVideoId = next.videoId
            currentTitle = next.title
            currentChannel = next.channel
            currentThumb = next.thumbnail
            playNextFailCount = 0
            runOnUiThread { updateUI() }
            loadAudio(next.videoId, isInitial = false)
        }
    }

    private fun playNextManual() {
        val mc = mediaController ?: return
        val pos = mc.currentPosition
        if (currentChapters.size >= 2) {
            val next = currentChapters.firstOrNull { it.startMs > pos + 1000 }
            if (next != null) {
                mc.seekTo(next.startMs)
                updateChapterMetadataAudio(next.title)
                lastShownChapterTitle = next.title
                diag("playNextManual: 다음 챕터 → ${next.startMs/1000}초 (${next.title})")
                return
            }
        }
        if (mc.hasNextMediaItem()) {
            mc.seekToNextMediaItem()
            return
        }
        if (loadingNext) return
        loadingNext = true
        bgScope.launch { playNextRelatedBg() }
    }

    private fun addToHistory(videoId: String, title: String, channel: String, thumb: String) {
        audioHistory.removeAll { it.videoId == videoId }
        audioHistory.add(AudioHistoryItem(videoId, title, channel, thumb))
        while (audioHistory.size > 50) audioHistory.removeAt(0)
        historyIndex = audioHistory.size - 1
    }

    private fun playPrevious() {
        val mc = mediaController ?: return
        val pos = mc.currentPosition
        if (currentChapters.size >= 2) {
            val cur = currentChapters.lastOrNull { it.startMs <= pos }
            if (cur != null && pos - cur.startMs > 3000) {
                mc.seekTo(cur.startMs)
                updateChapterMetadataAudio(cur.title)
                lastShownChapterTitle = cur.title
                diag("playPrevious: 현재 챕터 처음 → ${cur.startMs/1000}초")
                return
            }
            val prev = currentChapters.lastOrNull { it.startMs < pos - 500 }
            if (prev != null && prev.startMs > 0) {
                mc.seekTo(prev.startMs)
                updateChapterMetadataAudio(prev.title)
                lastShownChapterTitle = prev.title
                diag("playPrevious: 이전 챕터 → ${prev.startMs/1000}초 (${prev.title})")
                return
            }
            mc.seekTo(0)
            return
        }
        if (mc.hasPreviousMediaItem()) { mc.seekToPreviousMediaItem(); return }
        if (historyIndex > 0) {
            historyIndex--
            val prev = audioHistory[historyIndex]
            isPlayingFromHistory = true
            currentVideoId = prev.videoId
            currentTitle = prev.title
            currentChannel = prev.channel
            currentThumb = prev.thumbnail
            updateUI()
            loadAudio(prev.videoId, isInitial = false)
        } else { mc.seekTo(0) }
    }

    private fun dislikeCurrent() {
        if (currentVideoId.isBlank()) return
        val disliked = (pref?.getStringSet("disliked_ids", mutableSetOf()) ?: mutableSetOf()).toMutableSet()
        disliked.add(currentVideoId)
        pref?.edit()?.putStringSet("disliked_ids", disliked)?.apply()
        Toast.makeText(this, "다음부터 제외", Toast.LENGTH_SHORT).show()
        if (!loadingNext) {
            loadingNext = true
            bgScope.launch { delay(500); playNextRelatedBg() }
        }
    }

    private fun openLyrics() {
        if (currentVideoId.isBlank()) {
            Toast.makeText(this, "곡 정보가 없습니다", Toast.LENGTH_SHORT).show()
            return
        }
        // ★★★ artist 즉시 파싱 (currentArtist 빈값 대응)
        val artist = if (currentArtist.isNotBlank()) {
            currentArtist
        } else {
            // title에서 "artist - title" 파싱
            val parsed = parseArtistFromTitle(currentTitle)
            if (parsed.isNotBlank()) {
                currentArtist = parsed   // 다음에도 재사용
                parsed
            } else {
                currentChannel
            }
        }
        diag("openLyrics: $currentVideoId, artist=$artist, subtitle=${currentSubtitleUrl.take(40)}")
        startActivity(Intent(this, LyricsActivity::class.java).apply {
            putExtra("VIDEO_ID", currentVideoId)
            putExtra("VIDEO_TITLE", currentTitle)
            putExtra("VIDEO_CHANNEL", currentChannel)
            putExtra("VIDEO_ARTIST", artist)
            putExtra("SUBTITLE_URL", currentSubtitleUrl)
        })
    }

    /** ★ title에서 artist 파싱 ("artist - title" 패턴) */
    private fun parseArtistFromTitle(title: String): String {
        if (title.isBlank()) return ""
        var t = title.trim()
        t = t.replace(Regex("^\\[.*?\\]\\s*"), "")
        t = t.replace(Regex("^\\(.*?\\)\\s*"), "")
        val dash = t.split(Regex("\\s*[-–—]\\s*"))
        if (dash.size >= 2) {
            val artist = dash[0].trim()
                .split(Regex("(?i)\\s+(feat\\.?|ft\\.?|with)\\s+"))[0]
                .trim()
            if (artist.length in 2..40) return artist
        }
        return ""
    }

    private fun showEqDialog() {
        if (PlaybackService.exoPlayer == null) return
        val session = PlaybackService.exoPlayer?.audioSessionId ?: 0
        if (session == 0 || !EqualizerManager.attach(session)) {
            Toast.makeText(this, "EQ 초기화 실패", Toast.LENGTH_SHORT).show()
            return
        }

        val bands = EqualizerManager.bandCount()
        val (minL, maxL) = EqualizerManager.levelRange()
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val p = (20 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p)
        }

        val presetRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER
        }
        val presets = arrayOf("평탄", "저음", "고음", "V자")
        for (i in presets.indices) {
            val b = com.google.android.material.button.MaterialButton(this).apply {
                text = presets[i]
                textSize = 11f
                layoutParams = android.widget.LinearLayout.LayoutParams(0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginEnd = (4 * resources.displayMetrics.density).toInt()
                }
                setOnClickListener { EqualizerManager.applyPreset(i) }
            }
            presetRow.addView(b)
        }
        container.addView(presetRow)

        for (i in 0 until bands) {
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { topMargin = (10 * resources.displayMetrics.density).toInt() }
            }
            val hz = EqualizerManager.centerFreqHz(i)
            val label = android.widget.TextView(this).apply {
                text = if (hz > 0) "${hz}Hz" else "B$i"
                textSize = 11f
                setTextColor(0xFF8E8E93.toInt())
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    (60 * resources.displayMetrics.density).toInt(),
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                )
            }
            row.addView(label)

            val sb = SeekBar(this).apply {
                max = maxL - minL
                progress = EqualizerManager.getLevel(i) - minL
                layoutParams = android.widget.LinearLayout.LayoutParams(0,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                        if (fromUser) EqualizerManager.setLevel(i, p + minL)
                    }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            }
            row.addView(sb)
            container.addView(row)
        }

        AlertDialog.Builder(this)
            .setTitle("🎛 이퀄라이저")
            .setView(container)
            .setPositiveButton("닫기", null)
            .show()
    }

    private fun showLoudnessDialog() {
        val container = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            val p = (24 * resources.displayMetrics.density).toInt()
            setPadding(p, p, p, p)
        }

        val label = android.widget.TextView(this).apply {
            text = "음량 부스트: ${LoudnessManager.getTargetGain() / 100}dB"
            textSize = 14f
            setTextColor(0xFFF5F5F7.toInt())
        }
        container.addView(label)

        val seek = android.widget.SeekBar(this).apply {
            max = 1500
            progress = LoudnessManager.getTargetGain()
        }
        seek.setOnSeekBarChangeListener(object : android.widget.SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: android.widget.SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                LoudnessManager.setTargetGain(p)
                label.text = "음량 부스트: ${p / 100}dB"
            }
            override fun onStartTrackingTouch(s: android.widget.SeekBar?) {}
            override fun onStopTrackingTouch(s: android.widget.SeekBar?) {
                pref?.edit()?.putInt("loudness_gain_mb", s?.progress ?: 0)?.apply()
            }
        })
        container.addView(seek)

        android.app.AlertDialog.Builder(this)
            .setTitle("🔊 음량 부스트 (0 ~ +15dB)")
            .setView(container)
            .setPositiveButton("저장") { _, _ ->
                pref?.edit()?.putInt("loudness_gain_mb", seek.progress)?.apply()
            }
            .setNeutralButton("초기화") { _, _ ->
                LoudnessManager.setTargetGain(0)
                pref?.edit()?.putInt("loudness_gain_mb", 0)?.apply()
            }
            .show()
    }

    private fun toggleAudioLiveSubtitle() {
        startActivity(Intent(this, LiveSubtitleActivity::class.java))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        diag("onNewIntent 호출")

        // ★ 구독 알림에서 진입 시 자동 재생
        val fromSubNotif = intent.getBooleanExtra("FROM_SUB_NOTIFICATION", false)
        if (fromSubNotif) {
            diag("onNewIntent: 구독 알림에서 진입 → 재생")
            try {
                val nm = getSystemService(Context.NOTIFICATION_SERVICE)
                    as android.app.NotificationManager
                nm.cancel(7000)
                for (id in 7001..7010) nm.cancel(id)
            } catch (_: Exception) {}

            // ★ 옵션 2: QUEUE_JSON 처리
            val queueJson = intent.getStringExtra("QUEUE_JSON") ?: ""
            if (queueJson.isNotBlank() && queueJson != "[]") {
                try {
                    val arr = org.json.JSONArray(queueJson)
                    QueueManager.clear(this)
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        QueueManager.add(this,
                            HomeVideo(
                                videoId = o.optString("videoId", ""),
                                title = o.optString("title", ""),
                                channel = o.optString("channel", ""),
                                thumbnail = o.optString("thumbnail", "")
                            )
                        )
                    }
                } catch (_: Exception) {}
            }
        }

        // 새 곡 정보
        val newVideoId = intent.getStringExtra("VIDEO_ID") ?: return
        val newTitle = intent.getStringExtra("VIDEO_TITLE") ?: ""
        val newChannel = intent.getStringExtra("VIDEO_CHANNEL") ?: ""
        val newThumb = ThumbnailHelper.resolveForSave(intent.getStringExtra("VIDEO_THUMB"), newVideoId)
        val newLocalMode = intent.getBooleanExtra("LOCAL_MODE", false)
        diag("onNewIntent: newVideoId=$newVideoId localMode=$newLocalMode")

        if (newVideoId == currentVideoId) {
            diag("onNewIntent: 같은 곡 → skip")
            return
        }

        diag("onNewIntent: 새 곡 → $newVideoId")
        currentVideoId = newVideoId
        currentTitle = newTitle
        currentChannel = newChannel
        currentThumb = newThumb

        // FROM_PLAYLIST면 큐 유지, 아니면 큐 클리어
        val fromPlaylist = intent.getBooleanExtra("FROM_PLAYLIST", false)
        if (!fromPlaylist) {
            QueueManager.clear(this)
        }

        updateUI()
        loadAudio(newVideoId, isInitial = true)
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (audioSwipeDetector == null) {
            audioSwipeDetector = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
                override fun onFling(
                    e1: android.view.MotionEvent?,
                    e2: android.view.MotionEvent,
                    vx: Float,
                    vy: Float
                ): Boolean {
                    if (e1 == null) return false
                    val dy = e2.y - e1.y
                    val dx = e2.x - e1.x
                    val absDy = Math.abs(dy)
                    val absDx = Math.abs(dx)
                    val absVy = Math.abs(vy)
                    if (absDy > 80 && absDy > absDx * 1.5f && absVy > 200f) {
                        diag("audioSwipe: dy=$dy absVy=$absVy")
                        try { showPlaylistSheet() } catch (e: Exception) { diag("swipe err: ${e.message}") }
                        return true
                    }
                    return false
                }
            })
        }
        try { audioSwipeDetector?.onTouchEvent(ev) } catch (_: Exception) {}
        return super.dispatchTouchEvent(ev)
    }

    override fun onResume() {
        super.onResume()
        audioLiveActive = false
        updateAudioLiveSubButton()

        // ★ 서비스 정지 상태 감지 → 플래그 해제
        if (pref?.getBoolean("service_stopped", false) == true) {
            diag("onResume: service_stopped=true → 해제")
            pref?.edit()?.putBoolean("service_stopped", false)?.apply()
        }

        diag("onResume: 재생 상태 유지 (video 트랙 건드리지 않음)")
        // ★ 자동 저장 시작 (매 10초)
        startPositionAutoSave()
        if (pendingChapterRefresh) {
            pendingChapterRefresh = false
            if (currentVideoId.isNotBlank() && !currentVideoId.startsWith("local:")) {
                loadChapters(currentVideoId)
            }
        }
    }

    override fun onStop() {
        super.onStop()

        // ★ 명시적 종료(알림 스와이프/종료 버튼)일 때만 pause
        val serviceStopped = pref?.getBoolean("service_stopped", false) ?: false
        if (serviceStopped) {
            diag("onStop: service_stopped=true → pause (명시적 종료)")
            try { mediaController?.pause() } catch (_: Exception) {}
            return
        }

        // ★ 홈버튼/다른 앱 이동 → 재생 유지
        diag("onStop: 홈버튼/백그라운드 → 재생 유지")
        try { acquireWakeLock() } catch (_: Exception) {}

        try {
            val mc = mediaController
            if (mc != null && (mc.isPlaying || mc.playWhenReady)) {
                mc.playWhenReady = true
                diag("onStop: playWhenReady=true 강제 유지")
            }
        } catch (_: Exception) {}
    }
    private fun updateAudioLiveSubButton() {
        try {
            if (audioLiveActive) {
                btnLiveSub.setTextColor(0xFFFF2D55.toInt())
                btnLiveSub.text = "🎙 ON"
            } else {
                btnLiveSub.setTextColor(0xFF8E8E93.toInt())
                btnLiveSub.text = "🎙"
            }
        } catch (e: Exception) { }
    }

    private fun openBatterySettings() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.M) {
            Toast.makeText(this, "Android 6.0 이상 필요", Toast.LENGTH_SHORT).show()
            return
        }
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (pm.isIgnoringBatteryOptimizations(packageName)) {
                Toast.makeText(this, "✅ 이미 배터리 최적화 제외됨", Toast.LENGTH_SHORT).show()
            } else {
                startActivity(Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS
                ).apply {
                    data = android.net.Uri.parse("package:$packageName")
                })
            }
        } catch (e: Exception) {
            try {
                startActivity(Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (_: Exception) {
                Toast.makeText(this, "설정을 열 수 없습니다", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun toggleBackgroundPlayback() {
        val on = pref?.getBoolean("keep_bg_playback", true) ?: true
        val next = !on
        pref?.edit()?.putBoolean("keep_bg_playback", next)?.apply()
        Toast.makeText(
            this,
            if (next) "🔋 백그라운드 재생 ON\n(화면 꺼져도 다음 곡 재생)" else "🔋 백그라운드 재생 OFF\n(화면 꺼지면 정지)",
            Toast.LENGTH_LONG
        ).show()
    }

    private fun toggleKeepScreenOn() {
        val on = (window.attributes.flags and android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) != 0
        if (on) {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            Toast.makeText(this, "🔴 화면 꺼짐 허용", Toast.LENGTH_SHORT).show()
        } else {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            Toast.makeText(this, "🟢 화면 켜짐 유지 ON", Toast.LENGTH_SHORT).show()
        }
    }

    private fun updateLyricsButtonLabel() {
        try {
            val btn = findViewById<MaterialButton>(R.id.btnLyrics) ?: return
            btn.text = if (currentSubtitleUrl.isNotBlank()) "📝" else "📜"
        } catch (e: Exception) { }
    }

    private fun isMusicLike(title: String): Boolean {
        val goodKeywords = listOf(
            "노래모음", "노래 모음", "playlist", "플레이리스트", "재생목록",
            "1시간", "2시간", "3시간", "한시간", "hours", "hour",
            "가사", "lyrics", "ost", "bpm", "music", "음악",
            "노래", "song", "album", "앨범", "커버", "cover",
            "명품", "소울", "발라드", "kpop", "k-pop", "cafe", "카페",
            "bgm", "study", "공부", "릴렉스", "relax", "chill"
        )
        if (goodKeywords.any { title.contains(it, ignoreCase = true) }) return true

        val badKeywords = listOf(
            "뉴스", "속보", "인터뷰", "강연", "토크", "팟캐스트", "podcast",
            "ep.", "회차", "라이브", "생방송", "예능", "드라마", "시사",
            "뉴스룸", "긴급", "특집", "다큐", "설명", "강의",
            "한국사", "역사", "과학", "다큐멘터리", "웨비나", "세미나"
        )
        return badKeywords.none { title.contains(it, ignoreCase = true) }
    }

    private fun attachListeners() {
        val mc = mediaController ?: return

        btnPlay.setOnClickListener { if (mc.isPlaying) mc.pause() else mc.play() }
        findViewById<ImageButton>(R.id.btnRewind).setOnClickListener {
            mc.seekTo((mc.currentPosition - 10_000).coerceAtLeast(0))
        }
        findViewById<ImageButton>(R.id.btnForward).setOnClickListener {
            val dur = mc.duration
            val newPos = mc.currentPosition + 10_000
            mc.seekTo(if (dur > 0) newPos.coerceAtMost(dur) else newPos)
        }
        findViewById<ImageButton>(R.id.btnPrev).setOnClickListener { playPrevious() }
        findViewById<ImageButton>(R.id.btnNext).setOnClickListener { playNextManual() }

        btnRepeat.setOnClickListener { toggleRepeat() }
        btnLiveSub.setOnClickListener { toggleAudioLiveSubtitle() }
        findViewById<MaterialButton>(R.id.btnMoreAudio).setOnClickListener {
            AlertDialog.Builder(this)
                .setItems(arrayOf(
                    "⭐ 내 플레이리스트에 저장",
                    "🔖 북마크 (★ 표시)",      
                    "💡 화면 켜짐 유지 (토글)",
                    "🔋 백그라운드 재생 유지 (토글)",
                    "⚙️ 배터리 최적화 설정 열기",
                    "🎛 이퀄라이저",
                    "🔊 음량 부스트",
                    "👎 싫어요 (다음부터 제외)",
                    "📺 영상 모드로 전환",
                    "🎚 재생 속도",
                    "📑 챕터 목록"
                ,
                                        "🔄 챕터 재인식",
                    "🔍 Track 2 Google 검색",
                    "⏰ 수면 타이머"
                                    )) { _, which ->
                    when (which) {
                        0 -> saveCurrentToPlaylist() 
                        1 -> bookmarkCurrent()        
                        2 -> toggleKeepScreenOn()
                        3 -> toggleBackgroundPlayback()
                        4 -> openBatterySettings()
                        5 -> showEqDialog()
                        6 -> showLoudnessDialog()
                        7 -> dislikeCurrent()
                        8 -> {
                            if (currentVideoId.startsWith("local:") || currentVideoId.isBlank()) {
                                Toast.makeText(this, "로컬 파일은 영상 모드가 없습니다", Toast.LENGTH_SHORT).show()
                            } else {
                                val pos = mediaController?.currentPosition ?: 0L
                                startActivity(Intent(this, PlayerActivity::class.java).apply {
                                    putExtra("VIDEO_ID", currentVideoId)
                                    putExtra("VIDEO_TITLE", currentTitle)
                                    putExtra("VIDEO_CHANNEL", currentChannel)
                                    putExtra("VIDEO_THUMB", currentThumb)
                                    putExtra("IS_SAME_VIDEO", true)
                                    putExtra("CURRENT_POS", pos)
                                })
                                finish()
                            }
                        }
                        9 -> showSpeedDialog()
                        10 -> showChapterBottomSheet()
                                        11 -> requestChapterReidentify()
                        12 -> openGoogleSongSearch()
                        13 -> SleepTimerDialog.show(this)
                    }
                }
                .show()
        }
        btnRepeat.setOnLongClickListener { dislikeCurrent(); true }
        btnSpeed.setOnClickListener { showSpeedDialog() }
        findViewById<MaterialButton>(R.id.btnLyrics).setOnClickListener { openLyrics() }
        findViewById<MaterialButton>(R.id.btnEq).setOnClickListener { showEqDialog() }
        findViewById<MaterialButton>(R.id.btnDislike).setOnClickListener { dislikeCurrent() }
        findViewById<MaterialButton>(R.id.btnVideoMode).setOnClickListener {
            if (currentVideoId.startsWith("local:") || currentVideoId.isBlank()) {
                Toast.makeText(this, "로컬 파일은 영상 모드가 없습니다", Toast.LENGTH_SHORT).show()
            } else {
                startActivity(Intent(this, PlayerActivity::class.java).apply {
                    putExtra("VIDEO_ID", currentVideoId)
                    putExtra("VIDEO_TITLE", currentTitle)
                    putExtra("VIDEO_CHANNEL", currentChannel)
                    putExtra("VIDEO_THUMB", currentThumb)
                })
                finish()
            }
        }

val touchSlop = android.view.ViewConfiguration.get(this).scaledTouchSlop
        val longPressHandler = android.os.Handler(android.os.Looper.getMainLooper())
        var downX = 0f
        var downY = 0f
        var startProgress = 0
        var seekBarLongPressed = false

        fun progressFromX(x: Float): Int {
            val usable = (seekBar.width - seekBar.paddingLeft - seekBar.paddingRight).coerceAtLeast(1)
            val ratio = ((x - seekBar.paddingLeft) / usable.toFloat()).coerceIn(0f, 1f)
            return (ratio * seekBar.max).toInt()
        }

        val longPressRunnable = Runnable {
            if (!isFinishing && !isDestroyed) {
                seekBarLongPressed = true
                isDragging = false
                seekBar.progress = startProgress
                seekBar.isPressed = false
                seekBar.parent?.requestDisallowInterceptTouchEvent(false)
                seekBar.performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
                if (currentChapters.isNotEmpty()) {
                    showChapterBottomSheet()
                } else {
                    Toast.makeText(this, "챕터 정보가 아직 없습니다", Toast.LENGTH_SHORT).show()
                }
            }
        }

        seekBar.setOnTouchListener { v, event ->
            when (event.actionMasked) {
                android.view.MotionEvent.ACTION_DOWN -> {
                    downX = event.x
                    downY = event.y
                    startProgress = seekBar.progress
                    seekBarLongPressed = false
                    isDragging = false
                    v.parent?.requestDisallowInterceptTouchEvent(true)
                    longPressHandler.removeCallbacks(longPressRunnable)
                    longPressHandler.postDelayed(longPressRunnable, 450L)
                    true
                }
                android.view.MotionEvent.ACTION_MOVE -> {
                    if (seekBarLongPressed) return@setOnTouchListener true
                    val dx = kotlin.math.abs(event.x - downX)
                    val dy = kotlin.math.abs(event.y - downY)
                    if (!isDragging && (dx > touchSlop * 2f || dy > touchSlop * 2f)) {
                        longPressHandler.removeCallbacks(longPressRunnable)
                        isDragging = true
                    }
                    if (isDragging) {
                        val p = progressFromX(event.x)
                        seekBar.progress = p
                        val dur = mediaController?.duration ?: 0L
                        if (dur > 0) tvPos.text = formatTime(dur * p / 1000L)
                    }
                    true
                }
                android.view.MotionEvent.ACTION_UP,
                android.view.MotionEvent.ACTION_CANCEL -> {
                    longPressHandler.removeCallbacks(longPressRunnable)
                    v.parent?.requestDisallowInterceptTouchEvent(false)
                    if (seekBarLongPressed || event.actionMasked == android.view.MotionEvent.ACTION_CANCEL) {
                        seekBarLongPressed = false
                        isDragging = false
                        seekBar.progress = startProgress
                        return@setOnTouchListener true
                    }
                    val targetProgress = if (isDragging) seekBar.progress else progressFromX(event.x)
                    isDragging = false
                    seekBar.progress = targetProgress
                    val dur = mc.duration
                    if (dur > 0) {
                        val targetPos = dur * targetProgress / 1000L
                        mc.seekTo(targetPos)
                        if (currentChapters.isNotEmpty()) {
                            currentChapters.lastOrNull { it.startMs <= targetPos }?.let {
                                updateChapterMetadataAudioQuiet(it.title)
                            }
                        }
                    }
                    if (targetProgress >= 500 && prefetchedStreams.size < 2 && prefetchJob?.isActive != true) {
                        try { prefetchNext() } catch (_: Exception) {}
                    }
                    true
                }
                else -> false
            }
        }

        seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                // 시크 처리는 터치 리스너에서 수행
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
            }
        })
    }

    private fun toggleRepeat() {
        val mc = mediaController ?: return
        val next = when (mc.repeatMode) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ONE
            Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_ALL
            else -> Player.REPEAT_MODE_OFF
        }
        mc.repeatMode = next
        btnRepeat.text = when (next) {
            Player.REPEAT_MODE_ONE -> "🔁1"
            Player.REPEAT_MODE_ALL -> "🔁A"
            else -> "🔁"
        }
    }

    private fun showSpeedDialog() {
        val speeds = listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 1.75f, 2.0f)
        AlertDialog.Builder(this)
            .setTitle("재생 속도")
            .setItems(speeds.map { "${it}x" }.toTypedArray()) { _, i ->
                mediaController?.setPlaybackSpeed(speeds[i])
                btnSpeed.text = "${speeds[i]}x"
            }
            .show()
    }

    private fun startUpdateLoop() {
        updateJob?.cancel()
        updateJob = bgScope.launch {
            while (isActive) {
                val mc = mediaController
                if (mc != null && !isDragging) {
                    // ★ 모든 MediaController 접근을 메인 스레드로 통합
                    val (pos, dur, mcId, isPlaying) = kotlinx.coroutines.withContext(
                        kotlinx.coroutines.Dispatchers.Main
                    ) {
                        try {
                            val p = mc.currentPosition
                            val d = mc.duration
                            val id = mc.currentMediaItem?.mediaId ?: ""
                            val ip = mc.isPlaying
                            listOf<Any>(p, d, id, ip)
                        } catch (_: Exception) {
                            listOf<Any>(0L, 0L, "", false)
                        }
                    }.let {
                        Quad(
                            it[0] as Long, it[1] as Long,
                            it[2] as String, it[3] as Boolean
                        )
                    }

                    // UI 동기화 (백그라운드에서 값만 갱신, UI는 runOnUiThread)
                    if (mcId.isNotBlank() && mcId != currentVideoId && !mcId.endsWith("_video")) {
                        runOnUiThread {
                            try {
                                currentVideoId = mcId
                                val meta = mc.currentMediaItem?.mediaMetadata
                                if (meta != null) {
                                    currentTitle = meta.title?.toString() ?: currentTitle
                                    currentChannel = meta.artist?.toString() ?: currentChannel
                                    currentThumb = meta.artworkUri?.toString() ?: currentThumb
                                }
                                tvTitle.text = currentTitle
                                tvChannel.text = currentChannel
                                if (currentThumb.isNotBlank()) {
                                    com.bumptech.glide.Glide.with(this@AudioPlayerActivity)
                                        .load(currentThumb).into(ivArt)
                                }
                                diag("polling 동기화: mcId=$mcId title=${currentTitle.take(30)}")
                            } catch (_: Exception) {}
                        }
                    }

                    runOnUiThread {
                        tvPos.text = fmt(pos)
                        tvDur.text = if (dur > 0) fmt(dur) else "0:00"
                        if (dur > 0) seekBar.progress = (pos * 1000 / dur).toInt()
                        chapterTickView.update(currentChapters, dur)
                        btnPlay.setImageResource(
                            if (isPlaying) android.R.drawable.ic_media_pause
                            else android.R.drawable.ic_media_play
                        )
                    }
                }
                delay(300)
            }
        }
    }

    // ★ Quad 데이터 클래스 (내부 임시용)
    private data class Quad(val a: Long, val b: Long, val c: String, val d: Boolean)

    private fun startAnimation() {
        if (pulseAnimator != null) return
        pulseAnimator = android.animation.ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 4000
            repeatMode = android.animation.ValueAnimator.REVERSE
            repeatCount = android.animation.ValueAnimator.INFINITE
            interpolator = android.view.animation.AccelerateDecelerateInterpolator()
            addUpdateListener { anim ->
                val t = anim.animatedValue as Float
                val s = 1f + t * 0.06f
                ivArt.scaleX = s
                ivArt.scaleY = s
                ivBackground.rotation = -3f + t * 6f
                ivBackground.scaleX = 1.1f + t * 0.05f
                ivBackground.scaleY = 1.1f + t * 0.05f
                ivBackground.alpha = 0.15f + t * 0.15f
            }
            start()
        }
    }

    private fun stopAnimation() {
        pulseAnimator?.cancel()
        pulseAnimator = null
        ivArt.scaleX = 1f
        ivArt.scaleY = 1f
        ivBackground.rotation = 0f
        ivBackground.scaleX = 1f
        ivBackground.scaleY = 1f
        ivBackground.alpha = 0.25f
    }

    private fun fmt(ms: Long): String {
        val sec = ms / 1000
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%d:%02d", m, s)
    }

    private fun onVideoEnded() {
        val nextId = "다음"
        if (!loadingNext) {
            loadingNext = true
            bgScope.launch {
                delay(300)
                playNextRelatedBg()
            }
        }
    }

    private fun cancelAutoNext() {
        // 카운트다운 없음 (오디오 모드)
    }

    /** ★ 이어듣기 다이얼로그 */
    private fun checkResumeAndPlayAudio(videoId: String) {
        if (mediaController?.currentMediaItem?.mediaId == videoId &&
            (mediaController?.isPlaying == true || mediaController?.playWhenReady == true)) {
            diag("checkResume: 이미 재생 중 → 스킵")
            
            return
        }

        // ★ duration=0 문제 회피: 저장된 duration이 0이면 일단 loadAudio 후 STATE_READY에서 resume 판정
        bgScope.launch {
            val saved = try {
                withContext(Dispatchers.IO) {
                    HistoryDatabase.get(applicationContext).historyDao().getById(videoId)
                }
            } catch (e: Exception) { null }

            val savedPos = saved?.positionMs ?: 0L
            val savedDur = saved?.durationMs ?: 0L

            // ★ 저장된 duration이 0이면 resume 판정 불가 → pendingResumePos에 저장하고 loadAudio
            if (savedDur == 0L && savedPos > 3000L) {
                diag("checkResume: savedDur=0 → STATE_READY 대기 (pendingResume=${savedPos/1000}초)")
                pendingResumePos = savedPos
                pendingResumeVideoId = videoId
                runOnUiThread { loadAudio(videoId, isInitial = true) }
                return@launch
            }

            val canResume = savedPos > 3000L && savedDur > 0 && savedDur - savedPos > 5000L
            diag("checkResume: $videoId pos=${savedPos / 1000}초 dur=${savedDur / 1000}초 canResume=$canResume")

            if (canResume) {
                runOnUiThread {
                    try {
                        androidx.appcompat.app.AlertDialog.Builder(this@AudioPlayerActivity)
                            .setTitle("🎵 이어 듣기")
                            .setMessage("${formatTime(savedPos)}부터 이어 들을까요?")
                            .setPositiveButton("이어 듣기") { _, _ ->
                                try {
                                    // ★ 다이얼로그 닫은 직후 상태 확인
                                    if (mediaController == null) {
                                        diag("이어듣기: mc null → 무시")
                                        return@setPositiveButton
                                    }
                                    loadAudioWithStartPos(videoId, savedPos)
                                } catch (e: Exception) {
                                    diag("이어듣기 positive err: ${e.message}")
                                }
                            }
                            .setNegativeButton("처음부터") { _, _ ->
                                try {
                                    loadAudioWithStartPos(videoId, 0L)
                                } catch (e: Exception) {
                                    diag("처음부터 err: ${e.message}")
                                }
                            }
                            .setCancelable(false)
                            .show()
                    } catch (e: Exception) {
                        diag("이어듣기 dialog err: ${e.message}")
                        loadAudio(videoId, isInitial = true)
                    }
                }
            } else {
                runOnUiThread { loadAudio(videoId, isInitial = true) }
            }
        }
    }

    // ★ pending resume state
    private var pendingResumePos: Long = 0L
    private var pendingResumeVideoId: String = ""

    /** ★ 시작 위치를 지정해서 loadAudio */
    private fun loadAudioWithStartPos(videoId: String, startPosMs: Long) {
        try {
            // ★ 음수/과대 방어
            val safePos = if (startPosMs < 0) 0L else startPosMs
            pendingStartPos = safePos
            diag("loadAudioWithStartPos: $videoId, pos=${safePos / 1000}초")
            intent.putExtra("START_POS_MS", safePos)
            intent.putExtra("FORCE_START_POS", true)
            loadAudio(videoId, isInitial = true)
        } catch (e: Exception) {
            diag("loadAudioWithStartPos err: ${e.message}")
        }
    }

    private fun formatTime(ms: Long): String {
        val sec = ms / 1000
        val h = sec / 3600
        val m = (sec % 3600) / 60
        val s = sec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%d:%02d", m, s)
    }

    /** ★ 다음 곡 리스트 매 2초마다 갱신 */
    private var nextSongsUpdateJob: kotlinx.coroutines.Job? = null

    private fun startNextSongsUpdate() {
        nextSongsUpdateJob?.cancel()
        nextSongsUpdateJob = bgScope.launch {
            while (isActive) {
                try {
                    updateNextSongs()
                } catch (_: Exception) {}
                delay(2000)
            }
        }
    }

    /** ★ 다음 곡 리스트 갱신 */
    private fun updateNextSongs() {
        try {
            val rv = findViewById<androidx.recyclerview.widget.RecyclerView>(R.id.rvNextSongs) ?: return
            val adapter = rv.adapter as? NextSongsAdapter ?: return
            val queue = QueueManager.get(this)
            
            val currentId = QueueManager.getCurrent(this) ?: currentVideoId

            var curIdx = queue.indexOfFirst { it.videoId == currentId }

            if (curIdx < 0) curIdx = queue.indexOfFirst { it.videoId == currentVideoId }

            if (curIdx < 0 && queue.isNotEmpty()) curIdx = 0
            val result = mutableListOf<HomeVideo>()
            // ★ 오직 QueueManager만 참조 (뒤죽박죽 방지)
            if (curIdx >= 0 && curIdx < queue.size - 1) {
                queue.drop(curIdx + 1).take(10).forEach { result.add(it) }
            } else if (curIdx < 0 && queue.isNotEmpty()) {
                // ★ 현재 곡이 큐에 없을 때: 큐 마지막 10곡 표시 (임시)
                diag("updateNextSongs: curIdx=-1 (current=$currentVideoId, queue=${queue.size})")
                // QueueManager.setCurrent로 current 곡이 추가될 때까지 임시 표시
                queue.takeLast(10).forEach { result.add(it) }
            }
            val current = adapter.currentItems()
            val changed = current.size != result.size ||
                current.zip(result).any { (a, b) -> a.videoId != b.videoId }
            if (changed) {
                diag("updateNextSongs: submit ${result.size}곡 (curIdx=$curIdx/${queue.size}, npl=${nextPreviewList.size})")
                runOnUiThread { adapter.submit(result) }
            }
        } catch (e: Exception) {
            diag("updateNextSongs err: ${e.message}")
        }
    }

    /** ★ 다음 곡 어댑터 */
    inner class NextSongsAdapter : androidx.recyclerview.widget.RecyclerView.Adapter<NextSongsAdapter.VH>() {
        private val items = mutableListOf<HomeVideo>()

        fun submit(list: List<HomeVideo>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        fun currentItems(): List<HomeVideo> = items.toList()

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val v = android.view.LayoutInflater.from(parent.context)
                .inflate(R.layout.item_next_song, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.title.text = item.title
            holder.channel.text = item.channel
            if (item.thumbnail.isNotBlank()) {
                com.bumptech.glide.Glide.with(holder.thumb)
                    .load(item.thumbnail)
                    .into(holder.thumb)
            }
            // ★ 탭하면 해당 곡으로 이동
            holder.itemView.setOnClickListener {
                try {
                    val queue = QueueManager.get(this@AudioPlayerActivity)
                    val idx = queue.indexOfFirst { it.videoId == item.videoId }
                    if (idx >= 0) {
                        // 큐에서 그 곡부터 재생
                        QueueManager.moveToTop(this@AudioPlayerActivity, item.videoId)
                        currentVideoId = item.videoId
                        currentTitle = item.title
                        currentChannel = item.channel
                        currentThumb = item.thumbnail
                        updateUI()
                        loadAudio(item.videoId, isInitial = false)
                    }
                } catch (_: Exception) {}
            }
        }

        override fun getItemCount() = items.size

        inner class VH(v: android.view.View) : androidx.recyclerview.widget.RecyclerView.ViewHolder(v) {
            val thumb: android.widget.ImageView = v.findViewById(R.id.thumb)
            val title: android.widget.TextView = v.findViewById(R.id.title)
            val channel: android.widget.TextView = v.findViewById(R.id.channel)
        }
    }

    /** ★ 스와이프/재생목록에서 곡 선택 시 이동 */
    fun jumpToSong(video: HomeVideo) {
        if (video.videoId == currentVideoId) {
            diag("jumpToSong: 같은 곡 → skip")
            return
        }
        diag("jumpToSong: ${video.videoId} (${video.title.take(30)})")

        // ★★★ 즉시 상태 업데이트
        currentVideoId = video.videoId
        currentTitle = video.title
        currentChannel = video.channel
        currentThumb = video.thumbnail
        currentArtist = ""

        // ★★★ prefs 즉시 저장
        pref?.edit()
            ?.putString("current_video_id", video.videoId)
            ?.putString("current_title", video.title)
            ?.putString("current_channel", video.channel)
            ?.putString("current_thumbnail", video.thumbnail)
            ?.apply()

        // ★★★ UI 즉시 갱신 (loadAudio의 8초 extract 대기 없이)
        runOnUiThread {
            try {
                tvTitle.text = video.title
                tvChannel.text = video.channel
                if (video.thumbnail.isNotBlank()) {
                    com.bumptech.glide.Glide.with(this@AudioPlayerActivity)
                        .load(video.thumbnail).into(ivArt)
                    com.bumptech.glide.Glide.with(this@AudioPlayerActivity)
                        .load(video.thumbnail).into(ivBackground)
                }
                updateLyricsButtonLabel()
                updateNextSongs()
                diag("jumpToSong UI 즉시 갱신: ${video.title.take(30)}")
            } catch (e: Exception) {
                diag("jumpToSong UI err: ${e.message}")
            }
        }

        loadAudio(video.videoId, isInitial = false)
    }

    /** ★ 재생목록 BottomSheet 표시 */
    private fun showPlaylistSheet() {
        try {
            diag("showPlaylistSheet: 재생목록 표시")
            val items = mutableListOf<HomeVideo>()

            // ★★★ 전체 큐 순서 그대로 표시 (현재 곡 강조는 BottomSheet에서)
            val queue = QueueManager.get(this)
            val curIdx = queue.indexOfFirst { it.videoId == currentVideoId }
            diag("showPlaylistSheet: curIdx=$curIdx/${queue.size} current=$currentVideoId")

            if (curIdx >= 0) {
                // 현재 곡을 큐에서 찾음 → 큐 순서 그대로 (current 강조)
                queue.forEach { items.add(it) }
            } else {
                // 현재 곡이 큐에 없음 → 현재 먼저 + 큐 뒤
                if (currentVideoId.isNotBlank()) {
                    items.add(HomeVideo(currentVideoId, currentTitle, currentChannel, currentThumb))
                }
                queue.forEach { items.add(it) }
            }

            // nextPreviewList 보충 (큐에 없는 곡만)
            synchronized(nextPreviewList) {
                nextPreviewList
                    .filter { v -> items.none { it.videoId == v.videoId } }
                    .forEach { items.add(it) }
            }

            diag("showPlaylistSheet: 총 ${items.size}곡")
            PlaylistBottomSheet.newInstance(currentVideoId, currentTitle, items)
                .show(supportFragmentManager, "playlist_sheet")
        } catch (e: Exception) {
            diag("showPlaylistSheet err: ${e.message}")
        }
    }


    private fun setupSwipeGestures() {
        val detector = android.view.GestureDetector(this, object : android.view.GestureDetector.SimpleOnGestureListener() {
            override fun onFling(e1: android.view.MotionEvent?, e2: android.view.MotionEvent, vx: Float, vy: Float): Boolean {
                if (e1 == null) return false
                val dy = e2.y - e1.y
                val dx = e2.x - e1.x
                val absDy = Math.abs(dy)
                val absDx = Math.abs(dx)
                if (absDy > 100 && absDy > absDx * 1.5f) {
                    if (dy < 0) {
                        diag("Swipe UP → 재생목록")
                    } else {
                        diag("Swipe DOWN → 재생목록")
                    }
                    showPlaylistSheet()
                    return true
                }
                return false
            }
        })

        // 앨범 아트에 스와이프
        try {
            ivArt.setOnTouchListener { _, event ->
                detector.onTouchEvent(event)
                false
            }
        } catch (_: Exception) {}

        // "다음 곡" 영역에도 스와이프
        try {
            findViewById<android.view.View>(R.id.rvNextSongs)?.setOnTouchListener { _, event ->
                detector.onTouchEvent(event)
                false
            }
        } catch (_: Exception) {}
    }

    /** ★ 현재 재생 중인 곡을 내 플레이리스트에 저장 */
    private fun saveCurrentToPlaylist() {
        if (currentVideoId.isBlank() || currentVideoId.startsWith("local:")) {
            Toast.makeText(this, "로컬 파일은 저장할 수 없습니다", Toast.LENGTH_SHORT).show()
            return
        }
        diag("saveCurrentToPlaylist: $currentVideoId")

        val video = VideoItem(
            videoId = currentVideoId,
            title = currentTitle.ifBlank { currentVideoId },
            channel = currentChannel.ifBlank { "YouTube" },
            thumbnail = currentThumb,
            duration = "",
            viewCount = "",
            uploadDate = ""
        )

        // ★ PlaylistPickerHelper 재사용
        PlaylistPickerHelper.showSaveDialog(this, lifecycleScope, listOf(video))
    }

    /** ★ 현재 재생 중인 곡을 북마크에 저장 (별도 기능) */
    private fun bookmarkCurrent() {
        if (currentVideoId.isBlank() || currentVideoId.startsWith("local:")) {
            Toast.makeText(this, "북마크 불가", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            try {
                val dao = HistoryDatabase.get(applicationContext).bookmarkDao()
                val exists = dao.isBookmarked(currentVideoId)
                if (exists) {
                    dao.delete(currentVideoId)
                    Toast.makeText(this@AudioPlayerActivity, "북마크 해제", Toast.LENGTH_SHORT).show()
                } else {
                    dao.insert(
                        BookmarkEntity(
                            videoId = currentVideoId,
                            title = currentTitle,
                            channel = currentChannel,
                            thumbnail = currentThumb,
                            savedAt = System.currentTimeMillis()
                        )
                    )
                    Toast.makeText(this@AudioPlayerActivity, "⭐ 북마크 저장", Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                Toast.makeText(this@AudioPlayerActivity, "실패: ${e.message}", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun savePosition() {
        val mc = mediaController ?: return
        if (currentVideoId.isBlank()) return
        // ★ 로컬 파일은 스킵
        if (currentVideoId.startsWith("local:")) return

        val pos = mc.currentPosition
        val dur = mc.duration
        if (pos <= 3000) return   // ★ 3초 이상만 저장
        val durationMs = if (dur > 0) dur else 0L
        val appCtx = applicationContext
        val vid = currentVideoId
        val title = currentTitle
        val channel = currentChannel
        val thumb = currentThumb

        bgScope.launch {
            try {
                val dao = HistoryDatabase.get(appCtx).historyDao()
                val existing = dao.getById(vid)
                if (existing == null) {
                    // ★ 없으면 insert (히스토리에 없으면 새로 생성)
                    dao.insert(
                        HistoryEntity(
                            videoId = vid, title = title, channel = channel,
                            thumbnail = thumb, watchedAt = System.currentTimeMillis(),
                            positionMs = pos, durationMs = durationMs
                        )
                    )
                } else {
                    // ★ 있으면 위치만 갱신
                    dao.updatePosition(vid, pos, durationMs)
                }
                diag("위치 저장: ${pos / 1000}초 / ${durationMs / 1000}초")
            } catch (e: Exception) {
                diag("위치 저장 err: ${e.message}")
            }
        }
    }

    /** ★ 매 10초 자동 저장 */
    
    // ★★★ 10초마다 UI 강제 동기화 (제목 안 바뀌는 문제 해결) ★★★
    private var uiSyncJob: kotlinx.coroutines.Job? = null

    private fun forceUiSync() {
        uiSyncJob?.cancel()
        uiSyncJob = bgScope.launch {
            while (isActive) {
                try {
                    val mc = mediaController
                    if (mc != null) {
                        val newId = mc.currentMediaItem?.mediaId ?: ""
                        val meta = mc.currentMediaItem?.mediaMetadata
                        val newTitle = meta?.title?.toString() ?: ""
                        val newChannel = meta?.artist?.toString() ?: ""
                        if (!isShowingChapterTitle && newTitle.isNotBlank() && newTitle != currentTitle) {
                            currentTitle = newTitle
                            currentChannel = newChannel
                            runOnUiThread {
                                tvTitle.text = newTitle
                                tvChannel.text = newChannel
                                diag("forceUiSync: $newTitle")
                            }
                        }
                    }
                } catch (_: Exception) {}
                delay(10_000)  // 10초마다
            }
        }
    }

private fun startPositionAutoSave() {
        positionSaveJob?.cancel()
        positionSaveJob = bgScope.launch {
            while (isActive) {
                delay(10_000)   // 10초
                try {
                    val mc = mediaController ?: continue
                    val pos = mc.currentPosition
                    val dur = mc.duration
                    if (pos > 3000 && currentVideoId.isNotBlank() &&
                        !currentVideoId.startsWith("local:")) {
                        val durationMs = if (dur > 0) dur else 0L
                        val vid = currentVideoId
                        val title = currentTitle
                        val channel = currentChannel
                        val thumb = currentThumb
                        withContext(Dispatchers.IO) {
                            try {
                                val dao = HistoryDatabase.get(applicationContext).historyDao()
                                val existing = dao.getById(vid)
                                if (existing == null) {
                                    dao.insert(
                                        HistoryEntity(
                                            videoId = vid, title = title, channel = channel,
                                            thumbnail = thumb, watchedAt = System.currentTimeMillis(),
                                            positionMs = pos, durationMs = durationMs
                                        )
                                    )
                                } else {
                                    dao.updatePosition(vid, pos, durationMs)
                                }
                            } catch (_: Exception) {}
                        }
                    }
                } catch (_: Exception) {}
            }
        }
    }

    private fun stopLiveSubtitle() {
        liveSubtitleActive = false
        updateAudioLiveSubButton()
        try { liveCaptureManager?.stop() } catch (_: Exception) {}
        liveCaptureManager = null
        try { mediaProjection?.stop() } catch (_: Exception) {}
        mediaProjection = null
        try {
            findViewById<View>(R.id.liveSubtitleOverlay)?.visibility = View.GONE
        } catch (_: Exception) {}
    }

    private fun startLiveCapture() {
        val mp = mediaProjection ?: return
        if (liveGroqManager == null) liveGroqManager = GroqSttManager(BuildConfig.GROQ_API_KEY)
        liveGroqManager?.reset()
        liveSubtitleActive = true
        updateAudioLiveSubButton()
        liveBuilder.setLength(0)
        lastLiveText = ""
        liveCaptureManager = AudioCaptureManager(this) { chunk ->
            liveGroqManager?.transcribeChunk(chunk, "ko",
                onResult = { text ->
                    val newText = if (lastLiveText.isNotEmpty() && text.startsWith(lastLiveText))
                        text.removePrefix(lastLiveText).trim() else text
                    if (newText.isNotBlank()) {
                        lastLiveText = text
                        liveBuilder.append(newText).append(" ")
                    }
                },
                onError = { }
            )
        }
        if (liveCaptureManager?.start(mp) != true) {
            Toast.makeText(this, "캡처 실패", Toast.LENGTH_SHORT).show()
            stopLiveSubtitle()
        }
    }

    private fun loadSponsorSegments(videoId: String) {
        sbCheckJob?.cancel()
        sponsorSegments = emptyList()
        if (!sbEnabled || videoId.isBlank()) return
        bgScope.launch {
            try {
                sponsorSegments = SponsorBlock.fetch(videoId, sbCategories)
            } catch (_: Exception) {}
        }
        sbCheckJob = bgScope.launch {
            while (isActive) {
                checkAndSkip()
                delay(1000)
            }
        }
    }

    private fun checkAndSkip() {
        if (!sbEnabled) return
        if (sponsorSegments.isEmpty()) return
        val pos = mediaController?.currentPosition ?: return
        for (seg in sponsorSegments) {
            if (pos >= seg.startMs && pos < seg.endMs - 200) {
                mediaController?.seekTo(seg.endMs)
                break
            }
        }
    }

    private fun startPreviewWatcher() {
        previewShown = false
        previewJob?.cancel()
        previewJob = bgScope.launch {
            while (isActive) {
                val mc = mediaController
                if (mc != null) {
                    val dur = mc.duration
                    val pos = mc.currentPosition
                    if (dur > 0 && !previewShown && dur - pos in 1..10000 && pos > 5000) {
                        previewShown = true
                    }
                }
                delay(1000)
            }
        }
    }

    private fun cycleAbRepeat() {
        val mc = mediaController ?: return
        val pos = mc.currentPosition
        when {
            abStart < 0 -> {
                abStart = pos
                abEnd = -1
            }
            abEnd < 0 -> {
                if (pos > abStart + 1000) {
                    abEnd = pos
                    startAbLoop()
                }
            }
            else -> {
                abStart = -1
                abEnd = -1
                abJob?.cancel()
            }
        }
    }

    private fun startAbLoop() {
        abJob?.cancel()
        abJob = bgScope.launch {
            while (isActive) {
                val mc = mediaController
                if (mc != null && abStart >= 0 && abEnd > 0) {
                    if (mc.currentPosition >= abEnd) {
                        mc.seekTo(abStart)
                    }
                } else {
                    return@launch
                }
                delay(500)
            }
        }
    }

    private fun extractAndPlay(
        videoId: String, title: String, channel: String, thumb: String, startPosMs: Long = 0L
    ) {
        currentVideoId = videoId
        currentTitle = title
        currentChannel = channel
        currentThumb = thumb
        runOnUiThread { updateUI() }
        loadAudio(videoId, isInitial = false)
    }

    override fun onDestroy() {
        bufferingWatchJob?.cancel()
        bufferingWatchJob = null
        bufferingStartMs = 0L
        stopChapterWatcher()
        try { skipReceiver?.let { unregisterReceiver(it) } } catch (_: Exception) {}
        try { unregisterReceiver(titleUpdateReceiver) } catch (_: Exception) {}
        positionSaveJob?.cancel()
        positionSaveJob = null
        chapterLoadJob?.cancel()
        chapterLoadJob = null
        nextSongsUpdateJob?.cancel()
        nextSongsUpdateJob = null
        uiSyncJob?.cancel()
        uiSyncJob = null
        super.onDestroy()
        // ★ audio_diag.log → Download/MyPlayer 복사 (크래시 진단용, 임시)
        bgScope.launch {
            try {
                copyDiagToDownload()
            } catch (e: Exception) {
                android.util.Log.e("AudioPlayer", "copyDiag err", e)
            }
        }
        // ★★★ 서비스로 다음 곡 관리 복귀
        PlaybackService.autoNextDisabled = false
        PlaybackService.nextTrackHandler = null
        stopAnimation()
        updateJob?.cancel()
        // bgScope.cancel()  // Application 스코프는 취소 X
        try { LoudnessManager.release() } catch (_: Exception) {}

        try {
            val bgEnabled = pref?.getBoolean("keep_bg_playback", true) ?: true
            val serviceStopped = pref?.getBoolean("service_stopped", false) ?: false
            val isPlaying = mediaController?.isPlaying == true
            val playWhenReady = mediaController?.playWhenReady == true

            // ★ 서비스 정지 상태면 MediaController도 release
            if (serviceStopped) {
                diag("onDestroy: service_stopped=true → MediaController release")
                releaseWakeLock()
                MediaController.releaseFuture(controllerFuture)
            } else if (bgEnabled) {
                diag("onDestroy: 백그라운드 ON → MediaController 유지 (isPlaying=$isPlaying, playWhenReady=$playWhenReady)")
                try { acquireWakeLock() } catch (_: Exception) {}
            } else {
                releaseWakeLock()
                MediaController.releaseFuture(controllerFuture)
                diag("onDestroy: 백그라운드 OFF → release")
            }
        } catch (e: Exception) {
            try { MediaController.releaseFuture(controllerFuture) } catch (_: Exception) {}
        }
    }

    private fun copyDiagToDownload() {
        try {
            val src = java.io.File(filesDir, "audio_diag.log")
            if (!src.exists()) {
                android.util.Log.d("AudioPlayer", "audio_diag.log 없음")
                return
            }
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, "audio_diag.log")
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, "text/plain")
                    put(android.provider.MediaStore.Downloads.RELATIVE_PATH,
                        android.os.Environment.DIRECTORY_DOWNLOADS + "/MyPlayer")
                }
                val coll = android.provider.MediaStore.Downloads.getContentUri(
                    android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY)
                try {
                    contentResolver.delete(coll,
                        "${android.provider.MediaStore.Downloads.DISPLAY_NAME}=?",
                        arrayOf("audio_diag.log"))
                } catch (_: Exception) {}
                val uri = contentResolver.insert(coll, values) ?: return
                contentResolver.openOutputStream(uri)?.use { out ->
                    src.inputStream().use { it.copyTo(out) }
                }
            } else {
                @Suppress("DEPRECATION")
                val dir = java.io.File(
                    android.os.Environment.getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOWNLOADS), "MyPlayer")
                dir.mkdirs()
                src.copyTo(java.io.File(dir, "audio_diag.log"), overwrite = true)
            }
            android.util.Log.d("AudioPlayer", "audio_diag.log → Download/MyPlayer 복사 완료")
        } catch (e: Exception) {
            android.util.Log.e("AudioPlayer", "copyDiagToDownload err", e)
        }
    }

}
