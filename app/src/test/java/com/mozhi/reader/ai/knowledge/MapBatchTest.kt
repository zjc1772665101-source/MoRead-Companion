package com.mozhi.reader.ai.knowledge

import com.mozhi.reader.core.database.entity.ChapterKnowledgeEntity
import com.mozhi.reader.core.retrieval.ReadingScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class MapBatchTest {
    @Test fun streamingKeepsCompleteRowsAndIgnoresTruncatedTail() = runTest {
        val scanner = MapObjectStream(3)
        val accepted = mutableListOf<Int>()
        val input = """{"chapters":[{"chapter":1,"outline":"{}"},{"chapter":2},{"chapter":3"""
        for (c in input) scanner.feed(c.toString()) { accepted += it.getValue("chapter").jsonPrimitive.int }
        assertEquals(listOf(1, 2), accepted)
    }

    @Test fun packingHonoursBothBudgetsAndIsolatesLongChapters() {
        val policy = MapBatchPolicy(chars = 16000, outputTokens = 2400)
        assertEquals(3, policy.end(0, 20) { 4000 })
        assertEquals(2, policy.end(0, 20) { 7000 })
        assertEquals(1, policy.end(0, 20) { 10001 })
        assertEquals(1, policy.copy(chapters = 1).end(0, 20) { 4000 })
    }

    @Test fun rereadingHidesBatchInterpretationUntilItsLastSourceIsVisible() {
        val content = ChapterKnowledge(listOf(KnowledgeFact("后文秘密", "门外有风", 0, 4)),
            outline = "后文秘密", indexTerms = listOf("秘密"), batchEnd = 2, batchOffset = 9)
        val row = ChapterKnowledgeEntity(1, 0, "r", 4, "h", "m", "m", 3, ChapterKnowledgeCodec.encode(content), 0)
        val visible = VisibleChapterKnowledge(row, content)
        val earlier = requireNotNull(visible.within(ReadingScope.upto(2, 8)))
        assertTrue(earlier.excerptsOnly)
        assertFalse(earlier.content.toString().contains("秘密"))
        assertEquals(content, visible.within(ReadingScope.upto(2, 9))?.content)
    }
}
