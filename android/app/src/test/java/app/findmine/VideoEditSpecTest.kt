package app.findmine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoEditSpecTest {
    @Test
    fun trimSpecValidationAndClamp() {
        assertTrue(VideoEditSpec(10_000, 1_000, 8_000).isValid)
        assertEquals(7_000L, VideoEditSpec(10_000, 1_000, 8_000).trimmedDurationMs)
        assertFalse(VideoEditSpec(10_000, 5_000, 5_000).isValid)
        assertFalse(VideoEditSpec(10_000, -1, 5_000).isValid)
        assertEquals(2_000L to 8_000L, VideoEditLogic.clampRange(2_000, 8_000, 10_000))
        assertEquals("clip_trimmed.mp4", VideoEditLogic.editedVideoName("clip.mov", false))
        assertEquals("clip_trimmed_muted.mp4", VideoEditLogic.editedVideoName("clip.mov", true))
    }
}
