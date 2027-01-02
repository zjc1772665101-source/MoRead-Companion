package com.mozhi.reader.ai.acp

import android.content.Context
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.protocol.*
import com.mozhi.reader.ai.acp.transport.*
import com.mozhi.reader.ai.agent.ReadingTurnGuard
import com.mozhi.reader.ai.chat.AiChatRepository
import com.mozhi.reader.core.acp.*
import com.mozhi.reader.core.database.entity.ConversationEntity
import com.mozhi.reader.core.database.entity.MessageEntity
import com.mozhi.reader.core.retrieval.ReadingScope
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
class AcpReaderRunnerTest {
    private class Transport : AcpTransport {
        val inbound = Channel<String>(Channel.UNLIMITED)
        val sent = Channel<JsonObject>(Channel.UNLIMITED)
        override val incomingFrames = inbound.receiveAsFlow()
        override val events = emptyFlow<AcpTransportEvent>()
        override var isOpen = false
        override var supportsBookLookupV1 = false
        override suspend fun connect() { isOpen = true }
        override suspend fun send(text: String) { sent.send(Json.parseToJsonElement(text).jsonObject) }
        override suspend fun close(code: Int, reason: String) { isOpen = false }
        suspend fun response(request: JsonObject, result: String) {
            inbound.send("""{"jsonrpc":"2.0","id":${request["id"]},"result":$result}""")
        }
        suspend fun reject(request: JsonObject, code: Int, text: String) {
            inbound.send("""{"jsonrpc":"2.0","id":${request["id"]},"error":{"code":$code,"message":"$text"}}""")
        }
        suspend fun update(session: String, update: String) {
            inbound.send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"$session","update":$update}}""")
        }
        suspend fun permission(id: Int, session: String) {
            inbound.send("""{"jsonrpc":"2.0","id":$id,"method":"session/request_permission","params":{"sessionId":"$session","toolCall":{"title":"Fixture permission"},"options":[{"optionId":"yes","name":"Allow once","kind":"allow_once"}]}}""")
        }
        suspend fun finish(request: JsonObject, session: String, text: String) {
            inbound.send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"$session","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"$text"}}}}""")
            response(request, """{"stopReason":"end_turn"}""")
        }
        fun drain(): List<JsonObject> = buildList {
            while (true) add(sent.tryReceive().getOrNull() ?: break)
        }
    }

    private fun message(id: Long, conversation: Long, role: String, text: String,
                        chapter: Int = -1, offset: Int = -1) =
        MessageEntity(id = id, conversationId = conversation, role = role, content = text, createdAt = id,
            sourceScopeChapterIndex = chapter, sourceScopeCharOffset = offset, clientRoundId = "round-$id")

    private fun identity(book: Long = 11, conversation: Long = 7) =
        AcpReaderIdentity(book, 2, conversation, "fixture-revision", 3, 0)

    private fun guard(chapter: Int, offset: Int): ReadingTurnGuard {
        val scope = ReadingScope.upto(chapter, offset)
        return ReadingTurnGuard(scope, { scope })
    }

    private class Fixture(scope: CoroutineScope) {
        val c = AcpConnectionConfig("c", "Synthetic bridge", "wss://fixture.test")
        val p = AcpAgentProfile("p", "c", "Synthetic profile", "fixture")
        val saved = MutableStateFlow(AcpPersistedState(connections = listOf(c), profiles = listOf(p),
            bookCompanionProfiles = mapOf(11L to "p", 12L to "p")))
        val repo = mockk<AcpRepository>()
        val chats = mockk<AiChatRepository>()
        val app = mockk<Context>()
        val globalPresets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val rollingSummarizer = mockk<com.mozhi.reader.ai.memory.RollingSummarizer>()
        val sessionManager = mockk<AcpSessionManager>(relaxed = true)
        val transports = mutableListOf<Transport>()
        val created = Channel<Transport>(Channel.UNLIMITED)
        val messages = mutableMapOf<Long, List<MessageEntity>>()
        var conversationOverride: ((Long) -> ConversationEntity)? = null
        var nextId = 100L
        val runner: AcpReaderRunner
        init {
            every { app.getString(any()) } answers { "resource:${firstArg<Int>()}" }
            coEvery { globalPresets.current() } returns emptyList()
            every { rollingSummarizer.block(any()) } answers {
                firstArg<String>().takeIf(String::isNotBlank)?.let { "【前情提要】$it" }
            }
            every { repo.state } returns saved
            coEvery { repo.load() } answers { saved.value }
            coEvery { repo.snapshotRoute(any()) } answers {
                val profile = saved.value.profiles.single()
                AcpRepository.RouteSnapshot(profile, saved.value.connections.single(), "fixture-placeholder")
            }
            coEvery { repo.markReaderSession(any()) } answers {
                saved.value = saved.value.copy(readerSessions = saved.value.readerSessions + firstArg<AcpReaderSessionMarker>())
            }
            coEvery { repo.setBookConfigOverride(any(), any(), any()) } answers {
                val book = firstArg<Long>()
                val route = secondArg<AcpBookRouteKey>()
                val override = thirdArg<AcpBookConfigOverride>()
                assertEquals(route, saved.value.bookRouteKey(book))
                val before = saved.value.bookConfigOverrides[book]?.overrides.orEmpty()
                saved.value = saved.value.copy(bookConfigOverrides = saved.value.bookConfigOverrides +
                    (book to AcpBookRouteConfig(route, before + (override.optionId to override))))
            }
            coEvery { repo.setProfileConfigOverride(any(), any()) } answers {
                val route = firstArg<AcpBookRouteKey>()
                val override = secondArg<AcpBookConfigOverride>()
                assertEquals(route, saved.value.routeKey(route.profileId))
                val before = saved.value.profileConfigOverrides[route.profileId]?.takeIf { it.route == route }?.overrides.orEmpty()
                saved.value = saved.value.copy(profileConfigOverrides = saved.value.profileConfigOverrides +
                    (route.profileId to AcpBookRouteConfig(route, before + (override.optionId to override))))
            }
            coEvery { repo.clearBookConfigOverrides(any(), any()) } answers {
                val book = firstArg<Long>()
                saved.value = saved.value.copy(bookConfigOverrides = saved.value.bookConfigOverrides - book)
            }
            coEvery { repo.clearProfileConfigOverrides(any()) } answers {
                val route = firstArg<AcpBookRouteKey>()
                saved.value = saved.value.copy(profileConfigOverrides = saved.value.profileConfigOverrides - route.profileId)
            }
            coEvery { repo.setBookConfigOverrideScope(any(), any(), any()) } answers {
                val book = firstArg<Long>()
                val route = secondArg<AcpBookRouteKey>()
                val bookOnly = thirdArg<Boolean>()
                val next = if (bookOnly) {
                    val base = saved.value.bookConfigOverrides[book]?.takeIf { it.route == route }?.overrides
                        ?: saved.value.effectiveProfileOverrides(route)
                    saved.value.bookConfigOverrides + (book to AcpBookRouteConfig(route, base))
                } else saved.value.bookConfigOverrides - book
                saved.value = saved.value.copy(bookConfigOverrides = next)
            }
            coEvery { chats.getConversation(any()) } answers {
                val id = firstArg<Long>()
                conversationOverride?.invoke(id)
                    ?: ConversationEntity(id = id, bookId = if (id == 7L) 11L else 12L, personaId = 2, title = "Fixture",
                        type = "COMPANION", createdAt = 1, updatedAt = 1)
            }
            coEvery { chats.getMessages(any()) } answers { messages[firstArg<Long>()].orEmpty() }
            coEvery { chats.appendAssistantMessageGuarded(any(), any(), any(), any(), any()) } answers {
                arg<() -> Unit>(4).invoke()
                val id = firstArg<Long>()
                val row = MessageEntity(id = ++nextId, conversationId = id, role = "assistant",
                    content = secondArg(), createdAt = nextId, clientRoundId = thirdArg(), reasoningContent = arg(3))
                arg<() -> Unit>(4).invoke()
                messages[id] = messages[id].orEmpty() + row
                row
            }
            runner = AcpReaderRunner(app, scope, OkHttpClient(), repo, chats, globalPresets, rollingSummarizer, sessionManager)
            runner.transportFactory = { _, _ ->
                Transport().also { transports += it; created.trySend(it) }
            }
        }

        suspend fun open(id: String, testPermission: Boolean = false, extraResult: String = ""): Transport {
            val f = created.receive()
            val initialize = f.sent.receive()
            assertEquals("initialize", initialize["method"]!!.jsonPrimitive.content)
            if (testPermission) {
                f.permission(101, "unknown")
                val denied = f.sent.receive()
                assertEquals(JsonPrimitive(101), denied["id"])
                assertEquals("cancelled", denied["result"]!!.jsonObject["outcome"]!!.jsonObject["outcome"]!!.jsonPrimitive.content)
            }
            f.response(initialize, """{"protocolVersion":1}""")
            val new = f.sent.receive()
            assertEquals("session/new", new["method"]!!.jsonPrimitive.content)
            f.response(new, """{"sessionId":"$id"$extraResult}""")
            return f
        }
    }

    private fun promptText(frame: JsonObject): String =
        frame["params"]!!.jsonObject["prompt"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content

    private val configurableSession = ""","configOptions":[
      {"id":"model","name":"Model","category":"model","type":"select","currentValue":"default","options":[
        {"value":"default","name":"Default"},{"value":"strong","name":"Strong"}]},
      {"id":"effort","name":"Think","type":"boolean","currentValue":false}],
      "modes":{"currentModeId":"plan","availableModes":[{"id":"plan","name":"Plan"},{"id":"ask","name":"Ask"}]}"""

    @Test fun configProbeIsPromptFreeAndOverridesApplyBeforePromptThenSyncToIdleSession() = runTest {
        val f = Fixture(backgroundScope)
        val load = async { f.runner.loadBookConfig(11) }
        val probe = f.open("probe", testPermission = true, extraResult = configurableSession)
        load.await()
        assertFalse(probe.isOpen)
        assertTrue(probe.drain().isEmpty())
        val options = f.runner.bookConfig.value!!.options
        f.runner.updateBookConfig(11, options.first { it.id == "model" }, "strong")
        f.runner.updateBookConfig(11, options.first { it.id == "effort" }, "true")
        f.runner.updateBookConfig(11, options.first { it.id == "mode" }, "ask")
        assertNull(f.saved.value.bookConfigOverrides[12])
        f.messages[7] = listOf(message(1, 7, "user", "read scope", 0, 2))
        val turn = async { f.runner.run("p", 0, 0, identity(), "fixture", guard(0, 2), 1).toList() }
        val remote = f.open("configured", extraResult = configurableSession)
        val model = remote.sent.receive()
        assertEquals(JsonPrimitive("session/set_config_option"), model["method"])
        assertEquals(JsonPrimitive("strong"), model["params"]!!.jsonObject["value"])
        remote.response(model, "{"+configurableSession.removePrefix(",").replace("\"currentValue\":\"default\"", "\"currentValue\":\"strong\"")+"}")
        val mode = remote.sent.receive()
        assertEquals(JsonPrimitive("session/set_mode"), mode["method"])
        remote.response(mode, "{}")
        val effort = remote.sent.receive()
        assertEquals(JsonPrimitive(true), effort["params"]!!.jsonObject["value"])
        remote.response(effort, "{"+configurableSession.removePrefix(",").replace("\"currentValue\":\"default\"", "\"currentValue\":\"strong\"").replace("\"currentValue\":false", "\"currentValue\":true")+"}")
        val prompt = remote.sent.receive()
        assertEquals(JsonPrimitive("session/prompt"), prompt["method"])
        remote.update("configured", """{"sessionUpdate":"current_mode_update","currentModeId":"plan"}""")
        remote.finish(prompt, "configured", "Done")
        turn.await()
        assertEquals("plan", f.runner.bookConfig.value!!.options.first { it.id == "mode" }.currentValue)
        assertEquals("strong", f.runner.bookConfig.value!!.options.first { it.id == "model" }.currentValue)
        f.runner.loadBookConfig(11)
        assertEquals(2, f.transports.size)

        val update = async { f.runner.updateBookConfig(11, options.first { it.id == "model" }, "default") }
        val change = remote.sent.receive()
        remote.response(change, "{"+configurableSession.removePrefix(",").replace("\"currentValue\":false", "\"currentValue\":true")+"}")
        update.await()
        assertTrue(remote.isOpen)
        assertEquals("default", f.runner.bookConfig.value!!.options.first { it.id == "model" }.currentValue)
        f.runner.invalidate(11)
        assertNull(f.runner.bookConfig.value)
        assertFalse(remote.isOpen)
    }

    @Test fun rejectedPinnedModelAndAuthenticationAbortBeforeSendingQuestion() = runTest {
        val f = Fixture(backgroundScope)
        val route = f.saved.value.bookRouteKey(11)!!
        f.repo.setBookConfigOverride(11, route, AcpBookConfigOverride("removed", "obsolete"))
        f.repo.setBookConfigOverride(11, route, AcpBookConfigOverride("model", "strong"))
        f.messages[7] = listOf(message(1, 7, "user", "read scope", 0, 2))
        val turn = async { runCatching { f.runner.run("p", 0, 0, identity(), "fixture", guard(0, 2), 1).toList() } }
        val remote = f.open("rejected", extraResult = configurableSession)
        val setter = remote.sent.receive()
        assertEquals(JsonPrimitive("model"), setter["params"]!!.jsonObject["configId"])
        remote.reject(setter, -32602, "Invalid option value")
        assertEquals("resource:${R.string.acp_saved_config_unavailable}", turn.await().exceptionOrNull()?.message)
        assertFalse(remote.isOpen)
        assertTrue(remote.drain().none { it["method"] == JsonPrimitive("session/prompt") })
        assertEquals("read scope", f.messages[7]!!.last().content)
        f.runner.invalidate(11)

        f.messages[7] = listOf(message(2, 7, "user", "retry", 0, 2))
        val unauthorized = async { runCatching { f.runner.run("p", 0, 0, identity(), "fixture", guard(0, 2), 2).toList() } }
        val inaccessible = f.open("needs-auth", extraResult = configurableSession)
        inaccessible.reject(inaccessible.sent.receive(), -32000, "Authentication required")
        assertEquals("resource:${R.string.acp_authentication_required}", unauthorized.await().exceptionOrNull()?.message)
        assertFalse(inaccessible.isOpen)
        assertTrue(inaccessible.drain().isEmpty())
    }

    @Test fun legacyModelAckWithoutReadbackDoesNotSendContent() = runTest {
        val f = Fixture(backgroundScope)
        val route = f.saved.value.bookRouteKey(11)!!
        f.repo.setBookConfigOverride(11, route, AcpBookConfigOverride("model", "strong", AcpConfigOptionSource.LEGACY_MODEL))
        f.messages[7] = listOf(message(1, 7, "user", "read scope", 0, 2))
        val legacy = ""","models":{"currentModelId":"default","availableModels":[{"modelId":"default"},{"modelId":"strong"}]}"""
        val turn = async { runCatching { f.runner.run("p", 0, 0, identity(), "fixture", guard(0, 2), 1).toList() } }
        val remote = f.open("legacy", extraResult = legacy)
        val setter = remote.sent.receive()
        assertEquals(JsonPrimitive("session/set_model"), setter["method"])
        remote.response(setter, "{}")
        assertEquals("resource:${R.string.acp_saved_config_unavailable}", turn.await().exceptionOrNull()?.message)
        assertTrue(remote.drain().none { it["method"] == JsonPrimitive("session/prompt") })
        assertEquals("read scope", f.messages[7]!!.last().content)
    }

    @Test fun sendsOnlyFilteredReadHistoryAndReusesOnlyForwardCompatibleSession() = runTest {
        val f = Fixture(backgroundScope)
        f.messages[7] = listOf(
            message(1, 7, "user", "A_READ_HISTORY", 0, 5),
            message(2, 7, "assistant", "A_READ_ANSWER"),
            message(3, 7, "user", "A_FUTURE_QUESTION", 2, 1),
            message(4, 7, "assistant", "A_FUTURE_ANSWER"),
            message(5, 7, "user", "A_CURRENT_QUESTION", 1, 12)
        )
        f.messages[8] = listOf(message(20, 8, "user", "B_BOOK_SECRET", 0, 1))
        val first = async { f.runner.run("p", 0, 0, identity(), "A_READ_EVIDENCE", guard(1, 12), 5).toList() }
        val remote = f.open("read-session-1", testPermission = true)
        val prompt = remote.sent.receive()
        val body = promptText(prompt)
        assertTrue(body.contains("A_READ_EVIDENCE") && body.contains("A_READ_HISTORY") && body.contains("A_CURRENT_QUESTION"))
        assertFalse(body.contains("A_FUTURE") || body.contains("B_BOOK_SECRET"))
        assertEquals("read-session-1", f.saved.value.readerSessions.single().remoteSessionId)
        remote.finish(prompt, "read-session-1", "Reply one")
        first.await()
        assertEquals("Reply one", f.messages[7]?.last()?.content)
        f.messages[7] = f.messages[7].orEmpty() + message(6, 7, "user", "A_FORWARD_QUESTION", 1, 18)
        val forward = async { f.runner.run("p", 0, 0, identity(), "A_NEW_READ_EVIDENCE", guard(1, 18), 6).toList() }
        val second = remote.sent.receive()
        assertEquals("session/prompt", second["method"]!!.jsonPrimitive.content)
        assertEquals("read-session-1", second["params"]!!.jsonObject["sessionId"]!!.jsonPrimitive.content)
        assertFalse(promptText(second).contains("A_READ_HISTORY"))
        remote.finish(second, "read-session-1", "Reply two")
        forward.await()
        f.messages[7] = f.messages[7].orEmpty() + message(7, 7, "user", "A_REREAD", 0, 8)
        val rewind = async { f.runner.run("p", 0, 0, identity(), "A_READ_PREFIX_ONLY", guard(0, 8), 7).toList() }
        val fresh = f.open("read-session-2")
        assertFalse(remote.isOpen)
        val third = fresh.sent.receive()
        assertFalse(promptText(third).contains("A_FORWARD_QUESTION") || promptText(third).contains("Reply two") ||
            promptText(third).contains("A_FUTURE") || promptText(third).contains("B_BOOK_SECRET"))
        fresh.finish(third, "read-session-2", "Scoped reply")
        rewind.await()
        assertEquals(2, f.saved.value.readerSessions.size)
        f.runner.invalidate(11)
    }

    @Test fun rejectsWholeBookAndWrongConversationAndDoesNotConnectAfterRouteChange() = runTest {
        val f = Fixture(backgroundScope)
        f.messages[7] = listOf(message(5, 7, "user", "fixture", 0, 5))
        val whole = ReadingTurnGuard(ReadingScope.WholeBook, { ReadingScope.WholeBook })
        assertTrue(runCatching { f.runner.run("p", 0, 0, identity(), "fixture", whole, 5).toList() }.isFailure)
        assertTrue(runCatching { f.runner.run("p", 0, 0, identity(12, 7), "wrong book", guard(0, 5), 5).toList() }.isFailure)
        coEvery { f.chats.getMessages(7) } answers {
            f.saved.value = f.saved.value.copy(connections = listOf(f.c.copy(endpointUrl = "wss://new-fixture.test", routeRevision = 1)))
            f.messages[7].orEmpty()
        }
        val changed = runCatching { f.runner.run("p", 0, 0, identity(), "fixture", guard(0, 5), 5).toList() }
        assertTrue(changed.isFailure)
        assertTrue(f.transports.isEmpty())
        assertTrue(f.saved.value.readerSessions.isEmpty())
    }

    @Test fun otherBookDoesNotWaitBehindPermissionAndCancellationRetiresTurn() = runTest {
        val f = Fixture(backgroundScope)
        f.messages[7] = listOf(message(1, 7, "user", "A question", 0, 2))
        f.messages[8] = listOf(message(2, 8, "user", "B question", 0, 2))
        val active = async { f.runner.run("p", 0, 0, identity(), "A prefix", guard(0, 2), 1).toList() }
        val remote = f.open("scope-a")
        remote.sent.receive()
        remote.permission(202, "scope-a")
        runCurrent()
        assertEquals(7L, f.runner.permission.value?.conversationId)
        val other = runCatching { f.runner.run("p", 0, 0, identity(12, 8), "B prefix", guard(0, 2), 2).toList() }
        assertEquals("resource:${R.string.acp_book_other_turn_busy}", other.exceptionOrNull()?.message)
        assertEquals(1, f.transports.size)
        active.cancelAndJoin()
        assertNull(f.runner.permission.value)
        assertFalse(remote.isOpen)
        assertTrue(remote.drain().any { it["id"] == JsonPrimitive(202) &&
            it["result"]?.jsonObject?.get("outcome")?.jsonObject?.get("outcome") == JsonPrimitive("cancelled") })
    }

    @Test fun ordinarySessionSendsEmptyMcpServersAndExcessiveThoughtAborts() = runTest {
        val f = Fixture(backgroundScope)
        f.messages[7] = listOf(message(1, 7, "user", "hi", 0, 2))
        val turn = async { runCatching { f.runner.run("p", 0, 0, identity(), "ctx", guard(0, 2), 1).toList() } }
        val transport = f.created.receive()
        val init = transport.sent.receive()
        transport.response(init, """{"protocolVersion":1}""")
        val newSession = transport.sent.receive()
        assertEquals(buildJsonObject { put("mcpServers", JsonArray(emptyList())) }, newSession["params"])
        transport.response(newSession, """{"sessionId":"ordinary"}""")
        val prompt = transport.sent.receive()
        transport.update("ordinary", """{"sessionUpdate":"agent_thought_chunk","content":{"type":"text","text":"${"t".repeat(AcpTaskFormat.MAX_OUTPUT + 10)}"}}""")
        transport.response(prompt, """{"stopReason":"end_turn"}""")
        assertEquals("resource:${R.string.acp_task_output_long}", turn.await().exceptionOrNull()?.message)
        assertFalse(transport.isOpen)
    }

    @Test fun dynamicBookToolsExcludeOrdinaryMultiTurnHostTools() = runTest {
        val f = Fixture(backgroundScope)
        val expectedGrant = AcpBookLookupGrant("p", "c", 0, 0)
        f.saved.value = f.saved.value.copy(bookLookupGrants = mapOf(11L to expectedGrant))
        val searchTool = object : com.mozhi.reader.ai.agent.AgentTool {
            override val displayName = "search_book"
            override val spec = com.mozhi.reader.ai.client.ToolSpec("search_book", "search",
                Json.parseToJsonElement("""{"type":"object","properties":{"query":{"type":"string"}}}""").jsonObject)
            override suspend fun execute(arguments: JsonObject) = com.mozhi.reader.ai.agent.ToolResult.Success("ok")
        }
        val notesTool = object : com.mozhi.reader.ai.agent.AgentTool {
            override val displayName = "list_notes"
            override val spec = com.mozhi.reader.ai.client.ToolSpec("list_notes", "notes",
                Json.parseToJsonElement("""{"type":"object","properties":{}}""").jsonObject)
            override suspend fun execute(arguments: JsonObject) = com.mozhi.reader.ai.agent.ToolResult.Success("note")
        }
        val readerToolset = mockk<com.mozhi.reader.ai.agent.ReaderToolset>()
        every {
            readerToolset.forBook(11L, 2L, 7L, any(), any(), any(), any(), any(), any())
        } returns listOf(searchTool)
        val access = AcpReaderBookAccess.fromSelection(readerToolset, 11L, 2L, 7L, guard(0, 2), setOf("search_book")) {}
        f.messages[7] = listOf(message(1, 7, "user", "where?", 0, 2))
        f.runner.transportFactory = { _, _ ->
            Transport().also { it.supportsBookLookupV1 = true; f.transports += it; f.created.trySend(it) }
        }
        val turn = async {
            f.runner.run("p", 0, 0, identity(), "ctx", guard(0, 2), 1,
                bookAccess = access, hostTools = listOf(notesTool, searchTool)).toList()
        }
        val transport = f.created.receive()
        transport.response(transport.sent.receive(), """{"protocolVersion":1}""")
        val prepare = transport.sent.receive()
        assertEquals(JsonPrimitive("_mozhi/book-tools/prepare"), prepare["method"])
        transport.response(prepare, """{"version":1,"names":["search_book"]}""")
        val newSession = transport.sent.receive()
        assertEquals(JsonPrimitive("session/new"), newSession["method"])
        transport.response(newSession, """{"sessionId":"dynamic"}""")
        val prompt = transport.sent.receive()
        val body = promptText(prompt)
        assertFalse(body.contains("list_notes"))
        assertTrue(body.contains("Enabled read-only lookups for this turn: search_book"))
        transport.finish(prompt, "dynamic", "Answer from book")
        turn.await()
        assertEquals("Answer from book", f.messages[7]?.last()?.content)
    }

    @Test fun duplicateTerminalToolNotificationsEmitOnceAndExcessiveNotificationsAbort() = runTest {
        val f = Fixture(backgroundScope)
        f.messages[7] = listOf(message(1, 7, "user", "hi", 0, 2))
        val events = mutableListOf<com.mozhi.reader.ai.agent.AgentEvent>()
        val dedupTurn = async {
            f.runner.run("p", 0, 0, identity(), "ctx", guard(0, 2), 1).collect { events += it }
        }
        val transport = f.open("dedup")
        val prompt = transport.sent.receive()
        transport.update("dedup", """{"sessionUpdate":"tool_call","toolCallId":"t1","title":"Lookup","status":"completed"}""")
        transport.update("dedup", """{"sessionUpdate":"tool_call_update","toolCallId":"t1","status":"completed"}""")
        transport.update("dedup", """{"sessionUpdate":"tool_call_update","toolCallId":"t1","status":"failed"}""")
        transport.finish(prompt, "dedup", "ok")
        dedupTurn.await()
        assertEquals(1, events.count { it is com.mozhi.reader.ai.agent.AgentEvent.ToolFinished })
        f.runner.invalidate(11)

        f.messages[7] = listOf(message(2, 7, "user", "flood", 0, 2))
        val floodTurn = async { runCatching { f.runner.run("p", 0, 0, identity(), "ctx", guard(0, 2), 2).toList() } }
        val floodTransport = f.open("flood")
        val floodPrompt = floodTransport.sent.receive()
        repeat(MAX_TOOL_NOTIFICATIONS + 1) {
            floodTransport.update("flood", """{"sessionUpdate":"tool_call_update","toolCallId":"same","status":"completed"}""")
        }
        floodTransport.response(floodPrompt, """{"stopReason":"end_turn"}""")
        assertEquals("resource:${R.string.acp_task_output_long}", floodTurn.await().exceptionOrNull()?.message)
        assertFalse(floodTransport.isOpen)
    }

    @Test fun bookOnlyScopeTogglesBetweenProfileDefaultAndBookOverride() = runTest {
        val f = Fixture(backgroundScope)
        val load = async { f.runner.loadBookConfig(11) }
        val probe = f.open("probe-scope", extraResult = configurableSession)
        load.await()
        assertFalse(probe.isOpen)
        val options = f.runner.bookConfig.value!!.options
        assertFalse(f.runner.bookConfig.value!!.bookOnly)

        f.runner.updateBookConfig(11, options.first { it.id == "model" }, "strong")
        assertEquals("strong", f.saved.value.profileConfigOverrides["p"]?.overrides?.get("model")?.value)
        assertNull(f.saved.value.bookConfigOverrides[11])

        f.runner.setBookConfigOnly(11, true)
        assertTrue(f.runner.bookConfig.value!!.bookOnly)
        f.runner.updateBookConfig(11, options.first { it.id == "effort" }, "true")
        assertEquals("true", f.saved.value.bookConfigOverrides[11]?.overrides?.get("effort")?.value)
        assertNull(f.saved.value.profileConfigOverrides["p"]?.overrides?.get("effort"))

        val reload = async { f.runner.setBookConfigOnly(11, false) }
        val reloaded = f.open("probe-reload", extraResult = configurableSession)
        val applyModel = reloaded.sent.receive()
        assertEquals(JsonPrimitive("session/set_config_option"), applyModel["method"])
        assertEquals(JsonPrimitive("strong"), applyModel["params"]!!.jsonObject["value"])
        reloaded.response(
            applyModel,
            """{"configOptions":[{"id":"model","category":"model","type":"select","currentValue":"strong","options":[{"value":"fast"},{"value":"strong"}]},{"id":"effort","type":"boolean","currentValue":false}]}"""
        )
        reload.await()
        assertFalse(reloaded.isOpen)
        assertFalse(f.runner.bookConfig.value!!.bookOnly)
        assertNull(f.saved.value.bookConfigOverrides[11])
        assertEquals("strong", f.runner.bookConfig.value!!.options.first { it.id == "model" }.currentValue)
        assertEquals("false", f.runner.bookConfig.value!!.options.first { it.id == "effort" }.currentValue)
    }

    @Test fun runInjectsPresetsUiContextAndOnlyVerifiedRollingSummary() = runTest {
        val f = Fixture(backgroundScope)
        coEvery { f.globalPresets.current() } returns listOf(
            com.mozhi.reader.core.datastore.GlobalPromptPreset(
                id = "p1", name = "BeforeSys", prompt = "PRE_SYS_RULE", enabled = true,
                position = com.mozhi.reader.core.datastore.GlobalPromptInjectionPosition.BEFORE_SYSTEM
            ),
            com.mozhi.reader.core.datastore.GlobalPromptPreset(
                id = "p2", name = "AfterSys", prompt = "POST_SYS_RULE", enabled = true,
                position = com.mozhi.reader.core.datastore.GlobalPromptInjectionPosition.AFTER_SYSTEM
            ),
            com.mozhi.reader.core.datastore.GlobalPromptPreset(
                id = "p3", name = "BeforeUser", prompt = "PRE_USER_RULE", enabled = true,
                position = com.mozhi.reader.core.datastore.GlobalPromptInjectionPosition.BEFORE_LAST_USER
            ),
            com.mozhi.reader.core.datastore.GlobalPromptPreset(
                id = "p4", name = "AfterUser", prompt = "POST_USER_RULE", enabled = true,
                position = com.mozhi.reader.core.datastore.GlobalPromptInjectionPosition.AFTER_LAST_USER
            )
        )
        f.conversationOverride = { id ->
            ConversationEntity(
                id = id, bookId = 11L, personaId = 2, title = "Fixture", type = "COMPANION",
                createdAt = 1, updatedAt = 1, rollingSummary = "SAFE_RECAP", summarizedThroughMessageId = 1L
            )
        }
        val uiJson = com.mozhi.reader.ai.genui.GenUiStateDigest.encodeContext("〔界面状态〕level=3")
        f.messages[7] = listOf(
            message(1, 7, "user", "Early read", 0, 2),
            message(2, 7, "user", "Current ask", 0, 5).copy(uiContextJson = uiJson)
        )
        val first = async { f.runner.run("p", 0, 0, identity(), "BASE_CTX", guard(0, 5), 2).toList() }
        val remote1 = f.open("injected")
        val prompt1 = remote1.sent.receive()
        val body1 = promptText(prompt1)
        assertTrue(body1.indexOf("PRE_SYS_RULE") < body1.indexOf("BASE_CTX"))
        assertTrue(body1.indexOf("POST_SYS_RULE") > body1.indexOf("BASE_CTX"))
        assertTrue(body1.contains("SAFE_RECAP"))
        assertTrue(body1.indexOf("PRE_USER_RULE") < body1.indexOf("Current ask"))
        assertTrue(body1.indexOf("POST_USER_RULE") > body1.indexOf("Current ask"))
        assertTrue(body1.contains("level"))
        remote1.finish(prompt1, "injected", "Done")
        first.await()
        f.runner.invalidate(11)

        // Summary covering message 3 from a later scope must never be sent.
        f.conversationOverride = { id ->
            ConversationEntity(
                id = id, bookId = 11L, personaId = 2, title = "Fixture", type = "COMPANION",
                createdAt = 1, updatedAt = 1, rollingSummary = "FUTURE_RECAP", summarizedThroughMessageId = 3L
            )
        }
        f.messages[7] = listOf(
            message(1, 7, "user", "Early read", 0, 2),
            message(3, 7, "user", "Future ask", 3, 20),
            message(4, 7, "user", "Current ask", 0, 5)
        )
        val second = async { f.runner.run("p", 0, 0, identity(), "BASE_CTX", guard(0, 5), 4).toList() }
        val remote2 = f.open("scoped-summary")
        val prompt2 = remote2.sent.receive()
        assertFalse(promptText(prompt2).contains("FUTURE_RECAP"))
        remote2.finish(prompt2, "scoped-summary", "Safe")
        second.await()
    }

    @Test fun taskEffortOverridesProfileDefaultWhileBookOnlyWins() = runTest {
        val f = Fixture(backgroundScope)
        val prefs = mockk<android.content.SharedPreferences>(relaxed = true)
        every { f.app.getSharedPreferences(any(), any()) } returns prefs
        every { prefs.getString("CHAT.effort", any()) } returns "high"

        val route = AcpBookRouteKey("p", "c", 0, 0)
        val effortOptions = ""","configOptions":[{"id":"effort","category":"thought_level","type":"select","currentValue":"medium","options":[{"value":"low"},{"value":"medium"},{"value":"high"}]}]"""
        // Book 11 follows globalBook (not pinned in bookCompanionProfiles) -> task effort "high" overrides profile default "low".
        f.saved.value = f.saved.value.copy(
            bookCompanionProfiles = emptyMap(),
            globalBook = route,
            profileConfigOverrides = mapOf("p" to AcpBookRouteConfig(route, mapOf("effort" to AcpBookConfigOverride("effort", "low", category = "thought_level"))))
        )
        f.messages[7] = listOf(message(1, 7, "user", "ask", 0, 2))
        val globalTurn = async { f.runner.run("p", 0, 0, identity(), "ctx", guard(0, 2), 1).toList() }
        val r1 = f.open("global-effort", extraResult = effortOptions)
        val s1 = r1.sent.receive()
        assertEquals(JsonPrimitive("high"), s1["params"]!!.jsonObject["value"])
        r1.response(s1, """{"configOptions":[{"id":"effort","category":"thought_level","type":"select","currentValue":"high","options":[{"value":"low"},{"value":"medium"},{"value":"high"}]}]}""")
        val p1 = r1.sent.receive()
        r1.finish(p1, "global-effort", "OK")
        globalTurn.await()
        f.runner.invalidate(11)

        // When bookOnly is enabled, book 11's own "low" wins over task effort "high".
        f.saved.value = f.saved.value.copy(
            bookConfigOverrides = mapOf(11L to AcpBookRouteConfig(route, mapOf("effort" to AcpBookConfigOverride("effort", "low", category = "thought_level"))))
        )
        f.messages[7] = listOf(message(2, 7, "user", "ask2", 0, 2))
        val bookOnlyTurn = async { f.runner.run("p", 0, 0, identity(), "ctx", guard(0, 2), 2).toList() }
        val r2 = f.open("book-effort", extraResult = effortOptions)
        val s2 = r2.sent.receive()
        assertEquals(JsonPrimitive("low"), s2["params"]!!.jsonObject["value"])
        r2.response(s2, """{"configOptions":[{"id":"effort","category":"thought_level","type":"select","currentValue":"low","options":[{"value":"low"},{"value":"medium"},{"value":"high"}]}]}""")
        val p2 = r2.sent.receive()
        r2.finish(p2, "book-effort", "OK")
        bookOnlyTurn.await()
    }

    @Test fun globalBookResetSyncsIdleFreeChatDefaults() = runTest {
        val f = Fixture(backgroundScope)
        val reset = async { f.runner.resetBookConfig(11) }
        val probe = f.open("book-reset-probe", extraResult = configurableSession)
        reset.await()
        assertFalse(probe.isOpen)
        coVerify(exactly = 1) { f.repo.clearProfileConfigOverrides(AcpBookRouteKey("p", "c", 0, 0)) }
        coVerify(exactly = 1) { f.sessionManager.syncIdleSessionToProfileDefaults(AcpBookRouteKey("p", "c", 0, 0), any()) }
    }

    @Test fun resetBookConfigSkipsSyncWhenBookSwitchesRouteBeforeProbe() = runTest {
        val f = Fixture(backgroundScope)
        val profileB = f.p.copy(id = "pB", name = "B", agentId = "b")
        coEvery { f.repo.clearProfileConfigOverrides(AcpBookRouteKey("p", "c", 0, 0)) } answers {
            f.saved.value = f.saved.value.copy(
                profiles = listOf(f.p, profileB),
                bookCompanionProfiles = mapOf(11L to "pB")
            )
        }
        f.runner.resetBookConfig(11)
        assertTrue(f.created.tryReceive().isFailure)
        coVerify(exactly = 0) { f.sessionManager.syncIdleSessionToProfileDefaults(any(), any()) }
    }

    @Test fun defaultAllowBookLookupAuthorizesTurnAndRevokingAbortsActiveTurn() = runTest {
        val f = Fixture(backgroundScope)
        val grant = f.saved.value.lookupRoute(11)!!
        f.saved.value = f.saved.value.copy(defaultAllowBookLookup = true)
        f.messages[7] = listOf(message(1, 7, "user", "look", 0, 2))
        val searchTool = object : com.mozhi.reader.ai.agent.AgentTool {
            override val displayName = "search_book"
            override val spec = com.mozhi.reader.ai.client.ToolSpec("search_book", "search",
                Json.parseToJsonElement("""{"type":"object","properties":{"query":{"type":"string"}}}""").jsonObject)
            override suspend fun execute(arguments: JsonObject) = com.mozhi.reader.ai.agent.ToolResult.Success("ok")
        }
        val readerToolset = mockk<com.mozhi.reader.ai.agent.ReaderToolset>()
        every {
            readerToolset.forBook(11L, 2L, 7L, any(), any(), any(), any(), any(), any())
        } returns listOf(searchTool)
        // Mirror ReaderCompanionViewModel's real validateDisclosure check against isBookLookupAllowed.
        val access = AcpReaderBookAccess.fromSelection(readerToolset, 11L, 2L, 7L, guard(0, 2), setOf("search_book")) {
            val saved = f.saved.value
            if (saved.lookupRoute(11) != grant || !saved.isBookLookupAllowed(11, grant)) {
                throw com.mozhi.reader.ai.agent.ReadingPositionChangedException()
            }
        }
        val turn = async { runCatching { f.runner.run("p", 0, 0, identity(), "ctx", guard(0, 2), 1, bookAccess = access).toList() } }
        val socket = f.open("default-lookup")
        val prompt = socket.sent.receive()
        assertEquals(JsonPrimitive("session/prompt"), prompt["method"])
        // Revoking the global default lookup toggle while a lookup-authorized turn is running must abort it.
        f.saved.value = f.saved.value.copy(defaultAllowBookLookup = false)
        assertTrue(f.saved.value.bookLookupGrants.isEmpty())
        assertFalse(f.saved.value.isBookLookupAllowed(11, grant))
        val res = turn.await()
        assertEquals("resource:${R.string.acp_book_route_changed}", res.exceptionOrNull()?.message)
        assertFalse(socket.isOpen)
    }

    @Test fun taskModelProbeDoesNotPruneGlobalProfileAndGlobalModelEditAbortsActiveTurn() = runTest {
        val f = Fixture(backgroundScope)
        val prefs = mockk<android.content.SharedPreferences>(relaxed = true)
        every { f.app.getSharedPreferences(any(), any()) } returns prefs
        every { prefs.getString(any(), any()) } returns null
        val route = AcpBookRouteKey("p", "c", 0, 0)
        val modelA = AcpBookConfigOverride("model", "model-a", category = "model")
        val modelB = AcpBookConfigOverride("model", "model-b", category = "model")
        val xhigh = AcpBookConfigOverride("effort", "xhigh", category = "thought_level")
        f.saved.value = f.saved.value.copy(
            bookCompanionProfiles = emptyMap(),
            globalBook = route,
            globalBookModel = modelB,
            profileConfigOverrides = mapOf("p" to AcpBookRouteConfig(route, mapOf("model" to modelA, "effort" to xhigh)))
        )
        val load = async { f.runner.loadBookConfig(11) }
        val probe = f.open("probe-task-model", extraResult = ""","configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"model-a","options":[{"value":"model-a"},{"value":"model-b"}]},
          {"id":"effort","category":"thought_level","type":"select","currentValue":"high","options":[{"value":"high"},{"value":"xhigh"}]}
        ]""")
        val setB = probe.sent.receive()
        assertEquals(JsonPrimitive("model-b"), setB["params"]!!.jsonObject["value"])
        probe.response(setB, """{"configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"model-b","options":[{"value":"model-a"},{"value":"model-b"}]},
          {"id":"effort","category":"thought_level","type":"select","currentValue":"high","options":[{"value":"high"}]}
        ]}""")
        load.await()
        // Global profile retains model-a and xhigh untouched because only task slot overrode to model-b.
        assertEquals(xhigh, f.saved.value.profileConfigOverrides["p"]?.overrides?.get("effort"))
        assertEquals(modelA, f.saved.value.profileConfigOverrides["p"]?.overrides?.get("model"))
        coVerify(exactly = 0) { f.repo.pruneProfileConfigOverrides(any(), any(), any()) }

        // Following global profile default model aborts turn immediately if profile default model changes mid-turn.
        f.saved.value = f.saved.value.copy(
            globalBookModel = null,
            profileConfigOverrides = mapOf("p" to AcpBookRouteConfig(route, mapOf("model" to modelA)))
        )
        f.messages[7] = listOf(message(2, 7, "user", "hi", 0, 2))
        val turn = async { runCatching { f.runner.run("p", 0, 0, identity(), "ctx", guard(0, 2), 2).toList() } }
        val socket = f.open("active-profile-model", extraResult = ""","configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"model-a","options":[{"value":"model-a"},{"value":"model-b"}]}
        ]""")
        val prompt = socket.sent.receive()
        assertEquals(JsonPrimitive("session/prompt"), prompt["method"])
        f.saved.value = f.saved.value.copy(
            profileConfigOverrides = mapOf("p" to AcpBookRouteConfig(route, mapOf("model" to modelB)))
        )
        assertEquals("resource:${R.string.acp_book_route_changed}", turn.await().exceptionOrNull()?.message)
        assertFalse(socket.isOpen)
    }
}
