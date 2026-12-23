package app.findmine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoLogicTest {
    private val photo = ItemMeta("p1", "pic.jpg", mediaType = "photo", width = 1000, height = 1000)
    private val shortClip = ItemMeta("v1", "clip.mp4", mediaType = "video", width = 1080, height = 1920, durationMs = 12_000, fps = 30f, hasAudio = true)
    private val longSilent4k = ItemMeta("v2", "drone.mov", mediaType = "video", width = 3840, height = 2160, durationMs = 95_000, fps = 60f, hasAudio = false)
    private val unknownMeta = ItemMeta("v3", "mystery.mkv", mediaType = "video")

    @Test
    fun mediaTypeAndDurationFilters() {
        assertTrue(VideoLogic.matches(photo, VideoFilterState(mediaType = MediaTypeFilter.PHOTOS)))
        assertFalse(VideoLogic.matches(shortClip, VideoFilterState(mediaType = MediaTypeFilter.PHOTOS)))
        assertTrue(VideoLogic.matches(shortClip, VideoFilterState(mediaType = MediaTypeFilter.VIDEOS, duration = DurationPreset.UNDER_15)))
        assertFalse(VideoLogic.matches(longSilent4k, VideoFilterState(mediaType = MediaTypeFilter.VIDEOS, duration = DurationPreset.UNDER_60)))
        assertFalse("unknown duration must not match strict max", VideoLogic.matches(unknownMeta, VideoFilterState(duration = DurationPreset.UNDER_30)))
    }

    @Test
    fun resolutionAudioAndFpsFilters() {
        assertTrue(VideoLogic.matches(shortClip, VideoFilterState(resolution = ResolutionPreset.P1080)))
        assertFalse(VideoLogic.matches(shortClip, VideoFilterState(resolution = ResolutionPreset.P4K)))
        assertTrue(VideoLogic.matches(longSilent4k, VideoFilterState(resolution = ResolutionPreset.P4K, audio = AudioFilter.SILENT, minFps = 60f)))
        assertFalse(VideoLogic.matches(unknownMeta, VideoFilterState(audio = AudioFilter.SILENT)))
        assertFalse(VideoLogic.matches(unknownMeta, VideoFilterState(audio = AudioFilter.WITH_AUDIO)))
    }

    @Test
    fun formattingAndRotationRatio() {
        assertEquals("0:12", VideoLogic.formatDuration(12_000))
        assertEquals("1:35", VideoLogic.formatDuration(95_000))
        assertEquals("1:01:05", VideoLogic.formatDuration(3_665_000))
        assertEquals("", VideoLogic.formatDuration(null))
        assertEquals(9f / 16f, VideoLogic.displayRatio(1920, 1080, 90)!!, 0.001f)
        assertEquals(16f / 9f, VideoLogic.displayRatio(1920, 1080, 0)!!, 0.001f)
    }

    @Test
    fun sampleTimestampsScalesWithDurationAndCapsFrames() {
        val short = VideoLogic.sampleTimestampsUs(1_000L)
        assertEquals(2, short.size)
        val medium = VideoLogic.sampleTimestampsUs(15_000L)
        assertTrue(medium.size in 4..6)
        assertTrue(medium.zipWithNext().all { (a, b) -> b > a })
        val longClip = VideoLogic.sampleTimestampsUs(300_000L, maxFrames = 6)
        assertTrue(longClip.size <= 6)
    }
}
