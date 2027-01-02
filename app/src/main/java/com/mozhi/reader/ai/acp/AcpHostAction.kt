package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.agent.AgentTool
import com.mozhi.reader.ai.client.*
import kotlinx.serialization.json.*

/** Bound to an explicit UI action. Agent output is just an argument proposal, never a claim of completion. */
internal class AcpHostAction(val tool: AgentTool, val check: (JsonObject) -> Boolean = { true }) {
    fun instruction(prompt: String): String = AcpTaskFormat.prompt(listOf(ChatMessage(ChatRole.USER,
        prompt + "\nThis turn explicitly requests the named app action. Propose it once; use only the supplied evidence. Never claim it ran.")), listOf(tool.spec))
    fun proposal(text: String): Pair<ToolCall, JsonObject> {
        val call = (AcpTaskFormat.decode(text, listOf(tool.spec)) as? ChatDelta.ToolCalls)?.calls?.singleOrNull()
        require(call != null && call.name == tool.spec.name)
        val args = AiJson.parseToJsonElement(call.arguments).jsonObject
        require(check(args))
        return call to args
    }
}
