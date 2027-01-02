package com.mozhi.reader.ai.acp.transport

import kotlinx.coroutines.flow.Flow

interface AcpTransport {
    val incomingFrames: Flow<String>
    val events: Flow<AcpTransportEvent>
    /** From the trusted bridge upgrade response, not agent-controlled initialize metadata. */
    val supportsBookLookupV1: Boolean get() = false
    val supportsLibraryLookupV1: Boolean get() = false
    val supportsBridgeResumeV1: Boolean get() = false
    val resumeToken: String? get() = null
    val resumeAttached: Boolean get() = false
    val receivedFrameSeq: Long get() = 0L
    val isOpen: Boolean
    suspend fun connect()
    suspend fun send(text: String)
    suspend fun close(code: Int = 1000, reason: String = "client_close")
    fun nudgeReconnect() {}
}

sealed interface AcpTransportEvent {
    data object Opened : AcpTransportEvent
    data class Reconnecting(val attempt: Int, val maxAttempts: Int) : AcpTransportEvent
    data object Resumed : AcpTransportEvent
    data class Closed(val code: Int, val reason: String) : AcpTransportEvent
    data class Failed(val message: String, val cause: Throwable? = null) : AcpTransportEvent
}
