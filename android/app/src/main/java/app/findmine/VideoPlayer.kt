package app.findmine

import android.app.Activity
import android.app.Dialog
import android.content.ContentValues
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.PlaybackParams
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import java.io.IOException

/**
 * Built-in hardware-accelerated video player using Android VideoView/MediaPlayer (zero extra APK bloat).
 * Releases the player cleanly on dismiss and streams original copies without loading entire videos into memory.
 */
class VideoPlayerDialog(
    private val activity: Activity,
    private val hit: Hit,
    private val meta: ItemMeta?,
    private val onOpenDetails: (() -> Unit)? = null,
    private val startAtMs: Long = 0L,
    private val endAtMs: Long = 0L
) {
    private val handler = Handler(Looper.getMainLooper())
    private var dialog: Dialog? = null
    private var videoView: VideoView? = null
    private var mediaPlayer: MediaPlayer? = null
    private var muted = false
    private var speedIndex = 1
    private val speeds = floatArrayOf(0.5f, 1.0f, 1.5f, 2.0f)
    private var tracking = false
    /** A saved moment pauses at its end; 0 = play on. Cleared once the viewer plays or scrubs past the end on purpose. */
    private var stopAt = if (endAtMs > startAtMs) endAtMs else 0L

    fun show() {
        if (!hit.id.startsWith("content://")) {
            Toast.makeText(activity, "Opening Drive video externally…", Toast.LENGTH_SHORT).show()
            runCatching { activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://drive.google.com/file/d/${hit.id}/view"))) }
            return
        }
        val d = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.BLACK))
            addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        }
        dialog = d
        val root = FrameLayout(activity).apply { setBackgroundColor(Color.BLACK) }

        val vv = VideoView(activity).also { videoView = it }
        root.addView(vv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))

        val topBar = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(0x99000000.toInt()); setPadding(activity.dp(8), activity.dp(32), activity.dp(12), activity.dp(10))
        }
        topBar.addView(FrameLayout(activity).apply {
            contentDescription = "Close"; isClickable = true
            addView(activity.icon("back", Color.WHITE, 22), FrameLayout.LayoutParams(activity.dp(22), activity.dp(22), Gravity.CENTER))
            setOnClickListener { d.dismiss() }
        }, LinearLayout.LayoutParams(activity.dp(48), activity.dp(48)))
        topBar.addView(activity.label(hit.name, 14f, Color.WHITE, true).apply { maxLines = 1 }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        root.addView(topBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.TOP))

        val bottomBar = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL; setBackgroundColor(0xB3000000.toInt())
            setPadding(activity.dp(16), activity.dp(12), activity.dp(16), activity.dp(24))
        }
        val seek = SeekBar(activity)
        val timeView = activity.label("0:00 / ${VideoLogic.formatDuration(meta?.durationMs)}", 12f, 0xCCFFFFFF.toInt())
        bottomBar.addView(seek)
        bottomBar.addView(timeView, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(4) })

        val controls = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setPadding(0, activity.dp(10), 0, 0)
        }
        val playBtn = activity.label("Pause", 13f, C.accent, true).apply {
            setPadding(activity.dp(10), activity.dp(10), activity.dp(10), activity.dp(10)); isClickable = true
        }
        val muteBtn = activity.label("Mute", 13f, Color.WHITE, true).apply {
            setPadding(activity.dp(10), activity.dp(10), activity.dp(10), activity.dp(10)); isClickable = true
        }
        val speedBtn = activity.label("1×", 13f, Color.WHITE, true).apply {
            setPadding(activity.dp(10), activity.dp(10), activity.dp(10), activity.dp(10)); isClickable = true
        }
        val frameBtn = activity.label("Frame", 13f, Color.WHITE, true).apply {
            setPadding(activity.dp(10), activity.dp(10), activity.dp(10), activity.dp(10)); isClickable = true
        }
        val editBtn = activity.label("Edit", 13f, Color.WHITE, true).apply {
            setPadding(activity.dp(10), activity.dp(10), activity.dp(10), activity.dp(10)); isClickable = true
        }
        val shareBtn = activity.label("Share", 13f, Color.WHITE, true).apply {
            setPadding(activity.dp(10), activity.dp(10), activity.dp(10), activity.dp(10)); isClickable = true
        }
        val saveBtn = activity.label("Save", 13f, Color.WHITE, true).apply {
            setPadding(activity.dp(10), activity.dp(10), activity.dp(10), activity.dp(10)); isClickable = true
        }
        controls.addView(playBtn); controls.addView(muteBtn); controls.addView(speedBtn)
        controls.addView(frameBtn); controls.addView(editBtn); controls.addView(shareBtn); controls.addView(saveBtn)
        bottomBar.addView(controls)
        root.addView(bottomBar, FrameLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT, Gravity.BOTTOM))

        val tick = object : Runnable {
            override fun run() {
                val p = videoView ?: return
                if (!tracking && p.isPlaying) {
                    seek.progress = p.currentPosition
                    timeView.text = "${VideoLogic.formatDuration(p.currentPosition.toLong())} / ${VideoLogic.formatDuration(p.duration.toLong())}"
                }
                if (stopAt > 0L && p.isPlaying && p.currentPosition >= stopAt) { p.pause(); playBtn.text = "Play" }
                if (dialog?.isShowing == true) handler.postDelayed(this, if (stopAt > 0L) 100 else 300)
            }
        }

        vv.setVideoURI(Uri.parse(hit.id))
        vv.setOnPreparedListener { mp ->
            mediaPlayer = mp
            seek.max = mp.duration.coerceAtLeast(1)
            timeView.text = "0:00 / ${VideoLogic.formatDuration(mp.duration.toLong())}"
            // SEEK_CLOSEST: the default seek snaps back to the previous keyframe, which can be seconds early
            if (startAtMs > 0L) mp.seekTo(startAtMs.coerceAtMost(mp.duration.toLong()), MediaPlayer.SEEK_CLOSEST)
            vv.start()
            handler.post(tick)
        }
        vv.setOnErrorListener { _, _, _ ->
            Toast.makeText(activity, "This video format is not supported on this device", Toast.LENGTH_LONG).show()
            true
        }
        playBtn.setOnClickListener {
            if (vv.isPlaying) { vv.pause(); playBtn.text = "Play" } else {
                if (stopAt > 0L && vv.currentPosition >= stopAt) stopAt = 0L   // pressed Play at the end: keep going
                vv.start(); playBtn.text = "Pause"
            }
        }
        muteBtn.setOnClickListener {
            muted = !muted
            val vol = if (muted) 0f else 1f
            mediaPlayer?.setVolume(vol, vol)
            muteBtn.text = if (muted) "Unmute" else "Mute"
        }
        speedBtn.setOnClickListener {
            speedIndex = (speedIndex + 1) % speeds.size
            val s = speeds[speedIndex]
            runCatching {
                mediaPlayer?.let { mp ->
                    if (Build.VERSION.SDK_INT >= 23) mp.playbackParams = PlaybackParams().setSpeed(s)
                }
            }
            speedBtn.text = "${if (s == s.toInt().toFloat()) s.toInt() else s}×"
        }
        frameBtn.setOnClickListener { captureCurrentFrame(vv.currentPosition.toLong()) }
        editBtn.setOnClickListener {
            vv.pause(); playBtn.text = "Play"
            val dur = (vv.duration.takeIf { it > 0 }?.toLong()) ?: meta?.durationMs ?: 0L
            VideoEditorDialog(activity, hit, dur, meta?.sizeBytes).show()
        }
        shareBtn.setOnClickListener {
            val send = Intent(Intent.ACTION_SEND).apply {
                type = PhotoLogic.mimeForName(hit.name)
                putExtra(Intent.EXTRA_STREAM, Uri.parse(hit.id))
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            runCatching { activity.startActivity(Intent.createChooser(send, "Share ${hit.name}")) }
        }
        saveBtn.setOnClickListener { exportVideoStreaming() }
        seek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                if (fromUser) timeView.text = "${VideoLogic.formatDuration(p.toLong())} / ${VideoLogic.formatDuration(vv.duration.toLong())}"
            }
            override fun onStartTrackingTouch(s: SeekBar?) { tracking = true }
            override fun onStopTrackingTouch(s: SeekBar?) {
                tracking = false
                s?.let {
                    if (stopAt in 1..it.progress.toLong()) stopAt = 0L   // scrubbed past the end of the moment on purpose
                    val mp = mediaPlayer
                    // SEEK_CLOSEST: the default seek lands on the previous keyframe, which can be seconds early
                    if (mp != null) runCatching { mp.seekTo(it.progress.toLong(), MediaPlayer.SEEK_CLOSEST) } else vv.seekTo(it.progress)
                }
            }
        })

        d.setOnDismissListener {
            handler.removeCallbacksAndMessages(null)
            runCatching { vv.stopPlayback() }
            videoView = null
            mediaPlayer = null
        }
        d.setContentView(root)
        d.show()
    }

    private fun captureCurrentFrame(posMs: Long) {
        Thread {
            val ok = runCatching {
                val r = MediaMetadataRetriever()
                try {
                    r.setDataSource(activity, Uri.parse(hit.id))
                    val bmp = r.getFrameAtTime(posMs * 1000L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: return@runCatching false
                    val stem = hit.name.substringBeforeLast('.')
                    val name = "${stem}_frame_${posMs / 1000}s.jpg"
                    val values = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, name)
                        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/Find My Photos")
                    }
                    val uri = activity.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return@runCatching false
                    activity.contentResolver.openOutputStream(uri)?.use { out ->
                        bmp.compress(Bitmap.CompressFormat.JPEG, 92, out)
                    } ?: return@runCatching false
                    true
                } finally { r.release() }
            }.getOrDefault(false)
            handler.post {
                Toast.makeText(activity, if (ok) "Frame saved to Pictures/Find My Photos" else "Could not capture frame", Toast.LENGTH_SHORT).show()
            }
        }.start()
    }

    /** Streams original video in 64 KB chunks so large videos never fill memory. */
    private fun exportVideoStreaming() {
        Thread {
            val msg = try {
                val values = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, hit.name)
                    put(MediaStore.Video.Media.MIME_TYPE, PhotoLogic.mimeForName(hit.name))
                    put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Find My Photos")
                }
                val dst = activity.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                    ?: throw IOException("Not enough storage")
                try {
                    activity.contentResolver.openInputStream(Uri.parse(hit.id))!!.use { ins ->
                        activity.contentResolver.openOutputStream(dst)!!.use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = ins.read(buf)
                                if (n <= 0) break
                                out.write(buf, 0, n)
                            }
                        }
                    }
                } catch (e: Exception) {
                    runCatching { activity.contentResolver.delete(dst, null, null) }
                    throw e
                }
                "Saved copy to Movies/Find My Photos"
            } catch (e: Exception) {
                "Save failed: ${e.message ?: "unknown error"}"
            }
            handler.post { Toast.makeText(activity, msg, Toast.LENGTH_LONG).show() }
        }.start()
    }
}
