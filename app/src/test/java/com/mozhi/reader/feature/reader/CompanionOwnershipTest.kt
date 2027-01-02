package com.mozhi.reader.feature.reader

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class CompanionOwnershipTest {
    @Test fun preparationRunsOffOwnerAndReturnsBeforeOwnerMutation() = runBlocking {
        val ownerThread = Thread.currentThread()
        var mutated = false
        val prepared = prepareCompanionContext {
            assertNotSame(ownerThread, Thread.currentThread())
            assertFalse(mutated)
            "immutable prompt and tools"
        }
        assertSame(ownerThread, Thread.currentThread())
        mutated = true
        assertEquals("immutable prompt and tools", prepared)
        assertTrue(mutated)
    }

    @Test fun savingOneMessagePreservesNewTextAndNeverClearsAnotherPersonasDraft() {
        val sent = CompanionComposerDraft(1, "原消息")
        assertEquals("", sent.afterSaved(sent).text)
        assertEquals("下一句", sent.copy(text = "下一句").afterSaved(sent).text)
        val other = CompanionComposerDraft(2, "另一个会话")
        assertEquals(other, other.afterSaved(sent))
    }

    @Test fun savingPreservesAttachmentsAddedAfterSubmissionAndCanOnlyResumeTheLastUserTurn() {
        val first = io.mockk.mockk<PendingAttachment>()
        val later = io.mockk.mockk<PendingAttachment>()
        val staged = CompanionComposerDraft(1, "draft", listOf(first))
        assertEquals(listOf(later), staged.copy(attachments = listOf(first, later)).afterSaved(staged).attachments)
        fun row(id: Long, role: String) = com.mozhi.reader.core.database.entity.MessageEntity(
            id = id, conversationId = 2, role = role, content = "", createdAt = 1)
        val unanswered = listOf(row(1, "assistant"), row(2, "user"))
        assertEquals(2L, unanswered.unansweredUserMessageId(2))
        assertNull(unanswered.unansweredUserMessageId(3))
        assertNull((unanswered + row(3, "assistant")).unansweredUserMessageId(2))
        assertNull((unanswered + row(3, "tool")).unansweredUserMessageId(2))
    }

    @Test fun personaResetAndOldScreenCallbacksCannotLeakComposerText() {
        val original = CompanionComposerDraft(1).edit(1, "draft for one")
        assertEquals("draft for one", original.visibleTo(1)) // Side/full both read this same value.
        assertEquals("", original.visibleTo(2)) // New persona may project before async binding finishes.
        val reset = CompanionComposerDraft(2)
        assertEquals("", reset.visibleTo(2))
        assertEquals(reset, reset.edit(1, "late old-screen input"))
        val edited = reset.edit(2, "new draft")
        assertEquals("new draft", edited.visibleTo(2))
        assertEquals("draft for one", original.visibleTo(1))
    }

    @Test fun explicitIllustrationSurvivesRetryOnlyWhileRoundAndPromptMatch() {
        fun msg(content: String, roundId: String?) = com.mozhi.reader.core.database.entity.MessageEntity(
            id = 1, conversationId = 1, role = "user", content = content, createdAt = 1, clientRoundId = roundId
        )
        assertTrue(isExplicitIllustrationTurn(setOf("generate_image"), msg("arbitrary", null)))
        assertTrue(isExplicitIllustrationTurn(emptySet(), msg("  $ILLUSTRATION_PROMPT  ", "${ILLUSTRATION_ROUND_PREFIX}abc")))
        assertFalse(isExplicitIllustrationTurn(emptySet(), msg("换成普通闲聊", "${ILLUSTRATION_ROUND_PREFIX}abc")))
        assertFalse(isExplicitIllustrationTurn(emptySet(), msg(ILLUSTRATION_PROMPT, "normal-round")))
    }
}
