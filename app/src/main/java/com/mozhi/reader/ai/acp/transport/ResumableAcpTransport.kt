package com.mozhi.reader.ai.acp.transport

import com.mozhi.reader.ai.acp.protocol.AcpHttpException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * Wraps a Bridge WebSocket connection with bounded backoff reattachment using rolling resume tokens.
 * Never re-sends prompts automatically; only buffers a small number of control frames during drop.
 */
class ResumableAcpTransport(
    parentScope: CoroutineScope,
    private val socketFactory: (enableResume: Boolean, resumeToken: String?, lastSeq: Long) -> AcpTransport,
    private val backoffsMs: List<Long> = listOf(1_000L, 2_000L, 4_000L)
) : AcpTransport {
    private val job = SupervisorJob(parentScope.coroutineContext[Job])
    private val scope = CoroutineScope(parentScope.coroutineContext + job)
    private val frames = Channel<String>(256)
    private val eventChannel = Channel<AcpTransportEvent>(16)
    private val closedByClient = AtomicBoolean(false)
    private val terminated = AtomicBoolean(false)
    private val reconnecting = AtomicBoolean(false)
    private val reconnectEpoch = AtomicLong(0L)
    private val stateLock = Any()
    private val seq = AtomicLong(0L)
    private val outboundQueue = ArrayDeque<String>()
    private val nudgeSignal = AtomicReference<CompletableDeferred<Unit>?>(null)

    @Volatile private var activeSocket: AcpTransport? = null
    @Volatile private var activeToken: String? = null
    @Volatile private var pumpJob: Job? = null
    @Volatile private var reconnectJob: Job? = null
    @Volatile override var supportsBookLookupV1: Boolean = false
        private set
    @Volatile override var supportsLibraryLookupV1: Boolean = false
        private set
    @Volatile override var supportsBridgeResumeV1: Boolean = false
        private set
    override val resumeToken: String? get() = activeToken
    override val resumeAttached: Boolean get() = activeSocket?.resumeAttached == true
    override val receivedFrameSeq: Long get() = seq.get()
    override val isOpen: Boolean get() = !terminated.get() && !closedByClient.get()
    override val incomingFrames: Flow<String> = frames.receiveAsFlow()
    override val events: Flow<AcpTransportEvent> = eventChannel.receiveAsFlow()

    override suspend fun connect() {
        val initial = socketFactory(true, null, 0L)
        val installed = synchronized(stateLock) {
            if (terminated.get() || closedByClient.get()) {
                false
            } else {
                activeSocket = initial
                true
            }
        }
        if (!installed) {
            withContext(NonCancellable) { runCatching { initial.close(1000, "client_close") } }
            throw IllegalStateException("Transport closed")
        }
        try {
            initial.connect()
        } catch (e: Throwable) {
            terminate(AcpTransportEvent.Failed("WebSocket connection failed", e))
            throw e
        }
        val activeAfterConnect = synchronized(stateLock) {
            if (closedByClient.get() || terminated.get() || activeSocket !== initial) {
                if (activeSocket === initial) activeSocket = null
                false
            } else {
                supportsBookLookupV1 = initial.supportsBookLookupV1
                supportsLibraryLookupV1 = initial.supportsLibraryLookupV1
                supportsBridgeResumeV1 = initial.supportsBridgeResumeV1
                activeToken = initial.resumeToken
                true
            }
        }
        if (!activeAfterConnect) {
            withContext(NonCancellable) { runCatching { initial.close(1000, "client_close") } }
            throw IllegalStateException("Transport closed")
        }
        eventChannel.trySend(AcpTransportEvent.Opened)
        startPumping(initial)
    }

    private fun startPumping(socket: AcpTransport) {
        pumpJob?.cancel()
        pumpJob = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            val frameCollector = launch(start = CoroutineStart.UNDISPATCHED) {
                socket.incomingFrames.collect { text ->
                    if (terminated.get() || closedByClient.get() || activeSocket !== socket) return@collect
                    if (frames.trySend(text).isFailure) {
                        terminate(AcpTransportEvent.Failed("Frame queue overflow"))
                        withContext(NonCancellable) { runCatching { socket.close(1009, "Frame queue overflow") } }
                        return@collect
                    }
                    seq.incrementAndGet()
                }
            }
            var terminalEvent: AcpTransportEvent? = null
            try {
                terminalEvent = socket.events.firstOrNull { event ->
                    activeSocket === socket && (event is AcpTransportEvent.Closed || event is AcpTransportEvent.Failed)
                }
            } finally {
                if (!terminated.get() && !closedByClient.get() && activeSocket === socket) {
                    withTimeoutOrNull(500L) { frameCollector.join() }
                }
                frameCollector.cancel()
            }
            if (closedByClient.get() || terminated.get() || activeSocket !== socket) return@launch
            val token = activeToken
            if (supportsBridgeResumeV1 && !token.isNullOrBlank() && backoffsMs.isNotEmpty() &&
                !(terminalEvent is AcpTransportEvent.Closed && terminalEvent.code == 1000) &&
                !(terminalEvent is AcpTransportEvent.Failed && terminalEvent.cause.isNonRetryable())) {
                scheduleReconnect(terminalEvent ?: AcpTransportEvent.Failed("WebSocket connection lost"))
            } else {
                terminate(terminalEvent ?: AcpTransportEvent.Closed(1006, "connection closed"), drainFrames = true)
            }
        }
    }

    private fun Throwable?.isNonRetryable(): Boolean =
        this is AcpHttpException && status in setOf(401, 403, 410)

    private fun scheduleReconnect(lastFailure: AcpTransportEvent) {
        val epoch = synchronized(stateLock) {
            if (reconnecting.get() || closedByClient.get() || terminated.get()) return
            reconnecting.set(true)
            reconnectEpoch.incrementAndGet()
        }
        reconnectJob = scope.launch {
            var finalFailure: Throwable? = (lastFailure as? AcpTransportEvent.Failed)?.cause
            try {
                for ((index, delayMs) in backoffsMs.withIndex()) {
                    if (closedByClient.get() || terminated.get()) return@launch
                    val attempt = index + 1
                    eventChannel.trySend(AcpTransportEvent.Reconnecting(attempt, backoffsMs.size))
                    val wake = CompletableDeferred<Unit>()
                    val installed = synchronized(stateLock) {
                        if (reconnectEpoch.get() == epoch && !closedByClient.get() && !terminated.get()) {
                            nudgeSignal.set(wake)
                            true
                        } else {
                            false
                        }
                    }
                    if (!installed) return@launch
                    withTimeoutOrNull(delayMs) { wake.await() }
                    synchronized(stateLock) {
                        if (reconnectEpoch.get() == epoch) nudgeSignal.compareAndSet(wake, null)
                    }
                    if (closedByClient.get() || terminated.get()) return@launch
                    val token = activeToken ?: break
                    val next = socketFactory(false, token, seq.get())
                    try {
                        next.connect()
                        if (!next.resumeAttached || next.resumeToken.isNullOrBlank()) {
                            runCatching { next.close(1000, "Resume handshake invalid") }
                            finalFailure = IllegalStateException("Resume handshake invalid")
                            break
                        }
                        // Rotate activeToken atomically under stateLock only while this epoch is
                        // still live; stale/closed reconnects close `next` outside the lock.
                        val validAtHandshake = synchronized(stateLock) {
                            if (closedByClient.get() || terminated.get() || reconnectEpoch.get() != epoch) {
                                false
                            } else {
                                activeToken = next.resumeToken
                                true
                            }
                        }
                        if (!validAtHandshake) {
                            withContext(NonCancellable) { runCatching { next.close(1000, "client_close") } }
                            return@launch
                        }
                        var staleOrClosed = false
                        while (true) {
                            val head = synchronized(stateLock) {
                                if (closedByClient.get() || terminated.get() || reconnectEpoch.get() != epoch) {
                                    staleOrClosed = true
                                    null
                                } else if (outboundQueue.isEmpty()) {
                                    activeSocket = next
                                    reconnecting.set(false)
                                    null
                                } else {
                                    outboundQueue.first()
                                }
                            } ?: break
                            next.send(head)
                            synchronized(stateLock) {
                                if (outboundQueue.firstOrNull() === head) outboundQueue.removeFirst()
                            }
                        }
                        if (staleOrClosed) {
                            withContext(NonCancellable) { runCatching { next.close(1000, "client_close") } }
                            return@launch
                        }
                        eventChannel.trySend(AcpTransportEvent.Resumed)
                        startPumping(next)
                        return@launch
                    } catch (e: CancellationException) {
                        withContext(NonCancellable) { runCatching { next.close(1000, "client_close") } }
                        throw e
                    } catch (e: Throwable) {
                        finalFailure = e
                        withContext(NonCancellable) { runCatching { next.close(1000, "retry") } }
                        if (e.isNonRetryable()) break
                    }
                }
                terminate(AcpTransportEvent.Failed("ACP resume failed", finalFailure), drainFrames = true)
            } finally {
                synchronized(stateLock) {
                    if (reconnectEpoch.get() == epoch) {
                        reconnecting.set(false)
                        nudgeSignal.getAndSet(null)?.cancel()
                    }
                }
            }
        }
    }

    override fun nudgeReconnect() {
        synchronized(stateLock) {
            nudgeSignal.get()
        }?.complete(Unit)
    }

    override suspend fun send(text: String) {
        check(isOpen) { "WebSocket is not open" }
        val socketToUse = synchronized(stateLock) {
            if (!isOpen) error("WebSocket is not open")
            if (reconnecting.get()) {
                check(outboundQueue.size < MAX_OUTBOUND_BUFFER) { "Outbound queue full while reconnecting" }
                outboundQueue.addLast(text)
                null
            } else {
                activeSocket
            }
        }
        if (socketToUse == null) return
        if (socketToUse.isOpen) {
            try {
                socketToUse.send(text)
                return
            } catch (e: IllegalStateException) {
                val buffered = synchronized(stateLock) {
                    if (reconnecting.get() && isOpen) {
                        check(outboundQueue.size < MAX_OUTBOUND_BUFFER) { "Outbound queue full while reconnecting" }
                        outboundQueue.addLast(text)
                        true
                    } else {
                        false
                    }
                }
                if (buffered) return
                throw e
            }
        }
        val buffered = synchronized(stateLock) {
            if (reconnecting.get() && isOpen) {
                check(outboundQueue.size < MAX_OUTBOUND_BUFFER) { "Outbound queue full while reconnecting" }
                outboundQueue.addLast(text)
                true
            } else {
                false
            }
        }
        if (!buffered) error("WebSocket is not open")
    }

    private fun terminate(event: AcpTransportEvent, drainFrames: Boolean = false): Boolean {
        if (!terminated.compareAndSet(false, true)) return false
        val wake = synchronized(stateLock) {
            outboundQueue.clear()
            reconnectEpoch.incrementAndGet()
            reconnecting.set(false)
            nudgeSignal.getAndSet(null)
        }
        wake?.cancel()
        if (drainFrames) {
            frames.close()
        } else {
            frames.cancel()
        }
        eventChannel.trySend(event)
        eventChannel.close()
        reconnectJob?.cancel()
        pumpJob?.cancel()
        if (!drainFrames) job.cancel()
        return true
    }

    override suspend fun close(code: Int, reason: String) {
        val (socket, wake) = synchronized(stateLock) {
            closedByClient.set(true)
            reconnectEpoch.incrementAndGet()
            reconnecting.set(false)
            outboundQueue.clear()
            val s = activeSocket
            activeSocket = null
            activeToken = null
            s to nudgeSignal.getAndSet(null)
        }
        wake?.complete(Unit)
        terminate(AcpTransportEvent.Closed(code, "connection closed"))
        withContext(NonCancellable) {
            runCatching { socket?.close(code, reason) }
        }
    }

    private companion object {
        const val MAX_OUTBOUND_BUFFER = 32
    }
}
