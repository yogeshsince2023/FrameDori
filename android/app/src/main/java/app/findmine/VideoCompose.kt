package app.findmine

import android.content.ContentValues
import android.content.Context
import android.graphics.SurfaceTexture
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import android.net.Uri
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.view.Surface
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit

/**
 * Joins ranges of one or more clips into one new MP4 in a chosen shape. Video goes decoder → OpenGL → encoder so each
 * picture can be cropped or letterboxed; sound is decoded to PCM, put in one format, and encoded once.
 * Only built-in MediaCodec / MediaMuxer / OpenGL ES, no extra libraries. Never touches the source clips.
 */
object VideoCompose {
    enum class Fit { CROP, BARS }

    class Made(val width: Int, val height: Int, val durationMs: Long, val hasAudio: Boolean)

    private const val TIMEOUT_US = 10_000L
    private const val FRAME_WAIT_S = 3L
    private const val REORDER_US = 500_000L      // keep feeding this long past the end so frames shown out of order are not lost
    private const val AUDIO_SHARE = 10L          // percent of the progress bar for the sound pass
    private const val AVC = MediaFormat.MIMETYPE_VIDEO_AVC

    /** Writes the joined video to [out]. On any failure [out] is deleted and the error is rethrown. */
    fun render(
        ctx: Context, parts: List<ComposePart>, shape: ComposeShape, fit: Fit, out: File,
        cancelled: () -> Boolean, progress: (Int) -> Unit
    ): Made {
        require(parts.isNotEmpty()) { "Nothing to put together" }
        val first = firstVideo(ctx, parts[0].uri)
        val (ow, oh) = ComposeLogic.outputSize(shape, first.dispW, first.dispH)
        try {
            return Job(ctx, parts, ow, oh, fit, first.fps, out, cancelled, progress).run()
        } catch (t: Throwable) {
            runCatching { out.delete() }
            throw t
        }
    }

    /** Copies a finished file into Movies/Find My Photos as a new item. Removes the half-written item if the copy fails. */
    fun saveToMovies(ctx: Context, file: File, name: String, cancelled: () -> Boolean) {
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, name)
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(MediaStore.Video.Media.RELATIVE_PATH, "Movies/Find My Photos")
        }
        val out = ctx.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values) ?: throw IOException("Not enough storage")
        try {
            ctx.contentResolver.openOutputStream(out)?.use { os ->
                file.inputStream().use { ins ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        if (cancelled()) throw InterruptedException("Cancelled")
                        val n = ins.read(buf)
                        if (n <= 0) break
                        os.write(buf, 0, n)
                    }
                }
            } ?: throw IOException("Write failed")
        } catch (e: Exception) {
            runCatching { ctx.contentResolver.delete(out, null, null) }
            throw e
        }
    }

    // ---- small helpers --------------------------------------------------------------------------------------------

    private class FirstVideo(val dispW: Int, val dispH: Int, val fps: Int)

    private fun pickTrack(ex: MediaExtractor, prefix: String): Int {
        for (i in 0 until ex.trackCount) {
            val m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
            if (m.startsWith(prefix)) return i
        }
        return -1
    }

    private fun rotationOf(f: MediaFormat): Int = if (f.containsKey(MediaFormat.KEY_ROTATION)) f.getInteger(MediaFormat.KEY_ROTATION) else 0

    private fun displaySize(f: MediaFormat): Pair<Int, Int> {
        val w = f.getInteger(MediaFormat.KEY_WIDTH); val h = f.getInteger(MediaFormat.KEY_HEIGHT)
        val r = rotationOf(f)
        return if (r == 90 || r == 270) h to w else w to h
    }

    private fun firstVideo(ctx: Context, uri: String): FirstVideo {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(ctx, Uri.parse(uri), null)
            val vi = pickTrack(ex, "video/")
            if (vi < 0) throw IOException("No video track found")
            val f = ex.getTrackFormat(vi)
            val (w, h) = displaySize(f)
            val fps = runCatching { f.getInteger(MediaFormat.KEY_FRAME_RATE) }
                .getOrElse { runCatching { f.getFloat(MediaFormat.KEY_FRAME_RATE).toInt() }.getOrDefault(30) }
            return FirstVideo(w, h, fps.coerceIn(24, 60))
        } finally { runCatching { ex.release() } }
    }

    /** Sample rate and channel count of a clip's sound, or null when it has none. */
    private fun audioOf(ctx: Context, uri: String): IntArray? {
        val ex = MediaExtractor()
        try {
            ex.setDataSource(ctx, Uri.parse(uri), null)
            val ai = pickTrack(ex, "audio/")
            if (ai < 0) return null
            val f = ex.getTrackFormat(ai)
            return intArrayOf(f.getInteger(MediaFormat.KEY_SAMPLE_RATE), f.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
        } catch (_: Exception) {
            return null
        } finally { runCatching { ex.release() } }
    }

    // ---- the job ----------------------------------------------------------------------------------------------------

    private class Job(
        val ctx: Context, val parts: List<ComposePart>, val w: Int, val h: Int, val fit: Fit, val fps: Int,
        val out: File, val cancelled: () -> Boolean, val progress: (Int) -> Unit
    ) {
        private var encoder: MediaCodec? = null
        private var inputSurface: Surface? = null
        private var gl: Gl? = null
        private var muxer: MediaMuxer? = null
        private var audio: AacSink? = null
        private var audioNext = 0
        private var vTrack = -1
        private var aTrack = -1
        private var muxStarted = false
        private var written = 0
        private val eInfo = MediaCodec.BufferInfo()

        fun run(): Made {
            val totalUs = parts.sumOf { it.lengthMs } * 1000L
            try {
                audio = encodeAudio()
                val fmt = MediaFormat.createVideoFormat(AVC, w, h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE, (w.toLong() * h * fps / 8).toInt().coerceIn(1_500_000, 20_000_000))
                    setInteger(MediaFormat.KEY_FRAME_RATE, fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
                }
                val enc = MediaCodec.createEncoderByType(AVC)
                encoder = enc
                enc.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                val surface = enc.createInputSurface()
                inputSurface = surface
                enc.start()
                gl = Gl(surface, w, h)
                muxer = MediaMuxer(out.absolutePath, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                var offsetUs = 0L
                for (p in parts) {
                    renderPart(p, offsetUs, totalUs)
                    offsetUs += p.lengthMs * 1000L
                }
                enc.signalEndOfInputStream()
                drain(true)
                if (written == 0) throw IOException("No video frames in the chosen ranges")
                flushAudio(Long.MAX_VALUE)
                if (muxStarted) muxer?.stop()
                progress(100)
                return Made(w, h, totalUs / 1000L, audio != null)
            } finally {
                runCatching { encoder?.stop() }; runCatching { encoder?.release() }
                runCatching { gl?.release() }
                runCatching { inputSurface?.release() }
                runCatching { muxer?.release() }
                audio?.release()
            }
        }

        // -- video --

        private fun renderPart(p: ComposePart, offsetUs: Long, totalUs: Long) {
            val startUs = p.startMs * 1000L
            val endUs = p.endMs * 1000L
            val g = gl ?: throw IOException("No drawing surface")
            val ex = MediaExtractor()
            val thread = HandlerThread("compose-frames").apply { start() }
            var decoder: MediaCodec? = null
            var st: SurfaceTexture? = null
            var surface: Surface? = null
            try {
                ex.setDataSource(ctx, Uri.parse(p.uri), null)
                val vi = pickTrack(ex, "video/")
                if (vi < 0) throw IOException("No video track in one of the clips")
                val vf = ex.getTrackFormat(vi)
                val (dw, dh) = displaySize(vf)

                val scale = floatArrayOf(1f, 1f)
                val tex = floatArrayOf(0f, 0f, 1f, 1f)
                val srcRatio = dw.toFloat() / dh
                val dstRatio = w.toFloat() / h
                if (fit == Fit.CROP) {
                    val win = ComposeLogic.cropWindow(srcRatio, dstRatio, p.focusX, p.focusY)
                    tex[0] = win[0]; tex[1] = 1f - win[1] - win[3]; tex[2] = win[2]; tex[3] = win[3]
                } else {
                    val share = ComposeLogic.barsShare(srcRatio, dstRatio)
                    scale[0] = share[0]; scale[1] = share[1]
                }

                val sem = Semaphore(0)
                st = SurfaceTexture(g.texture)
                st.setOnFrameAvailableListener({ sem.release() }, Handler(thread.looper))
                surface = Surface(st)
                decoder = MediaCodec.createDecoderByType(vf.getString(MediaFormat.KEY_MIME)!!)
                decoder.configure(vf, surface, null, 0)
                decoder.start()
                ex.selectTrack(vi)
                ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)   // decode from the keyframe, show only from startUs

                val info = MediaCodec.BufferInfo()
                val matrix = FloatArray(16)
                var inputDone = false
                var done = false
                while (!done) {
                    if (cancelled()) throw InterruptedException("Cancelled")
                    if (!inputDone) {
                        val idx = decoder.dequeueInputBuffer(TIMEOUT_US)
                        if (idx >= 0) {
                            val t = ex.sampleTime
                            val size = if (t < 0 || t > endUs + REORDER_US) -1 else ex.readSampleData(decoder.getInputBuffer(idx)!!, 0)
                            if (size < 0) {
                                decoder.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true
                            } else {
                                decoder.queueInputBuffer(idx, 0, size, t, 0); ex.advance()
                            }
                        }
                    }
                    val o = decoder.dequeueOutputBuffer(info, TIMEOUT_US)
                    if (o >= 0) {
                        val pts = info.presentationTimeUs
                        val eos = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
                        if (info.size > 0 && pts >= startUs && pts < endUs) {
                            sem.drainPermits()
                            decoder.releaseOutputBuffer(o, true)
                            if (!sem.tryAcquire(FRAME_WAIT_S, TimeUnit.SECONDS)) throw IOException("The video decoder stopped delivering frames")
                            st.updateTexImage()
                            st.getTransformMatrix(matrix)
                            g.draw(matrix, scale, tex)
                            val outUs = offsetUs + (pts - startUs)
                            g.present(outUs * 1000L)
                            drain(false)
                            progress((AUDIO_SHARE + (100L - AUDIO_SHARE) * outUs / totalUs).toInt().coerceIn(0, 99))
                        } else {
                            decoder.releaseOutputBuffer(o, false)
                        }
                        if (eos || pts >= endUs) done = true
                    }
                }
            } finally {
                runCatching { decoder?.stop() }; runCatching { decoder?.release() }
                runCatching { st?.setOnFrameAvailableListener(null) }
                runCatching { surface?.release() }; runCatching { st?.release() }
                runCatching { thread.quitSafely() }
                runCatching { ex.release() }
            }
        }

        /** Moves finished video out of the encoder, writing sound that is due just before each picture so the file is interleaved. */
        private fun drain(end: Boolean) {
            val enc = encoder ?: return
            var idle = 0
            while (true) {
                val e = enc.dequeueOutputBuffer(eInfo, if (end) TIMEOUT_US else 0L)
                if (e == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!end) return
                    if (++idle > 1000) throw IOException("The video encoder did not finish")
                } else if (e == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    startMuxer(enc.outputFormat)
                } else if (e >= 0) {
                    val data = enc.getOutputBuffer(e)!!
                    if (eInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && eInfo.size > 0) {
                        if (!muxStarted) throw IOException("The video encoder gave data before its format")
                        flushAudio(eInfo.presentationTimeUs)
                        muxer!!.writeSampleData(vTrack, data, eInfo); written++
                    }
                    enc.releaseOutputBuffer(e, false)
                    if (eInfo.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }

        private fun startMuxer(format: MediaFormat) {
            val m = muxer ?: return
            vTrack = m.addTrack(format)
            audio?.format?.let { aTrack = m.addTrack(it) }
            m.start(); muxStarted = true
        }

        private fun flushAudio(uptoUs: Long) {
            val a = audio ?: return
            val m = muxer ?: return
            if (!muxStarted || aTrack < 0) return
            val info = MediaCodec.BufferInfo()
            while (audioNext < a.packets.size && a.packets[audioNext].ptsUs <= uptoUs) {
                val pk = a.packets[audioNext++]
                info.set(0, pk.data.size, pk.ptsUs, pk.flags)
                m.writeSampleData(aTrack, ByteBuffer.wrap(pk.data), info)
            }
        }

        // -- sound --

        /** Decodes every part's sound, puts it in one format and encodes it to AAC in memory. Null when no part has sound. */
        private fun encodeAudio(): AacSink? {
            var rate = 0; var ch = 0
            for (p in parts) {
                if (p.mute) continue
                val a = audioOf(ctx, p.uri) ?: continue
                rate = a[0]; ch = a[1].coerceIn(1, 2); break
            }
            if (rate == 0) return null
            val sink = AacSink(rate, ch)
            try {
                parts.forEachIndexed { i, p ->
                    audioPart(p, sink, rate, ch)
                    progress((AUDIO_SHARE * (i + 1) / parts.size).toInt().coerceIn(0, 9))
                }
                sink.finish()
            } catch (t: Throwable) { sink.release(); throw t }
            sink.release()
            return sink
        }

        private fun audioPart(p: ComposePart, sink: AacSink, outRate: Int, outCh: Int) {
            val startUs = p.startMs * 1000L
            val expected = ComposeLogic.framesFor(p.lengthMs * 1000L, outRate)
            var produced = 0L
            val ex = MediaExtractor()
            var dec: MediaCodec? = null
            try {
                val ai = if (p.mute) -1 else { ex.setDataSource(ctx, Uri.parse(p.uri), null); pickTrack(ex, "audio/") }
                if (ai >= 0) {
                    val af = ex.getTrackFormat(ai)
                    val d = MediaCodec.createDecoderByType(af.getString(MediaFormat.KEY_MIME)!!)
                    dec = d
                    d.configure(af, null, null, 0); d.start()
                    ex.selectTrack(ai)
                    ex.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                    var inRate = af.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    var inCh = af.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    var rs: Pcm.Resampler? = null
                    var cursor = 0L                       // input frames placed so far, counted from the part's start

                    fun push(src: ShortArray, frames: Int) {
                        var pcm = Pcm.channels(src, frames, inCh, outCh)
                        var n = frames
                        if (inRate != outRate) {
                            val r = rs ?: Pcm.Resampler(outCh, inRate, outRate).also { rs = it }
                            pcm = r.process(pcm, n); n = pcm.size / outCh
                        }
                        val take = minOf(n.toLong(), expected - produced).toInt()
                        if (take > 0) { sink.write(pcm, take); produced += take }
                    }

                    val info = MediaCodec.BufferInfo()
                    var inputDone = false
                    var done = false
                    while (!done && produced < expected) {
                        if (cancelled()) throw InterruptedException("Cancelled")
                        if (!inputDone) {
                            val idx = d.dequeueInputBuffer(TIMEOUT_US)
                            if (idx >= 0) {
                                val t = ex.sampleTime
                                val size = if (t < 0 || t > p.endMs * 1000L) -1 else ex.readSampleData(d.getInputBuffer(idx)!!, 0)
                                if (size < 0) { d.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inputDone = true }
                                else { d.queueInputBuffer(idx, 0, size, t, 0); ex.advance() }
                            }
                        }
                        val o = d.dequeueOutputBuffer(info, TIMEOUT_US)
                        if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                            val of = d.outputFormat
                            if (of.containsKey(MediaFormat.KEY_PCM_ENCODING) && of.getInteger(MediaFormat.KEY_PCM_ENCODING) != AudioFormat.ENCODING_PCM_16BIT)
                                throw IOException("This clip's sound is in a format the editor cannot join")
                            inRate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE); inCh = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                            rs = null
                        } else if (o >= 0) {
                            if (info.size > 0) {
                                val buf = d.getOutputBuffer(o)!!
                                buf.position(info.offset); buf.limit(info.offset + info.size); buf.order(ByteOrder.nativeOrder())
                                val n = info.size / (2 * inCh)
                                val s = ShortArray(n * inCh)
                                buf.asShortBuffer().get(s)
                                val first = Math.round((info.presentationTimeUs - startUs).toDouble() * inRate / 1_000_000.0)
                                val inLen = p.lengthMs * inRate / 1000L
                                if (first > cursor) {   // the sound starts late or has a hole: keep it in step with the picture
                                    val gap = minOf(first - cursor, inLen - cursor).toInt()
                                    if (gap > 0) { push(ShortArray(gap * inCh), gap); cursor += gap }
                                }
                                val from = if (first < cursor) (cursor - first).toInt() else 0
                                val take = minOf((n - from).toLong(), inLen - cursor).toInt()
                                if (take > 0) { push(s.copyOfRange(from * inCh, (from + take) * inCh), take); cursor += take }
                                if (cursor >= inLen) done = true
                            }
                            d.releaseOutputBuffer(o, false)
                            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) done = true
                        }
                    }
                }
            } finally {
                runCatching { dec?.stop() }; runCatching { dec?.release() }
                runCatching { ex.release() }
            }
            if (produced < expected) sink.silence(expected - produced)   // clip without sound, muted, or shorter than asked
        }
    }

    // ---- AAC encoder that keeps its packets in memory ------------------------------------------------------------

    private class AacSink(val rate: Int, val ch: Int) {
        class Packet(val data: ByteArray, val ptsUs: Long, val flags: Int)

        val packets = ArrayList<Packet>()
        var format: MediaFormat? = null
        private var fed = 0L
        private var released = false
        private val info = MediaCodec.BufferInfo()
        private val enc: MediaCodec

        init {
            val f = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, ch).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE, if (ch == 1) 96_000 else 128_000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, 16_384)
            }
            enc = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
            enc.configure(f, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
        }

        fun write(pcm: ShortArray, frames: Int) {
            var off = 0
            while (off < frames) {
                val idx = enc.dequeueInputBuffer(TIMEOUT_US)
                if (idx < 0) { drain(false); continue }
                val buf = enc.getInputBuffer(idx)!!
                buf.clear(); buf.order(ByteOrder.nativeOrder())
                val n = minOf(frames - off, buf.capacity() / (2 * ch))
                buf.asShortBuffer().put(pcm, off * ch, n * ch)
                enc.queueInputBuffer(idx, 0, n * ch * 2, fed * 1_000_000L / rate, 0)
                fed += n; off += n
                drain(false)
            }
        }

        fun silence(frames: Long) {
            val chunk = ShortArray(4096 * ch)
            var left = frames
            while (left > 0) { val n = minOf(left, 4096L).toInt(); write(chunk, n); left -= n }
        }

        fun finish() {
            var idx = enc.dequeueInputBuffer(TIMEOUT_US)
            while (idx < 0) { drain(false); idx = enc.dequeueInputBuffer(TIMEOUT_US) }
            enc.queueInputBuffer(idx, 0, 0, fed * 1_000_000L / rate, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
            drain(true)
            if (format == null) throw IOException("The sound encoder gave no format")
        }

        private fun drain(end: Boolean) {
            var idle = 0
            while (true) {
                val e = enc.dequeueOutputBuffer(info, if (end) TIMEOUT_US else 0L)
                if (e == MediaCodec.INFO_TRY_AGAIN_LATER) {
                    if (!end) return
                    if (++idle > 1000) throw IOException("The sound encoder did not finish")
                } else if (e == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    format = enc.outputFormat
                } else if (e >= 0) {
                    if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                        val bytes = ByteArray(info.size)
                        val b = enc.getOutputBuffer(e)!!
                        b.position(info.offset); b.limit(info.offset + info.size); b.get(bytes)
                        packets += Packet(bytes, info.presentationTimeUs, info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME)
                    }
                    enc.releaseOutputBuffer(e, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
                }
            }
        }

        fun release() {
            if (released) return
            released = true
            runCatching { enc.stop() }; runCatching { enc.release() }
        }
    }

    // ---- OpenGL: one external texture drawn into the encoder's input surface --------------------------------------

    private class Gl(surface: Surface, val w: Int, val h: Int) {
        private val dpy: EGLDisplay = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        private val ctx: EGLContext
        private val surf: EGLSurface
        private val program: Int
        private val aPos: Int
        private val uScale: Int
        private val uTex: Int
        private val uMatrix: Int
        val texture: Int
        private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
            .apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

        init {
            val v = IntArray(2)
            if (dpy == EGL14.EGL_NO_DISPLAY || !EGL14.eglInitialize(dpy, v, 0, v, 1)) throw IOException("No display for drawing")
            val cfgAttrs = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, EGL14.EGL_OPENGL_ES2_BIT, EGLExt.EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE
            )
            val cfg = arrayOfNulls<EGLConfig>(1)
            val count = IntArray(1)
            if (!EGL14.eglChooseConfig(dpy, cfgAttrs, 0, cfg, 0, 1, count, 0) || count[0] < 1) throw IOException("No drawing configuration for video")
            ctx = EGL14.eglCreateContext(dpy, cfg[0], EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
            surf = EGL14.eglCreateWindowSurface(dpy, cfg[0], surface, intArrayOf(EGL14.EGL_NONE), 0)
            if (ctx == EGL14.EGL_NO_CONTEXT || surf == EGL14.EGL_NO_SURFACE) throw IOException("Could not set up drawing")
            if (!EGL14.eglMakeCurrent(dpy, surf, surf, ctx)) throw IOException("Could not start drawing")

            program = link(
                "attribute vec2 aPos; uniform vec2 uScale; uniform vec4 uTex; uniform mat4 uMatrix; varying vec2 vTex;" +
                    "void main(){ gl_Position = vec4(aPos * uScale, 0.0, 1.0);" +
                    " vec2 st = uTex.xy + (aPos * 0.5 + 0.5) * uTex.zw; vTex = (uMatrix * vec4(st, 0.0, 1.0)).xy; }",
                "#extension GL_OES_EGL_image_external : require\n" +
                    "precision mediump float; varying vec2 vTex; uniform samplerExternalOES uImage;" +
                    "void main(){ gl_FragColor = texture2D(uImage, vTex); }"
            )
            aPos = GLES20.glGetAttribLocation(program, "aPos")
            uScale = GLES20.glGetUniformLocation(program, "uScale")
            uTex = GLES20.glGetUniformLocation(program, "uTex")
            uMatrix = GLES20.glGetUniformLocation(program, "uMatrix")
            val t = IntArray(1)
            GLES20.glGenTextures(1, t, 0)
            texture = t[0]
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }

        private fun compile(type: Int, src: String): Int {
            val s = GLES20.glCreateShader(type)
            GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
            val ok = IntArray(1)
            GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) { val log = GLES20.glGetShaderInfoLog(s); GLES20.glDeleteShader(s); throw IOException("Video shader failed: $log") }
            return s
        }

        private fun link(vs: String, fs: String): Int {
            val v = compile(GLES20.GL_VERTEX_SHADER, vs)
            val f = compile(GLES20.GL_FRAGMENT_SHADER, fs)
            val p = GLES20.glCreateProgram()
            GLES20.glAttachShader(p, v); GLES20.glAttachShader(p, f); GLES20.glLinkProgram(p)
            val ok = IntArray(1)
            GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
            if (ok[0] == 0) throw IOException("Video shader did not link: " + GLES20.glGetProgramInfoLog(p))
            return p
        }

        /** [tex] is (s offset, t offset, s size, t size) of the part of the picture to show; [scale] shrinks the quad for black bars. */
        fun draw(matrix: FloatArray, scale: FloatArray, tex: FloatArray) {
            GLES20.glViewport(0, 0, w, h)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glUseProgram(program)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texture)
            GLES20.glUniformMatrix4fv(uMatrix, 1, false, matrix, 0)
            GLES20.glUniform2f(uScale, scale[0], scale[1])
            GLES20.glUniform4f(uTex, tex[0], tex[1], tex[2], tex[3])
            quad.position(0)
            GLES20.glEnableVertexAttribArray(aPos)
            GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 8, quad)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            GLES20.glDisableVertexAttribArray(aPos)
        }

        fun present(ptsNs: Long) {
            EGLExt.eglPresentationTimeANDROID(dpy, surf, ptsNs)
            if (!EGL14.eglSwapBuffers(dpy, surf)) throw IOException("Could not hand a picture to the video encoder")
        }

        fun release() {
            EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
            EGL14.eglDestroySurface(dpy, surf)
            EGL14.eglDestroyContext(dpy, ctx)
            EGL14.eglReleaseThread()
            EGL14.eglTerminate(dpy)
        }
    }
}
