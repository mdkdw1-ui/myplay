package com.example.myplayer

import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.launch

class MyPlaylistsActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_my_playlists)

        // ★ 우측 상단 "가져오기" 버튼 or 헤더 롱프레스
        try {
            findViewById<View>(R.id.btnImport)?.setOnClickListener {
                startActivity(android.content.Intent(this, PlaylistImportActivity::class.java))
            }
        } catch (_: Exception) {}

        val recycler = findViewById<RecyclerView>(R.id.recycler)
        val emptyBox = findViewById<View>(R.id.emptyBox)

        val adapter = Adapter(
            onClick = { pl ->
                startActivity(Intent(this, PlaylistDetailActivity::class.java).apply {
                    putExtra("PLAYLIST_ID", pl.id)
                    putExtra("PLAYLIST_NAME", pl.name)
                })
            },
            onDelete = { pl -> confirmDelete(pl) },
            onShare = { pl -> sharePlaylist(pl) },
            onCopyLinks = { pl -> copyPlaylistLinks(pl) }
        )
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        lifecycleScope.launch {
            HistoryDatabase.get(applicationContext).savedPlaylistDao()
                .getAllPlaylists().collect { list ->
                    adapter.submit(list)
                    emptyBox.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
                    recycler.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
                }
        }
    }

    /** v1.985: 플레이리스트를 제목·링크 글로 만들어 공유합니다. */
    private fun sharePlaylist(pl: SavedPlaylistEntity) {
        lifecycleScope.launch {
            val items = HistoryDatabase.get(applicationContext).savedPlaylistDao().getItems(pl.id)
            val body = PlaylistShare.formatText(
                pl.name,
                items.map { PlaylistShare.Track(it.title, it.videoId) }
            )
            val send = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, pl.name)
                putExtra(Intent.EXTRA_TEXT, body)
            }
            try {
                startActivity(Intent.createChooser(send, "플레이리스트 공유"))
            } catch (_: Exception) {
                Toast.makeText(this@MyPlaylistsActivity, "공유할 앱이 없습니다", Toast.LENGTH_SHORT).show()
            }
        }
    }

    /** v1.985: 플레이리스트의 유튜브 링크만 한 줄에 하나씩 클립보드에 복사합니다. */
    private fun copyPlaylistLinks(pl: SavedPlaylistEntity) {
        lifecycleScope.launch {
            val items = HistoryDatabase.get(applicationContext).savedPlaylistDao().getItems(pl.id)
            val links = PlaylistShare.linksOnly(items.map { PlaylistShare.Track(it.title, it.videoId) })
            if (links.isEmpty()) {
                Toast.makeText(this@MyPlaylistsActivity, "복사할 링크가 없습니다", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val clipboard = getSystemService(android.content.ClipboardManager::class.java)
            clipboard?.setPrimaryClip(
                android.content.ClipData.newPlainText("플레이리스트 링크", links)
            )
            Toast.makeText(
                this@MyPlaylistsActivity,
                "링크 ${links.lines().size}개를 복사했습니다",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private fun confirmDelete(pl: SavedPlaylistEntity) {
        AlertDialog.Builder(this)
            .setTitle(pl.name)
            .setMessage("삭제할까요?")
            .setPositiveButton("삭제") { _, _ ->
                lifecycleScope.launch {
                    val dao = HistoryDatabase.get(applicationContext).savedPlaylistDao()
                    dao.deleteItems(pl.id)
                    dao.deletePlaylist(pl.id)
                    Toast.makeText(this@MyPlaylistsActivity, "삭제됨", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("취소", null)
            .show()
    }

    class Adapter(
        val onClick: (SavedPlaylistEntity) -> Unit,
        val onDelete: (SavedPlaylistEntity) -> Unit,
        val onShare: (SavedPlaylistEntity) -> Unit = {},
        val onCopyLinks: (SavedPlaylistEntity) -> Unit = {}
    ) : RecyclerView.Adapter<Adapter.VH>() {
        private val items = mutableListOf<SavedPlaylistEntity>()

        fun submit(list: List<SavedPlaylistEntity>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context)
                .inflate(android.R.layout.simple_list_item_2, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val item = items[position]
            holder.tv1.text = "📂 ${item.name}"
            holder.tv1.setTextColor(0xFFF5F5F7.toInt())
            holder.tv1.textSize = 15f
            holder.tv2.text = "${item.itemCount}곡"
            holder.tv2.setTextColor(0xFF8E8E93.toInt())
            holder.tv2.textSize = 12f

            holder.itemView.setPadding(24, 32, 24, 32)
            holder.itemView.setOnClickListener { onClick(item) }
            holder.itemView.setOnLongClickListener {
                AlertDialog.Builder(holder.itemView.context)
                    .setTitle(item.name)
                    // v1.985: 길게 누르면 공유·링크 복사도 할 수 있습니다.
                    .setItems(arrayOf("📤 공유", "🔗 링크 복사", "🗑 삭제")) { _, which ->
                        when (which) {
                            0 -> onShare(item)
                            1 -> onCopyLinks(item)
                            2 -> onDelete(item)
                        }
                    }
                    .show()
                true
            }
        }

        override fun getItemCount() = items.size

        class VH(v: View) : RecyclerView.ViewHolder(v) {
            val tv1: TextView = v.findViewById(android.R.id.text1)
            val tv2: TextView = v.findViewById(android.R.id.text2)
        }
    }
}
