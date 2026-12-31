package com.mozhi.reader.feature.acp

import com.mozhi.reader.ai.acp.AcpToolCallState
import com.mozhi.reader.ai.acp.protocol.AcpToolCallStatus
import com.mozhi.reader.feature.reader.AgentExecutionStep
import com.mozhi.reader.feature.reader.AgentStepState

internal fun AcpToolCallState.toExecutionStep() = AgentExecutionStep(
    callId = toolCallId,
    toolName = name ?: kind.orEmpty(),
    displayName = title.ifBlank { name ?: kind.orEmpty() },
    state = when (status) {
        AcpToolCallStatus.COMPLETED -> AgentStepState.SUCCEEDED
        AcpToolCallStatus.FAILED, AcpToolCallStatus.CANCELLED -> AgentStepState.FAILED
        else -> AgentStepState.RUNNING
    },
    detail = if (status == AcpToolCallStatus.FAILED) contentSummary.orEmpty() else "",
    arguments = rawInputSummary ?: "{}",
    resultPreview = contentSummary.orEmpty()
)
