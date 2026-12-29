package com.mozhi.reader.feature.reader

import com.mozhi.reader.core.database.entity.BookTocEntryEntity
import org.junit.Assert.assertEquals
import org.junit.Test

class BookMapChapterPickerTest {
    @Test fun rangeSelectionRetractsToTheOriginalStateAndTouchesOnlyFilteredChapters() {
        val original = setOf(5,10,20,801)
        val shown = (0..999).filter { it % 5 == 0 }
        val forward = mapSelectionRange(original,shown,5,800,select = false)
        assertEquals(setOf(801),forward)
        assertEquals(setOf(20,801),mapSelectionRange(original,shown,5,10,select = false))
        assertEquals(original,mapSelectionRange(original,shown,3,10,select = false))
        assertEquals(setOf(9,10,25,30,31),mapSelectionRange(setOf(9,31),listOf(10,25,30),30,10,select = true))
    }

    @Test fun separateMissingIntervalsAndDuplicateVolumeTargetsAreStable() {
        assertEquals(listOf(3..7,19..19),mapMissingRanges(listOf(19,7,5,4,3,6,7)))
        fun item(order: Int, title: String, parent: Int?, chapter: Int?) = BookTocEntryEntity(
            bookId = 1,orderIndex = order,title = title,href = "",depth = if (parent == null) 0 else 1,
            parentOrderIndex = parent,chapterIndex = chapter,hasChildren = chapter == null)
        assertEquals(mapOf("卷一" to setOf(4,12)),mapVolumes(listOf(item(0,"卷一",null,null),
            item(1,"甲",0,4),item(2,"甲的另一条目录",0,4),item(3,"乙",0,12))))
    }
}
