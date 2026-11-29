package com.wusper.music

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import androidx.recyclerview.widget.LinearLayoutManager
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.MoreExecutors
import com.wusper.music.databinding.ActivityMainBinding
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var repo: MusicRepository
    private lateinit var adapter: TrackAdapter

    private val uiScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val progressHandler = Handler(Looper.getMainLooper())

    private var controllerFuture: ListenableFuture<MediaController>? = null
    private var controller: MediaController? = null

    private val allTracks = mutableListOf<Track>()
    private val importedTracks = mutableListOf<Track>()
    private var favoriteIds = mutableSetOf<String>()

    private var showingFavoritesOnly = false
    private var searchQuery = ""
    private var isUserSeeking = false

    private val speeds = floatArrayOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f)
    private var speedIndex = 0

    private val sleepMinutes = intArrayOf(0, 15, 30, 60)
    private var sleepIndex = 0
    private var sleepEndAtMs = 0L

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { loadDeviceTracks() }

    private val openDocumentsLauncher = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNullOrEmpty()) return@registerForActivityResult
        uiScope.launch {
            for (uri in uris) {
                try {
                    contentResolver.takePersistableUriPermission(
                        uri,
                        Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                } catch (_: Exception) {}
                val track = repo.resolveDocumentUri(uri)
                if (importedTracks.none { it.id == track.id } && allTracks.none { it.id == track.id }) {
                    importedTracks.add(0, track)
                }
            }
            refreshDisplayedTracks()
            Toast.makeText(this@MainActivity, "已匯入 ${uris.size} 首音訊", Toast.LENGTH_SHORT).show()
        }
    }

    private val progressRunnable = object : Runnable {
        override fun run() {
            updateProgressUi()
            checkSleepTimer()
            progressHandler.postDelayed(this, 500L)
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updatePlayPauseIcon(isPlaying)
        }

        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            updateNowPlayingFromController()
            refreshDisplayedTracks()
        }

        override fun onPlaybackStateChanged(playbackState: Int) {
            updateNowPlayingFromController()
        }

        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            binding.btnShuffle.isSelected = shuffleModeEnabled
        }

        override fun onRepeatModeChanged(repeatMode: Int) {
            updateRepeatUi(repeatMode)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        repo = MusicRepository(this)
        AppCompatDelegate.setDefaultNightMode(
            if (repo.isLightTheme()) AppCompatDelegate.MODE_NIGHT_NO
            else AppCompatDelegate.MODE_NIGHT_YES
        )

        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        favoriteIds = repo.getFavoriteIds()
        setupRecycler()
        setupControls()
        requestAudioPermissionAndScan()
    }

    override fun onStart() {
        super.onStart()
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync()
        controllerFuture?.addListener({
            controller = controllerFuture?.get()
            controller?.addListener(playerListener)
            updateNowPlayingFromController()
            updatePlayPauseIcon(controller?.isPlaying == true)
            binding.btnShuffle.isSelected = controller?.shuffleModeEnabled == true
            updateRepeatUi(controller?.repeatMode ?: Player.REPEAT_MODE_ALL)
        }, MoreExecutors.directExecutor())
        progressHandler.post(progressRunnable)
    }

    override fun onStop() {
        progressHandler.removeCallbacks(progressRunnable)
        controller?.removeListener(playerListener)
        controllerFuture?.let { MediaController.releaseFuture(it) }
        controllerFuture = null
        controller = null
        super.onStop()
    }

    override fun onDestroy() {
        uiScope.cancel()
        super.onDestroy()
    }

    private fun setupRecycler() {
        adapter = TrackAdapter(
            onTrackClick = { track -> playTrack(track) },
            onFavoriteClick = { track -> toggleFavorite(track.id) }
        )
        binding.rvTracks.layoutManager = LinearLayoutManager(this)
        binding.rvTracks.adapter = adapter
    }

    private fun setupControls() {
        binding.btnImport.setOnClickListener {
            openDocumentsLauncher.launch(arrayOf("audio/*"))
        }

        binding.btnScan.setOnClickListener {
            requestAudioPermissionAndScan()
        }

        binding.btnTheme.setOnClickListener {
            val nextLight = !repo.isLightTheme()
            repo.setLightTheme(nextLight)
            AppCompatDelegate.setDefaultNightMode(
                if (nextLight) AppCompatDelegate.MODE_NIGHT_NO
                else AppCompatDelegate.MODE_NIGHT_YES
            )
        }

        binding.tabAll.isSelected = true
        binding.tabAll.setOnClickListener {
            showingFavoritesOnly = false
            binding.tabAll.isSelected = true
            binding.tabFavorites.isSelected = false
            refreshDisplayedTracks()
        }

        binding.tabFavorites.setOnClickListener {
            showingFavoritesOnly = true
            binding.tabAll.isSelected = false
            binding.tabFavorites.isSelected = true
            refreshDisplayedTracks()
        }

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim().orEmpty()
                refreshDisplayedTracks()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        binding.btnPlayPause.setOnClickListener {
            val c = controller ?: return@setOnClickListener
            if (c.mediaItemCount == 0) {
                val first = getFilteredTracks().firstOrNull()
                if (first != null) playTrack(first)
                else Toast.makeText(this, "請先掃描或匯入音訊檔案", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            if (c.isPlaying) c.pause() else c.play()
        }

        binding.btnPrev.setOnClickListener {
            val c = controller ?: return@setOnClickListener
            if (c.currentPosition > 3000L) c.seekTo(0L) else c.seekToPreviousMediaItem()
        }

        binding.btnNext.setOnClickListener {
            controller?.seekToNextMediaItem()
        }

        binding.btnShuffle.setOnClickListener {
            val c = controller ?: return@setOnClickListener
            c.shuffleModeEnabled = !c.shuffleModeEnabled
        }

        binding.btnRepeat.setOnClickListener {
            val c = controller ?: return@setOnClickListener
            c.repeatMode = when (c.repeatMode) {
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_OFF
                else -> Player.REPEAT_MODE_ALL
            }
        }

        binding.btnSpeed.setOnClickListener {
            speedIndex = (speedIndex + 1) % speeds.size
            val spd = speeds[speedIndex]
            controller?.setPlaybackSpeed(spd)
            binding.btnSpeed.text = String.format("%.2g×", spd)
            binding.btnSpeed.isSelected = spd != 1.0f
        }

        binding.btnTimer.setOnClickListener {
            sleepIndex = (sleepIndex + 1) % sleepMinutes.size
            val mins = sleepMinutes[sleepIndex]
            if (mins == 0) {
                sleepEndAtMs = 0L
                binding.btnTimer.text = "定時"
                binding.btnTimer.isSelected = false
                Toast.makeText(this, "已取消睡眠定時", Toast.LENGTH_SHORT).show()
            } else {
                sleepEndAtMs = System.currentTimeMillis() + mins * 60_000L
                binding.btnTimer.text = "${mins}m"
                binding.btnTimer.isSelected = true
                Toast.makeText(this, "將於 $mins 分鐘後自動暫停", Toast.LENGTH_SHORT).show()
            }
        }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = controller?.duration?.takeIf { it > 0L } ?: 0L
                    binding.tvCurrentTime.text = formatTime((progress / 1000.0 * dur).toLong())
                }
            }

            override fun onStartTrackingTouch(sb: SeekBar?) {
                isUserSeeking = true
            }

            override fun onStopTrackingTouch(sb: SeekBar?) {
                val dur = controller?.duration?.takeIf { it > 0L } ?: 0L
                val target = ((sb?.progress ?: 0) / 1000.0 * dur).toLong()
                controller?.seekTo(target)
                isUserSeeking = false
            }
        })
    }

    private fun requestAudioPermissionAndScan() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_MEDIA_AUDIO)
            }
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.POST_NOTIFICATIONS)
            }
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) {
                needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        }

        if (needed.isNotEmpty()) {
            permissionLauncher.launch(needed.toTypedArray())
        } else {
            loadDeviceTracks()
        }
    }

    private fun loadDeviceTracks() {
        uiScope.launch {
            val scanned = repo.scanDeviceAudio()
            allTracks.clear()
            allTracks.addAll(scanned)
            refreshDisplayedTracks()
        }
    }

    private fun getCombinedTracks(): List<Track> {
        val map = LinkedHashMap<String, Track>()
        for (t in importedTracks) map[t.id] = t
        for (t in allTracks) map.putIfAbsent(t.id, t)
        return map.values.toList()
    }

    private fun getFilteredTracks(): List<Track> {
        var list = getCombinedTracks()
        if (showingFavoritesOnly) {
            list = list.filter { favoriteIds.contains(it.id) }
        }
        if (searchQuery.isNotEmpty()) {
            val q = searchQuery.lowercase()
            list = list.filter {
                it.title.lowercase().contains(q) ||
                    it.artist.lowercase().contains(q) ||
                    it.format.lowercase().contains(q)
            }
        }
        return list
    }

    private fun refreshDisplayedTracks() {
        val filtered = getFilteredTracks()
        val activeId = controller?.currentMediaItem?.mediaId
        adapter.submit(filtered, activeId, favoriteIds)
        binding.tvEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        binding.tabAll.text = "全部 (${getCombinedTracks().size})"
        binding.tabFavorites.text = "最愛 (${favoriteIds.size})"
    }

    private fun toggleFavorite(id: String) {
        if (favoriteIds.contains(id)) favoriteIds.remove(id) else favoriteIds.add(id)
        repo.saveFavoriteIds(favoriteIds)
        refreshDisplayedTracks()
    }

    private fun playTrack(target: Track) {
        val c = controller ?: return
        val playlist = getFilteredTracks().ifEmpty { listOf(target) }
        val startIndex = playlist.indexOfFirst { it.id == target.id }.coerceAtLeast(0)

        val mediaItems = playlist.map { t ->
            MediaItem.Builder()
                .setMediaId(t.id)
                .setUri(t.uri)
                .setMediaMetadata(
                    MediaMetadata.Builder()
                        .setTitle(t.title)
                        .setArtist(t.artist)
                        .build()
                )
                .build()
        }

        c.setMediaItems(mediaItems, startIndex, 0L)
        c.repeatMode = if (c.repeatMode == Player.REPEAT_MODE_OFF) Player.REPEAT_MODE_ALL else c.repeatMode
        c.prepare()
        c.play()
        updateNowPlayingFromController()
        refreshDisplayedTracks()
    }

    private fun updateNowPlayingFromController() {
        val item = controller?.currentMediaItem
        if (item == null) {
            binding.tvNowTitle.text = "尚未播放曲目"
            binding.tvNowArtist.text = "點選曲目或匯入音訊即可開始"
            return
        }
        binding.tvNowTitle.text = item.mediaMetadata.title ?: "未命名曲目"
        binding.tvNowArtist.text = item.mediaMetadata.artist ?: "未知演出者"
    }

    private fun updatePlayPauseIcon(isPlaying: Boolean) {
        binding.btnPlayPause.setImageResource(
            if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        )
    }

    private fun updateRepeatUi(mode: Int) {
        binding.btnRepeat.isSelected = mode != Player.REPEAT_MODE_OFF
        binding.btnRepeat.setImageResource(
            if (mode == Player.REPEAT_MODE_ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat
        )
    }

    private fun updateProgressUi() {
        val c = controller ?: return
        if (isUserSeeking) return
        val dur = c.duration
        val pos = c.currentPosition.coerceAtLeast(0L)
        if (dur > 0L) {
            binding.seekBar.progress = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
            binding.tvCurrentTime.text = formatTime(pos)
            binding.tvTotalTime.text = formatTime(dur)
        } else {
            binding.seekBar.progress = 0
            binding.tvCurrentTime.text = "0:00"
            binding.tvTotalTime.text = "0:00"
        }
    }

    private fun checkSleepTimer() {
        if (sleepEndAtMs == 0L) return
        val rem = sleepEndAtMs - System.currentTimeMillis()
        if (rem <= 0L) {
            sleepEndAtMs = 0L
            sleepIndex = 0
            binding.btnTimer.text = "定時"
            binding.btnTimer.isSelected = false
            controller?.pause()
            Toast.makeText(this, "睡眠定時結束，已自動暫停", Toast.LENGTH_SHORT).show()
        } else {
            val minsLeft = ((rem + 59_999L) / 60_000L).toInt()
            binding.btnTimer.text = "${minsLeft}m"
        }
    }

    private fun formatTime(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        return String.format("%d:%02d", sec / 60, sec % 60)
    }
}
