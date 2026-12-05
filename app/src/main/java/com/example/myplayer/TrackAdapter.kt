package com.example.myplayer

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import com.bumptech.glide.Glide

/**
 * 재생목록 화면 전용 컴팩트 리스트 어댑터.
 * 작은 썸네일 + 제목 위주(2줄) + 채널/길이 보조 표시.
 */
class TrackAdapter(
    private val onClick: (VideoItem) -> Unit
) : RecyclerView.Adapter<TrackAdapter.VH>() {

    private val items = mutableListOf<VideoItem>()

    fun submit(list: List<VideoItem>) {
        items.clear()
        items.addAll(list)
        notifyDataSetChanged()
    }

    fun append(list: List<VideoItem>) {
        if (list.isEmpty()) return
        val start = items.size
        items.addAll(list)
        notifyItemRangeInserted(start, list.size)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context)
            .inflate(R.layout.item_track, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val item = items[position]
        holder.title.text = item.title

        val sub = buildString {
            if (item.channel.isNotBlank()) append(item.channel)
            if (item.viewCount.isNotBlank()) {
                if (isNotEmpty()) append(" · ")
                append(item.viewCount)
            }
        }
        holder.sub.text = sub
        holder.sub.visibility = if (sub.isBlank()) View.GONE else View.VISIBLE

        holder.duration.text = item.duration
        holder.duration.visibility = if (item.duration.isBlank()) View.GONE else View.VISIBLE

        Glide.with(holder.thumb)
            .load(item.thumbnail)
            .placeholder(R.color.bg_elevated)
            .error(R.color.bg_elevated)
            .into(holder.thumb)

        holder.itemView.setOnClickListener { onClick(item) }
    }

    override fun getItemCount() = items.size

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val thumb: ImageView = v.findViewById(R.id.thumb)
        val title: TextView = v.findViewById(R.id.title)
        val sub: TextView = v.findViewById(R.id.sub)
        val duration: TextView = v.findViewById(R.id.duration)
    }
}
