package com.wusper.music

import android.view.LayoutInflater
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.wusper.music.databinding.ItemTrackBinding

class TrackAdapter(
    private val onTrackClick: (Track) -> Unit,
    private val onFavoriteClick: (Track) -> Unit,
    private val onPlaylistClick: (Track) -> Unit
) : RecyclerView.Adapter<TrackAdapter.VH>() {

    private var items: List<Track> = emptyList()
    private var currentTrackId: String? = null
    private var favorites: Set<String> = emptySet()

    fun submit(newItems: List<Track>, activeId: String?, favIds: Set<String>) {
        items = newItems
        currentTrackId = activeId
        favorites = favIds
        notifyDataSetChanged()
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemTrackBinding.inflate(LayoutInflater.from(parent.context), parent, false)
        return VH(binding)
    }

    override fun getItemCount(): Int = items.size

    override fun onBindViewHolder(holder: VH, position: Int) {
        val track = items[position]
        val isActive = track.id == currentTrackId
        val isFav = favorites.contains(track.id)

        with(holder.binding) {
            tvTitle.text = track.title
            val badge = track.qualityBadge()
            val spec = track.specLine()
            tvArtist.text = listOf(badge, spec, track.artist).filter { it.isNotBlank() }.joinToString(" · ")
            tvDuration.text = formatDuration(track.durationMs)

            ivLeading.setImageResource(if (isActive) R.drawable.ic_equalizer else R.drawable.ic_music)
            btnRowFav.setImageResource(if (isFav) R.drawable.ic_heart_filled else R.drawable.ic_heart)

            root.isSelected = isActive
            root.setOnClickListener { onTrackClick(track) }
            btnRowFav.setOnClickListener { onFavoriteClick(track) }
            btnRowPlaylist.setOnClickListener { onPlaylistClick(track) }
        }
    }

    private fun formatDuration(ms: Long): String {
        if (ms <= 0L) return "--:--"
        val totalSec = ms / 1000
        return String.format("%d:%02d", totalSec / 60, totalSec % 60)
    }

    class VH(val binding: ItemTrackBinding) : RecyclerView.ViewHolder(binding.root)
}
