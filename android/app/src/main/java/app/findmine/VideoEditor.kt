package app.findmine

import android.app.Activity
import android.app.Dialog
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.media.MediaPlayer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import android.widget.VideoView
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Video editor with live preview, thumbnail timeline, millisecond trim controls,
 * Play-selected preview, size estimation, precise re-encode or keyframe-safe fast trim,
 * and cancellation at every processing stage. Always saves a new copy to Movies/Find My Photos.
 */
class VideoEditorDialog(
    private val activity: Activity,
    private val hit: Hit,
    private val durationMs: Long,
    private val sourceSizeBytes: Long? = null,
    private val onMoment: ((startMs: Long, endMs: Long) -> Unit)? = null
) {
    private val cancelFlag = AtomicBoolean(false)
    private val handler = Handler(Looper.getMainLooper())
    private var playingRange = false
    private var exporting = false

    fun show() {
        val totalMs = durationMs.coerceAtLeast(1000L)
        var startMs = 0L
        var endMs = totalMs
        var mute = false
        var rotation = 0
        var precise = true

        val d = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        d.window?.setBackgroundDrawable(ColorDrawable(C.bg))

        val root = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(C.bg)
        }

        // Top bar
        val top = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(C.surface)
            setPadding(activity.dp(8), activity.dp(28), activity.dp(12), activity.dp(8))
        }
        val cancelBtn = activity.label("Cancel", 14f, C.text2, true).apply {
            setPadding(activity.dp(12), activity.dp(10), activity.dp(12), activity.dp(10)); isClickable = true
        }
        top.addView(cancelBtn)
        top.addView(activity.label("Trim & Edit Video", 16f, C.text, true).apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        val exportBtn = activity.button("Export copy", null, Look.PRIMARY) {}
        exportBtn.minimumHeight = activity.dp(38)
        exportBtn.setPadding(activity.dp(12), 0, activity.dp(12), 0)
        top.addView(exportBtn)
        root.addView(top)

        // Live video preview
        val previewBox = FrameLayout(activity).apply { setBackgroundColor(Color.BLACK) }
        val videoView = VideoView(activity)
        previewBox.addView(videoView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT, Gravity.CENTER))
        root.addView(previewBox, LinearLayout.LayoutParams(MATCH_PARENT, (activity.resources.displayMetrics.heightPixels * 0.30f).toInt()))

        // Scrollable controls
        val scroll = ScrollView(activity).apply { isVerticalScrollBarEnabled = false; setBackgroundColor(C.surface) }
        val box = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(activity.dp(16), activity.dp(12), activity.dp(16), activity.dp(24))
        }

        // Thumbnail timeline strip
        val timeline = LinearLayout(activity).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(C.bg)
        }
        val thumbCount = 7
        val thumbViews = List(thumbCount) {
            ImageView(activity).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                setBackgroundColor(C.raised)
            }.also { iv ->
                timeline.addView(iv, LinearLayout.LayoutParams(0, activity.dp(44), 1f).apply {
                    rightMargin = if (it < thumbCount - 1) activity.dp(1) else 0
                })
            }
        }
        box.addView(timeline, LinearLayout.LayoutParams(MATCH_PARENT, activity.dp(44)))

        val summaryLabel = activity.label("", 13f, C.accent, true)
        val startLabel = activity.label("", 12f, C.text, true)
        val endLabel = activity.label("", 12f, C.text, true)
        val statusLabel = activity.label("Original video is never modified.", 12f, C.muted)
        val spinner = ProgressBar(activity).apply { isIndeterminate = true; visibility = View.GONE }

        fun refreshLabels() {
            startLabel.text = "Start: ${VideoEditLogic.formatTimeMs(startMs)}"
            endLabel.text = "End: ${VideoEditLogic.formatTimeMs(endMs)}"
            val selMs = (endMs - startMs).coerceAtLeast(0L)
            val est = VideoEditLogic.estimateTrimSizeBytes(sourceSizeBytes, startMs, endMs, totalMs)
            val estText = est?.let { " · ~${PhotoLogic.formatBytes(it)}" } ?: ""
            summaryLabel.text = "Selected: ${VideoEditLogic.formatTimeMs(selMs)}$estText"
        }
        refreshLabels()

        box.addView(summaryLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(10) })

        val startSeek = SeekBar(activity).apply { max = 1000; this.progress = 0 }
        val endSeek = SeekBar(activity).apply { max = 1000; this.progress = 1000 }
        startSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                startMs = (totalMs * p) / 1000L
                if (startMs >= endMs) startMs = (endMs - 200L).coerceAtLeast(0L)
                refreshLabels()
                if (fromUser) seekThrottled(videoView, startMs)
            }
            override fun onStartTrackingTouch(s: SeekBar?) { playingRange = false; runCatching { videoView.pause() } }
            override fun onStopTrackingTouch(s: SeekBar?) { seekExact(videoView, startMs) }
        })
        endSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                endMs = (totalMs * p) / 1000L
                if (endMs <= startMs) endMs = (startMs + 200L).coerceAtMost(totalMs)
                refreshLabels()
                if (fromUser) seekThrottled(videoView, endMs)
            }
            override fun onStartTrackingTouch(s: SeekBar?) { playingRange = false; runCatching { videoView.pause() } }
            override fun onStopTrackingTouch(s: SeekBar?) { seekExact(videoView, endMs) }
        })

        box.addView(startLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(8) })
        box.addView(startSeek)
        box.addView(endLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(8) })
        box.addView(endSeek)

        // Play selected portion button
        val playSelBtn = activity.button("Play selected", "photos", Look.QUIET) {}
        val playSelText = playSelBtn.getChildAt(playSelBtn.childCount - 1) as TextView
        val stopTicker = object : Runnable {
            override fun run() {
                if (!playingRange || !d.isShowing) return
                val pos = runCatching { videoView.currentPosition.toLong() }.getOrDefault(0L)
                if (pos >= endMs) {
                    playingRange = false
                    runCatching { videoView.pause() }
                    seekExact(videoView, startMs)
                    playSelText.text = "Play selected"
                } else {
                    handler.postDelayed(this, 60L)
                }
            }
        }
        playSelBtn.setOnClickListener {
            if (playingRange) {
                playingRange = false
                runCatching { videoView.pause() }
                playSelText.text = "Play selected"
            } else {
                playingRange = true
                playSelText.text = "Stop preview"
                seekExact(videoView, startMs)
                runCatching { videoView.start() }
                handler.postDelayed(stopTicker, 60L)
            }
        }
        box.addView(playSelBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(10) })
        onMoment?.let { save ->
            box.addView(activity.button("Save range as moment", "plus", Look.QUIET) {
                if (endMs - startMs < 500L) android.widget.Toast.makeText(activity, "Pick a range of at least half a second", android.widget.Toast.LENGTH_SHORT).show()
                else save(startMs, endMs)
            }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(8) })
        }

        val muteRow = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, activity.dp(12), 0, activity.dp(4))
            addView(activity.label("Mute audio track", 14f, C.text), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(Switch(context).apply { setOnCheckedChangeListener { _, checked -> mute = checked } })
        }
        box.addView(muteRow)

        val preciseRow = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, activity.dp(4), 0, activity.dp(4))
            addView(activity.label("Precise trim (exact frame cut, re-encodes)", 14f, C.text), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(Switch(context).apply { isChecked = true; setOnCheckedChangeListener { _, checked -> precise = checked } })
        }
        box.addView(preciseRow)
        box.addView(activity.label("Off = fast lossless copy starting at the previous keyframe, preserving frame timestamps & audio sync.", 12f, C.muted))

        // Reshape and cut-out both go through VideoCompose, which always re-encodes.
        var removeMiddle = false
        var shape = ComposeShape.ORIGINAL
        var focus = 0.5f
        var wholePicture = false
        box.addView(activity.label("Reshape and cut out (re-encodes)", 13f, C.accent, true), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(16) })
        box.addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, activity.dp(8), 0, activity.dp(4))
            addView(activity.label("Remove the selected part, keep the rest", 14f, C.text), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(Switch(context).apply { setOnCheckedChangeListener { _, checked -> removeMiddle = checked } })
        })
        box.addView(activity.label("Frame as", 14f, C.text), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(8) })
        val shapeRow = LinearLayout(activity)
        val positionBox = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL; visibility = View.GONE }
        fun drawShapes() {
            shapeRow.removeAllViews()
            ComposeShape.entries.forEach { s ->
                shapeRow.addView(reshapeChip(s.label, s == shape) { shape = s; drawShapes() },
                    LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { rightMargin = activity.dp(6) })
            }
            positionBox.visibility = if (shape == ComposeShape.ORIGINAL) View.GONE else View.VISIBLE
        }
        drawShapes()
        box.addView(HorizontalScrollView(activity).apply { isHorizontalScrollBarEnabled = false; addView(shapeRow) }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(6) })
        positionBox.addView(activity.label("What to keep when the shape is narrower: left or top, to right or bottom", 12f, C.muted), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(10) })
        positionBox.addView(SeekBar(activity).apply {
            max = 100; this.progress = 50
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) { focus = p / 100f }
                override fun onStartTrackingTouch(s: SeekBar?) {}
                override fun onStopTrackingTouch(s: SeekBar?) {}
            })
        })
        positionBox.addView(LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, activity.dp(4), 0, activity.dp(4))
            addView(activity.label("Keep the whole picture, add black bars", 14f, C.text), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(Switch(context).apply { setOnCheckedChangeListener { _, checked -> wholePicture = checked } })
        })
        box.addView(positionBox)
        box.addView(activity.label("Reshaping or removing a part always re-encodes, so the Precise and Rotation settings are not used then.", 12f, C.muted))

        val rotBtn = activity.button("Rotation hint: 0°", null, Look.QUIET) {}
        val rotText = rotBtn.getChildAt(rotBtn.childCount - 1) as TextView
        rotBtn.setOnClickListener { rotation = (rotation + 90) % 360; rotText.text = "Rotation hint: $rotation°" }
        box.addView(rotBtn, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(8) })

        box.addView(spinner, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = activity.dp(10); gravity = Gravity.CENTER_HORIZONTAL })
        box.addView(statusLabel, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = activity.dp(6) })

        scroll.addView(box)
        root.addView(scroll, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))

        cancelBtn.setOnClickListener {
            cancelFlag.set(true)
            playingRange = false
            if (!exporting) d.dismiss()
            else statusLabel.text = "Cancelling…"
        }

        exportBtn.setOnClickListener {
            if (exporting) return@setOnClickListener
            val spec = VideoEditSpec(totalMs, startMs, endMs, mute, rotation)
            if (!spec.isValid) { statusLabel.text = "Pick a valid start/end range"; return@setOnClickListener }
            val compose = removeMiddle || shape != ComposeShape.ORIGINAL
            val parts = if (!compose) emptyList() else {
                val ranges = if (removeMiddle) ComposeLogic.keepAroundRemoval(totalMs, startMs, endMs) else listOf(startMs to endMs)
                ranges.map { (a, b) -> ComposePart(hit.id, a, b, focus, focus, mute) }
            }
            if (compose && parts.isEmpty()) { statusLabel.text = "Nothing would be left. Pick a smaller part to remove"; return@setOnClickListener }
            val fit = if (wholePicture) VideoCompose.Fit.BARS else VideoCompose.Fit.CROP
            val removed = removeMiddle
            val framed = shape
            playingRange = false
            runCatching { videoView.pause() }
            playSelText.text = "Play selected"
            cancelFlag.set(false)
            exporting = true
            spinner.visibility = View.VISIBLE
            statusLabel.text = "Exporting…"
            Thread {
                val onPct = { pct: Int ->
                    activity.runOnUiThread {
                        if (!cancelFlag.get()) statusLabel.text = "Exporting… $pct%"
                    }
                }
                val res = if (compose) exportComposed(parts, framed, fit, removed, onPct) else exportCopy(spec, precise, onPct)
                activity.runOnUiThread {
                    exporting = false
                    spinner.visibility = View.GONE
                    statusLabel.text = res
                    Toast.makeText(activity, res, Toast.LENGTH_LONG).show()
                    if (res.startsWith("Saved ") || res == "Cancelled") d.dismiss()
                }
            }.start()
        }

        d.setOnDismissListener {
            playingRange = false
            cancelFlag.set(true)
            handler.removeCallbacksAndMessages(null)
            runCatching { videoView.stopPlayback() }
        }

        d.setContentView(root)
        d.show()

        // Load preview video paused at start frame
        runCatching {
            videoView.setVideoURI(Uri.parse(hit.id))
            videoView.setOnPreparedListener { mp ->
                mp.isLooping = false
                previewPlayer = mp
                runCatching { videoView.seekTo(1) }
            }
        }

        // Decode timeline thumbnails off UI thread
        Thread {
            val r = MediaMetadataRetriever()
            try {
                r.setDataSource(activity, Uri.parse(hit.id))
                for (i in 0 until thumbCount) {
                    if (cancelFlag.get() || !d.isShowing) break
                    val tUs = ((totalMs * i) / maxOf(1, thumbCount - 1)) * 1000L
                    val raw = r.getFrameAtTime(tUs, MediaMetadataRetriever.OPTION_CLOSEST_SYNC) ?: continue
                    val scaled = Bitmap.createScaledBitmap(raw, 96, 96, true)
                    if (scaled !== raw) raw.recycle()
                    activity.runOnUiThread { if (d.isShowing) thumbViews[i].setImageBitmap(scaled) }
                }
            } catch (_: Exception) {
                // Keep placeholder strip cleanly if retriever cannot decode frames
            } finally {
                runCatching { r.release() }
            }
        }.start()
    }

    private var previewPlayer: MediaPlayer? = null

    /**
     * Seek to the frame at [ms]. VideoView.seekTo snaps back to the previous keyframe, which on a clip with
     * sparse keyframes is seconds early, so "Play selected" would start before the chosen start.
     * Used when playback starts or a slider is released; dragging keeps the cheaper snapping seek.
     */
    private fun seekExact(v: VideoView, ms: Long) {
        val mp = previewPlayer
        if (mp != null) runCatching { mp.seekTo(ms, MediaPlayer.SEEK_CLOSEST) } else runCatching { v.seekTo(ms.toInt()) }
    }

    private var lastSeekAt = 0L
    /** VideoView seeks are slow; while a slider is dragged, ask for a new frame at most every 120 ms. */
    private fun seekThrottled(v: VideoView, ms: Long) {
        val now = System.currentTimeMillis()
        if (now - lastSeekAt >= 120L) { lastSeekAt = now; runCatching { v.seekTo(ms.toInt()) } }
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
            if (cancelFlag.get()) return "Cancelled"

            if (precise) VideoTranscode.trim(activity, uri, spec, rot, tempOut, { cancelFlag.get() }, onProgress)
            else fastTrim(uri, spec, rot, tempOut, onProgress)

            if (cancelFlag.get()) return "Cancelled"
            val gotMs = validateExportedVideo(tempOut)
            if (precise && !VideoEditLogic.durationMatches(spec.trimmedDurationMs, gotMs, 700L))
                throw IOException("Result is ${VideoEditLogic.formatTimeMs(gotMs)}, expected ${VideoEditLogic.formatTimeMs(spec.trimmedDurationMs)}")

            if (cancelFlag.get()) return "Cancelled"
            val outName = VideoEditLogic.editedVideoName(hit.name, spec.muteAudio)
            saveToMovies(tempOut, outName)
            return "Saved $outName to Movies/Find My Photos (${VideoEditLogic.formatTimeMs(gotMs)}${if (precise) "" else ", fast trim"})"
        } catch (e: Exception) {
            return if (cancelFlag.get()) "Cancelled" else "Export failed: ${e.message ?: "unsupported codec"}" +
                (if (precise) ". Try turning Precise trim off" else "")
        } finally {
            tempOut.delete()
        }
    }

    /** Reshape and/or join ranges of this clip into a new copy (VideoCompose). Same checks and the same save as a trim. */
    private fun exportComposed(parts: List<ComposePart>, shape: ComposeShape, fit: VideoCompose.Fit, removedMiddle: Boolean, onProgress: (Int) -> Unit): String {
        val tempOut = File(activity.cacheDir, "tmp_compose_${System.currentTimeMillis()}.mp4")
        try {
            if (cancelFlag.get()) return "Cancelled"
            val made = VideoCompose.render(activity, parts, shape, fit, tempOut, { cancelFlag.get() }, onProgress)
            if (cancelFlag.get()) return "Cancelled"
            val gotMs = validateExportedVideo(tempOut)
            if (!VideoEditLogic.durationMatches(made.durationMs, gotMs, 700L))
                throw IOException("Result is ${VideoEditLogic.formatTimeMs(gotMs)}, expected ${VideoEditLogic.formatTimeMs(made.durationMs)}")
            val outName = ComposeLogic.editedName(hit.name, shape, removedMiddle)
            saveToMovies(tempOut, outName)
            return "Saved $outName to Movies/Find My Photos (${VideoEditLogic.formatTimeMs(gotMs)}, ${made.width}x${made.height})"
        } catch (e: Exception) {
            return if (cancelFlag.get()) "Cancelled" else "Export failed: ${e.message ?: "unsupported codec"}"
        } finally {
            tempOut.delete()
        }
    }

    private fun saveToMovies(tempOut: File, outName: String) = VideoCompose.saveToMovies(activity, tempOut, outName) { cancelFlag.get() }

    private fun reshapeChip(text: String, on: Boolean, tap: () -> Unit) = activity.label(text, 14f, if (on) C.onAccent else C.text2, true).apply {
        gravity = Gravity.CENTER; minHeight = activity.dp(40); setPadding(activity.dp(14), 0, activity.dp(14), 0)
        background = activity.shape(if (on) C.accent else C.raised, 20)
        isClickable = true; isSelected = on; contentDescription = text; setOnClickListener { tap() }; pressable()
    }

    /**
     * Lossless copy of samples starting at the keyframe at or before startMs.
     * Preserves true relative video presentation timestamps (supports B-frame reordering without distortion)
     * and keeps audio cut synchronized to the exact same keyframe timestamp.
     */
    private fun fastTrim(uri: Uri, spec: VideoEditSpec, rotation: Int, tempOut: File, onProgress: (Int) -> Unit) {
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
            // Find the video keyframe at or before startUs first, then seek back to that exact keyframe.
            extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            var keyUs = -1L
            while (extractor.sampleTrackIndex >= 0) {
                if (cancelFlag.get()) throw InterruptedException("Cancelled")
                if (extractor.sampleTrackIndex == videoSrcTrack && (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) {
                    keyUs = extractor.sampleTime
                    break
                }
                extractor.advance()
            }
            if (keyUs < 0L) throw IOException("No keyframe found")
            extractor.seekTo(keyUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)

            val buf = ByteBuffer.allocate(4 * 1024 * 1024)
            val info = MediaCodec.BufferInfo()
            val lastAudioPts = HashMap<Int, Long>()
            var videoCount = 0
            val spanUs = (endUs - keyUs).coerceAtLeast(1L)
            var lastPct = -1

            while (true) {
                if (cancelFlag.get()) throw InterruptedException("Cancelled")
                val src = extractor.sampleTrackIndex
                if (src < 0) break
                val t = extractor.sampleTime
                if (t < 0L) { extractor.advance(); continue }
                val isVideo = src == videoSrcTrack
                if (t > endUs) {
                    if (isVideo) break
                    extractor.advance()
                    continue
                }
                if (t >= keyUs) {
                    val sz = extractor.readSampleData(buf, 0)
                    if (sz < 0) break
                    val dst = trackMap[src]!!
                    val pts = VideoEditLogic.normalizePtsUs(t, keyUs, lastAudioPts[dst], isVideo = isVideo)
                    if (!isVideo) lastAudioPts[dst] = pts
                    val flags = if ((extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC) != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    info.set(0, sz, pts, flags)
                    muxer.writeSampleData(dst, buf, info)
                    if (isVideo) {
                        videoCount++
                        val pct = (((t - keyUs) * 100L) / spanUs).toInt().coerceIn(0, 99)
                        if (pct != lastPct && pct % 10 == 0) { lastPct = pct; onProgress(pct) }
                    }
                }
                extractor.advance()
            }
            if (videoCount == 0) throw IOException("No video frames in selected range")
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
