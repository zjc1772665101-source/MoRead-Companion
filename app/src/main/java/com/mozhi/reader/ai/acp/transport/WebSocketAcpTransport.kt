package com.mozhi.reader.ai.acp.transport

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class WebSocketAcpTransport(
    private val client: WebSocket.Factory,
    private val url: String,
    private val token: String?,
    private val enableResume: Boolean = false,
    private val initialResumeToken: String? = null,
    private val resumeLastSeq: Long = 0L
) : AcpTransport {
    private val frames = Channel<String>(256)
    private val eventChannel = Channel<AcpTransportEvent>(4)
    private val ended = AtomicBoolean()
    private val frameSeq = AtomicLong(0L)
    override val incomingFrames = frames.receiveAsFlow()
    override val events = eventChannel.receiveAsFlow()
    @Volatile override var supportsBookLookupV1 = false
        private set
    @Volatile override var supportsLibraryLookupV1 = false
        private set
    @Volatile override var supportsBridgeResumeV1 = false
        private set
    @Volatile override var resumeToken: String? = null
        private set
    @Volatile override var resumeAttached = false
        private set
    override val receivedFrameSeq: Long get() = frameSeq.get()
    @Volatile private var socket: WebSocket? = null
    @Volatile override var isOpen = false
        private set

    override suspend fun connect(): Unit = suspendCancellableCoroutine { continuation ->
        check(!ended.get())
        val request = try {
            Request.Builder().url(url).apply {
                if (!token.isNullOrBlank()) header("Authorization", "Bearer ${token.trim()}")
                if (!initialResumeToken.isNullOrBlank()) {
                    header("X-MoRead-Resume-Token", initialResumeToken)
                    header("X-MoRead-Last-Seq", resumeLastSeq.coerceAtLeast(0L).toString())
                } else if (enableResume) {
                    header("X-MoRead-Resume-Mode", "1")
                }
            }.build()
        } catch (_: IllegalArgumentException) {
            continuation.resumeWithException(IllegalArgumentException("Invalid ACP connection settings"))
            return@suspendCancellableCoroutine
        }
        val ws = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                supportsBookLookupV1 = response.headers.values("X-MoRead-Book-Lookup") == listOf("1")
                supportsLibraryLookupV1 = response.headers.values("X-MoRead-Library-Lookup") == listOf("1")
                supportsBridgeResumeV1 = response.headers.values("X-MoRead-Resume") == listOf("1")
                resumeToken = response.header("X-MoRead-Resume-Token")?.takeIf(String::isNotBlank)
                resumeAttached = response.header("X-MoRead-Resume-Status") == "attached"
                if (!initialResumeToken.isNullOrBlank() && (!resumeAttached || resumeToken.isNullOrBlank())) {
                    webSocket.close(1000, "Resume handshake invalid")
                    finish(AcpTransportEvent.Failed("Resume handshake invalid"))
                    if (continuation.isActive) continuation.resumeWithException(IllegalStateException("Resume handshake invalid"))
                    return
                }
                isOpen = true
                if (ended.get() || !continuation.isActive) {
                    isOpen = false
                    webSocket.cancel()
                    if (continuation.isActive) continuation.resumeWithException(IllegalStateException("WebSocket connection closed"))
                    return
                }
                eventChannel.trySend(AcpTransportEvent.Opened)
                continuation.resume(Unit)
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!isOpen) return
                if (text.length > MAX_FRAME_CHARS || frames.trySend(text).isFailure) {
                    if (finish(AcpTransportEvent.Failed("Frame queue overflow"))) {
                        webSocket.close(1009, "Frame queue overflow")
                    }
                    return
                }
                frameSeq.incrementAndGet()
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finish(AcpTransportEvent.Closed(code, "connection closed"))
                if (continuation.isActive) continuation.resumeWithException(IllegalStateException("WebSocket connection closed"))
            }
            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) { webSocket.close(code, null) }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val cause = response?.let { com.mozhi.reader.ai.acp.protocol.AcpHttpException(it.code) }
                    ?: IllegalStateException("WebSocket connection failed")
                finish(AcpTransportEvent.Failed("WebSocket connection failed", cause))
                if (continuation.isActive) continuation.resumeWithException(cause)
            }
        })
        socket = ws
        if (ended.get()) socket = null
        continuation.invokeOnCancellation {
            finish(AcpTransportEvent.Closed(1000, "connection closed"))
            ws.cancel()
        }
    }

    private fun finish(event: AcpTransportEvent): Boolean {
        if (!ended.compareAndSet(false, true)) return false
        isOpen = false
        frames.close()
        eventChannel.trySend(event)
        eventChannel.close()
        return true
    }

    override suspend fun send(text: String) { check(isOpen && socket?.send(text) == true) { "WebSocket is not open" } }

    override suspend fun close(code: Int, reason: String) {
        if (finish(AcpTransportEvent.Closed(code, "connection closed"))) socket?.close(code, reason)
        socket = null
    }

    private companion object { const val MAX_FRAME_CHARS = 4 * 1024 * 1024 }
}
