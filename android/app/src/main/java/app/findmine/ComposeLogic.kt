package app.findmine

import kotlin.math.abs
import kotlin.math.roundToInt

/** One piece of the finished video: a range of one clip. [uri] is the clip's content:// id. */
data class ComposePart(
    val uri: String,
    val startMs: Long,
    val endMs: Long,
    /** Where the kept window sits when the picture is wider or taller than the output: 0 = left/top, 1 = right/bottom. */
    val focusX: Float = 0.5f,
    val focusY: Float = 0.5f,
    val mute: Boolean = false
) {
    val lengthMs: Long get() = endMs - startMs
}

/** The shape of the finished video. The pixel sizes match the PC's `shots-render` (short side 1080). */
enum class ComposeShape(val label: String, val w: Int, val h: Int) {
    ORIGINAL("Original", 0, 0),
    VERTICAL("9:16", 1080, 1920),
    HORIZONTAL("16:9", 1920, 1080),
    FEED("4:5", 1080, 1350),
    SQUARE("1:1", 1080, 1080);

    companion object {
        fun byName(name: String): ComposeShape? = entries.firstOrNull { it.label == name }
    }
}

object ComposeLogic {
    const val MIN_PART_MS = 100L
    private const val MAX_LONG_SIDE = 1920

    private fun even(v: Double) = ((v / 2.0).roundToInt() * 2).coerceAtLeast(2)

    /** Pixels of the output. ORIGINAL keeps the first clip's shape, long side at most 1920, both sides even. */
    fun outputSize(shape: ComposeShape, firstW: Int, firstH: Int): Pair<Int, Int> {
        if (shape != ComposeShape.ORIGINAL) return shape.w to shape.h
        val long = maxOf(firstW, firstH).coerceAtLeast(2)
        val k = if (long > MAX_LONG_SIDE) MAX_LONG_SIDE.toDouble() / long else 1.0
        return even(firstW * k) to even(firstH * k)
    }

    /** The part of the picture that stays when it fills the output: (left, top, width, height) as fractions, top measured from the top edge. */
    fun cropWindow(srcRatio: Float, dstRatio: Float, focusX: Float, focusY: Float): FloatArray {
        val fx = focusX.coerceIn(0f, 1f)
        val fy = focusY.coerceIn(0f, 1f)
        return when {
            abs(srcRatio / dstRatio - 1f) < 0.005f -> floatArrayOf(0f, 0f, 1f, 1f)
            srcRatio > dstRatio -> { val w = dstRatio / srcRatio; floatArrayOf((1f - w) * fx, 0f, w, 1f) }
            else -> { val h = srcRatio / dstRatio; floatArrayOf(0f, (1f - h) * fy, 1f, h) }
        }
    }

    /** With the whole picture shown (black bars): the share of the output's width and height the picture covers. */
    fun barsShare(srcRatio: Float, dstRatio: Float): FloatArray = when {
        abs(srcRatio / dstRatio - 1f) < 0.005f -> floatArrayOf(1f, 1f)
        srcRatio > dstRatio -> floatArrayOf(1f, dstRatio / srcRatio)
        else -> floatArrayOf(srcRatio / dstRatio, 1f)
    }

    /** "Remove the selected part": what is left either side of [startMs, endMs), as (from, to) pairs, dropping slivers. */
    fun keepAroundRemoval(totalMs: Long, startMs: Long, endMs: Long): List<Pair<Long, Long>> =
        listOf(0L to startMs.coerceIn(0L, totalMs), endMs.coerceIn(0L, totalMs) to totalMs).filter { it.second - it.first >= MIN_PART_MS }

    /** A part limited to what the clip really has; null when too little is left to be worth a part. */
    fun clampPart(part: ComposePart, clipDurationMs: Long?): ComposePart? {
        val end = if (clipDurationMs != null && clipDurationMs > 0) minOf(part.endMs, clipDurationMs) else part.endMs
        val start = part.startMs.coerceAtLeast(0L)
        return if (end - start >= MIN_PART_MS) part.copy(startMs = start, endMs = end) else null
    }

    /** Audio frames that fit in [us] at [rate] Hz. */
    fun framesFor(us: Long, rate: Int): Long = us * rate / 1_000_000L

    /** The plan's shots as parts. Shots from other places than this phone (not content://) cannot be read here and are left out. */
    fun partsOf(plan: ShotPlan): List<ComposePart> =
        plan.rows.filter { it.sourceId.startsWith("content://") }
            .map { ComposePart(it.sourceId, it.startMs, it.endMs, mute = it.audio == "silent") }

    /** Name of a made video: plan shape and time, so two plans never collide. */
    fun planVideoName(destination: String, stamp: String): String = "plan-${destination.replace(':', 'x')}-$stamp.mp4"

    /** Name of an edited video that was reshaped or had a part removed. */
    fun editedName(original: String, shape: ComposeShape, removedMiddle: Boolean): String {
        val stem = original.substringBeforeLast('.').ifBlank { "video" }
        val bits = buildList {
            if (removedMiddle) add("cut")
            if (shape != ComposeShape.ORIGINAL) add(shape.label.replace(':', 'x'))
        }
        return "${stem}_${bits.joinToString("_").ifBlank { "edited" }}.mp4"
    }
}

/** Interleaved 16-bit PCM helpers for joining sound from clips with different formats. */
object Pcm {
    /** 1 to 2 channels repeats the sample, 2 to 1 averages, more than 2 keeps the first channels. Returns [frames] frames. */
    fun channels(src: ShortArray, frames: Int, inCh: Int, outCh: Int): ShortArray {
        if (inCh == outCh) return if (src.size == frames * inCh) src else src.copyOf(frames * inCh)
        val out = ShortArray(frames * outCh)
        for (f in 0 until frames) {
            if (outCh == 1) {
                var sum = 0
                for (c in 0 until inCh) sum += src[f * inCh + c]
                out[f] = (sum / inCh).toShort()
            } else {
                for (c in 0 until outCh) out[f * outCh + c] = src[f * inCh + minOf(c, inCh - 1)]
            }
        }
        return out
    }

    /**
     * Linear resampler that keeps its place between buffers. Positions are whole numbers (output index times the input
     * rate), so cutting a stream into pieces gives exactly the same samples as one long buffer.
     */
    class Resampler(private val ch: Int, private val inRate: Int, private val outRate: Int) {
        private var outIndex = 0L                     // output frames made so far
        private var consumed = 0L                     // input frames in the buffers already processed
        private val last = ShortArray(ch)             // the frame just before the next buffer

        fun process(src: ShortArray, frames: Int): ShortArray {
            if (frames <= 0) return ShortArray(0)
            val out = ShortArray(((frames.toLong() * outRate / inRate).toInt() + 4) * ch)
            var o = 0
            while (true) {
                val num = outIndex * inRate                       // where this output frame sits in the input, times outRate
                val i = num / outRate - consumed                  // frame index inside this buffer; -1 means the last frame of the previous one
                if (i + 1 >= frames) break
                val f = (num % outRate).toDouble() / outRate
                for (c in 0 until ch) {
                    val a = if (i < 0) last[c].toInt() else src[(i * ch + c).toInt()].toInt()
                    val b = src[((i + 1) * ch + c).toInt()].toInt()
                    out[o++] = (a + (b - a) * f).roundToInt().toShort()
                }
                outIndex++
            }
            consumed += frames
            for (c in 0 until ch) last[c] = src[(frames - 1) * ch + c]
            return out.copyOf(o)
        }
    }
}
