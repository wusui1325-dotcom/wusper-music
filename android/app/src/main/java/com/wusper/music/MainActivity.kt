package com.wusper.music

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.LayoutInflater
import android.view.View
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.Tracks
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
    private var playlists = mutableListOf<Playlist>()
    private var activePlaylistId: String = MusicRepository.FAVORITES_PLAYLIST_ID

    private var currentTab = 0 // 0 = all, 1 = favorites, 2 = playlists
    private var sortMode = 0 // 0 = newest, 1 = title, 2 = artist, 3 = duration, 4 = quality
    private val sortLabels = arrayOf("最新", "最近播放", "最常播放", "名稱", "演出者", "時長", "音質")
    private var activeLyricsDialogUpdater: (() -> Unit)? = null
    private var pendingLrcTrackId: String? = null
    private var searchQuery = ""
    private var qualityFilterMode = 0 // 0=all, 1=lossless/hires, 2=dolby
    private var isUserSeeking = false
    private var isFullPlayerOpen = false
    private var isVisualizerMode = false
    private var hasLoadedArtwork = false
    private var lastArtTrackId: String? = null
    private var currentBitrateHudText = ""

    private val speeds = floatArrayOf(1.0f, 1.25f, 1.5f, 2.0f, 0.75f)
    private var speedIndex = 0

    private val sleepMinutes = intArrayOf(0, 15, 30, 60)
    private var sleepIndex = 0
    private var sleepEndAtMs = 0L

    // A-B Loop state
    private var loopPointAMs: Long = -1L
    private var loopPointBMs: Long = -1L

    private val permissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { loadDeviceTracks() }

    private val openLrcLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        val tid = pendingLrcTrackId ?: return@registerForActivityResult
        if (uri == null) return@registerForActivityResult
        uiScope.launch {
            val raw = try {
                contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
            } catch (_: Exception) { null }
            if (!raw.isNullOrBlank()) {
                repo.saveLyrics(tid, raw)
                Toast.makeText(this@MainActivity, "已載入歌詞檔", Toast.LENGTH_SHORT).show()
                showLyricsDialog()
            } else {
                Toast.makeText(this@MainActivity, "無法讀取歌詞檔案", Toast.LENGTH_SHORT).show()
            }
        }
    }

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
            renderPlaylistBar()
            Toast.makeText(this@MainActivity, "已匯入 ${uris.size} 首音訊", Toast.LENGTH_SHORT).show()
        }
    }

    private var isActivityStarted = false

    private fun shouldRunProgressLoop(): Boolean {
        if (!isActivityStarted) return false
        return (controller?.isPlaying == true) || sleepEndAtMs > 0L || activeLyricsDialogUpdater != null
    }

    private fun syncProgressLoop() {
        progressHandler.removeCallbacks(progressRunnable)
        if (shouldRunProgressLoop()) {
            progressHandler.post(progressRunnable)
        }
    }

    private val progressRunnable = object : Runnable {
        override fun run() {
            if (!shouldRunProgressLoop()) return
            updateProgressUi()
            checkAbLoop()
            checkSleepTimer()
            updateQualityDisplay()
            activeLyricsDialogUpdater?.invoke()
            syncProgressLoop()
            val delayMs = if (activeLyricsDialogUpdater != null || (loopPointAMs >= 0L && loopPointBMs > loopPointAMs)) {
                250L
            } else {
                500L
            }
            progressHandler.postDelayed(this, delayMs)
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updatePlayPauseIcons(isPlaying)
            updateQualityDisplay()
            syncProgressLoop()
        }
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
            clearAbLoop(silent = true)
            mediaItem?.mediaId?.let { repo.recordTrackPlay(it) }
            updateNowPlayingFromController()
            refreshDisplayedTracks()
        }
        override fun onTracksChanged(tracks: Tracks) { updateQualityDisplay() }
        override fun onPlaybackStateChanged(playbackState: Int) {
            updateNowPlayingFromController()
            updateQualityDisplay()
        }
        override fun onShuffleModeEnabledChanged(shuffleModeEnabled: Boolean) {
            binding.btnFullShuffle.isSelected = shuffleModeEnabled
        }
        override fun onRepeatModeChanged(repeatMode: Int) { updateRepeatUi(repeatMode) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        repo = MusicRepository(this)
        applyNightMode(repo.getThemeMode())
        AudioEqEngine.loadPrefs(this)
        AudioVisualizerBus.loadParams(this)

        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)
        updateSystemBarContrast()

        favoriteIds = repo.getFavoriteIds()
        playlists = repo.getPlaylists()
        activePlaylistId = MusicRepository.FAVORITES_PLAYLIST_ID
        isVisualizerMode = repo.isVisualizerMode()
        sortMode = repo.getSortMode().coerceIn(0, sortLabels.lastIndex)

        binding.fullRippleVisualizer.isPlayingProvider = { controller?.isPlaying == true }
        binding.fullRippleVisualizer.bitrateTextProvider = { currentBitrateHudText }
        binding.fullAudioMeter.isPlayingProvider = { controller?.isPlaying == true }
        binding.tabletAudioMeter?.isPlayingProvider = { controller?.isPlaying == true }

        setupBackHandler()
        setupRecycler()
        setupControls()
        updateThemeIcon()
        updateEqButtonUi()
        updateSortButtonUi()
        applyStageModeUi()
        renderPlaylistBar()
        requestAudioPermissionAndScan()
    }

    private fun applyNightMode(mode: Int) {
        val delegateMode = when (mode) {
            MusicRepository.THEME_DARK -> AppCompatDelegate.MODE_NIGHT_YES
            MusicRepository.THEME_LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
            else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
        }
        AppCompatDelegate.setDefaultNightMode(delegateMode)
    }

    private fun updateSystemBarContrast() {
        val isDark = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
        val insets = WindowCompat.getInsetsController(window, window.decorView)
        insets.isAppearanceLightStatusBars = !isDark
        insets.isAppearanceLightNavigationBars = !isDark
    }

    private fun updateThemeIcon() {
        val res = when (repo.getThemeMode()) {
            MusicRepository.THEME_DARK -> R.drawable.ic_theme
            MusicRepository.THEME_LIGHT -> R.drawable.ic_theme_light
            else -> R.drawable.ic_theme_auto
        }
        binding.btnTheme.setImageResource(res)
    }

    private fun updateSortButtonUi() {
        binding.btnSort.text = sortLabels[sortMode]
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (isFullPlayerOpen) closeFullPlayer()
                else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    override fun onStart() {
        super.onStart()
        isActivityStarted = true
        val token = SessionToken(this, ComponentName(this, PlaybackService::class.java))
        controllerFuture = MediaController.Builder(this, token).buildAsync()
        controllerFuture?.addListener({
            controller = controllerFuture?.get()
            controller?.addListener(playerListener)
            updateNowPlayingFromController()
            updatePlayPauseIcons(controller?.isPlaying == true)
            binding.btnFullShuffle.isSelected = controller?.shuffleModeEnabled == true
            updateRepeatUi(controller?.repeatMode ?: Player.REPEAT_MODE_ALL)
            updateQualityDisplay()
            syncProgressLoop()
        }, MoreExecutors.directExecutor())
        syncProgressLoop()
        if (isFullPlayerOpen) {
            binding.fullAudioMeter.setMeterActive(true)
            binding.tabletAudioMeter?.setMeterActive(false)
            if (isVisualizerMode) binding.fullRippleVisualizer.setVisualizerActive(true)
        } else {
            binding.tabletAudioMeter?.setMeterActive(true)
        }
    }

    override fun onStop() {
        isActivityStarted = false
        binding.fullRippleVisualizer.setVisualizerActive(false)
        binding.fullAudioMeter.setMeterActive(false)
        binding.tabletAudioMeter?.setMeterActive(false)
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
            scope = uiScope,
            thumbLoader = { track -> repo.loadThumbnail(track) },
            thumbPeek = { id -> repo.peekThumbnail(id) },
            onTrackClick = { track -> playTrack(track) },
            onTrackLongClick = { track -> showTrackContextMenu(track) },
            onFavoriteClick = { track -> toggleFavorite(track.id) },
            onPlaylistClick = { track -> showPlaylistPickerDialog(track.id) }
        )
        binding.rvTracks.layoutManager = LinearLayoutManager(this)
        binding.rvTracks.adapter = adapter
    }

    private fun showTrackContextMenu(track: Track) {
        val isFav = favoriteIds.contains(track.id)
        val actions = arrayOf(
            "下一首播放 (Play Next)",
            "加入待播佇列尾端",
            "檢視 Media Info 專業資訊",
            "加入播放清單",
            if (isFav) "移出最愛" else "加入最愛"
        )
        AlertDialog.Builder(this)
            .setTitle(track.title)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> enqueueTrack(track, playNext = true)
                    1 -> enqueueTrack(track, playNext = false)
                    2 -> showMediaInfoDialog(track)
                    3 -> showPlaylistPickerDialog(track.id)
                    4 -> toggleFavorite(track.id)
                }
            }
            .show()
    }

    private fun enqueueTrack(track: Track, playNext: Boolean) {
        val c = controller ?: return
        val item = MediaItem.Builder()
            .setMediaId(track.id)
            .setUri(track.uri)
            .setMediaMetadata(
                MediaMetadata.Builder()
                    .setTitle(track.title)
                    .setArtist(track.artist)
                    .build()
            )
            .build()
        if (c.mediaItemCount == 0) {
            playTrack(track)
            return
        }
        if (playNext) {
            val targetIdx = (c.currentMediaItemIndex + 1).coerceAtMost(c.mediaItemCount)
            c.addMediaItem(targetIdx, item)
            Toast.makeText(this, "已排入下一首播放：${track.title}", Toast.LENGTH_SHORT).show()
        } else {
            c.addMediaItem(item)
            Toast.makeText(this, "已加入待播佇列：${track.title}", Toast.LENGTH_SHORT).show()
        }
    }

    private fun selectTab(tabIndex: Int) {
        currentTab = tabIndex
        binding.tabAll.isSelected = tabIndex == 0
        binding.tabFavorites.isSelected = tabIndex == 1
        binding.tabPlaylists.isSelected = tabIndex == 2
        renderPlaylistBar()
        refreshDisplayedTracks()
    }

    private fun setupControls() {
        binding.btnStats.setOnClickListener { showLibraryStatsDialog() }
        binding.btnImport.setOnClickListener { openDocumentsLauncher.launch(arrayOf("audio/*")) }
        binding.btnQualityFilter.setOnClickListener {
            qualityFilterMode = (qualityFilterMode + 1) % 3
            val labels = arrayOf("全音質", "無損 / HI-RES", "杜比 DOLBY")
            binding.btnQualityFilter.text = labels[qualityFilterMode]
            binding.btnQualityFilter.isSelected = qualityFilterMode != 0
            refreshDisplayedTracks()
        }
        binding.btnShuffleAll.setOnClickListener {
            val list = getFilteredTracks()
            if (list.isEmpty()) {
                Toast.makeText(this, "目前清單沒有可播放的曲目", Toast.LENGTH_SHORT).show()
            } else {
                val pick = list.random()
                playTrack(pick)
                controller?.shuffleModeEnabled = true
                Toast.makeText(this, "已隨機播放 (${list.size} 首)", Toast.LENGTH_SHORT).show()
            }
        }
        binding.btnScan.setOnClickListener { requestAudioPermissionAndScan() }
        binding.btnTheme.setOnClickListener {
            val next = (repo.getThemeMode() + 1) % 3
            repo.setThemeMode(next)
            val label = when (next) {
                MusicRepository.THEME_DARK -> "主題：純黑模式"
                MusicRepository.THEME_LIGHT -> "主題：純白模式"
                else -> "主題：自動跟隨系統"
            }
            Toast.makeText(this, label, Toast.LENGTH_SHORT).show()
            applyNightMode(next)
            updateThemeIcon()
        }

        binding.btnSort.setOnClickListener {
            sortMode = (sortMode + 1) % sortLabels.size
            repo.setSortMode(sortMode)
            updateSortButtonUi()
            refreshDisplayedTracks()
            Toast.makeText(this, "排序方式：${sortLabels[sortMode]}", Toast.LENGTH_SHORT).show()
        }

        binding.tabAll.isSelected = true
        binding.tabAll.setOnClickListener { selectTab(0) }
        binding.tabFavorites.setOnClickListener { selectTab(1) }
        binding.tabPlaylists.setOnClickListener { selectTab(2) }

        binding.btnNewPlaylist.setOnClickListener { showCreatePlaylistDialog(null) }
        binding.btnRenamePlaylist.setOnClickListener {
            val pl = getActiveCustomPlaylist() ?: return@setOnClickListener
            showRenamePlaylistDialog(pl)
        }
        binding.btnDeletePlaylist.setOnClickListener {
            val pl = getActiveCustomPlaylist() ?: return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("刪除播放清單")
                .setMessage("確定要刪除「${pl.name}」嗎？（不會刪除裝置內的音訊檔案）")
                .setPositiveButton("刪除") { _, _ ->
                    playlists.removeAll { it.id == pl.id }
                    activePlaylistId = MusicRepository.FAVORITES_PLAYLIST_ID
                    repo.savePlaylists(playlists)
                    renderPlaylistBar()
                    refreshDisplayedTracks()
                    Toast.makeText(this, "已刪除「${pl.name}」", Toast.LENGTH_SHORT).show()
                }
                .setNegativeButton("取消", null)
                .show()
        }

        binding.etSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString()?.trim().orEmpty()
                refreshDisplayedTracks()
            }
            override fun afterTextChanged(s: Editable?) {}
        })

        // Mini-Player actions
        binding.miniPlayerCard.setOnClickListener { openFullPlayer() }
        binding.btnExpandFull.setOnClickListener { openFullPlayer() }
        binding.btnMiniPrev?.setOnClickListener { controller?.seekToPreviousMediaItem() }
        binding.btnMiniPlayPause.setOnClickListener { togglePlayPause() }
        binding.btnMiniNext.setOnClickListener { controller?.seekToNextMediaItem() }

        // Full-Screen Player actions
        binding.btnCollapseFull.setOnClickListener { closeFullPlayer() }
        binding.btnFullLyrics.setOnClickListener { showLyricsDialog() }
        binding.btnFullMediaInfo.setOnClickListener { showMediaInfoDialog(null) }
        binding.btnFullEqTop.setOnClickListener { showEqDialog() }
        binding.btnFullEqChip.setOnClickListener { showEqDialog() }
        binding.btnToggleStageMode.setOnClickListener {
            isVisualizerMode = !isVisualizerMode
            repo.setVisualizerMode(isVisualizerMode)
            applyStageModeUi()
        }
        binding.btnVizStyle.setOnClickListener {
            val next = (AudioVisualizerBus.params.visualStyle + 1) % 4
            AudioVisualizerBus.params.visualStyle = next
            AudioVisualizerBus.saveParams(this)
            val names = arrayOf("波紋 Radial", "地平線頻譜 Horizon", "軌道示波 Orbital", "雙層示波 Waveform")
            Toast.makeText(this, "視覺風格：${names[next]}", Toast.LENGTH_SHORT).show()
        }
        binding.btnVizParams.setOnClickListener { showVizParamsDialog() }

        // Stage gesture controls: Left/Right swipe to skip track, double-tap to Play/Pause
        val stageGesture = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onDoubleTap(e: MotionEvent): Boolean {
                togglePlayPause()
                return true
            }
            override fun onFling(e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float): Boolean {
                if (e1 == null) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (kotlin.math.abs(dx) > 90f && kotlin.math.abs(dx) > kotlin.math.abs(dy) * 1.4f && kotlin.math.abs(velocityX) > 250f) {
                    if (dx < 0) controller?.seekToNextMediaItem() else controller?.seekToPreviousMediaItem()
                    return true
                }
                return false
            }
        })
        binding.fullStageContainer.setOnTouchListener { _, ev -> stageGesture.onTouchEvent(ev) }
        binding.btnFullQueue.setOnClickListener { showQueueDialog() }
        binding.btnFullAddPlaylist.setOnClickListener {
            val activeId = controller?.currentMediaItem?.mediaId
            if (activeId != null) showPlaylistPickerDialog(activeId)
            else Toast.makeText(this, "尚未播放曲目", Toast.LENGTH_SHORT).show()
        }
        binding.btnFullFav.setOnClickListener {
            val activeId = controller?.currentMediaItem?.mediaId ?: return@setOnClickListener
            toggleFavorite(activeId)
            updateFullFavIcon(activeId)
        }
        binding.btnFullPlayPause.setOnClickListener { togglePlayPause() }
        binding.btnFullPrev.setOnClickListener {
            val c = controller ?: return@setOnClickListener
            if (c.currentPosition > 3000L) c.seekTo(0L) else c.seekToPreviousMediaItem()
        }
        binding.btnFullNext.setOnClickListener { controller?.seekToNextMediaItem() }
        binding.btnFullPrev.setOnLongClickListener {
            val c = controller ?: return@setOnLongClickListener true
            c.seekTo((c.currentPosition - 10_000L).coerceAtLeast(0L))
            Toast.makeText(this, "快退 10 秒", Toast.LENGTH_SHORT).show()
            true
        }
        binding.btnFullNext.setOnLongClickListener {
            val c = controller ?: return@setOnLongClickListener true
            val dur = c.duration.takeIf { it > 0L } ?: Long.MAX_VALUE
            c.seekTo((c.currentPosition + 10_000L).coerceAtMost(dur))
            Toast.makeText(this, "快進 10 秒", Toast.LENGTH_SHORT).show()
            true
        }
        binding.btnFullShuffle.setOnClickListener {
            val c = controller ?: return@setOnClickListener
            c.shuffleModeEnabled = !c.shuffleModeEnabled
        }
        binding.btnFullRepeat.setOnClickListener {
            val c = controller ?: return@setOnClickListener
            c.repeatMode = when (c.repeatMode) {
                Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                Player.REPEAT_MODE_ONE -> Player.REPEAT_MODE_OFF
                else -> Player.REPEAT_MODE_ALL
            }
        }
        binding.btnFullSpeed.setOnClickListener {
            speedIndex = (speedIndex + 1) % speeds.size
            val spd = speeds[speedIndex]
            controller?.playbackParameters = PlaybackParameters(spd, AudioEqEngine.pitch)
            binding.btnFullSpeed.text = String.format("%.2g×", spd)
            binding.btnFullSpeed.isSelected = spd != 1.0f
        }
        binding.btnFullAbLoop.setOnClickListener { handleAbLoopClick() }
        binding.btnFullAbLoop.setOnLongClickListener {
            showBookmarksDialog()
            true
        }
        binding.btnFullTimer.setOnClickListener {
            sleepIndex = (sleepIndex + 1) % sleepMinutes.size
            val mins = sleepMinutes[sleepIndex]
            if (mins == 0) {
                sleepEndAtMs = 0L
                binding.btnFullTimer.text = "定時"
                binding.btnFullTimer.isSelected = false
                Toast.makeText(this, "已取消睡眠定時", Toast.LENGTH_SHORT).show()
            } else {
                sleepEndAtMs = System.currentTimeMillis() + mins * 60_000L
                syncProgressLoop()
                binding.btnFullTimer.text = "${mins}m"
                binding.btnFullTimer.isSelected = true
                Toast.makeText(this, "將於 $mins 分鐘後自動暫停", Toast.LENGTH_SHORT).show()
            }
        }

        binding.fullSeekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val dur = controller?.duration?.takeIf { it > 0L } ?: 0L
                    binding.tvFullCurrentTime.text = formatTime((progress / 1000.0 * dur).toLong())
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { isUserSeeking = true }
            override fun onStopTrackingTouch(sb: SeekBar?) {
                val dur = controller?.duration?.takeIf { it > 0L } ?: 0L
                val target = ((sb?.progress ?: 0) / 1000.0 * dur).toLong()
                controller?.seekTo(target)
                isUserSeeking = false
            }
        })
    }

    // --- Stage Mode (Cover Art <-> Audio-Reactive Ripple) ---
    private fun applyStageModeUi() {
        if (isVisualizerMode) {
            binding.ivFullArtwork.visibility = View.GONE
            binding.ivFullArtPlaceholder.visibility = View.GONE
            binding.fullRippleVisualizer.visibility = View.VISIBLE
            binding.btnVizStyle.visibility = View.VISIBLE
            binding.btnVizParams.visibility = View.VISIBLE
            binding.fullRippleVisualizer.alpha = 0f
            binding.fullRippleVisualizer.animate().alpha(1f).setDuration(220L).start()
            binding.fullRippleVisualizer.setVisualizerActive(isFullPlayerOpen)
            binding.btnToggleStageMode.text = "封面"
            binding.btnToggleStageMode.isSelected = true
            binding.btnToggleStageMode.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_image, 0, 0, 0)
        } else {
            binding.fullRippleVisualizer.setVisualizerActive(false)
        binding.fullAudioMeter.setMeterActive(false)
            binding.fullRippleVisualizer.visibility = View.GONE
            binding.btnVizStyle.visibility = View.GONE
            binding.btnVizParams.visibility = View.GONE
            binding.ivFullArtwork.visibility = if (hasLoadedArtwork) View.VISIBLE else View.GONE
            binding.ivFullArtPlaceholder.visibility = if (hasLoadedArtwork) View.GONE else View.VISIBLE
            binding.btnToggleStageMode.text = "波紋"
            binding.btnToggleStageMode.isSelected = false
            binding.btnToggleStageMode.setCompoundDrawablesRelativeWithIntrinsicBounds(R.drawable.ic_wave, 0, 0, 0)
        }
    }

    // --- A-B Loop ---
    private fun handleAbLoopClick() {
        val c = controller
        if (c == null || c.currentMediaItem == null) {
            Toast.makeText(this, "尚未播放曲目", Toast.LENGTH_SHORT).show()
            return
        }
        when {
            loopPointAMs < 0L -> {
                loopPointAMs = c.currentPosition.coerceAtLeast(0L)
                loopPointBMs = -1L
                binding.btnFullAbLoop.text = "A ${formatTime(loopPointAMs)}"
                binding.btnFullAbLoop.isSelected = true
                Toast.makeText(this, "已設定 A 點 (${formatTime(loopPointAMs)})，再按一次設定 B 點", Toast.LENGTH_SHORT).show()
            }
            loopPointBMs < 0L -> {
                val pos = c.currentPosition.coerceAtLeast(0L)
                if (pos <= loopPointAMs + 500L) {
                    Toast.makeText(this, "B 點需晚於 A 點", Toast.LENGTH_SHORT).show()
                    return
                }
                loopPointBMs = pos
                binding.btnFullAbLoop.text = "A-B"
                binding.btnFullAbLoop.isSelected = true
                c.seekTo(loopPointAMs)
                Toast.makeText(this, "A-B 循環：${formatTime(loopPointAMs)} → ${formatTime(loopPointBMs)}", Toast.LENGTH_SHORT).show()
            }
            else -> clearAbLoop(silent = false)
        }
    }

    private fun clearAbLoop(silent: Boolean) {
        val wasSet = loopPointAMs >= 0L
        loopPointAMs = -1L
        loopPointBMs = -1L
        binding.btnFullAbLoop.text = "A-B"
        binding.btnFullAbLoop.isSelected = false
        if (!silent && wasSet) Toast.makeText(this, "已關閉 A-B 循環", Toast.LENGTH_SHORT).show()
    }

    private fun checkAbLoop() {
        val c = controller ?: return
        if (loopPointAMs >= 0L && loopPointBMs > loopPointAMs && c.isPlaying) {
            if (c.currentPosition >= loopPointBMs) {
                c.seekTo(loopPointAMs)
            }
        }
    }

    // --- Queue Dialog ---
    private fun showQueueDialog() {
        val c = controller
        if (c == null || c.mediaItemCount == 0) {
            Toast.makeText(this, "目前播放佇列為空", Toast.LENGTH_SHORT).show()
            return
        }
        val count = c.mediaItemCount
        val currentIdx = c.currentMediaItemIndex
        val items = Array(count) { i ->
            val meta = c.getMediaItemAt(i).mediaMetadata
            val title = meta.title?.toString() ?: "曲目 ${i + 1}"
            val artist = meta.artist?.toString().orEmpty()
            val prefix = if (i == currentIdx) "▶ " else "${i + 1}. "
            if (artist.isNotBlank()) "$prefix$title — $artist" else "$prefix$title"
        }
        AlertDialog.Builder(this)
            .setTitle("播放佇列 ($count 首)")
            .setItems(items) { _, which ->
                c.seekToDefaultPosition(which)
                c.play()
            }
            .setNegativeButton("關閉", null)
            .show()
    }

    // --- Media Info Dialog (Pro-Grade Multi-Section Inspector) ---
    private fun showMediaInfoDialog(targetTrack: Track? = null) {
        val currentItem = controller?.currentMediaItem
        val activeId = currentItem?.mediaId
        val track = targetTrack ?: activeId?.let { id -> getCombinedTracks().find { it.id == id } } ?: run {
            val uri = currentItem?.localConfiguration?.uri ?: return@run null
            val meta = currentItem.mediaMetadata
            Track(
                id = activeId ?: "active",
                title = meta.title?.toString()?.takeIf { it.isNotBlank() } ?: "目前曲目",
                artist = meta.artist?.toString()?.takeIf { it.isNotBlank() } ?: "未知演出者",
                durationMs = controller?.duration?.takeIf { it > 0L } ?: 0L,
                uri = uri
            )
        }
        if (track == null) {
            Toast.makeText(this, "尚未播放曲目", Toast.LENGTH_SHORT).show()
            return
        }

        val view = LayoutInflater.from(this).inflate(R.layout.dialog_media_info, null)
        val dialog = AlertDialog.Builder(this).setView(view).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val tvSummary = view.findViewById<TextView>(R.id.tvMediaInfoSummary)
        val rowsContainer = view.findViewById<LinearLayout>(R.id.mediaInfoRows)
        val btnCopyIcon = view.findViewById<ImageButton>(R.id.btnCopyMediaInfo)
        val btnCopyText = view.findViewById<TextView>(R.id.btnCopyMediaInfoText)
        val btnClose = view.findViewById<TextView>(R.id.btnCloseMediaInfo)
        btnClose.setOnClickListener { dialog.dismiss() }

        val dp = resources.displayMetrics.density
        val loadingTv = TextView(this).apply {
            text = "正在深度解析容器標頭、編碼規格與解碼管線..."
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.fg_muted))
            textSize = 12.5f
            setPadding((10 * dp).toInt(), (16 * dp).toInt(), (10 * dp).toInt(), (16 * dp).toInt())
        }
        rowsContainer.addView(loadingTv)

        dialog.show()
        // Explicitly clamp dialog window dimensions so ScrollView scrolls smoothly on phones & tablets
        val dm = resources.displayMetrics
        val targetW = minOf((dm.widthPixels * 0.92f).toInt(), (580 * dp).toInt())
        val targetH = (dm.heightPixels * 0.82f).toInt().coerceAtLeast((360 * dp).toInt())
        dialog.window?.setLayout(targetW, targetH)

        uiScope.launch {
            val detail = repo.extractDetailedMediaInfo(track, PlaybackService.currentLiveSpec)
            if (!dialog.isShowing || isFinishing || isDestroyed) return@launch

            tvSummary.text = detail.summaryBadge.ifBlank { "AUDIO STREAM" }
            rowsContainer.removeAllViews()

            val fgColor = ContextCompat.getColor(this@MainActivity, R.color.fg)
            val mutedColor = ContextCompat.getColor(this@MainActivity, R.color.fg_muted)
            val borderColor = ContextCompat.getColor(this@MainActivity, R.color.border)

            detail.sections.forEachIndexed { secIdx, section ->
                val secHeader = TextView(this@MainActivity).apply {
                    text = section.title
                    textSize = 11f
                    typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
                    setTextColor(fgColor)
                    setPadding(
                        (4 * dp).toInt(),
                        if (secIdx == 0) (2 * dp).toInt() else (14 * dp).toInt(),
                        (4 * dp).toInt(),
                        (6 * dp).toInt()
                    )
                }
                rowsContainer.addView(secHeader)

                val card = LinearLayout(this@MainActivity).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundResource(R.drawable.bg_capsule_surface)
                    setPadding((12 * dp).toInt(), (8 * dp).toInt(), (12 * dp).toInt(), (8 * dp).toInt())
                }

                section.rows.forEachIndexed { idx, (label, value) ->
                    val row = LinearLayout(this@MainActivity).apply {
                        orientation = LinearLayout.VERTICAL
                        setPadding(0, (5 * dp).toInt(), 0, (5 * dp).toInt())
                    }
                    val tvLabel = TextView(this@MainActivity).apply {
                        text = label
                        textSize = 10.5f
                        setTextColor(mutedColor)
                    }
                    val tvVal = TextView(this@MainActivity).apply {
                        text = value
                        textSize = 12.5f
                        typeface = android.graphics.Typeface.MONOSPACE
                        setTextColor(fgColor)
                        setTextIsSelectable(true)
                        setPadding(0, (1 * dp).toInt(), 0, 0)
                    }
                    row.addView(tvLabel)
                    row.addView(tvVal)
                    card.addView(row)

                    if (idx < section.rows.lastIndex) {
                        val div = View(this@MainActivity).apply {
                            layoutParams = LinearLayout.LayoutParams(
                                LinearLayout.LayoutParams.MATCH_PARENT,
                                (1 * dp).toInt().coerceAtLeast(1)
                            )
                            setBackgroundColor(borderColor)
                        }
                        card.addView(div)
                    }
                }
                rowsContainer.addView(card)
            }

            val doCopy = View.OnClickListener {
                val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                cm.setPrimaryClip(ClipData.newPlainText("Wusper Media Info", detail.copyText))
                Toast.makeText(this@MainActivity, "已複製完整 Media Info 報告", Toast.LENGTH_SHORT).show()
            }
            btnCopyIcon.setOnClickListener(doCopy)
            btnCopyText.setOnClickListener(doCopy)
        }
    }

    // --- Synchronized LRC Lyrics Dialog ---
    private fun showLyricsDialog() {
        val currentItem = controller?.currentMediaItem
        val activeId = currentItem?.mediaId
        val track = activeId?.let { id -> getCombinedTracks().find { it.id == id } } ?: run {
            val uri = currentItem?.localConfiguration?.uri ?: return@run null
            val meta = currentItem.mediaMetadata
            Track(
                id = activeId ?: "active",
                title = meta.title?.toString() ?: "目前曲目",
                artist = meta.artist?.toString() ?: "",
                durationMs = controller?.duration?.takeIf { it > 0L } ?: 0L,
                uri = uri
            )
        }
        if (track == null) {
            Toast.makeText(this, "尚未播放曲目", Toast.LENGTH_SHORT).show()
            return
        }

        val view = LayoutInflater.from(this).inflate(R.layout.dialog_lyrics, null)
        val dialog = AlertDialog.Builder(this).setView(view).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val tvTitle = view.findViewById<TextView>(R.id.tvLyricsTitle)
        val tvSub = view.findViewById<TextView>(R.id.tvLyricsSub)
        val scrollView = view.findViewById<ScrollView>(R.id.lyricsScroll)
        val container = view.findViewById<LinearLayout>(R.id.lyricsContainer)
        val btnImport = view.findViewById<TextView>(R.id.btnImportLrc)
        val btnClose = view.findViewById<TextView>(R.id.btnCloseLyrics)

        tvTitle.text = track.title
        btnClose.setOnClickListener { dialog.dismiss() }
        btnImport.setOnClickListener {
            pendingLrcTrackId = track.id
            dialog.dismiss()
            openLrcLauncher.launch(arrayOf("text/*", "application/octet-stream", "*/*"))
        }

        val dp = resources.displayMetrics.density
        val fgColor = ContextCompat.getColor(this, R.color.fg)
        val mutedColor = ContextCompat.getColor(this, R.color.fg_muted)

        dialog.setOnDismissListener { activeLyricsDialogUpdater = null; syncProgressLoop() }
        dialog.show()
        val dm = resources.displayMetrics
        dialog.window?.setLayout(
            minOf((dm.widthPixels * 0.92f).toInt(), (560 * dp).toInt()),
            (dm.heightPixels * 0.78f).toInt().coerceAtLeast((360 * dp).toInt())
        )

        uiScope.launch {
            val raw = repo.getSavedLyrics(track.id) ?: kotlinx.coroutines.withContext(Dispatchers.IO) {
                LyricsParser.extractEmbeddedLyrics(this@MainActivity, track.uri)
            }
            if (!dialog.isShowing || isFinishing || isDestroyed) return@launch

            val lines = LyricsParser.parse(raw.orEmpty())
            container.removeAllViews()
            if (lines.isEmpty()) {
                tvSub.text = "尚未偵測到內嵌歌詞"
                val empty = TextView(this@MainActivity).apply {
                    text = "此曲目未包含內嵌歌詞\n點擊右上角「載入 .lrc」即可匯入同步歌詞"
                    gravity = Gravity.CENTER
                    textSize = 13.5f
                    setTextColor(mutedColor)
                    setPadding((16 * dp).toInt(), (48 * dp).toInt(), (16 * dp).toInt(), (48 * dp).toInt())
                }
                container.addView(empty)
                return@launch
            }

            val isTimed = lines.first().timeMs >= 0L
            tvSub.text = if (isTimed) "同步 LRC 歌詞 · 點擊任一行即可跳轉" else "純文字歌詞（無時間軸）"
            val lineViews = mutableListOf<TextView>()
            lines.forEach { line ->
                val tv = TextView(this@MainActivity).apply {
                    text = line.text
                    gravity = Gravity.CENTER
                    textSize = 14.5f
                    setTextColor(mutedColor)
                    setPadding((12 * dp).toInt(), (9 * dp).toInt(), (12 * dp).toInt(), (9 * dp).toInt())
                    if (line.timeMs >= 0L) {
                        setOnClickListener {
                            controller?.seekTo(line.timeMs)
                            Toast.makeText(this@MainActivity, "跳轉至 ${formatTime(line.timeMs)}", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                lineViews.add(tv)
                container.addView(tv)
            }

            var lastActiveIdx = -2
            activeLyricsDialogUpdater = {
                if (isTimed && dialog.isShowing) {
                    val pos = controller?.currentPosition ?: 0L
                    val idx = LyricsParser.activeLineIndex(lines, pos)
                    if (idx != lastActiveIdx) {
                        lastActiveIdx = idx
                        lineViews.forEachIndexed { i, tv ->
                            val isAct = i == idx
                            tv.setTextColor(if (isAct) fgColor else mutedColor)
                            tv.textSize = if (isAct) 17.5f else 14f
                            tv.setTypeface(null, if (isAct) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                        }
                        if (idx in lineViews.indices) {
                            val targetY = (lineViews[idx].top - scrollView.height / 3).coerceAtLeast(0)
                            scrollView.smoothScrollTo(0, targetY)
                        }
                    }
                }
            }
            activeLyricsDialogUpdater?.invoke()
        }
    }

    // --- Visualizer Params Dialog (matches all 14 parameters from reference) ---
    private fun showVizParamsDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_viz_params, null)
        val dialog = AlertDialog.Builder(this).setView(view).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val container = view.findViewById<LinearLayout>(R.id.vizParamsContainer)
        val btnReset = view.findViewById<TextView>(R.id.btnVizReset)
        val btnDone = view.findViewById<TextView>(R.id.btnVizDone)
        val p = AudioVisualizerBus.params
        val dp = resources.displayMetrics.density
        val fgColor = ContextCompat.getColor(this, R.color.fg)
        val mutedColor = ContextCompat.getColor(this, R.color.fg_muted)

        fun rebuildUi() {
            container.removeAllViews()

            fun addSection(title: String) {
                val tv = TextView(this).apply {
                    text = title
                    textSize = 13f
                    setTextColor(fgColor)
                    setTypeface(typeface, android.graphics.Typeface.BOLD)
                    setPadding(0, (12 * dp).toInt(), 0, (6 * dp).toInt())
                }
                container.addView(tv)
            }

            fun addSlider(
                label: String,
                min: Float,
                max: Float,
                steps: Int,
                current: Float,
                fmt: (Float) -> String,
                onChange: (Float) -> Unit
            ) {
                val header = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, (4 * dp).toInt(), 0, (2 * dp).toInt())
                }
                val tvL = TextView(this).apply {
                    text = label
                    textSize = 12f
                    setTextColor(mutedColor)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val tvV = TextView(this).apply {
                    text = fmt(current)
                    textSize = 12f
                    setTextColor(fgColor)
                }
                header.addView(tvL)
                header.addView(tvV)
                container.addView(header)

                val sb = SeekBar(this).apply {
                    this.max = steps
                    progress = (((current - min) / (max - min)) * steps).toInt().coerceIn(0, steps)
                    setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                        override fun onProgressChanged(seekBar: SeekBar?, prog: Int, fromUser: Boolean) {
                            if (fromUser) {
                                val v = min + (prog.toFloat() / steps) * (max - min)
                                tvV.text = fmt(v)
                                onChange(v)
                                AudioVisualizerBus.saveParams(this@MainActivity)
                            }
                        }
                        override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                        override fun onStopTrackingTouch(seekBar: SeekBar?) {}
                    })
                }
                container.addView(sb)
            }

            fun addToggle(label: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
                }
                val tv = TextView(this).apply {
                    text = label
                    textSize = 12.5f
                    setTextColor(fgColor)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                }
                val sw = Switch(this).apply {
                    isChecked = checked
                    setOnCheckedChangeListener { _, isChecked ->
                        onToggle(isChecked)
                        AudioVisualizerBus.saveParams(this@MainActivity)
                    }
                }
                row.addView(tv)
                row.addView(sw)
                container.addView(row)
            }

            addSection("視覺呈現風格")
            val styleRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (4 * dp).toInt(), 0, (6 * dp).toInt())
            }
            val styleNames = arrayOf("波紋", "頻譜", "軌道", "示波")
            styleNames.forEachIndexed { idx, label ->
                val pill = TextView(this).apply {
                    text = label
                    textSize = 11.5f
                    gravity = Gravity.CENTER
                    isSelected = p.visualStyle == idx
                    setPadding((8 * dp).toInt(), (7 * dp).toInt(), (8 * dp).toInt(), (7 * dp).toInt())
                    setBackgroundResource(R.drawable.bg_pill_selectable)
                    setTextColor(ContextCompat.getColorStateList(this@MainActivity, R.color.selector_pill_text))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = if (idx < styleNames.lastIndex) (6 * dp).toInt() else 0
                    }
                    setOnClickListener {
                        p.visualStyle = idx
                        AudioVisualizerBus.saveParams(this@MainActivity)
                        rebuildUi()
                    }
                }
                styleRow.addView(pill)
            }
            container.addView(styleRow)

            addSection("音訊響應參數")
            addSlider("靈敏度 / 增益", 0.3f, 3.0f, 54, p.sensitivity, { String.format("%.2fx", it) }) { p.sensitivity = it }
            addSlider("平滑阻尼", 0.0f, 0.96f, 96, p.smoothing, { String.format("%.2f", it) }) { p.smoothing = it }

            // FFT Size pills
            val fftRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
            }
            val fftSizes = intArrayOf(256, 512, 1024, 2048, 4096)
            val fftLabels = arrayOf("256", "512", "1K", "2K", "4K")
            fftSizes.forEachIndexed { idx, sz ->
                val pill = TextView(this).apply {
                    text = fftLabels[idx]
                    textSize = 11.5f
                    gravity = Gravity.CENTER
                    isSelected = p.fftSize == sz
                    setPadding((10 * dp).toInt(), (6 * dp).toInt(), (10 * dp).toInt(), (6 * dp).toInt())
                    setBackgroundResource(R.drawable.bg_pill_selectable)
                    setTextColor(ContextCompat.getColorStateList(this@MainActivity, R.color.selector_pill_text))
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f).apply {
                        marginEnd = if (idx < fftSizes.lastIndex) (6 * dp).toInt() else 0
                    }
                    setOnClickListener {
                        p.fftSize = sz
                        AudioVisualizerBus.saveParams(this@MainActivity)
                        rebuildUi()
                    }
                }
                fftRow.addView(pill)
            }
            container.addView(fftRow)

            addSection("三頻段視覺權重")
            addSlider("低頻 Bass", 0.2f, 2.5f, 46, p.bassWeight, { String.format("%.2fx", it) }) { p.bassWeight = it }
            addSlider("中頻 Mid", 0.2f, 2.5f, 46, p.midWeight, { String.format("%.2fx", it) }) { p.midWeight = it }
            addSlider("高頻 Treble", 0.2f, 2.5f, 46, p.trebleWeight, { String.format("%.2fx", it) }) { p.trebleWeight = it }

            addSection("幾何與動態物理")
            addSlider("元素密度", 32f, 192f, 40, p.density.toFloat(), { "${it.toInt()}" }) { p.density = it.toInt() }
            addSlider("整體縮放", 0.5f, 1.8f, 52, p.scale, { String.format("%.2fx", it) }) { p.scale = it }
            addSlider("旋轉速度", -0.5f, 0.5f, 100, p.rotationSpeed, { String.format("%.2f", it) }) { p.rotationSpeed = it }
            addSlider("線條粗細", 1.0f, 6.0f, 50, p.lineWidth, { String.format("%.1f px", it) }) { p.lineWidth = it }
            addSlider("節拍脈衝縮放", 1.0f, 1.5f, 50, p.beatPulseScale, { String.format("%.2f", it) }) { p.beatPulseScale = it }

            addSection("光效與軌跡氛圍")
            addSlider("殘影軌跡 (Trail)", 0.0f, 0.96f, 96, p.trail, { String.format("%.2f", it) }) { p.trail = it }
            addSlider("發光輝度 (Glow)", 0.0f, 24.0f, 48, p.glow, { "${it.toInt()} px" }) { p.glow = it }
            addSlider("節拍鏡頭微震", 0.0f, 1.5f, 60, p.beatShake, { String.format("%.2f", it) }) { p.beatShake = it }
            addToggle("建築參考格線", p.showGrid) { p.showGrid = it }
            addToggle("峰值殘留頂帽", p.showPeakCaps) { p.showPeakCaps = it }
            addToggle("畫面角落 HUD 資訊", p.showHud) { p.showHud = it }
        }

        btnReset.setOnClickListener {
            AudioVisualizerBus.resetDefaults(this)
            rebuildUi()
            Toast.makeText(this, "已重設為預設波紋參數", Toast.LENGTH_SHORT).show()
        }
        btnDone.setOnClickListener { dialog.dismiss() }

        rebuildUi()
        dialog.show()
    }

    // --- Playlist Management (Favorites is always treated as a built-in Playlist) ---
    private fun getActiveCustomPlaylist(): Playlist? =
        if (activePlaylistId == MusicRepository.FAVORITES_PLAYLIST_ID) null
        else playlists.find { it.id == activePlaylistId }

    private fun renderPlaylistBar() {
        val visible = currentTab == 2
        binding.playlistBar.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return

        if (activePlaylistId != MusicRepository.FAVORITES_PLAYLIST_ID && getActiveCustomPlaylist() == null) {
            activePlaylistId = MusicRepository.FAVORITES_PLAYLIST_ID
        }
        val activeCustom = getActiveCustomPlaylist()
        binding.btnRenamePlaylist.visibility = if (activeCustom != null) View.VISIBLE else View.GONE
        binding.btnDeletePlaylist.visibility = if (activeCustom != null) View.VISIBLE else View.GONE

        binding.playlistPillsContainer.removeAllViews()
        val combinedIds = getCombinedTracks().map { it.id }.toSet()

        // 1. Built-in Favorites Playlist pill (always first!)
        val favValidCount = favoriteIds.count { combinedIds.contains(it) }
        val favPill = TextView(this).apply {
            text = "♥ 最愛 ($favValidCount)"
            textSize = 12f
            isSelected = activePlaylistId == MusicRepository.FAVORITES_PLAYLIST_ID
            setPadding(28, 12, 28, 12)
            setBackgroundResource(R.drawable.bg_pill_selectable)
            setTextColor(ContextCompat.getColorStateList(this@MainActivity, R.color.selector_pill_text))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = 14 }
            setOnClickListener {
                activePlaylistId = MusicRepository.FAVORITES_PLAYLIST_ID
                renderPlaylistBar()
                refreshDisplayedTracks()
            }
            setOnLongClickListener {
                sharePlaylist("最愛", getCombinedTracks().filter { favoriteIds.contains(it.id) })
                true
            }
        }
        binding.playlistPillsContainer.addView(favPill)

        // 2. User custom playlists
        for (pl in playlists) {
            val validCount = pl.trackIds.count { combinedIds.contains(it) }
            val pill = TextView(this).apply {
                text = "${pl.name} ($validCount)"
                textSize = 12f
                isSelected = pl.id == activePlaylistId
                setPadding(28, 12, 28, 12)
                setBackgroundResource(R.drawable.bg_pill_selectable)
                setTextColor(ContextCompat.getColorStateList(this@MainActivity, R.color.selector_pill_text))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = 14 }
                setOnClickListener {
                    activePlaylistId = pl.id
                    renderPlaylistBar()
                    refreshDisplayedTracks()
                }
                setOnLongClickListener {
                    val combined = getCombinedTracks()
                    sharePlaylist(pl.name, pl.trackIds.mapNotNull { tid -> combined.find { it.id == tid } })
                    true
                }
            }
            binding.playlistPillsContainer.addView(pill)
        }
    }

    private fun showCreatePlaylistDialog(autoAddTrackId: String?) {
        val input = EditText(this).apply {
            hint = "輸入播放清單名稱..."
            setSingleLine(true)
            setPadding(44, 28, 44, 28)
        }
        AlertDialog.Builder(this)
            .setTitle("新建播放清單")
            .setView(input)
            .setPositiveButton("建立") { _, _ ->
                val name = input.text.toString().trim()
                if (name.isNotEmpty()) {
                    val pl = Playlist(
                        id = "pl_${System.currentTimeMillis()}",
                        name = name,
                        trackIds = if (autoAddTrackId != null) mutableListOf(autoAddTrackId) else mutableListOf()
                    )
                    playlists.add(0, pl)
                    activePlaylistId = pl.id
                    repo.savePlaylists(playlists)
                    renderPlaylistBar()
                    refreshDisplayedTracks()
                    val msg = if (autoAddTrackId != null) "已建立「$name」並加入曲目" else "已建立「$name」"
                    Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showRenamePlaylistDialog(pl: Playlist) {
        val input = EditText(this).apply {
            setText(pl.name)
            setSingleLine(true)
            setPadding(44, 28, 44, 28)
        }
        AlertDialog.Builder(this)
            .setTitle("重新命名播放清單")
            .setView(input)
            .setPositiveButton("確定") { _, _ ->
                val next = input.text.toString().trim()
                if (next.isNotEmpty()) {
                    pl.name = next
                    repo.savePlaylists(playlists)
                    renderPlaylistBar()
                    Toast.makeText(this, "已更名為「$next」", Toast.LENGTH_SHORT).show()
                }
            }
            .setNegativeButton("取消", null)
            .show()
    }

    private fun showPlaylistPickerDialog(trackId: String) {
        // Index 0 is ALWAYS built-in Favorites playlist
        val names = Array(playlists.size + 1) { idx ->
            if (idx == 0) "♥ 最愛" else playlists[idx - 1].name
        }
        val checked = BooleanArray(playlists.size + 1) { idx ->
            if (idx == 0) favoriteIds.contains(trackId) else playlists[idx - 1].trackIds.contains(trackId)
        }

        AlertDialog.Builder(this)
            .setTitle("加入播放清單")
            .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                if (which == 0) {
                    if (isChecked) favoriteIds.add(trackId) else favoriteIds.remove(trackId)
                    repo.saveFavoriteIds(favoriteIds)
                    if (controller?.currentMediaItem?.mediaId == trackId) {
                        updateFullFavIcon(trackId)
                    }
                } else {
                    val pl = playlists[which - 1]
                    if (isChecked) {
                        if (!pl.trackIds.contains(trackId)) pl.trackIds.add(trackId)
                    } else {
                        pl.trackIds.remove(trackId)
                    }
                    repo.savePlaylists(playlists)
                }
                renderPlaylistBar()
                refreshDisplayedTracks()
            }
            .setNeutralButton("＋ 新建清單") { _, _ ->
                showCreatePlaylistDialog(trackId)
            }
            .setPositiveButton("完成", null)
            .show()
    }

    private fun openFullPlayer() {
        if (isFullPlayerOpen) return
        isFullPlayerOpen = true
        binding.tabletAudioMeter?.setMeterActive(false)
        binding.fullPlayerOverlay.visibility = View.VISIBLE
        binding.fullPlayerOverlay.translationY = (binding.root.height * 0.14f).coerceAtLeast(120f)
        binding.fullPlayerOverlay.scaleX = 0.97f
        binding.fullPlayerOverlay.scaleY = 0.97f
        binding.fullPlayerOverlay.alpha = 0f
        binding.fullPlayerOverlay.animate()
            .translationY(0f)
            .scaleX(1f)
            .scaleY(1f)
            .alpha(1f)
            .setDuration(280L)
            .setInterpolator(DecelerateInterpolator(2.2f))
            .start()
        binding.fullAudioMeter.setMeterActive(true)
        applyStageModeUi()
        updateNowPlayingFromController()
        updateQualityDisplay()
    }

    private fun closeFullPlayer() {
        if (!isFullPlayerOpen) return
        isFullPlayerOpen = false
        binding.fullRippleVisualizer.setVisualizerActive(false)
        binding.fullAudioMeter.setMeterActive(false)
        binding.fullPlayerOverlay.animate()
            .translationY((binding.root.height * 0.12f).coerceAtLeast(100f))
            .scaleX(0.97f)
            .scaleY(0.97f)
            .alpha(0f)
            .setDuration(210L)
            .setInterpolator(AccelerateInterpolator(1.6f))
            .withEndAction {
                binding.fullPlayerOverlay.visibility = View.GONE
                binding.fullPlayerOverlay.scaleX = 1f
                binding.fullPlayerOverlay.scaleY = 1f
                if (isActivityStarted) binding.tabletAudioMeter?.setMeterActive(true)
            }
            .start()
    }

    private fun showEqDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_eq, null)
        val dialog = AlertDialog.Builder(this).setView(view).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val btnToggle = view.findViewById<TextView>(R.id.btnEqMasterToggle)
        val presetContainer = view.findViewById<LinearLayout>(R.id.eqPresetRow)
        val applePresetContainer = view.findViewById<LinearLayout>(R.id.eqApplePresetRow)
        val bandContainer = view.findViewById<LinearLayout>(R.id.eqBandsContainer)
        val btnReset = view.findViewById<TextView>(R.id.btnEqReset)
        val btnDone = view.findViewById<TextView>(R.id.btnEqDone)

        val presetViews = mutableListOf<Pair<Int, TextView>>()
        val sliders = mutableListOf<SeekBar>()
        val valLabels = mutableListOf<TextView>()

        fun syncDialogUi() {
            btnToggle.text = if (AudioEqEngine.enabled) "開啟" else "關閉"
            btnToggle.isSelected = AudioEqEngine.enabled
            presetViews.forEach { (idx, tv) -> tv.isSelected = AudioEqEngine.presetIndex == idx }
            sliders.forEachIndexed { idx, sb ->
                val g = AudioEqEngine.gainsDb[idx]
                sb.progress = ((g + 12f) * 2f).toInt().coerceIn(0, 48)
                valLabels[idx].text = String.format("%+.1f dB", g)
            }
            updateEqButtonUi()
        }

        val dpPx = resources.displayMetrics.density
        AudioEqEngine.presets.forEachIndexed { idx, preset ->
            val pill = TextView(this).apply {
                text = if (preset.category == "apple") preset.name.removePrefix("Apple ") else preset.name
                textSize = 12f
                setPadding((14 * dpPx).toInt(), (7 * dpPx).toInt(), (14 * dpPx).toInt(), (7 * dpPx).toInt())
                setBackgroundResource(R.drawable.bg_pill_selectable)
                setTextColor(ContextCompat.getColorStateList(this@MainActivity, R.color.selector_pill_text))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = (8 * dpPx).toInt() }
                setOnClickListener {
                    AudioEqEngine.applyPreset(this@MainActivity, idx)
                    syncDialogUi()
                }
            }
            presetViews.add(idx to pill)
            if (preset.category == "apple") {
                applePresetContainer.addView(pill)
            } else {
                presetContainer.addView(pill)
            }
        }

        AudioEqEngine.bandLabels.forEachIndexed { idx, freqLabel ->
            val row = LayoutInflater.from(this).inflate(R.layout.item_eq_band, bandContainer, false)
            val tvFreq = row.findViewById<TextView>(R.id.tvBandFreq)
            val sb = row.findViewById<SeekBar>(R.id.sbBandGain)
            val tvVal = row.findViewById<TextView>(R.id.tvBandVal)

            tvFreq.text = freqLabel
            sb.max = 48
            sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                    if (fromUser) {
                        val db = (progress / 2f) - 12f
                        AudioEqEngine.setBandGainDb(this@MainActivity, idx, db)
                        tvVal.text = String.format("%+.1f dB", db)
                        presetViews.forEach { (_, tv) -> tv.isSelected = false }
                        btnToggle.text = "開啟"
                        btnToggle.isSelected = true
                        updateEqButtonUi()
                    }
                }
                override fun onStartTrackingTouch(seekBar: SeekBar?) {}
                override fun onStopTrackingTouch(seekBar: SeekBar?) {}
            })
            sliders.add(sb)
            valLabels.add(tvVal)
            bandContainer.addView(row)
        }

        val swBitPerfect = view.findViewById<Switch>(R.id.swBitPerfect)
        val sbDynamicRange = view.findViewById<SeekBar>(R.id.sbDynamicRange)
        val tvDynamicRange = view.findViewById<TextView>(R.id.tvDynamicRangeVal)
        val sbCrossfeed = view.findViewById<SeekBar>(R.id.sbCrossfeed)
        val tvCrossfeed = view.findViewById<TextView>(R.id.tvCrossfeedVal)
        val sbAirClarity = view.findViewById<SeekBar>(R.id.sbAirClarity)
        val tvAirClarity = view.findViewById<TextView>(R.id.tvAirClarityVal)
        val swSoftLimiter = view.findViewById<Switch>(R.id.swSoftLimiter)

        val sbBass = view.findViewById<SeekBar>(R.id.sbBassBoost)
        val tvBass = view.findViewById<TextView>(R.id.tvBassBoostVal)
        val sbVirt = view.findViewById<SeekBar>(R.id.sbVirtualizer)
        val tvVirt = view.findViewById<TextView>(R.id.tvVirtualizerVal)
        val sbPitch = view.findViewById<SeekBar>(R.id.sbPitch)
        val tvPitch = view.findViewById<TextView>(R.id.tvPitchVal)
        val swSkip = view.findViewById<Switch>(R.id.swSkipSilence)

        var isSyncingSwitches = false
        fun syncDspExtras() {
            isSyncingSwitches = true
            val bp = AudioEqEngine.bitPerfectDirect
            swBitPerfect.isChecked = bp
            sbDynamicRange.progress = AudioEqEngine.dynamicRangePercent
            tvDynamicRange.text = "${AudioEqEngine.dynamicRangePercent}%"
            sbCrossfeed.progress = AudioEqEngine.crossfeedPercent
            tvCrossfeed.text = "${AudioEqEngine.crossfeedPercent}%"
            sbAirClarity.progress = AudioEqEngine.airClarityPercent
            tvAirClarity.text = "${AudioEqEngine.airClarityPercent}%"
            swSoftLimiter.isChecked = AudioEqEngine.softLimiterEnabled

            val dspAlpha = if (bp) 0.42f else 1.0f
            bandContainer.alpha = dspAlpha
            sbDynamicRange.alpha = dspAlpha
            sbCrossfeed.alpha = dspAlpha
            sbAirClarity.alpha = dspAlpha
            sbBass.alpha = dspAlpha
            sbVirt.alpha = dspAlpha

            sbBass.progress = AudioEqEngine.bassBoostStrength / 10
            tvBass.text = "${AudioEqEngine.bassBoostStrength / 10}%"
            sbVirt.progress = AudioEqEngine.virtualizerStrength / 10
            tvVirt.text = "${AudioEqEngine.virtualizerStrength / 10}%"
            sbPitch.progress = ((AudioEqEngine.pitch - 0.5f) * 100f).toInt().coerceIn(0, 150)
            tvPitch.text = String.format("%.2f×", AudioEqEngine.pitch)
            swSkip.isChecked = AudioEqEngine.skipSilence
            isSyncingSwitches = false
            updateEqButtonUi()
        }

        swBitPerfect.setOnCheckedChangeListener { _, isChecked ->
            if (!isSyncingSwitches) {
                AudioEqEngine.setBitPerfectDirect(this@MainActivity, isChecked)
                syncDialogUi()
                syncDspExtras()
            }
        }
        sbDynamicRange.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    AudioEqEngine.setDynamicRange(this@MainActivity, progress)
                    tvDynamicRange.text = "$progress%"
                    if (swBitPerfect.isChecked) syncDspExtras() else updateEqButtonUi()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        sbCrossfeed.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    AudioEqEngine.setCrossfeed(this@MainActivity, progress)
                    tvCrossfeed.text = "$progress%"
                    if (swBitPerfect.isChecked) syncDspExtras() else updateEqButtonUi()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        sbAirClarity.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    AudioEqEngine.setAirClarity(this@MainActivity, progress)
                    tvAirClarity.text = "$progress%"
                    if (swBitPerfect.isChecked) syncDspExtras() else updateEqButtonUi()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        swSoftLimiter.setOnCheckedChangeListener { _, isChecked ->
            if (!isSyncingSwitches) {
                AudioEqEngine.setSoftLimiter(this@MainActivity, isChecked)
                updateEqButtonUi()
            }
        }

        sbBass.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    AudioEqEngine.setBassBoost(this@MainActivity, progress * 10)
                    tvBass.text = "$progress%"
                    updateEqButtonUi()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        sbVirt.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    AudioEqEngine.setVirtualizer(this@MainActivity, progress * 10)
                    tvVirt.text = "$progress%"
                    updateEqButtonUi()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        sbPitch.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    val pVal = 0.5f + progress / 100f
                    AudioEqEngine.setPitch(this@MainActivity, pVal)
                    tvPitch.text = String.format("%.2f×", pVal)
                    controller?.playbackParameters = PlaybackParameters(speeds[speedIndex], pVal)
                    updateEqButtonUi()
                }
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
        swSkip.setOnCheckedChangeListener { _, isChecked ->
            AudioEqEngine.setSkipSilence(this@MainActivity, isChecked)
            PlaybackService.setSkipSilence(isChecked)
            updateEqButtonUi()
        }

        btnToggle.setOnClickListener { AudioEqEngine.setEnabled(this, !AudioEqEngine.enabled); syncDialogUi(); syncDspExtras() }
        btnReset.setOnClickListener {
            AudioEqEngine.resetAll(this)
            controller?.playbackParameters = PlaybackParameters(speeds[speedIndex], 1.0f)
            PlaybackService.setSkipSilence(false)
            syncDialogUi()
            syncDspExtras()
        }
        btnDone.setOnClickListener { dialog.dismiss() }

        syncDialogUi()
        syncDspExtras()
        dialog.show()
        val dm = resources.displayMetrics
        val dp = dm.density
        dialog.window?.setLayout(
            minOf((dm.widthPixels * 0.92f).toInt(), (560 * dp).toInt()),
            (dm.heightPixels * 0.80f).toInt().coerceAtLeast((380 * dp).toInt())
        )
    }

    private fun updateEqButtonUi() {
        binding.btnFullEqChip.text = AudioEqEngine.currentLabel()
        binding.btnFullEqChip.isSelected = AudioEqEngine.isModified()
        binding.btnFullEqTop.isSelected = AudioEqEngine.isModified()
    }

    private fun togglePlayPause() {
        val c = controller ?: return
        if (c.mediaItemCount == 0) {
            val first = getFilteredTracks().firstOrNull()
            if (first != null) playTrack(first)
            else Toast.makeText(this, "請先掃描或匯入音訊檔案", Toast.LENGTH_SHORT).show()
            return
        }
        if (c.isPlaying) c.pause() else c.play()
    }

    private fun requestAudioPermissionAndScan() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_MEDIA_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) needed.add(Manifest.permission.READ_MEDIA_AUDIO)
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) needed.add(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.READ_EXTERNAL_STORAGE)
                != PackageManager.PERMISSION_GRANTED
            ) needed.add(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        if (needed.isNotEmpty()) permissionLauncher.launch(needed.toTypedArray())
        else loadDeviceTracks()
    }

    private fun loadDeviceTracks() {
        uiScope.launch {
            val scanned = repo.scanDeviceAudio()
            allTracks.clear()
            allTracks.addAll(scanned)
            renderPlaylistBar()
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
        val combined = getCombinedTracks()
        var list = when (currentTab) {
            1 -> combined.filter { favoriteIds.contains(it.id) }
            2 -> {
                if (activePlaylistId == MusicRepository.FAVORITES_PLAYLIST_ID) {
                    combined.filter { favoriteIds.contains(it.id) }
                } else {
                    val pl = getActiveCustomPlaylist()
                    if (pl == null) emptyList()
                    else pl.trackIds.mapNotNull { tid -> combined.find { it.id == tid } }
                }
            }
            else -> combined
        }
        when (qualityFilterMode) {
            1 -> list = list.filter { it.isLossless }
            2 -> list = list.filter { it.isDolby }
        }
        if (searchQuery.isNotEmpty()) {
            val q = searchQuery.lowercase()
            list = list.filter {
                it.title.lowercase().contains(q) ||
                    it.artist.lowercase().contains(q) ||
                    it.format.lowercase().contains(q) ||
                    it.qualityBadge().lowercase().contains(q)
            }
        }
        // Apply sorting except on custom playlist manual order
        val isCustomPlaylistOrder = currentTab == 2 && activePlaylistId != MusicRepository.FAVORITES_PLAYLIST_ID
        if (!isCustomPlaylistOrder) {
            list = when (sortMode) {
                1 -> list.sortedByDescending { repo.getLastPlayedAt(it.id) }
                2 -> list.sortedByDescending { repo.getPlayCount(it.id) }
                3 -> list.sortedBy { it.title.lowercase() }
                4 -> list.sortedBy { it.artist.lowercase() }
                5 -> list.sortedByDescending { it.durationMs }
                6 -> list.sortedByDescending {
                    (if (it.isDolby) 1_000_000 else 0) +
                        (if (it.isLossless) 500_000 else 0) +
                        it.effectiveBitrateKbps()
                }
                else -> list.sortedByDescending { it.dateAdded }
            }
        }
        return list
    }

    private fun refreshDisplayedTracks() {
        val filtered = getFilteredTracks()
        val activeId = controller?.currentMediaItem?.mediaId
        adapter.submit(filtered, activeId, favoriteIds)
        binding.tvEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        binding.tvEmpty.text = when {
            (currentTab == 1) || (currentTab == 2 && activePlaylistId == MusicRepository.FAVORITES_PLAYLIST_ID) ->
                "「最愛」播放清單尚無曲目\n點擊任一歌曲右側愛心即可加入最愛"
            currentTab == 2 -> "此播放清單尚無曲目\n在「全部」點擊歌曲右側的清單圖示即可加入"
            else -> "尚未找到音樂檔案\n點擊右上角匯入本機無損／杜比／MP3 音訊，或重新掃描"
        }
        binding.tabAll.text = "全部 (${getCombinedTracks().size})"
        binding.tabFavorites.text = "最愛 (${favoriteIds.size})"
        binding.tabPlaylists.text = "清單 (${playlists.size + 1})"
        val totalMs = filtered.sumOf { it.durationMs.coerceAtLeast(0L) }
        val totalMins = totalMs / 60_000L
        val durSummary = if (totalMins >= 60L) "${totalMins / 60L}h ${totalMins % 60L}m" else "${totalMins}m"
        val losslessCnt = filtered.count { it.isLossless || it.isDolby }
        binding.tvLibraryStats.text = "${filtered.size} 首 · $durSummary" + if (losslessCnt > 0) " · $losslessCnt 高解析" else ""
    }

    private fun toggleFavorite(id: String) {
        if (favoriteIds.contains(id)) favoriteIds.remove(id) else favoriteIds.add(id)
        repo.saveFavoriteIds(favoriteIds)
        renderPlaylistBar()
        refreshDisplayedTracks()
    }

    private fun updateFullFavIcon(trackId: String?) {
        val isFav = trackId != null && favoriteIds.contains(trackId)
        binding.btnFullFav.setImageResource(if (isFav) R.drawable.ic_heart_filled else R.drawable.ic_heart)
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

        val sameQueue = c.mediaItemCount == mediaItems.size &&
            (0 until mediaItems.size).all { idx -> c.getMediaItemAt(idx).mediaId == mediaItems[idx].mediaId }
        if (sameQueue && startIndex in 0 until c.mediaItemCount) {
            c.seekToDefaultPosition(startIndex)
        } else {
            c.setMediaItems(mediaItems, startIndex, 0L)
            c.prepare()
        }
        c.repeatMode = if (c.repeatMode == Player.REPEAT_MODE_OFF) Player.REPEAT_MODE_ALL else c.repeatMode
        c.play()
        updateNowPlayingFromController()
        refreshDisplayedTracks()
    }

    private fun updateNowPlayingFromController() {
        val item = controller?.currentMediaItem
        if (item == null) {
            binding.tvMiniTitle.text = "尚未播放曲目"
            binding.tvMiniSubtitle.text = "點選曲目或匯入音訊即可開始"
            binding.tvFullTitle.text = "尚未播放曲目"
            binding.tvFullArtist.text = "點選曲目或匯入音訊即可開始"
            hasLoadedArtwork = false
            binding.ivMiniThumb.visibility = View.GONE
            binding.ivTabletArtwork?.setImageDrawable(null)
            binding.ivTabletArtwork?.visibility = View.GONE
            binding.tabletArtworkFallback?.visibility = View.VISIBLE
            applyStageModeUi()
            updateFullFavIcon(null)
            return
        }
        val title = item.mediaMetadata.title?.toString() ?: "未命名曲目"
        val artist = item.mediaMetadata.artist?.toString() ?: "未知演出者"
        binding.tvMiniTitle.text = title
        binding.tvFullTitle.text = title
        binding.tvFullArtist.text = artist
        updateFullFavIcon(item.mediaId)

        if (lastArtTrackId != item.mediaId) {
            lastArtTrackId = item.mediaId
            val track = getCombinedTracks().find { it.id == item.mediaId }
            if (track != null) {
                uiScope.launch {
                    val bmp = repo.loadAlbumArt(track.uri)
                    if (bmp != null) {
                        binding.ivFullArtwork.setImageBitmap(bmp)
                        binding.ivTabletArtwork?.let { tabArt ->
                            tabArt.setImageBitmap(bmp)
                            tabArt.visibility = View.VISIBLE
                            binding.tabletArtworkFallback?.visibility = View.GONE
                        } ?: run {
                            binding.ivMiniThumb.setImageBitmap(bmp)
                            binding.ivMiniThumb.visibility = View.VISIBLE
                        }
                        hasLoadedArtwork = true
                    } else {
                        binding.ivFullArtwork.setImageDrawable(null)
                        binding.ivMiniThumb.setImageDrawable(null)
                        binding.ivMiniThumb.visibility = View.GONE
                        binding.ivTabletArtwork?.setImageDrawable(null)
                        binding.ivTabletArtwork?.visibility = View.GONE
                        binding.tabletArtworkFallback?.visibility = View.VISIBLE
                        hasLoadedArtwork = false
                    }
                    applyStageModeUi()
                }
            } else {
                hasLoadedArtwork = false
                applyStageModeUi()
            }
        }
        updateQualityDisplay()
    }

    private fun updateQualityDisplay() {
        val item = controller?.currentMediaItem
        val track = item?.let { m -> getCombinedTracks().find { it.id == m.mediaId } }
        val live = PlaybackService.currentLiveSpec
        val isPlaying = controller?.isPlaying == true

        val badge = live.badge().ifBlank { track?.qualityBadge().orEmpty() }.ifBlank { "MONO" }
        val spec = live.detail().ifBlank { track?.specLine().orEmpty() }
        val combined = listOf(badge, spec).filter { it.isNotBlank() }.joinToString(" · ")

        binding.tvFullQualityBadge.text = combined.ifBlank { "READY" }
        binding.tvFullQualityBadge.isSelected = live.isDolby || live.isLossless || track?.isDolby == true || track?.isLossless == true
        binding.tvTabletQualityBadge?.text = combined.ifBlank { "SPATIAL STUDIO" }

        val liveKbps = if (item != null) live.liveBitrateKbps(track?.effectiveBitrateKbps() ?: 0) else 0
        if (liveKbps > 0) {
            val dot = if (isPlaying) "● " else ""
            binding.tvFullLiveBitrate.text = "${dot}即時碼率 $liveKbps kbps"
            currentBitrateHudText = "$liveKbps kbps"
        } else {
            binding.tvFullLiveBitrate.text = "即時碼率 -- kbps"
            currentBitrateHudText = ""
        }

        if (item != null) {
            val artist = item.mediaMetadata.artist?.toString() ?: "未知演出者"
            binding.tvMiniSubtitle.text = listOf(combined, artist).filter { it.isNotBlank() }.joinToString(" · ")
        }
    }

    private fun updatePlayPauseIcons(isPlaying: Boolean) {
        val icon = if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        binding.btnMiniPlayPause.setImageResource(icon)
        binding.btnFullPlayPause.setImageResource(icon)
        binding.btnFullPlayPause.animate().scaleX(0.92f).scaleY(0.92f).setDuration(75L).withEndAction { binding.btnFullPlayPause.animate().scaleX(1f).scaleY(1f).setDuration(110L).start() }.start()
    }

    private fun updateRepeatUi(mode: Int) {
        binding.btnFullRepeat.isSelected = mode != Player.REPEAT_MODE_OFF
        binding.btnFullRepeat.setImageResource(
            if (mode == Player.REPEAT_MODE_ONE) R.drawable.ic_repeat_one else R.drawable.ic_repeat
        )
    }

    private fun updateProgressUi() {
        val c = controller ?: return
        if (isUserSeeking) return
        val dur = c.duration
        val pos = c.currentPosition.coerceAtLeast(0L)
        if (dur > 0L) {
            val prog = ((pos * 1000L) / dur).toInt().coerceIn(0, 1000)
            binding.fullSeekBar.progress = prog
            binding.miniProgress.progress = prog
            binding.tvFullCurrentTime.text = formatTime(pos)
            binding.tvFullTotalTime.text = formatTime(dur)
        } else {
            binding.fullSeekBar.progress = 0
            binding.miniProgress.progress = 0
            binding.tvFullCurrentTime.text = "0:00"
            binding.tvFullTotalTime.text = "0:00"
        }
    }

    private fun checkSleepTimer() {
        if (sleepEndAtMs == 0L) return
        val rem = sleepEndAtMs - System.currentTimeMillis()
        if (rem <= 0L) {
            sleepEndAtMs = 0L
            sleepIndex = 0
            binding.btnFullTimer.text = "定時"
            binding.btnFullTimer.isSelected = false
            controller?.pause()
            Toast.makeText(this, "睡眠定時結束，已自動暫停", Toast.LENGTH_SHORT).show()
        } else {
            val minsLeft = ((rem + 59_999L) / 60_000L).toInt()
            binding.btnFullTimer.text = "${minsLeft}m"
        }
    }

    // --- Library Statistics & Listening Report Dialog ---
    private fun showLibraryStatsDialog() {
        val all = getCombinedTracks()
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_stats, null)
        val dialog = AlertDialog.Builder(this).setView(view).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val tvSub = view.findViewById<TextView>(R.id.tvStatsSubtitle)
        val container = view.findViewById<LinearLayout>(R.id.statsContainer)
        val btnClose = view.findViewById<TextView>(R.id.btnCloseStats)
        btnClose.setOnClickListener { dialog.dismiss() }

        val dp = resources.displayMetrics.density
        val fgColor = ContextCompat.getColor(this, R.color.fg)
        val mutedColor = ContextCompat.getColor(this, R.color.fg_muted)
        val borderColor = ContextCompat.getColor(this, R.color.border)

        val totalMs = all.sumOf { it.durationMs.coerceAtLeast(0L) }
        val totalBytes = all.sumOf { it.fileSizeBytes.coerceAtLeast(0L) }
        val totalHours = totalMs / 3_600_000L
        val remMins = (totalMs % 3_600_000L) / 60_000L
        val sizeStr = if (totalBytes >= 1024L * 1024L * 1024L) {
            String.format("%.2f GB", totalBytes / (1024.0 * 1024.0 * 1024.0))
        } else {
            String.format("%.1f MB", totalBytes / (1024.0 * 1024.0))
        }
        val losslessCnt = all.count { it.isLossless }
        val dolbyCnt = all.count { it.isDolby }
        tvSub.text = "${all.size} 首曲目 · ${totalHours}h ${remMins}m · $sizeStr"

        fun addSectionTitle(title: String, first: Boolean = false) {
            container.addView(TextView(this).apply {
                text = title
                textSize = 11f
                typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
                setTextColor(fgColor)
                setPadding((4 * dp).toInt(), if (first) (2 * dp).toInt() else (14 * dp).toInt(), (4 * dp).toInt(), (6 * dp).toInt())
            })
        }

        // Overview Card
        addSectionTitle("OVERVIEW · 曲庫總覽", first = true)
        val overviewCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_capsule_surface)
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
        }
        val overviewRows = listOf(
            "總曲目數" to "${all.size} 首（最愛 ${favoriteIds.size} 首 · 清單 ${playlists.size + 1} 個）",
            "總聆聽時長" to "${totalHours} 小時 ${remMins} 分鐘",
            "總佔用空間" to sizeStr,
            "高解析／無損" to "$losslessCnt 首無損 · $dolbyCnt 首杜比"
        )
        overviewRows.forEachIndexed { i, (k, v) ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(0, (4 * dp).toInt(), 0, (4 * dp).toInt())
            }
            row.addView(TextView(this).apply { text = k; textSize = 10.5f; setTextColor(mutedColor) })
            row.addView(TextView(this).apply {
                text = v; textSize = 12.5f; setTextColor(fgColor)
                typeface = android.graphics.Typeface.MONOSPACE
            })
            overviewCard.addView(row)
            if (i < overviewRows.lastIndex) {
                overviewCard.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (1 * dp).toInt().coerceAtLeast(1))
                    setBackgroundColor(borderColor)
                })
            }
        }
        container.addView(overviewCard)

        // Format Distribution Bar Chart
        if (all.isNotEmpty()) {
            addSectionTitle("FORMATS · 音訊格式分佈")
            val fmtCard = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundResource(R.drawable.bg_capsule_surface)
                setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
            }
            val groups = all.groupingBy { it.format.ifBlank { "AUDIO" } }.eachCount()
                .entries.sortedByDescending { it.value }.take(6)
            val maxCnt = (groups.firstOrNull()?.value ?: 1).coerceAtLeast(1)
            for ((fmt, cnt) in groups) {
                val pct = (cnt * 100) / all.size
                val hdr = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, (4 * dp).toInt(), 0, (2 * dp).toInt())
                }
                hdr.addView(TextView(this).apply {
                    text = fmt; textSize = 11.5f; setTextColor(fgColor)
                    typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                hdr.addView(TextView(this).apply {
                    text = "$cnt 首 ($pct%)"; textSize = 11f; setTextColor(mutedColor)
                    typeface = android.graphics.Typeface.MONOSPACE
                })
                fmtCard.addView(hdr)

                val barBg = android.widget.FrameLayout(this).apply {
                    layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (5 * dp).toInt()).apply {
                        bottomMargin = (4 * dp).toInt()
                    }
                    setBackgroundColor(borderColor)
                }
                val fillFrac = (cnt.toFloat() / maxCnt).coerceIn(0.05f, 1f)
                val barFill = View(this).apply {
                    setBackgroundColor(fgColor)
                    layoutParams = android.widget.FrameLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT)
                }
                barBg.addView(barFill)
                barBg.post {
                    barFill.layoutParams = android.widget.FrameLayout.LayoutParams(
                        (barBg.width * fillFrac).toInt().coerceAtLeast(6),
                        LinearLayout.LayoutParams.MATCH_PARENT
                    )
                }
                fmtCard.addView(barBg)
            }
            container.addView(fmtCard)
        }

        // Top Played Tracks Ranking
        val topPlayed = all.map { it to repo.getPlayCount(it.id) }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .take(10)
        addSectionTitle("TOP PLAYED · 最常播放排行")
        val topCard = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundResource(R.drawable.bg_capsule_surface)
            setPadding((14 * dp).toInt(), (10 * dp).toInt(), (14 * dp).toInt(), (10 * dp).toInt())
        }
        if (topPlayed.isEmpty()) {
            topCard.addView(TextView(this).apply {
                text = "開始播放音樂後，這裡會統計您的最常播放排行榜"
                textSize = 12f
                setTextColor(mutedColor)
                setPadding(0, (6 * dp).toInt(), 0, (6 * dp).toInt())
            })
        } else {
            topPlayed.forEachIndexed { idx, (trk, cnt) ->
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, (7 * dp).toInt(), 0, (7 * dp).toInt())
                    setOnClickListener {
                        dialog.dismiss()
                        playTrack(trk)
                    }
                }
                row.addView(TextView(this).apply {
                    text = String.format("%02d", idx + 1)
                    textSize = 12f
                    typeface = android.graphics.Typeface.create(android.graphics.Typeface.MONOSPACE, android.graphics.Typeface.BOLD)
                    setTextColor(mutedColor)
                    setPadding(0, 0, (10 * dp).toInt(), 0)
                })
                row.addView(TextView(this).apply {
                    text = trk.title
                    textSize = 12.5f
                    setTextColor(fgColor)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
                })
                row.addView(TextView(this).apply {
                    text = "${cnt}×"
                    textSize = 11.5f
                    typeface = android.graphics.Typeface.MONOSPACE
                    setTextColor(mutedColor)
                    setPadding((8 * dp).toInt(), 0, 0, 0)
                })
                topCard.addView(row)
                if (idx < topPlayed.lastIndex) {
                    topCard.addView(View(this).apply {
                        layoutParams = LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (1 * dp).toInt().coerceAtLeast(1))
                        setBackgroundColor(borderColor)
                    })
                }
            }
        }
        container.addView(topCard)

        dialog.show()
        val dm = resources.displayMetrics
        dialog.window?.setLayout(
            minOf((dm.widthPixels * 0.92f).toInt(), (560 * dp).toInt()),
            (dm.heightPixels * 0.80f).toInt().coerceAtLeast((380 * dp).toInt())
        )
    }

    // --- Track Timestamp Bookmarks ---
    private fun showBookmarksDialog() {
        val c = controller ?: return
        val tid = c.currentMediaItem?.mediaId ?: run {
            Toast.makeText(this, "尚未播放曲目", Toast.LENGTH_SHORT).show()
            return
        }
        val bms = repo.getBookmarks(tid)
        val curPos = c.currentPosition.coerceAtLeast(0L)
        val items = Array(bms.size + 1) { i ->
            if (i == 0) "＋ 在目前位置新增書籤 (${formatTime(curPos)})"
            else "${formatTime(bms[i - 1].first)}  ·  ${bms[i - 1].second}"
        }
        AlertDialog.Builder(this)
            .setTitle("曲目時間書籤 (${bms.size})")
            .setItems(items) { _, which ->
                if (which == 0) {
                    val input = EditText(this).apply {
                        hint = "書籤備註（例如：副歌 / 吉他 Solo）"
                        setSingleLine(true)
                        setPadding(44, 28, 44, 28)
                    }
                    AlertDialog.Builder(this)
                        .setTitle("新增書籤 @ ${formatTime(curPos)}")
                        .setView(input)
                        .setPositiveButton("儲存") { _, _ ->
                            val lbl = input.text.toString().trim().ifEmpty { "書籤 #${bms.size + 1}" }
                            bms.add(curPos to lbl)
                            repo.saveBookmarks(tid, bms)
                            Toast.makeText(this, "已儲存書籤：$lbl (${formatTime(curPos)})", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("取消", null)
                        .show()
                } else {
                    val target = bms[which - 1]
                    c.seekTo(target.first)
                    Toast.makeText(this, "跳轉至 ${formatTime(target.first)} (${target.second})", Toast.LENGTH_SHORT).show()
                }
            }
            .setNeutralButton(if (bms.isNotEmpty()) "清空書籤" else null) { _, _ ->
                repo.saveBookmarks(tid, emptyList())
                Toast.makeText(this, "已清空本曲書籤", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("關閉", null)
            .show()
    }

    // --- Export / Share Playlist Tracklist ---
    private fun sharePlaylist(name: String, tracks: List<Track>) {
        if (tracks.isEmpty()) {
            Toast.makeText(this, "「$name」清單目前為空", Toast.LENGTH_SHORT).show()
            return
        }
        val text = buildString {
            append("#EXTM3U\n# Wusper Music Playlist: $name (${tracks.size} 首)\n\n")
            tracks.forEachIndexed { i, t ->
                val sec = (t.durationMs / 1000L).coerceAtLeast(0L)
                append("#EXTINF:$sec,${t.artist} - ${t.title}\n")
                append("${i + 1}. ${t.title} — ${t.artist} [${t.qualityBadge()}]\n")
            }
        }
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Wusper Music 清單：$name")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        startActivity(Intent.createChooser(intent, "分享或匯出「$name」清單"))
    }

    private fun formatTime(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        return String.format("%d:%02d", sec / 60, sec % 60)
    }
}
