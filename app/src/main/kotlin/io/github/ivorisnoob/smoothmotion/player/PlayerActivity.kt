package io.github.ivorisnoob.smoothmotion.player

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import io.github.ivorisnoob.smoothmotion.media3.FrameInterpolationStatus
import io.github.ivorisnoob.smoothmotion.media3.SmoothMotion
import io.github.ivorisnoob.smoothmotion.media3.SmoothMotionConfig
import io.github.ivorisnoob.smoothmotion.media3.describe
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

    /** OpenDocument + takePersistableUriPermission, or the grant dies with the process. */
    private val pickVideo = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            runCatching {
                contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            preferences.edit().putString(KEY_LAST_URI, uri.toString()).apply()
            play(uri)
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

        binding.smoothSwitch.apply {
            isChecked = smoothMotion.enabled
            isEnabled = smoothMotion.isSupported
            setOnCheckedChangeListener { _, checked ->
                smoothMotion.enabled = checked
                preferences.edit().putBoolean(KEY_ENABLED, checked).apply()
            }
        }
        binding.pickButton.setOnClickListener { pickVideo.launch(arrayOf("video/*")) }
        binding.diagnoseButton.setOnClickListener {
            statusOverride = SmoothMotion.diagnose(this)
            // Repaint now: the status flow only pushes on change, and diagnose
            // usually runs while the status is steady.
            renderStatus(smoothMotion.status.value)
        }

        if (!smoothMotion.isSupported) {
            statusOverride = getString(R.string.unsupported_gpu)
        }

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

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.data?.let(::play)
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

    private fun play(uri: Uri) {
        statusOverride = null
        player.setMediaItem(MediaItem.fromUri(uri))
        player.prepare()
        player.play()
    }

    /** Set by Diagnose and the unsupported banner; cleared when a video starts. */
    private var statusOverride: String? = null

    private fun renderStatus(status: FrameInterpolationStatus) {
        val override = statusOverride
        val line = buildString {
            append("Smooth motion: ")
            append(status.describe())
            if (override != null) {
                append('\n')
                append(override)
            }
        }
        binding.statusText.text = line
    }
}

private const val KEY_ENABLED = "smoothMotionEnabled"
private const val KEY_LAST_URI = "lastUri"
