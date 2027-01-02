package com.mozhi.reader.ai.memory

import com.mozhi.reader.ai.client.AiClientFactory
import com.mozhi.reader.ai.client.ChatApiClient
import com.mozhi.reader.ai.client.ChatOptions
import com.mozhi.reader.ai.client.ChatRole
import com.mozhi.reader.ai.client.ResolvedChatClient
import com.mozhi.reader.core.database.dao.ChatDao
import com.mozhi.reader.core.database.dao.PersonaDao
import com.mozhi.reader.core.database.entity.ConversationEntity
import com.mozhi.reader.core.database.entity.MessageEntity
import com.mozhi.reader.core.database.entity.ModelRole
import com.mozhi.reader.core.datastore.CompanionMemorySettings
import com.mozhi.reader.core.datastore.ReaderSettingsRepository
import com.mozhi.reader.core.datastore.UserMaskStore
import com.mozhi.reader.core.vector.VectorQueries
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import io.objectbox.BoxStore
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryConsolidatorTest {
    private fun messages(count: Int, role: ChatRole = ChatRole.USER): List<MessageEntity> =
        (1..count).map { id ->
            MessageEntity(
                id = id.toLong(),
                conversationId = 7,
                role = role.wire,
                content = "消息$id",
                createdAt = id.toLong()
            )
        }

    @Test
    fun `normal consolidation waits for thirty useful messages`() {
        assertNull(MemoryBatchPlanner.plan(messages(29), consolidatedThrough = 0, forceOnClose = false))

        val batch = MemoryBatchPlanner.plan(messages(30), consolidatedThrough = 0, forceOnClose = false)

        assertEquals(30, batch?.messages?.size)
        assertEquals(30L, batch?.throughMessageId)
    }

    @Test
    fun `closing a conversation flushes ten remaining messages`() {
        assertNull(MemoryBatchPlanner.plan(messages(9), consolidatedThrough = 0, forceOnClose = true))
        assertEquals(
            10L,
            MemoryBatchPlanner.plan(messages(10), consolidatedThrough = 0, forceOnClose = true)
                ?.throughMessageId
        )
    }

    @Test
    fun `planner skips watermark system tool and blank messages`() {
        val ignored = listOf(
            MessageEntity(31, 7, ChatRole.SYSTEM.wire, "system", createdAt = 31),
            MessageEntity(32, 7, ChatRole.TOOL.wire, "tool", createdAt = 32),
            MessageEntity(33, 7, ChatRole.USER.wire, "   ", createdAt = 33)
        )
        val batch = MemoryBatchPlanner.plan(
            messages(35) + ignored,
            consolidatedThrough = 5,
            forceOnClose = false
        )

        assertEquals((6L..35L).toList(), batch?.messages?.map(MessageEntity::id))
        assertEquals(35L, batch?.throughMessageId)
    }

    @Test
    fun `summary parser accepts fenced arrays and object fallback`() {
        assertEquals(
            listOf("用户喜欢科幻", "约好下次聊第二章"),
            MemorySummaryParser.parse(
                """
                ```json
                ["用户喜欢科幻", "约好下次聊第二章", "用户喜欢科幻"]
                ```
                """.trimIndent()
            )
        )
        assertEquals(
            listOf("共同经历"),
            MemorySummaryParser.parse("前缀 {\"memories\":[\"共同经历\"]} 后缀")
        )
        assertTrue(MemorySummaryParser.parse("not json").isEmpty())
    }

    @Test
    fun `consolidator respects maxMessageId and stops immediately when validateScope fails`() = runTest {
        val chatDao = mockk<ChatDao>(relaxed = true)
        val personaDao = mockk<PersonaDao>(relaxed = true)
        val clientFactory = mockk<AiClientFactory>(relaxed = true)
        val vectorStore = mockk<BoxStore>(relaxed = true)
        val settings = mockk<ReaderSettingsRepository>(relaxed = true)
        val masks = mockk<UserMaskStore>(relaxed = true)
        every { settings.companionMemorySettings } returns flowOf(CompanionMemorySettings(longTermEnabled = true))
        coEvery { chatDao.getConversation(7) } returns ConversationEntity(
            id = 7, bookId = 1, personaId = 2, title = "fixture", type = "COMPANION", createdAt = 1, updatedAt = 1
        )
        coEvery { personaDao.getPersona(2) } returns null
        coEvery { chatDao.getMessages(7) } returns messages(35)
        val consolidator = MemoryConsolidator(chatDao, personaDao, clientFactory, vectorStore, settings, masks)

        val skipped = consolidator.consolidateAvailable(7, validateScope = { false })
        assertTrue(skipped is MemoryConsolidationOutcome.Skipped)
        coVerify(exactly = 0) { clientFactory.forRole(any(), any(), any(), any()) }

        val notReady = consolidator.consolidateAvailable(7, maxMessageId = 20, validateScope = { true })
        assertEquals(MemoryConsolidationOutcome.NotReady, notReady)
        coVerify(exactly = 0) { clientFactory.forRole(any(), any(), any(), any()) }
    }

    @Test
    fun `rolling summarizer respects maxMessageId and stops before model call when scope changes`() = runTest {
        val chatDao = mockk<ChatDao>(relaxed = true)
        val clientFactory = mockk<AiClientFactory>(relaxed = true)
        coEvery { chatDao.getConversation(7) } returns ConversationEntity(
            id = 7, bookId = 1, personaId = 2, title = "fixture", type = "COMPANION", createdAt = 1, updatedAt = 1
        )
        coEvery { chatDao.getMessages(7) } returns messages(35)
        val summarizer = RollingSummarizer(chatDao, dagger.Lazy { clientFactory })

        assertFalse(summarizer.refresh(7, maxMessageId = 20, validateScope = { true }))
        coVerify(exactly = 0) { clientFactory.forRole(any(), any(), any(), any()) }

        var checks = 0
        assertFalse(summarizer.refresh(7, validateScope = { checks++ < 1 }))
        coVerify(exactly = 0) { clientFactory.forRole(any(), any(), any(), any()) }
    }

    @Test
    fun `consolidator aborts before embedding resolve writes and watermark when scope is revoked during summarize`() = runTest {
        mockkStatic(VectorQueries::class)
        try {
            val chatDao = mockk<ChatDao>(relaxed = true)
            val personaDao = mockk<PersonaDao>(relaxed = true)
            val clientFactory = mockk<AiClientFactory>(relaxed = true)
            val cheapClient = mockk<ChatApiClient>()
            val embedClient = mockk<ChatApiClient>(relaxed = true)
            val resolvedCheap = mockk<ResolvedChatClient> {
                every { client } returns cheapClient
                every { options } returns ChatOptions()
            }
            val resolvedEmbed = mockk<ResolvedChatClient> {
                every { client } returns embedClient
                every { options } returns ChatOptions()
            }
            val vectorStore = mockk<BoxStore>(relaxed = true)
            val settings = mockk<ReaderSettingsRepository>(relaxed = true)
            val masks = mockk<UserMaskStore>(relaxed = true)
            every { settings.companionMemorySettings } returns flowOf(CompanionMemorySettings(longTermEnabled = true))
            coEvery { chatDao.getConversation(7) } returns ConversationEntity(
                id = 7, bookId = 1, personaId = 2, title = "fixture", type = "COMPANION", createdAt = 1, updatedAt = 1
            )
            coEvery { personaDao.getPersona(2) } returns null
            coEvery { chatDao.getMessages(7) } returns messages(30)
            every { VectorQueries.hasMemoryBatch(vectorStore, 7, 30) } returns false
            coEvery { clientFactory.forRole(ModelRole.CHEAP, any(), any(), any(), any()) } returns resolvedCheap
            coEvery { clientFactory.forRole(ModelRole.EMBEDDING, any(), any(), any(), any()) } returns resolvedEmbed
            var valid = true
            coEvery { cheapClient.chat(any(), any()) } answers {
                valid = false
                """["用户喜欢悬疑"]"""
            }
            val consolidator = MemoryConsolidator(chatDao, personaDao, clientFactory, vectorStore, settings, masks)
            val outcome = consolidator.consolidateAvailable(7, validateScope = { valid })
            assertTrue(outcome is MemoryConsolidationOutcome.Skipped)
            coVerify(exactly = 1) { cheapClient.chat(any(), any()) }
            coVerify(exactly = 0) { embedClient.embed(any()) }
            verify(exactly = 0) { vectorStore.runInTx(any<Runnable>()) }
            coVerify(exactly = 0) { personaDao.updateUserProfile(any(), any()) }
            coVerify(exactly = 0) { chatDao.advanceMemoryConsolidationWatermark(any(), any()) }
        } finally {
            unmockkStatic(VectorQueries::class)
        }
    }

    @Test
    fun `consolidator aborts before resolveOperations when scope is revoked during retrieval`() = runTest {
        mockkStatic(VectorQueries::class)
        try {
            val chatDao = mockk<ChatDao>(relaxed = true)
            val personaDao = mockk<PersonaDao>(relaxed = true)
            val clientFactory = mockk<AiClientFactory>(relaxed = true)
            val cheapClient = mockk<ChatApiClient>()
            val embedClient = mockk<ChatApiClient>()
            val resolvedCheap = mockk<ResolvedChatClient> {
                every { client } returns cheapClient
                every { options } returns ChatOptions()
            }
            val resolvedEmbed = mockk<ResolvedChatClient> {
                every { client } returns embedClient
                every { options } returns ChatOptions()
            }
            val vectorStore = mockk<BoxStore>(relaxed = true)
            val settings = mockk<ReaderSettingsRepository>(relaxed = true)
            val masks = mockk<UserMaskStore>(relaxed = true)
            every { settings.companionMemorySettings } returns flowOf(CompanionMemorySettings(longTermEnabled = true))
            coEvery { chatDao.getConversation(7) } returns ConversationEntity(
                id = 7, bookId = 1, personaId = 2, title = "fixture", type = "COMPANION", createdAt = 1, updatedAt = 1
            )
            coEvery { personaDao.getPersona(2) } returns null
            coEvery { chatDao.getMessages(7) } returns messages(30)
            every { VectorQueries.hasMemoryBatch(vectorStore, 7, 30) } returns false
            var valid = true
            every { VectorQueries.searchMemories(any(), any(), any(), any(), any(), any(), any(), any(), any()) } answers {
                valid = false
                emptyList()
            }
            coEvery { clientFactory.forRole(ModelRole.CHEAP, any(), any(), any(), any()) } returns resolvedCheap
            coEvery { clientFactory.forRole(ModelRole.EMBEDDING, any(), any(), any(), any()) } returns resolvedEmbed
            coEvery { cheapClient.chat(any(), any()) } returns """["用户喜欢悬疑"]"""
            coEvery { embedClient.embed(any()) } returns listOf(FloatArray(4) { 1f })

            val consolidator = MemoryConsolidator(chatDao, personaDao, clientFactory, vectorStore, settings, masks)
            val outcome = consolidator.consolidateAvailable(7, validateScope = { valid })
            assertTrue(outcome is MemoryConsolidationOutcome.Skipped)
            coVerify(exactly = 1) { cheapClient.chat(any(), any()) }
            coVerify(exactly = 1) { embedClient.embed(any()) }
            verify(exactly = 0) { vectorStore.runInTx(any<Runnable>()) }
            coVerify(exactly = 0) { personaDao.updateUserProfile(any(), any()) }
            coVerify(exactly = 0) { chatDao.advanceMemoryConsolidationWatermark(any(), any()) }
        } finally {
            unmockkStatic(VectorQueries::class)
        }
    }

    @Test
    fun `rolling summarizer aborts before chat when scope is revoked during client resolution`() = runTest {
        val chatDao = mockk<ChatDao>(relaxed = true)
        val clientFactory = mockk<AiClientFactory>(relaxed = true)
        val chatClient = mockk<ChatApiClient>(relaxed = true)
        val resolved = mockk<ResolvedChatClient> {
            every { client } returns chatClient
            every { options } returns ChatOptions()
        }
        coEvery { chatDao.getConversation(7) } returns ConversationEntity(
            id = 7, bookId = 1, personaId = 2, title = "fixture", type = "COMPANION", createdAt = 1, updatedAt = 1
        )
        coEvery { chatDao.getMessages(7) } returns messages(35)
        var valid = true
        coEvery { clientFactory.forRole(ModelRole.CHEAP, any(), any(), any(), any()) } answers {
            valid = false
            resolved
        }
        val summarizer = RollingSummarizer(chatDao, dagger.Lazy { clientFactory })
        assertFalse(summarizer.refresh(7, validateScope = { valid }))
        coVerify(exactly = 0) { chatClient.chat(any(), any()) }
        coVerify(exactly = 0) { chatDao.updateRollingSummary(any(), any(), any()) }
    }

    @Test
    fun `consolidator aborts before summarize when scope is revoked during batch lookup`() = runTest {
        mockkStatic(VectorQueries::class)
        try {
            val chatDao = mockk<ChatDao>(relaxed = true)
            val personaDao = mockk<PersonaDao>(relaxed = true)
            val clientFactory = mockk<AiClientFactory>(relaxed = true)
            val cheapClient = mockk<ChatApiClient>(relaxed = true)
            val embedClient = mockk<ChatApiClient>(relaxed = true)
            val resolvedCheap = mockk<ResolvedChatClient> {
                every { client } returns cheapClient
                every { options } returns ChatOptions()
            }
            val resolvedEmbed = mockk<ResolvedChatClient> {
                every { client } returns embedClient
                every { options } returns ChatOptions()
            }
            val vectorStore = mockk<BoxStore>(relaxed = true)
            val settings = mockk<ReaderSettingsRepository>(relaxed = true)
            val masks = mockk<UserMaskStore>(relaxed = true)
            every { settings.companionMemorySettings } returns flowOf(CompanionMemorySettings(longTermEnabled = true))
            coEvery { chatDao.getConversation(7) } returns ConversationEntity(
                id = 7, bookId = 1, personaId = 2, title = "fixture", type = "COMPANION", createdAt = 1, updatedAt = 1
            )
            coEvery { personaDao.getPersona(2) } returns null
            coEvery { chatDao.getMessages(7) } returns messages(30)
            var valid = true
            every { VectorQueries.hasMemoryBatch(vectorStore, 7, 30) } answers {
                valid = false
                false
            }
            coEvery { clientFactory.forRole(ModelRole.CHEAP, any(), any(), any(), any()) } returns resolvedCheap
            coEvery { clientFactory.forRole(ModelRole.EMBEDDING, any(), any(), any(), any()) } returns resolvedEmbed

            val consolidator = MemoryConsolidator(chatDao, personaDao, clientFactory, vectorStore, settings, masks)
            val outcome = consolidator.consolidateAvailable(7, validateScope = { valid })
            assertTrue(outcome is MemoryConsolidationOutcome.Skipped)
            coVerify(exactly = 0) { cheapClient.chat(any(), any()) }
            coVerify(exactly = 0) { embedClient.embed(any()) }
            coVerify(exactly = 0) { chatDao.advanceMemoryConsolidationWatermark(any(), any()) }
        } finally {
            unmockkStatic(VectorQueries::class)
        }
    }
}
