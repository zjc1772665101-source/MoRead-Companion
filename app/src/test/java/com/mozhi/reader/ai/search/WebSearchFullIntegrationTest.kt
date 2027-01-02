package com.mozhi.reader.ai.search

import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.Assert.assertNotNull
import com.mozhi.reader.ai.acp.buildLibraryAcpContext
import com.mozhi.reader.ai.acp.libraryAcpTurnPrompt
import com.mozhi.reader.ai.agent.AgentTool
import com.mozhi.reader.ai.agent.CompanionToolRouter
import com.mozhi.reader.ai.agent.LibraryCompanionToolset
import com.mozhi.reader.ai.agent.ReaderToolset
import com.mozhi.reader.ai.agent.ToolResult
import com.mozhi.reader.ai.agent.buildDiscussionSystemPrompt
import com.mozhi.reader.ai.client.AiClientFactory
import com.mozhi.reader.ai.client.ChatApiClient
import com.mozhi.reader.ai.client.ChatDelta
import com.mozhi.reader.ai.client.ChatMessage
import com.mozhi.reader.ai.client.ChatOptions
import com.mozhi.reader.ai.client.ChatRole
import com.mozhi.reader.ai.client.ResolvedChatClient
import com.mozhi.reader.ai.client.ToolCall
import com.mozhi.reader.ai.client.ToolSpec
import com.mozhi.reader.ai.companion.LibraryBookScope
import com.mozhi.reader.ai.companion.LibraryConversationSources
import com.mozhi.reader.ai.companion.PreparedAnnotationContext
import com.mozhi.reader.ai.companion.ProactiveAnnotationContextRepository
import com.mozhi.reader.ai.companion.ProactiveAnnotationRequest
import com.mozhi.reader.ai.companion.ProactiveAnnotationService
import com.mozhi.reader.ai.companion.ProactivePeerNote
import com.mozhi.reader.ai.companion.proactiveAnnotationMessages
import com.mozhi.reader.ai.companion.proactiveReplyMessages
import com.mozhi.reader.ai.media.AiMediaGenerationService
import com.mozhi.reader.ai.prompt.LibraryCompanionPrompt
import com.mozhi.reader.ai.prompt.SelectionPrompts
import com.mozhi.reader.core.database.entity.AnnotationEntity
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.BookSourceType
import com.mozhi.reader.core.database.entity.MessageEntity
import com.mozhi.reader.core.database.entity.ModelRole
import com.mozhi.reader.core.database.entity.PersonaEntity
import com.mozhi.reader.core.datastore.ProactiveAnnotationAllowance
import com.mozhi.reader.core.library.LibraryRepository
import com.mozhi.reader.core.retrieval.ReadingScope
import com.mozhi.reader.core.security.ApiKeyStore
import com.mozhi.reader.feature.review.buildReviewSystemPrompt
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WebSearchFullIntegrationTest {

    @Test fun isConfiguredValidatesEnabledKeyAndEndpoint() = runTest {
        val settingsStore = mockk<WebSearchSettingsStore>()
        val keyStore = mockk<ApiKeyStore>()
        val service = WebSearchService(settingsStore, keyStore, OkHttpClient())

        coEvery { settingsStore.current() } returns WebSearchSettings(enabled = false)
        assertFalse(service.isConfigured())

        coEvery { settingsStore.current() } returns WebSearchSettings(enabled = true, provider = WebSearchProvider.TAVILY)
        every { keyStore.get(WebSearchCredentialAliases.TAVILY) } returns "   "
        assertFalse(service.isConfigured())

        every { keyStore.get(WebSearchCredentialAliases.TAVILY) } returns "tvly-test-key"
        coEvery { settingsStore.current() } returns WebSearchSettings(
            enabled = true,
            provider = WebSearchProvider.TAVILY,
            tavilyEndpoint = "not-a-url"
        )
        assertFalse(service.isConfigured())

        coEvery { settingsStore.current() } returns WebSearchSettings(
            enabled = true,
            provider = WebSearchProvider.TAVILY
        )
        assertTrue(service.isConfigured())
    }

    @Test fun discussionRouterAndLibraryToolsetExposeTopLevelWebToolsOnlyWhenEnabled() = runTest {
        assertFalse("web_search" in CompanionToolRouter.forDiscussion(longTermMemoryEnabled = true, webSearchEnabled = false))
        assertTrue("web_search" in CompanionToolRouter.forDiscussion(longTermMemoryEnabled = false, webSearchEnabled = true))
        assertTrue("web_scrape" in CompanionToolRouter.forDiscussion(longTermMemoryEnabled = false, webSearchEnabled = true))

        val library = mockk<LibraryRepository>()
        val reader = mockk<ReaderToolset>()
        val webSearchTool = object : AgentTool {
            override val displayName = "web"
            override val spec = ToolSpec("web_search", "search", buildJsonObject { put("properties", JsonObject(emptyMap())) })
            override suspend fun execute(arguments: JsonObject) = ToolResult.Success("ok")
        }
        val webScrapeTool = object : AgentTool {
            override val displayName = "scrape"
            override val spec = ToolSpec("web_scrape", "scrape", buildJsonObject { put("properties", JsonObject(emptyMap())) })
            override suspend fun execute(arguments: JsonObject) = ToolResult.Success("ok")
        }
        every { reader.webTools() } returns listOf(webSearchTool, webScrapeTool)
        coEvery { library.getBooks() } returns emptyList()
        val sources = LibraryConversationSources(1L, "u1", emptyList(), mockk(relaxed = true), mockk(relaxed = true))
        val toolset = LibraryCompanionToolset(library, mockk(), mockk(), mockk(relaxed = true), reader, mockk(), mockk())

        // Empty library with web search disabled vs enabled.
        val emptyOff = toolset.forConversation(sources, null, allowWebSearch = false)
        assertFalse(emptyOff.any { it.spec.name == "web_search" })

        val emptyOn = toolset.forConversation(sources, null, allowWebSearch = true)
        val topWeb = emptyOn.single { it.spec.name == "web_search" }
        assertTrue(emptyOn.any { it.spec.name == "web_scrape" })
        assertNull(topWeb.spec.parameters["required"])

        // Non-empty library keeps web tools at top level (never wrapped with book_id).
        val book = BookEntity(id = 1L, title = "Book", author = "", coverPath = null, epubPath = "", sourceType = BookSourceType.TXT, importedAt = 1L, totalChapters = 1)
        coEvery { library.getBooks() } returns listOf(book)
        every { reader.forBook(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns emptyList()
        val nonEmptyOn = toolset.forConversation(sources, null, allowWebSearch = true)
        assertTrue(nonEmptyOn.any { it.spec.name == "web_search" })
        assertTrue(nonEmptyOn.any { it.spec.name == "web_scrape" })
    }

    @Test fun promptsReflectWebSearchAvailabilityAndKeepAntiSpoilerRules() {
        val persona = PersonaEntity(id = 1L, name = "Critic", personality = "Rigorous", isRoleplay = false, createdAt = 0L)
        val book = BookEntity(id = 1L, title = "Sci", author = "A", coverPath = null, epubPath = "", sourceType = BookSourceType.TXT, importedAt = 1L, totalChapters = 2)
        val userMsg = MessageEntity(id = 10L, conversationId = 1L, role = "user", content = "check paper", createdAt = 1L)
        val scope = LibraryBookScope(1L, "Sci", "a".repeat(64), 0, 10)

        assertTrue(LibraryCompanionPrompt.build(persona, null, listOf(scope), webSearchEnabled = false).contains("此入口没有联网"))
        assertTrue(LibraryCompanionPrompt.build(persona, null, listOf(scope), webSearchEnabled = true).contains("web_search"))

        assertTrue(buildLibraryAcpContext(persona, null, listOf(scope), emptyList(), webSearchToolsAvailable = true).contains("Host web tools"))
        assertFalse(libraryAcpTurnPrompt("ctx", emptyList(), 1L, userMsg, emptySet(), webSearchAvailable = true).contains("Never claim web search"))
        assertTrue(libraryAcpTurnPrompt("ctx", emptyList(), 1L, userMsg, emptySet(), webSearchAvailable = false).contains("Never claim web search"))

        assertFalse(SelectionPrompts.system("Sci", "Ch1", webSearchEnabled = false).contains("web_search"))
        assertTrue(SelectionPrompts.system("Sci", "Ch1", webSearchEnabled = true).contains("web_search"))

        assertFalse(buildReviewSystemPrompt("Critic", "Rigorous", "", false, webSearchEnabled = false).contains("web_search"))
        assertTrue(buildReviewSystemPrompt("Critic", "Rigorous", "", false, webSearchEnabled = true).contains("web_search"))

        val discOff = buildDiscussionSystemPrompt(persona, book, "Ch1", 1, "q", "n", "t", ReadingScope.WholeBook, webSearchEnabled = false, externalAcp = false)
        assertFalse(discOff.contains("web_search"))
        val discOn = buildDiscussionSystemPrompt(persona, book, "Ch1", 1, "q", "n", "t", ReadingScope.WholeBook, webSearchEnabled = true, externalAcp = false)
        assertTrue(discOn.contains("web_search"))
        val discAcp = buildDiscussionSystemPrompt(persona, book, "Ch1", 1, "q", "n", "t", ReadingScope.WholeBook, webSearchEnabled = false, externalAcp = true)
        assertTrue(discAcp.contains("联网能力"))

        assertFalse(proactiveAnnotationMessages(persona, "body", webSearchEnabled = false).first().content.orEmpty().contains("web_search"))
        assertTrue(proactiveAnnotationMessages(persona, "body", webSearchEnabled = true).first().content.orEmpty().contains("web_search"))

        val peer = ProactivePeerNote(1L, 2L, "Peer", "", 0, 10, "quote", "note", false)
        assertFalse(proactiveReplyMessages(persona, peer, "p", "t", "bg", webSearchEnabled = false).first().content.orEmpty().contains("web_search"))
        assertTrue(proactiveReplyMessages(persona, peer, "p", "t", "bg", webSearchEnabled = true).first().content.orEmpty().contains("web_search"))
    }

    @Test fun proactiveAnnotationRunsBoundedWebToolRoundWhenEnabledAndUsesPlainChatWhenDisabled() = runTest {
        val factory = mockk<AiClientFactory>()
        val client = mockk<ChatApiClient>()
        val media = mockk<AiMediaGenerationService>()
        val contexts = mockk<ProactiveAnnotationContextRepository>()
        val webService = mockk<WebSearchService>()
        val persona = PersonaEntity(id = 2L, name = "Critic", personality = "", isRoleplay = false, createdAt = 0L)
        val paragraph = "量子纠缠经常被科普作者误写成超光速通信。".repeat(3)
        val request = ProactiveAnnotationRequest(1L, 0, paragraph, persona, 1, emptySet())
        val permit = ProactiveAnnotationAllowance(true, maxAnnotations = 1)

        coEvery { factory.forRole(ModelRole.PROACTIVE_ANNOTATION, any()) } returns ResolvedChatClient(client, ChatOptions(), mockk(), "mock")
        coEvery { contexts.prepare(any(), any()) } returns PreparedAnnotationContext("rev")
        coEvery { contexts.isCurrent(any(), any()) } returns true
        coEvery { contexts.mapStamp(any(), any()) } returns 0L
        coEvery { media.illustrationBackendReady() } returns false

        // Case 1: disabled -> only chat(), never chatStream().
        coEvery { webService.isConfigured() } returns false
        coEvery { client.chat(any(), any()) } returns """{"quote":"$paragraph","note":"仅凭记忆"}"""
        val service = ProactiveAnnotationService(factory, media, contexts, webService)
        val rowsDisabled = mutableListOf<AnnotationEntity>()
        val resDisabled = service.generateForChapter(request, { permit }, { _, _ -> }, { row, _, _ -> rowsDisabled += row; true })
        assertFalse(resDisabled.failed)
        assertEquals(1, rowsDisabled.size)
        coVerify(exactly = 1) { client.chat(any(), any()) }
        coVerify(exactly = 0) { client.chatStream(any(), any(), any()) }

        // Case 2: enabled -> web_search + blocked unknown tool -> second stream with empty tool list produces valid JSON.
        coEvery { webService.isConfigured() } returns true
        coEvery { webService.search("quantum entanglement no communication", any()) } returns listOf(
            WebSearchResult("No-communication theorem", "https://example.test/nct", "Cannot transmit information faster than light.")
        )
        val streamCalls = mutableListOf<Pair<List<ChatMessage>, List<ToolSpec>>>()
        coEvery { client.chatStream(any(), any(), any()) } answers {
            val msgs = firstArg<List<ChatMessage>>()
            val specs = secondArg<List<ToolSpec>>()
            streamCalls += msgs to specs
            if (streamCalls.size == 1) {
                flowOf(
                    ChatDelta.ToolCalls(
                        listOf(
                            ToolCall("c1", "web_search", """{"query":"quantum entanglement no communication"}"""),
                            ToolCall("c2", "delete_book", "{}")
                        )
                    )
                )
            } else {
                flowOf(ChatDelta.Text("""{"quote":"$paragraph","note":"已核实无通信定理，不会超光速传讯。"}"""))
            }
        }
        val rowsEnabled = mutableListOf<AnnotationEntity>()
        val resEnabled = service.generateForChapter(request, { permit }, { _, _ -> }, { row, _, _ -> rowsEnabled += row; true })
        assertFalse(resEnabled.failed)
        assertEquals(1, rowsEnabled.size)
        assertEquals("已核实无通信定理，不会超光速传讯。", rowsEnabled.single().note)
        assertEquals(2, streamCalls.size)
        assertEquals(setOf("web_search", "web_scrape"), streamCalls[0].second.map { it.name }.toSet())
        assertTrue(streamCalls[1].second.isEmpty())
        val toolFeedback = streamCalls[1].first.filter { it.role == ChatRole.TOOL }.map { it.content }
        assertTrue(toolFeedback[0].contains("No-communication theorem"))
        assertTrue(toolFeedback[1].contains("未授权"))
        coVerify(exactly = 1) { webService.search("quantum entanglement no communication", any()) }
    }

    @Test fun translateFollowUpInjectsWebPromptAndLibraryAcpKeepsOrgConstraintsWithoutWeb() = runTest {
        // Case 1: TRANSLATE first turn skips web prompt/tools; follow-up turn injects unified web systemPrompt.
        val chatRepo = mockk<com.mozhi.reader.ai.chat.AiChatRepository>()
        val loop = mockk<com.mozhi.reader.ai.agent.AgentLoop>()
        val toolset = mockk<com.mozhi.reader.ai.agent.ReaderToolset>()
        val webService = mockk<WebSearchService>()
        val capturedPrompts = mutableListOf<String?>()
        val capturedTools = mutableListOf<List<com.mozhi.reader.ai.agent.AgentTool>>()
        val fakeWebTool = mockk<com.mozhi.reader.ai.agent.AgentTool>(relaxed = true)
        coEvery { webService.isConfigured() } returns true
        every { toolset.webTools() } returns listOf(fakeWebTool)
        coEvery {
            chatRepo.startConversation(any(), any(), any(), any(), any())
        } returns 10L
        every { chatRepo.observeMessages(10L) } returns kotlinx.coroutines.flow.flowOf(emptyList())
        coEvery { chatRepo.appendUserMessage(10L, any()) } returns mockk(relaxed = true)
        coEvery {
            loop.run(
                conversationId = 10L,
                tools = any(),
                systemPrompt = any(),
                modelRole = any(),
                maxRounds = any(),
                validateContext = any(),
                readingGuard = any(),
                allowVerifiedSummary = any(),
                task = any(),
                pinnedBookApi = any()
            )
        } answers {
            capturedTools += arg<List<com.mozhi.reader.ai.agent.AgentTool>>(1)
            capturedPrompts += arg<String?>(2)
            kotlinx.coroutines.flow.emptyFlow()
        }
        val dispatcher = kotlinx.coroutines.test.StandardTestDispatcher(testScheduler)
        kotlinx.coroutines.Dispatchers.setMain(dispatcher)
        try {
            val vm = com.mozhi.reader.feature.reader.ReaderAiViewModel(chatRepo, loop, toolset, webService)
            vm.start(
                com.mozhi.reader.feature.reader.ReaderAiRequest(
                    action = com.mozhi.reader.ai.prompt.SelectionAiAction.TRANSLATE,
                    selection = "Hello world",
                    context = "Hello world.",
                    bookId = 1L,
                    bookTitle = "Book A",
                    chapterTitle = "Ch 1"
                )
            )
            testScheduler.advanceUntilIdle()
            assertTrue(capturedTools[0].isEmpty())
            assertEquals(null, capturedPrompts[0])

            vm.send("What does this idiom mean historically?")
            testScheduler.advanceUntilIdle()
            assertEquals(listOf(fakeWebTool), capturedTools[1])
            val injectedPrompt = capturedPrompts[1]
            assertNotNull(injectedPrompt)
            assertTrue(injectedPrompt!!.contains("web_search"))
        } finally {
            kotlinx.coroutines.Dispatchers.resetMain()
        }

        // Case 2: libraryAcpTurnPrompt keeps organization preview & read-only constraints when web is disabled.
        val userMsg = com.mozhi.reader.core.database.entity.MessageEntity(
            id = 5L,
            conversationId = 1L,
            role = "user",
            content = "Help organize shelf",
            createdAt = 1L
        )
        val noWebPrompt = com.mozhi.reader.ai.acp.libraryAcpTurnPrompt(
            context = "ctx",
            rows = listOf(userMsg),
            conversationId = 1L,
            user = userMsg,
            focus = emptySet(),
            webSearchAvailable = false
        )
        assertTrue(noWebPrompt.contains("propose_library_organization"))
        assertTrue(noWebPrompt.contains("Never delete books or modify text."))
        assertTrue(noWebPrompt.contains("Never claim web search"))
        assertFalse(noWebPrompt.contains("Web search/read tools may be used"))
    }
}
