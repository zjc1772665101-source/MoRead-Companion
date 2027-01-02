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

data class AcpProfileConfigState(
    val profileId: String,
    val route: AcpBookRouteKey,
    val options: List<AcpConfigOption> = emptyList(),
    val loading: Boolean = false,
    val updatingOptionIds: Set<String> = emptySet(),
    val errorRes: Int? = null
)

@Singleton class AcpSessionManager @Inject constructor(
    @ApplicationScope private val scope: CoroutineScope,
    @AcpHttpClient private val http: OkHttpClient,
    private val repository: AcpRepository,
    private val discovery: AcpBridgeDiscoveryClient,
    private val globalPresets: com.mozhi.reader.core.datastore.GlobalPromptPresetStore,
    private val userMaskStore: com.mozhi.reader.core.datastore.UserMaskStore
) {
    private val mutableState = MutableStateFlow(AcpSessionUiState())
    val state: StateFlow<AcpSessionUiState> = mutableState.asStateFlow()
    private val _profileConfig = MutableStateFlow<AcpProfileConfigState?>(null)
    val profileConfig: StateFlow<AcpProfileConfigState?> = _profileConfig.asStateFlow()
    private val profileConfigMutex = Mutex()
    var contextProvider: AcpContextProvider = NoOpAcpContextProvider
    private val generation = AtomicLong()
    private val sessionGeneration = AtomicLong()
    private val switchMutex = Mutex()
    private val sessionListMutex = Mutex()
    private val contextOptionsMutex = Mutex()
    private val contextWriteLock = Any()
    private val promptDispatchMutex = Mutex()
    private var pendingContextWrite: Deferred<Boolean>? = null
    @Volatile private var presetContextWriteFailed: Boolean = false
    @Volatile private var maskContextWriteFailed: Boolean = false
    @Volatile private var activeTurnDispatched: Boolean = false
    @Volatile private var activeTurnCancelledLocally: Boolean = false
    @Volatile private var activeSetupConfig: AcpRemoteConfig? = null
    private var sessionCwd: String? = null
    private var sessionServers: List<JsonObject>? = null
    internal var transportFactory: ((AcpAgentProfile, AcpConnectionConfig) -> AcpTransport)? = null
    private var client: AcpClient? = null
    private var observers: Job? = null
    private var promptJob: Job? = null
    private var cancelWatchdog: Job? = null
    private fun createClient(route: AcpRepository.RouteSnapshot) = route.createClient(http, scope, transportFactory)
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
        c.notificationHandler = { n ->
            if (generation.get() == gen) {
                activeSetupConfig?.accept(n)
                if (n.method == "session/update") { val p = n.params as? JsonObject; val id = p?.string("sessionId"); val update = p?.obj("update"); if (id != null && update != null) mutableState.update { AcpSessionReducer.update(it, id, parseSessionUpdate(update)) } }
            }
        }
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
        val wasDispatched = activeTurnDispatched
        activeTurnDispatched = false
        activeTurnCancelledLocally = true
        if (c != null) {
            if (wasDispatched && old.sessionId != null && old.turnState in setOf(AcpTurnState.STREAMING, AcpTurnState.CANCELLING)) runCatching { c.cancel(old.sessionId) }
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
        val c = checkNotNull(client); leaveSession(); val gen = generation.get(); val sessionGen = sessionGeneration.get()
        val result = c.newSession(sessionCwd, sessionServers)
        if (gen != generation.get() || sessionGen != sessionGeneration.get()) return
        val id = requireNotNull(result.string("sessionId"))
        val initialOptions = parseConfigOptionsFromSessionResult(result)
        val profileId = state.value.activeProfileId
        val route = profileId?.let { repository.state.value.routeKey(it) }
        val remoteConfig = AcpRemoteConfig(c, id, initialOptions) { updated ->
            if (gen == generation.get() && sessionGen == sessionGeneration.get()) {
                mutableState.update { s -> if (s.sessionId == id) s.copy(configOptions = updated) else s }
            }
        }
        mutableState.update { it.copy(sessionId = id, sessionTitle = null, messages = emptyList(), historyBuffer = emptyList(), liveTurn = null, turnState = AcpTurnState.IDLE, isLoadingHistory = false, configOptions = initialOptions, replayNotice = null, errorMessage = null, errorKind = null, pendingPermissions = emptyList()) }
        if (route != null) {
            val defaults = repository.state.value.effectiveProfileOverrides(route)
            if (defaults.isNotEmpty()) {
                activeSetupConfig = remoteConfig
                try {
                    remoteConfig.applyProfileDefaults(defaults) {
                        if (gen != generation.get() || sessionGen != sessionGeneration.get() ||
                            repository.state.value.routeKey(route.profileId) != route) throw CancellationException()
                    }
                } finally {
                    if (activeSetupConfig === remoteConfig) activeSetupConfig = null
                }
            }
        }
        if (gen != generation.get() || sessionGen != sessionGeneration.get()) return
        record(id)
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
    fun updateFreeChatContextOptions(injectPresets: Boolean? = null, injectMask: Boolean? = null): Deferred<Boolean> {
        synchronized(contextWriteLock) {
            val previous = pendingContextWrite
            val deferred = scope.async {
                previous?.await()
                contextOptionsMutex.withLock {
                    try {
                        repository.updateFreeChatContextOptions(injectPresets, injectMask)
                        if (injectPresets != null) presetContextWriteFailed = false
                        if (injectMask != null) maskContextWriteFailed = false
                        true
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        if (injectPresets != null) presetContextWriteFailed = true
                        if (injectMask != null) maskContextWriteFailed = true
                        mutableState.update { it.copy(errorMessage = "Could not change configuration", errorKind = null) }
                        false
                    }
                }
            }
            pendingContextWrite = deferred
            return deferred
        }
    }

    suspend fun setFreeChatContextOptions(injectPresets: Boolean, injectMask: Boolean): Boolean =
        updateFreeChatContextOptions(injectPresets, injectMask).await()

    private fun editProfileConfig(profileId: String, route: AcpBookRouteKey, transform: (AcpProfileConfigState) -> AcpProfileConfigState) {
        _profileConfig.update { current ->
            if (current?.profileId == profileId && current.route == route) transform(current) else current
        }
    }

    fun dismissProfileConfig() { _profileConfig.value = null }

    private suspend fun probeProfileOptions(profileId: String, route: AcpBookRouteKey): List<AcpConfigOption> {
        val captured = repository.snapshotRoute(profileId)
        if (captured.key() != route) throw CancellationException()
        val probeClient = createClient(captured)
        return repository.probeCompanionConfig(captured, bookId = null, probeClient) {
            if (repository.state.value.routeKey(profileId) != route) throw CancellationException()
        }
    }

    suspend fun loadProfileConfig(profileId: String) {
        loadProfileConfigInternal(profileId)
    }

    private suspend fun loadProfileConfigInternal(profileId: String, expectedRoute: AcpBookRouteKey? = null): List<AcpConfigOption>? {
        val route = repository.load().routeKey(profileId) ?: return null
        if (expectedRoute != null && route != expectedRoute) return null
        if (!profileConfigMutex.tryLock()) return null
        return try {
            if (expectedRoute != null && repository.state.value.routeKey(profileId) != expectedRoute) return null
            _profileConfig.value = AcpProfileConfigState(profileId, route, loading = true)
            val rawOptions = probeProfileOptions(profileId, route)
            if (expectedRoute != null && repository.state.value.routeKey(profileId) != expectedRoute) return null
            val preview = rawOptions.previewOverrides(repository.state.value.effectiveProfileOverrides(route))
            editProfileConfig(profileId, route) { it.copy(options = preview) }
            rawOptions
        } catch (e: Exception) {
            if (e is CancellationException) {
                editProfileConfig(profileId, route) { it.copy(loading = false) }
                throw e
            }
            editProfileConfig(profileId, route) { it.copy(errorRes = e.acpErrorStringRes()) }
            null
        } finally {
            editProfileConfig(profileId, route) { it.copy(loading = false) }
            profileConfigMutex.unlock()
        }
    }

    internal suspend fun syncIdleSessionOption(expectedRoute: AcpBookRouteKey, override: AcpBookConfigOverride) {
        val capturedGen = generation.get()
        val capturedSessionGen = sessionGeneration.get()
        val live = state.value
        val sessionId = live.sessionId ?: return
        if (repository.state.value.routeKey(expectedRoute.profileId) != expectedRoute) return
        if (live.activeProfileId == expectedRoute.profileId && live.activeConnectionId == expectedRoute.connectionId &&
            live.connectionStatus == AcpConnectionStatus.CONNECTED &&
            !live.isChangingSession && !live.isLoadingHistory &&
            live.turnState == AcpTurnState.IDLE && live.updatingConfigIds.isEmpty()) {
            val liveOption = live.configOptions.firstOrNull { it.accepts(override) }
            if (liveOption != null && liveOption.currentValue != override.value) {
                updateConfigOption(
                    option = liveOption,
                    value = override.value,
                    persistDefault = false,
                    expectedProfileId = expectedRoute.profileId,
                    expectedSessionId = sessionId,
                    expectedGen = capturedGen,
                    expectedSessionGen = capturedSessionGen
                )
            }
        }
    }

    internal suspend fun syncIdleSessionToProfileDefaults(expectedRoute: AcpBookRouteKey, defaults: List<AcpConfigOption>) {
        val capturedGen = generation.get()
        val capturedSessionGen = sessionGeneration.get()
        val initial = state.value
        val sessionId = initial.sessionId ?: return
        if (repository.state.value.routeKey(expectedRoute.profileId) != expectedRoute) return
        if (initial.activeProfileId != expectedRoute.profileId || initial.activeConnectionId != expectedRoute.connectionId ||
            initial.connectionStatus != AcpConnectionStatus.CONNECTED ||
            initial.isChangingSession || initial.isLoadingHistory ||
            initial.turnState != AcpTurnState.IDLE || initial.updatingConfigIds.isNotEmpty()) return
        defaults.forEach { defaultOption ->
            val current = state.value
            if (generation.get() != capturedGen || sessionGeneration.get() != capturedSessionGen ||
                repository.state.value.routeKey(expectedRoute.profileId) != expectedRoute ||
                current.activeProfileId != expectedRoute.profileId ||
                current.activeConnectionId != expectedRoute.connectionId ||
                current.sessionId != sessionId ||
                current.connectionStatus != AcpConnectionStatus.CONNECTED ||
                current.isChangingSession || current.isLoadingHistory ||
                current.turnState != AcpTurnState.IDLE || current.updatingConfigIds.isNotEmpty()) return
            val defaultValue = defaultOption.currentValue ?: return@forEach
            val liveOption = current.configOptions.firstOrNull {
                it.id == defaultOption.id && it.source == defaultOption.source && it.valueType == defaultOption.valueType
            } ?: return@forEach
            if (liveOption.currentValue != defaultValue && liveOption.accepts(defaultOption.overrideWith(defaultValue))) {
                updateConfigOption(
                    option = liveOption,
                    value = defaultValue,
                    persistDefault = false,
                    expectedProfileId = expectedRoute.profileId,
                    expectedSessionId = sessionId,
                    expectedGen = capturedGen,
                    expectedSessionGen = capturedSessionGen
                )
            }
        }
    }

    suspend fun resetProfileConfig(profileId: String) {
        val route = repository.load().routeKey(profileId) ?: return
        if (!profileConfigMutex.tryLock()) return
        try {
            repository.clearProfileConfigOverrides(route)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            editProfileConfig(profileId, route) { it.copy(errorRes = com.mozhi.reader.R.string.acp_error) }
            return
        } finally {
            profileConfigMutex.unlock()
        }
        val defaults = loadProfileConfigInternal(profileId, expectedRoute = route) ?: return
        if (repository.state.value.routeKey(profileId) == route) {
            syncIdleSessionToProfileDefaults(route, defaults)
        }
    }

    suspend fun updateProfileConfig(profileId: String, option: AcpConfigOption, value: String) {
        val current = profileConfig.value?.takeIf { it.profileId == profileId && !it.loading } ?: return
        val route = current.route
        val override = option.overrideWith(value)
        if (current.options.none { it.accepts(override) }) return
        editProfileConfig(profileId, route) { it.copy(updatingOptionIds = it.updatingOptionIds + option.id, errorRes = null) }
        try {
            if (repository.state.value.routeKey(profileId) != route) return
            repository.setProfileConfigOverride(route, override)
            editProfileConfig(profileId, route) { it.copy(options = it.options.previewOverrides(mapOf(option.id to override))) }
            syncIdleSessionOption(route, override)
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            editProfileConfig(profileId, route) { it.copy(errorRes = com.mozhi.reader.R.string.acp_error) }
        } finally {
            editProfileConfig(profileId, route) { it.copy(updatingOptionIds = it.updatingOptionIds - option.id) }
        }
    }

    fun sendPrompt(text: String): Job {
        val s = state.value; val c = checkNotNull(client); val id = checkNotNull(s.sessionId); check(!s.isLoadingHistory && !s.isChangingSession && s.updatingConfigIds.isEmpty() && s.connectionStatus == AcpConnectionStatus.CONNECTED && s.turnState != AcpTurnState.STREAMING && s.turnState != AcpTurnState.CANCELLING); require(text.isNotBlank())
        val gen = generation.get(); val sg = sessionGeneration.get()
        activeTurnDispatched = false
        activeTurnCancelledLocally = false
        check(mutableState.compareAndSet(s, s.copy(messages = s.messages + AcpMessageItem(role = "user", text = text),
            liveTurn = AcpMessageItem(role = "assistant"), turnState = AcpTurnState.STREAMING)))
        return scope.launch {
            try {
                synchronized(contextWriteLock) { pendingContextWrite }?.await()
                val wireText = contextOptionsMutex.withLock {
                    if (presetContextWriteFailed || maskContextWriteFailed) null else buildWirePrompt(text)
                }
                if (wireText == null) {
                    if (gen == generation.get() && sg == sessionGeneration.get() && state.value.sessionId == id) {
                        mutableState.update { AcpSessionReducer.interrupt(it, cancelled = true).copy(errorMessage = "Could not change configuration", errorKind = null) }
                    }
                    return@launch
                }
                val result = supervisorScope {
                    val promptCall = promptDispatchMutex.withLock {
                        if (activeTurnCancelledLocally || gen != generation.get() || sg != sessionGeneration.get() ||
                            state.value.sessionId != id || state.value.turnState != AcpTurnState.STREAMING) {
                            null
                        } else {
                            activeTurnDispatched = true
                            async(start = CoroutineStart.UNDISPATCHED) { c.prompt(id, wireText) }
                        }
                    }
                    promptCall?.await()
                } ?: return@launch
                activeTurnDispatched = false
                c.awaitNotifications()
                if (gen == generation.get() && sg == sessionGeneration.get() && state.value.sessionId == id)
                    mutableState.update { current ->
                        val turn = current.liveTurn?.copy(stopReason = result.string("stopReason"))
                        current.copy(messages = current.messages + listOfNotNull(turn), liveTurn = null, turnState = AcpTurnState.IDLE)
                    }
            } catch (e: Exception) {
                activeTurnDispatched = false
                if (e is CancellationException) throw e
                if (gen == generation.get() && sg == sessionGeneration.get() && state.value.sessionId == id)
                    mutableState.update { AcpSessionReducer.interrupt(it).copy(errorMessage = "Prompt interrupted", errorKind = if (e.isAcpAuthenticationRequired()) AcpErrorKind.AUTHENTICATION_REQUIRED else null) }
            }
        }.also { promptJob = it }
    }

    private suspend fun buildWirePrompt(text: String): String {
        val saved = repository.state.value
        if (!saved.freeChatInjectPresets && !saved.freeChatInjectMask) return text
        val maskBlock = if (saved.freeChatInjectMask) {
            userMaskStore.activeMask()?.let { com.mozhi.reader.ai.prompt.CompanionContextBuilder.userMaskBlock(it) }.orEmpty()
        } else ""
        val enabledPresets = if (saved.freeChatInjectPresets) globalPresets.current().filter { it.enabled && it.prompt.isNotBlank() } else emptyList()
        if (maskBlock.isBlank() && enabledPresets.isEmpty()) return text
        val wrappedUser = "$FREE_CHAT_USER_START\n$text\n$FREE_CHAT_USER_END"
        val messages = buildList {
            if (maskBlock.isNotBlank()) add(com.mozhi.reader.ai.client.ChatMessage(com.mozhi.reader.ai.client.ChatRole.SYSTEM, maskBlock))
            add(com.mozhi.reader.ai.client.ChatMessage(com.mozhi.reader.ai.client.ChatRole.USER, wrappedUser))
        }
        val injected = if (enabledPresets.isEmpty()) messages else com.mozhi.reader.ai.prompt.GlobalPromptInjector.inject(messages, enabledPresets)
        val sys = injected.firstOrNull { it.role == com.mozhi.reader.ai.client.ChatRole.SYSTEM }?.content.orEmpty()
        val usr = injected.lastOrNull { it.role == com.mozhi.reader.ai.client.ChatRole.USER }?.content ?: wrappedUser
        val assembled = if (sys.isBlank()) usr else "$sys\n\n$usr"
        return "$FREE_CHAT_WRAP_START\n$assembled\n$FREE_CHAT_WRAP_END"
    }
    suspend fun cancelActiveTurn() = switchMutex.withLock {
        val c = client ?: return@withLock
        var cancelledBeforeDispatch = false
        val old: AcpSessionUiState
        val gen: Long
        val sg: Long
        val turn: String?
        val decision = promptDispatchMutex.withLock {
            val current = state.value
            if (current.turnState != AcpTurnState.STREAMING || current.sessionId == null) return@withLock null
            val beforeDispatch = !activeTurnDispatched
            val previous = if (beforeDispatch) {
                activeTurnCancelledLocally = true
                mutableState.getAndUpdate {
                    if (it.turnState == AcpTurnState.STREAMING && it.sessionId != null)
                        AcpSessionReducer.interrupt(it, cancelled = true)
                    else it
                }
            } else {
                mutableState.getAndUpdate {
                    if (it.turnState == AcpTurnState.STREAMING && it.sessionId != null)
                        it.copy(turnState = AcpTurnState.CANCELLING, pendingPermissions = emptyList())
                    else it
                }
            }
            Triple(beforeDispatch, previous, Triple(generation.get(), sessionGeneration.get(), previous.liveTurn?.id))
        } ?: return@withLock
        cancelledBeforeDispatch = decision.first
        old = decision.second
        gen = decision.third.first
        sg = decision.third.second
        turn = decision.third.third
        val id = old.sessionId ?: return@withLock
        if (old.turnState != AcpTurnState.STREAMING) return@withLock
        if (cancelledBeforeDispatch) {
            promptJob?.cancel()
            old.pendingPermissions.forEach { runCatching { c.respond(it.requestId, permissionOutcomeJson(AcpPermissionOutcome.Cancelled)) } }
            return@withLock
        }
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
        activeTurnDispatched = false
        activeTurnCancelledLocally = true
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
    suspend fun updateConfigOption(
        option: AcpConfigOption,
        value: String,
        persistDefault: Boolean = true,
        expectedProfileId: String? = null,
        expectedSessionId: String? = null,
        expectedGen: Long? = null,
        expectedSessionGen: Long? = null
    ) {
        val initial = state.value
        val id = expectedSessionId ?: initial.sessionId ?: return
        val c = client ?: return
        val gen = expectedGen ?: generation.get()
        val sessionGen = expectedSessionGen ?: sessionGeneration.get()
        if (generation.get() != gen || sessionGeneration.get() != sessionGen || initial.sessionId != id ||
            (expectedProfileId != null && initial.activeProfileId != expectedProfileId)) return
        // Each result can contain all config options; never overlap writes in one session.
        // A new session has an independent scope and is not blocked by a previous session's late response.
        var accepted: AcpConfigOption? = null
        mutableState.update { current ->
            val actual = current.configOptions.find { it.id == option.id && it.source == option.source }
            accepted = actual?.takeIf {
                generation.get() == gen && sessionGeneration.get() == sessionGen && current.sessionId == id &&
                    (expectedProfileId == null || current.activeProfileId == expectedProfileId) &&
                    current.connectionStatus == AcpConnectionStatus.CONNECTED && !current.isLoadingHistory &&
                    !current.isChangingSession && current.turnState != AcpTurnState.STREAMING &&
                    current.turnState != AcpTurnState.CANCELLING && current.updatingConfigIds.isEmpty() && it.currentValue != value &&
                    (if (it.valueType == AcpConfigValueType.BOOLEAN) value in setOf("true", "false") else it.choices.any { choice -> choice.value == value })
            }
            if (accepted != null) current.copy(updatingConfigIds = setOf(option.id)) else current
        }
        val actual = accepted ?: return
        fun currentRoute(s: AcpSessionUiState) =
            generation.get() == gen && sessionGeneration.get() == sessionGen && s.sessionId == id &&
                (expectedProfileId == null || s.activeProfileId == expectedProfileId)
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
            if (persistDefault) {
                val activeProfile = state.value.activeProfileId
                val route = activeProfile?.let { repository.state.value.routeKey(it) }
                if (route != null && currentRoute(state.value)) {
                    val persisted = actual.overrideWith(value)
                    repository.setProfileConfigOverride(route, persisted)
                }
            }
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
