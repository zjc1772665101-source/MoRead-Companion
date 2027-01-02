package com.mozhi.reader.feature.reader

import com.mozhi.reader.ai.agent.AgentEvent

/**
 * Thread-safe stream reducer. Producers send immutable events through the buffered flow;
 * collectors, frame callbacks, and stop snapshots synchronize access through [lock].
 */
internal class CompanionStreamingReducer {
    private val lock = Any()
    private val textBuffer = StringBuilder()
    private val reasoningBuffer = StringBuilder()
    private var currentRoundId: String? = null

    val roundId: String?
        get() = synchronized(lock) { currentRoundId }
    val text: String
        get() = synchronized(lock) { textBuffer.toString() }
    val reasoning: String
        get() = synchronized(lock) { reasoningBuffer.toString() }

    fun reduce(event: AgentEvent) {
        synchronized(lock) {
            when (event) {
                is AgentEvent.RoundStarted -> {
                    clearLocked()
                    currentRoundId = event.roundId
                }
                is AgentEvent.Text -> textBuffer.append(event.text)
                is AgentEvent.Reasoning -> reasoningBuffer.append(event.text)
                is AgentEvent.RoundCommitted -> {
                    // An old commit cannot erase the next round, even under replay/reconnect.
                    if (event.message.clientRoundId == currentRoundId) clearLocked()
                }
                is AgentEvent.ToolRun, is AgentEvent.ToolFinished -> Unit
            }
        }
    }

    // One immutable snapshot per display frame, without a fractional catch-up backlog.
    // Artificially withholding 7/8 of received text caused a large final flush at commit.
    fun frame(): StreamingFrame = synchronized(lock) {
        StreamingFrame(
            text = textBuffer.toString(),
            reasoning = reasoningBuffer.toString().takeIf(String::isNotBlank)
        )
    }

    fun snapshot(): ReducerSnapshot = synchronized(lock) {
        ReducerSnapshot(
            roundId = currentRoundId,
            text = textBuffer.toString(),
            reasoning = reasoningBuffer.toString()
        )
    }

    fun clear() {
        synchronized(lock) {
            clearLocked()
        }
    }

    private fun clearLocked() {
        textBuffer.setLength(0)
        reasoningBuffer.setLength(0)
    }
}

internal data class StreamingFrame(val text: String, val reasoning: String?)

internal data class ReducerSnapshot(
    val roundId: String?,
    val text: String,
    val reasoning: String
)
