package com.mozhi.reader.core.acp

import okhttp3.HttpUrl.Companion.toHttpUrl
import java.net.URI

private val sensitiveQuery = Regex("(?i)(token|secret|password|key|auth|credential)")

internal fun validBridgeAgentId(id: String) = BRIDGE_AGENT_ID.matches(id)
private val BRIDGE_AGENT_ID = Regex("[A-Za-z0-9][A-Za-z0-9._-]{0,63}")
fun validateAndNormalizeEndpoint(rawUrl: String, mode: AcpEndpointMode, allowCleartext: Boolean): Result<String> = runCatching {
    val uri = URI(rawUrl.trim())
    val scheme = uri.scheme?.lowercase() ?: error("Invalid endpoint scheme")
    require(scheme in setOf("http", "https", "ws", "wss")) { "Invalid endpoint scheme" }
    require(allowCleartext || scheme == "https" || scheme == "wss") { "Cleartext endpoint is disabled" }
    require(uri.rawUserInfo == null && uri.rawFragment == null) { "Endpoint credentials or fragment are forbidden" }
    require(mode != AcpEndpointMode.BRIDGE || uri.rawQuery == null) { "Bridge endpoint cannot contain a query" }
    require(uri.host != null) { "Invalid endpoint host" }
    val httpScheme = if (scheme == "ws") "http" else if (scheme == "wss") "https" else scheme
    val url = (httpScheme + rawUrl.trim().substringAfter(':').let { ":$it" }).toHttpUrl()
    for (i in 0 until url.querySize) require(!sensitiveQuery.containsMatchIn(url.queryParameterName(i))) { "Sensitive query parameter is forbidden" }
    val normalized = url.toString().let { if (url.encodedPath == "/" && url.encodedQuery == null) it.removeSuffix("/") else it }
    val withoutTrailing = if (url.encodedQuery == null) normalized.trimEnd('/') else normalized
    if (scheme == "ws" || scheme == "wss") scheme + withoutTrailing.substringAfter(':').let { ":$it" } else withoutTrailing
}.fold({ Result.success(it) }, { Result.failure(IllegalArgumentException("Invalid or insecure ACP endpoint")) })

fun endpointOrigin(rawUrl: String): String? = runCatching {
    val uri = URI(rawUrl)
    val scheme = when (uri.scheme?.lowercase()) { "https", "wss" -> "https"; "http", "ws" -> "http"; else -> return null }
    val host = uri.host?.lowercase() ?: return null
    val port = if (uri.port == -1) if (scheme == "https") 443 else 80 else uri.port
    "$scheme://${if (host.contains(':') && !host.startsWith('[')) "[$host]" else host}:$port"
}.getOrNull()

private fun bridgeBase(endpoint: String): String = endpoint.trimEnd('/').removeSuffix("/v1/acp").removeSuffix("/v1/agents").removeSuffix("/v1").trimEnd('/')
private fun httpForm(s: String): String = when { s.startsWith("wss://") -> "https://" + s.substring(6); s.startsWith("ws://") -> "http://" + s.substring(5); else -> s }

fun buildBridgeAgentsUrl(endpointUrl: String, allowCleartext: Boolean): Result<String> = runCatching {
    val normalized = validateAndNormalizeEndpoint(endpointUrl, AcpEndpointMode.BRIDGE, allowCleartext).getOrThrow()
    require(URI(normalized).rawQuery == null) { "Bridge endpoint cannot contain a query" }
    bridgeBase(httpForm(normalized)) + "/v1/agents"
}

fun buildWebSocketUrl(connection: AcpConnectionConfig, agentId: String): Result<String> = runCatching {
    val normalized = validateAndNormalizeEndpoint(connection.endpointUrl, connection.mode, connection.allowCleartext).getOrThrow()
    val http = httpForm(normalized)
    val result = if (connection.mode == AcpEndpointMode.BRIDGE) {
        require(validBridgeAgentId(agentId)) { "Invalid agent id" }
        require(URI(normalized).rawQuery == null) { "Bridge endpoint cannot contain a query" }
        (bridgeBase(http) + "/v1/acp").toHttpUrl().newBuilder().addQueryParameter("agent", agentId).build().toString()
    } else http
    if (result.startsWith("https://")) "wss://" + result.substring(8) else "ws://" + result.substring(7)
}

fun credentialAlias(connectionId: String): String = "acp.connection.$connectionId"
