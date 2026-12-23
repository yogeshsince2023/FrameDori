package app.findmine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposeLogicTest {
    @Test
    fun outputSizeFollowsTheShape() {
        assertEquals(1080 to 1920, ComposeLogic.outputSize(ComposeShape.VERTICAL, 3840, 2160))
        assertEquals(1920 to 1080, ComposeLogic.outputSize(ComposeShape.HORIZONTAL, 1080, 1920))
        assertEquals(1080 to 1350, ComposeLogic.outputSize(ComposeShape.FEED, 1280, 720))
        assertEquals(1080 to 1080, ComposeLogic.outputSize(ComposeShape.SQUARE, 1280, 720))
    }

    @Test
    fun originalKeepsTheShapeAndStaysEven() {
        assertEquals(1920 to 1080, ComposeLogic.outputSize(ComposeShape.ORIGINAL, 1920, 1080))
        assertEquals(1920 to 1080, ComposeLogic.outputSize(ComposeShape.ORIGINAL, 3840, 2160))
        assertEquals(1080 to 1920, ComposeLogic.outputSize(ComposeShape.ORIGINAL, 1081, 1921))
        val (w, h) = ComposeLogic.outputSize(ComposeShape.ORIGINAL, 721, 1281)
        assertEquals(0, w % 2); assertEquals(0, h % 2)
    }

    @Test
    fun cropKeepsTheMiddleOrWhereTheFocusPoints() {
        val wide = 16f / 9f; val tall = 9f / 16f
        val keep = tall / wide
        val mid = ComposeLogic.cropWindow(wide, tall, 0.5f, 0.5f)
        assertEquals((1f - keep) / 2f, mid[0], 1e-5f); assertEquals(0f, mid[1], 0f); assertEquals(keep, mid[2], 1e-5f); assertEquals(1f, mid[3], 0f)
        assertEquals(0f, ComposeLogic.cropWindow(wide, tall, 0f, 0.5f)[0], 1e-6f)
        assertEquals(1f - keep, ComposeLogic.cropWindow(wide, tall, 1f, 0.5f)[0], 1e-5f)
        assertEquals(1f - keep, ComposeLogic.cropWindow(wide, tall, 7f, 0.5f)[0], 1e-5f)      // out of range is clamped
        val up = ComposeLogic.cropWindow(tall, wide, 0.5f, 0f)                                 // tall picture into a wide frame: bands off top and bottom
        assertEquals(0f, up[0], 0f); assertEquals(0f, up[1], 1e-6f); assertEquals(1f, up[2], 0f); assertEquals(keep, up[3], 1e-5f)
    }

    @Test
    fun sameShapeIsNotCropped() {
        assertArrayEquals(floatArrayOf(0f, 0f, 1f, 1f), ComposeLogic.cropWindow(0.5625f, 0.5625f, 0.2f, 0.9f), 0f)
        assertArrayEquals(floatArrayOf(1f, 1f), ComposeLogic.barsShare(1.7778f, 1.7778f), 0f)
    }

    @Test
    fun barsShowTheWholePictureInsideTheFrame() {
        val wide = 16f / 9f; val tall = 9f / 16f
        val a = ComposeLogic.barsShare(wide, tall)          // wide picture in a tall frame: bars above and below
        assertEquals(1f, a[0], 0f); assertEquals(tall / wide, a[1], 1e-5f)
        val b = ComposeLogic.barsShare(tall, wide)          // tall picture in a wide frame: bars at the sides
        assertEquals(tall / wide, b[0], 1e-5f); assertEquals(1f, b[1], 0f)
    }

    @Test
    fun removingTheMiddleKeepsBothEnds() {
        assertEquals(listOf(0L to 3000L, 6000L to 10000L), ComposeLogic.keepAroundRemoval(10_000, 3000, 6000))
        assertEquals(listOf(6000L to 10000L), ComposeLogic.keepAroundRemoval(10_000, 0, 6000))
        assertEquals(listOf(0L to 3000L), ComposeLogic.keepAroundRemoval(10_000, 3000, 10_000))
        assertTrue(ComposeLogic.keepAroundRemoval(10_000, 0, 10_000).isEmpty())
        assertTrue(ComposeLogic.keepAroundRemoval(10_000, 50, 9_990).isEmpty())                // two slivers under 100 ms
        assertEquals(listOf(0L to 10_000L), ComposeLogic.keepAroundRemoval(10_000, 12_000, 15_000))   // removal past the end removes nothing real
    }

    @Test
    fun partsAreLimitedToWhatTheClipHas() {
        val p = ComposePart("content://m/1", 4000, 9000)
        assertEquals(6000L, ComposeLogic.clampPart(p, 6000)!!.endMs)
        assertEquals(9000L, ComposeLogic.clampPart(p, null)!!.endMs)
        assertNull(ComposeLogic.clampPart(p, 4050))                                            // 50 ms left
        assertEquals(0L, ComposeLogic.clampPart(ComposePart("content://m/1", -5, 500), 1000)!!.startMs)
    }

    @Test
    fun audioFrameMath() {
        assertEquals(48_000L, ComposeLogic.framesFor(1_000_000L, 48_000))
        assertEquals(22_050L, ComposeLogic.framesFor(500_000L, 44_100))
    }

    @Test
    fun aPlanBecomesPartsAndLeavesOutClipsFromOtherPlaces() {
        fun row(no: Int, id: String, audio: String) = ShotRow(no, id, "n$no", 1000L * no, 1000L * no + 2000, "Hook", 1.78f, "9:16", "fits", "x", "", "", audio, 2000L * no)
        val plan = ShotPlan(Destinations.vertical, 30_000, listOf(row(1, "content://media/1", "keep"), row(2, "drive:abc", "keep"), row(3, "content://media/3", "silent")), 0, emptyList())
        val parts = ComposeLogic.partsOf(plan)
        assertEquals(listOf("content://media/1", "content://media/3"), parts.map { it.uri })
        assertEquals(listOf(false, true), parts.map { it.mute })
        assertEquals(1000L to 3000L, parts[0].startMs to parts[0].endMs)
    }

    @Test
    fun shapeNamesMatchTheDestinations() {
        Destinations.all.forEach { assertNotNull(it.name, ComposeShape.byName(it.name)) }
        assertNull(ComposeShape.byName("2:1"))
    }

    @Test
    fun namesSayWhatWasDone() {
        assertEquals("plan-9x16-20260101-1200.mp4", ComposeLogic.planVideoName("9:16", "20260101-1200"))
        assertEquals("IMG_1_9x16.mp4", ComposeLogic.editedName("IMG_1.mp4", ComposeShape.VERTICAL, false))
        assertEquals("IMG_1_cut.mp4", ComposeLogic.editedName("IMG_1.mp4", ComposeShape.ORIGINAL, true))
        assertEquals("IMG_1_cut_1x1.mp4", ComposeLogic.editedName("IMG_1.mp4", ComposeShape.SQUARE, true))
        assertEquals("video_edited.mp4", ComposeLogic.editedName("", ComposeShape.ORIGINAL, false))
    }

    // ---- sound ------------------------------------------------------------------------------------------------------

    @Test
    fun channelsAreConverted() {
        assertArrayEquals(shortArrayOf(5, 5, 7, 7), Pcm.channels(shortArrayOf(5, 7), 2, 1, 2))
        assertArrayEquals(shortArrayOf(6, 10), Pcm.channels(shortArrayOf(4, 8, 8, 12), 2, 2, 1))
        assertArrayEquals(shortArrayOf(1, 2, 3, 4), Pcm.channels(shortArrayOf(1, 2, 3, 4), 2, 2, 2))
        assertArrayEquals(shortArrayOf(1, 2, 4, 5), Pcm.channels(shortArrayOf(1, 2, 3, 4, 5, 6), 2, 3, 2))   // surround keeps the first two
    }

    @Test
    fun resamplingDoublesAndHalves() {
        val up = Pcm.Resampler(1, 1000, 2000).process(shortArrayOf(0, 100, 200, 300), 4)
        assertArrayEquals(shortArrayOf(0, 50, 100, 150, 200, 250), up)
        val down = Pcm.Resampler(1, 2000, 1000).process(shortArrayOf(0, 50, 100, 150, 200, 250, 300, 350), 8)
        assertArrayEquals(shortArrayOf(0, 100, 200, 300), down)
    }

    @Test
    fun cuttingTheStreamIntoPiecesDoesNotChangeTheResult() {
        val src = ShortArray(1000) { ((it * 37) % 2000 - 1000).toShort() }
        for ((a, b) in listOf(44_100 to 48_000, 48_000 to 44_100, 16_000 to 48_000)) {
            val whole = Pcm.Resampler(1, a, b).process(src, src.size)
            val r = Pcm.Resampler(1, a, b)
            val parts = ArrayList<Short>()
            var off = 0
            for (size in listOf(333, 1, 250, 416)) {
                r.process(src.copyOfRange(off, off + size), size).forEach { parts += it }
                off += size
            }
            assertEquals("$a to $b", whole.toList(), parts)
        }
    }

    @Test
    fun emptyInputGivesEmptyOutput() {
        assertEquals(0, Pcm.Resampler(2, 44_100, 48_000).process(ShortArray(0), 0).size)
    }
}
