package app.findmine

import kotlin.math.roundToInt

enum class CropPreset(val label: String, val ratio: Float?) {
    ORIGINAL("Original", null),
    SQUARE("1:1", 1f),
    IG_PORTRAIT("4:5", 4f / 5f),
    VERTICAL("9:16", 9f / 16f),
    LANDSCAPE("16:9", 16f / 9f)
}

enum class FitMode(val label: String) {
    CROP_FILL("Crop to fill"),
    FIT_PAD("Fit with padding")
}

enum class ExportFormat(val label: String, val ext: String, val mime: String) {
    JPEG("JPEG", "jpg", "image/jpeg"),
    PNG("PNG", "png", "image/png"),
    WEBP("WebP", "webp", "image/webp")
}

/** Serializable, non-destructive photo edit recipe. Originals are never modified. */
data class EditState(
    val rotationDeg: Int = 0,
    val flipH: Boolean = false,
    val flipV: Boolean = false,
    val crop: CropPreset = CropPreset.ORIGINAL,
    val fitMode: FitMode = FitMode.CROP_FILL,
    val brightness: Float = 0f,     // -1f..1f
    val contrast: Float = 1f,       // 0.5f..1.8f
    val saturation: Float = 1f,     // 0f..2f
    val temperature: Float = 0f,    // -1f..1f (cool..warm)
    val watermark: String = "",
    val quality: Int = 90,          // 40..100
    val format: ExportFormat = ExportFormat.JPEG
) {
    val isDefault: Boolean
        get() = rotationDeg == 0 && !flipH && !flipV && crop == CropPreset.ORIGINAL &&
            brightness == 0f && contrast == 1f && saturation == 1f && temperature == 0f &&
            watermark.isBlank()
}

/** Simple bounded undo/redo history for EditState. */
class EditHistory(initial: EditState = EditState()) {
    private val undoStack = ArrayDeque<EditState>()
    private val redoStack = ArrayDeque<EditState>()
    var current: EditState = initial
        private set

    fun push(next: EditState) {
        if (next == current) return
        undoStack.addLast(current)
        if (undoStack.size > 30) undoStack.removeFirst()
        current = next
        redoStack.clear()
    }

    fun undo(): EditState {
        if (undoStack.isEmpty()) return current
        redoStack.addLast(current)
        current = undoStack.removeLast()
        return current
    }

    fun redo(): EditState {
        if (redoStack.isEmpty()) return current
        undoStack.addLast(current)
        current = redoStack.removeLast()
        return current
    }

    fun reset(): EditState {
        push(EditState())
        return current
    }

    val canUndo: Boolean get() = undoStack.isNotEmpty()
    val canRedo: Boolean get() = redoStack.isNotEmpty()
}

object EditMath {
    /**
     * Longest side an edited copy can be saved at without running out of memory: the original's own size when it fits,
     * otherwise scaled down. About three bitmaps of that size are alive at once (decoded, cropped, result), and the
     * budget is 70% of the app's heap, so the answer follows the phone instead of a fixed number.
     */
    fun exportLongSide(origW: Int, origH: Int, maxMemoryBytes: Long): Int {
        val long = maxOf(origW, origH)
        if (origW <= 0 || origH <= 0) return long
        val budgetPixels = maxMemoryBytes * 7 / 10 / (4L * 3)
        val pixels = origW.toLong() * origH
        if (pixels <= budgetPixels) return long
        return (long * Math.sqrt(budgetPixels.toDouble() / pixels)).toInt().coerceAtLeast(1)
    }

    /** Computes centered crop rectangle (x, y, w, h) inside a source bitmap to match targetRatio. */
    fun centerCropRect(srcW: Int, srcH: Int, targetRatio: Float?): IntArray {
        if (srcW <= 0 || srcH <= 0 || targetRatio == null || targetRatio <= 0f) return intArrayOf(0, 0, srcW.coerceAtLeast(1), srcH.coerceAtLeast(1))
        val srcRatio = srcW.toFloat() / srcH
        return if (srcRatio > targetRatio) {
            val newW = (srcH * targetRatio).roundToInt().coerceIn(1, srcW)
            intArrayOf((srcW - newW) / 2, 0, newW, srcH)
        } else {
            val newH = (srcW / targetRatio).roundToInt().coerceIn(1, srcH)
            intArrayOf(0, (srcH - newH) / 2, srcW, newH)
        }
    }

    /** Rough output byte estimate for UI preview before saving. */
    fun estimateBytes(width: Int, height: Int, format: ExportFormat, quality: Int): Long {
        val pixels = width.toLong() * height.toLong()
        return when (format) {
            ExportFormat.PNG -> (pixels * 1.4).toLong()
            ExportFormat.WEBP -> (pixels * (0.12 + 0.35 * (quality / 100.0))).toLong()
            ExportFormat.JPEG -> (pixels * (0.18 + 0.48 * (quality / 100.0))).toLong()
        }
    }

    fun editedFilename(original: String, format: ExportFormat): String {
        val stem = original.substringBeforeLast('.').ifBlank { "photo" }
        return "${stem}_edited.${format.ext}"
    }
}
