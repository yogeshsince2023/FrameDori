package app.findmine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditRecipeTest {
    @Test fun exportLongSideKeepsTheOriginalWhenItFits() {
        assertEquals(4000, EditMath.exportLongSide(4000, 3000, 512L * 1024 * 1024))   // 12 MP on a 512 MB heap
    }

    @Test fun exportLongSideShrinksWhatDoesNotFit() {
        val heap = 256L * 1024 * 1024
        val side = EditMath.exportLongSide(9705, 10000, heap)
        assertTrue(side in 1000 until 10000)
        val w = 9705L * side / 10000
        assertTrue("three bitmaps of $w x $side must fit 70% of the heap", w * side * 4 * 3 <= heap * 7 / 10)
    }

    @Test fun exportLongSideDoesNotGuessWhenTheSizeIsUnknown() {
        assertEquals(0, EditMath.exportLongSide(0, 0, 1L shl 28))
    }

    @Test
    fun undoRedoResetHistory() {
        val h = EditHistory()
        assertFalse(h.canUndo)
        h.push(EditState(rotationDeg = 90))
        h.push(EditState(rotationDeg = 90, flipH = true))
        assertTrue(h.canUndo)
        assertEquals(90, h.undo().rotationDeg)
        assertFalse(h.current.flipH)
        assertTrue(h.canRedo)
        assertTrue(h.redo().flipH)
        assertTrue(h.reset().isDefault)
    }

    @Test
    fun centerCropMath() {
        assertArrayEquals(intArrayOf(420, 0, 1080, 1080), EditMath.centerCropRect(1920, 1080, 1f))
        assertArrayEquals(intArrayOf(0, 0, 1000, 1000), EditMath.centerCropRect(1000, 1000, null))
        assertEquals("photo_edited.png", EditMath.editedFilename("photo.jpg", ExportFormat.PNG))
        assertTrue(EditMath.estimateBytes(1920, 1080, ExportFormat.JPEG, 90) > 100_000L)
    }
}
