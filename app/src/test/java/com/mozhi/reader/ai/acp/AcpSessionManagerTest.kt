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
            val start2 = async { manager.selectProfile("p") }
            val init2 = throwingFake.sent.receive()
            throwingFake.input.send("""{"jsonrpc":"2.0","id":${init2["id"]},"result":{"protocolVersion":1,"agentCapabilities":{}}}""")
            val new2 = throwingFake.sent.receive()
            throwingFake.input.send("""{"jsonrpc":"2.0","id":${new2["id"]},"result":{"sessionId":"s-throw"}}""")
            start2.await()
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
}
