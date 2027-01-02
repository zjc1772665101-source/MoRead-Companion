package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.acp.protocol.*
import com.mozhi.reader.core.acp.AcpConfigValueType
import com.mozhi.reader.ai.acp.transport.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import okhttp3.ResponseBody.Companion.toResponseBody

@OptIn(ExperimentalCoroutinesApi::class)
class AcpClientTest {
    private class Fake : AcpTransport {
        val input = Channel<String>(Channel.UNLIMITED); val event = Channel<AcpTransportEvent>(Channel.UNLIMITED); val sent = Channel<JsonObject>(Channel.UNLIMITED)
        override val incomingFrames = input.receiveAsFlow(); override val events = event.receiveAsFlow(); override var isOpen = true
        var closed: Pair<Int, String>? = null
        override suspend fun connect() {}
        override suspend fun send(text: String) { sent.send(Json.parseToJsonElement(text).jsonObject) }
        override suspend fun close(code: Int, reason: String) {
            closed = code to reason
            isOpen = false
            input.close()
            event.close()
        }
    }
    @Test fun outOfOrderAndPermission() = runTest {
        val fake = Fake(); val client = AcpClient(fake, backgroundScope)
        val a = async { client.newSession() }; val b = async { client.prompt("s", "hello") }
        val one = fake.sent.receive(); val two = fake.sent.receive()
        val permission = async { client.serverRequests.first() }; runCurrent()
        fake.input.send("""{"jsonrpc":"2.0","id":99,"method":"session/request_permission","params":{"sessionId":"s"}}""")
        val request = permission.await(); client.respond(request.id, permissionOutcomeJson(AcpPermissionOutcome.Cancelled)); assertEquals(JsonPrimitive(99), fake.sent.receive()["id"])
        fake.input.send("""{"jsonrpc":"2.0","id":${two["id"]},"result":{"value":"two"}}""")
        fake.input.send("""{"jsonrpc":"2.0","id":${one["id"]},"result":{"value":"one"}}""")
        assertEquals("one", a.await()["value"]?.jsonPrimitive?.content); assertEquals("two", b.await()["value"]?.jsonPrimitive?.content)
        client.cancel("s"); assertNull(fake.sent.receive()["id"])
        fake.input.send("""{"jsonrpc":"2.0","id":100,"method":"unknown","params":{}}""")
        assertEquals(-32601, fake.sent.receive()["error"]?.jsonObject?.get("code")?.jsonPrimitive?.int)
        client.close()
    }
    @Test fun discoveryHttpFailuresRemainActionableAndSanitized() = runBlocking {
        for (status in listOf(401, 403, 503)) {
            val http = okhttp3.OkHttpClient.Builder().addInterceptor { chain ->
                okhttp3.Response.Builder().request(chain.request()).protocol(okhttp3.Protocol.HTTP_1_1)
                    .code(status).message("private upstream detail").body("fixture".toResponseBody()).build()
            }.build()
            val error = AcpBridgeDiscoveryClient(http).discoverAgents("https://example.test", null, false).exceptionOrNull()!!
            assertEquals(if (status == 503) AcpErrorKind.UNAVAILABLE else AcpErrorKind.ACCESS_DENIED, error.acpKind())
            assertFalse(error.message.orEmpty().contains("private"))
        }
    }
    @Test fun disconnectFailsPending() = runTest {
        val fake = Fake(); val client = AcpClient(fake, backgroundScope)
        val waiting = async { runCatching { client.newSession() } }; val another = async { runCatching { client.prompt("s", "text") } }
        fake.sent.receive(); fake.sent.receive()
        fake.event.send(AcpTransportEvent.Failed("failed")); assertTrue(waiting.await().isFailure); assertTrue(another.await().isFailure); client.close()
    }
    @Test fun configValueUsesItsJsonType() = runTest {
        val fake = Fake(); val client = AcpClient(fake, backgroundScope)
        val boolean = async { client.setConfigOption("s", "flag", "true", AcpConfigValueType.BOOLEAN) }
        val b = fake.sent.receive(); assertEquals(JsonPrimitive(true), b["params"]!!.jsonObject["value"])
        fake.input.send("""{"jsonrpc":"2.0","id":${b["id"]},"result":{}}"""); boolean.await()
        val select = async { client.setConfigOption("s", "model", "true") }
        val s = fake.sent.receive(); assertEquals(JsonPrimitive("true"), s["params"]!!.jsonObject["value"])
        fake.input.send("""{"jsonrpc":"2.0","id":${s["id"]},"result":{}}"""); select.await(); client.close()
    }
    @Test fun controlRequestTimesOutAndCleansPending() = runTest {
        val fake = Fake(); val client = AcpClient(fake, backgroundScope, controlTimeoutMs = 25)
        val result = async { runCatching { client.newSession() } }
        fake.sent.receive(); assertEquals(1, client.pendingRequestCount)
        advanceTimeBy(26); runCurrent()
        assertTrue(result.await().exceptionOrNull()?.message?.contains("timed out") == true)
        assertEquals(0, client.pendingRequestCount); client.close()
    }

    @Test fun permissionOverflowFailsPendingAndClosesTransport() = runTest {
        val fake = Fake()
        val client = AcpClient(fake, backgroundScope)
        val errorEvent = async(start = CoroutineStart.UNDISPATCHED) { client.events.first() }
        val waiting = async { runCatching { client.newSession() } }
        fake.sent.receive()
        repeat(65) { index ->
            fake.input.send("""{"jsonrpc":"2.0","id":${100 + index},"method":"session/request_permission","params":{"sessionId":"s"}}""")
        }
        assertEquals("Client queue overflow", waiting.await().exceptionOrNull()?.message)
        assertEquals(AcpTransportEvent.Failed("Client queue overflow"), errorEvent.await())
        assertEquals(1009 to "Client queue overflow", fake.closed)
        assertEquals(0, client.pendingRequestCount)
    }

    @Test fun notificationOverflowClosesEvenWhileDeliveryAndBarrierAreBlocked() = runTest {
        val fake = Fake()
        val client = AcpClient(fake, backgroundScope)
        client.notificationHandler = { awaitCancellation() }
        val errorEvent = async(start = CoroutineStart.UNDISPATCHED) { client.events.first() }
        val waiting = async { runCatching { client.prompt("s", "fixture") } }
        fake.sent.receive()
        val notice = """{"jsonrpc":"2.0","method":"session/update","params":{}}"""
        fake.input.send(notice)
        runCurrent()
        repeat(1024) { fake.input.send(notice) }
        runCurrent()
        val barrier = async { runCatching { client.awaitNotifications() } }
        runCurrent()
        assertFalse(barrier.isCompleted)
        fake.input.send(notice)
        assertEquals("Client queue overflow", waiting.await().exceptionOrNull()?.message)
        assertEquals("Client queue overflow", barrier.await().exceptionOrNull()?.message)
        assertEquals(AcpTransportEvent.Failed("Client queue overflow"), errorEvent.await())
        assertEquals(1009 to "Client queue overflow", fake.closed)
    }

    @Test fun aBarrierWaitsForCapacityAndFlushesEveryAcceptedNotification() = runTest {
        val fake = Fake()
        val client = AcpClient(fake, backgroundScope)
        val release = CompletableDeferred<Unit>()
        var delivered = 0
        client.notificationHandler = { release.await(); delivered++ }
        val notice = """{"jsonrpc":"2.0","method":"session/update","params":{}}"""
        fake.input.send(notice)
        runCurrent()
        repeat(1024) { fake.input.send(notice) }
        runCurrent()
        val barrier = async { client.awaitNotifications() }
        runCurrent()
        assertFalse(barrier.isCompleted)
        release.complete(Unit)
        barrier.await()
        assertEquals(1025, delivered)
        assertTrue(fake.isOpen)
        client.close()
    }

    @Test fun remoteGracefulCloseDrainsTailChunkAndPromptResponse() = runTest {
        val fake = Fake()
        val client = AcpClient(fake, backgroundScope)
        val receivedChunks = mutableListOf<String>()
        client.notificationHandler = { n ->
            if (n.method == "session/update") {
                val update = (n.params as? JsonObject)?.obj("update")
                if (update?.string("sessionUpdate") == "agent_message_chunk") {
                    receivedChunks += update.obj("content")?.string("text").orEmpty()
                }
            }
        }
        val promptJob = async { client.prompt("s", "hi") }
        val sentPrompt = fake.sent.receive()
        // Enqueue tail chunk + final RPC response, then close transport before client drains.
        fake.input.send("""{"jsonrpc":"2.0","method":"session/update","params":{"sessionId":"s","update":{"sessionUpdate":"agent_message_chunk","content":{"type":"text","text":"final tail"}}}}""")
        fake.input.send("""{"jsonrpc":"2.0","id":${sentPrompt["id"]},"result":{"stopReason":"end_turn"}}""")
        fake.isOpen = false
        fake.input.close()
        fake.event.send(AcpTransportEvent.Closed(1000, "done"))
        fake.event.close()

        val result = promptJob.await()
        assertEquals(JsonPrimitive("end_turn"), result["stopReason"])
        assertEquals(listOf("final tail"), receivedChunks)
    }
}
