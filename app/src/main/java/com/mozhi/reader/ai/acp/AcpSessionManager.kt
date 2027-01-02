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

data class AcpModelProbeState(
    val loading: Boolean = false,
    val option: AcpConfigOption? = null,
    val loaded: Boolean = false,
    val errorRes: Int? = null
)

@Singleton class AcpSessionManager @Inject constructor(
    @ApplicationScope private val scope: CoroutineScope,
    @AcpHttpClient private val http: OkHttpClient,
    private val repository: AcpRepository,
    private val discovery: AcpBridgeDiscoveryClient,
    private val globalPresets: com.mozhi.reader.core.datastore.GlobalPromptPresetStore,
    private val userMaskStore: com.mozhi.reader.core.datastore.UserMaskStore,
    private val transcriptStore: AcpTranscriptStore,
    private val keepAlive: com.mozhi.reader.ai.chat.CompanionChatKeepAlive
) {
    internal constructor(
        scope: CoroutineScope,
        http: OkHttpClient,
        repository: AcpRepository,
        discovery: AcpBridgeDiscoveryClient,
        globalPresets: com.mozhi.reader.core.datastore.GlobalPromptPresetStore,
        userMaskStore: com.mozhi.reader.core.datastore.UserMaskStore,
        transcriptStore: AcpTranscriptStore
    ) : this(
        scope,
        http,
        repository,
        discovery,
        globalPresets,
        userMaskStore,
        transcriptStore,
        com.mozhi.reader.ai.chat.CompanionChatKeepAlive.NoOp
    )

    internal constructor(
        scope: CoroutineScope,
        http: OkHttpClient,
        repository: AcpRepository,
        discovery: AcpBridgeDiscoveryClient,
        globalPresets: com.mozhi.reader.core.datastore.GlobalPromptPresetStore,
        userMaskStore: com.mozhi.reader.core.datastore.UserMaskStore
    ) : this(
        scope,
        http,
        repository,
        discovery,
        globalPresets,
        userMaskStore,
        AcpTranscriptStore.forDir(null),
        com.mozhi.reader.ai.chat.CompanionChatKeepAlive.NoOp
    )

    private val mutableState = MutableStateFlow(AcpSessionUiState())
    val state: StateFlow<AcpSessionUiState> = mutableState.asStateFlow()
    val completedTurns: StateFlow<Long> = object : StateFlow<Long> {
        override val value: Long get() = mutableState.value.completedTurns
        override val replayCache: List<Long> get() = listOf(value)
        override suspend fun collect(collector: FlowCollector<Long>): Nothing {
            mutableState.map { it.completedTurns }.distinctUntilChanged().collect(collector)
            error("StateFlow collection terminated unexpectedly")
        }
    }
    private val _profileConfig = MutableStateFlow<AcpProfileConfigState?>(null)
    val profileConfig: StateFlow<AcpProfileConfigState?> = _profileConfig.asStateFlow()
    private val modelProbeLock = Any()
    private val modelProbeJobs = mutableMapOf<AcpBookRouteKey, Job>()
    private val _probedModels = MutableStateFlow<Map<AcpBookRouteKey, AcpModelProbeState>>(emptyMap())
    val probedModels: StateFlow<Map<AcpBookRouteKey, AcpModelProbeState>> = _probedModels.asStateFlow()
    private val profileConfigMutex = Mutex()
    private val cacheMutex = Mutex()
    private val persistSeq = AtomicLong(0L)
    private val lastPersistedSeq = HashMap<String, Long>()
    private val activePersistJobs = java.util.Collections.synchronizedSet(mutableSetOf<Job>())
    internal var clockMs: () -> Long = System::currentTimeMillis
    @Volatile private var lastForegroundReconnectAtMs: Long = Long.MIN_VALUE / 2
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
    @Volatile private var manualDisconnect: Boolean = false
    @Volatile private var activeResumable: ResumableAcpTransport? = null
    private var sessionCwd: String? = null
    private var sessionServers: List<JsonObject>? = null
    internal var transportFactory: ((AcpAgentProfile, AcpConnectionConfig) -> AcpTransport)? = null
    internal var resumableFactory: ((AcpRepository.RouteSnapshot) -> ResumableAcpTransport)? = null
    private var client: AcpClient? = null
    private var observers: Job? = null
    private var promptJob: Job? = null
    private var cancelWatchdog: Job? = null

    private fun createClient(route: AcpRepository.RouteSnapshot) = route.createClient(http, scope, transportFactory)

    private fun createChatClient(route: AcpRepository.RouteSnapshot): AcpClient {
        val customResumable = resumableFactory?.invoke(route)
        if (customResumable != null) {
            activeResumable = customResumable
            return AcpClient(customResumable, scope)
        }
        if (transportFactory != null || route.connection.mode != AcpEndpointMode.BRIDGE) {
            activeResumable = null
            return createClient(route)
        }
        val url = buildWebSocketUrl(route.connection, route.profile.agentId).getOrThrow()
        val resumable = ResumableAcpTransport(scope, { enableResume, resumeToken, lastSeq ->
            WebSocketAcpTransport(http, url, route.token, enableResume, resumeToken, lastSeq)
        })
        activeResumable = resumable
        return AcpClient(resumable, scope)
    }

    private suspend fun isOwnedPrivateSession(sessionId: String): Boolean =
        repository.state.value.readerSessions.any { it.remoteSessionId == sessionId } ||
            sessionId in repository.privateTaskIds(listOf(sessionId))

    private fun isRouteStillCurrent(connectionId: String, profileId: String, expectedScope: String?): Boolean {
        val saved = repository.state.value
        val liveProfile = saved.profiles.find { it.id == profileId } ?: return false
        val liveConn = saved.connections.find { it.id == connectionId } ?: return false
        return expectedScope == null || "${liveProfile.id}:${liveProfile.routeRevision}:${liveConn.routeRevision}" == expectedScope
    }

    private fun schedulePersistTranscript(snapshot: AcpSessionUiState): Job? {
        val connectionId = snapshot.activeConnectionId ?: return null
        val profileId = snapshot.activeProfileId ?: return null
        val sessionId = snapshot.sessionId ?: return null
        if (snapshot.isLoadingHistory) return null
        val items = snapshot.messages + listOfNotNull(snapshot.liveTurn?.takeIf {
            it.text.isNotBlank() || it.thought.isNotBlank() || it.toolCalls.isNotEmpty()
        })
        if (items.isEmpty() && snapshot.sessionTitle.isNullOrBlank()) return null
        val seq = persistSeq.incrementAndGet()
        val key = "$connectionId\u0000$profileId\u0000$sessionId"
        val job = scope.launch {
            cacheMutex.withLock {
                if (seq < (lastPersistedSeq[key] ?: 0L)) return@withLock
                if (!isRouteStillCurrent(connectionId, profileId, snapshot.draftScope)) return@withLock
                if (isOwnedPrivateSession(sessionId)) return@withLock
                if (!isRouteStillCurrent(connectionId, profileId, snapshot.draftScope)) return@withLock
                val cached = items.map { it.toCachedMessage() }
                runCatching {
                    transcriptStore.saveTranscript(
                        connectionId = connectionId,
                        profileId = profileId,
                        remoteSessionId = sessionId,
                        title = sanitizeAcpSensitiveText(snapshot.sessionTitle.orEmpty()),
                        messages = cached
                    )
                    lastPersistedSeq[key] = seq
                    mutableState.update { s ->
                        if (s.activeConnectionId == connectionId && s.activeProfileId == profileId) {
                            s.copy(cachedSessionIds = s.cachedSessionIds + sessionId)
                        } else s
                    }
                }
            }
        }
        activePersistJobs.add(job)
        job.invokeOnCompletion { activePersistJobs.remove(job) }
        return job
    }

    private suspend fun awaitPendingPersists() {
        while (true) {
            val pending = synchronized(activePersistJobs) { activePersistJobs.toList() }
            if (pending.isEmpty()) return
            pending.forEach { it.join() }
        }
    }

    internal suspend fun awaitPendingPersistsForTest() = awaitPendingPersists()

    private suspend fun loadCachedMessages(connectionId: String, profileId: String, remoteSessionId: String): AcpCachedTranscript? {
        if (isOwnedPrivateSession(remoteSessionId)) return null
        return transcriptStore.loadTranscript(connectionId, profileId, remoteSessionId)
    }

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
        manualDisconnect = false
        val previous = state.value
        val sameProfile = previous.activeProfileId == profileId && !startNewSession
        val previousVisibleId = if (sameProfile) (previous.sessionId ?: previous.offlineSessionId) else null
        val gen = generation.incrementAndGet()
        leaveSession { prev ->
            AcpSessionUiState(
                activeProfileId = profileId,
                activeConnectionId = prev.activeConnectionId.takeIf { sameProfile },
                connectionStatus = AcpConnectionStatus.CONNECTING,
                draftScope = prev.draftScope.takeIf { sameProfile },
                sessionId = null,
                offlineSessionId = previousVisibleId,
                messages = prev.messages.takeIf { sameProfile }.orEmpty(),
                sessionTitle = prev.sessionTitle.takeIf { sameProfile },
                historySource = if (sameProfile) prev.historySource else AcpHistorySource.NONE,
                cachedSessionIds = prev.cachedSessionIds.takeIf { sameProfile }.orEmpty(),
                isChangingSession = true,
                completedTurns = prev.completedTurns
            )
        }
        sessionGeneration.incrementAndGet()
        activeResumable = null
        observers?.cancel(); promptJob?.cancel(); client?.close(); client = null
        var next: AcpClient? = null
        try {
            val route = repository.snapshotRoute(profileId); val p = route.profile; val c = route.connection
            if (generation.get() != gen) return
            val cachedIds = runCatching { transcriptStore.cachedSessionIds(c.id, p.id) }.getOrDefault(emptySet())
            val sameRoute = sameProfile && previous.activeConnectionId == c.id
            val recent = repository.state.value.recentSessions.firstOrNull { it.profileId == profileId && it.connectionId == c.id }
            val preferredId = if (sameRoute) {
                previousVisibleId ?: recent?.remoteSessionId
            } else if (!startNewSession) {
                recent?.remoteSessionId
            } else null
            val matchesPreviousVisible = sameRoute && preferredId != null && preferredId == previousVisibleId
            val keepPreviousScreen = matchesPreviousVisible &&
                (previous.messages.isNotEmpty() || !previous.sessionTitle.isNullOrBlank())
            val preloaded = if (!startNewSession && !keepPreviousScreen && preferredId != null) {
                loadCachedMessages(c.id, p.id, preferredId)
            } else null
            if (generation.get() != gen) return
            mutableState.update {
                it.copy(
                    activeConnectionId = c.id,
                    draftScope = "${p.id}:${p.routeRevision}:${c.routeRevision}",
                    cachedSessionIds = cachedIds,
                    sessionId = null,
                    offlineSessionId = preferredId.takeIf { keepPreviousScreen || preloaded != null },
                    sessionTitle = when {
                        keepPreviousScreen -> previous.sessionTitle
                        preloaded != null -> preloaded.title.takeIf(String::isNotBlank)
                        else -> null
                    },
                    messages = when {
                        keepPreviousScreen -> previous.messages
                        preloaded != null -> preloaded.messages.map { msg -> msg.toMessageItem() }
                        else -> emptyList()
                    },
                    historySource = when {
                        keepPreviousScreen -> previous.historySource
                        preloaded != null -> AcpHistorySource.OFFLINE_CACHE
                        else -> AcpHistorySource.NONE
                    }
                )
            }
            sessionCwd = if (c.mode == AcpEndpointMode.BRIDGE) null else p.workingDirectory.trim().ifBlank { "/" }
            sessionServers = if (c.mode == AcpEndpointMode.BRIDGE) null else emptyList()
            next = createChatClient(route); client = next
            observe(next, gen)
            next.connect(); val init = next.initialize(); if (generation.get() != gen) { next.close(); return }
            val hasVisibleMessages = mutableState.value.messages.isNotEmpty()
            mutableState.update {
                it.copy(
                    activeConnectionId = c.id,
                    draftScope = "${p.id}:${p.routeRevision}:${c.routeRevision}",
                    connectionStatus = if (keepPreviousScreen || hasVisibleMessages) it.connectionStatus else AcpConnectionStatus.CONNECTED,
                    agentInfo = init.agentInfo,
                    capabilities = init.capabilities
                )
            }
            repository.setLastActiveProfileId(profileId)
            try {
                if (startNewSession || preferredId == null) createNewSessionLocked()
                else openSessionLocked(preferredId, matchesPreviousVisible || preloaded != null)
            } catch (e: CancellationException) { throw e } catch (e: Exception) {
                if (startNewSession || preferredId == null) throw e
                if (gen == generation.get()) mutableState.update {
                    it.copy(
                        sessionId = null,
                        offlineSessionId = it.offlineSessionId ?: preferredId.takeIf { _ -> it.messages.isNotEmpty() },
                        errorKind = if (e.isAcpAuthenticationRequired()) AcpErrorKind.AUTHENTICATION_REQUIRED else AcpErrorKind.RESTORE,
                        errorMessage = "Session unavailable"
                    )
                }
            }
            if (generation.get() == gen) mutableState.update {
                if (it.connectionStatus == AcpConnectionStatus.CONNECTING) it.copy(connectionStatus = AcpConnectionStatus.CONNECTED) else it
            }
        } catch (e: Exception) {
            withContext(NonCancellable) {
                if (generation.compareAndSet(gen, gen + 1)) {
                    observers?.cancel(); client = null; activeResumable = null
                    mutableState.update {
                        if (e is CancellationException) AcpSessionUiState(completedTurns = it.completedTurns) else
                            it.copy(
                                connectionStatus = AcpConnectionStatus.FAILED,
                                isReconnecting = false,
                                reconnectAttempt = 0,
                                errorMessage = "ACP connection failed",
                                errorKind = e.acpKind(),
                                isChangingSession = false
                            )
                    }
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
                if (n.method == "session/update") {
                    val p = n.params as? JsonObject; val id = p?.string("sessionId"); val update = p?.obj("update")
                    if (id != null && update != null) {
                        val parsedUpdate = parseSessionUpdate(update)
                        val updated = mutableState.updateAndGet { AcpSessionReducer.update(it, id, parsedUpdate) }
                        if (parsedUpdate is AcpSessionUpdate.SessionInfoUpdate) {
                            schedulePersistTranscript(updated)
                        }
                    }
                }
            }
        }
        observers = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            launch(start = CoroutineStart.UNDISPATCHED) {
                c.serverRequests.collect { r ->
                    if (generation.get() == gen && r.method == "session/request_permission") {
                        val params = r.params as? JsonObject
                        if (params == null) c.respondError(r.id, -32602, "Invalid params") else {
                            val request = parsePermissionRequest(r.id, params)
                            var accepted = false
                            mutableState.update {
                                accepted = generation.get() == gen && request.sessionId.isNotBlank() &&
                                    request.sessionId == it.sessionId && it.turnState != AcpTurnState.CANCELLING
                                if (accepted) it.copy(pendingPermissions = it.pendingPermissions + request) else it
                            }
                            if (!accepted) runCatching { c.respond(r.id, permissionOutcomeJson(AcpPermissionOutcome.Cancelled)) }
                        }
                    } else runCatching { c.respondError(r.id, -32601, "Method not found") }
                }
            }
            launch(start = CoroutineStart.UNDISPATCHED) {
                c.events.collect { event ->
                    if (generation.get() != gen) return@collect
                    when (event) {
                        is AcpTransportEvent.Opened -> Unit
                        is AcpTransportEvent.Reconnecting -> {
                            mutableState.update {
                                it.copy(
                                    isReconnecting = true,
                                    reconnectAttempt = event.attempt,
                                    reconnectMaxAttempts = event.maxAttempts,
                                    errorMessage = null
                                )
                            }
                        }
                        is AcpTransportEvent.Resumed -> {
                            mutableState.update {
                                it.copy(
                                    isReconnecting = false,
                                    reconnectAttempt = 0,
                                    reconnectMaxAttempts = 0,
                                    connectionStatus = AcpConnectionStatus.CONNECTED,
                                    errorMessage = null
                                )
                            }
                        }
                        is AcpTransportEvent.Closed, is AcpTransportEvent.Failed -> {
                            var persistSnapshot: AcpSessionUiState? = null
                            mutableState.update { s ->
                                val base = AcpSessionReducer.interrupt(s)
                                val hasContent = s.messages.isNotEmpty() || s.liveTurn != null || !s.sessionTitle.isNullOrBlank()
                                if (s.sessionId != null) persistSnapshot = base
                                base.copy(
                                    sessionId = null,
                                    offlineSessionId = if (hasContent) (s.sessionId ?: s.offlineSessionId) else null,
                                    connectionStatus = AcpConnectionStatus.DISCONNECTED,
                                    isReconnecting = false,
                                    reconnectAttempt = 0,
                                    reconnectMaxAttempts = 0,
                                    errorMessage = "ACP connection interrupted"
                                )
                            }
                            persistSnapshot?.let(::schedulePersistTranscript)
                        }
                    }
                }
            }
        }
    }

    private suspend fun leaveSession(replaceState: ((AcpSessionUiState) -> AcpSessionUiState)? = null) {
        cancelWatchdog?.cancel(); cancelWatchdog = null
        sessionGeneration.incrementAndGet()
        val old = mutableState.getAndUpdate {
            replaceState?.invoke(it) ?: AcpSessionReducer.interrupt(it, cancelled = true).copy(
                sessionId = null,
                offlineSessionId = null,
                pendingPermissions = emptyList(),
                isLoadingHistory = false,
                historyBuffer = emptyList(),
                historyTitle = null,
                updatingConfigIds = emptySet(),
                configOptions = emptyList(),
                availableCommands = emptyList(),
                historySource = AcpHistorySource.NONE
            )
        }
        if (old.sessionId != null && (old.liveTurn != null || old.messages.isNotEmpty() || !old.sessionTitle.isNullOrBlank())) {
            schedulePersistTranscript(AcpSessionReducer.interrupt(old))
        }
        val c = client
        val wasDispatched = activeTurnDispatched
        activeTurnDispatched = false
        activeTurnCancelledLocally = true
        if (c != null) {
            if (wasDispatched && old.sessionId != null && old.turnState in setOf(AcpTurnState.STREAMING, AcpTurnState.CANCELLING)) {
                runCatching { c.cancel(old.sessionId) }
            }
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
        mutableState.update {
            it.copy(
                sessionId = id, offlineSessionId = null, sessionTitle = null, messages = emptyList(), historyBuffer = emptyList(),
                liveTurn = null, turnState = AcpTurnState.IDLE, isLoadingHistory = false,
                configOptions = initialOptions, replayNotice = null, errorMessage = null, errorKind = null,
                pendingPermissions = emptyList(), historySource = AcpHistorySource.LIVE
            )
        }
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

    private suspend fun record(id: String) {
        val s = state.value; val p = s.activeProfileId ?: return; val c = s.activeConnectionId ?: return
        repository.recordRecentSession(AcpRecentSessionRecord(p, c, id, s.sessionTitle ?: "", System.currentTimeMillis(), s.capabilities.loadSession, s.capabilities.supportsResumeSession))
    }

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

    suspend fun openOfflineSession(remoteSessionId: String) = switchMutex.withLock {
        val current = state.value
        val profileId = current.activeProfileId ?: return@withLock
        val connectionId = current.activeConnectionId ?: return@withLock
        if (current.connectionStatus == AcpConnectionStatus.CONNECTED &&
            (current.capabilities.loadSession || current.capabilities.supportsResumeSession)) return@withLock
        if (isOwnedPrivateSession(remoteSessionId)) {
            mutableState.update { it.copy(errorKind = AcpErrorKind.RESTORE, errorMessage = "Reader-owned session cannot be opened here") }
            return@withLock
        }
        val cached = loadCachedMessages(connectionId, profileId, remoteSessionId) ?: return@withLock
        val gen = generation.get()
        sessionGeneration.incrementAndGet()
        if (generation.get() != gen) return@withLock
        mutableState.update {
            it.copy(
                sessionId = null,
                offlineSessionId = remoteSessionId,
                sessionTitle = cached.title.takeIf(String::isNotBlank),
                messages = cached.messages.map { msg -> msg.toMessageItem() },
                liveTurn = null,
                turnState = AcpTurnState.IDLE,
                pendingPermissions = emptyList(),
                isLoadingHistory = false,
                historyBuffer = emptyList(),
                historySource = AcpHistorySource.OFFLINE_CACHE,
                replayNotice = null,
                errorMessage = null
            )
        }
    }

    private fun historyOptions(result: JsonObject, current: List<AcpConfigOption>) =
        if (result.keys.any { it in setOf("configOptions", "models", "modes") })
            parseConfigOptionsFromSessionResult(result) else current

    private suspend fun openSessionLocked(remoteSessionId: String, preserveHistory: Boolean = false) {
        val s = state.value; val c = checkNotNull(client)
        if (isOwnedPrivateSession(remoteSessionId)) {
            mutableState.update {
                val clearPreloaded = it.offlineSessionId == remoteSessionId && it.sessionId == null
                it.copy(
                    sessionId = it.sessionId.takeUnless { sid -> sid == remoteSessionId },
                    offlineSessionId = if (clearPreloaded) null else it.offlineSessionId,
                    messages = if (clearPreloaded) emptyList() else it.messages,
                    sessionTitle = if (clearPreloaded) null else it.sessionTitle,
                    historySource = if (clearPreloaded) AcpHistorySource.NONE else it.historySource,
                    errorKind = AcpErrorKind.RESTORE,
                    errorMessage = "Reader-owned session cannot be opened here"
                )
            }
            return
        }
        if (!s.capabilities.loadSession && !s.capabilities.supportsResumeSession) {
            mutableState.update {
                val keepOffline = preserveHistory && (it.messages.isNotEmpty() || it.offlineSessionId == remoteSessionId)
                it.copy(
                    sessionId = null,
                    offlineSessionId = if (keepOffline) remoteSessionId else it.offlineSessionId.takeIf { _ -> preserveHistory },
                    historySource = if (keepOffline && it.messages.isNotEmpty()) AcpHistorySource.OFFLINE_CACHE else it.historySource,
                    errorMessage = "Agent does not support loading or resuming sessions",
                    replayNotice = "Session cannot be restored"
                )
            }
            return
        }
        val cachedFallback = if (s.activeConnectionId != null && s.activeProfileId != null) {
            loadCachedMessages(s.activeConnectionId, s.activeProfileId, remoteSessionId)
        } else null
        leaveSession(); val gen = generation.get(); val sessionGen = sessionGeneration.get()
        if (s.capabilities.loadSession) {
            mutableState.update { AcpSessionReducer.beginHistory(it, remoteSessionId, preserveHistory) }
            try {
                val result = c.loadSession(remoteSessionId, sessionCwd, sessionServers)
                c.awaitNotifications()
                if (gen == generation.get() && sessionGen == sessionGeneration.get()) {
                    val updated = mutableState.updateAndGet {
                        AcpSessionReducer.finishHistory(it).copy(
                            offlineSessionId = null,
                            configOptions = historyOptions(result, it.configOptions),
                            historySource = AcpHistorySource.REMOTE_REPLAYED,
                            replayNotice = null
                        )
                    }
                    schedulePersistTranscript(updated)
                }
            } catch (e: Exception) {
                if (gen == generation.get() && sessionGen == sessionGeneration.get()) {
                    mutableState.update {
                        val keepOffline = preserveHistory && it.messages.isNotEmpty()
                        it.copy(
                            sessionId = null,
                            offlineSessionId = remoteSessionId.takeIf { keepOffline },
                            isLoadingHistory = false,
                            historyBuffer = emptyList(),
                            historySource = if (keepOffline) AcpHistorySource.OFFLINE_CACHE else it.historySource,
                            errorMessage = "Unable to load session"
                        )
                    }
                }
                throw e
            }
        } else {
            mutableState.update { AcpSessionReducer.beginHistory(it, remoteSessionId, preserveHistory) }
            try {
                val result = c.resumeSession(remoteSessionId, sessionCwd, sessionServers)
                c.awaitNotifications()
                if (gen != generation.get() || sessionGen != sessionGeneration.get()) return
                val updated = mutableState.updateAndGet { current ->
                    val finished = AcpSessionReducer.finishHistory(current, preserveExistingIfEmpty = preserveHistory)
                    val restored = if (finished.messages.isEmpty() && cachedFallback != null) {
                        finished.copy(
                            messages = cachedFallback.messages.map { it.toMessageItem() },
                            sessionTitle = finished.sessionTitle ?: cachedFallback.title.takeIf(String::isNotBlank),
                            historySource = AcpHistorySource.RESUMED_WITH_LOCAL_CACHE
                        )
                    } else if (preserveHistory && current.historyBuffer.isEmpty() && finished.messages.isNotEmpty()) {
                        finished.copy(historySource = AcpHistorySource.RESUMED_WITH_LOCAL_CACHE)
                    } else {
                        finished.copy(historySource = if (finished.messages.isNotEmpty()) AcpHistorySource.REMOTE_REPLAYED else AcpHistorySource.LIVE)
                    }
                    restored.copy(
                        offlineSessionId = null,
                        configOptions = historyOptions(result, current.configOptions),
                        replayNotice = if (restored.historySource == AcpHistorySource.RESUMED_WITH_LOCAL_CACHE) {
                            "Session resumed with local cache"
                        } else {
                            "Session resumed without replaying history"
                        }
                    )
                }
                schedulePersistTranscript(updated)
            } catch (e: Exception) {
                if (gen == generation.get() && sessionGen == sessionGeneration.get()) {
                    mutableState.update {
                        val keepOffline = preserveHistory && it.messages.isNotEmpty()
                        it.copy(
                            sessionId = null,
                            offlineSessionId = remoteSessionId.takeIf { keepOffline },
                            isLoadingHistory = false,
                            historyBuffer = emptyList(),
                            historySource = if (keepOffline) AcpHistorySource.OFFLINE_CACHE else it.historySource,
                            errorMessage = "Unable to resume session"
                        )
                    }
                }
                throw e
            }
        }
        if (gen == generation.get() && sessionGen == sessionGeneration.get()) record(remoteSessionId)
    }

    fun onForeground() {
        val current = state.value
        if (current.isReconnecting) {
            activeResumable?.nudgeReconnect()
            return
        }
        val profileId = current.activeProfileId ?: return
        if (!manualDisconnect && !current.isChangingSession &&
            current.connectionStatus in setOf(AcpConnectionStatus.DISCONNECTED, AcpConnectionStatus.FAILED) &&
            current.errorKind !in setOf(AcpErrorKind.ACCESS_DENIED, AcpErrorKind.AUTHENTICATION_REQUIRED)) {
            val now = clockMs()
            if (now - lastForegroundReconnectAtMs < FOREGROUND_RECONNECT_COOLDOWN_MS) return
            lastForegroundReconnectAtMs = now
            scope.launch { runCatching { selectProfile(profileId) } }
        }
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

    internal fun pruneProbedModels(saved: AcpPersistedState) {
        val toCancel = synchronized(modelProbeLock) {
            val stale = (_probedModels.value.keys + modelProbeJobs.keys)
                .filter { saved.routeKey(it.profileId) != it }
                .distinct()
            val jobs = stale.mapNotNull { modelProbeJobs.remove(it) }
            if (stale.isNotEmpty()) {
                _probedModels.update { it - stale.toSet() }
            }
            jobs
        }
        toCancel.forEach { it.cancel() }
    }

    fun probeProfileModels(route: AcpBookRouteKey, forceRefresh: Boolean = false) {
        pruneProbedModels(repository.state.value)
        var jobToCancel: Job? = null
        val jobToStart: Job = synchronized(modelProbeLock) {
            if (!forceRefresh) {
                val cached = _probedModels.value[route]
                if (cached?.loading == true || (cached?.loaded == true && cached.errorRes == null)) return
                val live = state.value
                if (live.connectionStatus == AcpConnectionStatus.CONNECTED &&
                    live.activeProfileId == route.profileId &&
                    live.activeConnectionId == route.connectionId &&
                    repository.state.value.routeKey(route.profileId) == route) {
                    val liveModel = live.configOptions.firstOrNull { it.isModelOption() }
                        ?.takeIf { it.choices.isNotEmpty() }
                    if (liveModel != null) {
                        _probedModels.update {
                            it + (route to AcpModelProbeState(loading = false, option = liveModel, loaded = true, errorRes = null))
                        }
                        return
                    }
                }
            } else {
                jobToCancel = modelProbeJobs.remove(route)
            }
            _probedModels.update {
                it + (route to AcpModelProbeState(loading = true, option = it[route]?.option))
            }
            lateinit var job: Job
            job = scope.launch(start = CoroutineStart.LAZY) {
                try {
                    val loadedState = repository.load()
                    pruneProbedModels(loadedState)
                    if (loadedState.routeKey(route.profileId) != route) {
                        synchronized(modelProbeLock) {
                            if (modelProbeJobs[route] === job) _probedModels.update { it - route }
                        }
                        return@launch
                    }
                    val probe = probeProfileOptions(route.profileId, route)
                    val rawOptions = probe.options
                    val currentState = repository.state.value
                    pruneProbedModels(currentState)
                    if (currentState.routeKey(route.profileId) != route) {
                        synchronized(modelProbeLock) {
                            if (modelProbeJobs[route] === job) _probedModels.update { it - route }
                        }
                        return@launch
                    }
                    val modelOption = rawOptions.firstOrNull { it.isModelOption() }
                        ?.takeIf { it.choices.isNotEmpty() }
                    synchronized(modelProbeLock) {
                        if (modelProbeJobs[route] === job) {
                            _probedModels.update {
                                it + (route to AcpModelProbeState(loading = false, option = modelOption, loaded = true, errorRes = null))
                            }
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    synchronized(modelProbeLock) {
                        if (modelProbeJobs[route] === job) {
                            _probedModels.update {
                                it + (route to AcpModelProbeState(
                                    loading = false,
                                    option = it[route]?.option,
                                    loaded = false,
                                    errorRes = e.acpErrorStringRes()
                                ))
                            }
                        }
                    }
                } finally {
                    synchronized(modelProbeLock) {
                        if (modelProbeJobs[route] === job) {
                            modelProbeJobs.remove(route)
                            val current = _probedModels.value[route]
                            if (current?.loading == true) {
                                _probedModels.update {
                                    it + (route to current.copy(loading = false))
                                }
                            }
                        }
                    }
                }
            }
            modelProbeJobs[route] = job
            job
        }
        jobToCancel?.cancel()
        jobToStart.start()
    }

    private suspend fun probeProfileOptions(
        profileId: String,
        route: AcpBookRouteKey,
        applyModelOverride: AcpBookConfigOverride? = null
    ): AcpConfigProbeResult {
        val captured = repository.snapshotRoute(profileId)
        if (captured.key() != route) throw CancellationException()
        val probeClient = createClient(captured)
        return repository.probeCompanionConfig(
            route = captured,
            bookId = null,
            client = probeClient,
            applyModelOverride = applyModelOverride
        ) {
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
            val savedOverrides = repository.state.value.effectiveProfileOverrides(route)
            val savedModel = savedOverrides.activeModelOverride()
            if (expectedRoute != null && repository.state.value.routeKey(profileId) != expectedRoute) return null
            _profileConfig.update { current ->
                if (current?.profileId == profileId && current.route == route) current.copy(loading = true, errorRes = null)
                else AcpProfileConfigState(profileId, route, loading = true)
            }
            val probe = probeProfileOptions(profileId, route, applyModelOverride = savedModel)
            if (expectedRoute != null && repository.state.value.routeKey(profileId) != expectedRoute) return null
            if (savedModel != null && !probe.modelConfirmed) {
                val latest = repository.state.value.effectiveProfileOverrides(route)
                    .filterValues { !it.isModelOverride() }
                val preview = probe.options.previewOverrides(latest)
                editProfileConfig(profileId, route) {
                    it.copy(options = preview, errorRes = com.mozhi.reader.R.string.acp_saved_config_unavailable)
                }
                return null
            }
            if (savedModel != null && probe.modelConfirmed) {
                val stale = savedOverrides.incompatibleWith(probe.options, probe.fullSnapshot)
                if (stale.isNotEmpty()) repository.pruneProfileConfigOverrides(route, savedModel, stale)
            }
            val preview = probe.options.previewOverrides(repository.state.value.effectiveProfileOverrides(route))
            editProfileConfig(profileId, route) { it.copy(options = preview) }
            probe.options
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
            if (override.isModelOverride()) {
                val live = state.value
                val confirmedLive = live.connectionStatus == AcpConnectionStatus.CONNECTED &&
                    live.activeProfileId == route.profileId &&
                    live.activeConnectionId == route.connectionId &&
                    repository.state.value.routeKey(route.profileId) == route &&
                    live.configOptions.any { it.accepts(override) && it.currentValue == override.value }
                if (confirmedLive) {
                    val currentOverrides = repository.state.value.effectiveProfileOverrides(route)
                    val stale = currentOverrides.incompatibleWith(live.configOptions, fullSnapshot = true)
                    if (stale.isNotEmpty()) repository.pruneProfileConfigOverrides(route, override, stale)
                    val preview = live.configOptions.previewOverrides(repository.state.value.effectiveProfileOverrides(route))
                    editProfileConfig(profileId, route) { it.copy(options = preview) }
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            editProfileConfig(profileId, route) { it.copy(errorRes = com.mozhi.reader.R.string.acp_error) }
        } finally {
            editProfileConfig(profileId, route) { it.copy(updatingOptionIds = it.updatingOptionIds - option.id) }
        }
    }

    fun sendPrompt(text: String): Job {
        val s = state.value; val c = checkNotNull(client); val id = checkNotNull(s.sessionId)
        check(!s.isLoadingHistory && !s.isChangingSession && !s.isReconnecting && s.updatingConfigIds.isEmpty() && s.connectionStatus == AcpConnectionStatus.CONNECTED && s.turnState != AcpTurnState.STREAMING && s.turnState != AcpTurnState.CANCELLING)
        require(text.isNotBlank())
        val gen = generation.get(); val sg = sessionGeneration.get()
        activeTurnDispatched = false
        activeTurnCancelledLocally = false
        check(mutableState.compareAndSet(s, s.copy(
            messages = s.messages + AcpMessageItem(role = "user", text = text),
            liveTurn = AcpMessageItem(role = "assistant"),
            turnState = AcpTurnState.STREAMING,
            historySource = AcpHistorySource.LIVE
        )))
        keepAlive.onGenerationStarted()
        schedulePersistTranscript(state.value)
        return scope.launch {
            try {
                synchronized(contextWriteLock) { pendingContextWrite }?.await()
                val wireText = contextOptionsMutex.withLock {
                    if (presetContextWriteFailed || maskContextWriteFailed) null else buildWirePrompt(text)
                }
                if (wireText == null) {
                    if (gen == generation.get() && sg == sessionGeneration.get() && state.value.sessionId == id) {
                        val updated = mutableState.updateAndGet {
                            AcpSessionReducer.interrupt(it, cancelled = true).copy(errorMessage = "Could not change configuration", errorKind = null)
                        }
                        schedulePersistTranscript(updated)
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
                if (gen == generation.get() && sg == sessionGeneration.get() && state.value.sessionId == id) {
                    val stopReason = result.string("stopReason")
                    var didComplete = false
                    val updated = mutableState.updateAndGet { current ->
                        val isCleanSuccess = current.turnState == AcpTurnState.STREAMING && stopReason == "end_turn"
                        didComplete = isCleanSuccess
                        val turn = current.liveTurn?.copy(stopReason = stopReason)
                        current.copy(
                            messages = current.messages + listOfNotNull(turn),
                            liveTurn = null,
                            turnState = AcpTurnState.IDLE,
                            completedTurns = if (isCleanSuccess) current.completedTurns + 1 else current.completedTurns
                        )
                    }
                    if (didComplete) {
                        keepAlive.onGenerationCompleted()
                    }
                    schedulePersistTranscript(updated)
                }
            } catch (e: Exception) {
                activeTurnDispatched = false
                if (e is CancellationException) throw e
                if (gen == generation.get() && sg == sessionGeneration.get() && state.value.sessionId == id) {
                    val updated = mutableState.updateAndGet {
                        AcpSessionReducer.interrupt(it).copy(
                            errorMessage = "Prompt interrupted",
                            errorKind = if (e.isAcpAuthenticationRequired()) AcpErrorKind.AUTHENTICATION_REQUIRED else null
                        )
                    }
                    schedulePersistTranscript(updated)
                }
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
            schedulePersistTranscript(state.value)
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
        val previous = state.value
        if (previous.sessionId != null) {
            schedulePersistTranscript(AcpSessionReducer.interrupt(previous))
        }
        val previousOffline = previous.sessionId ?: previous.offlineSessionId
        generation.incrementAndGet(); sessionGeneration.incrementAndGet()
        activeTurnDispatched = false
        activeTurnCancelledLocally = true
        activeResumable = null
        cancelWatchdog?.cancel(); cancelWatchdog = null
        observers?.cancel(); promptJob?.cancel(); promptJob = null
        val old = client; client = null
        mutableState.updateAndGet {
            AcpSessionReducer.interrupt(it).copy(
                sessionId = null,
                offlineSessionId = previousOffline.takeIf { _ -> it.messages.isNotEmpty() || it.liveTurn != null || !it.sessionTitle.isNullOrBlank() },
                isLoadingHistory = false,
                connectionStatus = AcpConnectionStatus.DISCONNECTED,
                isReconnecting = false, reconnectAttempt = 0, reconnectMaxAttempts = 0,
                errorMessage = error, errorKind = null, isChangingSession = false, isRefreshingSessions = false
            )
        }
        old?.close()
        awaitPendingPersists()
    }

    suspend fun changeRoute(connectionId: String? = null, profileId: String? = null, change: suspend () -> Unit) = switchMutex.withLock {
        val s = state.value
        val affected = (connectionId != null && connectionId == s.activeConnectionId) || (profileId != null && profileId == s.activeProfileId)
        if (affected) {
            closeRouteLocked(null)
            try {
                cacheMutex.withLock { change() }
            } finally {
                mutableState.update { AcpSessionUiState(completedTurns = it.completedTurns) }
            }
        } else {
            awaitPendingPersists()
            cacheMutex.withLock { change() }
        }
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
        var accepted: AcpConfigOption? = null
        mutableState.update { current ->
            val actual = current.configOptions.find { it.id == option.id && it.source == option.source }
            accepted = actual?.takeIf {
                generation.get() == gen && sessionGeneration.get() == sessionGen && current.sessionId == id &&
                    (expectedProfileId == null || current.activeProfileId == expectedProfileId) &&
                    current.connectionStatus == AcpConnectionStatus.CONNECTED && !current.isLoadingHistory &&
                    !current.isChangingSession && !current.isReconnecting && current.turnState != AcpTurnState.STREAMING &&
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

    suspend fun disconnect() = switchMutex.withLock {
        manualDisconnect = true
        activeResumable = null
        val previous = state.value
        val previousOffline = previous.sessionId ?: previous.offlineSessionId
        leaveSession()
        generation.incrementAndGet()
        observers?.cancel()
        client?.close()
        client = null
        mutableState.update {
            AcpSessionReducer.interrupt(it).copy(
                sessionId = null,
                offlineSessionId = previousOffline.takeIf { _ -> it.messages.isNotEmpty() || !it.sessionTitle.isNullOrBlank() },
                connectionStatus = AcpConnectionStatus.DISCONNECTED,
                isReconnecting = false, reconnectAttempt = 0, reconnectMaxAttempts = 0,
                isChangingSession = false, isRefreshingSessions = false
            )
        }
    }

    private companion object {
        const val FOREGROUND_RECONNECT_COOLDOWN_MS = 5_000L
    }
}

private fun AcpMessageItem.toCachedMessage(): AcpCachedMessage = sanitizeAcpCachedMessage(
    AcpCachedMessage(
        id = id,
        role = role,
        text = text,
        thought = thought,
        toolCalls = toolCalls.map {
            AcpCachedToolCall(
                toolCallId = it.toolCallId,
                title = it.title,
                name = it.name,
                kind = it.kind,
                status = it.status.name,
                rawStatus = it.rawStatus,
                rawInputSummary = null,
                contentSummary = null
            )
        },
        planEntries = planEntries.map { AcpCachedPlanEntry(it.content, it.status, it.priority) },
        stopReason = stopReason,
        isInterrupted = isInterrupted,
        createdAt = createdAt
    )
)

private fun AcpCachedMessage.toMessageItem(): AcpMessageItem {
    val clean = sanitizeAcpCachedMessage(this)
    return AcpMessageItem(
        id = clean.id,
        role = clean.role,
        text = clean.text,
        thought = clean.thought,
        toolCalls = clean.toolCalls.map {
            AcpToolCallState(
                toolCallId = it.toolCallId,
                title = it.title,
                name = it.name,
                kind = it.kind,
                status = runCatching { AcpToolCallStatus.valueOf(it.status) }.getOrDefault(AcpToolCallStatus.UNKNOWN),
                rawStatus = it.rawStatus,
                rawInputSummary = null,
                contentSummary = null
            )
        },
        planEntries = clean.planEntries.map { AcpPlanEntry(it.content, it.status, it.priority) },
        stopReason = clean.stopReason,
        isInterrupted = clean.isInterrupted,
        createdAt = clean.createdAt
    )
}
