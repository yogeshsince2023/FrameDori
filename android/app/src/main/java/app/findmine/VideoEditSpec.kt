package app.findmine

/** Non-destructive lossless video trim/mute/rotate specification. Always exports a new MP4 copy. */
data class VideoEditSpec(
    val sourceDurationMs: Long,
    val startMs: Long = 0L,
    val endMs: Long = sourceDurationMs,
    val muteAudio: Boolean = false,
    val rotationDeg: Int = 0
) {
    val trimmedDurationMs: Long get() = (endMs - startMs).coerceAtLeast(0L)
    val isValid: Boolean get() = sourceDurationMs > 0L && startMs >= 0L && endMs > startMs && endMs <= sourceDurationMs
}

object VideoEditLogic {
    fun clampRange(startMs: Long, endMs: Long, totalMs: Long): Pair<Long, Long> {
        if (totalMs <= 0L) return 0L to 0L
        val s = startMs.coerceIn(0L, totalMs)
        val e = endMs.coerceIn(s, totalMs)
        return s to e
    }

    fun editedVideoName(original: String, muted: Boolean): String {
        val stem = original.substringBeforeLast('.').ifBlank { "video" }
        val tag = if (muted) "trimmed_muted" else "trimmed"
        return "${stem}_${tag}.mp4"
    }

    fun durationMatches(expectedMs: Long, actualMs: Long, toleranceMs: Long): Boolean =
        kotlin.math.abs(expectedMs - actualMs) <= toleranceMs

    /**
     * Normalizes sample PTS relative to the actual first written sync keyframe timestamp,
     * keeping timestamps strictly non-negative and monotonically increasing per track.
     */
    fun normalizePtsUs(sampleTimeUs: Long, basePtsUs: Long, lastPtsUs: Long?): Long {
        val rel = (sampleTimeUs - basePtsUs).coerceAtLeast(0L)
        return if (lastPtsUs != null && rel <= lastPtsUs) lastPtsUs + 1L else rel
    }
}
