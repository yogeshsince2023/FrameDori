package app.findmine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ShapesTest {
    @Test
    fun squareBoundaryMatchesWindows3PercentRule() {
        val square = Shapes.sizes.first { it.name == "1:1" }
        // 9705 / 10000 = 0.9705 -> |0.9705 / 1 - 1| = 0.0295 <= 0.03 -> accepted
        assertTrue("9705x10000 should fit 1:1", square.fits(9705f / 10000f))
        // 10305 / 10000 = 1.0305 -> |1.0305 / 1 - 1| = 0.0305 > 0.03 -> rejected
        assertFalse("10305x10000 should NOT fit 1:1", square.fits(10305f / 10000f))
        assertTrue("exact 1.03 boundary", square.fits(1.03f))
        assertTrue("exact 0.97 boundary", square.fits(0.97f))
        assertFalse("just above 1.03", square.fits(1.0301f))
        assertFalse("just below 0.97", square.fits(0.9699f))
    }

    @Test
    fun custom45To8RatioBoundaries() {
        val shape = Shapes.custom("45", "8")
        assertNotNull(shape)
        assertEquals("45:8", shape!!.name)
        assertTrue("1080x192 should fit 45:8", shape.fits(1080f / 192f))
        assertTrue("1100x192 should fit 45:8", shape.fits(1100f / 192f))
        assertFalse("1200x192 should NOT fit 45:8", shape.fits(1200f / 192f))
    }

    @Test
    fun customSimplifiesAndAllowsDecimals() {
        assertEquals("9:16", Shapes.custom("1080", "1920")?.name)
        assertEquals("5:7", Shapes.custom("10", "14")?.name)
        val dec = Shapes.custom("1.25", "1")
        assertNotNull(dec)
        assertTrue(dec!!.fits(1000f / 800f))
    }

    @Test
    fun customRejectsInvalidDimensions() {
        assertNull(Shapes.custom("0", "10"))
        assertNull(Shapes.custom("10", "0"))
        assertNull(Shapes.custom("-4", "5"))
        assertNull(Shapes.custom("", "5"))
        assertNull(Shapes.custom("abc", "5"))
        assertNull(Shapes.custom("Infinity", "1"))
        assertNull(Shapes.custom("NaN", "1"))
    }

    @Test
    fun platformShapesMatchSpec() {
        val ig = Shapes.platforms.first { it.name == "Instagram" }
        assertTrue(ig.fits(9f / 16f))
        assertTrue(ig.fits(4f / 5f))
        assertTrue(ig.fits(1f))
        assertFalse(ig.fits(16f / 9f))

        val yt = Shapes.platforms.first { it.name == "YouTube" }
        assertTrue(yt.fits(16f / 9f))
        assertTrue(yt.fits(9f / 16f))
        assertFalse(yt.fits(1f))

        val tt = Shapes.platforms.first { it.name == "TikTok" }
        assertTrue(tt.fits(9f / 16f))
        assertFalse(tt.fits(4f / 5f))

        val li = Shapes.platforms.first { it.name == "LinkedIn" }
        assertTrue(li.fits(1f))
        assertTrue(li.fits(4f / 5f))
        assertTrue(li.fits(16f / 9f))
        assertFalse(li.fits(9f / 16f))
    }
}
