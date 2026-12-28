package com.mozhi.reader.feature.reader.engine

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LayoutTextTest {

    private fun marker(offset: Int) = InlineMarkerReservation(offset, InlineMarkerKind.ILLUSTRATION)

    @Test
    fun identityMappingPreservesEachUtf16CodeUnit() {
        val source = "甲\uD83D\uDE00乙\u3000"
        val layout = buildLayoutText(source, 20, emptyList())

        assertEquals(source, layout.text)
        assertArrayEquals(intArrayOf(0, 1, 2, 3, 4, 5), layout.sourceBoundary)
        assertTrue(layout.markersByIndex.isEmpty())
    }

    @Test
    fun markersAddOnlyVisualSpaceIncludingAfterEmojiAndFinalCharacter() {
        val source = "甲\uD83D\uDE00乙\u3000"
        val layout = buildLayoutText(
            source, 100,
            listOf(marker(105), marker(101), marker(103), marker(103), marker(100), marker(106))
        )

        assertEquals("甲\u3000\uD83D\uDE00\u3000乙\u3000\u3000", layout.text)
        assertArrayEquals(intArrayOf(0, 1, 1, 2, 3, 3, 4, 5, 5), layout.sourceBoundary)
        assertEquals(mapOf(1 to marker(101), 4 to marker(103), 7 to marker(105)), layout.markersByIndex)
        // The real ideographic space at visual index 6 is not an inserted marker.
        assertEquals(1, layout.sourceBoundary[7] - layout.sourceBoundary[6])
    }

    @Test
    fun adjacentSegmentsReserveMarkerAtCommonBoundaryOnlyOnce() {
        val markers = listOf(marker(12))
        val first = buildLayoutText("甲乙", 10, markers)
        val second = buildLayoutText("丙丁", 12, markers)

        assertEquals("甲乙\u3000", first.text)
        assertArrayEquals(intArrayOf(0, 1, 2, 2), first.sourceBoundary)
        assertEquals(mapOf(2 to marker(12)), first.markersByIndex)
        assertEquals("丙丁", second.text)
        assertArrayEquals(intArrayOf(0, 1, 2), second.sourceBoundary)
        assertTrue(second.markersByIndex.isEmpty())
    }

    @Test
    fun emptySourceHasOnlyZeroBoundaryAndNoPlaceholders() {
        val layout = buildLayoutText("", 7, listOf(marker(7), marker(8)))

        assertEquals("", layout.text)
        assertArrayEquals(intArrayOf(0), layout.sourceBoundary)
        assertTrue(layout.markersByIndex.isEmpty())
    }
}
