package app.findmine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class GalleryModelsTest {
    private val meta = mapOf(
        "1" to ItemMeta("1", "b_sunset.jpg", ratio = 16f / 9f, sizeBytes = 2_000_000, dateMs = 100L, width = 1920, height = 1080, folder = "Camera"),
        "2" to ItemMeta("2", "a_portrait.png", ratio = 9f / 16f, sizeBytes = 4_000_000, dateMs = 300L, width = 1080, height = 1920, folder = "Trip"),
        "3" to ItemMeta("3", "c_square.heic", ratio = 1f, sizeBytes = null, dateMs = 200L, width = 1000, height = 1000, folder = "Camera")
    )
    private val hits = listOf(Hit("1", "b_sunset.jpg", 0f), Hit("2", "a_portrait.png", 0f), Hit("3", "c_square.heic", 0f))

    @Test
    fun filteringCombinesShapeQueryOrientationFormatAndFolder() {
        val ig = Shapes.platforms.first { it.name == "Instagram" }
        assertTrue(GalleryLogic.matches(hits[1], meta["2"], GalleryFilterState(orientation = OrientationFilter.PORTRAIT, format = FormatFilter.PNG), ig, null))
        assertFalse(GalleryLogic.matches(hits[0], meta["1"], GalleryFilterState(), ig, null))
        assertTrue(GalleryLogic.matches(hits[2], meta["3"], GalleryFilterState(query = "square", orientation = OrientationFilter.SQUARE, format = FormatFilter.HEIC, folder = "Camera"), ig, null))
        assertFalse(GalleryLogic.matches(hits[2], meta["3"], GalleryFilterState(folder = "Trip"), null, null))
    }

    @Test
    fun sortingPreservesExpectedOrder() {
        assertEquals(listOf("2", "3", "1"), GalleryLogic.sort(hits, meta, SortOrder.NEWEST).map { it.id })
        assertEquals(listOf("1", "3", "2"), GalleryLogic.sort(hits, meta, SortOrder.OLDEST).map { it.id })
        assertEquals(listOf("2", "1", "3"), GalleryLogic.sort(hits, meta, SortOrder.NAME_ASC).map { it.id })
        assertEquals(listOf("2", "1", "3"), GalleryLogic.sort(hits, meta, SortOrder.SIZE_DESC).map { it.id })
        assertEquals(listOf("1", "2", "3").toSet(), GalleryLogic.sort(hits, meta, SortOrder.RES_DESC).map { it.id }.toSet())
    }

    @Test
    fun selectionPruneInvertAndSizeEstimation() {
        assertEquals(setOf("1", "2"), GalleryLogic.pruneSelection(setOf("1", "2", "9"), setOf("1", "2", "3")))
        assertEquals(setOf("2"), GalleryLogic.invertSelection(setOf("1", "3"), listOf("1", "2", "3")))
        val summary = GalleryLogic.selectionSummary(setOf("1", "3"), meta)
        assertTrue("should show known size", summary.contains("MB"))
        assertTrue("should mark unknown size", summary.contains("1 unknown"))
    }
}
