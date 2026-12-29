package com.mozhi.reader.feature.companion

import com.mozhi.reader.ai.agent.ChartSpec
import com.mozhi.reader.ai.companion.LibraryReplyState
import com.mozhi.reader.core.database.entity.MessageEntity
import com.mozhi.reader.feature.reader.ChatEntry
import org.junit.Assert.*
import org.junit.Test

class LibraryHistoryProjectionTest {
    private fun row(id: Long, role: String, content: String) =
        MessageEntity(id = id, conversationId = 1, role = role, content = content, createdAt = id)

    @Test fun chunksReuseHistoryAndPersistedRowsReplaceTransientRowsWithoutDuplication() {
        val persisted = listOf(row(1, "assistant", "hi"), row(2, "user", "q"), row(4, "assistant", ""))
        val projection = LibraryHistoryProjection(1, persisted)
        val start = projection.withReply(LibraryReplyState(text = "a"))
        val next = projection.withReply(LibraryReplyState(text = "ab"))
        assertSame(start.rows, next.rows)
        assertSame(start.charts, next.charts)
        assertSame(start.organizationPlans, next.organizationPlans)
        val events = LibraryReplyState(committed = listOf(row(5, "assistant", "later"), row(4, "assistant", "stale"),
            row(3, "assistant", "earlier"), row(5, "assistant", "duplicate")))
        assertEquals(listOf(1L, 2L, 3L, 5L), projection.withReply(events).rows.map { it.id })
        val arrived = LibraryHistoryProjection(1, (persisted + row(3, "assistant", "stored")).sortedBy { it.id })
        assertEquals(listOf("hi", "q", "stored", "later"), arrived.withReply(events).rows.map { it.content })
    }

    @Test fun chartsStayAfterTheirSourceAndOnlyAnswersFollowingAUserTurnCanReroll() {
        val messages = LibraryChatMessages(
            rows = listOf(row(1, "assistant", "hello"), row(4, "user", "question"), row(7, "assistant", "reply")),
            charts = listOf(2L to ChartSpec("bar", "A"), 2L to ChartSpec("bar", "B"), 7L to ChartSpec("bar", "C"))
        )
        val entries = libraryChatEntries(emptyList(), messages)
        assertEquals(listOf("bubble-library-1", "chart-library-2-0-A", "chart-library-2-1-B",
            "bubble-library-4", "bubble-library-7", "chart-library-7-0-C"), entries.drop(1).map { it.key })
        assertEquals(listOf(false, false, true), entries.filterIsInstance<ChatEntry.Bubble>().map { it.canReroll })
    }
}
