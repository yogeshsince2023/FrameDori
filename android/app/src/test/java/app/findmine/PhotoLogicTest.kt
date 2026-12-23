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

    @Test
    fun mediaCountTextAndVideoExportRoutingRegression() {
        assertEquals("1 of 13 videos", PhotoLogic.mediaCountText(1, 13, MediaTypeFilter.VIDEOS, null))
        assertEquals("2 of 13 videos", PhotoLogic.mediaCountText(2, 13, MediaTypeFilter.VIDEOS, null))
        assertEquals("12 of 13 photos", PhotoLogic.mediaCountText(12, 13, MediaTypeFilter.PHOTOS, null))
        assertEquals("13 items", PhotoLogic.mediaCountText(13, 13, MediaTypeFilter.ALL, null))
        assertEquals("1 of 13 videos fit 9:16", PhotoLogic.mediaCountText(1, 13, MediaTypeFilter.VIDEOS, "9:16"))
        assertEquals("2 of 2 videos fit 9:16", PhotoLogic.mediaCountText(2, 2, MediaTypeFilter.VIDEOS, "9:16"))
        assertEquals("12 photos • 2 videos • 9 faces", PhotoLogic.scanSummary(12, 2, 9))
        assertEquals("14 photos • 9 faces", PhotoLogic.scanSummary(14, 0, 9))

        // Bug 3A: qa8.mp4 must route to Movies/Find My Photos with video/mp4, never Pictures/.jpg
        assertTrue(PhotoLogic.isVideoFile("qa8.mp4", "content://media/external/video/media/42", null))
        assertFalse(PhotoLogic.isVideoFile("Event_07.jpg", "content://media/external/images/media/7", "photo"))
        assertEquals("Movies/Find My Photos", PhotoLogic.exportRelativePath(true))
        assertEquals("Pictures/Find My Photos", PhotoLogic.exportRelativePath(false))
        assertEquals("video/mp4", PhotoLogic.mimeForName("qa8.mp4"))

        val vid = Hit("content://media/external/video/media/1", "qa8.mp4", 0f)
        val pic = Hit("content://media/external/images/media/2", "pic.jpg", 0f)
        assertEquals("video/*", PhotoLogic.shareMimeForBatch(listOf(vid)) { PhotoLogic.isVideoFile(it.name, it.id) })
        assertEquals("image/*", PhotoLogic.shareMimeForBatch(listOf(pic)) { PhotoLogic.isVideoFile(it.name, it.id) })
        assertEquals("*/*", PhotoLogic.shareMimeForBatch(listOf(vid, pic)) { PhotoLogic.isVideoFile(it.name, it.id) })
    }

    @Test
    fun android14PartialPermissionIsNotTreatedAsFullVideoAccess() {
        // Exact bug from V2142: READ_MEDIA_VIDEO revoked while USER_SELECTED stays true.
        val revokedVideo = PhotoLogic.resolveMediaAccess(
            sdkInt = 34,
            imagesGranted = true,
            videoGranted = false,
            userSelectedGranted = true,
            legacyStorageGranted = false
        )
        assertTrue(revokedVideo.fullImages)
        assertFalse("revoked video must NOT report full video access", revokedVideo.fullVideos)
        assertTrue(revokedVideo.partialSelected)
        assertFalse("must trigger Limited media access card", revokedVideo.hasFullMediaAccess)
        assertTrue(revokedVideo.isLimited)

        val full = PhotoLogic.resolveMediaAccess(34, imagesGranted = true, videoGranted = true, userSelectedGranted = true, legacyStorageGranted = false)
        assertTrue(full.hasFullMediaAccess)
        assertFalse(full.isLimited)

        val legacy = PhotoLogic.resolveMediaAccess(31, imagesGranted = false, videoGranted = false, userSelectedGranted = false, legacyStorageGranted = true)
        assertTrue(legacy.hasFullMediaAccess)
    }
}
