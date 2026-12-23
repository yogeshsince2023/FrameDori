package app.findmine

import java.util.Locale

enum class MediaTypeFilter(val label: String) { ALL("All"), PHOTOS("Photos"), VIDEOS("Videos") }
enum class DurationPreset(val label: String, val maxMs: Long?) {
    ANY("Any length", null),
    UNDER_15("Under 15s", 15_000L),
    UNDER_30("Under 30s", 30_000L),
    UNDER_60("Under 60s", 60_000L),
    UNDER_180("Under 3m", 180_000L)
}
enum class ResolutionPreset(val label: String, val minShortSide: Int?) {
    ANY("Any res", null),
    P720("720p+", 720),
    P1080("1080p+", 1080),
    P2K("2K+", 1440),
    P4K("4K+", 2160)
}
enum class AudioFilter(val label: String) { ANY("Any audio"), WITH_AUDIO("With audio"), SILENT("Silent") }
enum class VideoScanMode(val label: String, val description: String) {
    METADATA_ONLY("Metadata only (fast)", "Indexes size, duration, shape & thumbnail. Lowest battery use."),
    PERIODIC("Periodic frames (optional)", "Samples frames every few seconds for faces. Higher battery use; brief appearances may be missed.")
}

data class VideoFilterState(
    val mediaType: MediaTypeFilter = MediaTypeFilter.ALL,
    val duration: DurationPreset = DurationPreset.ANY,
    val resolution: ResolutionPreset = ResolutionPreset.ANY,
    val audio: AudioFilter = AudioFilter.ANY,
    val minFps: Float? = null
) {
    fun activeCount(): Int {
        var c = 0
        if (mediaType != MediaTypeFilter.ALL) c++
        if (duration != DurationPreset.ANY) c++
        if (resolution != ResolutionPreset.ANY) c++
        if (audio != AudioFilter.ANY) c++
        if (minFps != null) c++
        return c
    }

    /** Count of video attribute filters shown inside the Filters sheet (excludes mediaType tab). */
    fun sheetActiveCount(): Int {
        var c = 0
        if (duration != DurationPreset.ANY) c++
        if (resolution != ResolutionPreset.ANY) c++
        if (audio != AudioFilter.ANY) c++
        if (minFps != null) c++
        return c
    }
}

object VideoLogic {
    fun isVideo(meta: ItemMeta?): Boolean = meta?.mediaType == "video"

    fun matches(meta: ItemMeta?, state: VideoFilterState): Boolean {
        val isVid = isVideo(meta)
        when (state.mediaType) {
            MediaTypeFilter.PHOTOS -> if (isVid) return false
            MediaTypeFilter.VIDEOS -> if (!isVid) return false
            MediaTypeFilter.ALL -> Unit
        }
        if (!isVid) return true

        state.duration.maxMs?.let { maxMs ->
            val d = meta?.durationMs ?: return false
            if (d > maxMs) return false
        }
        state.resolution.minShortSide?.let { minSide ->
            val w = meta?.width ?: return false
            val h = meta.height ?: return false
            if (minOf(w, h) < minSide) return false
        }
        when (state.audio) {
            AudioFilter.WITH_AUDIO -> if (meta?.hasAudio != true) return false
            AudioFilter.SILENT -> if (meta?.hasAudio != false) return false
            AudioFilter.ANY -> Unit
        }
        state.minFps?.let { req ->
            val fps = meta?.fps ?: return false
            if (fps + 0.5f < req) return false
        }
        return true
    }

    fun formatDuration(ms: Long?): String {
        if (ms == null || ms < 0L) return ""
        val totalSec = ms / 1000L
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
        else String.format(Locale.US, "%d:%02d", m, s)
    }

    /** Display ratio with video rotation metadata applied (90°/270° swap width & height). */
    fun displayRatio(width: Int?, height: Int?, rotationDeg: Int): Float? {
        if (width == null || height == null || width <= 0 || height <= 0) return null
        val quarter = (rotationDeg % 180) != 0
        return if (quarter) height.toFloat() / width else width.toFloat() / height
    }

    /**
     * Picks evenly spaced keyframe timestamps (microseconds) for periodic video face sampling.
     * Avoids checking every frame to preserve battery and scan speed.
     */
    fun sampleTimestampsUs(durationMs: Long?, maxFrames: Int = 6): List<Long> {
        if (durationMs == null || durationMs <= 0L || maxFrames <= 0) return listOf(0L)
        if (durationMs < 2_000L) return listOf(0L, durationMs * 500L).distinct()
        val count = when {
            durationMs < 10_000L -> minOf(maxFrames, 4)
            durationMs < 60_000L -> minOf(maxFrames, 6)
            else -> minOf(maxFrames, 8)
        }.coerceAtLeast(1)
        val startMs = 300L.coerceAtMost(durationMs / 4L)
        val endMs = (durationMs - 300L).coerceAtLeast(startMs)
        if (count == 1 || endMs <= startMs) return listOf(startMs * 1000L)
        val step = (endMs - startMs).toDouble() / (count - 1)
        return (0 until count).map { i -> ((startMs + step * i).toLong()) * 1000L }.distinct()
    }

    /** Detailed moments: a frame every [intervalMs], capped at [maxFrames] so a very long clip cannot run for hours. Times are in microseconds. */
    fun intervalTimestampsUs(durationMs: Long?, intervalMs: Long = 2_000L, maxFrames: Int = 90): List<Long> {
        if (durationMs == null || durationMs <= 0L) return listOf(0L)
        val startMs = 300L.coerceAtMost(durationMs / 4L)
        val endMs = (durationMs - 300L).coerceAtLeast(startMs)
        val count = ((endMs - startMs) / intervalMs + 1).toInt().coerceIn(1, maxFrames)
        val step = if (count <= 1) 0.0 else (endMs - startMs).toDouble() / (count - 1)
        return (0 until count).map { i -> ((startMs + step * i).toLong()) * 1000L }.distinct()
    }

    /** Real gap between detailed samples, used to merge nearby smiles. */
    fun sampleGapMs(durationMs: Long?, intervalMs: Long = 2_000L, maxFrames: Int = 90): Long {
        val ts = intervalTimestampsUs(durationMs, intervalMs, maxFrames)
        return if (ts.size < 2) intervalMs else ((ts[1] - ts[0]) / 1000L).coerceAtLeast(500L)
    }
}
