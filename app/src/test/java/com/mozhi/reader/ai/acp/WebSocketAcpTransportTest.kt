package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.acp.transport.AcpTransportEvent
import com.mozhi.reader.ai.acp.transport.WebSocketAcpTransport
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot
import io.mockk.verify
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.test.runTest
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.junit.Assert.*
import org.junit.Test

class WebSocketAcpTransportTest {
    @Test fun oversizedFrameClosesWithFailure() = checkOverflow { listener, socket ->
        listener.onMessage(socket, "x".repeat(4 * 1024 * 1024 + 1))
    }

    @Test fun saturatedQueueClosesWithoutWaitingForAConsumer() = checkOverflow { listener, socket ->
        repeat(257) { listener.onMessage(socket, "frame") }
    }

    private fun checkOverflow(fill: (WebSocketListener, WebSocket) -> Unit) = runTest {
        val captured = slot<WebSocketListener>()
        val factory = mockk<WebSocket.Factory>()
        val socket = mockk<WebSocket>()
        every { factory.newWebSocket(any(), capture(captured)) } returns socket
        every { socket.close(any(), any()) } returns true
        val transport = WebSocketAcpTransport(factory, "wss://fixture.test", null)
        val connect = async(start = CoroutineStart.UNDISPATCHED) { transport.connect() }
        captured.captured.onOpen(socket, Response.Builder().request(Request.Builder().url("https://fixture.test").build())
            .protocol(Protocol.HTTP_1_1).code(101).message("Switching Protocols")
            .header("X-MoRead-Book-Lookup", "1").build())
        connect.await()
        assertTrue(transport.supportsBookLookupV1)
        fill(captured.captured, socket)
        assertFalse(transport.isOpen)
        assertEquals(listOf(AcpTransportEvent.Opened, AcpTransportEvent.Failed("Frame queue overflow")), transport.events.toList())
        verify(exactly = 1) { socket.close(1009, "Frame queue overflow") }
    }
}
