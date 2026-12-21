package app.findmine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotoLogicTest {
    @Test
    fun viewerNavigationNeverWraps() {
        assertEquals(-1, PhotoLogic.clampIndex(0, 0))
        assertEquals(0, PhotoLogic.clampIndex(5, 1))
        assertEquals(0, PhotoLogic.prevIndex(0, 10))
        assertEquals(9, PhotoLogic.nextIndex(9, 10))
        assertEquals(8, PhotoLogic.nextIndex(7, 25))
        assertEquals(7, PhotoLogic.prevIndex(8, 25))
        assertEquals("8 / 25", PhotoLogic.counterText(7, 25))
        assertEquals("0 / 0", PhotoLogic.counterText(-1, 0))
    }

    @Test
    fun removalAndRefreshKeepValidPosition() {
        assertEquals(-1, PhotoLogic.indexAfterRemoval(0, 0))
        assertEquals(0, PhotoLogic.indexAfterRemoval(0, 3))
        assertEquals(2, PhotoLogic.indexAfterRemoval(3, 3))
        assertEquals(2, PhotoLogic.resolveIndex("c", 0, listOf("a", "b", "c", "d")))
        assertEquals(1, PhotoLogic.resolveIndex("gone", 1, listOf("a", "b", "c")))
        assertEquals(-1, PhotoLogic.resolveIndex("a", 0, emptyList()))
    }

    @Test
    fun duplicateSafeNamingAndPatterns() {
        assertEquals("IMG_001.jpg", PhotoLogic.nextAvailableName("IMG_001.jpg", emptySet()))
        assertEquals("IMG_001 (2).jpg", PhotoLogic.nextAvailableName("IMG_001.jpg", setOf("IMG_001.jpg")))
        assertEquals(
            "IMG_001 (3).jpg",
            PhotoLogic.nextAvailableName("IMG_001.jpg", setOf("IMG_001.jpg", "IMG_001 (2).jpg"))
        )
        val rx = PhotoLogic.sameNamePattern("IMG_001.jpg")
        assertTrue(rx.matches("IMG_001.jpg"))
        assertTrue(rx.matches("IMG_001 (2).jpg"))
        assertFalse(rx.matches("IMG_0010.jpg"))
    }

    @Test
    fun metadataFormattingHelpers() {
        assertEquals("image/heif", PhotoLogic.mimeForName("IMG_1.HEIC"))
        assertEquals("image/png", PhotoLogic.mimeForName("pic.png"))
        assertEquals("image/jpeg", PhotoLogic.mimeForName("pic.jpg"))
        assertEquals("video/mp4", PhotoLogic.mimeForName("clip.mp4"))
        assertEquals("2.5 MB", PhotoLogic.formatBytes((2.5 * 1024 * 1024).toLong()))
        assertEquals("12 MP", PhotoLogic.formatMegapixels(4000, 3000))
        assertEquals("Portrait", PhotoLogic.orientationLabel(1080, 1920))
        assertEquals("Landscape", PhotoLogic.orientationLabel(1920, 1080))
        assertEquals("Square", PhotoLogic.orientationLabel(1000, 1000))
        assertEquals("9:16", PhotoLogic.formatRatioLabel(9f / 16f))
        assertTrue(PhotoLogic.compatiblePlatforms(9f / 16f).containsAll(listOf("Instagram", "Facebook", "YouTube", "TikTok")))
    }
}
