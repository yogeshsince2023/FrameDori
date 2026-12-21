package app.findmine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class EditRecipeTest {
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
