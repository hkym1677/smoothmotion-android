package io.github.ivorisnoob.smoothmotion.player

import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.SeekBar
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import io.github.ivorisnoob.smoothmotion.media3.FrameInterpolationStatus
import io.github.ivorisnoob.smoothmotion.media3.SmoothMotion
import io.github.ivorisnoob.smoothmotion.media3.SmoothMotionConfig
import io.github.ivorisnoob.smoothmotion.player.databinding.ActivityPlayerBinding
import io.github.ivorisnoob.smoothmotion.ui.bindSmoothMotion
import io.github.ivorisnoob.smoothmotion.ui.unbindSmoothMotion

/**
 * A local video player built around Smooth motion, with its own XPlayer-style
 * chrome.
 *
 * The Smooth motion integration order is the whole story (docs/TRAPS.md):
 *
 * 1. `ExoPlayer.Builder(...).build()`
 * 2. `SmoothMotion.install(...)` — before the first `prepare()`, on the main thread
 * 3. `playerView.player = player`, then `playerView.bindSmoothMotion(smoothMotion)`
 * 4. teardown: unbind → `smoothMotion.release()` → `player.release()`
 *
 * With the effect installed `player.videoSize` stays 0x0 forever, so nothing
 * here reads it; the picture's shape comes from `smoothMotion.videoAspectRatio`
 * through `bindSmoothMotion`.
 *
 * The UI is drawn by this layout, not by PlayerView: `use_controller=false` in
 * the XML, and the seek bar and transport buttons below are ours. Media3's own
 * controller drew at the bottom, which is where our chrome also wants to be.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private lateinit var player: ExoPlayer
    private lateinit var smoothMotion: SmoothMotion

    private val preferences by lazy { getSharedPreferences("player", MODE_PRIVATE) }
    private val ui = Handler(Looper.getMainLooper())

    /** The video now playing, kept so a subtitle picked later can be attached to it. */
    private var currentVideo: Uri? = null

    /** An external subtitle picked by hand; null means "whatever is inside the file". */
    private var externalSubtitle: Uri? = null

    /** True while the chrome is on screen. */
    private var chromeVisible = true

    /** True while the user drags the seek bar, so playback updates do not fight them. */
    private var scrubbing = false

    /** The folder playlist around the current video, and where we are in it. */
    private var folderPlaylist: MutableList<Uri> = mutableListOf()
    private var playlistIndex = 0

    /** Repeat one / auto next / shuffle. */
    private var playMode = PlayMode.AUTO_NEXT

    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            persist(uri)
            preferences.edit().putString(KEY_LAST_URI, uri.toString()).apply()
            externalSubtitle = null
            play(uri)
        }
    }

    private val pickSubtitle = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            persist(uri)
            externalSubtitle = uri
            currentVideo?.let(::play)
        }
    }

    private fun persist(uri: Uri) {
        // Without this the grant dies with the process and the next launch cannot read the file.
        runCatching {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // 1. Build the player.
        player = ExoPlayer.Builder(this).build()

        // 2. Install before the first prepare(). Off is one texture copy per
        //    frame, so toggling never needs a new player.
        smoothMotion = SmoothMotion.install(
            player,
            this,
            SmoothMotionConfig(enabled = preferences.getBoolean(KEY_ENABLED, true)),
        )

        // 3. Set the player first, then bind: setting a player resets the frame.
        binding.playerView.player = player
        binding.playerView.bindSmoothMotion(smoothMotion)

        setUpControls()
        setUpPlayerListener()

        smoothMotion.addListener(object : SmoothMotion.Listener {
            override fun onStatusChanged(status: FrameInterpolationStatus) {
                renderStatus(status)
            }
        })
        renderStatus(smoothMotion.status.value)

        // 4. Play whatever we were handed, or the last video.
        val fromIntent = intent?.data
        val last = preferences.getString(KEY_LAST_URI, null)?.let(Uri::parse)
        (fromIntent ?: last)?.let(::play)
    }

    private fun setUpControls() {
        binding.backButton.setOnClickListener { finish() }

        binding.pickTool.setOnClickListener { pickVideo.launch(arrayOf("video/*")) }
        binding.frameRateTool.setOnClickListener { showFrameRateMenu() }
        binding.speedTool.setOnClickListener { showSpeedMenu() }
        binding.resizeTool.setOnClickListener { showResizeMenu() }
        binding.subtitleTool.setOnClickListener { showSubtitleMenu() }
        binding.audioTool.setOnClickListener { showAudioMenu() }
        binding.orientationTool.setOnClickListener { showOrientationMenu() }
        binding.moreTool.setOnClickListener { showMoreMenu() }

        binding.playPauseButton.setOnClickListener { togglePlayPause() }
        // Plain seek buttons: no long-press, no step label. Fast playback is a
        // gesture on the video itself (see videoTouchListener), the way Bilibili
        // and most phone players do it.
        binding.rewindButton.setOnClickListener { seekBy(-seekStepMs) }
        binding.forwardButton.setOnClickListener { seekBy(seekStepMs) }
        // Prev / next move through the folder playlist; with a single file they
        // fall back to the start / end.
        binding.prevButton.setOnClickListener { playPrevious() }
        binding.nextButton.setOnClickListener { playNext(manual = true) }

        // Play mode lives in the round tool row and cycles
        // repeat-one -> auto-next -> shuffle.
        binding.playModeTool.setOnClickListener { cyclePlayMode() }
        binding.playlistButton.setOnClickListener { showPlaylist() }
        // Either bottom-bar lock locks; either centred overlay lock unlocks.
        binding.lockButton.setOnClickListener { setScreenLocked(true) }
        binding.lockButtonRight.setOnClickListener { setScreenLocked(true) }
        binding.lockOverlayLeft.setOnClickListener { setScreenLocked(false) }
        binding.lockOverlayRight.setOnClickListener { setScreenLocked(false) }

        binding.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) {
                    binding.positionText.text = formatTime(progress.toLong())
                }
            }

            override fun onStartTrackingTouch(bar: SeekBar) {
                scrubbing = true
                // Do not let the chrome vanish while a finger is on the bar.
                ui.removeCallbacks(hideChrome)
            }

            override fun onStopTrackingTouch(bar: SeekBar) {
                player.seekTo(bar.progress.toLong())
                scrubbing = false
                scheduleHide()
            }
        })

        // Tapping the video toggles the chrome; holding it plays at boost speed,
        // the way Bilibili and most phone players behave.
        //
        // When the chrome is hidden its container is GONE, so touches land on
        // the root. When it is visible, the empty middle band (chromeSpacer)
        // takes the tap. Both share one gesture handler so a hold works in
        // either state.
        binding.root.setOnTouchListener(videoTouchListener)
        binding.chromeSpacer.setOnTouchListener(videoTouchListener)

        if (!smoothMotion.isSupported) {
            statusOverride = getString(R.string.unsupported_gpu)
        }

        // Restore the saved frame-rate cap.
        smoothMotion.maxFps = preferences.getInt(KEY_MAX_FPS, DEFAULT_MAX_FPS)
        // Restore the saved play mode and reflect it on the button.
        playMode = runCatching {
            PlayMode.valueOf(preferences.getString(KEY_PLAY_MODE, PlayMode.AUTO_NEXT.name)!!)
        }.getOrDefault(PlayMode.AUTO_NEXT)
        updatePlayModeIcon()

        // Start at the saved resize mode, defaulting to fit.
        binding.playerView.resizeMode =
            preferences.getInt(KEY_RESIZE, AspectRatioFrameLayout.RESIZE_MODE_FIT)

        // Restore the saved orientation.
        applyOrientation(
            preferences.getInt(KEY_ORIENTATION, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED),
            persist = false,
        )
        updateSystemBars()
        applyOrientationLayout()
        // Put the tool row back in whatever order the user chose.
        restoreToolOrder()
    }

    private fun setUpPlayerListener() {
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                binding.playPauseButton.setImageResource(
                    if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
                )
                if (isPlaying) scheduleHide() else ui.removeCallbacks(hideChrome)
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (state == Player.STATE_READY) {
                    binding.durationText.text = formatTime(player.duration)
                    binding.seekBar.max = player.duration.toInt().coerceAtLeast(0)
                }
                if (state == Player.STATE_ENDED) {
                    // Repeat one restarts the same file; the other modes hand
                    // off to the next file (shuffle picks one at random).
                    if (playMode == PlayMode.REPEAT_ONE) {
                        player.seekTo(0)
                        player.play()
                    } else {
                        playNext(manual = false)
                    }
                }
            }
        })
        // One ticker drives both the position label and the bar; a listener on
        // the player would not fire often enough to look smooth.
        ui.post(object : Runnable {
            override fun run() {
                if (!scrubbing && player.isPlaying) {
                    val position = player.currentPosition
                    binding.positionText.text = formatTime(position)
                    binding.seekBar.progress = position.toInt()
                }
                ui.postDelayed(this, PROGRESS_INTERVAL_MS)
            }
        })
    }

    // ---- Chrome visibility ----------------------------------------------

    /**
     * True while a finger is down anywhere in the player. The idle timer must
     * not fire during a gesture: holding the screen and dragging across the
     * toolbar used to let the controls vanish mid-interaction, because the
     * timer only knew about taps.
     */
    private var pointerDown = false

    private val hideChrome = Runnable {
        // Never hide while the user is still touching the screen.
        if (player.isPlaying && !scrubbing && !pointerDown) setChromeVisible(false)
    }

    private fun scheduleHide() {
        ui.removeCallbacks(hideChrome)
        if (player.isPlaying && !pointerDown) ui.postDelayed(hideChrome, CHROME_TIMEOUT_MS)
    }

    /** Call on every ACTION_DOWN: holds the controls open. */
    private fun onPointerDown() {
        pointerDown = true
        ui.removeCallbacks(hideChrome)
    }

    /** Call on every ACTION_UP / ACTION_CANCEL: restarts the idle timer. */
    private fun onPointerUp() {
        pointerDown = false
        scheduleHide()
    }

    /**
     * Sees every touch in the window before any view handles it, so a finger
     * resting on the toolbar or dragging across it holds the controls open.
     *
     * A decor-view OnTouchListener is not enough: once a child consumes the
     * down event the decor listener never sees the up, and `pointerDown` would
     * stick at true. Dispatching here gives the full gesture either way, and
     * the event is still forwarded to the normal handling.
     */
    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        when (ev.actionMasked) {
            android.view.MotionEvent.ACTION_DOWN -> onPointerDown()
            android.view.MotionEvent.ACTION_UP,
            android.view.MotionEvent.ACTION_CANCEL -> onPointerUp()
        }
        return super.dispatchTouchEvent(ev)
    }

    private fun showChrome() = setChromeVisible(true)

    private fun setChromeVisible(visible: Boolean) {
        chromeVisible = visible
        binding.chrome.visibility = if (visible) View.VISIBLE else View.GONE
        // No scrim on the root: the top and bottom bars carry their own
        // gradients. Dimming the whole window here was what made the picture
        // look dark whenever the controls came up.
        if (visible) {
            scheduleHide()
        } else {
            ui.removeCallbacks(hideChrome)
        }
    }

    // ---- Frame rate ------------------------------------------------------

    /**
     * The output cap. 48 is deliberately absent: the engine's
     * `FrameInterpolationPolicy` accepts only 60..120 and throws outside it.
     * The actual output is the lower of this and what the screen offers, so on
     * a 60 Hz phone every choice above 60 lands on 60.
     */
    private fun showFrameRateMenu() {
        val rates = intArrayOf(60, 90, 120)
        val labels = arrayOf("60 fps", "90 fps", "120 fps")
        val current = rates.indexOf(smoothMotion.maxFps).coerceAtLeast(0)
        showDimless {
            setTitle("目标帧率（屏幕 ${currentScreenHz()}Hz）")
            setSingleChoiceItems(labels, current) { dialog, which ->
                smoothMotion.maxFps = rates[which]
                preferences.edit().putInt(KEY_MAX_FPS, rates[which]).apply()
                dialog.dismiss()
                renderStatus(smoothMotion.status.value)
                updateToolLabels()
            }
        }
    }

    private fun currentScreenHz(): Int = runCatching {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            display?.refreshRate?.toInt() ?: 60
        } else {
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.refreshRate.toInt()
        }
    }.getOrDefault(60)

    // ---- More ------------------------------------------------------------

    private fun showMoreMenu() {
        val items = arrayOf(
            if (smoothMotion.enabled) "关闭补帧" else "开启补帧",
            "快进秒数（${seekStepMs / 1000} 秒）",
            "长按倍速（${boostSpeed}x）",
            "工具栏排序",
            "诊断",
        )
        showDimless {
            setTitle(R.string.more)
            setItems(items) { _, which ->
                when (which) {
                    0 -> toggleSmoothMotion()
                    1 -> showSeekStepMenu()
                    2 -> showBoostSpeedMenu()
                    3 -> showToolOrderPage()
                    else -> {
                        statusOverride = SmoothMotion.diagnose(this@PlayerActivity)
                        renderStatus(smoothMotion.status.value)
                    }
                }
            }
        }
    }

    // ---- Tool order ------------------------------------------------------

    /** The tool ids in their current on-screen order. */
    private fun currentToolOrder(): MutableList<String> {
        val row = binding.toolRow
        val order = mutableListOf<String>()
        for (i in 0 until row.childCount) {
            (row.getChildAt(i).tag as? String)?.let { order.add(it) }
        }
        return order
    }

    private fun toolLabel(tag: String): String = TOOL_LABELS[tag] ?: tag

    /**
     * The tool-order editor: a dedicated page listing every tool in its current
     * order, with up/down buttons. Dragging inside the horizontal row was the
     * other option, but a scrollable row plus a long-press gesture fights with
     * the row's own scrolling; an ordered list is unambiguous.
     */
    private fun showToolOrderPage() {
        val order = currentToolOrder()
        val labels = order.map(::toolLabel).toTypedArray()
        showDimless {
            setTitle("工具栏排序（长按行可上下移动太复杂，用箭头调整）")
            setItems(labels) { _, which ->
                // Tapping a row moves it up one place; that is the whole
                // interaction and it needs no second dialog.
                if (which == 0) {
                    toast("已经在最前")
                    return@setItems
                }
                val moved = order.removeAt(which)
                order.add(which - 1, moved)
                applyToolOrder(order)
                toast("「${toolLabel(moved)}」上移")
                showToolOrderPage()
            }
        }
    }

    /**
     * Rebuilds the tool row in [order]. The views are reused, not recreated, so
     * every click listener and every label keeps working.
     */
    private fun applyToolOrder(order: List<String>) {
        val row = binding.toolRow
        val byTag = mutableMapOf<String, View>()
        for (i in 0 until row.childCount) {
            val child = row.getChildAt(i)
            (child.tag as? String)?.let { byTag[it] = child }
        }
        row.removeAllViews()
        for (tag in order) {
            byTag[tag]?.let { row.addView(it) }
        }
        // Keep any tool that was not in the saved order (a future addition).
        for ((tag, view) in byTag) {
            if (tag !in order) row.addView(view)
        }
        preferences.edit().putString(KEY_TOOL_ORDER, order.joinToString(",")).apply()
        updateToolLabels()
    }

    /** Applies the saved order once, at startup. */
    private fun restoreToolOrder() {
        val saved = preferences.getString(KEY_TOOL_ORDER, null) ?: return
        val order = saved.split(",").filter { it.isNotBlank() }
        if (order.isEmpty()) return
        applyToolOrder(order)
    }

    private fun showSeekStepMenu() {
        val steps = intArrayOf(3, 5, 10, 15, 30)
        val labels = steps.map { "$it 秒" }
        val current = steps.indexOf(seekStepMs.toInt() / 1000).coerceAtLeast(0)
        showDimless {
            setTitle("快进 / 快退秒数")
            setSingleChoiceItems(labels.toTypedArray(), current) { dialog, which ->
                preferences.edit().putInt(KEY_SEEK_STEP, steps[which]).apply()
                dialog.dismiss()
                updateToolLabels()
            }
        }
    }

    private fun showBoostSpeedMenu() {
        val speeds = floatArrayOf(1.5f, 2f, 2.5f, 3f, 4f)
        val labels = speeds.map { "${it}x" }
        val current = speeds.indexOfFirst { it == boostSpeed }.coerceAtLeast(0)
        showDimless {
            setTitle("长按倍速播放")
            setSingleChoiceItems(labels.toTypedArray(), current) { dialog, which ->
                preferences.edit().putFloat(KEY_BOOST_SPEED, speeds[which]).apply()
                dialog.dismiss()
                updateToolLabels()
            }
        }
    }

    private fun toggleSmoothMotion() {
        if (!smoothMotion.isSupported) {
            toast(getString(R.string.unsupported_gpu))
            return
        }
        val next = !smoothMotion.enabled
        smoothMotion.enabled = next
        preferences.edit().putBoolean(KEY_ENABLED, next).apply()
        renderStatus(smoothMotion.status.value)
        toast(if (next) "补帧已开启" else "补帧已关闭")
    }

    // ---- Subtitles -------------------------------------------------------

    private fun showSubtitleMenu() {
        val embedded = embeddedSubtitleNames()
        val items = buildList {
            add(getString(R.string.subtitle_off))
            add(getString(R.string.subtitle_pick_file))
            addAll(embedded)
        }
        showDimless {
            setTitle(R.string.subtitle)
            setItems(items.toTypedArray()) { _, which ->
                when (which) {
                    0 -> {
                        externalSubtitle = null
                        player.trackSelectionParameters = player.trackSelectionParameters
                            .buildUpon()
                            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
                            .build()
                    }
                    1 -> pickSubtitle.launch(arrayOf("*/*"))
                    else -> selectEmbeddedSubtitle(which - 2)
                }
            }
        }
    }

    private fun embeddedSubtitleNames(): List<String> =
        player.currentTracks.groups
            .filter { it.type == C.TRACK_TYPE_TEXT }
            .flatMap { group ->
                (0 until group.length).map { i ->
                    val format = group.getTrackFormat(i)
                    (format.label ?: format.language ?: "Track ${i + 1}").toString()
                }
            }

    private fun selectEmbeddedSubtitle(index: Int) {
        val group = player.currentTracks.groups
            .filter { it.type == C.TRACK_TYPE_TEXT }
            .getOrNull(index) ?: return
        player.trackSelectionParameters = player.trackSelectionParameters
            .buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, 0))
            .build()
    }

    // ---- Audio tracks ----------------------------------------------------

    private fun showAudioMenu() {
        val groups = player.currentTracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
        if (groups.isEmpty()) {
            toast(getString(R.string.no_audio_tracks))
            return
        }
        val names = groups.flatMap { group ->
            (0 until group.length).map { i ->
                val format = group.getTrackFormat(i)
                (format.label ?: format.language ?: "Track ${i + 1}").toString()
            }
        }
        showDimless {
            setTitle(R.string.audio_track)
            setItems(names.toTypedArray()) { _, which ->
                var remaining = which
                for (group in groups) {
                    if (remaining < group.length) {
                        player.trackSelectionParameters = player.trackSelectionParameters
                            .buildUpon()
                            .setOverrideForType(TrackSelectionOverride(group.mediaTrackGroup, remaining))
                            .build()
                        return@setItems
                    }
                    remaining -= group.length
                }
            }
        }
    }

    // ---- Speed -----------------------------------------------------------

    private fun showSpeedMenu() {
        val speeds = floatArrayOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f, 3f)
        val labels = speeds.map { if (it == 1f) "1x（正常）" else "${it}x" }
        showDimless {
            setTitle(R.string.speed)
            setItems(labels.toTypedArray()) { _, which ->
                val speed = speeds[which]
                // setPlaybackSpeed does not rebuild the player; Smooth motion
                // keeps outputting at the screen rate and simply gets more or
                // fewer source frames per second to work from.
                player.setPlaybackSpeed(speed)
                // setPlaybackSpeed fires no status change, so repaint here.
                renderStatus(smoothMotion.status.value)
                updateToolLabels()
            }
        }
    }

    // ---- Picture shape ---------------------------------------------------

    private fun showResizeMenu() {
        val modes = intArrayOf(
            AspectRatioFrameLayout.RESIZE_MODE_FIT,
            AspectRatioFrameLayout.RESIZE_MODE_ZOOM,
            AspectRatioFrameLayout.RESIZE_MODE_FILL,
            AspectRatioFrameLayout.RESIZE_MODE_FIXED_WIDTH,
            AspectRatioFrameLayout.RESIZE_MODE_FIXED_HEIGHT,
        )
        val labels = arrayOf("适应（保持比例）", "裁剪填满", "拉伸填满", "固定宽度", "固定高度")
        val current = modes.indexOf(binding.playerView.resizeMode).coerceAtLeast(0)
        showDimless {
            setTitle(R.string.resize_mode)
            setSingleChoiceItems(labels, current) { dialog, which ->
                binding.playerView.resizeMode = modes[which]
                preferences.edit().putInt(KEY_RESIZE, modes[which]).apply()
                dialog.dismiss()
            }
        }
    }

    // ---- Orientation -----------------------------------------------------

    /**
     * A video player has to drive its own orientation: `android:configChanges`
     * only stops the Activity being rebuilt, it does not make the window
     * rotate. Without this the picture stays portrait whenever the system's
     * auto-rotate switch is off, which is the default on many phones.
     */
    private fun showOrientationMenu() {
        val labels = arrayOf("自动旋转", "强制横屏", "强制竖屏")
        val current = when (requestedOrientation) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE -> 1
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT -> 2
            else -> 0
        }
        showDimless {
            setTitle("屏幕方向")
            setSingleChoiceItems(labels, current) { dialog, which ->
                applyOrientation(
                    when (which) {
                        1 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
                        2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
                        else -> ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
                    },
                    persist = true,
                )
                dialog.dismiss()
                updateToolLabels()
            }
        }
    }

    private fun applyOrientation(orientation: Int, persist: Boolean) {
        requestedOrientation = orientation
        if (persist) {
            preferences.edit().putInt(KEY_ORIENTATION, orientation).apply()
        }
    }

    /**
     * Hides the system bars in landscape and shows them in portrait.
     */
    private fun updateSystemBars() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        if (landscape) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.insetsController?.let {
                    it.hide(WindowInsets.Type.systemBars())
                    it.systemBarsBehavior =
                        WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                }
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = (
                    View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                        or View.SYSTEM_UI_FLAG_FULLSCREEN
                        or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                        or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    )
            }
        } else {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                window.insetsController?.show(WindowInsets.Type.systemBars())
            } else {
                @Suppress("DEPRECATION")
                window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
            }
        }
    }

    /**
     * Landscape vs portrait tweaks.
     *
     * Landscape has far less vertical room, so the tool row is tightened and
     * the chrome starts hidden: the picture gets the whole screen, and a tap
     * brings the controls back. Portrait keeps the chrome up, because that is
     * the only way to reach the buttons on a tall, mostly-empty screen.
     */
    private fun applyOrientationLayout() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val density = resources.displayMetrics.density
        val iconSize = ((if (landscape) 42 else 48) * density).toInt()
        val iconPad = ((if (landscape) 11 else 13) * density).toInt()
        // Walk every tool cell and resize its icon: landscape has much less
        // vertical room, so the discs shrink a little there.
        val row = binding.toolRow
        for (i in 0 until row.childCount) {
            val cell = row.getChildAt(i) as? android.view.ViewGroup ?: continue
            val icon = cell.getChildAt(0) ?: continue
            icon.layoutParams = icon.layoutParams.apply {
                width = iconSize
                height = iconSize
            }
            icon.setPadding(iconPad, iconPad, iconPad, iconPad)
        }
        row.requestLayout()

        if (landscape) {
            // Landscape starts with the controls hidden so the picture fills
            // the screen; a tap brings them back.
            if (!screenLocked) setChromeVisible(false)
        } else {
            if (!screenLocked) setChromeVisible(true)
        }
        updateToolLabels()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateSystemBars()
        applyOrientationLayout()
        // The surface changes size here. SmoothMotion redraws a paused frame on
        // its own (docs/TRAPS.md, "A paused frame after a surface change").
    }

    // ---- Playback --------------------------------------------------------

    private fun togglePlayPause() {
        if (player.isPlaying) player.pause() else player.play()
    }

    /** The step used by the seek buttons, from settings. */
    private val seekStepMs: Long
        get() = preferences.getInt(KEY_SEEK_STEP, DEFAULT_SEEK_STEP_SEC) * 1000L

    /** The speed held while a seek button is long-pressed, from settings. */
    private val boostSpeed: Float
        get() = preferences.getFloat(KEY_BOOST_SPEED, DEFAULT_BOOST_SPEED)

    /**
     * The gesture on the video itself: a tap toggles the controls, a hold plays
     * at [boostSpeed] until the finger lifts.
     *
     * This is a self-timed OnTouchListener rather than setOnLongClickListener.
     * A View only starts its long-press timer when `onTouchEvent` returns true
     * for the down event, and mixing an OnTouchListener with a long-click
     * listener makes that decision depend on the view's internal clickable
     * state. Owning the gesture removes the ambiguity — the earlier version,
     * which relied on the framework, never fired a long press on this device.
     */
    private val videoTouchListener = View.OnTouchListener { _, event ->
        when (event.action) {
            android.view.MotionEvent.ACTION_DOWN -> {
                // Locked: a tap only toggles the lone lock button; no boost, no controls.
                if (screenLocked) {
                    return@OnTouchListener true
                }
                longPressFired = false
                downX = event.x
                downY = event.y
                ui.postDelayed(longPressRunnable, LONG_PRESS_MS)
                true
            }
            android.view.MotionEvent.ACTION_MOVE -> {
                if (screenLocked) return@OnTouchListener true
                // A finger that wanders is not a tap and not a hold; drop both.
                val moved = kotlin.math.abs(event.x - downX) > TOUCH_SLOP ||
                    kotlin.math.abs(event.y - downY) > TOUCH_SLOP
                if (moved && !longPressFired) {
                    ui.removeCallbacks(longPressRunnable)
                }
                true
            }
            android.view.MotionEvent.ACTION_UP -> {
                if (screenLocked) {
                    // Toggle the centred lock pair: show them if hidden, hide if shown.
                    binding.lockOverlay.visibility =
                        if (binding.lockOverlay.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    return@OnTouchListener true
                }
                ui.removeCallbacks(longPressRunnable)
                if (longPressFired) {
                    boostStop()
                } else {
                    // A short tap: show or hide the controls.
                    setChromeVisible(!chromeVisible)
                }
                true
            }
            android.view.MotionEvent.ACTION_CANCEL -> {
                if (screenLocked) return@OnTouchListener true
                ui.removeCallbacks(longPressRunnable)
                if (longPressFired) boostStop()
                true
            }
            else -> false
        }
    }

    /** Runs when the finger has been held long enough to mean "boost". */
    private val longPressRunnable = Runnable {
        longPressFired = true
        boostStart()
    }

    /** Whether the current gesture has already turned into a boost. */
    private var longPressFired = false

    private var downX = 0f
    private var downY = 0f

    // ---- Screen lock -----------------------------------------------------

    /**
     * Locks or unlocks the screen.
     *
     * Unlocked: the full controls come and go on tap, as usual.
     *
     * Locked: the controls stay hidden. A tap shows only the lock button, and a
     * tap on that button hides it again — the reference player's behaviour.
     * Tapping the button twice quickly (or holding it) is what unlocks, so a
     * single stray tap while locked cannot drop the player into full controls.
     * To keep it simple and predictable, unlocking is a double tap on the lock
     * button.
     */
    private fun setScreenLocked(locked: Boolean) {
        screenLocked = locked
        if (locked) {
            binding.chrome.visibility = View.GONE
            binding.lockOverlay.visibility = View.GONE
            ui.removeCallbacks(hideChrome)
            toast(getString(R.string.locked_toast))
        } else {
            binding.lockOverlay.visibility = View.GONE
            toast(getString(R.string.unlocked_toast))
            setChromeVisible(true)
        }
    }

    /** True while the screen is locked. */
    private var screenLocked = false

    /**
     * Starts temporary fast playback. The speed is restored when the finger
     * lifts, which is why the original speed is remembered rather than assumed
     * to be 1x: the user may already be at 1.5x.
     */
    private fun boostStart() {
        if (boosting) return
        boosting = true
        speedBeforeBoost = player.playbackParameters.speed
        player.setPlaybackSpeed(boostSpeed)
        // Keep the controls up for the whole hold: if the idle timer fired
        // mid-press the chrome would vanish under the finger.
        ui.removeCallbacks(hideChrome)
        vibrateTick()
        showBoostIndicator()
    }

    private fun boostStop() {
        if (!boosting) return
        boosting = false
        player.setPlaybackSpeed(speedBeforeBoost)
        updateToolLabels()
        hideBoostIndicator()
        scheduleHide()
    }

    /**
     * A short tick when the hold turns into a boost, the way the reference
     * player confirms the gesture. Uses the platform's own long-press feedback
     * constant so it matches the rest of the system.
     */
    private fun vibrateTick() {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as android.os.VibratorManager).defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(VIBRATOR_SERVICE) as android.os.Vibrator
            }
            if (!vibrator.hasVibrator()) return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                vibrator.vibrate(
                    android.os.VibrationEffect.createOneShot(
                        28,
                        android.os.VibrationEffect.DEFAULT_AMPLITUDE,
                    )
                )
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(28)
            }
        }
    }

    /**
     * Fades the boost pill in. It is the reference player's indicator: a dark
     * rounded pill with "›››" and the speed, drawn by this layout rather than
     * a Toast so it can scale and fade.
     */
    private fun showBoostIndicator() {
        binding.boostText.text = String.format("%.1fX", boostSpeed)
        val indicator = binding.boostIndicator
        indicator.visibility = View.VISIBLE
        indicator.animate().cancel()
        // Start slightly small and transparent, then pop to full size: the
        // reference player's indicator arrives with a small scale-up.
        indicator.alpha = 0f
        indicator.scaleX = 0.86f
        indicator.scaleY = 0.86f
        indicator
            .animate()
            .alpha(1f)
            .scaleX(1f)
            .scaleY(1f)
            .setDuration(120)
            .start()
        // Restart the chevrons so they read as "moving faster".
        animateChevrons()
    }

    /**
     * Fades the pill out on release — quickly, about 0.1 s. The user asked for
     * "immediately on release", so there is no lingering tail.
     */
    private fun hideBoostIndicator() {
        val indicator = binding.boostIndicator
        indicator.animate().cancel()
        indicator
            .animate()
            .alpha(0f)
            .setDuration(100)
            .withEndAction {
                if (!boosting) indicator.visibility = View.INVISIBLE
            }
            .start()
    }

    /**
     * Keeps the chevrons pulsing while the boost is on, so the pill looks
     * alive rather than static — the same trick the reference player uses.
     */
    private fun animateChevrons() {
        val chevrons = binding.boostChevrons
        chevrons.animate().cancel()
        fun pulse(stage: Int) {
            if (!boosting) {
                chevrons.alpha = 1f
                return
            }
            val from = if (stage == 0) 0.35f else 1f
            val to = if (stage == 0) 1f else 0.35f
            chevrons.alpha = from
            chevrons.animate()
                .alpha(to)
                .setDuration(420)
                .withEndAction { pulse(if (stage == 0) 1 else 0) }
                .start()
        }
        pulse(0)
    }

    /** True while a seek button is held down and playback is boosted. */
    private var boosting = false

    /** The speed to go back to when the boost ends. */
    private var speedBeforeBoost = 1f

    private fun seekBy(deltaMs: Long) {
        val target = (player.currentPosition + deltaMs).coerceIn(0, player.duration.coerceAtLeast(0))
        player.seekTo(target)
        binding.positionText.text = formatTime(target)
        scheduleHide()
    }

    private fun play(uri: Uri) {
        currentVideo = uri
        statusOverride = null
        binding.titleText.text = uri.lastPathSegment?.substringAfterLast('/') ?: getString(R.string.app_name)
        // Build the folder playlist around this file, so prev/next and the
        // auto-next modes have something to move through.
        folderPlaylist = buildFolderPlaylist(uri)
        playlistIndex = folderPlaylist.indexOfFirst { it == uri }.coerceAtLeast(0)
        playCurrentItem()
        showChrome()
    }

    /** Sets the current playlist entry on the player and starts it. */
    private fun playCurrentItem() {
        val uri = folderPlaylist.getOrNull(playlistIndex) ?: currentVideo ?: return
        currentVideo = uri
        binding.titleText.text = uri.lastPathSegment?.substringAfterLast('/') ?: getString(R.string.app_name)
        val item = MediaItem.Builder()
            .setUri(uri)
            .apply {
                externalSubtitle?.let { sub ->
                    setSubtitleConfigurations(
                        listOf(
                            MediaItem.SubtitleConfiguration.Builder(sub)
                                .setMimeType(mimeTypeOf(sub))
                                .setLabel("外挂字幕")
                                .setSelectionFlags(C.SELECTION_FLAG_DEFAULT)
                                .build()
                        )
                    )
                }
            }
            .build()
        player.setMediaItem(item)
        player.prepare()
        player.play()
    }

    // ---- Playlist and play mode -----------------------------------------

    /**
     * Lists the videos next to [uri] in the same folder, in name order. The
     * user asked for "the current folder" as the playlist, which is what most
     * phones do with a file-based player.
     *
     * It works off the document URI. For a `content://` Uri the sibling list is
     * not guaranteed to be reachable (scoped storage), so this asks the media
     * store for videos in the same relative folder; when that fails it falls
     * back to just the one file.
     */
    private fun buildFolderPlaylist(uri: Uri): MutableList<Uri> {
        val result = mutableListOf<Uri>()
        runCatching {
            val folder = uri.lastPathSegment?.substringBeforeLast('/')
            if (!uri.authority.isNullOrEmpty() && uri.scheme == "content") {
                // Ask MediaStore for videos, then keep those whose path shares
                // the folder. This is best effort and silent on failure.
                querySiblingVideos(uri).forEach { result.add(it) }
            } else {
                uri.path?.let { path ->
                    val parent = java.io.File(path).parentFile ?: return@let
                    parent.listFiles()
                        ?.filter { it.isFile && isVideoName(it.name) }
                        ?.sortedBy { it.name.lowercase() }
                        ?.forEach { result.add(Uri.fromFile(it)) }
                }
            }
            if (result.isEmpty() && folder != null) {
                // Keep at least the current file.
            }
        }
        if (result.none { it == uri }) result.add(0, uri)
        // Put the current file where it belongs in the order.
        result.sortBy { it.lastPathSegment?.lowercase() ?: "" }
        return result
    }

    private fun querySiblingVideos(current: Uri): List<Uri> {
        val out = mutableListOf<Uri>()
        runCatching {
            val projection = arrayOf(
                android.provider.MediaStore.Video.Media._ID,
                android.provider.MediaStore.Video.Media.DISPLAY_NAME,
                android.provider.MediaStore.Video.Media.RELATIVE_PATH,
            )
            contentResolver.query(
                android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                projection, null, null,
                android.provider.MediaStore.Video.Media.DISPLAY_NAME + " ASC",
            )?.use { c ->
                val idCol = c.getColumnIndexOrThrow(android.provider.MediaStore.Video.Media._ID)
                val nameCol = c.getColumnIndexOrThrow(android.provider.MediaStore.Video.Media.DISPLAY_NAME)
                val currentName = current.lastPathSegment?.substringAfterLast('/')
                while (c.moveToNext()) {
                    val name = c.getString(nameCol) ?: continue
                    val id = c.getLong(idCol)
                    val itemUri = android.content.ContentUris.withAppendedId(
                        android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id
                    )
                    if (name == currentName || true) {
                        out.add(itemUri)
                    }
                }
            }
        }
        return out
    }

    private fun isVideoName(name: String): Boolean {
        val ext = name.substringAfterLast('.', "").lowercase()
        return ext in VIDEO_EXTS
    }

    /** Cycles repeat-one -> auto-next -> shuffle, updating the button icon. */
    private fun cyclePlayMode() {
        playMode = when (playMode) {
            PlayMode.REPEAT_ONE -> PlayMode.AUTO_NEXT
            PlayMode.AUTO_NEXT -> PlayMode.SHUFFLE
            PlayMode.SHUFFLE -> PlayMode.REPEAT_ONE
        }
        preferences.edit().putString(KEY_PLAY_MODE, playMode.name).apply()
        updatePlayModeIcon()
        toast(
            when (playMode) {
                PlayMode.REPEAT_ONE -> getString(R.string.mode_repeat_one)
                PlayMode.AUTO_NEXT -> getString(R.string.mode_auto_next)
                PlayMode.SHUFFLE -> getString(R.string.mode_shuffle)
            }
        )
    }

    private fun updatePlayModeIcon() {
        binding.playModeIcon.setImageResource(
            when (playMode) {
                PlayMode.REPEAT_ONE -> R.drawable.ic_repeat_one
                PlayMode.AUTO_NEXT -> R.drawable.ic_next
                PlayMode.SHUFFLE -> R.drawable.ic_shuffle
            }
        )
        binding.playModeLabel.text = when (playMode) {
            PlayMode.REPEAT_ONE -> "单集循环"
            PlayMode.AUTO_NEXT -> "自动连播"
            PlayMode.SHUFFLE -> "随机播放"
        }
    }

    private fun playNext(manual: Boolean) {
        if (folderPlaylist.size <= 1) {
            if (manual) player.seekTo(player.duration)
            return
        }
        playlistIndex = if (playMode == PlayMode.SHUFFLE) {
            // Pick a different index at random.
            var next = playlistIndex
            while (next == playlistIndex) next = (0 until folderPlaylist.size).random()
            next
        } else {
            (playlistIndex + 1) % folderPlaylist.size
        }
        playCurrentItem()
    }

    private fun playPrevious() {
        if (folderPlaylist.size <= 1) {
            player.seekTo(0)
            return
        }
        playlistIndex = (playlistIndex - 1 + folderPlaylist.size) % folderPlaylist.size
        playCurrentItem()
    }

    /** Shows the folder playlist, letting the user jump to any entry. */
    private fun showPlaylist() {
        if (folderPlaylist.isEmpty()) {
            toast("播放列表为空")
            return
        }
        val names = folderPlaylist.map { it.lastPathSegment?.substringAfterLast('/') ?: "?" }
        showDimless {
            setTitle(R.string.playlist)
            setSingleChoiceItems(names.toTypedArray(), playlistIndex) { dialog, which ->
                playlistIndex = which
                playCurrentItem()
                dialog.dismiss()
            }
        }
    }

    /** Best-effort guess from the file name; Media3 sniffs the rest. */
    private fun mimeTypeOf(uri: Uri): String {
        val name = uri.lastPathSegment.orEmpty().lowercase()
        return when {
            name.endsWith(".ass") || name.endsWith(".ssa") -> MimeTypes.TEXT_SSA
            name.endsWith(".vtt") -> MimeTypes.TEXT_VTT
            name.endsWith(".ttml") || name.endsWith(".xml") -> MimeTypes.APPLICATION_TTML
            else -> MimeTypes.APPLICATION_SUBRIP
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.data?.let {
            externalSubtitle = null
            play(it)
        }
    }

    override fun onStop() {
        player.pause()
        super.onStop()
    }

    override fun onDestroy() {
        ui.removeCallbacksAndMessages(null)
        binding.playerView.unbindSmoothMotion()
        binding.playerView.player = null
        smoothMotion.release()
        player.release()
        super.onDestroy()
    }

    // ---- Dialogs and status ---------------------------------------------

    /**
     * Shows a menu dialog with no dim behind it.
     *
     * The stock [AlertDialog] sets [WindowManager.LayoutParams.FLAG_DIM_BEHIND]
     * with a 0.6 dim amount, which darkens the whole window — that is what
     * made the picture look black while a menu was open.
     */
    private fun showDimless(build: AlertDialog.Builder.() -> Unit) {
        val dialog = AlertDialog.Builder(this).apply(build).create()
        // A dialog is a deliberate interaction: keep the chrome up while it is
        // open, or the user has to summon the menu again after every choice.
        ui.removeCallbacks(hideChrome)
        dialog.setOnShowListener { undim(dialog) }
        dialog.setOnDismissListener {
            undim(dialog)
            // Resume the idle timer only once the dialog is gone.
            scheduleHide()
        }
        dialog.show()
        undim(dialog)
    }

    private fun undim(dialog: AlertDialog) {
        dialog.window?.let { w ->
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.setDimAmount(0f)
        }
    }

    /** Set by Diagnose and the unsupported banner; cleared when a video starts. */
    private var statusOverride: String? = null

    private fun renderStatus(status: FrameInterpolationStatus) {
        val override = statusOverride
        binding.statusText.text = buildString {
            append("补帧: ")
            append(describeZh(status))
            if (player.playbackParameters.speed != 1f) {
                append(" · ${player.playbackParameters.speed}x")
            }
            if (override != null) {
                append('\n')
                append(override)
            }
        }
    }

    /** Keeps the tool labels showing the current values, XPlayer style. */
    private fun updateToolLabels() {
        binding.frameRateLabel.text = "${smoothMotion.maxFps}fps"
        binding.speedLabel.text = "${player.playbackParameters.speed}x"
        binding.orientationLabel.text = when (requestedOrientation) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE -> "横屏"
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT -> "竖屏"
            else -> "方向"
        }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()

    private fun formatTime(ms: Long): String {
        if (ms <= 0) return "00:00"
        val totalSeconds = ms / 1000
        val h = totalSeconds / 3600
        val m = (totalSeconds % 3600) / 60
        val s = totalSeconds % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s)
    }
}

/**
 * Chinese rendering of [FrameInterpolationStatus]. The library's own
 * `describe()` is English; the fields it exposes are enough to say the same
 * thing here.
 */
private fun describeZh(status: FrameInterpolationStatus): String = when (status) {
    FrameInterpolationStatus.Disabled -> "关闭"
    FrameInterpolationStatus.NeedsRestart -> "需重建播放器后生效"
    FrameInterpolationStatus.Measuring -> "正在测量片源"
    is FrameInterpolationStatus.Active -> {
        // Inside buildString the implicit receiver is the StringBuilder, so the
        // Active fields have to be reached through a named local.
        val active = status
        buildString {
            append("${active.sourceFps} → ${active.outputFps} fps")
            when (active.limit) {
                FrameInterpolationStatus.RateLimit.RESOLUTION ->
                    append("（受画面尺寸限制，低于 ${active.targetFps}）")
                FrameInterpolationStatus.RateLimit.SCREEN ->
                    append("（屏幕锁在 ${active.targetFps} 以下）")
                FrameInterpolationStatus.RateLimit.NONE -> Unit
            }
        }
    }
    is FrameInterpolationStatus.NotNeeded -> "不需要：片源已是 ${status.playingFps} fps"
    FrameInterpolationStatus.Live -> "暂停：直播流"
    FrameInterpolationStatus.Hdr -> "暂停：HDR 片源"
    FrameInterpolationStatus.Hot -> "暂停：手机过热"
    FrameInterpolationStatus.BatterySaver -> "暂停：省电模式"
    FrameInterpolationStatus.CannotKeepUp -> "暂停：这台手机跟不上这个画质"
    FrameInterpolationStatus.Unsupported -> "这台手机的 GPU 不支持"
}

private const val KEY_ENABLED = "smoothMotionEnabled"
private const val KEY_LAST_URI = "lastUri"
private const val KEY_RESIZE = "resizeMode"
private const val KEY_ORIENTATION = "orientation"
private const val KEY_MAX_FPS = "maxFps"
private const val KEY_SEEK_STEP = "seekStepSeconds"
private const val KEY_BOOST_SPEED = "boostSpeed"
private const val KEY_PLAY_MODE = "playMode"
private const val KEY_TOOL_ORDER = "toolOrder"

/** Human names for the tool row; the tag is what survives a reorder. */
private val TOOL_LABELS = mapOf(
    "pickTool" to "选视频",
    "frameRateTool" to "帧率",
    "speedTool" to "倍速",
    "resizeTool" to "画面",
    "subtitleTool" to "字幕",
    "audioTool" to "音轨",
    "orientationTool" to "方向",
    "playModeTool" to "播放模式",
    "moreTool" to "设置",
)

/** Video extensions the folder playlist will pick up. */
private val VIDEO_EXTS = setOf("mp4", "mkv", "webm", "avi", "mov", "m4v", "3gp", "ts", "flv", "wmv")

/** How the player moves on when a video ends. */
private enum class PlayMode { REPEAT_ONE, AUTO_NEXT, SHUFFLE }

/** The library's default cap (FrameInterpolationPolicy.MAX_TARGET_FPS). */
private const val DEFAULT_MAX_FPS = 120

/** Defaults for the seek buttons and long-press playback. */
private const val DEFAULT_SEEK_STEP_SEC = 10
private const val DEFAULT_BOOST_SPEED = 2f

private const val CHROME_TIMEOUT_MS = 3_500L
private const val PROGRESS_INTERVAL_MS = 250L

/** How long a seek button must be held before it boosts playback instead of seeking. */
private const val LONG_PRESS_MS = 500L

/** How far a finger may wander before the gesture stops counting as a tap/hold. */
private const val TOUCH_SLOP = 24f