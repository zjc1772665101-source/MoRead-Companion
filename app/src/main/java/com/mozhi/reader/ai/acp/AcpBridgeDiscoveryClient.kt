package com.mozhi.reader.ai.acp

import com.mozhi.reader.core.acp.AcpDiscoveredAgent
import com.mozhi.reader.core.acp.buildBridgeAgentsUrl
import com.mozhi.reader.core.di.AcpHttpClient
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import java.io.IOException
import java.util.concurrent.TimeUnit
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Response
import com.mozhi.reader.ai.acp.protocol.AcpHttpException
import com.mozhi.reader.core.acp.validBridgeAgentId
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.Request

@Singleton class AcpBridgeDiscoveryClient @Inject constructor(@AcpHttpClient private val client: OkHttpClient) {
    suspend fun discoverAgents(endpointUrl: String, token: String?, allowCleartext: Boolean): Result<List<AcpDiscoveredAgent>> = suspendCancellableCoroutine { continuation ->
        try {
            val url = buildBridgeAgentsUrl(endpointUrl, allowCleartext).getOrThrow()
            val request = Request.Builder().url(url).apply { if (!token.isNullOrBlank()) header("Authorization", "Bearer ${token.trim()}") }.build()
            val call = client.newCall(request)
            call.timeout().timeout(20, TimeUnit.SECONDS)
            continuation.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (continuation.isActive) continuation.resume(Result.failure(IllegalStateException("Agent discovery failed")))
                }
                override fun onResponse(call: Call, response: Response) {
                    val result = response.use { runCatching {
                            if (!response.isSuccessful) throw AcpHttpException(response.code)
                            val root = Json.parseToJsonElement(checkNotNull(response.body).string())
                            val array = when (root) { is JsonArray -> root; is JsonObject -> root["agents"] as? JsonArray; else -> null } ?: error("Invalid discovery response")
                            array.map { item ->
                                val obj = item as? JsonObject ?: error("Invalid agent")
                                val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.takeIf(::validBridgeAgentId) ?: error("Invalid agent id")
                                val name = (obj["name"] as? JsonPrimitive)?.contentOrNull ?: error("Invalid agent name")
                                AcpDiscoveredAgent(id, name, (obj["description"] as? JsonPrimitive)?.contentOrNull ?: "", (obj["tags"] as? JsonArray)?.map { (it as? JsonPrimitive)?.contentOrNull ?: error("Invalid tag") } ?: emptyList())
                            }
                    } }
                    if (continuation.isActive) continuation.resume(result.fold({ Result.success(it) },
                        { Result.failure(if (it is AcpHttpException) it else IllegalStateException("Invalid agent discovery response")) }))
                }
            })
        } catch (_: IllegalArgumentException) { continuation.resume(Result.failure(IllegalArgumentException("Invalid discovery endpoint"))) }
    }
}
