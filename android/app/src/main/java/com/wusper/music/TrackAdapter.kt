package com.wusper.music

import android.graphics.Bitmap
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.wusper.music.databinding.ItemTrackBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch

class TrackAdapter(
    private val scope: CoroutineScope,
    private val thumbLoader: suspend (Track) -> Bitmap?,
    private val thumbPeek: (String) -> Bitmap?,
    private val onTrackClick: (Track) -> Unit,
    private val onTrackLongClick: (Track) -> Unit,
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
            root.tag = track.id
            tvTitle.text = track.title
            val badge = track.qualityBadge()
            if (badge.isNotBlank()) {
                tvQualityChip.text = badge
                tvQualityChip.visibility = View.VISIBLE
            } else {
                tvQualityChip.visibility = View.GONE
            }
            val spec = track.specLine()
            tvArtist.text = listOf(spec, track.artist).filter { it.isNotBlank() }.joinToString(" · ")
            tvDuration.text = formatDuration(track.durationMs)

            ivPlayingBadge.visibility = if (isActive) View.VISIBLE else View.GONE
            btnRowFav.setImageResource(if (isFav) R.drawable.ic_heart_filled else R.drawable.ic_heart)

            // Instant cached thumbnail or async load without flicker
            val cached = thumbPeek(track.id)
            if (cached != null) {
                ivThumb.setImageBitmap(cached)
                ivThumb.visibility = View.VISIBLE
                ivLeading.visibility = View.GONE
            } else {
                ivThumb.setImageDrawable(null)
                ivThumb.visibility = View.GONE
                ivLeading.visibility = View.VISIBLE
                scope.launch {
                    val bmp = thumbLoader(track)
                    if (root.tag == track.id && bmp != null) {
                        ivThumb.setImageBitmap(bmp)
                        ivThumb.visibility = View.VISIBLE
                        ivLeading.visibility = View.GONE
                    }
                }
            }

            root.isSelected = isActive
            root.setOnClickListener { onTrackClick(track) }
            root.setOnLongClickListener {
                onTrackLongClick(track)
                true
            }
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
