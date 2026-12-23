package app.findmine

import java.util.Locale

enum class Tab(val label: String, val icon: String) {
    LIBRARY("Library", "photos"),
    PEOPLE("People", "people"),
    FIND("Find me", "find"),
    COLLECTIONS("Collections", "collections"),
    SOURCES("Sources", "folder")
}

enum class SortOrder(val label: String) {
    NEWEST("Newest"),
    OLDEST("Oldest"),
    NAME_ASC("Name A–Z"),
    SIZE_DESC("Largest"),
    RES_DESC("Highest resolution")
}

enum class OrientationFilter(val label: String) {
    ALL("All"),
    PORTRAIT("Portrait"),
    LANDSCAPE("Landscape"),
    SQUARE("Square")
}

enum class FormatFilter(val label: String) {
    ALL("All formats"),
    JPEG("JPEG"),
    PNG("PNG"),
    HEIC("HEIC"),
    WEBP("WebP")
}

/** Light per-item index metadata used for fast sorting, filtering, and size estimation without querying MediaStore per row. */
data class ItemMeta(
    val id: String,
    val name: String,
    val ratio: Float? = null,
    val sizeBytes: Long? = null,
    val dateMs: Long? = null,
    val width: Int? = null,
    val height: Int? = null,
    val folder: String? = null,
    val mime: String? = null,
    val mediaType: String = "photo",
    val durationMs: Long? = null,
    val fps: Float? = null,
    val hasAudio: Boolean? = null
) {
    val pixels: Long get() = if (width != null && height != null) width.toLong() * height.toLong() else 0L
}

data class GalleryFilterState(
    val query: String = "",
    val orientation: OrientationFilter = OrientationFilter.ALL,
    val format: FormatFilter = FormatFilter.ALL,
    val sort: SortOrder = SortOrder.NEWEST,
    val folder: String? = null,
    val fromMs: Long? = null,
    val toMs: Long? = null
) {
    fun activeCount(shapeActive: Boolean): Int {
        var c = 0
        if (shapeActive) c++
        if (query.isNotBlank()) c++
        if (orientation != OrientationFilter.ALL) c++
        if (format != FormatFilter.ALL) c++
        if (folder != null) c++
        if (fromMs != null || toMs != null) c++
        return c
    }

    fun isEmpty(shapeActive: Boolean) = activeCount(shapeActive) == 0
}

object GalleryLogic {
    fun matches(hit: Hit, meta: ItemMeta?, state: GalleryFilterState, shape: Shape?, ratioFallback: Float?): Boolean {
        val ratio = meta?.ratio ?: ratioFallback
        if (shape != null) {
            if (ratio == null || !shape.fits(ratio)) return false
        }
        val q = state.query.trim().lowercase(Locale.ROOT)
        if (q.isNotEmpty() && !hit.name.lowercase(Locale.ROOT).contains(q)) return false

        if (state.orientation != OrientationFilter.ALL) {
            val label = PhotoLogic.orientationLabel(meta?.width, meta?.height, ratio)
            if (!label.equals(state.orientation.name, ignoreCase = true)) return false
        }

        if (state.format != FormatFilter.ALL) {
            val fmt = PhotoLogic.formatForName(hit.name, meta?.mime).uppercase(Locale.ROOT)
            val ok = when (state.format) {
                FormatFilter.JPEG -> fmt == "JPG" || fmt == "JPEG"
                FormatFilter.PNG -> fmt == "PNG"
                FormatFilter.HEIC -> fmt == "HEIC" || fmt == "HEIF"
                FormatFilter.WEBP -> fmt == "WEBP"
                FormatFilter.ALL -> true
            }
            if (!ok) return false
        }

        if (state.folder != null && meta?.folder != state.folder) return false
        if (!DateLogic.matches(meta?.dateMs, state.fromMs, state.toMs)) return false
        return true
    }

    fun sort(items: List<Hit>, metaMap: Map<String, ItemMeta>, order: SortOrder): List<Hit> = when (order) {
        SortOrder.NEWEST -> items.sortedByDescending { metaMap[it.id]?.dateMs ?: 0L }
        SortOrder.OLDEST -> items.sortedBy { metaMap[it.id]?.dateMs ?: Long.MAX_VALUE }
        SortOrder.NAME_ASC -> items.sortedBy { it.name.lowercase(Locale.ROOT) }
        SortOrder.SIZE_DESC -> items.sortedByDescending { metaMap[it.id]?.sizeBytes ?: -1L }
        SortOrder.RES_DESC -> items.sortedByDescending { metaMap[it.id]?.pixels ?: -1L }
    }

    fun pruneSelection(selected: Set<String>, visibleIds: Set<String>): Set<String> =
        selected.filter { it in visibleIds }.toSet()

    fun invertSelection(selected: Set<String>, visibleIds: List<String>): Set<String> =
        visibleIds.filter { it !in selected }.toSet()

    fun estimateSelectionSize(selected: Set<String>, metaMap: Map<String, ItemMeta>): Pair<Long, Int> {
        var total = 0L
        var unknown = 0
        for (id in selected) {
            val b = metaMap[id]?.sizeBytes
            if (b != null && b >= 0L) total += b else unknown++
        }
        return total to unknown
    }

    fun selectionSummary(selected: Set<String>, metaMap: Map<String, ItemMeta>): String {
        val (bytes, unknown) = estimateSelectionSize(selected, metaMap)
        val sizePart = when {
            selected.isEmpty() -> ""
            unknown == selected.size -> "size unknown"
            unknown > 0 -> "${PhotoLogic.formatBytes(bytes)} + $unknown unknown"
            else -> PhotoLogic.formatBytes(bytes)
        }
        return if (sizePart.isBlank()) "${selected.size} selected" else "${selected.size} selected · $sizePart"
    }
}

class NamedCollection(val id: Long, val name: String, val count: Int)
