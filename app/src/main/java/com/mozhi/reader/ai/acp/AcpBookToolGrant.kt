package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.agent.AgentTool
import com.mozhi.reader.ai.agent.MemoryScope
import com.mozhi.reader.ai.agent.ReaderToolset
import com.mozhi.reader.ai.agent.ReadingTurnGuard

/** Only call with a real per-book disclosure decision, never from free chat or on a background job. */
internal fun ReaderToolset.grantedAcpTools(
    bookId: Long, personaId: Long, conversationId: Long, guard: ReadingTurnGuard,
    consentedToolNames: Set<String>
): Map<String, AgentTool> {
    val granted = eligibleBookTools.intersect(consentedToolNames)
    if (guard.frozen.isWholeBook || granted.isEmpty()) return emptyMap()
    return forBook(
        bookId = bookId, personaId = personaId, conversationId = conversationId,
        enabledTools = granted, readingScope = guard.frozen, readingGuard = guard,
        buildMissingIndex = false, localRetrievalOnly = true,
        memoryScope = MemoryScope(longTermEnabled = false, crossBookChatSearch = false)
    ).filter { it.spec.name in granted }.associateBy { it.spec.name }
}

/** The caller must pass an affirmative disclosure choice from the current book/route.
 * validateDisclosure MUST re-read the same book/conversation/persona/mask and grant, not capture a bool.
 */
internal class AcpReaderBookAccess private constructor(
    val tools: Map<String, AgentTool>, val validateDisclosure: suspend () -> Unit
) {
    val names: Set<String> get() = tools.keys
    companion object {
        fun fromSelection(
            readerTools: ReaderToolset, book: Long, persona: Long, conversation: Long,
            guard: ReadingTurnGuard, consentedForThisBook: Set<String>,
            validateDisclosure: suspend () -> Unit
        ): AcpReaderBookAccess? {
            val tools = readerTools.grantedAcpTools(book, persona, conversation, guard, consentedForThisBook)
            return if (tools.isEmpty()) null else AcpReaderBookAccess(tools, validateDisclosure)
        }
    }
}

internal class AcpLibraryBookAccess(
    availableTools: List<AgentTool>,
    val validateDisclosure: suspend () -> Unit
) {
    val tools: Map<String, AgentTool> = availableTools
        .filter { it.spec.name in eligibleLibraryTools }
        .associateBy { it.spec.name }
    val names: Set<String> get() = tools.keys
}
