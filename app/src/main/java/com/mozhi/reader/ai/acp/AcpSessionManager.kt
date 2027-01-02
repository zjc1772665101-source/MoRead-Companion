package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.acp.protocol.*
import com.mozhi.reader.ai.acp.transport.*
import com.mozhi.reader.core.acp.*
import com.mozhi.reader.core.di.AcpHttpClient
import com.mozhi.reader.core.di.ApplicationScope
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient

data class AcpConnectionTestResult(
    val init: AcpInitializeResult,
    val sessionReady: Boolean,
    val authRequired: Boolean,
    val bookLookupSupported: Boolean
)

@Singleton class AcpSessionManager @Inject constructor(@ApplicationScope private val scope: CoroutineScope, @AcpHttpClient private val http: OkHttpClient, private val repository: AcpRepository, private val discovery: AcpBridgeDiscoveryClient) {
    private val mutableState = MutableStateFlow(AcpSessionUiState())
    val state: StateFlow<AcpSessionUiState> = mutableState.asStateFlow()
    var contextProvider: AcpContextProvider = NoOpAcpContextProvider
    private val generation = AtomicLong()
    private val sessionGeneration = AtomicLong()
    private val switchMutex = Mutex()
    private val sessionListMutex = Mutex()
    private var sessionCwd: String? = null
    private var sessionServers: List<JsonObject>? = null
    internal var transportFactory: ((AcpAgentProfile, AcpConnectionConfig) -> AcpTransport)? = null
    private var client: AcpClient? = null
    private var observers: Job? = null
    private var promptJob: Job? = null
    private var cancelWatchdog: Job? = null
    private fun createClient(route: AcpRepository.RouteSnapshot) = AcpClient(
        transportFactory?.invoke(route.profile, route.connection)
            ?: WebSocketAcpTransport(http, buildWebSocketUrl(route.connection, route.profile.agentId).getOrThrow(), route.token), scope)
    suspend fun testProfileConnection(profileId: String): Result<AcpConnectionTestResult> {
        var temp: AcpClient? = null
        return try {
            val route = repository.snapshotRoute(profileId)
            temp = createClient(route)
            val client = temp
            coroutineScope {
                val requests = launch(start = CoroutineStart.UNDISPATCHED) { client.rejectSetupPermissions() }
                try {
                    client.connect()
                    val init = client.initialize()
                    val authRequired = try {
                        require(!client.newSession(route).string("sessionId").isNullOrBlank())
                        false
                    } catch (e: AcpRpcException) {
                        if (!e.isAcpAuthenticationRequired()) throw e
                        true
                    }
                    Result.success(AcpConnectionTestResult(init, !authRequired, authRequired, client.supportsBookLookupV1))
                } finally {
                    requests.cancel()
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            Result.failure(if (e.acpKind() != null) e else IllegalStateException("ACP connection test failed"))
        } finally {
            withContext(NonCancellable) { temp?.let { runCatching { it.close() } } }
        }
    }
    suspend fun selectProfile(profileId: String, startNewSession: Boolean = false): Unit = switchMutex.withLock {
        val previous = state.value
        val preserveHistory = previous.activeProfileId == profileId && !startNewSession
        val gen = generation.incrementAndGet()
        leaveSession {
            AcpSessionUiState(
                activeProfileId = profileId,
                connectionStatus = AcpConnectionStatus.CONNECTING,
                draftScope = previous.draftScope.takeIf { preserveHistory },
                messages = previous.messages.takeIf { preserveHistory }.orEmpty(),
                sessionTitle = previous.sessionTitle.takeIf { preserveHistory },
                isChangingSession = true
            )
        }
        sessionGeneration.incrementAndGet()
        observers?.cancel(); promptJob?.cancel(); client?.close(); client = null
        var next: AcpClient? = null
        try {
            val route = repository.snapshotRoute(profileId); val p = route.profile; val c = route.connection; if (generation.get() != gen) return
            sessionCwd = if (c.mode == AcpEndpointMode.BRIDGE) null else p.workingDirectory.trim().ifBlank { "/" }
            sessionServers = if (c.mode == AcpEndpointMode.BRIDGE) null else emptyList()
            next = createClient(route); client = next
            observe(next, gen)
            next.connect(); val init = next.initialize(); if (generation.get() != gen) { next.close(); return }
            mutableState.update { it.copy(activeConnectionId = c.id, draftScope = "${p.id}:${p.routeRevision}:${c.routeRevision}",
                connectionStatus = if (preserveHistory) it.connectionStatus else AcpConnectionStatus.CONNECTED,
                agentInfo = init.agentInfo, capabilities = init.capabilities) }
            repository.setLastActiveProfileId(profileId)
            val recent = repository.state.value.recentSessions.firstOrNull { it.profileId == profileId && it.connectionId == c.id }
            try {
                if (startNewSession || recent == null) createNewSessionLocked() else openSessionLocked(recent.remoteSessionId, preserveHistory)
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                // Failed first/new session (including required agent login) remains a connection failure.
                if (startNewSession || recent == null) throw e
                // Restoring expired history is not a transport failure. Never send a fallback prompt.
                if (gen == generation.get()) mutableState.update { it.copy(sessionId = null,
                    errorKind = if (e.isAcpAuthenticationRequired()) AcpErrorKind.AUTHENTICATION_REQUIRED else AcpErrorKind.RESTORE,
                    errorMessage = "Session unavailable") }
            }
            if (preserveHistory && generation.get() == gen) mutableState.update {
                if (it.connectionStatus == AcpConnectionStatus.CONNECTING) it.copy(connectionStatus = AcpConnectionStatus.CONNECTED) else it
            }
        } catch (e: Exception) {
            withContext(NonCancellable) {
                if (generation.compareAndSet(gen, gen + 1)) {
                    observers?.cancel(); client = null
                    mutableState.update { if (e is CancellationException) AcpSessionUiState() else
                        it.copy(connectionStatus = AcpConnectionStatus.FAILED, errorMessage = "ACP connection failed", errorKind = e.acpKind(), isChangingSession = false) }
                }
                next?.close()
            }
            if (e is CancellationException) throw e
        } finally {
            if (generation.get() == gen) mutableState.update { it.copy(isChangingSession = false) }
        }
    }
    private fun observe(c: AcpClient, gen: Long) {
        c.notificationHandler = { n -> if (generation.get() == gen && n.method == "session/update") { val p = n.params as? JsonObject; val id = p?.string("sessionId"); val update = p?.obj("update"); if (id != null && update != null) mutableState.update { AcpSessionReducer.update(it, id, parseSessionUpdate(update)) } } }
        observers = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            launch(start = CoroutineStart.UNDISPATCHED) { c.serverRequests.collect { r -> if (generation.get() == gen && r.method == "session/request_permission") { val params = r.params as? JsonObject; if (params == null) c.respondError(r.id, -32602, "Invalid params") else { val request = parsePermissionRequest(r.id, params); var accepted = false; mutableState.update { accepted = generation.get() == gen && request.sessionId.isNotBlank() && request.sessionId == it.sessionId && it.turnState != AcpTurnState.CANCELLING; if (accepted) it.copy(pendingPermissions = it.pendingPermissions + request) else it }; if (!accepted) runCatching { c.respond(r.id, permissionOutcomeJson(AcpPermissionOutcome.Cancelled)) } } } else runCatching { c.respondError(r.id, -32601, "Method not found") } } }
            launch(start = CoroutineStart.UNDISPATCHED) { c.events.collect { if (generation.get() == gen && it !is AcpTransportEvent.Opened) mutableState.update { s -> AcpSessionReducer.interrupt(s).copy(connectionStatus = AcpConnectionStatus.DISCONNECTED, errorMessage = "ACP connection interrupted") } } }
        }
    }
    private suspend fun leaveSession(replaceState: (() -> AcpSessionUiState)? = null) {
        cancelWatchdog?.cancel(); cancelWatchdog = null
        sessionGeneration.incrementAndGet()
        val old = mutableState.getAndUpdate {
            replaceState?.invoke() ?: AcpSessionReducer.interrupt(it, cancelled = true).copy(sessionId = null, pendingPermissions = emptyList(),
                isLoadingHistory = false, historyBuffer = emptyList(), historyTitle = null,
                updatingConfigIds = emptySet(), configOptions = emptyList(), availableCommands = emptyList())
        }
        val c = client
        if (c != null) {
            if (old.sessionId != null && old.turnState in setOf(AcpTurnState.STREAMING, AcpTurnState.CANCELLING)) runCatching { c.cancel(old.sessionId) }
            old.pendingPermissions.forEach { runCatching { c.respond(it.requestId, permissionOutcomeJson(AcpPermissionOutcome.Cancelled)) } }
        }
        promptJob?.cancel(); promptJob = null
    }
    suspend fun createNewSession() {
        if (!switchMutex.tryLock()) return
        try {
            mutableState.update { it.copy(isChangingSession = true) }
            createNewSessionLocked()
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            mutableState.update { it.copy(errorKind = e.acpKind(), errorMessage = "Could not start session") }
            throw e
        } finally {
            mutableState.update { it.copy(isChangingSession = false) }
            switchMutex.unlock()
        }
    }
    private suspend fun createNewSessionLocked() {
        val c = checkNotNull(client); leaveSession(); val gen = generation.get(); val sessionGen = sessionGeneration.get(); val result = c.newSession(sessionCwd, sessionServers); if (gen != generation.get() || sessionGen != sessionGeneration.get()) return
        val id = requireNotNull(result.string("sessionId")); mutableState.update { it.copy(sessionId = id, sessionTitle = null, messages = emptyList(), historyBuffer = emptyList(), liveTurn = null, turnState = AcpTurnState.IDLE, isLoadingHistory = false, configOptions = parseConfigOptionsFromSessionResult(result), replayNotice = null, errorMessage = null, errorKind = null, pendingPermissions = emptyList()) }; record(id)
    }
    private suspend fun record(id: String) { val s = state.value; val p = s.activeProfileId ?: return; val c = s.activeConnectionId ?: return; repository.recordRecentSession(AcpRecentSessionRecord(p, c, id, s.sessionTitle ?: "", System.currentTimeMillis(), s.capabilities.loadSession, s.capabilities.supportsResumeSession)) }
    suspend fun refreshRemoteSessions(loadMore: Boolean = false) {
        if (!sessionListMutex.tryLock()) return
        val s = state.value
        val gen = generation.get()
        try {
            if (s.connectionStatus != AcpConnectionStatus.CONNECTED || s.isChangingSession || !s.capabilities.supportsListSessions || (loadMore && s.remoteNextCursor == null)) return
            val c = client ?: return
            mutableState.update { it.copy(isRefreshingSessions = true) }
            val result = c.listSessions(if (loadMore) s.remoteNextCursor else null)
            val hidden = repository.privateTaskIds((s.remoteSessions + result.sessions).map { it.sessionId }) +
                repository.state.value.readerSessions.map { it.remoteSessionId }
            mutableState.update {
                if (gen != generation.get()) it else it.copy(remoteSessions = (if (loadMore) it.remoteSessions + result.sessions else result.sessions)
                    .distinctBy { item -> item.sessionId }
                    .filterNot { item -> item.sessionId in hidden },
                    remoteNextCursor = result.nextCursor)
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            if (gen == generation.get()) mutableState.update { it.copy(errorKind = e.acpKind(), errorMessage = "Could not list sessions") }
        } finally {
            if (gen == generation.get()) mutableState.update { it.copy(isRefreshingSessions = false) }
            sessionListMutex.unlock()
        }
    }
    suspend fun openSession(remoteSessionId: String) {
        if (!switchMutex.tryLock()) return
        try {
            val current = state.value
            if (current.connectionStatus == AcpConnectionStatus.CONNECTED && current.sessionId == remoteSessionId) return
            mutableState.update { it.copy(isChangingSession = true) }
            openSessionLocked(remoteSessionId)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            mutableState.update { it.copy(errorKind = e.acpKind() ?: AcpErrorKind.RESTORE, errorMessage = "Could not open session") }
            throw e
        } finally {
            mutableState.update { it.copy(isChangingSession = false) }
            switchMutex.unlock()
        }
    }
    private fun historyOptions(result: JsonObject, current: List<AcpConfigOption>) =
        if (result.keys.any { it in setOf("configOptions", "models", "modes") })
            parseConfigOptionsFromSessionResult(result) else current
    private suspend fun openSessionLocked(remoteSessionId: String, preserveHistory: Boolean = false) {
        val s = state.value; val c = checkNotNull(client)
        // A reader-owned remote session is never reopened through the free-chat route.
        if (repository.load().readerSessions.any { it.remoteSessionId == remoteSessionId } ||
            remoteSessionId in repository.privateTaskIds(listOf(remoteSessionId))) {
            mutableState.update { it.copy(errorKind = AcpErrorKind.RESTORE, errorMessage = "Reader-owned session cannot be opened here") }
            return
        }
        if (!s.capabilities.loadSession && !s.capabilities.supportsResumeSession) { mutableState.update { it.copy(errorMessage = "Agent does not support loading or resuming sessions", replayNotice = "Session cannot be restored") }; return }
        leaveSession(); val gen = generation.get(); val sessionGen = sessionGeneration.get()
        if (s.capabilities.loadSession) {
            mutableState.update { AcpSessionReducer.beginHistory(it, remoteSessionId, preserveHistory) }
            try { val result = c.loadSession(remoteSessionId, sessionCwd, sessionServers); c.awaitNotifications(); if (gen == generation.get() && sessionGen == sessionGeneration.get()) mutableState.update { AcpSessionReducer.finishHistory(it).copy(configOptions = historyOptions(result, it.configOptions), replayNotice = null) } } catch (e: Exception) { if (gen == generation.get() && sessionGen == sessionGeneration.get()) mutableState.update { it.copy(sessionId = null, isLoadingHistory = false, historyBuffer = emptyList(), errorMessage = "Unable to load session") }; throw e }
        } else {
            mutableState.update { AcpSessionReducer.beginHistory(it, remoteSessionId, preserveHistory) }
            try { val result = c.resumeSession(remoteSessionId, sessionCwd, sessionServers); c.awaitNotifications(); if (gen != generation.get() || sessionGen != sessionGeneration.get()) return
                mutableState.update { AcpSessionReducer.finishHistory(it, preserveExistingIfEmpty = preserveHistory).copy(configOptions = historyOptions(result, it.configOptions), replayNotice = "Session resumed without replaying history") }
            } catch (e: Exception) { if (gen == generation.get() && sessionGen == sessionGeneration.get()) mutableState.update { it.copy(sessionId = null, isLoadingHistory = false, historyBuffer = emptyList(), errorMessage = "Unable to resume session") }; throw e }
        }
        if (gen == generation.get() && sessionGen == sessionGeneration.get()) record(remoteSessionId)
    }
    fun sendPrompt(text: String): Job {
        val s = state.value; val c = checkNotNull(client); val id = checkNotNull(s.sessionId); check(!s.isLoadingHistory && !s.isChangingSession && s.updatingConfigIds.isEmpty() && s.connectionStatus == AcpConnectionStatus.CONNECTED && s.turnState != AcpTurnState.STREAMING && s.turnState != AcpTurnState.CANCELLING); require(text.isNotBlank())
        val gen = generation.get(); val sg = sessionGeneration.get()
        check(mutableState.compareAndSet(s, s.copy(messages = s.messages + AcpMessageItem(role = "user", text = text),
            liveTurn = AcpMessageItem(role = "assistant"), turnState = AcpTurnState.STREAMING)))
        return scope.launch { try { val result = c.prompt(id, text); c.awaitNotifications(); if (gen == generation.get() && sg == sessionGeneration.get() && state.value.sessionId == id) mutableState.update { current -> val turn = current.liveTurn?.copy(stopReason = result.string("stopReason")); current.copy(messages = current.messages + listOfNotNull(turn), liveTurn = null, turnState = AcpTurnState.IDLE) } } catch (e: Exception) { if (e is CancellationException) throw e; if (gen == generation.get() && sg == sessionGeneration.get() && state.value.sessionId == id) mutableState.update { AcpSessionReducer.interrupt(it).copy(errorMessage = "Prompt interrupted", errorKind = if (e.isAcpAuthenticationRequired()) AcpErrorKind.AUTHENTICATION_REQUIRED else null) } } }.also { promptJob = it }
    }
    suspend fun cancelActiveTurn() = switchMutex.withLock {
        val c = client ?: return@withLock
        val old = mutableState.getAndUpdate { if (it.turnState == AcpTurnState.STREAMING && it.sessionId != null)
            it.copy(turnState = AcpTurnState.CANCELLING, pendingPermissions = emptyList()) else it }
        val id = old.sessionId ?: return@withLock
        if (old.turnState != AcpTurnState.STREAMING) return@withLock
        val gen = generation.get(); val sg = sessionGeneration.get(); val turn = old.liveTurn?.id
        try {
            c.cancel(id)
            old.pendingPermissions.forEach { c.respond(it.requestId, permissionOutcomeJson(AcpPermissionOutcome.Cancelled)) }
        } catch (e: CancellationException) { throw e } catch (_: Exception) {
            closeRouteLocked("Could not cancel"); return@withLock
        }
        cancelWatchdog?.cancel()
        cancelWatchdog = scope.launch {
            delay(10_000)
            switchMutex.withLock {
                val now = state.value
                if (generation.get() == gen && sessionGeneration.get() == sg && now.liveTurn?.id == turn && now.turnState == AcpTurnState.CANCELLING) {
                    cancelWatchdog = null
                    closeRouteLocked("Cancellation not acknowledged")
                }
            }
        }
    }
    private suspend fun closeRouteLocked(error: String?) {
        generation.incrementAndGet(); sessionGeneration.incrementAndGet()
        cancelWatchdog?.cancel(); cancelWatchdog = null
        observers?.cancel(); promptJob?.cancel(); promptJob = null
        val old = client; client = null
        mutableState.update {
            AcpSessionReducer.interrupt(it).copy(sessionId = null, isLoadingHistory = false,
                connectionStatus = AcpConnectionStatus.DISCONNECTED, errorMessage = error, errorKind = null, isChangingSession = false, isRefreshingSessions = false) }
        old?.close()
    }
    suspend fun changeRoute(connectionId: String? = null, profileId: String? = null, change: suspend () -> Unit) = switchMutex.withLock {
        val s = state.value
        val affected = (connectionId != null && connectionId == s.activeConnectionId) || (profileId != null && profileId == s.activeProfileId)
        if (!affected) return@withLock change()
        // Block sends before persistence, but notify entry routing only after the new configuration is visible.
        closeRouteLocked(null)
        try { change() } finally { mutableState.value = AcpSessionUiState() }
    }
    suspend fun updateConfigOption(option: AcpConfigOption, value: String) {
        val initial = state.value
        val id = initial.sessionId ?: return
        val c = client ?: return
        val gen = generation.get()
        val sessionGen = sessionGeneration.get()
        // Each result can contain all config options; never overlap writes in one session.
        // A new session has an independent scope and is not blocked by a previous session's late response.
        var accepted: AcpConfigOption? = null
        mutableState.update { current ->
            val actual = current.configOptions.find { it.id == option.id && it.source == option.source }
            accepted = actual?.takeIf {
                generation.get() == gen && sessionGeneration.get() == sessionGen && current.sessionId == id &&
                    current.connectionStatus == AcpConnectionStatus.CONNECTED && !current.isLoadingHistory &&
                    !current.isChangingSession && current.turnState != AcpTurnState.STREAMING &&
                    current.turnState != AcpTurnState.CANCELLING && current.updatingConfigIds.isEmpty() && it.currentValue != value &&
                    (if (it.valueType == AcpConfigValueType.BOOLEAN) value in setOf("true", "false") else it.choices.any { choice -> choice.value == value })
            }
            if (accepted != null) current.copy(updatingConfigIds = setOf(option.id)) else current
        }
        val actual = accepted ?: return
        fun currentRoute(s: AcpSessionUiState) = generation.get() == gen && sessionGeneration.get() == sessionGen && s.sessionId == id
        try {
            val result = when (actual.source) {
                AcpConfigOptionSource.CONFIG_OPTION -> c.setConfigOption(id, actual.id, value, actual.valueType)
                AcpConfigOptionSource.LEGACY_MODEL -> c.setModel(id, value)
                AcpConfigOptionSource.LEGACY_MODE -> c.setMode(id, value)
            }
            c.awaitNotifications()
            var unconfirmed = false
            mutableState.update { s ->
                if (!currentRoute(s)) s
                else {
                    val (merged, confirmed) = s.configOptions.mergeConfigSetResult(actual, value, result)
                    val isCritical = actual.overrideWith(value).isCritical()
                    val valueConfirmed = merged.any { it.id == actual.id && it.source == actual.source && it.currentValue == value }
                    if (if (isCritical) !valueConfirmed else !confirmed) {
                        unconfirmed = true
                        s.copy(configOptions = merged, errorMessage = "Could not change configuration", errorKind = null)
                    } else s.copy(
                        configOptions = merged,
                        errorMessage = s.errorMessage.takeUnless { it == "Could not change configuration" },
                        errorKind = if (s.errorMessage == "Could not change configuration") null else s.errorKind
                    )
                }
            }
            if (unconfirmed) return
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            mutableState.update { if (currentRoute(it)) it.copy(errorKind = e.acpKind(), errorMessage = "Could not change configuration") else it }
        } finally {
            mutableState.update { if (currentRoute(it)) it.copy(updatingConfigIds = it.updatingConfigIds - actual.id) else it }
        }
    }
    suspend fun respondPermission(request: AcpPermissionRequest, outcome: AcpPermissionOutcome) = switchMutex.withLock {
        val c = client ?: return@withLock
        if (state.value.pendingPermissions.none { it === request }) return@withLock
        c.respond(request.requestId, permissionOutcomeJson(outcome))
        mutableState.update { it.copy(pendingPermissions = it.pendingPermissions.filterNot { p -> p === request }) }
    }
    fun clearError() { mutableState.update { it.copy(errorMessage = null, errorKind = null) } }
    suspend fun disconnect() = switchMutex.withLock { leaveSession(); generation.incrementAndGet(); observers?.cancel(); client?.close(); client = null; mutableState.update { AcpSessionReducer.interrupt(it).copy(connectionStatus = AcpConnectionStatus.DISCONNECTED, isChangingSession = false, isRefreshingSessions = false) } }
}
