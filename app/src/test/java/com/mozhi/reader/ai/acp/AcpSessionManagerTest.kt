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
        coEvery { repo.setProfileConfigOverride(any(), any()) } just Runs
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns emptyList()
        coEvery { masks.activeMask() } returns null
        val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks)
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
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns emptyList()
        coEvery { masks.activeMask() } returns null
        val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks)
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
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns emptyList()
        coEvery { masks.activeMask() } returns null
        val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks)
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
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns emptyList()
        coEvery { masks.activeMask() } returns null
        val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks)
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

    @Test fun profileDefaultsPersistSyncOnNewSessionProbePrivatelyAndFreeChatInjectsWithoutPollutingHistory() = runTest {
        val connection = AcpConnectionConfig("c", "C", "wss://example.test", AcpEndpointMode.BRIDGE)
        val profile = AcpAgentProfile("p", "c", "P", "agent")
        val route = AcpBookRouteKey("p", "c", 0, 0)
        val saved = MutableStateFlow(AcpPersistedState(connections = listOf(connection), profiles = listOf(profile)))
        val repo = mockk<AcpRepository>()
        val markedTasks = mutableListOf<String>()
        every { repo.state } returns saved
        coEvery { repo.load() } answers { saved.value }
        coEvery { repo.privateTaskIds(any()) } returns emptySet()
        coEvery { repo.snapshotRoute("p") } answers { AcpRepository.RouteSnapshot(profile, connection, null) }
        coEvery { repo.setLastActiveProfileId(any()) } just Runs
        coEvery { repo.recordRecentSession(any()) } just Runs
        coEvery { repo.markTaskSession(route, any()) } answers { markedTasks += secondArg<String>() }
        coEvery { repo.setProfileConfigOverride(route, any()) } answers {
            val override = secondArg<AcpBookConfigOverride>()
            val existing = saved.value.profileConfigOverrides["p"]?.overrides.orEmpty()
            saved.value = saved.value.copy(profileConfigOverrides = mapOf("p" to AcpBookRouteConfig(route, existing + (override.optionId to override))))
        }
        coEvery { repo.clearProfileConfigOverrides(route) } answers {
            saved.value = saved.value.copy(profileConfigOverrides = saved.value.profileConfigOverrides - "p")
        }
        coEvery { repo.updateFreeChatContextOptions(any(), any()) } answers {
            val presetsFlag = firstArg<Boolean?>()
            val maskFlag = secondArg<Boolean?>()
            saved.value = saved.value.copy(
                freeChatInjectPresets = presetsFlag ?: saved.value.freeChatInjectPresets,
                freeChatInjectMask = maskFlag ?: saved.value.freeChatInjectMask
            )
        }
        coEvery { repo.setFreeChatContextOptions(any(), any()) } answers {
            saved.value = saved.value.copy(freeChatInjectPresets = firstArg(), freeChatInjectMask = secondArg())
        }
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns listOf(
            com.mozhi.reader.core.datastore.GlobalPromptPreset(
                "g1", "Style", "FREE_CHAT_PRESET", true,
                com.mozhi.reader.core.datastore.GlobalPromptInjectionPosition.BEFORE_LAST_USER
            )
        )
        coEvery { masks.activeMask() } returns com.mozhi.reader.core.datastore.UserMask(9L, "Voyager", "Likes maps")

        val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks)
        val optionsJson = """[{"id":"model","category":"model","type":"select","currentValue":"m1","options":[{"value":"m1","name":"M1"},{"value":"m2","name":"M2"}]}]"""

        // 1. Settings probe marks task session privately and sends no prompt.
        val probeFake = Fake()
        manager.transportFactory = { _, _ -> probeFake }
        val probeJob = async { manager.loadProfileConfig("p") }
        probeFake.reply(probeFake.sent.receive(), """{"protocolVersion":1}""")
        probeFake.reply(probeFake.sent.receive(), """{"sessionId":"probe-priv","configOptions":$optionsJson}""")
        probeJob.await()
        assertFalse(probeFake.isOpen)
        assertTrue(probeFake.sent.tryReceive().isFailure)
        assertEquals(listOf("probe-priv"), markedTasks)
        manager.updateProfileConfig("p", manager.profileConfig.value!!.options.single(), "m2")
        assertEquals("m2", saved.value.profileConfigOverrides["p"]?.overrides?.get("model")?.value)

        // 2. Opening a new free-chat session automatically applies profile defaults.
        val chatFake = Fake()
        manager.transportFactory = { _, _ -> chatFake }
        val start = async { manager.selectProfile("p") }
        chatFake.reply(chatFake.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}""")
        chatFake.reply(chatFake.sent.receive(), """{"sessionId":"chat-1","configOptions":$optionsJson}""")
        val setReq = chatFake.sent.receive()
        assertEquals(JsonPrimitive("session/set_config_option"), setReq["method"])
        assertEquals(JsonPrimitive("m2"), setReq["params"]!!.jsonObject["value"])
        chatFake.reply(setReq, """{"configOptions":[{"id":"model","category":"model","type":"select","currentValue":"m2","options":[{"value":"m1","name":"M1"},{"value":"m2","name":"M2"}]}]}""")
        start.await()

        // 3. Rapid single-field toggles serialize cleanly without stale snapshot overwrite.
        manager.updateFreeChatContextOptions(injectPresets = true)
        manager.updateFreeChatContextOptions(injectMask = true)
        val promptJob = manager.sendPrompt("Original question")
        val promptFrame = chatFake.sent.receive()
        val wireText = promptFrame["params"]!!.jsonObject["prompt"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
        assertTrue(wireText.contains("Voyager"))
        assertTrue(wireText.contains("FREE_CHAT_PRESET"))
        assertTrue(wireText.contains("Original question"))
        assertEquals("Original question", manager.state.value.messages.single().text)
        chatFake.reply(promptFrame, """{"stopReason":"end_turn"}""")
        promptJob.join()

        // 4. Closing mask right before send waits for write and excludes mask from wire prompt.
        manager.updateFreeChatContextOptions(injectMask = false)
        val secondJob = manager.sendPrompt("No mask now")
        val secondFrame = chatFake.sent.receive()
        val secondWire = secondFrame["params"]!!.jsonObject["prompt"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
        assertFalse(secondWire.contains("Voyager"))
        assertTrue(secondWire.contains("FREE_CHAT_PRESET"))
        assertTrue(secondWire.contains("No mask now"))
        chatFake.reply(secondFrame, """{"stopReason":"end_turn"}""")
        secondJob.join()

        // 5. History replay strips injected mask/preset markers from user bubbles.
        val loadJob = async { manager.openSession("replayed") }
        val loadFrame = chatFake.sent.receive()
        chatFake.update("replayed", buildJsonObject {
            put("sessionUpdate", "user_message_chunk")
            put("content", buildJsonObject { put("type", "text"); put("text", wireText) })
        }.toString())
        chatFake.reply(loadFrame, """{"configOptions":[{"id":"model","category":"model","type":"select","currentValue":"m2","options":[{"value":"m1","name":"M1"},{"value":"m2","name":"M2"}]}]}""")
        loadJob.await()
        assertEquals("Original question", manager.state.value.messages.single().text)

        // 6. Resetting profile defaults restores idle free-chat session even if dialog closes during probe.
        val resetProbe = Fake()
        manager.transportFactory = { _, _ -> resetProbe }
        val resetJob = async { manager.resetProfileConfig("p") }
        resetProbe.reply(resetProbe.sent.receive(), """{"protocolVersion":1}""")
        val resetNew = resetProbe.sent.receive()
        manager.dismissProfileConfig()
        assertNull(manager.profileConfig.value)
        resetProbe.reply(resetNew, """{"sessionId":"probe-reset","configOptions":$optionsJson}""")
        val syncBack = chatFake.sent.receive()
        assertEquals(JsonPrimitive("m1"), syncBack["params"]!!.jsonObject["value"])
        chatFake.reply(syncBack, """{"configOptions":$optionsJson}""")
        resetJob.await()
        assertEquals("m1", manager.state.value.configOptions.single().currentValue)
        assertTrue(saved.value.profileConfigOverrides.isEmpty())

        // 7. Adjacent wrapped user chunks in history replay strip both wrappers cleanly.
        val multiLoad = async { manager.openSession("multi-user") }
        val multiFrame = chatFake.sent.receive()
        val firstWire = "$FREE_CHAT_USER_START\nFirst question\n$FREE_CHAT_USER_END"
        val secondMultiWire = "【用户面具】Voyager\n\n$FREE_CHAT_USER_START\nSecond question\n$FREE_CHAT_USER_END"
        chatFake.update("multi-user", buildJsonObject {
            put("sessionUpdate", "user_message_chunk")
            put("content", buildJsonObject { put("type", "text"); put("text", firstWire) })
        }.toString())
        chatFake.update("multi-user", buildJsonObject {
            put("sessionUpdate", "user_message_chunk")
            put("content", buildJsonObject { put("type", "text"); put("text", "\n$secondMultiWire") })
        }.toString())
        chatFake.reply(multiFrame, """{"configOptions":$optionsJson}""")
        multiLoad.await()
        assertEquals("First question\n\nSecond question", manager.state.value.messages.single().text)

        // 8. Cancelling during pre-dispatch preparation settles locally without cancel -> prompt race.
        val gate = CompletableDeferred<Unit>()
        coEvery { repo.updateFreeChatContextOptions(any(), any()) } coAnswers {
            gate.await()
            saved.value = saved.value.copy(freeChatInjectMask = secondArg<Boolean?>() ?: saved.value.freeChatInjectMask)
        }
        manager.updateFreeChatContextOptions(injectMask = false)
        val blockedPrompt = manager.sendPrompt("Should not be sent")
        manager.cancelActiveTurn()
        assertEquals(AcpTurnState.IDLE, manager.state.value.turnState)
        gate.complete(Unit)
        blockedPrompt.join()
        assertTrue(chatFake.sent.tryReceive().isFailure)

        // 9. Persistence failure when disabling mask fails closed with visible error and sends no prompt.
        coEvery { repo.updateFreeChatContextOptions(any(), any()) } throws IllegalStateException("disk full")
        assertFalse(manager.updateFreeChatContextOptions(injectMask = false).await())
        assertEquals("Could not change configuration", manager.state.value.errorMessage)
        val failClosedJob = manager.sendPrompt("Must abort")
        failClosedJob.join()
        assertEquals(AcpTurnState.IDLE, manager.state.value.turnState)
        assertTrue(chatFake.sent.tryReceive().isFailure)
        manager.disconnect()
    }

    @Test fun promptFailuresAreIsolatedWithoutUncaughtCoroutineException() = runBlocking {
        val uncaught = java.util.Collections.synchronizedList(mutableListOf<Throwable>())
        val handler = CoroutineExceptionHandler { _, error -> uncaught += error }
        val appScope = CoroutineScope(SupervisorJob() + Dispatchers.Default + handler)
        try {
            val connection = AcpConnectionConfig("c", "C", "ws://localhost", AcpEndpointMode.DIRECT_WEBSOCKET)
            val profile = AcpAgentProfile("p", "c", "P", "a", workingDirectory = "/work")
            val saved = AcpPersistedState(connections = listOf(connection), profiles = listOf(profile))
            val repo = mockk<AcpRepository>()
            coEvery { repo.load() } returns saved
            coEvery { repo.privateTaskIds(any()) } returns emptySet()
            coEvery { repo.snapshotRoute(any()) } returns AcpRepository.RouteSnapshot(profile, connection, null)
            every { repo.state } returns MutableStateFlow(saved)
            coEvery { repo.setLastActiveProfileId(any()) } just Runs
            coEvery { repo.recordRecentSession(any()) } just Runs
            coEvery { repo.setProfileConfigOverride(any(), any()) } just Runs
            val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
            val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
            coEvery { presets.current() } returns emptyList()
            coEvery { masks.activeMask() } returns null

            // Case 1: RPC rejection on session/prompt.
            val rpcFake = Fake()
            val manager = AcpSessionManager(appScope, OkHttpClient(), repo, mockk(), presets, masks)
            manager.transportFactory = { _, _ -> rpcFake }
            val start = async { manager.selectProfile("p") }
            rpcFake.reply(rpcFake.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{}}""")
            rpcFake.reply(rpcFake.sent.receive(), """{"sessionId":"s-err"}""")
            start.await()
            val rpcJob = manager.sendPrompt("Trigger rpc error")
            rpcFake.reject(rpcFake.sent.receive(), -32603, "boom")
            withTimeout(5_000) { rpcJob.join() }
            assertEquals(AcpTurnState.INTERRUPTED, manager.state.value.turnState)
            assertEquals("Prompt interrupted", manager.state.value.errorMessage)
            manager.disconnect()

            // Case 2: send() throws synchronously during prompt dispatch.
            val throwingFake = object : AcpTransport {
                val input = Channel<String>(Channel.UNLIMITED)
                val sent = Channel<JsonObject>(Channel.UNLIMITED)
                override val incomingFrames = input.receiveAsFlow()
                override val events = emptyFlow<AcpTransportEvent>()
                override var isOpen = true
                override var supportsBookLookupV1 = false
                override suspend fun connect() {}
                override suspend fun send(text: String) {
                    val frame = Json.parseToJsonElement(text).jsonObject
                    if (frame["method"]?.jsonPrimitive?.content == "session/prompt") error("socket broken")
                    sent.send(frame)
                }
                override suspend fun close(code: Int, reason: String) { isOpen = false }
            }
            manager.transportFactory = { _, _ -> throwingFake }
            val start2 = async { manager.selectProfile("p", startNewSession = true) }
            withTimeout(5_000) {
                val init2 = throwingFake.sent.receive()
                throwingFake.input.send("""{"jsonrpc":"2.0","id":${init2["id"]},"result":{"protocolVersion":1,"agentCapabilities":{}}}""")
                val new2 = throwingFake.sent.receive()
                throwingFake.input.send("""{"jsonrpc":"2.0","id":${new2["id"]},"result":{"sessionId":"s-throw"}}""")
                start2.await()
            }
            val throwJob = manager.sendPrompt("Trigger send throw")
            withTimeout(5_000) { throwJob.join() }
            assertEquals(AcpTurnState.INTERRUPTED, manager.state.value.turnState)
            assertEquals("Prompt interrupted", manager.state.value.errorMessage)
            manager.disconnect()

            assertTrue("Expected zero uncaught exceptions, got: $uncaught", uncaught.isEmpty())
        } finally {
            appScope.cancel()
        }
    }

    @Test fun failedMaskDisableIsNotClearedByPresetWrite() = runTest {
        val connection = AcpConnectionConfig("c", "C", "ws://localhost", AcpEndpointMode.DIRECT_WEBSOCKET)
        val profile = AcpAgentProfile("p", "c", "P", "a", workingDirectory = "/work")
        val saved = MutableStateFlow(AcpPersistedState(
            connections = listOf(connection),
            profiles = listOf(profile),
            freeChatInjectPresets = false,
            freeChatInjectMask = true
        ))
        val repo = mockk<AcpRepository>()
        coEvery { repo.load() } answers { saved.value }
        coEvery { repo.privateTaskIds(any()) } returns emptySet()
        coEvery { repo.snapshotRoute(any()) } answers { AcpRepository.RouteSnapshot(profile, connection, null) }
        every { repo.state } returns saved
        coEvery { repo.setLastActiveProfileId(any()) } just Runs
        coEvery { repo.recordRecentSession(any()) } just Runs
        coEvery { repo.updateFreeChatContextOptions(any(), any()) } coAnswers {
            val presets = firstArg<Boolean?>()
            val mask = secondArg<Boolean?>()
            if (mask == false) error("mask write failed")
            saved.value = saved.value.copy(
                freeChatInjectPresets = presets ?: saved.value.freeChatInjectPresets,
                freeChatInjectMask = mask ?: saved.value.freeChatInjectMask
            )
            saved.value
        }
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns listOf(com.mozhi.reader.core.datastore.GlobalPromptPreset(id = "g1", name = "G", prompt = "PRESET_BODY", enabled = true))
        coEvery { masks.activeMask() } returns com.mozhi.reader.core.datastore.UserMask(id = 7L, name = "Voyager", description = "traveler")

        val fake = Fake()
        val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks)
        manager.transportFactory = { _, _ -> fake }
        val start = async { manager.selectProfile("p") }
        fake.reply(fake.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{}}""")
        fake.reply(fake.sent.receive(), """{"sessionId":"s-mask"}""")
        start.await()

        assertFalse(manager.updateFreeChatContextOptions(injectMask = false).await())
        assertTrue(manager.updateFreeChatContextOptions(injectPresets = true).await())
        val blocked = manager.sendPrompt("Should stay blocked")
        blocked.join()
        assertEquals(AcpTurnState.IDLE, manager.state.value.turnState)
        assertEquals("Could not change configuration", manager.state.value.errorMessage)
        assertTrue(fake.sent.tryReceive().isFailure)

        coEvery { repo.updateFreeChatContextOptions(any(), any()) } coAnswers {
            saved.value = saved.value.copy(
                freeChatInjectPresets = firstArg<Boolean?>() ?: saved.value.freeChatInjectPresets,
                freeChatInjectMask = secondArg<Boolean?>() ?: saved.value.freeChatInjectMask
            )
            saved.value
        }
        assertTrue(manager.updateFreeChatContextOptions(injectMask = false).await())
        val sentJob = manager.sendPrompt("Safe after retry")
        val promptFrame = fake.sent.receive()
        val wire = promptFrame["params"]!!.jsonObject["prompt"]!!.jsonArray.single().jsonObject["text"]!!.jsonPrimitive.content
        assertFalse(wire.contains("Voyager"))
        assertTrue(wire.contains("PRESET_BODY"))
        assertTrue(wire.contains("Safe after retry"))
        fake.reply(promptFrame, """{"stopReason":"end_turn"}""")
        sentJob.join()
        manager.disconnect()
    }

    @Test fun mixedReplayPreservesPlainMessagesAndStripsWrappedBlocks() {
        val wrapped1 = "$FREE_CHAT_WRAP_START\n【用户面具】Voyager\n\n$FREE_CHAT_USER_START\nWrapped one\n$FREE_CHAT_USER_END\n$FREE_CHAT_WRAP_END"
        val wrapped2 = "$FREE_CHAT_WRAP_START\nPRESET\n\n$FREE_CHAT_USER_START\nWrapped two\n$FREE_CHAT_USER_END\n$FREE_CHAT_WRAP_END"
        val mixed = "Plain before\n$wrapped1\nPlain middle\n$wrapped2\nPlain after"
        assertEquals(
            "Plain before\n\nWrapped one\n\nPlain middle\n\nWrapped two\n\nPlain after",
            stripFreeChatInjection(mixed)
        )
        // Legacy format without outer wrap markers still strips cleanly.
        val legacy = "$FREE_CHAT_USER_START\nLegacy A\n$FREE_CHAT_USER_END\n$FREE_CHAT_USER_START\nLegacy B\n$FREE_CHAT_USER_END"
        assertEquals("Legacy A\n\nLegacy B", stripFreeChatInjection(legacy))
        // Truncated outer wrap marker never leaks mask/preset tail.
        val truncatedWithUser = "Plain head\n$FREE_CHAT_WRAP_START\n【用户面具】SECRET_MASK\n$FREE_CHAT_USER_START\nRecovered user\n$FREE_CHAT_USER_END\nPRESET_TAIL"
        assertEquals("Plain head\n\nRecovered user", stripFreeChatInjection(truncatedWithUser))
        val truncatedBeforeUser = "Plain head\n$FREE_CHAT_WRAP_START\nSECRET_PRESET_AND_MASK_CUT"
        assertEquals("Plain head", stripFreeChatInjection(truncatedBeforeUser))
        val pureTruncated = "$FREE_CHAT_WRAP_START\nSECRET_ONLY_CUT"
        assertEquals("", stripFreeChatInjection(pureTruncated))
        // Closed outer wrap with missing or corrupted inner user markers never leaks injection payload.
        val closedMissingInner = "Plain before\n$FREE_CHAT_WRAP_START\n【用户面具】SECRET_MASK\nPRESET_ONLY\n$FREE_CHAT_WRAP_END\nPlain after"
        assertEquals("Plain before\n\nPlain after", stripFreeChatInjection(closedMissingInner))
        val pureClosedCorrupted = "$FREE_CHAT_WRAP_START\n【用户面具】SECRET_MASK\n$FREE_CHAT_USER_START\nUNCLOSED_USER\n$FREE_CHAT_WRAP_END"
        assertEquals("", stripFreeChatInjection(pureClosedCorrupted))
    }

    @Test fun liveUserMessageChunkEchoIsIgnored() = runTest {
        val fake = Fake()
        val (manager, start) = manager(fake, AcpEndpointMode.DIRECT_WEBSOCKET, "{}")
        fake.reply(fake.sent.receive(), """{"sessionId":"s-echo"}""")
        start.await()

        val job = manager.sendPrompt("Original question")
        val promptFrame = fake.sent.receive()
        fake.update("s-echo", """{"sessionUpdate":"user_message_chunk","content":{"type":"text","text":"${FREE_CHAT_WRAP_START}\n【用户面具】SECRET\n"}}""")
        fake.update("s-echo", """{"sessionUpdate":"user_message_chunk","content":{"type":"text","text":"PRESET\n${FREE_CHAT_WRAP_END}"}}""")
        fake.update("s-echo", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"Clean reply"}}""")
        fake.reply(promptFrame, """{"stopReason":"end_turn"}""")
        job.join()

        val texts = manager.state.value.messages.map { it.text }
        assertEquals(listOf("Original question", "Clean reply"), texts)
        assertTrue(texts.none { it.contains("SECRET") || it.contains("PRESET") })
        manager.disconnect()
    }

    @Test fun syncIdleDefaultsAbortsWhenSessionSwitchesMidLoop() = runTest {
        val connection = AcpConnectionConfig("c", "C", "ws://localhost", AcpEndpointMode.DIRECT_WEBSOCKET)
        val profileA = AcpAgentProfile("pA", "c", "A", "a", workingDirectory = "/work")
        val profileB = AcpAgentProfile("pB", "c", "B", "b", workingDirectory = "/work")
        val saved = MutableStateFlow(AcpPersistedState(connections = listOf(connection), profiles = listOf(profileA, profileB)))
        val repo = mockk<AcpRepository>()
        coEvery { repo.load() } answers { saved.value }
        coEvery { repo.privateTaskIds(any()) } returns emptySet()
        coEvery { repo.snapshotRoute(any()) } answers {
            val id = firstArg<String>()
            AcpRepository.RouteSnapshot(saved.value.profiles.first { it.id == id }, connection, null)
        }
        every { repo.state } returns saved
        coEvery { repo.setLastActiveProfileId(any()) } just Runs
        coEvery { repo.recordRecentSession(any()) } just Runs
        coEvery { repo.setProfileConfigOverride(any(), any()) } just Runs
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns emptyList()
        coEvery { masks.activeMask() } returns null

        val fakeA = Fake()
        val fakeB = Fake()
        val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks)
        manager.transportFactory = { p, _ -> if (p.id == "pA") fakeA else fakeB }
        val optionsA = """[{"id":"model","category":"model","type":"select","currentValue":"m2","options":[{"value":"m1","name":"M1"},{"value":"m2","name":"M2"}]},{"id":"mode","category":"mode","type":"select","currentValue":"ask","options":[{"value":"ask","name":"Ask"},{"value":"auto","name":"Auto"}]}]"""
        val startA = async { manager.selectProfile("pA") }
        fakeA.reply(fakeA.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{}}""")
        fakeA.reply(fakeA.sent.receive(), """{"sessionId":"sA","configOptions":$optionsA}""")
        startA.await()

        val defaults = listOf(
            AcpConfigOption("model", "Model", category = "model", currentValue = "m1", choices = listOf(AcpConfigOptionChoice("m1", "M1"), AcpConfigOptionChoice("m2", "M2"))),
            AcpConfigOption("mode", "Mode", category = "mode", currentValue = "auto", choices = listOf(AcpConfigOptionChoice("ask", "Ask"), AcpConfigOptionChoice("auto", "Auto")))
        )
        val syncJob = async { manager.syncIdleSessionToProfileDefaults(AcpBookRouteKey("pA", "c", 0L, 0L), defaults) }
        val firstSet = fakeA.sent.receive()
        assertEquals("model", firstSet["params"]!!.jsonObject["configId"]!!.jsonPrimitive.content)

        // Switch to profile B before first option ACK returns.
        val startB = async { manager.selectProfile("pB") }
        fakeB.reply(fakeB.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{}}""")
        fakeB.reply(fakeB.sent.receive(), """{"sessionId":"sB","configOptions":$optionsA}""")
        startB.await()
        fakeA.reply(firstSet, """{"configOptions":$optionsA}""")
        syncJob.await()

        assertTrue("Profile B session must never receive profile A's default options", fakeB.sent.tryReceive().isFailure)
        assertEquals("ask", manager.state.value.configOptions.first { it.id == "mode" }.currentValue)
        manager.disconnect()
    }

    @Test fun newSessionDefaultsKeepModelConfirmedByNotificationOnEmptyAck() = runTest {
        val connection = AcpConnectionConfig("c", "C", "ws://localhost", AcpEndpointMode.DIRECT_WEBSOCKET)
        val profile = AcpAgentProfile("p", "c", "P", "a", workingDirectory = "/work")
        val route = AcpBookRouteKey("p", "c", 0L, 0L)
        val override = AcpBookConfigOverride("model", "m2", category = "model", displayValue = "M2", optionName = "Model")
        val saved = MutableStateFlow(AcpPersistedState(
            connections = listOf(connection),
            profiles = listOf(profile),
            profileConfigOverrides = mapOf("p" to AcpBookRouteConfig(route, mapOf("model" to override)))
        ))
        val repo = mockk<AcpRepository>()
        coEvery { repo.load() } answers { saved.value }
        coEvery { repo.privateTaskIds(any()) } returns emptySet()
        coEvery { repo.snapshotRoute(any()) } returns AcpRepository.RouteSnapshot(profile, connection, null)
        every { repo.state } returns saved
        coEvery { repo.setLastActiveProfileId(any()) } just Runs
        coEvery { repo.recordRecentSession(any()) } just Runs
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns emptyList()
        coEvery { masks.activeMask() } returns null

        val fake = Fake()
        val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks)
        manager.transportFactory = { _, _ -> fake }
        val start = async { manager.selectProfile("p") }
        fake.reply(fake.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{}}""")
        fake.reply(fake.sent.receive(), """{"sessionId":"s-notify","configOptions":[{"id":"model","category":"model","type":"select","currentValue":"m1","options":[{"value":"m1","name":"M1"},{"value":"m2","name":"M2"}]}]}""")
        val setFrame = fake.sent.receive()
        assertEquals(JsonPrimitive("m2"), setFrame["params"]!!.jsonObject["value"])
        fake.update("s-notify", """{"sessionUpdate":"config_option_update","configOptions":[{"id":"model","category":"model","type":"select","currentValue":"m2","options":[{"value":"m1","name":"M1"},{"value":"m2","name":"M2"}]}]}""")
        fake.reply(setFrame, "{}")
        start.await()

        assertEquals("m2", manager.state.value.configOptions.single().currentValue)
        manager.disconnect()
    }

    @Test fun globalConfigPersistFailureShowsError() = runTest {
        val connection = AcpConnectionConfig("c", "C", "ws://localhost", AcpEndpointMode.DIRECT_WEBSOCKET)
        val profile = AcpAgentProfile("p", "c", "P", "a", workingDirectory = "/work")
        val saved = MutableStateFlow(AcpPersistedState(connections = listOf(connection), profiles = listOf(profile)))
        val repo = mockk<AcpRepository>()
        coEvery { repo.load() } answers { saved.value }
        coEvery { repo.privateTaskIds(any()) } returns emptySet()
        coEvery { repo.snapshotRoute(any()) } returns AcpRepository.RouteSnapshot(profile, connection, null)
        every { repo.state } returns saved
        coEvery { repo.setLastActiveProfileId(any()) } just Runs
        coEvery { repo.recordRecentSession(any()) } just Runs
        coEvery { repo.setProfileConfigOverride(any(), any()) } throws java.io.IOException("disk error")
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns emptyList()
        coEvery { masks.activeMask() } returns null

        val fake = Fake()
        val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks)
        manager.transportFactory = { _, _ -> fake }
        val optionsJson = """[{"id":"model","category":"model","type":"select","currentValue":"m1","options":[{"value":"m1","name":"M1"},{"value":"m2","name":"M2"}]}]"""
        val start = async { manager.selectProfile("p") }
        fake.reply(fake.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{}}""")
        fake.reply(fake.sent.receive(), """{"sessionId":"s-cfg","configOptions":$optionsJson}""")
        start.await()

        val opt = manager.state.value.configOptions.single()
        val updateJob = async { manager.updateConfigOption(opt, "m2", persistDefault = true) }
        val setFrame = fake.sent.receive()
        fake.reply(setFrame, """{"configOptions":[{"id":"model","category":"model","type":"select","currentValue":"m2","options":[{"value":"m1","name":"M1"},{"value":"m2","name":"M2"}]}]}""")
        updateJob.await()
        assertEquals("m2", manager.state.value.configOptions.single().currentValue)
        assertEquals("Could not change configuration", manager.state.value.errorMessage)
        manager.disconnect()
    }

    @Test fun onlineRestoreFailureClearsSessionIdWhileKeepingOfflineMessagesAndDebouncesForeground() = runTest {
        val connection = AcpConnectionConfig("c", "C", "ws://localhost", AcpEndpointMode.BRIDGE)
        val profile = AcpAgentProfile("p", "c", "P", "a", workingDirectory = "/work")
        val saved = MutableStateFlow(AcpPersistedState(
            connections = listOf(connection),
            profiles = listOf(profile),
            recentSessions = listOf(AcpRecentSessionRecord("p", "c", "old"))
        ))
        val repo = mockk<AcpRepository>()
        coEvery { repo.load() } answers { saved.value }
        coEvery { repo.privateTaskIds(any()) } returns emptySet()
        coEvery { repo.snapshotRoute("p") } returns AcpRepository.RouteSnapshot(profile, connection, null)
        every { repo.state } returns saved
        coEvery { repo.setLastActiveProfileId(any()) } just Runs
        coEvery { repo.recordRecentSession(any()) } just Runs
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns emptyList()
        coEvery { masks.activeMask() } returns null

        val dir = java.nio.file.Files.createTempDirectory("acp-cache-seq").toFile()
        try {
            val store = AcpTranscriptStore.forDir(dir)
            store.saveTranscript("c", "p", "old", "Cached title", listOf(AcpCachedMessage("m1", "assistant", "Cached answer")))
            var now = 10_000L
            val createdSockets = Channel<Fake>(Channel.UNLIMITED)
            val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks, store)
            manager.clockMs = { now }
            manager.transportFactory = { _, _ -> Fake().also { createdSockets.trySend(it) } }

            val start = async { manager.selectProfile("p") }
            val first = createdSockets.receive()
            first.reply(first.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{"loadSession":true}}""")
            first.reject(first.sent.receive(), -32001, "Expired")
            start.await()

            assertEquals(AcpConnectionStatus.CONNECTED, manager.state.value.connectionStatus)
            assertNull("Connected restore failure must clear stale sessionId", manager.state.value.sessionId)
            assertEquals("old", manager.state.value.offlineSessionId)
            assertEquals("Cached answer", manager.state.value.messages.single().text)
            assertEquals(AcpHistorySource.OFFLINE_CACHE, manager.state.value.historySource)
            assertEquals(AcpErrorKind.RESTORE, manager.state.value.errorKind)
            manager.disconnect()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun monotonicPersistSkipsStaleOlderSnapshotAndForegroundDebounces() = runTest {
        val connection = AcpConnectionConfig("c", "C", "ws://localhost", AcpEndpointMode.BRIDGE)
        val profile = AcpAgentProfile("p", "c", "P", "a", workingDirectory = "/work")
        val saved = MutableStateFlow(AcpPersistedState(connections = listOf(connection), profiles = listOf(profile)))
        val repo = mockk<AcpRepository>()
        coEvery { repo.load() } answers { saved.value }
        coEvery { repo.privateTaskIds(any()) } returns emptySet()
        coEvery { repo.snapshotRoute("p") } returns AcpRepository.RouteSnapshot(profile, connection, null)
        every { repo.state } returns saved
        coEvery { repo.setLastActiveProfileId(any()) } just Runs
        coEvery { repo.recordRecentSession(any()) } just Runs
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns emptyList()
        coEvery { masks.activeMask() } returns null

        val savedSnapshots = mutableListOf<List<String>>()
        val store = mockk<AcpTranscriptStore>()
        coEvery { store.cachedSessionIds(any(), any()) } returns emptySet()
        coEvery { store.loadTranscript(any(), any(), any()) } returns null
        coEvery { store.saveTranscript(any(), any(), any(), any(), any(), any()) } answers {
            savedSnapshots += arg<List<AcpCachedMessage>>(4).map { it.text }
        }

        val eventBus = MutableSharedFlow<AcpTransportEvent>(extraBufferCapacity = 4)
        var connects = 0
        val created = Channel<Pair<Channel<String>, Channel<JsonObject>>>(Channel.UNLIMITED)
        val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks, store)
        var now = 10_000L
        manager.clockMs = { now }
        manager.transportFactory = { _, _ ->
            connects++
            val inc = Channel<String>(Channel.UNLIMITED)
            val snt = Channel<JsonObject>(Channel.UNLIMITED)
            created.trySend(inc to snt)
            object : AcpTransport {
                override val incomingFrames = inc.receiveAsFlow()
                override val events = eventBus
                override var isOpen = true
                override suspend fun connect() {}
                override suspend fun send(text: String) { snt.send(Json.parseToJsonElement(text).jsonObject) }
                override suspend fun close(code: Int, reason: String) { isOpen = false }
            }
        }
        val start = async { manager.selectProfile("p") }
        val (inbound0, sent0) = created.receive()
        val init0 = sent0.receive()
        inbound0.send("""{"jsonrpc":"2.0","id":${init0["id"]},"result":{"protocolVersion":1,"agentCapabilities":{}}}""")
        val new0 = sent0.receive()
        inbound0.send("""{"jsonrpc":"2.0","id":${new0["id"]},"result":{"sessionId":"s1"}}""")
        start.await()
        assertEquals(1, connects)

        eventBus.tryEmit(AcpTransportEvent.Failed("drop"))
        runCurrent()
        assertEquals(AcpConnectionStatus.DISCONNECTED, manager.state.value.connectionStatus)

        manager.onForeground()
        val (inbound1, sent1) = created.receive()
        assertEquals(2, connects)
        val init1 = sent1.receive()
        inbound1.send("""{"jsonrpc":"2.0","id":${init1["id"]},"result":{"protocolVersion":1,"agentCapabilities":{}}}""")
        val new1 = sent1.receive()
        inbound1.send("""{"jsonrpc":"2.0","id":${new1["id"]},"result":{"sessionId":"s2"}}""")
        runCurrent()

        eventBus.tryEmit(AcpTransportEvent.Failed("drop2"))
        runCurrent()
        // Within 5s cooldown -> ignored
        now += 2_000L
        manager.onForeground()
        runCurrent()
        assertEquals(2, connects)

        // Past 5s cooldown -> reconnects
        now += 3_100L
        manager.onForeground()
        val (inbound2, sent2) = created.receive()
        assertEquals(3, connects)
        val init2 = sent2.receive()
        inbound2.send("""{"jsonrpc":"2.0","id":${init2["id"]},"result":{"protocolVersion":1,"agentCapabilities":{}}}""")
        val new2 = sent2.receive()
        inbound2.send("""{"jsonrpc":"2.0","id":${new2["id"]},"result":{"sessionId":"s3"}}""")
        runCurrent()

        val promptJob = manager.sendPrompt("first")
        val p1 = sent2.receive()
        inbound2.send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s3","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"answer"}}}}""")
        inbound2.send("""{"jsonrpc":"2.0","id":${p1["id"]},"result":{"stopReason":"end_turn"}}""")
        promptJob.join()
        advanceUntilIdle()
        assertEquals(listOf("first", "answer"), savedSnapshots.last())
        manager.disconnect()
    }

    @Test fun offlineSwitchToAThenReconnectRestoresAWithoutWritingIntoB() = runTest {
        val connection = AcpConnectionConfig("c", "C", "ws://localhost", AcpEndpointMode.BRIDGE)
        val profile = AcpAgentProfile("p", "c", "P", "a", workingDirectory = "/work")
        val saved = MutableStateFlow(AcpPersistedState(
            connections = listOf(connection),
            profiles = listOf(profile),
            recentSessions = listOf(AcpRecentSessionRecord("p", "c", "B", "Session B"))
        ))
        val repo = mockk<AcpRepository>()
        coEvery { repo.load() } answers { saved.value }
        coEvery { repo.privateTaskIds(any()) } returns emptySet()
        coEvery { repo.snapshotRoute("p") } returns AcpRepository.RouteSnapshot(profile, connection, null)
        every { repo.state } returns saved
        coEvery { repo.setLastActiveProfileId(any()) } just Runs
        coEvery { repo.recordRecentSession(any()) } just Runs
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns emptyList()
        coEvery { masks.activeMask() } returns null

        val dir = java.nio.file.Files.createTempDirectory("acp-offline-ab").toFile()
        try {
            val store = AcpTranscriptStore.forDir(dir)
            store.saveTranscript("c", "p", "A", "Title A", listOf(AcpCachedMessage("mA", "assistant", "Message from A")))
            store.saveTranscript("c", "p", "B", "Title B", listOf(AcpCachedMessage("mB", "assistant", "Message from B")))

            val created = Channel<Fake>(Channel.UNLIMITED)
            val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks, store)
            manager.transportFactory = { _, _ -> Fake().also { created.trySend(it) } }

            // Start connected to B, then lose connection.
            val firstStart = async { manager.selectProfile("p") }
            val first = created.receive()
            first.reply(first.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":{"resume":{}}}}""")
            first.reply(first.sent.receive(), "{}")
            firstStart.await()
            manager.disconnect()

            // Offline open A: only offlineSessionId is set, active sessionId stays null.
            manager.openOfflineSession("A")
            assertNull(manager.state.value.sessionId)
            assertEquals("A", manager.state.value.offlineSessionId)
            assertEquals("Message from A", manager.state.value.messages.single().text)

            // Reconnect must resume A (not recent B) and keep B's cache uncorrupted.
            val reconnect = async { manager.selectProfile("p") }
            val second = created.receive()
            second.reply(second.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{"sessionCapabilities":{"resume":{}}}}""")
            val resumeFrame = second.sent.receive()
            assertEquals(JsonPrimitive("session/resume"), resumeFrame["method"])
            assertEquals(JsonPrimitive("A"), resumeFrame["params"]!!.jsonObject["sessionId"])
            second.reply(resumeFrame, "{}")
            reconnect.await()
            advanceUntilIdle()

            assertEquals("A", manager.state.value.sessionId)
            assertNull(manager.state.value.offlineSessionId)
            assertEquals("Message from A", manager.state.value.messages.single().text)
            assertEquals("Message from B", store.loadTranscript("c", "p", "B")!!.messages.single().text)
            manager.disconnect()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun unsupportedRestoreAgentKeepsPreloadedCacheReadOnlyWithNullSessionId() = runTest {
        val connection = AcpConnectionConfig("c", "C", "ws://localhost", AcpEndpointMode.BRIDGE)
        val profile = AcpAgentProfile("p", "c", "P", "a", workingDirectory = "/work")
        val saved = MutableStateFlow(AcpPersistedState(
            connections = listOf(connection),
            profiles = listOf(profile),
            recentSessions = listOf(AcpRecentSessionRecord("p", "c", "cached-1", "Cached"))
        ))
        val repo = mockk<AcpRepository>()
        coEvery { repo.load() } answers { saved.value }
        coEvery { repo.privateTaskIds(any()) } returns emptySet()
        coEvery { repo.snapshotRoute("p") } returns AcpRepository.RouteSnapshot(profile, connection, null)
        every { repo.state } returns saved
        coEvery { repo.setLastActiveProfileId(any()) } just Runs
        coEvery { repo.recordRecentSession(any()) } just Runs
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns emptyList()
        coEvery { masks.activeMask() } returns null

        val dir = java.nio.file.Files.createTempDirectory("acp-no-restore-ro").toFile()
        try {
            val store = AcpTranscriptStore.forDir(dir)
            store.saveTranscript("c", "p", "cached-1", "Cached", listOf(AcpCachedMessage("m1", "assistant", "Offline body")))
            store.saveTranscript("c", "p", "cached-2", "Cached 2", listOf(AcpCachedMessage("m2", "assistant", "Offline body 2")))
            val fake = Fake()
            val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks, store)
            manager.transportFactory = { _, _ -> fake }

            val start = async { manager.selectProfile("p") }
            fake.reply(fake.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{}}""")
            start.await()

            assertEquals(AcpConnectionStatus.CONNECTED, manager.state.value.connectionStatus)
            assertNull("Unsupported restore must leave sessionId null", manager.state.value.sessionId)
            assertEquals("cached-1", manager.state.value.offlineSessionId)
            assertEquals("Offline body", manager.state.value.messages.single().text)
            assertTrue(runCatching { manager.sendPrompt("blocked") }.isFailure)

            // Opening another cached session while connected without restore stays read-only.
            manager.openOfflineSession("cached-2")
            assertNull(manager.state.value.sessionId)
            assertEquals("cached-2", manager.state.value.offlineSessionId)
            assertEquals("Offline body 2", manager.state.value.messages.single().text)
            manager.disconnect()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun closeRouteAndDisconnectPersistInterruptedLiveTurnAndStripToolPayloads() = runTest {
        val connection = AcpConnectionConfig("c", "C", "ws://localhost", AcpEndpointMode.BRIDGE)
        val profile = AcpAgentProfile("p", "c", "P", "a", workingDirectory = "/work")
        val saved = MutableStateFlow(AcpPersistedState(connections = listOf(connection), profiles = listOf(profile)))
        val repo = mockk<AcpRepository>()
        coEvery { repo.load() } answers { saved.value }
        coEvery { repo.privateTaskIds(any()) } returns emptySet()
        coEvery { repo.snapshotRoute("p") } returns AcpRepository.RouteSnapshot(profile, connection, null)
        every { repo.state } returns saved
        coEvery { repo.setLastActiveProfileId(any()) } just Runs
        coEvery { repo.recordRecentSession(any()) } just Runs
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns emptyList()
        coEvery { masks.activeMask() } returns null

        val dir = java.nio.file.Files.createTempDirectory("acp-close-persist").toFile()
        try {
            val store = AcpTranscriptStore.forDir(dir)
            val created = Channel<Fake>(Channel.UNLIMITED)
            val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks, store)
            manager.transportFactory = { _, _ -> Fake().also { created.trySend(it) } }

            // Case 1: disconnect() persists liveTurn with secret tool payload stripped.
            val s1 = async { manager.selectProfile("p") }
            val f1 = created.receive()
            f1.reply(f1.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{}}""")
            f1.reply(f1.sent.receive(), """{"sessionId":"s-disc"}""")
            s1.await()
            manager.sendPrompt("hello")
            f1.sent.receive()
            f1.update("s-disc", """{"sessionUpdate":"tool_call","toolCallId":"t1","title":"Run Bearer secret_tool_tok","status":"in_progress","rawInput":{"api_key":"secret_in_raw"},"content":[{"type":"text","text":"RAW_OUTPUT"}]}""")
            f1.update("s-disc", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"partial tail"}}""")
            runCurrent()
            manager.disconnect()
            runCurrent()
            val disc = awaitPersistedInterrupted(store, "c", "p", "s-disc")
            assertTrue(disc.messages.last().isInterrupted)
            assertEquals("partial tail", disc.messages.last().text)
            assertNull(disc.messages.last().toolCalls.single().rawInputSummary)
            assertNull(disc.messages.last().toolCalls.single().contentSummary)
            assertFalse(disc.messages.last().toolCalls.single().title.contains("secret_tool_tok"))

            // Case 2: changeRoute() (closeRouteLocked) persists interrupted liveTurn before clearing sessionId.
            val s2 = async { manager.selectProfile("p", startNewSession = true) }
            val f2 = created.receive()
            f2.reply(f2.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{}}""")
            f2.reply(f2.sent.receive(), """{"sessionId":"s-route"}""")
            s2.await()
            manager.sendPrompt("route q")
            f2.sent.receive()
            f2.update("s-route", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"saved before close"}}""")
            runCurrent()
            manager.changeRoute(connectionId = "c") {}
            runCurrent()
            val routeSaved = awaitPersistedInterrupted(store, "c", "p", "s-route")
            assertTrue(routeSaved.messages.last().isInterrupted)
            assertEquals("saved before close", routeSaved.messages.last().text)
        } finally {
            dir.deleteRecursively()
        }
    }

    private suspend fun awaitPersistedInterrupted(
        store: AcpTranscriptStore,
        connectionId: String,
        profileId: String,
        sessionId: String
    ): AcpCachedTranscript = withContext(Dispatchers.Default) {
        withTimeout(5_000L) {
            while (true) {
                val loaded = store.loadTranscript(connectionId, profileId, sessionId)
                if (loaded?.messages?.lastOrNull()?.isInterrupted == true) return@withTimeout loaded
                delay(10L)
            }
            error("unreachable")
        }
    }

    @Test fun crossProfileSwitchPersistsPartialRouteRevisionBlocksResurrectionAndTracksCompletedTurns() = runTest {
        val connection = AcpConnectionConfig("c", "C", "ws://localhost", AcpEndpointMode.BRIDGE, routeRevision = 0L)
        val profileA = AcpAgentProfile("pA", "c", "A", "a", workingDirectory = "/work", routeRevision = 0L)
        val profileB = AcpAgentProfile("pB", "c", "B", "b", workingDirectory = "/work", routeRevision = 0L)
        val saved = MutableStateFlow(AcpPersistedState(connections = listOf(connection), profiles = listOf(profileA, profileB)))
        val repo = mockk<AcpRepository>()
        coEvery { repo.load() } answers { saved.value }
        coEvery { repo.privateTaskIds(any()) } returns emptySet()
        coEvery { repo.snapshotRoute(any()) } answers {
            val id = firstArg<String>()
            AcpRepository.RouteSnapshot(saved.value.profiles.first { it.id == id }, saved.value.connections.single(), null)
        }
        every { repo.state } returns saved
        coEvery { repo.setLastActiveProfileId(any()) } just Runs
        coEvery { repo.recordRecentSession(any()) } just Runs
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns emptyList()
        coEvery { masks.activeMask() } returns null

        val dir = java.nio.file.Files.createTempDirectory("acp-cross-profile").toFile()
        try {
            val store = AcpTranscriptStore.forDir(dir)
            val createdA = Channel<Fake>(Channel.UNLIMITED)
            val createdB = Channel<Fake>(Channel.UNLIMITED)
            val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks, store)
            manager.transportFactory = { p, _ ->
                Fake().also { if (p.id == "pA") createdA.trySend(it) else createdB.trySend(it) }
            }

            // 1. Start A, stream partial text, switch directly to B -> A's interrupted turn must be saved.
            val startA = async { manager.selectProfile("pA") }
            val fA = createdA.receive()
            fA.reply(fA.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{}}""")
            fA.reply(fA.sent.receive(), """{"sessionId":"s-a"}""")
            startA.await()
            manager.sendPrompt("ask A")
            fA.sent.receive()
            fA.update("s-a", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"partial A before switch"}}""")
            runCurrent()
            assertEquals(0L, manager.completedTurns.value)

            val switchB = async { manager.selectProfile("pB") }
            val fB = createdB.receive()
            fB.reply(fB.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{}}""")
            fB.reply(fB.sent.receive(), """{"sessionId":"s-b"}""")
            switchB.await()
            runCurrent()
            val savedA = awaitPersistedInterrupted(store, "c", "pA", "s-a")
            assertEquals("partial A before switch", savedA.messages.last().text)
            assertEquals(0L, manager.completedTurns.value)

            // 2. Normal completion on B increments completedTurns once; cancelled stopReason does not.
            val turn1 = manager.sendPrompt("ask B1")
            val p1 = fB.sent.receive()
            fB.update("s-b", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"done B1"}}""")
            fB.reply(p1, """{"stopReason":"end_turn"}""")
            turn1.join()
            assertEquals(1L, manager.completedTurns.value)

            val turn2 = manager.sendPrompt("ask B2")
            val p2 = fB.sent.receive()
            fB.reply(p2, """{"stopReason":"cancelled"}""")
            turn2.join()
            assertEquals(1L, manager.completedTurns.value)

            // 3. Route change waits for pending persists and bumps revision so stale snapshots cannot resurrect cache.
            manager.changeRoute(connectionId = "c") {
                saved.value = saved.value.copy(connections = listOf(connection.copy(routeRevision = 1L)))
                store.deleteByConnection("c")
            }
            runCurrent()
            assertNull(store.loadTranscript("c", "pB", "s-b"))
            assertNull(store.loadTranscript("c", "pA", "s-a"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun inactiveProfileDeleteWaitsForPendingPersistAndStrictCompletedTurnsCountsOnlyEndTurn() = runTest {
        val connection = AcpConnectionConfig("c", "C", "ws://localhost", AcpEndpointMode.BRIDGE, routeRevision = 0L)
        val profileA = AcpAgentProfile("pA", "c", "A", "a", workingDirectory = "/work", routeRevision = 0L)
        val profileB = AcpAgentProfile("pB", "c", "B", "b", workingDirectory = "/work", routeRevision = 0L)
        val saved = MutableStateFlow(AcpPersistedState(connections = listOf(connection), profiles = listOf(profileA, profileB)))
        val enteredCheck = mutableMapOf<String, CompletableDeferred<Unit>>()
        val releaseCheck = mutableMapOf<String, CompletableDeferred<Unit>>()
        val repo = mockk<AcpRepository>()
        coEvery { repo.load() } answers { saved.value }
        coEvery { repo.privateTaskIds(any()) } coAnswers {
            val ids = firstArg<List<String>>()
            ids.forEach { id ->
                enteredCheck[id]?.complete(Unit)
                releaseCheck[id]?.await()
            }
            emptySet()
        }
        coEvery { repo.snapshotRoute(any()) } answers {
            val id = firstArg<String>()
            AcpRepository.RouteSnapshot(saved.value.profiles.first { it.id == id }, saved.value.connections.single(), null)
        }
        every { repo.state } returns saved
        coEvery { repo.setLastActiveProfileId(any()) } just Runs
        coEvery { repo.recordRecentSession(any()) } just Runs
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns emptyList()
        coEvery { masks.activeMask() } returns null

        val dir = java.nio.file.Files.createTempDirectory("acp-inactive-barrier").toFile()
        try {
            val store = AcpTranscriptStore.forDir(dir)
            val createdA = Channel<Fake>(Channel.UNLIMITED)
            val createdB = Channel<Fake>(Channel.UNLIMITED)
            val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks, store)
            manager.transportFactory = { p, _ ->
                Fake().also { if (p.id == "pA") createdA.trySend(it) else createdB.trySend(it) }
            }

            // Case 1: active profile switches A -> B; A's persist pauses at privateTaskIds.
            // Deleting inactive profile A via changeRoute MUST block on the persist barrier and leave cache empty.
            val enteredA = CompletableDeferred<Unit>()
            val releaseA = CompletableDeferred<Unit>()
            enteredCheck["s-a-barrier"] = enteredA
            releaseCheck["s-a-barrier"] = releaseA

            val startA = async { manager.selectProfile("pA", startNewSession = true) }
            val fA = createdA.receive()
            fA.reply(fA.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{}}""")
            fA.reply(fA.sent.receive(), """{"sessionId":"s-a-barrier"}""")
            startA.await()
            manager.sendPrompt("ask A")
            fA.sent.receive()
            fA.update("s-a-barrier", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"partial A"}}""")
            runCurrent()

            val switchB = async { manager.selectProfile("pB", startNewSession = true) }
            val fB = createdB.receive()
            fB.reply(fB.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{}}""")
            fB.reply(fB.sent.receive(), """{"sessionId":"s-b-live"}""")
            switchB.await()
            withTimeout(5_000) { enteredA.await() }

            val deleteA = launch {
                manager.changeRoute(profileId = "pA") {
                    saved.value = saved.value.copy(profiles = listOf(profileB))
                    store.deleteByProfile("pA")
                }
            }
            runCurrent()
            assertFalse("Inactive route change must wait for pending persist barrier", deleteA.isCompleted)
            releaseA.complete(Unit)
            withContext(Dispatchers.Default) { withTimeout(5_000) { deleteA.join() } }
            assertNull(store.loadTranscript("c", "pA", "s-a-barrier"))

            // Case 2: direct deletion while persist is suspended is caught by the second route check before save.
            val enteredB = CompletableDeferred<Unit>()
            val releaseB = CompletableDeferred<Unit>()
            enteredCheck["s-b-live"] = enteredB
            releaseCheck["s-b-live"] = releaseB
            val bTurn = manager.sendPrompt("ask B truncate")
            val bFrame = fB.sent.receive()
            fB.update("s-b-live", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"truncated"}}""")
            runCurrent()
            fB.reply(bFrame, """{"stopReason":"max_tokens"}""")
            bTurn.join()
            withTimeout(5_000) { enteredB.await() }
            saved.value = saved.value.copy(profiles = emptyList())
            releaseB.complete(Unit)
            advanceUntilIdle()
            withContext(Dispatchers.Default) { withTimeout(5_000) { manager.awaitPendingPersistsForTest() } }
            assertNull(store.loadTranscript("c", "pB", "s-b-live"))

            // Case 3: strict completedTurns counting on a fresh profile C.
            val profileC = AcpAgentProfile("pC", "c", "C", "c", workingDirectory = "/work", routeRevision = 0L)
            saved.value = AcpPersistedState(connections = listOf(connection), profiles = listOf(profileC))
            val createdC = Channel<Fake>(Channel.UNLIMITED)
            manager.transportFactory = { _, _ -> Fake().also { createdC.trySend(it) } }
            val startC = async { manager.selectProfile("pC", startNewSession = true) }
            val fC = createdC.receive()
            fC.reply(fC.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{}}""")
            fC.reply(fC.sent.receive(), """{"sessionId":"s-c-count"}""")
            startC.await()
            assertEquals(0L, manager.completedTurns.value)

            // max_tokens, refusal, missing stopReason must NOT increment.
            listOf("""{"stopReason":"max_tokens"}""", """{"stopReason":"refusal"}""", "{}").forEachIndexed { idx, ack ->
                val j = manager.sendPrompt("q-$idx")
                fC.reply(fC.sent.receive(), ack)
                j.join()
                assertEquals("Unexpected increment for $ack", 0L, manager.completedTurns.value)
            }

            // Local cancel entering CANCELLING followed by late end_turn must NOT increment.
            val cancellingTurn = manager.sendPrompt("q-cancel")
            val cancelFrame = fC.sent.receive()
            manager.cancelActiveTurn()
            fC.sent.receive() // session/cancel
            assertEquals(AcpTurnState.CANCELLING, manager.state.value.turnState)
            fC.reply(cancelFrame, """{"stopReason":"end_turn"}""")
            cancellingTurn.join()
            assertEquals(0L, manager.completedTurns.value)

            // Only pure STREAMING + end_turn increments once.
            val okTurn = manager.sendPrompt("q-ok")
            val okFrame = fC.sent.receive()
            fC.update("s-c-count", """{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"ok"}}""")
            fC.reply(okFrame, """{"stopReason":"end_turn"}""")
            okTurn.join()
            assertEquals(1L, manager.completedTurns.value)
            manager.disconnect()
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun probeProfileModelsCachesForceRefreshesWithoutStaleOverwriteReusesLiveAndPrunes() = runTest {
        val connection = AcpConnectionConfig("c", "C", "ws://localhost", AcpEndpointMode.BRIDGE, routeRevision = 0L)
        val profile = AcpAgentProfile("p", "c", "Agent", "a", routeRevision = 0L)
        val route = AcpBookRouteKey("p", "c", 0L, 0L)
        val saved = MutableStateFlow(AcpPersistedState(connections = listOf(connection), profiles = listOf(profile)))
        val repo = mockk<AcpRepository>()
        every { repo.state } returns saved
        coEvery { repo.load() } answers { saved.value }
        coEvery { repo.snapshotRoute("p") } answers {
            val s = saved.value
            val p = s.profiles.first { it.id == "p" }
            val c = s.connections.first { it.id == p.connectionId }
            AcpRepository.RouteSnapshot(p, c, null)
        }
        coEvery { repo.markTaskSession(any(), any()) } just Runs
        coEvery { repo.setLastActiveProfileId(any()) } just Runs
        coEvery { repo.recordRecentSession(any()) } just Runs
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns emptyList()
        coEvery { masks.activeMask() } returns null

        val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks)
        val created = Channel<Fake>(Channel.UNLIMITED)
        var transportCalls = 0
        manager.transportFactory = { _, _ ->
            transportCalls++
            Fake().also { created.trySend(it) }
        }

        // First probe caches result and hits cache on non-forced repeat.
        manager.probeProfileModels(route)
        val f1 = created.receive()
        f1.reply(f1.sent.receive(), """{"protocolVersion":1}""")
        f1.reply(f1.sent.receive(), """{"sessionId":"probe-1","configOptions":[{"id":"model","category":"model","type":"select","currentValue":"m1","options":[{"value":"m1","name":"Model 1"},{"value":"m2","name":"Model 2"}]}]}""")
        val firstProbe = withTimeout(5_000) {
            manager.probedModels.mapNotNull { it[route] }.first { !it.loading }
        }
        assertEquals("transport=$transportCalls loaded=${firstProbe.loaded} err=${firstProbe.errorRes}", 1, transportCalls)
        assertEquals("probe=$firstProbe", listOf("m1", "m2"), firstProbe.option?.choices?.map { it.value })
        manager.probeProfileModels(route, forceRefresh = false)
        runCurrent()
        assertEquals(1, transportCalls)

        // Force refresh cancels stale probe so stale reply cannot overwrite fresh options.
        manager.probeProfileModels(route, forceRefresh = true)
        val stale = created.receive()
        stale.sent.receive() // initialize
        manager.probeProfileModels(route, forceRefresh = true)
        val fresh = created.receive()
        fresh.reply(fresh.sent.receive(), """{"protocolVersion":1}""")
        fresh.reply(fresh.sent.receive(), """{"sessionId":"probe-3","configOptions":[{"id":"model","category":"model","type":"select","currentValue":"m3","options":[{"value":"m3","name":"Model 3"}]}]}""")
        val freshProbe = withTimeout(5_000) {
            manager.probedModels.mapNotNull { it[route] }.first { !it.loading && it.option?.choices?.any { c -> c.value == "m3" } == true }
        }
        assertEquals(listOf("m3"), freshProbe.option?.choices?.map { it.value })

        // Route revision bump prunes cached probe entry.
        val bumpedState = saved.value.copy(profiles = listOf(profile.copy(routeRevision = 1L)))
        saved.value = bumpedState
        manager.pruneProbedModels(bumpedState)
        assertNull(manager.probedModels.value[route])

        // Connected free-chat session supplies model options without opening a new probe transport.
        val bumpedRoute = AcpBookRouteKey("p", "c", 1L, 0L)
        val start = async { manager.selectProfile("p") }
        val liveFake = created.receive()
        liveFake.reply(liveFake.sent.receive(), """{"protocolVersion":1,"agentCapabilities":{}}""")
        liveFake.reply(liveFake.sent.receive(), """{"sessionId":"live-1","configOptions":[{"id":"model","category":"model","type":"select","currentValue":"live-m","options":[{"value":"live-m","name":"Live Model"}]}]}""")
        start.await()
        val beforeLiveProbe = transportCalls
        manager.probeProfileModels(bumpedRoute, forceRefresh = false)
        assertEquals(beforeLiveProbe, transportCalls)
        assertEquals(listOf("live-m"), manager.probedModels.value[bumpedRoute]?.option?.choices?.map { it.value })
        manager.disconnect()
    }

    @Test fun loadProfileConfigAppliesSavedModelToFetchDependentEffortsAndPrunesStaleOverride() = runTest {
        val connection = AcpConnectionConfig("c", "C", "ws://localhost", AcpEndpointMode.BRIDGE, routeRevision = 0L)
        val profile = AcpAgentProfile("p", "c", "Agent", "a", routeRevision = 0L)
        val route = AcpBookRouteKey("p", "c", 0L, 0L)
        val saved = MutableStateFlow(
            AcpPersistedState(
                connections = listOf(connection),
                profiles = listOf(profile),
                profileConfigOverrides = mapOf(
                    "p" to AcpBookRouteConfig(
                        route,
                        mapOf(
                            "model" to AcpBookConfigOverride("model", "kimi-k3.2-flash", category = "model"),
                            "thought_level" to AcpBookConfigOverride("thought_level", "legacy-only", category = "thought_level")
                        )
                    )
                )
            )
        )
        val repo = mockk<AcpRepository>()
        every { repo.state } returns saved
        coEvery { repo.load() } answers { saved.value }
        coEvery { repo.snapshotRoute("p") } returns AcpRepository.RouteSnapshot(profile, connection, null)
        coEvery { repo.markTaskSession(any(), any()) } just Runs
        coEvery { repo.pruneProfileConfigOverrides(route, any(), any()) } answers {
            val expectedModel = secondArg<AcpBookConfigOverride>()
            val stale = thirdArg<Map<String, AcpBookConfigOverride>>()
            val cur = saved.value.profileConfigOverrides["p"]!!
            if (cur.overrides.activeModelOverride() == expectedModel) {
                saved.value = saved.value.copy(
                    profileConfigOverrides = mapOf("p" to cur.copy(overrides = cur.overrides.filterNot { (k, v) -> stale[k] == v }))
                )
            }
        }
        val presets = mockk<com.mozhi.reader.core.datastore.GlobalPromptPresetStore>()
        val masks = mockk<com.mozhi.reader.core.datastore.UserMaskStore>()
        coEvery { presets.current() } returns emptyList()
        coEvery { masks.activeMask() } returns null
        val manager = AcpSessionManager(backgroundScope, OkHttpClient(), repo, mockk(), presets, masks)
        val fake = Fake()
        manager.transportFactory = { _, _ -> fake }

        val load = async { manager.loadProfileConfig("p") }
        fake.reply(fake.sent.receive(), """{"protocolVersion":1}""")
        fake.reply(fake.sent.receive(), """{"sessionId":"probe-kimi","configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"default-m","options":[{"value":"default-m"},{"value":"kimi-k3.2-flash"}]},
          {"id":"thought_level","category":"thought_level","type":"select","currentValue":"high","options":[{"value":"high"},{"value":"enabled"},{"value":"legacy-only"}]}
        ]}""")
        val setModel = fake.sent.receive()
        assertEquals(JsonPrimitive("session/set_config_option"), setModel["method"])
        assertEquals(JsonPrimitive("kimi-k3.2-flash"), setModel["params"]!!.jsonObject["value"])
        fake.reply(setModel, """{"configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"kimi-k3.2-flash","options":[{"value":"default-m"},{"value":"kimi-k3.2-flash"}]},
          {"id":"thought_level","category":"thought_level","type":"select","currentValue":"enabled","options":[{"value":"low"},{"value":"medium"},{"value":"high"},{"value":"xhigh"},{"value":"max"},{"value":"enabled"}]}
        ]}""")
        load.await()
        val effortChoices = manager.profileConfig.value!!.options.first { it.id == "thought_level" }.choices.map { it.value }
        assertEquals(listOf("low", "medium", "high", "xhigh", "max", "enabled"), effortChoices)
        assertNull(saved.value.profileConfigOverrides["p"]?.overrides?.get("thought_level"))

        // Empty ACK on probe model switch must report error, show actual remote model (no fake preview), and skip pruning.
        val unconfirmedModel = AcpBookConfigOverride("model", "kimi-k3.2-flash", category = "model")
        val keepEffort = AcpBookConfigOverride("thought_level", "legacy-only", category = "thought_level")
        saved.value = saved.value.copy(
            profileConfigOverrides = mapOf("p" to AcpBookRouteConfig(route, mapOf("model" to unconfirmedModel, "thought_level" to keepEffort)))
        )
        val fake2 = Fake()
        manager.transportFactory = { _, _ -> fake2 }
        val load2 = async { manager.loadProfileConfig("p") }
        fake2.reply(fake2.sent.receive(), """{"protocolVersion":1}""")
        fake2.reply(fake2.sent.receive(), """{"sessionId":"probe-empty","configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"default-m","options":[{"value":"default-m"},{"value":"kimi-k3.2-flash"}]},
          {"id":"thought_level","category":"thought_level","type":"select","currentValue":"high","options":[{"value":"high"}]}
        ]}""")
        fake2.reply(fake2.sent.receive(), "{}")
        load2.await()
        assertEquals(com.mozhi.reader.R.string.acp_saved_config_unavailable, manager.profileConfig.value!!.errorRes)
        assertEquals("default-m", manager.profileConfig.value!!.options.first { it.id == "model" }.currentValue)
        assertEquals(keepEffort, saved.value.profileConfigOverrides["p"]?.overrides?.get("thought_level"))

        // When confirmed full snapshot drops an old effort option ID entirely, that stale effort is pruned safely.
        val fake3 = Fake()
        manager.transportFactory = { _, _ -> fake3 }
        val load3 = async { manager.loadProfileConfig("p") }
        fake3.reply(fake3.sent.receive(), """{"protocolVersion":1}""")
        fake3.reply(fake3.sent.receive(), """{"sessionId":"probe-drop","configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"default-m","options":[{"value":"default-m"},{"value":"kimi-k3.2-flash"}]},
          {"id":"thought_level","category":"thought_level","type":"select","currentValue":"high","options":[{"value":"high"}]}
        ]}""")
        fake3.reply(fake3.sent.receive(), """{"configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"kimi-k3.2-flash","options":[{"value":"default-m"},{"value":"kimi-k3.2-flash"}]}
        ]}""")
        load3.await()
        assertNull(saved.value.profileConfigOverrides["p"]?.overrides?.get("thought_level"))

        // Real repository-style compare-and-prune rejects deleting a newer value written concurrently during probe.
        val newerEffort = AcpBookConfigOverride("thought_level", "xhigh", category = "thought_level")
        saved.value = saved.value.copy(
            profileConfigOverrides = mapOf("p" to AcpBookRouteConfig(route, mapOf("model" to unconfirmedModel, "thought_level" to keepEffort)))
        )
        val fake4 = Fake()
        manager.transportFactory = { _, _ -> fake4 }
        val load4 = async { manager.loadProfileConfig("p") }
        fake4.reply(fake4.sent.receive(), """{"protocolVersion":1}""")
        fake4.reply(fake4.sent.receive(), """{"sessionId":"probe-race","configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"default-m","options":[{"value":"default-m"},{"value":"kimi-k3.2-flash"}]},
          {"id":"thought_level","category":"thought_level","type":"select","currentValue":"high","options":[{"value":"high"}]}
        ]}""")
        val set4 = fake4.sent.receive()
        // Concurrent user update replaces effort before probe finishes.
        saved.value = saved.value.copy(
            profileConfigOverrides = mapOf("p" to AcpBookRouteConfig(route, mapOf("model" to unconfirmedModel, "thought_level" to newerEffort)))
        )
        fake4.reply(set4, """{"configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"kimi-k3.2-flash","options":[{"value":"default-m"},{"value":"kimi-k3.2-flash"}]},
          {"id":"thought_level","category":"thought_level","type":"select","currentValue":"high","options":[{"value":"high"},{"value":"xhigh"}]}
        ]}""")
        load4.await()
        assertEquals(newerEffort, saved.value.profileConfigOverrides["p"]?.overrides?.get("thought_level"))
    }
}
