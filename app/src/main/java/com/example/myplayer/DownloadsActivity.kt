package com.example.myplayer

import android.app.AlertDialog
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.View
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class DownloadsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_downloads)

        val recycler = findViewById<RecyclerView>(R.id.recycler)
        val emptyBox = findViewById<View>(R.id.emptyBox)

        val adapter = DownloadsAdapter(
            onClick = { item -> playLocal(item) },
            onDelete = { item -> confirmDelete(item) },
            onExport = { item -> exportToDownload(item) }
        )
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        // ★ Download 폴더에서 가져오기
        findViewById<View>(R.id.btnImportDownload)?.setOnClickListener {
            importFromPublic()
        }

        lifecycleScope.launch {
            HistoryDatabase.get(applicationContext).downloadDao().getAll().collect { list ->
                launch(Dispatchers.IO) { ThumbnailHelper.healDownloads(applicationContext, list) }
                adapter.submit(list)
                emptyBox.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                recycler.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
            }
        }
    }


    private fun importFromPublic() {
        lifecycleScope.launch {
            val dao = HistoryDatabase.get(applicationContext).downloadDao()
            val existing = withContext(Dispatchers.IO) {
                try {
                    dao.getAllOnce().map { it.videoId }.toSet()
                } catch (e: Exception) { emptySet<String>() }
            }

            val progress = android.app.ProgressDialog(this@DownloadsActivity).apply {
                setTitle("가져오는 중")
                setMessage("Download/MyPlayer 폴더 스캔...")
                setCancelable(false)
                show()
            }

            val result = withContext(Dispatchers.IO) {
                AppDownloader.importFromPublicDownload(applicationContext, existing)
            }

            progress.dismiss()

            // DB insert
            withContext(Dispatchers.IO) {
                for (e in result.items) {
                    try {
                        val fixed = e.copy(thumbnail = ThumbnailHelper.resolveForSave(e.thumbnail, e.videoId))
                        dao.insert(fixed)
                        // 유튜브 메타 조회 시도
                        try {
                            val v = YouTubeStream.extract(e.videoId)
                            if (v.title.isNotBlank()) {
                                dao.insert(fixed.copy(
                                    title = v.title,
                                    channel = v.channelName,
                                    thumbnail = ThumbnailHelper.resolveForSave(fixed.thumbnail, e.videoId)
                                ))
                            }
                        } catch (_: Exception) {}
                    } catch (_: Exception) {}
                }
            }

            android.widget.Toast.makeText(
                this@DownloadsActivity,
                "가져옴: ${result.imported} · 스킵: ${result.skipped} · 실패: ${result.failed}",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun exportToDownload(item: DownloadEntity) {
        try {
            val src = java.io.File(item.filePath)
            if (!src.exists()) {
                android.widget.Toast.makeText(this, "파일 없음", android.widget.Toast.LENGTH_SHORT).show()
                return
            }

            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.Q) {
                // ★ MediaStore.Downloads 컬렉션 (Download 폴더 전용)
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Downloads.DISPLAY_NAME, src.name)
                    put(android.provider.MediaStore.Downloads.MIME_TYPE, if (item.isAudioOnly || src.name.endsWith(".m4a", ignoreCase = true)) "audio/mp4" else "video/mp4")
                    put(android.provider.MediaStore.Downloads.RELATIVE_PATH,
                        android.os.Environment.DIRECTORY_DOWNLOADS + "/MyPlayer")
                    put(android.provider.MediaStore.Downloads.IS_PENDING, 1)
                }
                val collection = android.provider.MediaStore.Downloads.getContentUri(
                    android.provider.MediaStore.VOLUME_EXTERNAL_PRIMARY
                )
                val uri = contentResolver.insert(collection, values)
                    ?: throw Exception("insert null")

                contentResolver.openOutputStream(uri)?.use { out ->
                    src.inputStream().use { it.copyTo(out) }
                } ?: throw Exception("openOutputStream null")

                values.clear()
                values.put(android.provider.MediaStore.Downloads.IS_PENDING, 0)
                contentResolver.update(uri, values, null, null)

                android.widget.Toast.makeText(
                    this,
                    "내보냄: Download/MyPlayer/${src.name}",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            } else {
                @Suppress("DEPRECATION")
                val dir = java.io.File(
                    android.os.Environment.getExternalStoragePublicDirectory(
                        android.os.Environment.DIRECTORY_DOWNLOADS
                    ), "MyPlayer"
                )
                dir.mkdirs()
                val dst = java.io.File(dir, src.name)
                src.copyTo(dst, overwrite = true)
                android.widget.Toast.makeText(
                    this,
                    "내보냄: ${dst.absolutePath}",
                    android.widget.Toast.LENGTH_LONG
                ).show()
            }
        } catch (e: Exception) {
            android.widget.Toast.makeText(
                this,
                "실패: ${e.message}",
                android.widget.Toast.LENGTH_LONG
            ).show()
        }
    }



    private fun playLocal(item: DownloadEntity) {
        val f = File(item.filePath)
        if (!f.exists()) {
            android.widget.Toast.makeText(this, "파일이 없습니다", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        // ★ 음악만이면 AudioPlayerActivity로
        if (item.isAudioOnly) {
            // ★★★ 다운로드 전체를 QueueManager에 추가 (로컬 방식)
            lifecycleScope.launch {
                try {
                    val dao = HistoryDatabase.get(applicationContext).downloadDao()
                    val allDownloads = withContext(Dispatchers.IO) {
                        dao.getAllOnce().filter { it.isAudioOnly && File(it.filePath).exists() }
                    }
                    // ★ 클릭한 곡부터 순서대로
                    val startIdx = allDownloads.indexOfFirst { it.videoId == item.videoId }
                        .coerceAtLeast(0)
                    val orderedList = allDownloads.drop(startIdx) + allDownloads.take(startIdx)

                    QueueManager.clear(this@DownloadsActivity)
                    for (d in orderedList) {
                        QueueManager.addLocalDownload(this@DownloadsActivity, d)
                    }
                    QueueManager.setCurrent(this@DownloadsActivity, "local:download:${item.videoId}")

                    withContext(Dispatchers.Main) {
                        val intent = Intent(this@DownloadsActivity, AudioPlayerActivity::class.java).apply {
                            putExtra("VIDEO_ID", "local:download:${item.videoId}")
                            putExtra("FILE_URI", Uri.fromFile(f).toString())
                            putExtra("VIDEO_TITLE", item.title)
                            putExtra("VIDEO_CHANNEL", item.channel)
                            putExtra("VIDEO_THUMB", ThumbnailHelper.resolveForSave(item.thumbnail, item.videoId))
                            putExtra("FROM_PLAYLIST", true)
                            putExtra("LOCAL_MODE", true)
                            putExtra("PLAY_DOWNLOAD_QUEUE", true)  // ★ 다운로드 큐 모드
                        }
                        startActivity(intent)
                    }
                } catch (e: Exception) {
                    android.widget.Toast.makeText(this@DownloadsActivity,
                        "재생 실패: ${e.message}", android.widget.Toast.LENGTH_LONG).show()
                }
            }
        } else {
            val intent = Intent(this, PlayerActivity::class.java).apply {
                putExtra("VIDEO_URI", Uri.fromFile(f).toString())
                putExtra("VIDEO_TITLE", item.title)
                putExtra("VIDEO_CHANNEL", item.channel)
                putExtra("VIDEO_THUMB", ThumbnailHelper.resolveForSave(item.thumbnail, item.videoId))
            }
            startActivity(intent)
        }
    }

    private fun confirmDelete(item: DownloadEntity) {
        AlertDialog.Builder(this)
            .setTitle("삭제")
            .setMessage("\"${item.title}\" 을(를) 삭제할까요?")
            .setPositiveButton("삭제") { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        try {
                            val f = File(item.filePath)
                            if (f.exists()) f.delete()
                            HistoryDatabase.get(applicationContext).downloadDao().delete(item.videoId)
                        } catch (e: Exception) { }
                    }
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }
}
