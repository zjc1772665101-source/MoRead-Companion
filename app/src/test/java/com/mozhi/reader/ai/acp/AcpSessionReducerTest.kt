package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.acp.protocol.*
import kotlinx.serialization.json.JsonObject
import org.junit.Assert.*
import org.junit.Test

class AcpSessionReducerTest {
    private val raw = JsonObject(emptyMap())
    @Test fun streamingAndInterruption() {
        var s = AcpSessionUiState(sessionId = "s")
        s = AcpSessionReducer.update(s, "s", AcpSessionUpdate.AgentThoughtChunk("think", raw))
        s = AcpSessionReducer.update(s, "s", AcpSessionUpdate.AgentMessageChunk("answer", raw))
        s = AcpSessionReducer.update(s, "old", AcpSessionUpdate.AgentMessageChunk("wrong", raw))
        assertEquals("think", s.liveTurn?.thought); assertEquals("answer", s.liveTurn?.text)
        s = AcpSessionReducer.interrupt(s); assertEquals("answer", s.messages.single().text); assertTrue(s.messages.single().isInterrupted)
    }
    @Test fun toolMergeAndReplay() {
        var s = AcpSessionReducer.beginHistory(AcpSessionUiState(messages = listOf(AcpMessageItem(role = "user", text = "old"))), "s")
        s = AcpSessionReducer.update(s, "s", AcpSessionUpdate.ToolCallStarted("t", "title", kind = "read", status = AcpToolCallStatus.PENDING, raw = raw))
        s = AcpSessionReducer.update(s, "s", AcpSessionUpdate.ToolCallUpdated("t", status = AcpToolCallStatus.COMPLETED, raw = raw))
        assertTrue(s.messages.isEmpty())
        s = AcpSessionReducer.finishHistory(s)
        val tool = s.messages.single().toolCalls.single(); assertEquals("title", tool.title); assertEquals("read", tool.kind); assertEquals(AcpToolCallStatus.COMPLETED, tool.status)
    }
    @Test fun cancelledTurnKeepsText() {
        val s = AcpSessionUiState(sessionId = "s", turnState = AcpTurnState.CANCELLING, liveTurn = AcpMessageItem(role = "assistant", text = "partial"))
        val cancelled = AcpSessionReducer.interrupt(s, cancelled = true)
        assertEquals("partial", cancelled.messages.single().text)
        assertEquals("cancelled", cancelled.messages.single().stopReason)
        assertEquals(AcpTurnState.IDLE, cancelled.turnState)
    }
}
