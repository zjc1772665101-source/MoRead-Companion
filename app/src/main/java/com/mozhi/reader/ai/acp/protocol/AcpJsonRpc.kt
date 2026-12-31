package com.mozhi.reader.ai.acp.protocol

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.*

val acpJson = Json { ignoreUnknownKeys = true; encodeDefaults = false; explicitNulls = false }
@Serializable data class AcpRpcError(val code: Int, val message: String, val data: JsonElement? = null)
class AcpRpcException(val error: AcpRpcError) : Exception("ACP RPC error ${error.code}")
class AcpHttpException(val status: Int) : java.io.IOException("ACP HTTP $status")
class AcpVersionException : IllegalStateException("Incompatible ACP protocol version")
fun Throwable.isAcpAuthenticationRequired(): Boolean = (this is AcpHttpException && status in setOf(401, 403)) || this is AcpRpcException && (error.code == -32000 || error.message.contains("authentication required", ignoreCase = true))
sealed interface AcpIncomingFrame {
    data class Response(val id: JsonPrimitive, val result: JsonElement?, val error: AcpRpcError?) : AcpIncomingFrame
    data class Notification(val method: String, val params: JsonElement?) : AcpIncomingFrame
    data class ServerRequest(val id: JsonPrimitive, val method: String, val params: JsonElement?) : AcpIncomingFrame
}
fun parseAcpFrame(text: String): AcpIncomingFrame {
    val obj = acpJson.parseToJsonElement(text).jsonObject
    require(obj["jsonrpc"]?.jsonPrimitive?.content == "2.0")
    val id = obj["id"] as? JsonPrimitive
    val method = (obj["method"] as? JsonPrimitive)?.contentOrNull
    return if (method != null) {
        if (id != null) AcpIncomingFrame.ServerRequest(id, method, obj["params"]) else AcpIncomingFrame.Notification(method, obj["params"])
    } else AcpIncomingFrame.Response(requireNotNull(id), obj["result"], obj["error"]?.let { acpJson.decodeFromJsonElement(AcpRpcError.serializer(), it) })
}
fun rpcRequest(id: JsonPrimitive, method: String, params: JsonElement) = buildJsonObject { put("jsonrpc", "2.0"); put("id", id); put("method", method); put("params", params) }.toString()
fun rpcNotification(method: String, params: JsonElement) = buildJsonObject { put("jsonrpc", "2.0"); put("method", method); put("params", params) }.toString()
