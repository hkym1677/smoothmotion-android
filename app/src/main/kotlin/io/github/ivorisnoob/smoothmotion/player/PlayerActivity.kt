package io.github.ivorisnoob.smoothmotion.player

import android.app.AlertDialog
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import io.github.ivorisnoob.smoothmotion.media3.FrameInterpolationStatus
import io.github.ivorisnoob.smoothmotion.media3.SmoothMotion
import io.github.ivorisnoob.smoothmotion.media3.SmoothMotionConfig
import io.github.ivorisnoob.smoothmotion.player.databinding.ActivityPlayerBinding
import io.github.ivorisnoob.smoothmotion.ui.bindSmoothMotion
import io.github.ivorisnoob.smoothmotion.ui.unbindSmoothMotion

/**
 * A local video player built around Smooth motion.
 *
 * The integration order is the whole story (docs/TRAPS.md):
 *
 * 1. `ExoPlayer.Builder(...).build()`
 * 2. `SmoothMotion.install(...)` — before the first `prepare()`, on the main thread
 * 3. `playerView.player = player`, then `playerView.bindSmoothMotion(smoothMotion)`
 * 4. teardown: unbind → `smoothMotion.release()` → `player.release()`
 *
 * With the effect installed `player.videoSize` stays 0x0 forever, so nothing
 * here reads it; the picture's shape comes from `smoothMotion.videoAspectRatio`
 * through `bindSmoothMotion`.
 */
@OptIn(UnstableApi::class)
class PlayerActivity : ComponentActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private lateinit var player: ExoPlayer
    private lateinit var smoothMotion: SmoothMotion

    private val preferences by lazy { getSharedPreferences("player", MODE_PRIVATE) }

    /** The video now playing, kept so a subtitle picked later can be attached to it. */
    private var currentVideo: Uri? = null

    /** An external subtitle picked by hand; null means "whatever is inside the file". */
    private var externalSubtitle: Uri? = null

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

        // The panel floats over the video, so in landscape it must move out of
        // the way when the controller auto-hides.
        binding.playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visibility ->
                // PlayerView has no isControllerVisible() in Media3 1.11, so
                // the listener's own argument is the source of truth.
                controllerVisible = visibility == View.VISIBLE
                updatePanelVisibility()
            }
        )

        setUpControls()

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
        binding.frameRateButton.setOnClickListener { showFrameRateMenu() }

        binding.speedButton.setOnClickListener { showSpeedMenu() }

        binding.resizeButton.setOnClickListener { showResizeMenu() }

        binding.subtitleButton.setOnClickListener { showSubtitleMenu() }

        binding.audioButton.setOnClickListener { showAudioMenu() }

        binding.moreButton.setOnClickListener { showMoreMenu() }

        if (!smoothMotion.isSupported) {
            statusOverride = getString(R.string.unsupported_gpu)
        }

        // Restore the saved frame-rate cap.
        smoothMotion.maxFps = preferences.getInt(KEY_MAX_FPS, DEFAULT_MAX_FPS)

        // Start at the saved resize mode, defaulting to fit.
        binding.playerView.resizeMode =
            preferences.getInt(KEY_RESIZE, AspectRatioFrameLayout.RESIZE_MODE_FIT)

        // Restore the saved orientation. Default to sensor-landscape-friendly
        // "unspecified" so the system switch decides, but the menu is one tap away.
        applyOrientation(
            preferences.getInt(KEY_ORIENTATION, ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED),
            persist = false,
        )
        updateSystemBars()
        updatePanelVisibility()
    }

    // ---- Frame rate ------------------------------------------------------

    /**
     * The output cap. 48 is deliberately absent: the engine's
     * [io.github.ivorisnoob.smoothmotion.core.FrameInterpolationPolicy]
     * accepts only 60..120 and throws outside it. The actual output is the
     * lower of this and what the screen offers, so on a 60 Hz phone every
     * choice above 60 lands on 60.
     */
    private fun showFrameRateMenu() {
        val rates = intArrayOf(60, 90, 120)
        val labels = arrayOf(
            "60 fps",
            "90 fps",
            "120 fps",
        )
        val current = rates.indexOf(smoothMotion.maxFps).coerceAtLeast(0)
        val screenHz = currentScreenHz()
        showDimless {
            setTitle("目标帧率（屏幕 ${screenHz}Hz）")
            setSingleChoiceItems(labels, current) { dialog, which ->
                smoothMotion.maxFps = rates[which]
                preferences.edit().putInt(KEY_MAX_FPS, rates[which]).apply()
                dialog.dismiss()
                renderStatus(smoothMotion.status.value)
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
        val items = arrayOf("选视频", "屏幕方向", "补帧开关", "诊断")
        showDimless {
            setTitle(R.string.more)
            setItems(items) { _, which ->
                when (which) {
                    0 -> pickVideo.launch(arrayOf("video/*"))
                    1 -> showOrientationMenu()
                    2 -> toggleSmoothMotion()
                    else -> {
                        statusOverride = SmoothMotion.diagnose(this@PlayerActivity)
                        renderStatus(smoothMotion.status.value)
                    }
                }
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

    /**
     * Shows a menu dialog with no dim behind it.
     *
     * The stock [AlertDialog] sets [WindowManager.LayoutParams.FLAG_DIM_BEHIND]
     * with a 0.6 dim amount, which darkens the whole window — that is what
     * made the picture look black while a menu was open. The flag is cleared
     * both before and after show(), because the window attributes are applied
     * lazily on some ROMs.
     */
    private fun showDimless(build: AlertDialog.Builder.() -> Unit) {
        val dialog = AlertDialog.Builder(this).apply(build).create()
        dialog.setOnShowListener { undim(dialog) }
        dialog.show()
        undim(dialog)
    }

    /**
     * Removes the window dim that makes the video look black behind a menu.
     *
     * Only [WindowManager.LayoutParams.FLAG_DIM_BEHIND] is cleared; the dialog
     * keeps its own background, so it still reads as a card rather than
     * floating text.
     */
    private fun undim(dialog: AlertDialog) {
        dialog.window?.let { w ->
            w.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
            w.setDimAmount(0f)
        }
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
                    else -> {
                        val index = which - 2
                        selectEmbeddedSubtitle(index)
                    }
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
                    // label is CharSequence?, language String?: toString() keeps
                    // the elvis chain typed as List<String>.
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
                // Map the flat index back to its group.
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
                // setPlaybackSpeed fires no status change, so repaint here or
                // the speed suffix on the status line goes stale.
                renderStatus(smoothMotion.status.value)
                toast("${speed}x")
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
     * A video player has to drive its own orientation: [android:configChanges]
     * only stops the Activity being rebuilt, it does not make the window
     * rotate. Without this the picture stays portrait whenever the system's
     * auto-rotate switch is off, which is the default on many phones.
     */
    private fun showOrientationMenu() {
        val labels = arrayOf("自动旋转", "强制横屏", "强制竖屏")
        val current = when (requestedOrientation) {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE -> 1
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT -> 2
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
     * Hides the system bars in landscape and shows them in portrait. The
     * video's own controller stays available either way.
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
     * In landscape the panel would sit on top of the picture, so it follows
     * the player's own controller instead: it appears when the controller is
     * shown and hides with it. In portrait it is always up, since it is the
     * only way to reach the buttons.
     */
    private fun updatePanelVisibility() {
        val landscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val visible = !landscape || controllerVisible
        binding.panel.visibility = if (visible) View.VISIBLE else View.GONE
        binding.panelScrim.visibility = if (visible && landscape) View.VISIBLE else View.GONE
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        updateSystemBars()
        updatePanelVisibility()
        // The surface changes size here. SmoothMotion redraws a paused frame on
        // its own (docs/TRAPS.md, "A paused frame after a surface change"), so
        // nothing else is needed.
    }

    // ---- Playback --------------------------------------------------------

    private fun play(uri: Uri) {
        currentVideo = uri
        statusOverride = null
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
        binding.playerView.unbindSmoothMotion()
        binding.playerView.player = null
        smoothMotion.release()
        player.release()
        super.onDestroy()
    }

    /** Whether the player's own controller is on screen; the panel follows it in landscape. */
    private var controllerVisible = true

    /** Set by Diagnose and the unsupported banner; cleared when a video starts. */
    private var statusOverride: String? = null

    private fun renderStatus(status: FrameInterpolationStatus) {
        val override = statusOverride
        val line = buildString {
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
        binding.statusText.text = line
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_SHORT).show()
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

/** The library's default cap (FrameInterpolationPolicy.MAX_TARGET_FPS). */
private const val DEFAULT_MAX_FPS = 120