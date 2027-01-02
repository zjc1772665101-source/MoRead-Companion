package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.acp.protocol.*
import com.mozhi.reader.ai.acp.transport.*
import com.mozhi.reader.core.acp.*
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
class AcpSessionManagerTest {
    private class Fake : AcpTransport {
        val input = Channel<String>(Channel.UNLIMITED)
        val sent = Channel<JsonObject>(Channel.UNLIMITED)
        override val incomingFrames = input.receiveAsFlow()
        override val events = emptyFlow<AcpTransportEvent>()
        override var isOpen = true
        override var supportsBookLookupV1 = false
        override suspend fun connect() {}
        override suspend fun send(text: String) { sent.send(Json.parseToJsonElement(text).jsonObject) }
        override suspend fun close(code: Int, reason: String) { isOpen = false }
        suspend fun reply(request: JsonObject, result: String = "{}") { input.send("""{"jsonrpc":"2.0","id":${request["id"]},"result":$result}""") }
        suspend fun reject(request: JsonObject, code: Int, message: String) {
            input.send("""{"jsonrpc":"2.0","id":${request["id"]},"error":{"code":$code,"message":"$message"}}""")
        }
        suspend fun permission(session: String, id: Int = 99) { input.send("""{"jsonrpc":"2.0","id":$id,"method":"session/request_permission","params":{"sessionId":"$session","toolCall":{},"options":[]}}""") }
        suspend fun update(session: String, update: String) { input.send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"$session","update":$update}}""") }
    }
    private suspend fun TestScope.manager(fake: Fake, mode: AcpEndpointMode, caps: String, recent: Boolean = false,
        owned: List<AcpReaderSessionMarker> = emptyList()): Pair<AcpSessionManager, Deferred<Unit>> {
        val connection = AcpConnectionConfig("c", "C", "ws://localhost", mode)
        val profile = AcpAgentProfile("p", "c", "P", "a", workingDirectory = " /work ")
        val saved = AcpPersistedState(connections = listOf(connection), profiles = listOf(profile, profile.copy(id = "other")),
            recentSessions = if (recent) listOf(AcpRecentSessionRecord("p", "c", "old")) else emptyList(),
            readerSessions = owned)
        val repo = mockk<AcpRepository>()
        coEvery { repo.load() } returns saved
        coEvery { repo.privateTaskIds(any()) } returns emptySet()
        coEvery { repo.snapshotRoute(any()) } answers { AcpRepository.RouteSnapshot(saved.profiles.first { it.id == firstArg<String>() }, saved.connections.single(), null) }
        every { repo.state } returns MutableStateFlow(saved)
        coEvery { repo.setLastActiveProfileId(any()) } just Runs
        coEvery { repo.recordRecentSession(any()) } just Runs
        val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk())
        manager.transportFactory = { _, _ -> fake }
        val start = async { manager.selectProfile("p") }
        val init = fake.sent.receive()
        fake.reply(init, """{"protocolVersion":1,"agentCapabilities":$caps}""")
        return manager to start
    }

    @Test fun connectionTestSeparatesHandshakeReadyAuthAndBookLookup() = runTest {
        val connection = AcpConnectionConfig("c", "C", "wss://example.test/agent", AcpEndpointMode.DIRECT_WEBSOCKET)
        val profile = AcpAgentProfile("p", "c", "P", "a", workingDirectory = "/work")
        val repo = mockk<AcpRepository>()
        coEvery { repo.snapshotRoute("p") } returns AcpRepository.RouteSnapshot(profile, connection, null)
        val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk())
        for ((error, lookup) in listOf(null to true, -32000 to false, -32603 to true)) {
            val fake = Fake().apply { supportsBookLookupV1 = lookup }
            manager.transportFactory = { _, _ -> fake }
            val test = async { manager.testProfileConnection("p") }
            val init = fake.sent.receive()
            assertEquals(JsonPrimitive("initialize"), init["method"])
            fake.reply(init, """{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}""")
            val session = fake.sent.receive()
            assertEquals(JsonPrimitive("session/new"), session["method"])
            assertEquals(JsonPrimitive("/work"), session["params"]!!.jsonObject["cwd"])
            if (error == null) fake.reply(session, """{"sessionId":"probe"}""")
            else fake.reject(session, error, if (error == -32000) "Authentication required" else "Fixture failure")
            val result = test.await()
            if (error == -32603) {
                assertTrue(result.isFailure)
            } else {
                val report = result.getOrThrow()
                assertEquals(1, report.init.protocolVersion)
                assertTrue(report.init.capabilities.loadSession)
                assertEquals(error == null, report.sessionReady)
                assertEquals(error == -32000, report.authRequired)
                assertEquals(lookup, report.bookLookupSupported)
            }
            assertFalse(fake.isOpen)
            assertTrue(fake.sent.tryReceive().isFailure)
        }
    }

    @Test fun reconnectKeepsScreenDuringRestoreAndAfterFailureWhileDifferentProfileClears() = runTest {
        val fake = Fake()
        val (manager, start) = manager(fake, AcpEndpointMode.BRIDGE, """{"loadSession":true}""", recent = true)
        val load = fake.sent.receive()
        fake.update("old", """{"sessionUpdate":"session_info_update","title":"Visible title"}""")
        fake.update("old", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Visible answer"}}""")
        fake.reply(load)
        start.await()
        val visible = manager.state.value.messages
        assertEquals("Visible answer", visible.single().text)
        assertEquals("Visible title", manager.state.value.sessionTitle)

        val next = Fake()
        manager.transportFactory = { _, _ -> next }
        val reconnect = async { manager.selectProfile("p") }
        val handshake = next.sent.receive()
        assertTrue(manager.state.value.isChangingSession)
        assertEquals(AcpConnectionStatus.CONNECTING, manager.state.value.connectionStatus)
        assertEquals(visible, manager.state.value.messages)
        next.reply(handshake, """{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}""")
        val reconnectLoad = next.sent.receive()
        next.update("old", """{"sessionUpdate":"session_info_update","title":"Uncommitted title"}""")
        next.update("old", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Uncommitted history"}}""")
        runCurrent()
        assertEquals("Visible title", manager.state.value.sessionTitle)
        assertEquals(visible, manager.state.value.messages)
        next.reject(reconnectLoad, -32001, "Expired")
        reconnect.await()
        assertEquals("Visible title", manager.state.value.sessionTitle)
        assertEquals(visible, manager.state.value.messages)
        assertEquals(AcpErrorKind.RESTORE, manager.state.value.errorKind)

        val another = Fake()
        manager.transportFactory = { _, _ -> another }
        val switched = async { manager.selectProfile("other") }
        val otherInit = another.sent.receive()
        assertTrue(manager.state.value.messages.isEmpty())
        assertNull(manager.state.value.sessionTitle)
        another.reply(otherInit, """{"protocolVersion":1}""")
        another.reply(another.sent.receive(), """{"sessionId":"other-session"}""")
        switched.await()
        manager.disconnect()
    }
    @Test fun sessionArgumentsBridgeAndDirect() = runTest {
        for (mode in AcpEndpointMode.entries) {
            val fake = Fake(); val (manager, start) = manager(fake, mode, """{"loadSession":true,"sessionCapabilities":{"resume":{}}}""")
            val new = fake.sent.receive(); assertEquals("session/new", new["method"]!!.jsonPrimitive.content)
            val params = new["params"]!!.jsonObject
            if (mode == AcpEndpointMode.BRIDGE) { assertFalse(params.containsKey("cwd")); assertFalse(params.containsKey("mcpServers")) }
            else { assertEquals("/work", params["cwd"]!!.jsonPrimitive.content); assertEquals(JsonArray(emptyList()), params["mcpServers"]) }
            fake.reply(new, """{"sessionId":"first"}"""); start.await()
            val load = async { manager.openSession("second") }; val frame = fake.sent.receive()
            assertEquals("session/load", frame["method"]!!.jsonPrimitive.content)
            if (mode == AcpEndpointMode.BRIDGE) { assertFalse(frame["params"]!!.jsonObject.containsKey("cwd")); assertFalse(frame["params"]!!.jsonObject.containsKey("mcpServers")) }
            else { assertEquals("/work", frame["params"]!!.jsonObject["cwd"]!!.jsonPrimitive.content); assertEquals(JsonArray(emptyList()), frame["params"]!!.jsonObject["mcpServers"]) }
            fake.reply(frame); load.await(); manager.disconnect()
        }
        for (mode in AcpEndpointMode.entries) {
        val fake = Fake(); val (manager, start) = manager(fake, mode, """{"sessionCapabilities":{"resume":{}}}""")
        val first = fake.sent.receive(); fake.reply(first, """{"sessionId":"first"}"""); start.await()
        val resume = async { manager.openSession("old") }; val frame = fake.sent.receive()
        assertEquals("session/resume", frame["method"]!!.jsonPrimitive.content)
        if (mode == AcpEndpointMode.BRIDGE) { assertFalse(frame["params"]!!.jsonObject.containsKey("cwd")); assertFalse(frame["params"]!!.jsonObject.containsKey("mcpServers")) }
        else { assertEquals("/work", frame["params"]!!.jsonObject["cwd"]!!.jsonPrimitive.content); assertEquals(JsonArray(emptyList()), frame["params"]!!.jsonObject["mcpServers"]) }
        fake.reply(frame); resume.await(); manager.disconnect()
        }
    }
    @Test fun expiredRecentKeepsHandshakeAliveAndCanCreate() = runTest {
        val fake = Fake(); val (manager, start) = manager(fake, AcpEndpointMode.BRIDGE, """{"loadSession":true}""", recent = true)
        val load = fake.sent.receive()
        fake.input.send("""{"jsonrpc":"2.0","id":${load["id"]},"error":{"code":-32001,"message":"Expired"}}""")
        start.await()
        assertEquals(AcpConnectionStatus.CONNECTED, manager.state.value.connectionStatus)
        assertNull(manager.state.value.sessionId)
        val retry = async { manager.createNewSession() }
        val frame = fake.sent.receive(); assertEquals(JsonPrimitive("session/new"), frame["method"])
        fake.reply(frame, """{"sessionId":"fresh"}"""); retry.await(); manager.disconnect()
    }
    @Test fun cancellationSettlesPermissionsAndKeepsCancellationAcrossLateChunks() = runTest {
        val fake = Fake(); val (manager, start) = manager(fake, AcpEndpointMode.BRIDGE, "{}")
        fake.reply(fake.sent.receive(), """{"sessionId":"s"}"""); start.await()
        manager.sendPrompt("hello"); val prompt = fake.sent.receive()
        fake.permission("s", 90); runCurrent()
        manager.cancelActiveTurn(); runCurrent()
        assertTrue(manager.state.value.pendingPermissions.isEmpty())
        val first = listOf(fake.sent.receive(), fake.sent.receive())
        assertTrue(first.any { it["id"] == JsonPrimitive(90) && it["result"]?.jsonObject?.get("outcome")?.jsonObject?.get("outcome") == JsonPrimitive("cancelled") })
        fake.update("s", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"tail"}}""")
        fake.permission("s", 91); runCurrent()
        assertEquals(JsonPrimitive(91), fake.sent.receive()["id"])
        assertEquals(AcpTurnState.CANCELLING, manager.state.value.turnState)
        fake.reply(prompt, """{"stopReason":"cancelled"}"""); runCurrent()
        assertEquals(AcpTurnState.IDLE, manager.state.value.turnState); manager.disconnect()
    }
    @Test fun changingActiveRouteRejectsSendingAndLateNotifications() = runTest {
        val fake = Fake(); val (manager, start) = manager(fake, AcpEndpointMode.BRIDGE, "{}")
        fake.reply(fake.sent.receive(), """{"sessionId":"s"}"""); start.await()
        manager.changeRoute(connectionId = "unrelated") {}
        assertTrue(fake.isOpen)
        manager.changeRoute(connectionId = "c") { assertFalse(fake.isOpen) }
        fake.update("s", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"stale"}}"""); runCurrent()
        assertNull(manager.state.value.activeProfileId); assertNull(manager.state.value.liveTurn)
        assertTrue(runCatching { manager.sendPrompt("never sent") }.isFailure); assertTrue(fake.sent.tryReceive().isFailure)
    }
    @Test fun cancellationWithoutReplyClosesRouteButLongPromptAloneDoesNot() = runTest {
        val fake = Fake(); val (manager, start) = manager(fake, AcpEndpointMode.BRIDGE, "{}")
        fake.reply(fake.sent.receive(), """{"sessionId":"s"}"""); start.await()
        manager.sendPrompt("long"); fake.sent.receive(); advanceTimeBy(90_000); runCurrent()
        assertEquals(AcpTurnState.STREAMING, manager.state.value.turnState)
        manager.cancelActiveTurn(); fake.sent.receive(); advanceTimeBy(10_001); runCurrent()
        assertEquals(AcpConnectionStatus.DISCONNECTED, manager.state.value.connectionStatus)
        assertNull(manager.state.value.sessionId); assertFalse(fake.isOpen)
    }
    @Test fun cancellingHandshakeDoesNotPreventOpeningTheSameProfileAgain() = runTest {
        val saved = AcpPersistedState(connections = listOf(AcpConnectionConfig("c", "C", "wss://example.test")),
            profiles = listOf(AcpAgentProfile("p", "c", "Reader", "a")))
        val repo = mockk<AcpRepository>(relaxed = true)
        coEvery { repo.load() } returns saved
        coEvery { repo.privateTaskIds(any()) } returns emptySet()
        coEvery { repo.snapshotRoute(any()) } answers { AcpRepository.RouteSnapshot(saved.profiles.first { it.id == firstArg<String>() }, saved.connections.single(), null) }
        every { repo.state } returns MutableStateFlow(saved)
        val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk())
        val first = Fake(); manager.transportFactory = { _, _ -> first }
        val leaving = launch { manager.selectProfile("p") }
        assertEquals(JsonPrimitive("initialize"), first.sent.receive()["method"])
        leaving.cancelAndJoin()
        assertFalse(first.isOpen); assertNull(manager.state.value.activeProfileId)
        assertEquals(AcpConnectionStatus.DISCONNECTED, manager.state.value.connectionStatus)
        val second = Fake(); manager.transportFactory = { _, _ -> second }
        val reopen = launch { manager.selectProfile("p") }
        second.reply(second.sent.receive(), """{"protocolVersion":1}""")
        second.reply(second.sent.receive(), """{"sessionId":"new"}"""); reopen.join()
        assertEquals("new", manager.state.value.sessionId); manager.disconnect()
    }
    @Test fun unsupportedRestoreStillAllowsNewSession() = runTest {
        val fake = Fake(); val (manager, start) = manager(fake, AcpEndpointMode.BRIDGE, "{}", recent = true)
        start.await(); assertNull(manager.state.value.sessionId); assertNotNull(manager.state.value.replayNotice)
        val create = async { manager.createNewSession() }; val frame = fake.sent.receive(); fake.reply(frame, """{"sessionId":"new"}"""); create.await()
        assertEquals("new", manager.state.value.sessionId); assertNull(manager.state.value.replayNotice); manager.disconnect()
    }
    @Test fun switchingCancelsPermissionsBlocksPromptAndIgnoresLateConfig() = runTest {
        val fake = Fake(); val (manager, start) = manager(fake, AcpEndpointMode.BRIDGE, """{"loadSession":true}""")
        val first = fake.sent.receive(); fake.reply(first, """{"sessionId":"one","modes":{"currentModeId":"ask","availableModes":[{"id":"ask","name":"Ask"},{"id":"late","name":"Late"},{"id":"edit","name":"Edit"}]}}"""); start.await()
        val option = manager.state.value.configOptions.single()
        val config = async { manager.updateConfigOption(option, "late") }; val configFrame = fake.sent.receive()
        fake.permission("one"); runCurrent(); assertEquals(1, manager.state.value.pendingPermissions.size)
        val load = async { manager.openSession("two") }
        val cancelled = fake.sent.receive(); assertEquals("cancelled", cancelled["result"]!!.jsonObject["outcome"]!!.jsonObject["outcome"]!!.jsonPrimitive.content)
        val loadFrame = fake.sent.receive(); assertTrue(manager.state.value.isLoadingHistory)
        assertTrue(runCatching { manager.sendPrompt("blocked") }.isFailure)
        fake.permission("one", 100); runCurrent(); val stale = fake.sent.receive(); assertEquals("cancelled", stale["result"]!!.jsonObject["outcome"]!!.jsonObject["outcome"]!!.jsonPrimitive.content)
        fake.reply(loadFrame, """{"modes":{"currentModeId":"new","availableModes":[]}}"""); load.await()
        fake.reply(configFrame, """{"modes":{"currentModeId":"late","availableModes":[]}}"""); config.await()
        assertEquals("new", manager.state.value.configOptions.single().currentValue)
        fake.permission("two", 101); runCurrent(); val create = async { manager.createNewSession() }
        val cancelled2 = fake.sent.receive(); assertEquals(JsonPrimitive(101), cancelled2["id"])
        val newFrame = fake.sent.receive(); fake.reply(newFrame, """{"sessionId":"three"}"""); create.await(); manager.disconnect()
    }
    @Test fun legacyEmptyResponseUpdatesAndNotificationOverrides() = runTest {
        val fake = Fake(); val (manager, start) = manager(fake, AcpEndpointMode.BRIDGE, "{}")
        val first = fake.sent.receive(); fake.reply(first, """{"sessionId":"one","modes":{"currentModeId":"ask","availableModes":[{"id":"ask","name":"Ask"},{"id":"late","name":"Late"},{"id":"edit","name":"Edit"}]}}"""); start.await()
        val change = async { manager.updateConfigOption(manager.state.value.configOptions.single(), "edit") }
        fake.reply(fake.sent.receive()); change.await(); assertEquals("edit", manager.state.value.configOptions.single().currentValue)
        fake.update("one", """{"sessionUpdate":"current_mode_update","currentModeId":"ask"}"""); runCurrent()
        assertEquals("ask", manager.state.value.configOptions.single().currentValue); manager.disconnect()
    }
    @Test fun duplicateNewSessionDoesNotQueueAndFailedCreationSettlesOldTurn() = runTest {
        val fake = Fake(); val (manager, start) = manager(fake, AcpEndpointMode.BRIDGE, "{}")
        fake.reply(fake.sent.receive(), """{"sessionId":"old"}"""); start.await()
        manager.sendPrompt("old question"); fake.sent.receive()
        fake.update("old", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"partial"}}"""); runCurrent()
        val create = async { runCatching { manager.createNewSession() } }
        assertEquals(JsonPrimitive("session/cancel"), fake.sent.receive()["method"])
        val first = fake.sent.receive(); assertEquals(JsonPrimitive("session/new"), first["method"])
        assertTrue(manager.state.value.isChangingSession)
        assertNull(manager.state.value.liveTurn)
        assertEquals(AcpTurnState.IDLE, manager.state.value.turnState)
        val duplicate = launch { manager.createNewSession() }; runCurrent()
        assertTrue(duplicate.isCompleted)
        assertTrue(fake.sent.tryReceive().isFailure)
        fake.input.send("""{"jsonrpc":"2.0","id":${first["id"]},"error":{"code":-32001,"message":"Unavailable"}}""")
        assertTrue(create.await().isFailure)
        assertFalse(manager.state.value.isChangingSession)
        assertNull(manager.state.value.sessionId)
        assertNotNull(manager.state.value.errorMessage)
        val retry = async { manager.createNewSession() }
        fake.reply(fake.sent.receive(), """{"sessionId":"fresh"}"""); retry.await()
        assertEquals("fresh", manager.state.value.sessionId)
        manager.openSession("fresh")
        assertTrue(fake.sent.tryReceive().isFailure)
        manager.disconnect()
    }

    @Test fun remoteHistoryRefreshAndPaginationSingleFlightWithUniqueIds() = runTest {
        val fake = Fake(); val (manager, start) = manager(fake, AcpEndpointMode.BRIDGE,
            """{"loadSession":true,"sessionCapabilities":{"list":{}}}""")
        fake.reply(fake.sent.receive(), """{"sessionId":"s"}"""); start.await()
        val refresh = async { manager.refreshRemoteSessions() }
        val frame = fake.sent.receive(); assertTrue(manager.state.value.isRefreshingSessions)
        manager.refreshRemoteSessions()
        assertTrue(fake.sent.tryReceive().isFailure)
        fake.reply(frame, """{"sessions":[{"sessionId":"one"},{"sessionId":"one"},{"sessionId":"two"}],"nextCursor":"next"}""")
        refresh.await()
        assertEquals(listOf("one","two"), manager.state.value.remoteSessions.map { it.sessionId })
        val more = async { manager.refreshRemoteSessions(true) }
        val page = fake.sent.receive(); assertEquals(JsonPrimitive("next"), page["params"]!!.jsonObject["cursor"])
        manager.refreshRemoteSessions()
        fake.reply(page, """{"sessions":[{"sessionId":"two"},{"sessionId":"three"},{"sessionId":"three"}]}""")
        more.await()
        assertEquals(listOf("one","two","three"), manager.state.value.remoteSessions.map { it.sessionId })
        assertFalse(manager.state.value.isRefreshingSessions)
        manager.refreshRemoteSessions(true)
        assertTrue(fake.sent.tryReceive().isFailure)
        manager.disconnect()
    }

    @Test fun libraryOwnedSessionsCannotBeListedOrOpenedInFreeChat() = runTest {
        val fake = Fake()
        val marker = AcpReaderSessionMarker("p", "c", 0, 0, "library-session", ACP_LIBRARY_SESSION_BOOK_ID)
        val (manager, start) = manager(fake, AcpEndpointMode.BRIDGE,
            """{"loadSession":true,"sessionCapabilities":{"list":{}}}""", owned = listOf(marker))
        fake.reply(fake.sent.receive(), """{"sessionId":"free"}""")
        start.await()
        val refresh = async { manager.refreshRemoteSessions() }
        fake.reply(fake.sent.receive(), """{"sessions":[{"sessionId":"library-session"},{"sessionId":"free"}]}""")
        refresh.await()
        assertEquals(listOf("free"), manager.state.value.remoteSessions.map { it.sessionId })
        manager.openSession("library-session")
        assertEquals("free", manager.state.value.sessionId)
        assertEquals(AcpErrorKind.RESTORE, manager.state.value.errorKind)
        assertTrue(fake.sent.tryReceive().isFailure)
        manager.disconnect()
    }

    @Test fun configChangesAreSingleFlightAndHistoryRetainsNotifiedOptions() = runTest {
        val fake = Fake(); val (manager, start) = manager(fake, AcpEndpointMode.BRIDGE, """{"loadSession":true}""")
        val two = """[{"id":"model","currentValue":"a","options":[{"value":"a"},{"value":"b"}]},{"id":"effort","type":"boolean","currentValue":false}]"""
        fake.reply(fake.sent.receive(), """{"sessionId":"one","configOptions":$two}"""); start.await()
        val old = manager.state.value.configOptions
        manager.updateConfigOption(old[0], "unknown")
        assertTrue(fake.sent.tryReceive().isFailure)
        val first = async { manager.updateConfigOption(old[0], "b") }
        val frame = fake.sent.receive()
        manager.updateConfigOption(old[1], "true")
        assertTrue(fake.sent.tryReceive().isFailure)
        fake.reply(frame, """{"configOptions":[{"id":"model","currentValue":"b","options":[{"value":"a"},{"value":"b"}]},{"id":"effort","type":"boolean","currentValue":false}]}""")
        first.await()
        assertEquals("b", manager.state.value.configOptions[0].currentValue)
        val second = async { manager.updateConfigOption(manager.state.value.configOptions[1], "true") }
        fake.reply(fake.sent.receive(), """{"configOptions":[]}""")
        second.await(); assertTrue(manager.state.value.configOptions.isEmpty())
        val load = async { manager.openSession("history") }
        val loading = fake.sent.receive()
        fake.update("history", """{"sessionUpdate":"config_option_update","configOptions":$two}""")
        fake.reply(loading)
        load.await()
        assertEquals(listOf("model","effort"), manager.state.value.configOptions.map { it.id })
        val clear = async { manager.openSession("other") }
        val clearing = fake.sent.receive()
        fake.update("other", """{"sessionUpdate":"config_option_update","configOptions":$two}""")
        fake.reply(clearing, """{"configOptions":[]}""")
        clear.await(); assertTrue(manager.state.value.configOptions.isEmpty())
        manager.disconnect()
    }

    @Test fun authenticationErrorAndBooleanEmptyResponse() = runTest {
        val fake = Fake(); val (manager, start) = manager(fake, AcpEndpointMode.BRIDGE, "{}")
        val first = fake.sent.receive()
        fake.input.send("""{"jsonrpc":"2.0","id":${first["id"]},"error":{"code":-32000,"message":"Authentication required"}}""")
        start.await(); assertEquals(AcpErrorKind.AUTHENTICATION_REQUIRED, manager.state.value.errorKind)
        val secondFake = Fake(); val (second, secondStart) = manager(secondFake, AcpEndpointMode.BRIDGE, "{}")
        val next = secondFake.sent.receive(); secondFake.reply(next, """{"sessionId":"s","configOptions":[{"id":"flag","type":"boolean","currentValue":false}]}"""); secondStart.await()
        val update = async { second.updateConfigOption(second.state.value.configOptions.single(), "true") }
        val frame = secondFake.sent.receive(); assertEquals(JsonPrimitive(true), frame["params"]!!.jsonObject["value"])
        secondFake.reply(frame); update.await(); assertEquals("true", second.state.value.configOptions.single().currentValue)
        secondFake.update("s", """{"sessionUpdate":"config_option_update","configOptions":[{"id":"flag","type":"boolean","currentValue":false}]}"""); runCurrent()
        assertEquals("false", second.state.value.configOptions.single().currentValue); second.disconnect()
    }

    @Test fun configChangesAndSendPromptAreMutuallyExclusiveAndPartialModelsKeepOtherOptions() = runTest {
        val fake = Fake()
        val (manager, start) = manager(fake, AcpEndpointMode.BRIDGE, "{}")
        fake.reply(fake.sent.receive(), """{"sessionId":"one","models":{"currentModelId":"a","availableModels":[{"modelId":"a"},{"modelId":"b"}]},"modes":{"currentModeId":"ask","availableModes":[{"id":"ask","name":"Ask"},{"id":"plan","name":"Plan"}]}}""")
        start.await()

        val modelOpt = manager.state.value.configOptions.first { it.id == "model" }
        val modeOpt = manager.state.value.configOptions.first { it.id == "mode" }
        val update = async { manager.updateConfigOption(modelOpt, "b") }
        val setModelFrame = fake.sent.receive()
        assertEquals(JsonPrimitive("session/set_model"), setModelFrame["method"])
        assertTrue(runCatching { manager.sendPrompt("blocked while changing config") }.isFailure)
        // Empty ACK on LEGACY_MODEL must not fake confirmation
        fake.reply(setModelFrame, "{}")
        update.await()
        assertEquals("a", manager.state.value.configOptions.first { it.id == "model" }.currentValue)
        assertEquals("Could not change configuration", manager.state.value.errorMessage)
        assertTrue(manager.state.value.configOptions.any { it.id == "mode" })

        val confirmed = async { manager.updateConfigOption(modelOpt, "b") }
        val confirmedFrame = fake.sent.receive()
        fake.reply(confirmedFrame, """{"models":{"currentModelId":"b","availableModels":[{"modelId":"a"},{"modelId":"b"}]}}""")
        confirmed.await()
        assertEquals("b", manager.state.value.configOptions.first { it.id == "model" }.currentValue)
        assertEquals("ask", manager.state.value.configOptions.first { it.id == "mode" }.currentValue)
        assertNull(manager.state.value.errorMessage)

        // While streaming, config changes must be blocked
        manager.sendPrompt("hello")
        val prompt = fake.sent.receive()
        manager.updateConfigOption(modeOpt, "plan")
        assertTrue(fake.sent.tryReceive().isFailure)
        fake.reply(prompt, """{"stopReason":"end_turn"}""")
        runCurrent()

        // Modern model config option merges with existing legacy mode and returning {} must not fake confirmation
        fake.update("one", """{"sessionUpdate":"config_option_update","configOptions":[{"id":"model","category":"model","type":"select","currentValue":"m1","options":[{"value":"m1"},{"value":"m2"}]},{"id":"effort","type":"select","currentValue":"low","options":[{"value":"low"},{"value":"high"}]}]}""")
        runCurrent()
        assertEquals("ask", manager.state.value.configOptions.first { it.id == "mode" }.currentValue)
        val modernModel = manager.state.value.configOptions.first { it.id == "model" }
        val modernChange = async { manager.updateConfigOption(modernModel, "m2") }
        val modernFrame = fake.sent.receive()
        fake.reply(modernFrame, "{}")
        modernChange.await()
        assertEquals("m1", manager.state.value.configOptions.first { it.id == "model" }.currentValue)
        assertEquals("ask", manager.state.value.configOptions.first { it.id == "mode" }.currentValue)
        assertEquals("Could not change configuration", manager.state.value.errorMessage)

        // Critical effort option empty ACK must also fail instead of succeeding silently, then clear on confirm
        manager.clearError()
        assertNull(manager.state.value.errorMessage)
        val effortOpt = manager.state.value.configOptions.first { it.id == "effort" }
        val effortFail = async { manager.updateConfigOption(effortOpt, "high") }
        fake.reply(fake.sent.receive(), "{}")
        effortFail.await()
        assertEquals("low", manager.state.value.configOptions.first { it.id == "effort" }.currentValue)
        assertEquals("Could not change configuration", manager.state.value.errorMessage)
        val effortOk = async { manager.updateConfigOption(effortOpt, "high") }
        fake.reply(fake.sent.receive(), """{"configOptions":[{"id":"model","category":"model","type":"select","currentValue":"m1","options":[{"value":"m1"},{"value":"m2"}]},{"id":"effort","type":"select","currentValue":"high","options":[{"value":"low"},{"value":"high"}]}]}""")
        effortOk.await()
        assertEquals("high", manager.state.value.configOptions.first { it.id == "effort" }.currentValue)
        assertNull(manager.state.value.errorMessage)
        manager.disconnect()
    }

    @Test fun resumeOnlyAgentKeepsExistingMessagesAndTitleWhenReconnectReplaysNothing() = runTest {
        val fake = Fake()
        val (manager, start) = manager(fake, AcpEndpointMode.BRIDGE, """{"sessionCapabilities":{"resume":{}}}""", recent = true)
        val resumeFirst = fake.sent.receive()
        assertEquals(JsonPrimitive("session/resume"), resumeFirst["method"])
        fake.reply(resumeFirst)
        start.await()

        manager.sendPrompt("Keep this prompt")
        val prompt = fake.sent.receive()
        fake.update("old", """{"sessionUpdate":"session_info_update","title":"Keep this title"}""")
        fake.update("old", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Keep this answer"}}""")
        fake.reply(prompt, """{"stopReason":"end_turn"}""")
        runCurrent()
        val beforeMessages = manager.state.value.messages
        assertEquals("Keep this title", manager.state.value.sessionTitle)
        assertEquals(2, beforeMessages.size)

        val next = Fake()
        manager.transportFactory = { _, _ -> next }
        val reconnect = async { manager.selectProfile("p") }
        next.reply(next.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":{"resume":{}}}}""")
        val resumeAgain = next.sent.receive()
        assertEquals(JsonPrimitive("session/resume"), resumeAgain["method"])
        next.reply(resumeAgain, "{}")
        reconnect.await()

        assertEquals("Keep this title", manager.state.value.sessionTitle)
        assertEquals(beforeMessages, manager.state.value.messages)

        val titleOnly = Fake()
        manager.transportFactory = { _, _ -> titleOnly }
        val reconnectTitle = async { manager.selectProfile("p") }
        titleOnly.reply(titleOnly.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":{"resume":{}}}}""")
        val resumeTitle = titleOnly.sent.receive()
        titleOnly.update("old", """{"sessionUpdate":"session_info_update","title":"Updated remote title"}""")
        titleOnly.reply(resumeTitle, "{}")
        reconnectTitle.await()
        assertEquals("Updated remote title", manager.state.value.sessionTitle)
        assertEquals(beforeMessages, manager.state.value.messages)
        manager.disconnect()
    }

    @Test fun restoredPrivateBookSessionsCannotBeListedOrOpenedInFreeChat() = runTest {
        val connection = AcpConnectionConfig("c", "C", "ws://localhost", AcpEndpointMode.BRIDGE)
        val profile = AcpAgentProfile("p", "c", "P", "a")
        val saved = AcpPersistedState(connections = listOf(connection), profiles = listOf(profile))
        val repo = mockk<AcpRepository>()
        coEvery { repo.load() } returns saved
        coEvery { repo.privateTaskIds(any()) } answers {
            firstArg<List<String>>().filter { it == "restored-book-session" }.toSet()
        }
        coEvery { repo.snapshotRoute("p") } returns AcpRepository.RouteSnapshot(profile, connection, null)
        every { repo.state } returns MutableStateFlow(saved)
        coEvery { repo.setLastActiveProfileId(any()) } just Runs
        coEvery { repo.recordRecentSession(any()) } just Runs
        val fake = Fake()
        val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk())
        manager.transportFactory = { _, _ -> fake }
        val start = async { manager.selectProfile("p") }
        fake.reply(fake.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{"loadSession":true,"sessionCapabilities":{"list":{}}}}""")
        fake.reply(fake.sent.receive(), """{"sessionId":"free"}""")
        start.await()

        val refresh = async { manager.refreshRemoteSessions() }
        fake.reply(fake.sent.receive(), """{"sessions":[{"sessionId":"restored-book-session"},{"sessionId":"free"}]}""")
        refresh.await()
        assertEquals(listOf("free"), manager.state.value.remoteSessions.map { it.sessionId })

        manager.openSession("restored-book-session")
        assertEquals("free", manager.state.value.sessionId)
        assertEquals(AcpErrorKind.RESTORE, manager.state.value.errorKind)
        assertTrue(fake.sent.tryReceive().isFailure)
        manager.disconnect()
    }
}
