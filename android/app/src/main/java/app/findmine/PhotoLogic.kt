package app.findmine

import java.util.Locale
import kotlin.math.abs

/** Pure JVM-testable helpers for viewer navigation, formatting, and duplicate-safe export naming. */
object PhotoLogic {
    fun mimeForName(name: String): String = when (name.substringAfterLast('.', "").lowercase(Locale.ROOT)) {
        "png" -> "image/png"
        "webp" -> "image/webp"
        "heic", "heif" -> "image/heif"
        "gif" -> "image/gif"
        "mp4", "m4v" -> "video/mp4"
        "mov" -> "video/quicktime"
        "mkv" -> "video/x-matroska"
        "webm" -> "video/webm"
        else -> "image/jpeg"
    }

    fun formatForName(name: String, mime: String? = null): String {
        val ext = name.substringAfterLast('.', "").uppercase(Locale.ROOT)
        if (ext.isNotBlank() && ext.length <= 5) return ext
        return mime?.substringAfter('/', "")?.uppercase(Locale.ROOT)?.ifBlank { "Image" } ?: "Image"
    }

    fun formatBytes(bytes: Long?): String {
        if (bytes == null || bytes < 0L) return ""
        return when {
            bytes < 1024L -> "$bytes B"
            bytes < 1024L * 1024L -> String.format(Locale.US, "%.0f KB", bytes / 1024.0)
            bytes < 1024L * 1024L * 1024L -> String.format(Locale.US, "%.1f MB", bytes / (1024.0 * 1024.0))
            else -> String.format(Locale.US, "%.2f GB", bytes / (1024.0 * 1024.0 * 1024.0))
        }
    }

    fun formatMegapixels(width: Int?, height: Int?): String {
        if (width == null || height == null || width <= 0 || height <= 0) return ""
        val mp = (width.toLong() * height.toLong()) / 1_000_000.0
        return if (mp >= 10.0) String.format(Locale.US, "%.0f MP", mp) else String.format(Locale.US, "%.1f MP", mp)
    }

    fun orientationLabel(width: Int?, height: Int?, ratio: Float? = null): String {
        val r = when {
            width != null && height != null && height > 0 -> width.toFloat() / height
            ratio != null && ratio > 0f && ratio.isFinite() -> ratio
            else -> return ""
        }
        return when {
            abs(r - 1f) <= 0.03f -> "Square"
            r > 1f -> "Landscape"
            else -> "Portrait"
        }
    }

    /** Human-readable aspect ratio label (matches a standard label within 3% or prints W:1 / 1:H). */
    fun formatRatioLabel(ratio: Float?): String {
        if (ratio == null || !(ratio > 0f) || !ratio.isFinite()) return ""
        val matched = Shapes.sizes.firstOrNull { it.fits(ratio) }
        if (matched != null) return matched.name
        return if (ratio >= 1f) String.format(Locale.US, "%.2f:1", ratio)
        else String.format(Locale.US, "1:%.2f", 1f / ratio)
    }

    fun compatiblePlatforms(ratio: Float?): List<String> {
        if (ratio == null || !(ratio > 0f) || !ratio.isFinite()) return emptyList()
        return Shapes.platforms.filter { it.fits(ratio) }.map { it.name }
    }

    /** Returns the next collision-free display name like `IMG_001 (2).jpg`. */
    fun nextAvailableName(original: String, existing: Set<String>): String {
        if (original !in existing) return original
        val stem = original.substringBeforeLast('.')
        val ext = if ('.' in original) "." + original.substringAfterLast('.') else ""
        var k = 2
        while ("$stem ($k)$ext" in existing) k++
        return "$stem ($k)$ext"
    }

    /** Matches `original` or `stem (N).ext` for duplicate content checks. */
    fun sameNamePattern(original: String): Regex {
        val stem = original.substringBeforeLast('.')
        val ext = if ('.' in original) "." + original.substringAfterLast('.') else ""
        return Regex(Regex.escape(stem) + """( \(\d+\))?""" + Regex.escape(ext))
    }

    /** Pure navigation math for the photo viewer: never wraps, handles 0/1/first/last safely. */
    fun clampIndex(index: Int, size: Int): Int = if (size <= 0) -1 else index.coerceIn(0, size - 1)

    fun nextIndex(index: Int, size: Int): Int = if (size <= 0) -1 else minOf(size - 1, index + 1)

    fun prevIndex(index: Int, size: Int): Int = if (size <= 0) -1 else maxOf(0, index - 1)

    /** After removing the item at `removedIndex`, returns the safe replacement index (or -1 if empty). */
    fun indexAfterRemoval(removedIndex: Int, newSize: Int): Int =
        if (newSize <= 0) -1 else removedIndex.coerceIn(0, newSize - 1)

    /** When the backing list refreshes, keep the current ID if still present, else clamp the old index. */
    fun resolveIndex(currentId: String?, oldIndex: Int, newIds: List<String>): Int {
        if (newIds.isEmpty()) return -1
        if (currentId != null) {
            val found = newIds.indexOf(currentId)
            if (found >= 0) return found
        }
        return clampIndex(oldIndex, newIds.size)
    }

    fun counterText(index: Int, total: Int): String =
        if (total <= 0 || index < 0) "0 / 0" else "${index + 1} / $total"

    /** Media-type aware, singular/plural gallery count label (e.g. "1 video of 13 media files"). */
    fun mediaCountText(
        shownCount: Int,
        totalCount: Int,
        mediaType: MediaTypeFilter,
        shapeName: String? = null
    ): String {
        fun unitFor(count: Int) = when (mediaType) {
            MediaTypeFilter.PHOTOS -> if (count == 1) "photo" else "photos"
            MediaTypeFilter.VIDEOS -> if (count == 1) "video" else "videos"
            MediaTypeFilter.ALL -> if (count == 1) "item" else "items"
        }
        val filtered = shapeName != null || shownCount != totalCount
        return when {
            !filtered -> "$shownCount ${unitFor(shownCount)}"
            shapeName != null -> "$shownCount of $totalCount ${unitFor(totalCount)} fit $shapeName"
            mediaType == MediaTypeFilter.ALL -> "$shownCount of $totalCount ${unitFor(totalCount)}"
            else -> "$shownCount of $totalCount ${unitFor(totalCount)}"
        }
    }

    /** Scan card line: "12 photos • 2 videos • 9 faces"; the video part only when there are videos. */
    fun scanSummary(photos: Int, videos: Int, faces: Int, f: (Int) -> String = Int::toString): String {
        val p = "${f(photos)} ${if (photos == 1) "photo" else "photos"}"
        val v = if (videos > 0) " • ${f(videos)} ${if (videos == 1) "video" else "videos"}" else ""
        return "$p$v • ${f(faces)} ${if (faces == 1) "face" else "faces"}"
    }

    /** Export routing so videos never land in Pictures as `.mp4.jpg`. */
    fun isVideoFile(name: String, id: String, mediaType: String? = null): Boolean {
        if (mediaType == "video") return true
        if (id.contains("/video/")) return true
        return mimeForName(name).startsWith("video/")
    }

    fun exportRelativePath(isVideo: Boolean): String =
        if (isVideo) "Movies/Find My Photos" else "Pictures/Find My Photos"

    fun shareMimeForBatch(items: List<Hit>, isVideoFn: (Hit) -> Boolean): String {
        if (items.isEmpty()) return "*/*"
        val anyVideo = items.any(isVideoFn)
        val anyPhoto = items.any { !isVideoFn(it) }
        return when {
            anyVideo && anyPhoto -> "*/*"
            anyVideo -> "video/*"
            else -> "image/*"
        }
    }

    /** Resolved media access state, separating full access from Android 14+ partial (user-selected) access. */
    data class MediaAccessState(
        val fullImages: Boolean,
        val fullVideos: Boolean,
        val partialSelected: Boolean
    ) {
        val canReadAnyImages: Boolean get() = fullImages || partialSelected
        val canReadAnyVideos: Boolean get() = fullVideos || partialSelected
        val hasFullMediaAccess: Boolean get() = fullImages && fullVideos
        val isLimited: Boolean get() = !hasFullMediaAccess
        val canQueryVideosForProbe: Boolean get() = fullVideos
        val canQueryImagesForProbe: Boolean get() = fullImages
    }

    fun resolveMediaAccess(
        sdkInt: Int,
        imagesGranted: Boolean,
        videoGranted: Boolean,
        userSelectedGranted: Boolean,
        legacyStorageGranted: Boolean
    ): MediaAccessState = if (sdkInt >= 33) {
        MediaAccessState(
            fullImages = imagesGranted,
            fullVideos = videoGranted,
            partialSelected = sdkInt >= 34 && userSelectedGranted
        )
    } else {
        MediaAccessState(
            fullImages = legacyStorageGranted,
            fullVideos = legacyStorageGranted,
            partialSelected = false
        )
    }
}

/** Displayable metadata for the viewer Details sheet. Unavailable fields stay null and are omitted. */
data class PhotoMeta(
    val id: String,
    val name: String,
    val format: String? = null,
    val sizeBytes: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val ratio: Float? = null,
    val dateTakenMs: Long? = null,
    val camera: String? = null,
    val folderOrSource: String? = null,
    val mimeType: String? = null,
    val isLocal: Boolean = true,
    val detectedPeople: List<String> = emptyList(),
    val ratioFromOriginal: Boolean = false
)
