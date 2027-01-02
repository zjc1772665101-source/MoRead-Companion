package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.acp.protocol.*
import com.mozhi.reader.ai.acp.transport.*
import com.mozhi.reader.core.acp.AcpConfigValueType
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*

data class AcpClientNotification(val method: String, val params: JsonElement?)
class AcpClient(private val transport: AcpTransport, scope: CoroutineScope, private val controlTimeoutMs: Long = 30_000L) {
    private val job = SupervisorJob(scope.coroutineContext[Job])
    private val clientScope = CoroutineScope(scope.coroutineContext + job)
    private val ids = AtomicLong()
    private val pending = ConcurrentHashMap<JsonPrimitive, CompletableDeferred<JsonElement?>>()
    private val _notifications = MutableSharedFlow<AcpClientNotification>(extraBufferCapacity = 256)
    val notifications: SharedFlow<AcpClientNotification> = _notifications.asSharedFlow()
    // Requests require exactly one reply. Unlike a hot SharedFlow, this preserves requests during
    // the short handoff between the pre-session and active-session consumer.
    private val requestQueue = Channel<AcpIncomingFrame.ServerRequest>(64)
    val serverRequests: Flow<AcpIncomingFrame.ServerRequest> = requestQueue.receiveAsFlow()
    private val _events = MutableSharedFlow<AcpTransportEvent>(extraBufferCapacity = 16)
    val events: SharedFlow<AcpTransportEvent> = _events.asSharedFlow()
    internal val supportsBookLookupV1: Boolean get() = transport.supportsBookLookupV1
    internal val supportsLibraryLookupV1: Boolean get() = transport.supportsLibraryLookupV1
    internal val supportsBridgeResumeV1: Boolean get() = transport.supportsBridgeResumeV1
    private data class NotificationWork(val notification: AcpClientNotification? = null, val barrier: CompletableDeferred<Unit>? = null)
    private val notificationQueue = Channel<NotificationWork>(1024)
    private class Closed(val failure: IllegalStateException, val closingTransport: Boolean)
    private val closed = AtomicReference<Closed?>()
    private val draining = java.util.concurrent.atomic.AtomicBoolean(false)
    private val notificationWorkerJob: Job
    private val frameReaderJob: Job
    @Volatile var notificationHandler: (suspend (AcpClientNotification) -> Unit)? = null
    @Volatile private var readerTools: AcpBookToolTurn? = null
    internal fun attachBookTurn(turn: AcpBookToolTurn) { check(readerTools == null); readerTools = turn }
    internal fun retireBookTurn() { val t = readerTools; readerTools = null; t?.close() }
    init {
        notificationWorkerJob = clientScope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                for (work in notificationQueue) {
                    work.notification?.let { notificationHandler?.invoke(it); _notifications.emit(it) }
                    work.barrier?.complete(Unit)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                failConnection(1011, "ACP notification handling failed")
            }
        }
        frameReaderJob = clientScope.launch(start = CoroutineStart.UNDISPATCHED) { transport.incomingFrames.collect { text ->
            if (closed.get() != null) return@collect
            val frame = runCatching { parseAcpFrame(text) }.getOrNull() ?: return@collect
            when (frame) {
                is AcpIncomingFrame.Response -> pending.remove(frame.id)?.let { if (frame.error != null) it.completeExceptionally(AcpRpcException(frame.error)) else it.complete(frame.result) }
                is AcpIncomingFrame.Notification -> if (frame.method == "_mozhi/book-tools/cancel") {
                    (frame.params as? JsonObject)?.let { readerTools?.cancel(it) }
                } else if (!draining.get() && notificationQueue.trySend(NotificationWork(AcpClientNotification(frame.method, frame.params))).isFailure) {
                    overflow()
                }
                is AcpIncomingFrame.ServerRequest -> {
                    val turn = readerTools
                    val params = frame.params as? JsonObject
                    when {
                        frame.method == "session/request_permission" -> if (requestQueue.trySend(frame).isFailure) overflow()
                        frame.method == "_mozhi/book-tools/call" && turn != null && params != null -> turn.receive(frame.id, params, ::respond)
                        else -> respondError(frame.id, -32601, "Method not found")
                    }
                }
            }
        } }
        clientScope.launch(start = CoroutineStart.UNDISPATCHED) { transport.events.collect { event ->
            if (event is AcpTransportEvent.Opened || event is AcpTransportEvent.Reconnecting || event is AcpTransportEvent.Resumed) {
                _events.tryEmit(event)
            } else {
                if (closed.get() != null) return@collect
                if (!transport.isOpen) {
                    withTimeoutOrNull(500L) { frameReaderJob.join() }
                    draining.set(true)
                    notificationQueue.close()
                    withTimeoutOrNull(500L) { notificationWorkerJob.join() }
                }
                if (terminate("ACP connection closed")) {
                    _events.tryEmit(event)
                    job.cancel()
                }
            }
        } }
    }
    private fun terminate(reason: String, closingTransport: Boolean = false): Boolean {
        val failure = IllegalStateException(reason)
        if (!closed.compareAndSet(null, Closed(failure, closingTransport))) return false
        pending.values.forEach { it.completeExceptionally(failure) }
        pending.clear()
        notificationQueue.cancel(CancellationException(reason))
        requestQueue.cancel()
        retireBookTurn()
        return true
    }

    private suspend fun overflow() = failConnection(1009, "Client queue overflow")

    private suspend fun failConnection(code: Int, reason: String) {
        if (!terminate(reason, closingTransport = true)) return
        _events.tryEmit(AcpTransportEvent.Failed(reason))
        try {
            withContext(NonCancellable) { runCatching { transport.close(code, reason) } }
        } finally {
            job.cancel()
        }
    }
    suspend fun connect() { try { withTimeout(controlTimeoutMs) { transport.connect() } } catch (e: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); throw IllegalStateException("ACP handshake timed out", e) } }
    suspend fun awaitNotifications() {
        closed.get()?.let { throw it.failure }
        val barrier = CompletableDeferred<Unit>(job)
        try {
            notificationQueue.send(NotificationWork(barrier = barrier))
            barrier.await()
        } catch (_: kotlinx.coroutines.channels.ClosedSendChannelException) {
            withTimeoutOrNull(500L) { notificationWorkerJob.join() }
            closed.get()?.let { throw it.failure }
        } catch (cancelled: CancellationException) {
            currentCoroutineContext().ensureActive()
            throw closed.get()?.failure ?: cancelled
        } finally {
            barrier.cancel()
        }
    }
    internal val pendingRequestCount: Int get() = pending.size
    private suspend fun request(method: String, params: JsonObject, timeoutMs: Long? = controlTimeoutMs): JsonObject {
        val id = JsonPrimitive(ids.incrementAndGet()); val deferred = CompletableDeferred<JsonElement?>(); pending[id] = deferred
        try {
            closed.get()?.let { throw it.failure }
            val execute: suspend () -> JsonObject = { transport.send(rpcRequest(id, method, params)); (deferred.await() as? JsonObject) ?: JsonObject(emptyMap()) }
            return if (timeoutMs == null) execute() else try { withTimeout(timeoutMs) { execute() } } catch (e: TimeoutCancellationException) { throw IllegalStateException("ACP request $method timed out after ${timeoutMs}ms", e) }
        } finally { pending.remove(id) }
    }
    /** Only our opted-in bridge may receive this probe. Never forward source text or prompts. */
    internal suspend fun prepareBookTools(names: Set<String>): Boolean {
        if (!transport.supportsBookLookupV1) return false // No custom method is ever sent to an old bridge/agent.
        val response = request("_mozhi/book-tools/prepare", buildJsonObject {
            put("version", 1); put("names", buildJsonArray { names.sorted().forEach { add(it) } })
        }, timeoutMs = 3_000)
        require(response["version"]?.jsonPrimitive?.intOrNull == 1 &&
            response["names"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet() == names)
        return true // A bridge which advertised support MUST complete the handshake, or fail visibly.
    }
    internal suspend fun prepareLibraryTools(names: Set<String>): Boolean {
        if (!transport.supportsLibraryLookupV1) return false
        val response = request("_mozhi/book-tools/prepare", buildJsonObject {
            put("version", 1)
            put("scope", "library")
            put("names", buildJsonArray { names.sorted().forEach { add(it) } })
        }, timeoutMs = 3_000)
        require(response["version"]?.jsonPrimitive?.intOrNull == 1 &&
            response["scope"]?.jsonPrimitive?.contentOrNull == "library" &&
            response["names"]?.jsonArray?.map { it.jsonPrimitive.content }?.toSet() == names)
        return true
    }
    internal suspend fun newBookToolSession() = request("session/new", buildJsonObject {
        put("_meta", buildJsonObject { put("com.mozhi.reader/book-tools", 1) })
    })
    internal suspend fun promptWithBookTools(id: String, text: String, turn: String, blocks: JsonArray? = null) =
        request("session/prompt", buildJsonObject {
            put("sessionId", id); put("prompt", blocks ?: buildJsonArray { add(buildJsonObject { put("type","text"); put("text",text) }) })
            put("_meta", buildJsonObject { put("com.mozhi.reader/book-tools", buildJsonObject { put("turnId",turn) }) })
        }, timeoutMs = null)
    suspend fun initialize(): AcpInitializeResult = parseInitializeResult(request("initialize", buildJsonObject { put("protocolVersion", 1); put("clientCapabilities", JsonObject(emptyMap())); put("clientInfo", buildJsonObject { put("name", "MoRead"); put("version", "1") }) }))
    private fun sessionArgs(sessionId: String? = null, cwd: String? = null, servers: List<JsonObject>? = null) = buildJsonObject { if (sessionId != null) put("sessionId", sessionId); if (!cwd.isNullOrBlank()) put("cwd", cwd); if (servers != null) put("mcpServers", JsonArray(servers)) }
    suspend fun newSession(cwd: String? = null, mcpServers: List<JsonObject>? = null) = request("session/new", sessionArgs(cwd = cwd, servers = mcpServers))
    suspend fun loadSession(sessionId: String, cwd: String? = null, mcpServers: List<JsonObject>? = null) = request("session/load", sessionArgs(sessionId, cwd, mcpServers))
    suspend fun resumeSession(sessionId: String, cwd: String? = null, mcpServers: List<JsonObject>? = null) = request("session/resume", sessionArgs(sessionId, cwd, mcpServers))
    suspend fun listSessions(cursor: String? = null): AcpSessionListResult { val result = request("session/list", buildJsonObject { if (cursor != null) put("cursor", cursor) }); return AcpSessionListResult(result.array("sessions").mapNotNull { (it as? JsonObject)?.let { o -> o.string("sessionId")?.let { id -> AcpSessionInfo(id, o.string("cwd"), o.string("title"), o.string("updatedAt"), o.obj("_meta")) } } }, result.string("nextCursor")) }
    suspend fun prompt(sessionId: String, text: String) = request("session/prompt", buildJsonObject { put("sessionId", sessionId); put("prompt", buildJsonArray { add(buildJsonObject { put("type", "text"); put("text", text) }) }) }, timeoutMs = null)
    /** An explicit array allows clients to send only attachments already present on this turn. */
    internal suspend fun promptBlocks(sessionId: String, blocks: JsonArray) =
        request("session/prompt", buildJsonObject { put("sessionId", sessionId); put("prompt", blocks) }, timeoutMs = null)
    suspend fun sendRawNotification(method: String, params: JsonElement) = transport.send(rpcNotification(method, params))
    suspend fun cancel(sessionId: String) = sendRawNotification("session/cancel", buildJsonObject { put("sessionId", sessionId) })
    suspend fun setConfigOption(sessionId: String, configId: String, value: String, valueType: AcpConfigValueType = AcpConfigValueType.SELECT) = request("session/set_config_option", buildJsonObject { put("sessionId", sessionId); put("configId", configId); put("value", if (valueType == AcpConfigValueType.BOOLEAN) JsonPrimitive(value == "true") else JsonPrimitive(value)) })
    suspend fun setModel(sessionId: String, modelId: String) = request("session/set_model", buildJsonObject { put("sessionId", sessionId); put("modelId", modelId) })
    suspend fun setMode(sessionId: String, modeId: String) = request("session/set_mode", buildJsonObject { put("sessionId", sessionId); put("modeId", modeId) })
    suspend fun respond(requestId: JsonPrimitive, result: JsonElement) = transport.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", requestId); put("result", result) }.toString())
    suspend fun respondError(requestId: JsonPrimitive, code: Int, message: String) = transport.send(buildJsonObject { put("jsonrpc", "2.0"); put("id", requestId); put("error", buildJsonObject { put("code", code); put("message", message) }) }.toString())
    suspend fun close() {
        if (!terminate("ACP connection closed", closingTransport = true) && closed.get()?.closingTransport == true) return
        try { transport.close() } finally { job.cancel() }
    }
}
