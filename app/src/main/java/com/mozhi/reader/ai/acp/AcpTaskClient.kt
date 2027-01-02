package com.mozhi.reader.ai.acp

import android.content.Context
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.protocol.*
import com.mozhi.reader.ai.acp.transport.WebSocketAcpTransport
import com.mozhi.reader.ai.client.*
import com.mozhi.reader.core.acp.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient

/** Stateless turn: background work never resumes a book/chat session or inherits its permissions. */
internal class AcpTaskClient(
    private val context: Context,
    private val repo: AcpRepository,
    private val http: OkHttpClient,
    private val route: AcpBookRouteKey,
    private val requestedEffort: String?,
    private val task: AiTask?,
    private val stillAssigned: suspend () -> Boolean,
    private val routeChanges: Flow<Boolean>,
    private val transportForTest: ((AcpRepository.RouteSnapshot) -> com.mozhi.reader.ai.acp.transport.AcpTransport)? = null,
    private val requestedModel: AcpBookConfigOverride? = null
) : ChatApiClient {
    private fun issue(res: Int) = AiClientException.Unsupported(context.getString(res))
    private fun effectiveModel(state: AcpPersistedState): AcpBookConfigOverride? =
        state.effectiveProfileOverrides(route)
            .filterValues { !it.isPermissionMode() }
            .withModelOverride(requestedModel)
            .activeModelOverride()
    private suspend fun validate(capturedModel: AcpBookConfigOverride?) {
        val state = repo.state.value
        if (state.routeKey(route.profileId) != route || effectiveModel(state) != capturedModel || !stillAssigned()) {
            throw issue(R.string.acp_task_reselect)
        }
    }

    override suspend fun embed(texts: List<String>): List<FloatArray> = throw issue(R.string.acp_task_special)
    override suspend fun chat(messages: List<ChatMessage>, options: ChatOptions): String = buildString {
        chatStream(messages, emptyList(), options).collect { if (it is ChatDelta.Text) append(it.text) }
    }

    override fun chatStream(messages: List<ChatMessage>, tools: List<ToolSpec>, options: ChatOptions): Flow<ChatDelta> = channelFlow {
        val images = messages.any { m -> m.parts.any { it is ChatPart.Image } }
        // Long-lived conversations must use the dedicated scoped runner, even during a route change.
        if (task == AiTask.CHAT || task == AiTask.LIBRARY) throw issue(R.string.acp_task_chat_retry)
        // These generic tasks have no per-book lookup authorization token. Their supplied bounded
        // excerpts are sufficient; never offer the full reader tool set to an external agent.
        val offered = if (task == AiTask.DISCUSS) emptyList() else tools
        val prompt = AcpTaskFormat.prompt(messages, offered)
        val done = withTimeoutOrNull(5 * 60_000L) { slots.withPermit { coroutineScope {
            val capturedModel = effectiveModel(repo.state.value)
            validate(capturedModel)
            val saved = repo.snapshotRoute(route.profileId)
            if (saved.key() != route || effectiveModel(repo.state.value) != capturedModel) throw issue(R.string.acp_task_reselect)
            val client = saved.createClient(http, this, transportForTest?.let { f -> { _, _ -> f(saved) } })
            var id: String? = null
            var completed = false
            val watch = launch(start = CoroutineStart.UNDISPATCHED) {
                combine(repo.state, routeChanges) { s, assigned ->
                    assigned && s.routeKey(route.profileId) == route && effectiveModel(s) == capturedModel
                }.first { !it }
                throw issue(R.string.acp_task_reselect)
            }
            val failed = CompletableDeferred<Throwable>()
            val failFast = launch(start = CoroutineStart.UNDISPATCHED) { throw failed.await() }
            val permissions = launch(start = CoroutineStart.UNDISPATCHED) {
                client.serverRequests.collect { frame ->
                    client.respond(frame.id, permissionOutcomeJson(AcpPermissionOutcome.Cancelled))
                    throw issue(R.string.acp_task_permission)
                }
            }
            try {
                client.connect()
                val init = client.initialize()
                if (images && !init.capabilities.supportsImagePrompt) throw issue(R.string.acp_task_image)
                // Explicit empty list is essential: omitting mcpServers enables a bridge's configured servers.
                val session = client.newSession(saved)
                val sessionId = session.string("sessionId")?.takeIf(String::isNotBlank)
                    ?: throw issue(R.string.acp_task_incomplete)
                id = sessionId
                // This marker is stored before any private text is sent.
                repo.markTaskSession(route, sessionId)
                val config = AcpRemoteConfig(client, sessionId, parseConfigOptionsFromSessionResult(session)) {}
                val buffer = StringBuilder()
                var invalidRemoteTool = false
                // awaitNotifications drains the same ordered queue that invokes this handler.
                client.notificationHandler = notice@{ n ->
                    val p = n.params as? JsonObject ?: return@notice
                    if (n.method != "session/update" || p.string("sessionId") != sessionId) return@notice
                    config.accept(n)
                    when (val update = p.obj("update")?.let(::parseSessionUpdate)) {
                        is AcpSessionUpdate.AgentMessageChunk -> {
                            if (update.text.length > AcpTaskFormat.MAX_OUTPUT - buffer.length) {
                                failed.complete(issue(R.string.acp_task_output_long)); return@notice
                            }
                            buffer.append(update.text)
                            if (offered.isEmpty() && update.text.isNotEmpty()) send(ChatDelta.Text(update.text))
                        }
                        is AcpSessionUpdate.ToolCallStarted, is AcpSessionUpdate.ToolCallUpdated -> {
                            invalidRemoteTool = true
                            failed.complete(issue(R.string.acp_task_permission))
                        }
                        else -> Unit // Do not expose a remote agent's private thoughts as an answer.
                    }
                }
                val profileDefaults = repo.state.value.effectiveProfileOverrides(route)
                    .filterValues { !it.isPermissionMode() }
                    .withModelOverride(requestedModel)
                config.applyProfileDefaults(
                    overrides = profileDefaults,
                    excludePermissionMode = true,
                    strictModelUnavailable = { issue(R.string.acp_saved_config_unavailable) }
                ) { validate(capturedModel) }
                config.applyTaskEffort(requestedEffort) { issue(R.string.acp_task_effort_unavailable) }
                config.verifyStrictModels(profileDefaults, excludePermissionMode = true) { issue(R.string.acp_saved_config_unavailable) }
                validate(capturedModel)
                val result = trackedAcpPrompt(context, saved.profile.name, task) {
                    if (images) client.promptBlocks(sessionId, AcpTaskFormat.promptBlocks(prompt, messages))
                    else client.prompt(sessionId, prompt)
                }
                client.awaitNotifications()
                validate(capturedModel)
                if (invalidRemoteTool) throw issue(R.string.acp_task_permission)
                if (result.string("stopReason") != "end_turn") throw issue(R.string.acp_task_incomplete)
                if (buffer.isBlank()) throw AiClientException.Empty()
                if (offered.isNotEmpty()) {
                    val delta = try { AcpTaskFormat.decode(buffer.toString(), offered) } catch (_: RuntimeException) {
                        throw issue(R.string.acp_task_bad_reply)
                    }
                    send(delta)
                }
                completed = true
            } finally {
                watch.cancel()
                permissions.cancel()
                failFast.cancel()
                withContext(NonCancellable) {
                    try {
                        if (!completed) id?.let { withTimeoutOrNull(1_500) { runCatching { client.cancel(it) } } }
                    } finally { runCatching { client.close() } }
                }
            }
        } }; true }
        if (done != true) throw AiClientException.Timeout()
    }

    companion object {
        // Each bridge socket starts an agent process. Cap parallelism independently of map batch size.
        private val slots = Semaphore(2)
    }
}
