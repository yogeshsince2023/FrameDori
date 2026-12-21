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

    /** Millisecond-precision time formatting for the trim editor (e.g. "0:01.250" or "1:02:03.050"). */
    fun formatTimeMs(ms: Long): String {
        val clamped = ms.coerceAtLeast(0L)
        val totalSec = clamped / 1000L
        val millis = clamped % 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) String.format(java.util.Locale.US, "%d:%02d:%02d.%03d", h, m, s, millis)
        else String.format(java.util.Locale.US, "%d:%02d.%03d", m, s, millis)
    }

    /** Rough proportional output size estimate for a trimmed video clip. */
    fun estimateTrimSizeBytes(sourceBytes: Long?, startMs: Long, endMs: Long, totalMs: Long): Long? {
        if (sourceBytes == null || sourceBytes <= 0L || totalMs <= 0L) return null
        val frac = ((endMs - startMs).coerceIn(0L, totalMs)).toDouble() / totalMs.toDouble()
        return (sourceBytes * frac).toLong().coerceAtLeast(1024L)
    }

    /**
     * Normalizes sample PTS relative to the actual leading sync keyframe timestamp.
     * - For audio (no B-frame reordering): keeps timestamps strictly non-negative and monotonic.
     * - For video (may have B-frame decode order): preserves true relative PTS offset >= 0L
     *   so frame pacing matches the original stream.
     */
    fun normalizePtsUs(sampleTimeUs: Long, basePtsUs: Long, lastPtsUs: Long?, isVideo: Boolean = false): Long {
        val rel = (sampleTimeUs - basePtsUs).coerceAtLeast(0L)
        return if (!isVideo && lastPtsUs != null && rel <= lastPtsUs) lastPtsUs + 1L else rel
    }
}
