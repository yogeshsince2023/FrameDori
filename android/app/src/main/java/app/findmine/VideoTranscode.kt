package app.findmine

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer

/**
 * Frame-accurate trim: video is decoded straight onto an encoder surface and only frames inside
 * [startMs, endMs) are kept; audio is copied untouched from the same start point, so both tracks
 * begin together. Only built-in MediaCodec / MediaMuxer, no extra libraries.
 */
object VideoTranscode {
    private const val TIMEOUT_US = 10_000L

    fun trim(
        ctx: Context, uri: Uri, spec: VideoEditSpec, rotationHint: Int, out: File,
        cancelled: () -> Boolean, progress: (Int) -> Unit
    ) {
        val startUs = spec.startMs * 1000L
        val endUs = spec.endMs * 1000L
        val vEx = MediaExtractor().apply { setDataSource(ctx, uri, null) }
        val aEx = MediaExtractor().apply { setDataSource(ctx, uri, null) }
        var decoder: MediaCodec? = null
        var encoder: MediaCodec? = null
        var muxer: MediaMuxer? = null
        try {
            var vi = -1; var ai = -1
            for (i in 0 until vEx.trackCount) {
                val m = vEx.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (vi < 0 && m.startsWith("video/")) vi = i
                if (ai < 0 && m.startsWith("audio/")) ai = i
            }
            if (vi < 0) throw IOException("No video track found")
            val vf = vEx.getTrackFormat(vi)
            val w = vf.getInteger(MediaFormat.KEY_WIDTH) and 1.inv()
            val h = vf.getInteger(MediaFormat.KEY_HEIGHT) and 1.inv()
            val fps = if (vf.containsKey(MediaFormat.KEY_FRAME_RATE)) vf.getInteger(MediaFormat.KEY_FRAME_RATE).coerceIn(1, 120) else 30
            val bitrate = if (vf.containsKey(MediaFormat.KEY_BIT_RATE)) vf.getInteger(MediaFormat.KEY_BIT_RATE)
                else (w.toLong() * h * fps / 8).toInt()   // about 0.12 bit per pixel when the file does not say
            val ef = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate.coerceIn(500_000, 40_000_000))
                setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            }
            encoder = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            encoder.configure(ef, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            val surface = encoder.createInputSurface()
            encoder.start()
            decoder = MediaCodec.createDecoderByType(vf.getString(MediaFormat.KEY_MIME)!!)
            decoder.configure(vf, surface, null, 0)
            decoder.start()

            muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer.setOrientationHint(rotationHint % 360)
            vEx.selectTrack(vi)
            vEx.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)   // decode from the keyframe, show only from startUs

            val inBuf = ByteBuffer.allocate(4 * 1024 * 1024)
            val dInfo = MediaCodec.BufferInfo()
            val eInfo = MediaCodec.BufferInfo()
            var vTrack = -1; var aTrack = -1
            var muxStarted = false
            var inputDone = false; var decoderDone = false; var encoderDone = false
            var written = 0

            while (!encoderDone) {
                if (cancelled()) throw InterruptedException("Cancelled")
                if (!inputDone) {
                    val idx = decoder.dequeueInputBuffer(TIMEOUT_US)
                    if (idx >= 0) {
                        val t = vEx.sampleTime
                        val sz = if (t < 0 || t > endUs) -1 else vEx.readSampleData(inBuf, 0)
                        if (sz < 0) {
                            decoder.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                        } else {
                            decoder.getInputBuffer(idx)!!.apply { clear(); put(inBuf.array(), 0, sz) }
                            decoder.queueInputBuffer(idx, 0, sz, t, 0); vEx.advance()
                        }
                    }
                }
                if (!decoderDone) {
                    val idx = decoder.dequeueOutputBuffer(dInfo, TIMEOUT_US)
                    if (idx >= 0) {
                        val pts = dInfo.presentationTimeUs
                        val eos = dInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        val show = dInfo.size > 0 && pts >= startUs && pts < endUs
                        if (show) decoder.releaseOutputBuffer(idx, (pts - startUs) * 1000L) else decoder.releaseOutputBuffer(idx, false)
                        if (show) progress((100 * (pts - startUs) / (endUs - startUs)).toInt().coerceIn(0, 99))
                        if (eos || pts >= endUs) { encoder.signalEndOfInputStream(); decoderDone = true }
                    }
                }
                val e = encoder.dequeueOutputBuffer(eInfo, TIMEOUT_US)
                if (e == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    vTrack = muxer.addTrack(encoder.outputFormat)
                    if (ai >= 0 && !spec.muteAudio) aTrack = muxer.addTrack(aEx.getTrackFormat(ai))
                    muxer.start(); muxStarted = true
                } else if (e >= 0) {
                    val data = encoder.getOutputBuffer(e)!!
                    if (eInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && eInfo.size > 0 && muxStarted) {
                        muxer.writeSampleData(vTrack, data, eInfo); written++
                    }
                    encoder.releaseOutputBuffer(e, false)
                    if (eInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) encoderDone = true
                }
            }
            if (written == 0) throw IOException("No video frames in selected range")

            // shortcut: audio is written after all video, so the file is not interleaved; fine for local playback.
            if (aTrack >= 0) {   // audio frames are all independent, so the cut is exact to one frame (about 20 ms)
                aEx.selectTrack(ai)
                aEx.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val ab = ByteBuffer.allocate(1024 * 1024)
                val abi = MediaCodec.BufferInfo()
                var last = -1L
                while (true) {
                    val t = aEx.sampleTime
                    if (t < 0 || t >= endUs) break
                    if (t >= startUs) {
                        val sz = aEx.readSampleData(ab, 0)
                        if (sz < 0) break
                        abi.set(0, sz, maxOf(t - startUs, last + 1), if (aEx.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0)
                        last = abi.presentationTimeUs
                        muxer.writeSampleData(aTrack, ab, abi)
                    }
                    aEx.advance()
                }
            }
            muxer.stop()
        } finally {
            runCatching { decoder?.stop() }; runCatching { decoder?.release() }
            runCatching { encoder?.stop() }; runCatching { encoder?.release() }
            runCatching { muxer?.release() }
            runCatching { vEx.release() }; runCatching { aEx.release() }
        }
    }
}
