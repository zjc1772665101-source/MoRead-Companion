package com.mozhi.reader.feature.reader

import com.mozhi.reader.ai.agent.ReadingPositionChangedException
import com.mozhi.reader.ai.agent.ReadingTurnGuard
import com.mozhi.reader.core.retrieval.LiveReadingCursor
import com.mozhi.reader.core.retrieval.ReadingScope
import com.mozhi.reader.feature.reader.engine.DrawnSourceBoundary
import com.mozhi.reader.feature.reader.engine.ReaderChapterSource
import org.junit.Assert.*
import org.junit.Test

class ReaderVisibleScopeGuardTest {
    @Test fun samePageAndForwardRepaintKeepPreviouslyMappedScopeWhileTrueRetreatStopsOldTurn() {
        val bookId=8119L
        val original=ReaderChapterSource("甲".repeat(400))
        val mapped=DrawnSourceBoundary(3,original,0,120)
        val safe=ReadingScope.upto(3,120)
        LiveReadingCursor.at(bookId,3,120)
        val guard=ReadingTurnGuard(safe,{safe},{LiveReadingCursor.snapshot(bookId)})
        try {
            for (repaint in listOf(mapped.copy(source=original.copy()),
                mapped.copy(displayStart=5,displayEnd=120),mapped.copy(displayStart=120,displayEnd=240))) {
                assertTrue(repaint.canRetain(mapped))
                // This is the gate in markVisibleRead before the async source mapping.
                if (!repaint.canRetain(mapped)) LiveReadingCursor.at(bookId,repaint.chapterIndex,0)
                guard.validateStream()
            }
            val rewind=mapped.copy(displayStart=0,displayEnd=70)
            assertFalse(rewind.canRetain(mapped))
            assertFalse(mapped.copy(source=ReaderChapterSource("乙".repeat(400))).canRetain(mapped))
            LiveReadingCursor.at(bookId,rewind.chapterIndex,0)
            val result=runCatching { guard.validateStream() }
            assertTrue(result.exceptionOrNull() is ReadingPositionChangedException)
            // Merely returning to the old position must not revive its abandoned request.
            LiveReadingCursor.at(bookId,3,120)
            assertTrue(runCatching { guard.validateStream() }.isFailure)
        } finally { LiveReadingCursor.leave(bookId) }
    }
}
