package com.mozhi.reader.feature.reader

import com.mozhi.reader.core.database.entity.AnnotationEntity
import org.junit.Assert.*
import org.junit.Test

class StoryMapDwellTest {
    private val row = AnnotationEntity(id=15,bookId=1,personaId=3,chapterIndex=2,startCharOffset=10,endCharOffset=22,
        selectedText="蓝绳",note="这次结打反了。",createdAt=0,sourceScopeChapterIndex=2,sourceScopeCharOffset=27,proactiveJobId=8)
    @Test fun neverShowsJustBecauseChapterWasPrecomputedOrPersonClickedOtherChapters() {
        assertNull(StoryDwellGate.choose(listOf(row), setOf(3L),1,0,999))
        assertNull(StoryDwellGate.choose(listOf(row), setOf(3L),2,0,22))
        assertNull(StoryDwellGate.choose(listOf(row), setOf(3L),2,16,150))
        assertNull(StoryDwellGate.choose(listOf(row),setOf(7L),2,0,150))
        assertNull(StoryDwellGate.choose(listOf(row.copy(proactiveJobId=null)),setOf(3L),2,0,150))
        assertNull(StoryDwellGate.choose(listOf(row.copy(sourceScopeChapterIndex=3)),setOf(3L),2,0,150))
        assertEquals(row, StoryDwellGate.choose(listOf(row),setOf(3L),2,4,27))
    }
    @Test fun capsuleProseRequiresAnchorToRemainEntirelyOnScreen() {
        assertTrue(StoryDwellGate.noticeAnchorVisible(row,2,4,27))
        assertFalse(StoryDwellGate.noticeAnchorVisible(row,2,0,20))
        assertFalse(StoryDwellGate.noticeAnchorVisible(row,2,23,100))
        assertFalse(StoryDwellGate.noticeAnchorVisible(row,2,0,25))
        assertFalse(StoryDwellGate.noticeAnchorVisible(row,1,0,100))
        assertFalse(StoryDwellGate.noticeAnchorVisible(null,2,0,100))
    }

}
