package app.findmine

import android.app.Activity
import android.app.Dialog
import android.content.ContentValues
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.provider.MediaStore
import android.view.Gravity
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lossless video editor using Android MediaExtractor + MediaMuxer (zero extra APK bloat).
 * Supports trim (start/end), mute audio, and rotation hint override. Exports new MP4 copies only.
 */
class VideoEditorDialog(
    private val activity: Activity,
    private val hit: Hit,
    private val durationMs: Long
) {
    private val cancelFlag = AtomicBoolean(false)

    fun show() {
        val totalMs = durationMs.coerceAtLeast(1000L)
        var startMs = 0L
        var endMs = totalMs
        var mute = false
        var rotation = 0
        var precise = true

        val d = Dialog(activity).apply {
            requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
            window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(20), activity.dp(20), activity.dp(20), activity.dp(20))
            background = activity.shape(C.surface, 20, C.line)
        }
        box.addView(activity.label("Edit video copy", 20f, C.text, true))
        box.addView(activity.label("Trim, mute & rotate. A new copy is saved; the original video is never modified.", 13f, C.text2), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(4) })

        val startLabel = activity.label("Start: 0:00", 13f, C.text, true)
        val endLabel = activity.label("End: ${VideoLogic.formatDuration(totalMs)}", 13f, C.text, true)
        val statusLabel = activity.label("", 12f, C.accent)
        val spinner = ProgressBar(activity).apply { isIndeterminate = true; visibility = android.view.View.GONE }

        val startSeek = SeekBar(activity).apply { max = 1000; this.progress = 0 }
        val endSeek = SeekBar(activity).apply { max = 1000; this.progress = 1000 }
        startSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                startMs = (totalMs * p) / 1000L
                if (startMs >= endMs) { startMs = (endMs - 500L).coerceAtLeast(0L) }
                startLabel.text = "Start: ${VideoLogic.formatDuration(startMs)}"
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })
        endSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                endMs = (totalMs * p) / 1000L
                if (endMs <= startMs) { endMs = (startMs + 500L).coerceAtMost(totalMs) }
                endLabel.text = "End: ${VideoLogic.formatDuration(endMs)}"
            }
            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {}
        })

        box.addView(startLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(14) })
        box.addView(startSeek)
        box.addView(endLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(10) })
        box.addView(endSeek)

        val muteRow = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, activity.dp(12), 0, activity.dp(6))
            addView(activity.label("Mute audio track", 14f, C.text), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(Switch(context).apply { setOnCheckedChangeListener { _, checked -> mute = checked } })
        }
        box.addView(muteRow)

        val preciseRow = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, activity.dp(6), 0, activity.dp(6))
            addView(activity.label("Precise trim (exact start and end, re-encodes)", 14f, C.text), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(Switch(context).apply { isChecked = true; setOnCheckedChangeListener { _, checked -> precise = checked } })
        }
        box.addView(preciseRow)
        box.addView(activity.label("Off = fast, lossless, but it starts at the keyframe before your start point, so the copy can run longer.", 12f, C.muted))

        val rotBtn = activity.button("Rotation hint: 0°", null, Look.QUIET) {}
        val rotText = rotBtn.getChildAt(rotBtn.childCount - 1) as TextView
        rotBtn.setOnClickListener { rotation = (rotation + 90) % 360; rotText.text = "Rotation hint: $rotation°" }
        box.addView(rotBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(6) })

        box.addView(spinner, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = activity.dp(10); gravity = Gravity.CENTER_HORIZONTAL })
        box.addView(statusLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(6) })

        val btns = LinearLayout(activity).apply { setPadding(0, activity.dp(12), 0, 0) }
        btns.addView(activity.button("Cancel", null, Look.OUTLINE) { cancelFlag.set(true); d.dismiss() }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { rightMargin = activity.dp(6) })
        btns.addView(activity.button("Export copy", null, Look.PRIMARY) {
            val spec = VideoEditSpec(totalMs, startMs, endMs, mute, rotation)
            if (!spec.isValid) { statusLabel.text = "Pick a valid start/end range"; return@button }
            spinner.visibility = android.view.View.VISIBLE
            statusLabel.text = "Exporting…"
            Thread {
                val res = exportCopy(spec, precise) { pct -> activity.runOnUiThread { statusLabel.text = "Exporting… $pct%" } }
                activity.runOnUiThread {
                    spinner.visibility = android.view.View.GONE
                    statusLabel.text = res
                    Toast.makeText(activity, res, Toast.LENGTH_LONG).show()
                    if (res.startsWith("Saved ")) d.dismiss()
                }
            }.start()
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { leftMargin = activity.dp(6) })
        box.addView(btns)

        d.setContentView(box)
        d.show()
        d.window?.setLayout((activity.resources.displayMetrics.widthPixels * 0.92f).toInt(), WRAP_CONTENT)
    }

    private fun exportCopy(spec: VideoEditSpec, precise: Boolean, onProgress: (Int) -> Unit): String {
        val tempOut = File(activity.cacheDir, "tmp_edit_${System.currentTimeMillis()}.mp4")
        try {
            val uri = Uri.parse(hit.id)
            val baseRot = runCatching {
                val r = MediaMetadataRetriever()
                try { r.setDataSource(activity, uri); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0 } finally { r.release() }
            }.getOrDefault(0)
            val rot = (baseRot + spec.rotationDeg) % 360
            if (precise) VideoTranscode.trim(activity, uri, spec, rot, tempOut, { cancelFlag.get() }, onProgress)
            else fastTrim(uri, spec, rot, tempOut)

            val gotMs = validateExportedVideo(tempOut)
            // Precise trim must land within a few frames of the request; fast trim only reports what it got.
            if (precise && !VideoEditLogic.durationMatches(spec.trimmedDurationMs, gotMs, 700L))
                throw IOException("Result is ${VideoLogic.formatDuration(gotMs)}, expected ${VideoLogic.formatDuration(spec.trimmedDurationMs)}")

            val outName = VideoEditLogic.editedVideoName(hit.name, spec.muteAudio)
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, outName)
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Find My Photos")
            }
            val out = activity.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IOException("Not enough storage")
            try {
                activity.contentResolver.openOutputStream(out)?.use { os ->
                    tempOut.inputStream().use { ins -> ins.copyTo(os, 64 * 1024) }
                } ?: throw IOException("Write failed")
            } catch (e: Exception) {
                runCatching { activity.contentResolver.delete(out, null, null) }
                throw e
            }
            return "Saved $outName to Movies/Find My Photos (${VideoLogic.formatDuration(gotMs)}${if (precise) "" else ", fast trim"})"
        } catch (e: Exception) {
            return if (cancelFlag.get()) "Cancelled" else "Export failed: ${e.message ?: "unsupported codec"}" +
                (if (precise) ". Try turning Precise trim off" else "")
        } finally {
            tempOut.delete()
        }
    }

    /** Lossless copy of the samples. Starts at the keyframe at or before startMs; audio is cut at that same point so the tracks stay in sync. */
    private fun fastTrim(uri: Uri, spec: VideoEditSpec, rotation: Int, tempOut: File) {
        val extractor = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            extractor.setDataSource(activity, uri, null)
            muxer = MediaMuxer(tempOut.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(rotation)
            val trackMap = HashMap<Int, Int>()
            var videoSrcTrack = -1
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME) ?: continue
                if (mime.startsWith("video/") && videoSrcTrack == -1) {
                    extractor.selectTrack(i); trackMap[i] = muxer.addTrack(fmt); videoSrcTrack = i
                } else if (mime.startsWith("audio/") && !spec.muteAudio && trackMap.size < 2) {
                    extractor.selectTrack(i); trackMap[i] = muxer.addTrack(fmt)
                }
            }
            if (videoSrcTrack == -1) throw IOException("No supported video track found")
            muxer.start()

            val startUs = spec.startMs * 1000L
            val endUs = spec.endMs * 1000L
            // Find the keyframe first, then cut every track at it. Seeking all tracks to startUs left audio late.
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var keyUs = -1L
            while (extractor.sampleTrackIndex >= 0) {
                if (extractor.sampleTrackIndex == videoSrcTrack && extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) { keyUs = extractor.sampleTime; break }
                extractor.advance()
            }
            if (keyUs < 0) throw IOException("No keyframe found")
            extractor.seekTo(keyUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

            val buf = ByteBuffer.allocate(4 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            val last = HashMap<Int, Long>()
            var video = 0
            while (true) {
                if (cancelFlag.get()) throw InterruptedException("Cancelled")
                val src = extractor.sampleTrackIndex
                if (src < 0) break
                val t = extractor.sampleTime
                val isVideo = src == videoSrcTrack
                if (t >= endUs) { if (isVideo) break else { extractor.advance(); continue } }
                if (t >= keyUs) {
                    val sz = extractor.readSampleData(buf, 0)
                    if (sz < 0) break
                    val dst = trackMap[src]!!
                    val pts = VideoEditLogic.normalizePtsUs(t, keyUs, last[dst])
                    last[dst] = pts
                    info.set(0, sz, pts, if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                    muxer.writeSampleData(dst, buf, info)
                    if (isVideo) video++
                }
                extractor.advance()
            }
            if (video == 0) throw IOException("No video frames in selected range")
            muxer.stop()
        } finally {
            runCatching { extractor.release() }
            runCatching { muxer?.release() }
        }
    }

    /** Verifies the trimmed MP4 has positive duration and a decodable video frame before publishing. */
    private fun validateExportedVideo(file: File): Long {
        if (!file.exists() || file.length() <= 1024L) throw IOException("Trimmed file is empty")
        val check = MediaMetadataRetriever()
        try {
            check.setDataSource(file.absolutePath)
            val durMs = check.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            if (durMs <= 0L) throw IOException("Trimmed video has zero duration")
            val frame = check.getFrameAtTime(0L, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
            if (frame == null) throw IOException("Trimmed video has no playable frame")
            frame.recycle()
            return durMs
        } finally {
            runCatching { check.release() }
        }
    }
}
