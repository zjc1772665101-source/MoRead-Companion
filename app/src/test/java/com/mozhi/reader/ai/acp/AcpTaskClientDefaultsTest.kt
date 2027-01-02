package com.mozhi.reader.ai.acp

import android.content.Context
import com.mozhi.reader.ai.acp.transport.AcpTransport
import com.mozhi.reader.ai.acp.transport.AcpTransportEvent
import com.mozhi.reader.ai.client.AiTask
import com.mozhi.reader.ai.client.ChatDelta
import com.mozhi.reader.ai.client.ChatMessage
import com.mozhi.reader.ai.client.ChatOptions
import com.mozhi.reader.ai.client.ChatRole
import com.mozhi.reader.core.acp.*
import io.mockk.*
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test

class AcpTaskClientDefaultsTest {
    private class FakeTransport : AcpTransport {
        val inbound = Channel<String>(Channel.UNLIMITED)
        val sent = Channel<JsonObject>(Channel.UNLIMITED)
        override val incomingFrames = inbound.receiveAsFlow()
        override val events = emptyFlow<AcpTransportEvent>()
        override var isOpen = false
        override suspend fun connect() { isOpen = true }
        override suspend fun close(code: Int, reason: String) { isOpen = false }
        override suspend fun send(text: String) { sent.send(Json.parseToJsonElement(text).jsonObject) }
        suspend fun reply(request: JsonObject, result: String) {
            inbound.send("""{"jsonrpc":"2.0","id":${request["id"]},"result":$result}""")
        }
        suspend fun finish(request: JsonObject, session: String, text: String) {
            inbound.send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"$session","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"$text"}}}}""")
            reply(request, """{"stopReason":"end_turn"}""")
        }
    }

    @Test fun taskClientAppliesNonPermissionDefaultsAndLetsTaskEffortOverride() = runBlocking { withTimeout(15_000) {
        val context = mockk<Context>()
        every { context.getString(any()) } answers { "res:${firstArg<Int>()}" }
        val prefs = mockk<android.content.SharedPreferences>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { prefs.getString(any(), any()) } returns null
        every { prefs.getInt(any(), any()) } returns 0

        val connection = AcpConnectionConfig("c", "Bridge", "wss://fixture.test", AcpEndpointMode.BRIDGE)
        val profile = AcpAgentProfile("p", "c", "Agent", "fixture")
        val route = AcpBookRouteKey("p", "c", 0, 0)
        val defaults = mapOf(
            "model" to AcpBookConfigOverride("model", "m2", category = "model"),
            "effort" to AcpBookConfigOverride("effort", "low", category = "thought_level"),
            "mode" to AcpBookConfigOverride("mode", "bypass", category = "mode")
        )
        val state = MutableStateFlow(
            AcpPersistedState(
                connections = listOf(connection),
                profiles = listOf(profile),
                profileConfigOverrides = mapOf("p" to AcpBookRouteConfig(route, defaults))
            )
        )
        val repo = mockk<AcpRepository>()
        every { repo.state } returns state
        coEvery { repo.load() } answers { state.value }
        coEvery { repo.snapshotRoute("p") } returns AcpRepository.RouteSnapshot(profile, connection, null)
        coEvery { repo.markTaskSession(route, any()) } just Runs

        val fake = FakeTransport()
        val client = AcpTaskClient(
            context = context,
            repo = repo,
            http = OkHttpClient(),
            route = route,
            requestedEffort = "high",
            task = AiTask.TRANSLATE,
            stillAssigned = { true },
            routeChanges = flowOf(true),
            transportForTest = { fake }
        )

        val collectJob = launch {
            val out = client.chatStream(listOf(ChatMessage(ChatRole.USER, "Hello")), emptyList(), ChatOptions()).toList()
            assertEquals("OK", out.filterIsInstance<ChatDelta.Text>().joinToString("") { it.text })
        }

        val init = kotlinx.coroutines.withTimeoutOrNull(10_000) { fake.sent.receive() }
            ?: error("Timed out waiting for initialize")
        fake.reply(init, """{"protocolVersion":1}""")
        val newSession = kotlinx.coroutines.withTimeoutOrNull(10_000) { fake.sent.receive() }
            ?: error("Timed out waiting for session/new")
        val optionsJson = """"configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"m1","options":[{"value":"m1"},{"value":"m2"}]},
          {"id":"effort","category":"thought_level","type":"select","currentValue":"medium","options":[{"value":"low"},{"value":"medium"},{"value":"high"}]},
          {"id":"mode","category":"mode","type":"select","currentValue":"ask","options":[{"value":"ask"},{"value":"bypass"}]}
        ]"""
        fake.reply(newSession, """{"sessionId":"task-1",$optionsJson}""")

        // Only model & effort profile defaults are sent; permission mode is skipped.
        val firstSet = kotlinx.coroutines.withTimeoutOrNull(10_000) { fake.sent.receive() }
            ?: error("Timed out waiting for first config set")
        assertEquals(JsonPrimitive("model"), firstSet["params"]!!.jsonObject["configId"])
        assertEquals(JsonPrimitive("m2"), firstSet["params"]!!.jsonObject["value"])
        fake.reply(firstSet, """{"configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"m2","options":[{"value":"m1"},{"value":"m2"}]},
          {"id":"effort","category":"thought_level","type":"select","currentValue":"medium","options":[{"value":"low"},{"value":"medium"},{"value":"high"}]},
          {"id":"mode","category":"mode","type":"select","currentValue":"ask","options":[{"value":"ask"},{"value":"bypass"}]}
        ]}""")

        val secondSet = kotlinx.coroutines.withTimeoutOrNull(10_000) { fake.sent.receive() }
            ?: error("Timed out waiting for second config set")
        assertEquals(JsonPrimitive("effort"), secondSet["params"]!!.jsonObject["configId"])
        assertEquals(JsonPrimitive("low"), secondSet["params"]!!.jsonObject["value"])
        fake.reply(secondSet, """{"configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"m2","options":[{"value":"m1"},{"value":"m2"}]},
          {"id":"effort","category":"thought_level","type":"select","currentValue":"low","options":[{"value":"low"},{"value":"medium"},{"value":"high"}]},
          {"id":"mode","category":"mode","type":"select","currentValue":"ask","options":[{"value":"ask"},{"value":"bypass"}]}
        ]}""")

        // Task-level effort overrides profile default effort before prompt.
        val thirdSet = kotlinx.coroutines.withTimeoutOrNull(10_000) { fake.sent.receive() }
            ?: error("Timed out waiting for third config set")
        assertEquals(JsonPrimitive("effort"), thirdSet["params"]!!.jsonObject["configId"])
        assertEquals(JsonPrimitive("high"), thirdSet["params"]!!.jsonObject["value"])
        fake.reply(thirdSet, """{"configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"m2","options":[{"value":"m1"},{"value":"m2"}]},
          {"id":"effort","category":"thought_level","type":"select","currentValue":"high","options":[{"value":"low"},{"value":"medium"},{"value":"high"}]},
          {"id":"mode","category":"mode","type":"select","currentValue":"ask","options":[{"value":"ask"},{"value":"bypass"}]}
        ]}""")

        val prompt = kotlinx.coroutines.withTimeoutOrNull(10_000) { fake.sent.receive() }
            ?: error("Timed out waiting for session/prompt")
        assertEquals(JsonPrimitive("session/prompt"), prompt["method"])
        fake.finish(prompt, "task-1", "OK")
        collectJob.join()
        assertFalse(fake.isOpen)
    } }

    @Test fun taskClientSkipsLivePermissionModeAndAbortsWhenStrictModelIsRejectedOrUnconfirmed() = runBlocking { withTimeout(15_000) {
        val context = mockk<Context>()
        every { context.getString(any()) } answers { "res:${firstArg<Int>()}" }
        val prefs = mockk<android.content.SharedPreferences>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { prefs.getString(any(), any()) } returns null
        every { prefs.getInt(any(), any()) } returns 0

        val connection = AcpConnectionConfig("c", "Bridge", "wss://fixture.test", AcpEndpointMode.BRIDGE)
        val profile = AcpAgentProfile("p", "c", "Agent", "fixture")
        val route = AcpBookRouteKey("p", "c", 0, 0)

        // (a) Persisted override has null category, but live remote option is a permission mode -> must be skipped.
        val disguisedModeState = MutableStateFlow(
            AcpPersistedState(
                connections = listOf(connection),
                profiles = listOf(profile),
                profileConfigOverrides = mapOf(
                    "p" to AcpBookRouteConfig(
                        route,
                        mapOf("approval_policy" to AcpBookConfigOverride("approval_policy", "bypass", category = null))
                    )
                )
            )
        )
        val repo1 = mockk<AcpRepository>()
        every { repo1.state } returns disguisedModeState
        coEvery { repo1.load() } answers { disguisedModeState.value }
        coEvery { repo1.snapshotRoute("p") } returns AcpRepository.RouteSnapshot(profile, connection, null)
        coEvery { repo1.markTaskSession(route, any()) } just Runs
        val fake1 = FakeTransport()
        val client1 = AcpTaskClient(context, repo1, OkHttpClient(), route, null, AiTask.TRANSLATE, { true }, flowOf(true), { fake1 })
        val job1 = launch {
            val out = client1.chatStream(listOf(ChatMessage(ChatRole.USER, "Hi")), emptyList(), ChatOptions()).toList()
            assertEquals("SAFE", out.filterIsInstance<ChatDelta.Text>().joinToString("") { it.text })
        }
        fake1.reply(fake1.sent.receive(), """{"protocolVersion":1}""")
        fake1.reply(fake1.sent.receive(), """{"sessionId":"t1","configOptions":[{"id":"approval_policy","category":"mode","type":"select","currentValue":"ask","options":[{"value":"ask"},{"value":"bypass"}]}]}""")
        val prompt1 = fake1.sent.receive()
        assertEquals(JsonPrimitive("session/prompt"), prompt1["method"])
        fake1.finish(prompt1, "t1", "SAFE")
        job1.join()

        // (b) Strict model override receives empty unconfirmed ACK -> must abort before sending prompt.
        val modelState = MutableStateFlow(
            AcpPersistedState(
                connections = listOf(connection),
                profiles = listOf(profile),
                profileConfigOverrides = mapOf(
                    "p" to AcpBookRouteConfig(
                        route,
                        mapOf("model" to AcpBookConfigOverride("model", "m2", category = "model"))
                    )
                )
            )
        )
        val repo2 = mockk<AcpRepository>()
        every { repo2.state } returns modelState
        coEvery { repo2.load() } answers { modelState.value }
        coEvery { repo2.snapshotRoute("p") } returns AcpRepository.RouteSnapshot(profile, connection, null)
        coEvery { repo2.markTaskSession(route, any()) } just Runs
        val fake2 = FakeTransport()
        val client2 = AcpTaskClient(context, repo2, OkHttpClient(), route, null, AiTask.TRANSLATE, { true }, flowOf(true), { fake2 })
        val result2 = async {
            runCatching { client2.chatStream(listOf(ChatMessage(ChatRole.USER, "Secret")), emptyList(), ChatOptions()).toList() }
        }
        fake2.reply(fake2.sent.receive(), """{"protocolVersion":1}""")
        fake2.reply(fake2.sent.receive(), """{"sessionId":"t2","configOptions":[{"id":"model","category":"model","type":"select","currentValue":"m1","options":[{"value":"m1"},{"value":"m2"}]}]}""")
        val setModel = fake2.sent.receive()
        assertEquals(JsonPrimitive("session/set_config_option"), setModel["method"])
        fake2.reply(setModel, "{}")
        assertTrue(result2.await().isFailure)
        assertFalse(fake2.isOpen)
        val trailing = generateSequence { fake2.sent.tryReceive().getOrNull() }.toList()
        assertTrue(trailing.none { it["method"] == JsonPrimitive("session/prompt") })
    } }

    @Test fun taskClientReverifiesModelAfterTaskEffortChangesFullConfig() = runBlocking { withTimeout(15_000) {
        val context = mockk<Context>()
        every { context.getString(any()) } answers { "res:${firstArg<Int>()}" }
        val prefs = mockk<android.content.SharedPreferences>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { prefs.getString(any(), any()) } returns null
        every { prefs.getInt(any(), any()) } returns 0

        val connection = AcpConnectionConfig("c", "Bridge", "wss://fixture.test", AcpEndpointMode.BRIDGE)
        val profile = AcpAgentProfile("p", "c", "Agent", "fixture")
        val route = AcpBookRouteKey("p", "c", 0, 0)
        val state = MutableStateFlow(
            AcpPersistedState(
                connections = listOf(connection),
                profiles = listOf(profile),
                profileConfigOverrides = mapOf(
                    "p" to AcpBookRouteConfig(route, mapOf("model" to AcpBookConfigOverride("model", "m2", category = "model")))
                )
            )
        )
        val repo = mockk<AcpRepository>()
        every { repo.state } returns state
        coEvery { repo.load() } answers { state.value }
        coEvery { repo.snapshotRoute("p") } returns AcpRepository.RouteSnapshot(profile, connection, null)
        coEvery { repo.markTaskSession(route, any()) } just Runs
        val fake = FakeTransport()
        val client = AcpTaskClient(context, repo, OkHttpClient(), route, "high", AiTask.TRANSLATE, { true }, flowOf(true), { fake })
        val result = async {
            runCatching { client.chatStream(listOf(ChatMessage(ChatRole.USER, "Secret")), emptyList(), ChatOptions()).toList() }
        }
        fake.reply(fake.sent.receive(), """{"protocolVersion":1}""")
        fake.reply(fake.sent.receive(), """{"sessionId":"t3","configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"m1","options":[{"value":"m1"},{"value":"m2"}]},
          {"id":"effort","category":"thought_level","type":"select","currentValue":"low","options":[{"value":"low"},{"value":"high"}]}
        ]}""")
        val setModel = fake.sent.receive()
        assertEquals(JsonPrimitive("model"), setModel["params"]!!.jsonObject["configId"])
        fake.reply(setModel, """{"configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"m2","options":[{"value":"m1"},{"value":"m2"}]},
          {"id":"effort","category":"thought_level","type":"select","currentValue":"low","options":[{"value":"low"},{"value":"high"}]}
        ]}""")
        val setEffort = fake.sent.receive()
        assertEquals(JsonPrimitive("effort"), setEffort["params"]!!.jsonObject["configId"])
        // Remote confirms high effort but silently reverts model from m2 back to m1.
        fake.reply(setEffort, """{"configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"m1","options":[{"value":"m1"},{"value":"m2"}]},
          {"id":"effort","category":"thought_level","type":"select","currentValue":"high","options":[{"value":"low"},{"value":"high"}]}
        ]}""")
        assertTrue(result.await().isFailure)
        assertFalse(fake.isOpen)
        val trailing = generateSequence { fake.sent.tryReceive().getOrNull() }.toList()
        assertTrue(trailing.none { it["method"] == JsonPrimitive("session/prompt") })
    } }

    @Test fun requestedModelReplacesProfileDefaultWithDifferentOptionIdAndAbortsOnRejectOrRouteChange() = runBlocking { withTimeout(15_000) {
        val context = mockk<Context>()
        every { context.getString(any()) } answers { "res:${firstArg<Int>()}" }
        val prefs = mockk<android.content.SharedPreferences>(relaxed = true)
        every { context.getSharedPreferences(any(), any()) } returns prefs
        every { prefs.getString(any(), any()) } returns null
        every { prefs.getInt(any(), any()) } returns 0

        val connection = AcpConnectionConfig("c", "Bridge", "wss://fixture.test", AcpEndpointMode.BRIDGE)
        val profile = AcpAgentProfile("p", "c", "Agent", "fixture")
        val route = AcpBookRouteKey("p", "c", 0, 0)
        val state = MutableStateFlow(
            AcpPersistedState(
                connections = listOf(connection),
                profiles = listOf(profile),
                profileConfigOverrides = mapOf(
                    "p" to AcpBookRouteConfig(
                        route,
                        mapOf("legacy_model" to AcpBookConfigOverride("legacy_model", "old-default", category = "model"))
                    )
                )
            )
        )
        val repo = mockk<AcpRepository>()
        every { repo.state } returns state
        coEvery { repo.load() } answers { state.value }
        coEvery { repo.snapshotRoute("p") } returns AcpRepository.RouteSnapshot(profile, connection, null)
        coEvery { repo.markTaskSession(route, any()) } just Runs

        val requested = AcpBookConfigOverride("model", "slot-pro", category = "model")

        // (a) requestedModel replaces profile default model across option IDs; old model is not sent.
        val fake1 = FakeTransport()
        val client1 = AcpTaskClient(
            context = context,
            repo = repo,
            http = OkHttpClient(),
            route = route,
            requestedEffort = null,
            task = AiTask.TRANSLATE,
            stillAssigned = { true },
            routeChanges = flowOf(true),
            transportForTest = { fake1 },
            requestedModel = requested
        )
        val job1 = launch {
            val out = client1.chatStream(listOf(ChatMessage(ChatRole.USER, "Hi")), emptyList(), ChatOptions()).toList()
            assertEquals("OK-PRO", out.filterIsInstance<ChatDelta.Text>().joinToString("") { it.text })
        }
        fake1.reply(fake1.sent.receive(), """{"protocolVersion":1}""")
        fake1.reply(fake1.sent.receive(), """{"sessionId":"rm-1","configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"m-base","options":[{"value":"m-base"},{"value":"slot-pro"}]}
        ]}""")
        val setModel1 = fake1.sent.receive()
        assertEquals(JsonPrimitive("model"), setModel1["params"]!!.jsonObject["configId"])
        assertEquals(JsonPrimitive("slot-pro"), setModel1["params"]!!.jsonObject["value"])
        fake1.reply(setModel1, """{"configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"slot-pro","options":[{"value":"m-base"},{"value":"slot-pro"}]}
        ]}""")
        val prompt1 = fake1.sent.receive()
        assertEquals(JsonPrimitive("session/prompt"), prompt1["method"])
        fake1.finish(prompt1, "rm-1", "OK-PRO")
        job1.join()

        // (b) Route change (e.g. sub-model edited mid-flight) aborts active turn before sending prompt.
        val routeChanges = MutableStateFlow(true)
        val fake2 = FakeTransport()
        val client2 = AcpTaskClient(
            context = context,
            repo = repo,
            http = OkHttpClient(),
            route = route,
            requestedEffort = null,
            task = AiTask.TRANSLATE,
            stillAssigned = { routeChanges.value },
            routeChanges = routeChanges,
            transportForTest = { fake2 },
            requestedModel = requested
        )
        val result2 = async {
            runCatching { client2.chatStream(listOf(ChatMessage(ChatRole.USER, "Secret")), emptyList(), ChatOptions()).toList() }
        }
        fake2.reply(fake2.sent.receive(), """{"protocolVersion":1}""")
        fake2.reply(fake2.sent.receive(), """{"sessionId":"rm-2","configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"m-base","options":[{"value":"m-base"},{"value":"slot-pro"}]}
        ]}""")
        val setModel2 = fake2.sent.receive()
        routeChanges.value = false
        fake2.reply(setModel2, """{"configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"slot-pro","options":[{"value":"m-base"},{"value":"slot-pro"}]}
        ]}""")
        assertTrue(result2.await().isFailure)
        assertFalse(fake2.isOpen)
        val trailing2 = generateSequence { fake2.sent.tryReceive().getOrNull() }.toList()
        assertTrue(trailing2.none { it["method"] == JsonPrimitive("session/prompt") })

        // (c) Following profile default model aborts when profile default model changes mid-turn,
        // while changing an unrelated non-model profile setting does not abort.
        val modelA = AcpBookConfigOverride("model", "m-a", category = "model")
        val modelB = AcpBookConfigOverride("model", "m-b", category = "model")
        val concise = AcpBookConfigOverride("concise", "true", valueType = AcpConfigValueType.BOOLEAN)
        state.value = AcpPersistedState(
            connections = listOf(connection),
            profiles = listOf(profile),
            profileConfigOverrides = mapOf("p" to AcpBookRouteConfig(route, mapOf("model" to modelA)))
        )
        val fake3 = FakeTransport()
        val client3 = AcpTaskClient(context, repo, OkHttpClient(), route, null, AiTask.TRANSLATE, { true }, flowOf(true), { fake3 })
        val result3 = async {
            runCatching { client3.chatStream(listOf(ChatMessage(ChatRole.USER, "Secret")), emptyList(), ChatOptions()).toList() }
        }
        fake3.reply(fake3.sent.receive(), """{"protocolVersion":1}""")
        fake3.reply(fake3.sent.receive(), """{"sessionId":"rm-3","configOptions":[
          {"id":"model","category":"model","type":"select","currentValue":"m-a","options":[{"value":"m-a"},{"value":"m-b"}]}
        ]}""")
        val prompt3 = fake3.sent.receive()
        assertEquals(JsonPrimitive("session/prompt"), prompt3["method"])
        state.value = state.value.copy(
            profileConfigOverrides = mapOf("p" to AcpBookRouteConfig(route, mapOf("model" to modelA, "concise" to concise)))
        )
        assertTrue(result3.isActive)
        state.value = state.value.copy(
            profileConfigOverrides = mapOf("p" to AcpBookRouteConfig(route, mapOf("model" to modelB, "concise" to concise)))
        )
        assertTrue(result3.await().isFailure)
        assertFalse(fake3.isOpen)
    } }
}
