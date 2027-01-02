package com.mozhi.reader.ai.acp

import android.content.Context
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.protocol.AcpPermissionOutcome
import com.mozhi.reader.ai.acp.transport.AcpTransport
import com.mozhi.reader.ai.acp.transport.AcpTransportEvent
import com.mozhi.reader.ai.agent.AgentTool
import com.mozhi.reader.ai.agent.LibraryCompanionToolset
import com.mozhi.reader.ai.agent.ReaderToolset
import com.mozhi.reader.ai.agent.ToolResult
import com.mozhi.reader.ai.chat.AiChatRepository
import com.mozhi.reader.ai.chat.CompanionGenerationTracker
import com.mozhi.reader.ai.client.ToolSpec
import com.mozhi.reader.ai.companion.*
import com.mozhi.reader.ai.persona.PersonaRepository
import com.mozhi.reader.core.acp.*
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.ConversationEntity
import com.mozhi.reader.core.database.entity.MessageEntity
import com.mozhi.reader.core.datastore.UserMaskStore
import com.mozhi.reader.core.library.LibraryRepository
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AcpLibraryRunnerTest {
    private class Transport : AcpTransport {
        val inbound = Channel<String>(Channel.UNLIMITED)
        val sent = Channel<JsonObject>(Channel.UNLIMITED)
        override val incomingFrames = inbound.receiveAsFlow()
        override val events = emptyFlow<AcpTransportEvent>()
        override var isOpen = false
        override suspend fun connect() { isOpen = true }
        override suspend fun close(code: Int, reason: String) { isOpen = false }
        override suspend fun send(text: String) { sent.send(Json.parseToJsonElement(text).jsonObject) }
        suspend fun response(request: JsonObject, result: String) {
            inbound.send("""{"jsonrpc":"2.0","id":${request["id"]},"result":$result}""")
        }
        suspend fun finish(request: JsonObject, session: String) {
            inbound.send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"$session","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Synthetic answer"}}}}""")
            response(request, """{"stopReason":"end_turn"}""")
        }
    }

    private class Fixture(scope: CoroutineScope) {
        val connection = AcpConnectionConfig("c", "Synthetic bridge", "https://fixture.test")
        val profile = AcpAgentProfile("p", "c", "Synthetic agent", "fixture")
        val scopes = listOf(
            LibraryBookScope(11L, "First book", "a".repeat(64), 0, 120),
            LibraryBookScope(12L, "Second book", "b".repeat(64), 0, 80)
        )
        val route = AcpBookRouteKey(profile.id, connection.id, 0, 0)
        val saved = MutableStateFlow(AcpPersistedState(connections = listOf(connection), profiles = listOf(profile),
            libraryCompanionProfileId = profile.id))
        val rows = MutableStateFlow(listOf(row(5, "user", "Question", focus = "[11,12]")))
        var conversation = ConversationEntity(id = 7, bookId = null, title = "Fixture",
            type = LibraryBookScopes.CONVERSATION_TYPE, createdAt = 1, updatedAt = 1, bookScopesJson = LibraryBookScopes.encode(scopes))
        val changes = MutableSharedFlow<List<BookEntity>>(replay = 1).apply { tryEmit(emptyList()) }
        val repo = mockk<AcpRepository>()
        val chats = mockk<AiChatRepository>()
        val guard = mockk<LibraryScopeGuard>()
        val tools = mockk<LibraryCompanionToolset>()
        val readerTools = mockk<ReaderToolset>()
        val globalPresets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val sessionManager = mockk<AcpSessionManager>(relaxed = true)
        val created = Channel<Transport>(Channel.UNLIMITED)
        val tracker = CompanionGenerationTracker()
        var guardValid = true
        val runner: AcpLibraryRunner

        init {
            val context = mockk<Context>()
            val library = mockk<LibraryRepository>()
            val masks = mockk<UserMaskStore>()
            coEvery { globalPresets.current() } returns emptyList()
            every { context.getString(any()) } answers { "res:${firstArg<Int>()}" }
            val prefs = mockk<android.content.SharedPreferences>(relaxed = true) {
                every { getString(any(), any()) } returns null
            }
            every { context.getSharedPreferences(any(), any()) } returns prefs
            every { context.resources } returns mockk(relaxed = true)
            every { readerTools.forBook(any(), any(), any(), any(), any(), any(), any(), any(), any()) } returns emptyList()
            every { library.observeBooks() } returns changes
            coEvery { masks.activeMask() } returns null
            every { repo.state } returns saved
            coEvery { repo.load() } answers { saved.value }
            coEvery { repo.snapshotRoute(profile.id) } answers {
                AcpRepository.RouteSnapshot(saved.value.profiles.single(), saved.value.connections.single(), null)
            }
            coEvery { repo.markReaderSession(any()) } answers {
                saved.value = saved.value.copy(readerSessions = saved.value.readerSessions + firstArg<AcpReaderSessionMarker>())
            }
            coEvery { repo.setProfileConfigOverride(route, any()) } answers {
                val override = secondArg<AcpBookConfigOverride>()
                saved.value = saved.value.copy(profileConfigOverrides = mapOf(route.profileId to AcpBookRouteConfig(route, mapOf(override.optionId to override))))
            }
            coEvery { repo.clearProfileConfigOverrides(route) } answers {
                saved.value = saved.value.copy(profileConfigOverrides = saved.value.profileConfigOverrides - route.profileId)
            }
            coEvery { repo.setLibraryConfigOverride(route, any()) } answers {
                val override = secondArg<AcpBookConfigOverride>()
                saved.value = saved.value.copy(libraryConfigOverrides = AcpBookRouteConfig(route, mapOf(override.optionId to override)))
            }
            coEvery { guard.validate(any<List<LibraryBookScope>>()) } answers { check(guardValid) }
            coEvery { guard.validate(any<LibraryBookScope>()) } answers { check(guardValid) }
            coEvery { guard.refresh(any()) } answers { firstArg() }
            coEvery { guard.capture(any()) } answers { scopes.filter { it.bookId in firstArg<List<Long>>() } }
            coEvery { chats.getConversation(7) } answers { conversation }
            coEvery { chats.getMessages(7) } answers { rows.value }
            every { chats.observeMessages(7) } returns rows
            coEvery { chats.appendUserMessage(7, any(), any(), any(), any(), any(), any(), any()) } answers {
                rows.value = rows.value + row(40, "user", secondArg()).copy(clientRoundId = arg(6))
            }
            coEvery { chats.updateLibraryContext(7, any(), any(), any()) } answers {
                conversation = conversation.copy(bookScopesJson = arg(2))
                rows.value = rows.value.map { if (it.clientRoundId == secondArg<String>()) it.copy(sourceBookIdsJson = arg(3)) else it }
            }
            coEvery { chats.appendAssistantMessageGuarded(7, any(), any(), null, any()) } answers {
                arg<() -> Unit>(4)()
                row(99, "assistant", secondArg()).also { rows.value = rows.value + it }
            }
            runner = AcpLibraryRunner(context, scope, OkHttpClient(), repo, chats, library, guard, tools,
                readerTools, mockk<PersonaRepository>(), masks, tracker, globalPresets, sessionManager)
            runner.transportFactory = { _, _ -> Transport().also { created.trySend(it) } }
        }

        suspend fun open(id: String, options: String = ""): Transport {
            val socket = created.receive()
            val init = socket.sent.receive()
            assertEquals(JsonPrimitive("initialize"), init["method"])
            socket.response(init, """{"protocolVersion":1}""")
            val new = socket.sent.receive()
            assertEquals(JsonPrimitive("session/new"), new["method"])
            assertEquals(buildJsonObject { put("mcpServers", JsonArray(emptyList())) }, new["params"])
            socket.response(new, """{"sessionId":"$id"$options}""")
            return socket
        }

        fun run(validate: suspend () -> Unit = {}) =
            runner.run(profile.id, 0, 0, 7, scopes, "LOCAL_SCOPED_EVIDENCE", 5, validateScope = validate)
    }

    @Test fun zeroPromptProbePersistsOverrideAndNextTurnKeepsItsSessionOutsideFreeChat() = runTest {
        val f = Fixture(backgroundScope)
        val options = ""","configOptions":[{"id":"effort","type":"boolean","currentValue":false}]"""
        val loading = async { f.runner.loadLibraryConfig() }
        val probe = f.open("library-probe", options)
        loading.await()
        assertFalse(probe.isOpen)
        assertTrue(probe.sent.tryReceive().isFailure)
        f.runner.updateLibraryConfig(f.runner.libraryConfig.value!!.options.single(), "true")
        assertEquals("true", f.saved.value.profileConfigOverrides["p"]?.overrides?.get("effort")?.value)
        assertTrue(f.saved.value.bookConfigOverrides.isEmpty())

        val run = async { f.run().toList() }
        val socket = f.open("library-turn", options)
        val config = socket.sent.receive()
        assertEquals(JsonPrimitive("session/set_config_option"), config["method"])
        assertEquals(JsonPrimitive(true), config["params"]!!.jsonObject["value"])
        socket.response(config, """{"configOptions":[{"id":"effort","type":"boolean","currentValue":true}]}""")
        val prompt = socket.sent.receive()
        assertEquals(JsonPrimitive("session/prompt"), prompt["method"])
        assertEquals(listOf("library-probe", "library-turn"), f.saved.value.readerSessions.map { it.remoteSessionId })
        assertTrue(f.saved.value.readerSessions.all { it.bookId == ACP_LIBRARY_SESSION_BOOK_ID })
        socket.finish(prompt, "library-turn")
        run.await()
        assertFalse(socket.isOpen)
        assertEquals("Synthetic answer", f.rows.value.last().content)
    }

    @Test fun silentTurnAbortsOnRouteChangeAndCancelsPendingPermission() = runTest {
        val f = Fixture(backgroundScope)
        val run = async { runCatching { f.run().toList() } }
        val socket = f.open("route")
        socket.sent.receive()
        socket.inbound.send("""{"jsonrpc":"2.0","id":35,"method":"session/request_permission","params":{"sessionId":"route","toolCall":{"title":"Fixture"},"options":[]}}""")
        runCurrent()
        val permission = f.runner.permission.value!!
        assertEquals(7L, permission.conversationId)
        f.saved.value = f.saved.value.copy(connections = listOf(f.connection.copy(routeRevision = 1)))
        assertEquals("res:${R.string.acp_library_route_changed}", run.await().exceptionOrNull()?.message)
        assertNull(f.runner.permission.value)
        f.runner.respond(permission, AcpPermissionOutcome.Cancelled)
        assertFalse(socket.isOpen)
        coVerify(exactly = 0) { f.chats.appendAssistantMessageGuarded(any(), any(), any(), any(), any()) }
    }

    @Test fun scopeGuardRejectsBeforeConnectionAndOnAProgressChangeDuringSilentTurn() = runTest {
        val f = Fixture(backgroundScope)
        f.guardValid = false
        assertEquals("res:${R.string.acp_library_scope_changed}", runCatching { f.run().toList() }.exceptionOrNull()?.message)
        assertTrue(f.created.tryReceive().isFailure)
        f.guardValid = true
        val run = async { runCatching { f.run().toList() } }
        val socket = f.open("scope")
        socket.sent.receive()
        f.guardValid = false
        f.changes.emit(emptyList())
        assertEquals("res:${R.string.acp_library_scope_changed}", run.await().exceptionOrNull()?.message)
        assertFalse(socket.isOpen)
        assertEquals(JsonPrimitive("session/cancel"), socket.sent.receive()["method"])
        coVerify(exactly = 0) { f.chats.appendAssistantMessageGuarded(any(), any(), any(), any(), any()) }
    }

    @Test fun prefetchInvokesOnlyReadToolForFocusedBooksAndStopLeavesNoPartialCommit() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val f = Fixture(backgroundScope)
            val read = mockk<AgentTool>()
            val organizer = mockk<AgentTool>()
            every { read.spec } returns ToolSpec("read_book_section", "", JsonObject(emptyMap()))
            every { organizer.spec } returns ToolSpec("propose_library_organization", "", JsonObject(emptyMap()))
            coEvery { f.tools.forConversation(any(), null, any(), any()) } returns listOf(organizer, read)
            val bookIds = mutableListOf<Long>()
            coEvery { read.execute(any()) } answers {
                val id = firstArg<JsonObject>()["book_id"]!!.jsonPrimitive.long
                bookIds += id
                ToolResult.Success("READ_EVIDENCE_$id")
            }
            f.runner.send(f.route, 7, "Compare chapter 1", listOf(12L))
            val socket = f.open("read-only")
            val prompt = socket.sent.receive()
            val text = prompt["params"]!!.jsonObject["prompt"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
            assertTrue(text.contains("READ_EVIDENCE_12"))
            assertFalse(text.contains("READ_EVIDENCE_11"))
            assertEquals(listOf(12L), bookIds)
            coVerify(exactly = 0) { organizer.execute(any()) }
            socket.inbound.send("""{"jsonrpc":"2.0","id":51,"method":"_mozhi/book-tools/call","params":{"name":"propose_library_organization"}}""")
            assertEquals(JsonPrimitive(-32601), socket.sent.receive()["error"]!!.jsonObject["code"])
            f.runner.stop(7)
            assertEquals(JsonPrimitive("session/cancel"), socket.sent.receive()["method"])
            assertFalse(socket.isOpen)
            assertFalse(f.tracker.isActive(7))
            coVerify(exactly = 0) { f.chats.appendAssistantMessageGuarded(any(), any(), any(), any(), any()) }
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test fun finalValidationRejectsReplyIfScopeCallbackFailsAfterPrompt() = runTest {
        val f = Fixture(backgroundScope)
        var current = true
        val run = async { runCatching { f.run { check(current) }.toList() } }
        val socket = f.open("final-validation")
        val prompt = socket.sent.receive()
        current = false
        socket.finish(prompt, "final-validation")
        assertEquals("res:${R.string.acp_library_scope_changed}", run.await().exceptionOrNull()?.message)
        assertFalse(socket.isOpen)
        coVerify(exactly = 0) { f.chats.appendAssistantMessageGuarded(any(), any(), any(), any(), any()) }
    }

    @Test fun historyIncludesOnlyBoundedTextFromCurrentConversationAndFocusedSources() {
        val user = row(11, "user", "CURRENT", focus = "[11]")
        val rows = listOf(
            row(1, "user", "x".repeat(48_001), focus = "[11]"), row(2, "assistant", "OUTSIDE_BUDGET"),
            row(3, "user", "READ_OTHER_BOOK", focus = "[12]"), row(4, "assistant", "OTHER_EVIDENCE"),
            row(5, "user", "READ_HISTORY", focus = "[11]"),
            row(6, "assistant", "READ_REPLY").copy(reasoningContent = "PRIVATE_REASONING"),
            row(7, "tool", "PRIVATE_TOOL"), row(8, "assistant", "FOREIGN").copy(conversationId = 8),
            user, row(12, "assistant", "FUTURE")
        )
        val prompt = libraryAcpTurnPrompt("EVIDENCE", rows, 7, user, setOf(11))
        listOf("EVIDENCE", "READ_HISTORY", "READ_REPLY", "CURRENT").forEach { assertTrue(prompt.contains(it)) }
        listOf("OUTSIDE_BUDGET", "READ_OTHER_BOOK", "OTHER_EVIDENCE", "PRIVATE_REASONING", "PRIVATE_TOOL", "FOREIGN", "FUTURE")
            .forEach { assertFalse(prompt.contains(it)) }
    }

    @Test fun libraryPromptInjectsGlobalPresetsInConfiguredPositions() {
        val user = row(11, "user", "LIB_QUESTION", focus = "[11]")
        val presets = listOf(
            com.mozhi.reader.core.datastore.GlobalPromptPreset(
                "b", "Before", "LIB_BEFORE_SYS", true,
                com.mozhi.reader.core.datastore.GlobalPromptInjectionPosition.BEFORE_SYSTEM
            ),
            com.mozhi.reader.core.datastore.GlobalPromptPreset(
                "a", "After", "LIB_AFTER_USER", true,
                com.mozhi.reader.core.datastore.GlobalPromptInjectionPosition.AFTER_LAST_USER
            )
        )
        val prompt = libraryAcpTurnPrompt("LIB_CTX", listOf(user), 7, user, setOf(11), presets)
        assertTrue(prompt.indexOf("LIB_BEFORE_SYS") < prompt.indexOf("LIB_CTX"))
        assertTrue(prompt.indexOf("LIB_AFTER_USER") > prompt.indexOf("LIB_QUESTION"))
    }

    @Test fun libraryTaskEffortOverridesProfileDefaultWhenFollowingGlobal() = runTest {
        val f = Fixture(backgroundScope)
        val context = mockk<Context>()
        val prefs = mockk<android.content.SharedPreferences>(relaxed = true)
        every { context.getString(any()) } answers { "res:${firstArg<Int>()}" }
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { prefs.getString("LIBRARY.effort", any()) } returns "high"
        every { context.resources } returns mockk(relaxed = true)
        val customRunner = AcpLibraryRunner(
            context, backgroundScope, OkHttpClient(), f.repo, f.chats, mockk(relaxed = true) { every { observeBooks() } returns f.changes },
            f.guard, f.tools, f.readerTools, mockk<PersonaRepository>(), mockk(relaxed = true), f.tracker, f.globalPresets, f.sessionManager
        )
        customRunner.transportFactory = { _, _ -> Transport().also { f.created.trySend(it) } }
        f.saved.value = f.saved.value.copy(
            libraryCompanionProfileId = null,
            globalLibrary = f.route,
            profileConfigOverrides = mapOf("p" to AcpBookRouteConfig(f.route, mapOf("effort" to AcpBookConfigOverride("effort", "low", category = "thought_level"))))
        )
        val run = async { customRunner.run(f.profile.id, 0, 0, 7, f.scopes, "CTX", 5) {}.toList() }
        val socket = f.open("lib-effort", ""","configOptions":[{"id":"effort","category":"thought_level","type":"select","currentValue":"medium","options":[{"value":"low"},{"value":"medium"},{"value":"high"}]}]""")
        val set = socket.sent.receive()
        assertEquals(JsonPrimitive("high"), set["params"]!!.jsonObject["value"])
        socket.response(set, """{"configOptions":[{"id":"effort","category":"thought_level","type":"select","currentValue":"high","options":[{"value":"low"},{"value":"medium"},{"value":"high"}]}]}""")
        socket.finish(socket.sent.receive(), "lib-effort")
        run.await()

        val reset = async { f.runner.resetLibraryConfig() }
        val resetProbe = f.open("lib-reset-probe", ""","configOptions":[{"id":"effort","type":"boolean","currentValue":false}]""")
        reset.await()
        assertFalse(resetProbe.isOpen)
        coVerify(exactly = 1) { f.repo.clearProfileConfigOverrides(f.route) }
        coVerify(exactly = 1) { f.sessionManager.syncIdleSessionToProfileDefaults(f.route, any()) }
    }

    @Test fun resetLibraryConfigSkipsSyncWhenLibrarySwitchesRouteBeforeProbe() = runTest {
        val f = Fixture(backgroundScope)
        val profileB = f.profile.copy(id = "pB", name = "B", agentId = "b")
        coEvery { f.repo.clearProfileConfigOverrides(f.route) } answers {
            f.saved.value = f.saved.value.copy(
                profiles = listOf(f.profile, profileB),
                libraryCompanionProfileId = "pB"
            )
        }
        f.runner.resetLibraryConfig()
        assertTrue(f.created.tryReceive().isFailure)
        coVerify(exactly = 0) { f.sessionManager.syncIdleSessionToProfileDefaults(any(), any()) }
    }

    @Test fun nativeLibraryMcpNegotiatesAndPersistsChartReceipt() = runTest {
        val f = Fixture(backgroundScope)
        val grant = f.saved.value.libraryLookupRoute()!!
        f.saved.value = f.saved.value.copy(libraryLookupGrant = grant)
        val chartTool = object : AgentTool {
            override val displayName = "Chart"
            override val spec = ToolSpec("create_chart", "", JsonObject(emptyMap()))
            override suspend fun execute(arguments: JsonObject) = ToolResult.Success("图表「测试」已生成")
        }
        val access = AcpLibraryBookAccess(listOf(chartTool)) {}
        coEvery { f.chats.appendCompanionTools(7, 5, any(), any(), any(), any(), any()) } answers {
            arg<() -> Unit>(6)()
            row(100, "assistant", arg(2)).also { f.rows.value = f.rows.value + it }
        }
        val nativeTransport = object : AcpTransport {
            val inbound = Channel<String>(Channel.UNLIMITED)
            val sent = Channel<JsonObject>(Channel.UNLIMITED)
            override val incomingFrames = inbound.receiveAsFlow()
            override val events = emptyFlow<AcpTransportEvent>()
            override val supportsLibraryLookupV1 = true
            override var isOpen = false
            override suspend fun connect() { isOpen = true }
            override suspend fun close(code: Int, reason: String) { isOpen = false }
            override suspend fun send(text: String) { sent.send(Json.parseToJsonElement(text).jsonObject) }
        }
        f.runner.transportFactory = { _, _ -> nativeTransport }
        val job = async {
            f.runner.run(
                f.profile.id, 0, 0, 7, f.scopes, "CTX", 5,
                hostTools = listOf(chartTool), libraryAccess = access
            ) {}.toList()
        }
        val init = nativeTransport.sent.receive()
        nativeTransport.inbound.send("""{"jsonrpc":"2.0","id":${init["id"]},"result":{"protocolVersion":1}}""")
        val prepare = nativeTransport.sent.receive()
        assertEquals(JsonPrimitive("_mozhi/book-tools/prepare"), prepare["method"])
        assertEquals(JsonPrimitive("library"), prepare["params"]!!.jsonObject["scope"])
        nativeTransport.inbound.send("""{"jsonrpc":"2.0","id":${prepare["id"]},"result":{"version":1,"scope":"library","names":["create_chart"]}}""")
        val newSess = nativeTransport.sent.receive()
        assertEquals(JsonPrimitive("session/new"), newSess["method"])
        nativeTransport.inbound.send("""{"jsonrpc":"2.0","id":${newSess["id"]},"result":{"sessionId":"lib-mcp-1"}}""")
        val prompt = nativeTransport.sent.receive()
        val turnId = prompt["params"]!!.jsonObject["_meta"]!!.jsonObject["com.mozhi.reader/book-tools"]!!.jsonObject["turnId"]!!.jsonPrimitive.content
        val reqId = "mozhi-book:11111111-1111-1111-1111-111111111111"
        nativeTransport.inbound.send("""{"jsonrpc":"2.0","id":"$reqId","method":"_mozhi/book-tools/call","params":{"sessionId":"lib-mcp-1","turnId":"$turnId","name":"create_chart","arguments":{"type":"bar","labels":["a"],"series":[{"values":[1]}]}}}""")
        val toolReply = nativeTransport.sent.receive()
        assertEquals(JsonPrimitive(true), toolReply["result"]!!.jsonObject["value"]!!.jsonObject["ok"])
        nativeTransport.inbound.send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"lib-mcp-1","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Done"}}}}""")
        nativeTransport.inbound.send("""{"jsonrpc":"2.0","id":${prompt["id"]},"result":{"stopReason":"end_turn"}}""")
        job.await()
        coVerify(exactly = 1) { f.chats.appendCompanionTools(7, 5, "Done", any(), any(), match { it.single().call.name == "create_chart" }, any()) }
        assertTrue(f.runner.lookupStatus.value?.available == true)
    }

    @Test fun concurrentAuthorizeAndValidatePersistedDoNotFalseFailAndRollbackOnPersistError() = runTest {
        val f = Fixture(backgroundScope)
        val sources = LibraryConversationSources(7, "r1", listOf(f.scopes.first()), f.guard, f.chats, listOf(11L))
        sources.persist()
        val persistEntered = CompletableDeferred<Unit>()
        val releasePersist = CompletableDeferred<Unit>()
        coEvery { f.chats.updateLibraryContext(7, "r1", any(), any()) } coAnswers {
            if (!persistEntered.isCompleted) {
                persistEntered.complete(Unit)
                releasePersist.await()
            }
            f.conversation = f.conversation.copy(bookScopesJson = arg(2))
            f.rows.value = f.rows.value.map { if (it.clientRoundId == secondArg<String>()) it.copy(sourceBookIdsJson = arg(3)) else it }
        }
        val authJob = async { sources.authorize(12L) }
        persistEntered.await()
        val validateJob = async { sources.validatePersisted() }
        runCurrent()
        // validatePersisted must wait on the mutex instead of observing partial in-memory scopes.
        assertFalse(validateJob.isCompleted)
        releasePersist.complete(Unit)
        assertEquals(12L, authJob.await().bookId)
        validateJob.await()

        // Persistence failure must leave in-memory scopes unchanged.
        val failSources = LibraryConversationSources(7, "r2", listOf(f.scopes.first()), f.guard, f.chats, listOf(11L))
        coEvery { f.chats.updateLibraryContext(7, "r2", any(), any()) } throws java.io.IOException("db fail")
        assertTrue(runCatching { failSources.authorize(12L) }.isFailure)
        assertEquals(listOf(11L), failSources.all.map { it.bookId })
    }

    @Test fun defaultAllowBookLookupAuthorizesLibraryTurnAndRevokingAborts() = runTest {
        val f = Fixture(backgroundScope)
        val expected = f.saved.value.libraryLookupRoute()!!
        f.saved.value = f.saved.value.copy(defaultAllowBookLookup = true, libraryLookupGrant = null)
        val chartTool = object : AgentTool {
            override val displayName = "Chart"
            override val spec = ToolSpec("create_chart", "", JsonObject(emptyMap()))
            override suspend fun execute(arguments: JsonObject) = ToolResult.Success("ok")
        }
        val access = AcpLibraryBookAccess(listOf(chartTool)) {
            val state = f.saved.value
            if (state.libraryRouteKey() != f.route || state.libraryLookupRoute() != expected ||
                !state.isLibraryLookupAllowed(expected)) {
                throw IllegalStateException("resource:${R.string.acp_library_route_changed}")
            }
        }
        val job = async {
            runCatching {
                f.runner.run(
                    f.profile.id, 0, 0, 7, f.scopes, "CTX", 5,
                    hostTools = listOf(chartTool), libraryAccess = access
                ) {}.toList()
            }
        }
        val socket = f.open("lib-default-lookup")
        val prompt = socket.sent.receive()
        assertEquals(JsonPrimitive("session/prompt"), prompt["method"])
        f.saved.value = f.saved.value.copy(defaultAllowBookLookup = false)
        assertEquals("res:${R.string.acp_library_route_changed}", job.await().exceptionOrNull()?.message)
        assertFalse(socket.isOpen)
    }

    private companion object {
        fun row(id: Long, role: String, content: String, focus: String? = null) =
            MessageEntity(id = id, conversationId = 7, role = role, content = content, createdAt = id, sourceBookIdsJson = focus)
    }
}
