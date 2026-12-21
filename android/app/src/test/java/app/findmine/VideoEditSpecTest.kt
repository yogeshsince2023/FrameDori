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

        // Bug 3B: PTS normalization relative to actual leading sync keyframe stays non-negative and strictly monotonic.
        assertEquals(0L, VideoEditLogic.normalizePtsUs(0L, 0L, null))
        assertEquals(0L, VideoEditLogic.normalizePtsUs(500_000L, 1_000_000L, null))
        assertEquals(33_333L, VideoEditLogic.normalizePtsUs(1_033_333L, 1_000_000L, 0L))
        assertEquals(33_334L, VideoEditLogic.normalizePtsUs(1_033_333L, 1_000_000L, 33_333L))
    
        // Precise trim result must be within tolerance of the requested range.
        assertTrue(VideoEditLogic.durationMatches(3_000L, 3_400L, 700L))
        assertFalse(VideoEditLogic.durationMatches(3_000L, 4_000L, 700L))   // review case: asked 3 s, got the whole 4 s
        assertFalse(VideoEditLogic.durationMatches(2_000L, 3_000L, 700L))   // review case: asked 2 s, got 3 s

        // Video B-frame relative PTS preserved; audio stays strictly monotonic.
        assertEquals(33_334L, VideoEditLogic.normalizePtsUs(1_033_333L, 1_000_000L, 33_333L, isVideo = false))
        assertEquals(33_333L, VideoEditLogic.normalizePtsUs(1_033_333L, 1_000_000L, 66_666L, isVideo = true))
        assertEquals("0:01.250", VideoEditLogic.formatTimeMs(1_250L))
        assertEquals("1:02:03.050", VideoEditLogic.formatTimeMs(3_723_050L))
        assertEquals(300_000L, VideoEditLogic.estimateTrimSizeBytes(400_000L, 1_000L, 4_000L, 4_000L))
    }
}
