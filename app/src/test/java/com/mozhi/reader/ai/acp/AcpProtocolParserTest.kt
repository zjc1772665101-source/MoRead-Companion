package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.acp.protocol.*
import com.mozhi.reader.core.acp.AcpConfigOptionSource
import com.mozhi.reader.core.acp.AcpConfigValueType
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AcpProtocolParserTest {
    private fun obj(s: String) = Json.parseToJsonElement(s).jsonObject
    @Test fun permissionSummaryRedactsNestedFieldsAndTruncates() {
        val raw = buildJsonObject { put("sessionId", "s"); put("toolCall", buildJsonObject { put("rawInput", buildJsonObject {
            put("token", "hidden1"); put("command", "run"); put("nested", buildJsonArray { add(buildJsonObject { put("PASSWORD", "hidden2"); put("api_key", "hidden3") }) })
        }) }) }
        val text = parsePermissionRequest(JsonPrimitive(1), raw).inputSummary!!
        assertTrue(text.contains("[REDACTED]")); assertTrue(text.indexOf("command") < text.indexOf("token"))
        listOf("hidden1", "hidden2", "hidden3").forEach { assertFalse(text.contains(it)) }
        val longInput = buildJsonObject { put("rawInput", "a".repeat(800)) }
        val summary = parsePermissionRequest(JsonPrimitive(2), longInput).inputSummary!!
        assertEquals(600, summary.length); assertTrue(summary.endsWith("…"))
        assertTrue(parsePermissionRequest(JsonPrimitive(3), obj("""{"toolCall":{"locations":[{"path":"/tmp"}]}}""")).inputSummary!!.contains("/tmp"))
    }
    @Test fun initializeRejectsMissingOrUnsupportedProtocol() {
        listOf("{}", """{"protocolVersion":0}""", """{"protocolVersion":2}""", """{"protocolVersion":"1"}""").forEach {
            assertTrue(it, runCatching { parseInitializeResult(obj(it)) }.isFailure)
        }
    }
    @Test fun capabilitiesAndOptions() {
        val result = parseInitializeResult(obj("""{"protocolVersion":1,"agentCapabilities":{"loadSession":true,"sessionCapabilities":{"list":{},"resume":{}},"promptCapabilities":{"image":true}}}"""))
        assertTrue(result.capabilities.loadSession); assertTrue(result.capabilities.supportsListSessions); assertTrue(result.capabilities.supportsResumeSession); assertTrue(result.capabilities.supportsImagePrompt)
        val options = parseConfigOptionsFromSessionResult(obj("""{"configOptions":[{"id":"x","category":"model","value":"a","options":[{"value":"a","name":"A"},{"name":"G","group":"g","options":[{"value":"b","name":"B"}]}]}],"models":{"currentModelId":"old"},"modes":{"currentModeId":"ask","availableModes":[{"id":"ask","name":"Ask"}]}}"""))
        assertEquals(2, options.size); assertEquals("G", options[0].choices[1].group); assertEquals(AcpConfigOptionSource.LEGACY_MODE, options[1].source)
    }
    @Test fun codebuddyAndAgyCompatibility() {
        val result = parseInitializeResult(obj("""{"protocolVersion":1,"agentInfo":null,"agentCapabilities":{"load_session":true,"session_capabilities":{"list":{},"resume":{}},"prompt_capabilities":{"image":true,"embedded_context":true}}}"""))
        assertNull(result.agentInfo)
        assertTrue(result.capabilities.loadSession && result.capabilities.supportsListSessions && result.capabilities.supportsResumeSession && result.capabilities.supportsImagePrompt && result.capabilities.supportsEmbeddedContext)
        val options = parseConfigOptionsArray(Json.parseToJsonElement("""[{"id":"multitask","type":"boolean","currentValue":false},{"id":"implicit","value":true},{"id":"select","currentValue":true,"options":[]}]"""))
        assertEquals(listOf(AcpConfigValueType.BOOLEAN, AcpConfigValueType.BOOLEAN, AcpConfigValueType.SELECT), options.map { it.valueType })
        assertEquals(listOf("false", "true", "true"), options.map { it.currentValue })
        assertTrue(AcpRpcException(AcpRpcError(-32000, "Authentication required")).isAcpAuthenticationRequired())
        assertTrue(AcpRpcException(AcpRpcError(-1, "AUTHENTICATION REQUIRED")).isAcpAuthenticationRequired())
        assertFalse(AcpRpcException(AcpRpcError(-1, "other")).isAcpAuthenticationRequired())
    }
    @Test fun updatesAndPermission() {
        assertEquals("hi!", (parseSessionUpdate(obj("""{"sessionUpdate":"agent_message_chunk","content":[{"type":"text","text":"hi"},"!"]}""")) as AcpSessionUpdate.AgentMessageChunk).text)
        assertTrue(parseSessionUpdate(obj("""{"type":"agent_thought_chunk","content":"hmm"}""")) is AcpSessionUpdate.AgentThoughtChunk)
        assertTrue(parseSessionUpdate(obj("""{"sessionUpdate":"unexpected"}""")) is AcpSessionUpdate.Unknown)
        val request = parsePermissionRequest(JsonPrimitive(7), obj("""{"sessionId":"s","toolCall":{"toolCallId":"t"},"options":[{"optionId":"yes","name":"Yes"}]}"""))
        assertEquals("t", request.toolCallId); assertEquals("yes", request.options.single().optionId)
        assertEquals(obj("""{"outcome":{"outcome":"selected","optionId":"yes"}}"""), permissionOutcomeJson(AcpPermissionOutcome.Selected("yes")))
        assertEquals(obj("""{"outcome":{"outcome":"cancelled"}}"""), permissionOutcomeJson(AcpPermissionOutcome.Cancelled))
    }
    @Test fun updateVariantsAndLegacyModels() {
        val samples = listOf(
            """{"sessionUpdate":"user_message_chunk","content":{"type":"text","text":"u"}}""" to AcpSessionUpdate.UserMessageChunk::class,
            """{"sessionUpdate":"tool_call","toolCallId":"t","title":"Read","status":"pending"}""" to AcpSessionUpdate.ToolCallStarted::class,
            """{"sessionUpdate":"tool_call_update","toolCallId":"t","status":"unknown-new-status"}""" to AcpSessionUpdate.ToolCallUpdated::class,
            """{"sessionUpdate":"plan","entries":[{"content":"step","status":"pending"}]}""" to AcpSessionUpdate.PlanUpdate::class,
            """{"sessionUpdate":"available_commands_update","availableCommands":[{"name":"help"}]}""" to AcpSessionUpdate.AvailableCommandsUpdate::class,
            """{"sessionUpdate":"config_option_update","configOptions":[]}""" to AcpSessionUpdate.ConfigOptionsUpdate::class,
            """{"sessionUpdate":"current_mode_update","currentModeId":"ask"}""" to AcpSessionUpdate.CurrentModeUpdate::class,
            """{"sessionUpdate":"session_info_update","title":"Title"}""" to AcpSessionUpdate.SessionInfoUpdate::class
        )
        samples.forEach { (json, expected) -> assertEquals(expected, parseSessionUpdate(obj(json))::class) }
        val legacy = parseConfigOptionsFromSessionResult(obj("""{"models":{"currentModelId":"m","availableModels":[{"modelId":"m","name":"Model"}]}}"""))
        assertEquals(AcpConfigOptionSource.LEGACY_MODEL, legacy.single().source)
        assertEquals("m", legacy.single().choices.single().value)
    }
}
