package com.mozhi.reader.ai.acp.protocol

import com.mozhi.reader.core.acp.AcpConfigOptionSource
import com.mozhi.reader.core.acp.AcpConfigValueType

import kotlinx.serialization.json.*

class AcpClientCapabilities
data class AcpAgentInfo(val name: String, val title: String? = null, val version: String? = null)
data class AcpAgentCapabilities(val loadSession: Boolean = false, val supportsListSessions: Boolean = false, val supportsResumeSession: Boolean = false, val supportsImagePrompt: Boolean = false, val supportsEmbeddedContext: Boolean = false, val raw: JsonObject? = null)
data class AcpInitializeResult(val protocolVersion: Int, val agentInfo: AcpAgentInfo?, val capabilities: AcpAgentCapabilities, val authMethods: List<JsonObject> = emptyList(), val raw: JsonObject? = null)
data class AcpSessionInfo(val sessionId: String, val cwd: String? = null, val title: String? = null, val updatedAt: String? = null, val meta: JsonObject? = null)
data class AcpSessionListResult(val sessions: List<AcpSessionInfo>, val nextCursor: String? = null)
data class AcpConfigOptionChoice(val value: String, val name: String, val description: String? = null, val group: String? = null)
data class AcpConfigOption(val id: String, val name: String, val description: String? = null, val category: String? = null, val currentValue: String? = null, val choices: List<AcpConfigOptionChoice> = emptyList(), val source: AcpConfigOptionSource = AcpConfigOptionSource.CONFIG_OPTION, val valueType: AcpConfigValueType = AcpConfigValueType.SELECT)
internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
internal fun JsonObject.array(key: String): JsonArray = this[key] as? JsonArray ?: JsonArray(emptyList())
internal fun JsonObject.bool(key: String): Boolean = (this[key] as? JsonPrimitive)?.booleanOrNull == true
fun parseInitializeResult(result: JsonObject): AcpInitializeResult {
    val version = result["protocolVersion"] as? JsonPrimitive
    if (version == null || version.isString || version.intOrNull != 1) throw AcpVersionException()
    val caps = result.obj("agentCapabilities") ?: JsonObject(emptyMap())
    val session = caps.obj("sessionCapabilities") ?: caps.obj("session_capabilities") ?: JsonObject(emptyMap())
    val prompt = caps.obj("promptCapabilities") ?: caps.obj("prompt_capabilities") ?: JsonObject(emptyMap())
    fun enabled(o: JsonObject, key: String) = o.bool(key) || o[key] is JsonObject
    val info = result.obj("agentInfo")?.let { AcpAgentInfo(it.string("name") ?: "", it.string("title"), it.string("version")) }
    return AcpInitializeResult(1, info, AcpAgentCapabilities(caps.bool("loadSession") || caps.bool("load_session") || enabled(session, "load"), enabled(session, "list"), enabled(session, "resume"), prompt.bool("image"), prompt.bool("embeddedContext") || prompt.bool("embedded_context"), caps), result.array("authMethods").mapNotNull { it as? JsonObject }, result)
}
fun parseConfigOptionsArray(element: JsonElement?): List<AcpConfigOption> = (element as? JsonArray).orEmpty().mapNotNull { item ->
    val o = item as? JsonObject ?: return@mapNotNull null
    val id = o.string("id") ?: return@mapNotNull null
    val choices = mutableListOf<AcpConfigOptionChoice>()
    fun add(e: JsonElement, group: String?) { val c = e as? JsonObject ?: return; val value = c.string("value") ?: return; choices.add(AcpConfigOptionChoice(value, c.string("name") ?: value, c.string("description"), group)) }
    o.array("options").forEach { e -> val group = e as? JsonObject; if (group?.get("options") is JsonArray) group.array("options").forEach { add(it, group.string("name") ?: group.string("group")) } else add(e, null) }
    val booleanLiteral = listOf(o["currentValue"], o["value"]).any { (it as? JsonPrimitive)?.let { p -> !p.isString && p.booleanOrNull != null } == true }
    val type = if (o.string("type") == "boolean" || (booleanLiteral && o["options"] !is JsonArray)) AcpConfigValueType.BOOLEAN else AcpConfigValueType.SELECT
    AcpConfigOption(id, o.string("name") ?: id, o.string("description"), o.string("category"), o.string("currentValue") ?: o.string("value"), choices, valueType = type)
}
fun parseConfigOptionsFromSessionResult(result: JsonObject?): List<AcpConfigOption> {
    if (result == null) return emptyList()
    val options = parseConfigOptionsArray(result["configOptions"]).toMutableList()
    fun legacy(key: String, available: String, current: String, idKey: String, source: AcpConfigOptionSource, category: String) {
        if (options.any { it.category == category || it.id == category }) return
        val o = result.obj(key) ?: return
        val choices = o.array(available).mapNotNull { e -> val c = e as? JsonObject ?: return@mapNotNull null; val id = c.string(idKey) ?: return@mapNotNull null; AcpConfigOptionChoice(id, c.string("name") ?: id, c.string("description")) }
        options.add(AcpConfigOption(category, category.replaceFirstChar { it.uppercase() }, category = category, currentValue = o.string(current), choices = choices, source = source))
    }
    legacy("models", "availableModels", "currentModelId", "modelId", AcpConfigOptionSource.LEGACY_MODEL, "model")
    legacy("modes", "availableModes", "currentModeId", "id", AcpConfigOptionSource.LEGACY_MODE, "mode")
    return options
}
enum class AcpToolCallStatus { PENDING, IN_PROGRESS, COMPLETED, FAILED, CANCELLED, UNKNOWN }
data class AcpPlanEntry(val content: String, val status: String, val priority: String? = null)
data class AcpAvailableCommand(val name: String, val description: String = "")
sealed interface AcpSessionUpdate {
    data class AgentMessageChunk(val text: String, val raw: JsonObject) : AcpSessionUpdate
    data class AgentThoughtChunk(val text: String, val raw: JsonObject) : AcpSessionUpdate
    data class UserMessageChunk(val text: String, val raw: JsonObject) : AcpSessionUpdate
    data class ToolCallStarted(val toolCallId: String, val title: String, val name: String? = null, val kind: String? = null, val status: AcpToolCallStatus, val rawStatus: String? = null, val rawInputSummary: String? = null, val contentSummary: String? = null, val raw: JsonObject) : AcpSessionUpdate
    data class ToolCallUpdated(val toolCallId: String, val title: String? = null, val name: String? = null, val kind: String? = null, val status: AcpToolCallStatus? = null, val rawStatus: String? = null, val rawInputSummary: String? = null, val contentSummary: String? = null, val raw: JsonObject) : AcpSessionUpdate
    data class PlanUpdate(val entries: List<AcpPlanEntry>, val raw: JsonObject) : AcpSessionUpdate
    data class AvailableCommandsUpdate(val commands: List<AcpAvailableCommand>, val raw: JsonObject) : AcpSessionUpdate
    data class ConfigOptionsUpdate(val configOptions: List<AcpConfigOption>, val raw: JsonObject) : AcpSessionUpdate
    data class CurrentModeUpdate(val currentModeId: String, val raw: JsonObject) : AcpSessionUpdate
    data class SessionInfoUpdate(val title: String? = null, val updatedAt: String? = null, val raw: JsonObject) : AcpSessionUpdate
    data class Unknown(val sessionUpdate: String, val raw: JsonObject) : AcpSessionUpdate
}
private fun textContent(e: JsonElement?): String = when (e) { is JsonPrimitive -> e.contentOrNull ?: ""; is JsonObject -> if (e.string("type") == "text" || e["text"] != null) e.string("text") ?: "" else ""; is JsonArray -> e.joinToString("") { textContent(it) }; else -> "" }
private fun status(s: String?): AcpToolCallStatus = when (s) { "pending" -> AcpToolCallStatus.PENDING; "in_progress" -> AcpToolCallStatus.IN_PROGRESS; "completed" -> AcpToolCallStatus.COMPLETED; "failed" -> AcpToolCallStatus.FAILED; "cancelled" -> AcpToolCallStatus.CANCELLED; else -> AcpToolCallStatus.UNKNOWN }
fun parseSessionUpdate(raw: JsonObject): AcpSessionUpdate {
    val type = raw.string("sessionUpdate") ?: raw.string("type") ?: ""
    val id = raw.string("toolCallId") ?: ""
    val rs = raw.string("status")
    val input = raw["rawInput"]?.toString()
    val content = raw["content"]?.let { textContent(it).ifBlank { it.toString() } }
    return when (type) {
        "agent_message_chunk" -> AcpSessionUpdate.AgentMessageChunk(textContent(raw["content"]), raw)
        "agent_thought_chunk" -> AcpSessionUpdate.AgentThoughtChunk(textContent(raw["content"]), raw)
        "user_message_chunk" -> AcpSessionUpdate.UserMessageChunk(textContent(raw["content"]), raw)
        "tool_call" -> AcpSessionUpdate.ToolCallStarted(id, raw.string("title") ?: "", raw.string("name"), raw.string("kind"), status(rs), rs, input, content, raw)
        "tool_call_update" -> AcpSessionUpdate.ToolCallUpdated(id, raw.string("title"), raw.string("name"), raw.string("kind"), rs?.let(::status), rs, input, content, raw)
        "plan" -> AcpSessionUpdate.PlanUpdate(raw.array("entries").mapNotNull { (it as? JsonObject)?.let { e -> AcpPlanEntry(e.string("content") ?: "", e.string("status") ?: "", e.string("priority")) } }, raw)
        "available_commands_update" -> AcpSessionUpdate.AvailableCommandsUpdate(raw.array("availableCommands").mapNotNull { (it as? JsonObject)?.let { e -> e.string("name")?.let { n -> AcpAvailableCommand(n, e.string("description") ?: "") } } }, raw)
        "config_option_update" -> AcpSessionUpdate.ConfigOptionsUpdate(parseConfigOptionsArray(raw["configOptions"]), raw)
        "current_mode_update" -> AcpSessionUpdate.CurrentModeUpdate(raw.string("currentModeId") ?: "", raw)
        "session_info_update" -> AcpSessionUpdate.SessionInfoUpdate(raw.string("title"), raw.string("updatedAt"), raw)
        else -> AcpSessionUpdate.Unknown(type, raw)
    }
}
data class AcpPermissionOption(val optionId: String, val name: String, val kind: String? = null)
data class AcpPermissionRequest(val requestId: JsonPrimitive, val sessionId: String, val toolCallId: String? = null, val title: String = "", val kind: String? = null, val inputSummary: String? = null, val options: List<AcpPermissionOption> = emptyList(), val raw: JsonObject)
sealed interface AcpPermissionOutcome { data class Selected(val optionId: String) : AcpPermissionOutcome; data object Cancelled : AcpPermissionOutcome }
private val sensitivePermissionKeys = listOf("token", "secret", "password", "passwd", "authorization", "api_key", "apikey", "cookie", "credential", "private_key")
private val priorityPermissionKeys = listOf("command", "cmd", "path", "file_path", "url", "args")
private fun redactPermissionInput(value: JsonElement): JsonElement = when (value) {
    is JsonObject -> JsonObject(value.entries.sortedBy { entry -> priorityPermissionKeys.indexOf(entry.key.lowercase()).let { if (it < 0) Int.MAX_VALUE else it } }.associate { (key, item) -> key to if (sensitivePermissionKeys.any { key.contains(it, ignoreCase = true) }) JsonPrimitive("[REDACTED]") else redactPermissionInput(item) })
    is JsonArray -> JsonArray(value.map(::redactPermissionInput))
    else -> value
}
private fun permissionSummary(value: JsonElement?): String? {
    if (value == null || value is JsonNull) return null
    val safe = redactPermissionInput(value)
    val text = if (safe is JsonPrimitive && safe.isString) safe.content else safe.toString()
    return if (text.length > 600) text.take(599) + "…" else text
}
fun parsePermissionRequest(id: JsonPrimitive, raw: JsonObject): AcpPermissionRequest {
    val tool = raw.obj("toolCall") ?: JsonObject(emptyMap())
    return AcpPermissionRequest(id, raw.string("sessionId") ?: "", tool.string("toolCallId"), tool.string("title") ?: "", tool.string("kind"), permissionSummary(tool["rawInput"] ?: raw["rawInput"] ?: tool["content"] ?: tool["locations"]), raw.array("options").mapNotNull { (it as? JsonObject)?.let { o -> o.string("optionId")?.let { AcpPermissionOption(it, o.string("name") ?: it, o.string("kind")) } } }, raw)
}
fun permissionOutcomeJson(outcome: AcpPermissionOutcome): JsonObject = buildJsonObject { put("outcome", buildJsonObject { when (outcome) { is AcpPermissionOutcome.Selected -> { put("outcome", "selected"); put("optionId", outcome.optionId) }; AcpPermissionOutcome.Cancelled -> put("outcome", "cancelled") } }) }
interface AcpContextProvider
object NoOpAcpContextProvider : AcpContextProvider
