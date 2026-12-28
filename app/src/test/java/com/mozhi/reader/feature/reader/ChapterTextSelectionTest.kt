package com.mozhi.reader.feature.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ChapterTextSelectionTest {
    @Test
    fun `long press grows on either side and returns to its original word`() {
        val word = ChapterTextSelection(12, 10..12)
        assertTrue(word.dragging)
        assertSame(word, word.draggedTo(11..11))
        val left = word.draggedTo(6..7)
        assertEquals(6..12, left.bodyRange)
        assertSame(left, left.draggedTo(6..7))
        assertEquals(10..16, left.draggedTo(15..16).bodyRange)
        val restored = left.draggedTo(11..12)
        assertEquals(word, restored)
        assertEquals(12, restored.chapterIndex)
    }

    @Test
    fun `hit testing includes the radius prefers the start in a tie and rejects two misses`() {
        val word = ChapterTextSelection(4, 10..12).released()
        val start = word.grabHandle(5f, 5f, 5f)!!
        assertTrue(start.dragging)
        assertEquals(8..12, start.draggedTo(8..9).bodyRange)
        assertEquals(10..17, word.grabHandle(Float.MAX_VALUE, 5f, 5f)!!.draggedTo(16..17).bodyRange)
        assertNull(word.grabHandle(5.1f, 5.2f, 5f))
        assertNull(word.grabHandle(Float.MAX_VALUE, Float.MAX_VALUE, 5f))
    }

    @Test
    fun `crossing swaps which edge follows subsequent multi-character hits`() {
        val word = ChapterTextSelection(3, 10..12)
        val start = word.grabHandle(0f, 8f, 6f)!!
        val crossedRight = start.draggedTo(15..16)
        assertEquals(10..15, crossedRight.bodyRange)
        assertEquals(10..20, crossedRight.draggedTo(19..20).bodyRange)
        val crossedLeft = crossedRight.draggedTo(6..7)
        assertEquals(7..10, crossedLeft.bodyRange)
        assertEquals(3..10, crossedLeft.draggedTo(3..4).bodyRange)
    }

    @Test
    fun `releasing clears the active grip without losing selection or chapter`() {
        val adjusted = ChapterTextSelection(42, 10..12)
            .grabHandle(9f, 0f, 5f)!!.draggedTo(18..19)
        val released = adjusted.released()
        assertFalse(released.dragging)
        assertEquals(42, released.chapterIndex)
        assertEquals(10..19, released.bodyRange)
        assertSame(released, released.released())
        val newGrab = released.grabHandle(0f, 9f, 5f)!!
        assertEquals(5..19, newGrab.draggedTo(5..6).bodyRange)
    }

    @Test
    fun `copy preserves surrogate pairs expands inline objects and clips shortened bodies`() {
        // Offsets are UTF-16 positions, as in both page and scroll hit testing.
        val selected = ChapterTextSelection(1, 1..4)
        assertEquals("😀［图片］乙", selected.textIn("甲😀\uFFFC乙丙"))
        assertEquals("😀", selected.textIn("甲😀"))
        assertEquals("", selected.textIn(""))
        assertEquals("", selected.textIn(null))
        assertEquals("甲", ChapterTextSelection(1, -2..0).textIn("甲乙"))
    }
}
