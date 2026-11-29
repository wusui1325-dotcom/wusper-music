package com.wusper.music

import android.Manifest
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.TextWatcher
import android.view.LayoutInflater
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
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
    private var activePlaylistId: String? = null

    private var currentTab = 0 // 0 = all, 1 = favorites, 2 = playlists
    private var searchQuery = ""
    private var isUserSeeking = false
    private var isFullPlayerOpen = false
    private var lastArtTrackId: String? = null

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
            updateQualityDisplay()
            progressHandler.postDelayed(this, 500L)
        }
    }

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) { updatePlayPauseIcons(isPlaying) }
        override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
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

        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        favoriteIds = repo.getFavoriteIds()
        playlists = repo.getPlaylists()
        activePlaylistId = playlists.firstOrNull()?.id

        setupBackHandler()
        setupRecycler()
        setupControls()
        updateThemeIcon()
        updateEqButtonUi()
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

    private fun updateThemeIcon() {
        val res = when (repo.getThemeMode()) {
            MusicRepository.THEME_DARK -> R.drawable.ic_theme
            MusicRepository.THEME_LIGHT -> R.drawable.ic_theme_light
            else -> R.drawable.ic_theme_auto
        }
        binding.btnTheme.setImageResource(res)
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
            onFavoriteClick = { track -> toggleFavorite(track.id) },
            onPlaylistClick = { track -> showPlaylistPickerDialog(track.id) }
        )
        binding.rvTracks.layoutManager = LinearLayoutManager(this)
        binding.rvTracks.adapter = adapter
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
        binding.btnImport.setOnClickListener { openDocumentsLauncher.launch(arrayOf("audio/*")) }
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

        binding.tabAll.isSelected = true
        binding.tabAll.setOnClickListener { selectTab(0) }
        binding.tabFavorites.setOnClickListener { selectTab(1) }
        binding.tabPlaylists.setOnClickListener { selectTab(2) }

        binding.btnNewPlaylist.setOnClickListener { showCreatePlaylistDialog(null) }
        binding.btnRenamePlaylist.setOnClickListener {
            val pl = getActivePlaylist() ?: return@setOnClickListener
            showRenamePlaylistDialog(pl)
        }
        binding.btnDeletePlaylist.setOnClickListener {
            val pl = getActivePlaylist() ?: return@setOnClickListener
            AlertDialog.Builder(this)
                .setTitle("刪除播放清單")
                .setMessage("確定要刪除「${pl.name}」嗎？（不會刪除裝置內的音訊檔案）")
                .setPositiveButton("刪除") { _, _ ->
                    playlists.removeAll { it.id == pl.id }
                    activePlaylistId = playlists.firstOrNull()?.id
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
        binding.btnMiniPlayPause.setOnClickListener { togglePlayPause() }
        binding.btnMiniNext.setOnClickListener { controller?.seekToNextMediaItem() }

        // Full-Screen Player actions
        binding.btnCollapseFull.setOnClickListener { closeFullPlayer() }
        binding.btnFullEqTop.setOnClickListener { showEqDialog() }
        binding.btnFullEqChip.setOnClickListener { showEqDialog() }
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
            controller?.setPlaybackSpeed(spd)
            binding.btnFullSpeed.text = String.format("%.2g×", spd)
            binding.btnFullSpeed.isSelected = spd != 1.0f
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

    // --- Playlist Management ---
    private fun getActivePlaylist(): Playlist? = playlists.find { it.id == activePlaylistId }

    private fun renderPlaylistBar() {
        val visible = currentTab == 2
        binding.playlistBar.visibility = if (visible) View.VISIBLE else View.GONE
        if (!visible) return

        if (playlists.isNotEmpty() && getActivePlaylist() == null) {
            activePlaylistId = playlists.first().id
        }
        val activePl = getActivePlaylist()
        binding.btnRenamePlaylist.visibility = if (activePl != null) View.VISIBLE else View.GONE
        binding.btnDeletePlaylist.visibility = if (activePl != null) View.VISIBLE else View.GONE

        binding.playlistPillsContainer.removeAllViews()
        val combinedIds = getCombinedTracks().map { it.id }.toSet()

        for (pl in playlists) {
            val validCount = pl.trackIds.count { combinedIds.contains(it) }
            val pill = TextView(this).apply {
                text = "${pl.name} ($validCount)"
                textSize = 12f
                isSelected = pl.id == activePlaylistId
                setPadding(28, 12, 28, 12)
                setBackgroundResource(R.drawable.bg_pill_selectable)
                setTextColor(ContextCompat.getColorStateList(this@MainActivity, R.color.selector_pill_text))
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.marginEnd = 14
                layoutParams = lp
                setOnClickListener {
                    activePlaylistId = pl.id
                    renderPlaylistBar()
                    refreshDisplayedTracks()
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
        if (playlists.isEmpty()) {
            showCreatePlaylistDialog(trackId)
            return
        }
        val names = playlists.map { it.name }.toTypedArray()
        val checked = playlists.map { it.trackIds.contains(trackId) }.toBooleanArray()

        AlertDialog.Builder(this)
            .setTitle("加入播放清單")
            .setMultiChoiceItems(names, checked) { _, which, isChecked ->
                val pl = playlists[which]
                if (isChecked) {
                    if (!pl.trackIds.contains(trackId)) pl.trackIds.add(trackId)
                } else {
                    pl.trackIds.remove(trackId)
                }
                repo.savePlaylists(playlists)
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
        binding.fullPlayerOverlay.visibility = View.VISIBLE
        binding.fullPlayerOverlay.translationY = binding.root.height.toFloat().coerceAtLeast(600f)
        binding.fullPlayerOverlay.alpha = 0f
        binding.fullPlayerOverlay.animate().translationY(0f).alpha(1f).setDuration(240L).start()
        updateNowPlayingFromController()
        updateQualityDisplay()
    }

    private fun closeFullPlayer() {
        if (!isFullPlayerOpen) return
        isFullPlayerOpen = false
        binding.fullPlayerOverlay.animate()
            .translationY(binding.root.height.toFloat().coerceAtLeast(600f))
            .alpha(0f)
            .setDuration(200L)
            .withEndAction { binding.fullPlayerOverlay.visibility = View.GONE }
            .start()
    }

    private fun showEqDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_eq, null)
        val dialog = AlertDialog.Builder(this).setView(view).create()
        dialog.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))

        val btnToggle = view.findViewById<TextView>(R.id.btnEqMasterToggle)
        val presetContainer = view.findViewById<LinearLayout>(R.id.eqPresetRow)
        val bandContainer = view.findViewById<LinearLayout>(R.id.eqBandsContainer)
        val btnReset = view.findViewById<TextView>(R.id.btnEqReset)
        val btnDone = view.findViewById<TextView>(R.id.btnEqDone)

        val presetViews = mutableListOf<TextView>()
        val sliders = mutableListOf<SeekBar>()
        val valLabels = mutableListOf<TextView>()

        fun syncDialogUi() {
            btnToggle.text = if (AudioEqEngine.enabled) "開啟" else "關閉"
            btnToggle.isSelected = AudioEqEngine.enabled
            presetViews.forEachIndexed { idx, tv -> tv.isSelected = AudioEqEngine.presetIndex == idx }
            sliders.forEachIndexed { idx, sb ->
                val g = AudioEqEngine.gainsDb[idx]
                sb.progress = ((g + 12f) * 2f).toInt().coerceIn(0, 48)
                valLabels[idx].text = String.format("%+.1f dB", g)
            }
            updateEqButtonUi()
        }

        AudioEqEngine.presets.forEachIndexed { idx, preset ->
            val pill = TextView(this).apply {
                text = preset.name
                textSize = 12f
                setPadding(28, 14, 28, 14)
                setBackgroundResource(R.drawable.bg_pill_selectable)
                setTextColor(ContextCompat.getColorStateList(this@MainActivity, R.color.selector_pill_text))
                val lp = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                )
                lp.marginEnd = 14
                layoutParams = lp
                setOnClickListener {
                    AudioEqEngine.applyPreset(this@MainActivity, idx)
                    syncDialogUi()
                }
            }
            presetViews.add(pill)
            presetContainer.addView(pill)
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
                        presetViews.forEach { it.isSelected = false }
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

        btnToggle.setOnClickListener { AudioEqEngine.setEnabled(this, !AudioEqEngine.enabled); syncDialogUi() }
        btnReset.setOnClickListener { AudioEqEngine.applyPreset(this, 0); syncDialogUi() }
        btnDone.setOnClickListener { dialog.dismiss() }

        syncDialogUi()
        dialog.show()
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
                val pl = getActivePlaylist()
                if (pl == null) emptyList()
                else pl.trackIds.mapNotNull { tid -> combined.find { it.id == tid } }
            }
            else -> combined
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
        return list
    }

    private fun refreshDisplayedTracks() {
        val filtered = getFilteredTracks()
        val activeId = controller?.currentMediaItem?.mediaId
        adapter.submit(filtered, activeId, favoriteIds)
        binding.tvEmpty.visibility = if (filtered.isEmpty()) View.VISIBLE else View.GONE
        binding.tvEmpty.text = when {
            currentTab == 2 && getActivePlaylist() == null -> "尚無播放清單\n點擊上方「新建」建立專屬清單"
            currentTab == 2 -> "此播放清單尚無曲目\n在「全部」點擊歌曲右側的清單圖示即可加入"
            else -> "尚未找到音樂檔案\n點擊右上角匯入本機無損／杜比／MP3 音訊，或重新掃描"
        }
        binding.tabAll.text = "全部 (${getCombinedTracks().size})"
        binding.tabFavorites.text = "最愛 (${favoriteIds.size})"
        binding.tabPlaylists.text = "清單 (${playlists.size})"
    }

    private fun toggleFavorite(id: String) {
        if (favoriteIds.contains(id)) favoriteIds.remove(id) else favoriteIds.add(id)
        repo.saveFavoriteIds(favoriteIds)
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
            binding.tvMiniTitle.text = "尚未播放曲目"
            binding.tvMiniSubtitle.text = "點選曲目或匯入音訊即可開始"
            binding.tvFullTitle.text = "尚未播放曲目"
            binding.tvFullArtist.text = "點選曲目或匯入音訊即可開始"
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
                        binding.ivFullArtwork.visibility = View.VISIBLE
                        binding.ivFullArtPlaceholder.visibility = View.GONE
                    } else {
                        binding.ivFullArtwork.setImageDrawable(null)
                        binding.ivFullArtwork.visibility = View.GONE
                        binding.ivFullArtPlaceholder.visibility = View.VISIBLE
                    }
                }
            }
        }
        updateQualityDisplay()
    }

    private fun updateQualityDisplay() {
        val item = controller?.currentMediaItem
        val track = item?.let { m -> getCombinedTracks().find { it.id == m.mediaId } }
        val live = PlaybackService.currentLiveSpec

        val badge = live.badge().ifBlank { track?.qualityBadge().orEmpty() }.ifBlank { "MONO" }
        val spec = live.detail().ifBlank { track?.specLine().orEmpty() }
        val combined = listOf(badge, spec).filter { it.isNotBlank() }.joinToString(" · ")

        binding.tvFullQualityBadge.text = combined.ifBlank { "READY" }
        binding.tvFullQualityBadge.isSelected = live.isDolby || live.isLossless || track?.isDolby == true || track?.isLossless == true

        if (item != null) {
            val artist = item.mediaMetadata.artist?.toString() ?: "未知演出者"
            binding.tvMiniSubtitle.text = listOf(combined, artist).filter { it.isNotBlank() }.joinToString(" · ")
        }
    }

    private fun updatePlayPauseIcons(isPlaying: Boolean) {
        val icon = if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        binding.btnMiniPlayPause.setImageResource(icon)
        binding.btnFullPlayPause.setImageResource(icon)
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

    private fun formatTime(ms: Long): String {
        val sec = (ms / 1000L).coerceAtLeast(0L)
        return String.format("%d:%02d", sec / 60, sec % 60)
    }
}
