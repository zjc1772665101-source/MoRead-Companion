package com.mozhi.reader.ai.acp

import android.content.Context
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.protocol.*
import com.mozhi.reader.ai.acp.transport.AcpTransport
import com.mozhi.reader.ai.agent.AgentEvent
import com.mozhi.reader.ai.agent.AgentTool
import com.mozhi.reader.ai.agent.LibraryCompanionToolset
import com.mozhi.reader.ai.agent.MemoryScope
import com.mozhi.reader.ai.agent.ReaderToolset
import com.mozhi.reader.ai.agent.ToolResult
import com.mozhi.reader.ai.chat.AiChatRepository
import com.mozhi.reader.ai.chat.CompanionGenerationTracker
import com.mozhi.reader.ai.companion.*
import com.mozhi.reader.ai.persona.PersonaRepository
import com.mozhi.reader.ai.search.WebSearchService
import com.mozhi.reader.core.acp.*
import com.mozhi.reader.core.database.entity.MessageEntity
import com.mozhi.reader.core.database.entity.PersonaEntity
import com.mozhi.reader.core.datastore.UserMask
import com.mozhi.reader.core.datastore.UserMaskStore
import com.mozhi.reader.core.di.AcpHttpClient
import com.mozhi.reader.core.di.ApplicationScope
import com.mozhi.reader.core.library.LibraryRepository
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.OkHttpClient

data class AcpLibraryPermission(val conversationId: Long, val agentName: String, val request: AcpPermissionRequest)

internal data class AcpLibraryLookupStatus(val route: AcpBookLookupGrant, val available: Boolean)

data class AcpLibraryConfigState(
    val route: AcpBookRouteKey,
    val options: List<AcpConfigOption> = emptyList(),
    val loading: Boolean = false,
    val updatingOptionIds: Set<String> = emptySet(),
    val errorRes: Int? = null
)

@Singleton
class AcpLibraryRunner private constructor(
    private val context: Context,
    private val applicationScope: CoroutineScope,
    private val http: OkHttpClient,
    private val repository: AcpRepository,
    private val chats: AiChatRepository,
    private val library: LibraryRepository,
    private val guard: LibraryScopeGuard,
    private val tools: LibraryCompanionToolset,
    private val readerTools: ReaderToolset,
    private val personas: PersonaRepository,
    private val masks: UserMaskStore,
    private val tracker: CompanionGenerationTracker,
    private val globalPresets: com.mozhi.reader.core.datastore.GlobalPromptPresetStore,
    private val sessionManager: AcpSessionManager,
    private val webSearchService: WebSearchService?,
    @Suppress("UNUSED_PARAMETER") compatMarker: Boolean
) {
    @Inject constructor(
        @ApplicationContext context: Context,
        @ApplicationScope applicationScope: CoroutineScope,
        @AcpHttpClient http: OkHttpClient,
        repository: AcpRepository,
        chats: AiChatRepository,
        library: LibraryRepository,
        guard: LibraryScopeGuard,
        tools: LibraryCompanionToolset,
        readerTools: ReaderToolset,
        personas: PersonaRepository,
        masks: UserMaskStore,
        tracker: CompanionGenerationTracker,
        globalPresets: com.mozhi.reader.core.datastore.GlobalPromptPresetStore,
        sessionManager: AcpSessionManager,
        webSearchService: WebSearchService
    ) : this(
        context, applicationScope, http, repository, chats, library, guard, tools, readerTools,
        personas, masks, tracker, globalPresets, sessionManager, webSearchService, false
    )

    internal constructor(
        context: Context,
        applicationScope: CoroutineScope,
        http: OkHttpClient,
        repository: AcpRepository,
        chats: AiChatRepository,
        library: LibraryRepository,
        guard: LibraryScopeGuard,
        tools: LibraryCompanionToolset,
        readerTools: ReaderToolset,
        personas: PersonaRepository,
        masks: UserMaskStore,
        tracker: CompanionGenerationTracker,
        globalPresets: com.mozhi.reader.core.datastore.GlobalPromptPresetStore,
        sessionManager: AcpSessionManager
    ) : this(
        context, applicationScope, http, repository, chats, library, guard, tools, readerTools,
        personas, masks, tracker, globalPresets, sessionManager, null, true
    )
    private data class Pending(val view: AcpLibraryPermission, val answer: CompletableDeferred<AcpPermissionOutcome>)
    private data class Turn(
        val conversationId: Long, val route: AcpBookRouteKey, val scopes: List<LibraryBookScope>,
        val focus: List<Long>, val persona: PersonaEntity?, val mask: UserMask?
    )

    private val remoteLock = Mutex()
    private val historyLock = Mutex()
    private val jobs = mutableMapOf<Long, Job>()
    private val replies = MutableStateFlow<Map<Long, LibraryReplyState>>(emptyMap())
    val states = replies.asStateFlow()
    private val config = MutableStateFlow<AcpLibraryConfigState?>(null)
    val libraryConfig = config.asStateFlow()
    private val _lookupStatus = MutableStateFlow<AcpLibraryLookupStatus?>(null)
    internal val lookupStatus = _lookupStatus.asStateFlow()
    private val requests = MutableStateFlow<AcpLibraryPermission?>(null)
    val permission = requests.asStateFlow()
    @Volatile private var pending: Pending? = null
    internal var transportFactory: ((AcpAgentProfile, AcpConnectionConfig) -> AcpTransport)? = null

    private class Issue(val resource: Int, message: String) : IllegalStateException(message)
    internal fun message(resource: Int): String = context.getString(resource)
    private fun issue(resource: Int) = Issue(resource, message(resource))
    private fun errorResource(error: Throwable): Int =
        if (error is Issue) error.resource else error.acpErrorStringRes()

    fun respond(view: AcpLibraryPermission, outcome: AcpPermissionOutcome) {
        pending?.takeIf { it.view === view }?.answer?.complete(outcome)
    }

    private fun validateRoute(route: AcpBookRouteKey) {
        if (repository.state.value.libraryRouteKey() != route) throw issue(R.string.acp_library_route_changed)
    }

    private suspend fun snapshot(route: AcpBookRouteKey): AcpRepository.RouteSnapshot {
        validateRoute(route)
        val captured = repository.snapshotRoute(route.profileId)
        if (captured.key() != route) throw issue(R.string.acp_library_route_changed)
        return captured
    }

    private fun client(route: AcpRepository.RouteSnapshot) = route.createClient(http, applicationScope, transportFactory)

    private fun editConfig(route: AcpBookRouteKey, edit: (AcpLibraryConfigState) -> AcpLibraryConfigState) {
        config.update { if (it?.route == route) edit(it) else it }
    }

    fun invalidateConfig() {
        config.value = null
        _lookupStatus.value = null
    }

    private fun overrides(route: AcpBookRouteKey) = repository.state.value.effectiveLibraryOverrides(route)

    suspend fun loadLibraryConfig() {
        loadLibraryConfigInternal()
    }

    private suspend fun loadLibraryConfigInternal(expectedRoute: AcpBookRouteKey? = null): List<AcpConfigOption>? {
        val route = repository.load().libraryRouteKey() ?: return null
        if (expectedRoute != null && route != expectedRoute) return null
        if (!remoteLock.tryLock()) {
            config.update { (it?.takeIf { state -> state.route == route } ?: AcpLibraryConfigState(route))
                .copy(errorRes = R.string.acp_library_busy) }
            return null
        }
        return try {
            if (expectedRoute != null && repository.state.value.libraryRouteKey() != expectedRoute) return null
            val savedState = repository.state.value
            val savedOverrides = overrides(route)
            val taskModelOverride = if (savedState.libraryCompanionProfileId == null && savedState.globalLibrary == route) {
                savedState.globalLibraryModel
            } else null
            val savedModel = savedOverrides.activeModelOverride()
            config.update { existing ->
                if (existing?.route == route) existing.copy(loading = true, errorRes = null)
                else AcpLibraryConfigState(route, loading = true)
            }
            val captured = snapshot(route)
            val probe = repository.probeCompanionConfig(
                route = captured,
                bookId = ACP_LIBRARY_SESSION_BOOK_ID,
                client = client(captured),
                applyModelOverride = savedModel
            ) {
                validateRoute(route)
            }
            val options = probe.options
            if (expectedRoute != null && repository.state.value.libraryRouteKey() != expectedRoute) return null
            if (savedModel != null && !probe.modelConfirmed) {
                val latestNoModel = overrides(route).filterValues { !it.isModelOverride() }
                editConfig(route) {
                    it.copy(
                        options = options.previewOverrides(latestNoModel),
                        errorRes = R.string.acp_saved_config_unavailable
                    )
                }
                return null
            }
            if (savedModel != null && probe.modelConfirmed && taskModelOverride == null) {
                val stale = savedOverrides.incompatibleWith(options, probe.fullSnapshot)
                if (stale.isNotEmpty()) repository.pruneProfileConfigOverrides(route, savedModel, stale)
            }
            val latestOverrides = overrides(route).let { latest ->
                if (taskModelOverride != null && probe.modelConfirmed) {
                    latest - latest.incompatibleWith(options, probe.fullSnapshot).keys
                } else latest
            }
            val preview = options.previewOverrides(latestOverrides)
            editConfig(route) { it.copy(options = preview) }
            options
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            editConfig(route) { it.copy(errorRes = errorResource(error)) }
            null
        } finally {
            editConfig(route) { it.copy(loading = false) }
            remoteLock.unlock()
        }
    }

    suspend fun resetLibraryConfig() {
        val route = repository.load().libraryRouteKey() ?: return
        if (!remoteLock.tryLock()) return
        try {
            repository.clearProfileConfigOverrides(route)
            if (repository.state.value.libraryCompanionProfileId == null) {
                val libraryModelKey = com.mozhi.reader.ai.client.AcpTaskRoutes.modelKey(
                    com.mozhi.reader.core.database.entity.ModelRole.CHAT,
                    com.mozhi.reader.ai.client.AiTask.LIBRARY
                )
                val binding = com.mozhi.reader.ai.client.AcpTaskRoutes.modelBindings(context)[libraryModelKey]
                if (binding != null && (with(com.mozhi.reader.ai.client.AcpTaskRoutes) { binding.isCorrupt() } || binding.route == route)) {
                    com.mozhi.reader.ai.client.AcpTaskRoutes.saveModelOverride(context, libraryModelKey, route, null)
                }
            }
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            editConfig(route) { it.copy(errorRes = errorResource(e)) }
            return
        } finally { remoteLock.unlock() }
        val defaults = loadLibraryConfigInternal(expectedRoute = route)
        if (defaults != null && repository.state.value.libraryRouteKey() == route) {
            sessionManager.syncIdleSessionToProfileDefaults(route, defaults)
        }
    }

    suspend fun updateLibraryConfig(option: AcpConfigOption, value: String) {
        val current = config.value?.takeUnless { it.loading } ?: return
        val route = current.route
        val override = option.overrideWith(value)
        if (current.options.none { it.accepts(override) }) return
        editConfig(route) { it.copy(updatingOptionIds = it.updatingOptionIds + option.id, errorRes = null) }
        try {
            validateRoute(route)
            repository.setProfileConfigOverride(route, override)
            val stateAfter = repository.state.value
            if (stateAfter.libraryCompanionProfileId == null && override.isModelOverride() &&
                stateAfter.globalLibraryModel != null && stateAfter.globalLibraryModel != override) {
                val libraryModelKey = com.mozhi.reader.ai.client.AcpTaskRoutes.modelKey(
                    com.mozhi.reader.core.database.entity.ModelRole.CHAT,
                    com.mozhi.reader.ai.client.AiTask.LIBRARY
                )
                com.mozhi.reader.ai.client.AcpTaskRoutes.saveModelOverride(context, libraryModelKey, route, override)
            }
            editConfig(route) { it.copy(options = it.options.previewOverrides(mapOf(option.id to override))) }
            sessionManager.syncIdleSessionOption(route, override)
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            editConfig(route) { it.copy(errorRes = errorResource(error)) }
        } finally {
            editConfig(route) { it.copy(updatingOptionIds = it.updatingOptionIds - option.id) }
        }
    }

    internal fun run(
        profileId: String, profileRevision: Long, connectionRevision: Long,
        conversationId: Long, scopes: List<LibraryBookScope>, systemPrompt: String, expectedUserId: Long,
        hostTools: List<AgentTool> = emptyList(),
        libraryAccess: AcpLibraryBookAccess? = null,
        organizationFocusFilter: Set<Long>? = null,
        currentScopes: () -> List<LibraryBookScope> = { scopes },
        validateScope: suspend () -> Unit
    ): Flow<AgentEvent> = channelFlow {
        if (!remoteLock.tryLock()) throw issue(R.string.acp_library_busy)
        try {
            val saved = repository.load()
            val route = saved.libraryRouteKey()?.takeIf {
                it.profileId == profileId && it.profileRevision == profileRevision && it.connectionRevision == connectionRevision
            } ?: throw issue(R.string.acp_library_route_changed)
            val expectedLookup = saved.libraryLookupRoute()
            val followsGlobalLibrary = saved.libraryCompanionProfileId == null
            if (followsGlobalLibrary && saved.globalLibraryModelCorrupt) throw issue(R.string.acp_saved_config_unavailable)
            val capturedEffectiveModel = saved.effectiveLibraryOverrides(route).activeModelOverride()
            val activeLookup = libraryAccess?.takeIf {
                it.names.isNotEmpty() && expectedLookup != null && saved.isLibraryLookupAllowed(expectedLookup)
            }
            fun validateRouteAndLookup() {
                val state = repository.state.value
                if (state.libraryRouteKey() != route) throw issue(R.string.acp_library_route_changed)
                if (activeLookup != null && (expectedLookup == null ||
                        state.libraryLookupRoute() != expectedLookup ||
                        !state.isLibraryLookupAllowed(expectedLookup))) {
                    throw issue(R.string.acp_library_route_changed)
                }
                if (followsGlobalLibrary && state.globalLibraryModelCorrupt) {
                    throw issue(R.string.acp_library_route_changed)
                }
                if (state.effectiveLibraryOverrides(route).activeModelOverride() != capturedEffectiveModel) {
                    throw issue(R.string.acp_library_route_changed)
                }
            }
            suspend fun validate() {
                validateRouteAndLookup()
                try {
                    guard.validate(currentScopes())
                    validateScope()
                } catch (error: Exception) {
                    if (error is CancellationException || error is Issue) throw error
                    throw issue(R.string.acp_library_scope_changed)
                }
                validateRouteAndLookup()
            }
            validate()
            val conversation = chats.getConversation(conversationId)
            if (conversation?.bookId != null || conversation?.type != LibraryBookScopes.CONVERSATION_TYPE) {
                throw issue(R.string.acp_library_scope_changed)
            }
            val rows = chats.getMessages(conversationId)
            val user = rows.lastOrNull { it.conversationId == conversationId && it.role == "user" }
                ?.takeIf { it.id == expectedUserId && it.attachmentsJson.isNullOrBlank() }
                ?: throw issue(R.string.acp_library_no_question)
            fun sameInitiatingUser(candidate: MessageEntity?) =
                candidate != null &&
                    candidate.id == user.id &&
                    candidate.content == user.content &&
                    candidate.clientRoundId == user.clientRoundId &&
                    candidate.attachmentsJson == user.attachmentsJson &&
                    candidate.maskId == user.maskId
            fun validateUser(messages: List<MessageEntity>) {
                val latest = messages.lastOrNull { it.conversationId == conversationId && it.role == "user" }
                if (!sameInitiatingUser(latest)) throw issue(R.string.acp_library_no_question)
            }
            suspend fun validateTurn() {
                validateUser(chats.getMessages(conversationId))
                validate()
            }
            val focus = user.sourceBookIdsJson?.let(LibraryBookScopes::decodeTurnBooks).orEmpty().toSet()
            if (focus.size > LibraryBookScopes.MAX_FOCUS_BOOKS || focus.any { id -> currentScopes().none { it.bookId == id } }) {
                throw issue(R.string.acp_library_scope_changed)
            }
            val question = user.content.trim()
            val wantsPreview = user.clientRoundId?.startsWith("acp-organize:") == true || question == message(R.string.acp_library_preview_request) ||
                listOf(java.util.Locale.SIMPLIFIED_CHINESE, java.util.Locale.ENGLISH).any { locale ->
                    runCatching {
                        val config = android.content.res.Configuration(context.resources.configuration).apply { setLocale(locale) }
                        context.createConfigurationContext(config).getString(R.string.acp_library_preview_request) == question
                    }.getOrDefault(false)
                }
            val resolvedOrgFilter = organizationFocusFilter ?: focus.takeIf { wantsPreview && it.isNotEmpty() }
            val action = if (wantsPreview && focus.isNotEmpty()) AcpHostAction(tools.organizationPreview()) { args ->
                LibraryOrganizationPlans.requests(args).all { it.bookId in focus }
            } else null
            val enabledPresets = globalPresets.current().filter { it.enabled }
            val allowedScopeIds = currentScopes().map { it.bookId }.toSet() + focus
            val scopedPrompt = libraryAcpTurnPrompt(
                context = systemPrompt,
                rows = rows,
                conversationId = conversationId,
                user = user,
                focus = focus,
                globalPresets = enabledPresets,
                allowedScopeIds = allowedScopeIds,
                webSearchAvailable = hostTools.any { it.spec.name == "web_search" }
            )
            val fallbackTools = if (action != null) {
                (hostTools.filterNot { it.spec.name == "propose_library_organization" } + action.tool).distinctBy { it.spec.name }
            } else {
                hostTools.distinctBy { it.spec.name }
            }
            if (activeLookup != null) _lookupStatus.value = null
            val captured = snapshot(route)
            val client = client(captured)
            var remoteId: String? = null
            var completed = false
            try {
                coroutineScope {
                    val activeId = MutableStateFlow<String?>(null)
                    val watchers = listOf(
                        launch(start = CoroutineStart.UNDISPATCHED) { repository.state.collect { validateRouteAndLookup() } },
                        launch { library.observeBooks().collect { validate() } },
                        launch { chats.observeMessages(conversationId).collect(::validateUser) },
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            client.serverRequests.collect { frame ->
                                val params = frame.params as? JsonObject
                                if (params == null) {
                                    client.respondError(frame.id, -32602, "Invalid request")
                                } else {
                                    val request = parsePermissionRequest(frame.id, params)
                                    if (request.sessionId != activeId.value || pending != null) {
                                        client.respond(frame.id, permissionOutcomeJson(AcpPermissionOutcome.Cancelled))
                                    } else {
                                        askPermission(client, conversationId, captured.profile.name, request, ::validateTurn)
                                    }
                                }
                            }
                        }
                    )
                    try {
                        client.connect()
                        client.initialize()
                        val bridge = captured.connection.mode == AcpEndpointMode.BRIDGE
                        val dynamic = bridge && activeLookup != null && client.prepareLibraryTools(activeLookup.names)
                        val result = if (dynamic) client.newBookToolSession() else client.newSession(captured)
                        val id = requireNotNull(result.string("sessionId"))
                        remoteId = id
                        repository.markReaderSession(route.sessionMarker(id, ACP_LIBRARY_SESSION_BOOK_ID))
                        if (activeLookup != null && expectedLookup != null) {
                            _lookupStatus.value = AcpLibraryLookupStatus(expectedLookup, dynamic)
                        }
                        val remoteConfig = AcpRemoteConfig(client, id, parseConfigOptionsFromSessionResult(result)) { options ->
                            editConfig(route) { it.copy(options = options) }
                        }
                        client.notificationHandler = remoteConfig::accept
                        val effort = if (repository.state.value.libraryCompanionProfileId == null)
                            com.mozhi.reader.ai.client.AiTask.LIBRARY.effort(context)?.takeUnless { it == "default" } else null
                        fun effectiveLocal() = if (effort != null) overrides(route).filterValues { !it.isEffortOverride() } else overrides(route)
                        val currentSaved = repository.state.value
                        val rawLocal = effectiveLocal()
                        val taskModelOverride = if (currentSaved.libraryCompanionProfileId == null && currentSaved.globalLibrary == route) {
                            currentSaved.globalLibraryModel
                        } else null
                        val profileModel = currentSaved.effectiveProfileOverrides(route).activeModelOverride()
                        val local = if (taskModelOverride != null && taskModelOverride != profileModel) {
                            remoteConfig.applySaved(
                                mapOf(taskModelOverride.optionId to taskModelOverride),
                                { issue(R.string.acp_saved_config_unavailable) }
                            ) { validateRouteAndLookup() }
                            rawLocal.filterValues { it.isModelOverride() || remoteConfig.options.any { opt -> opt.accepts(it) } }
                        } else rawLocal
                        remoteConfig.applySaved(local, { issue(R.string.acp_saved_config_unavailable) }) { validateRouteAndLookup() }
                        remoteConfig.applyTaskEffort(effort, local) { issue(R.string.acp_task_effort_unavailable) }
                        remoteConfig.verifySaved(local) { issue(R.string.acp_saved_config_unavailable) }
                        config.update { state -> if (state?.route == route) state.copy(options = remoteConfig.options, errorRes = null)
                            else AcpLibraryConfigState(route, remoteConfig.options) }

                        val grants = mutableSetOf<Pair<Int, String?>>()
                        val coordinator = AcpCompanionTools(
                            tools = if (dynamic) emptyList() else fallbackTools,
                            explicit = if (dynamic) null else action,
                            validate = ::validateTurn,
                            permit = { tool, args ->
                                val group = bookHostPermission(tool.spec.name)
                                val bookRef = args["book_id"]?.toString()?.toLongOrNull()
                                val scopeKey = group?.let { it to bookRef?.toString() }
                                when {
                                    action?.tool?.spec?.name == tool.spec.name || group == null -> true
                                    group == R.string.acp_task_action_unavailable || pending != null -> false
                                    !captured.connection.canDiscloseExtraContent() -> throw issue(R.string.acp_local_secure)
                                    scopeKey != null && scopeKey in grants -> true
                                    else -> {
                                        val detail = listOfNotNull(
                                            message(group),
                                            currentScopes().firstOrNull { it.bookId == bookRef }?.title,
                                            com.mozhi.reader.ai.agent.ToolCallSummary.summarize(tool.spec.name, args.toString())
                                        ).filter(String::isNotBlank).joinToString("\n")
                                        val req = localPermission(
                                            tool.displayName, detail,
                                            message(R.string.acp_local_allow),
                                            message(R.string.acp_local_deny), id
                                        )
                                        val view = AcpLibraryPermission(conversationId, captured.profile.name, req)
                                        val holder = Pending(view, CompletableDeferred())
                                        pending = holder; requests.value = view
                                        try {
                                            val granted = (holder.answer.await() as? AcpPermissionOutcome.Selected)?.optionId == "allow"
                                            if (granted && scopeKey != null && repeatableReaderGrant(group)) grants += scopeKey
                                            granted
                                        } finally { if (pending === holder) { pending = null; requests.value = null } }
                                    }
                                }
                            },
                            report = { call, tool, receipt ->
                                if (receipt == null) {
                                    send(AgentEvent.ToolRun(call.id, call.name, tool.displayName, call.arguments))
                                } else {
                                    send(AgentEvent.ToolFinished(call.id, call.name, tool.displayName, receipt.ok, if (receipt.ok) "" else receipt.summary))
                                }
                            },
                            mediaReceipt = message(R.string.acp_local_media_ready),
                            unavailable = message(R.string.acp_task_action_unavailable),
                            invalid = { issue(R.string.acp_task_bad_reply) }
                        )
                        var sentChars = 0
                        val reply = StringBuilder()
                        val deliberation = StringBuilder()
                        val round = UUID.randomUUID().toString()
                        val notificationFailure = CompletableDeferred<Throwable>()
                        val notificationWatch = launch { throw notificationFailure.await() }
                        var bookTurn: AcpBookToolTurn? = null
                        try {
                            client.notificationHandler = { notification ->
                                try {
                                    val params = notification.params as? JsonObject
                                    if (notification.method == "session/update" && params?.string("sessionId") == id) {
                                        validateRouteAndLookup()
                                        remoteConfig.accept(notification)
                                        when (val update = params.obj("update")?.let(::parseSessionUpdate)) {
                                            is AcpSessionUpdate.AgentMessageChunk -> {
                                                if (update.text.length > AcpTaskFormat.MAX_OUTPUT - reply.length) throw issue(R.string.acp_task_output_long)
                                                reply.append(update.text)
                                                if (dynamic || !coordinator.enabled || coordinator.plain(reply)) {
                                                    send(AgentEvent.Text(reply.substring(sentChars))); sentChars = reply.length
                                                }
                                            }
                                            is AcpSessionUpdate.AgentThoughtChunk -> {
                                                if (update.text.length > AcpTaskFormat.MAX_OUTPUT - deliberation.length) throw issue(R.string.acp_task_output_long)
                                                deliberation.append(update.text)
                                                send(AgentEvent.Reasoning(update.text))
                                            }
                                            else -> Unit
                                        }
                                    }
                                } catch (error: Exception) {
                                    notificationFailure.complete(error)
                                }
                            }
                            send(AgentEvent.RoundStarted(round))
                            validateTurn()
                            activeId.value = id
                            val finalText: String
                            val receipts: List<AcpHostReceipt>
                            if (dynamic) {
                                val grant = requireNotNull(activeLookup)
                                val turn = AcpBookToolTurn(
                                    parent = this@channelFlow,
                                    sessionId = id,
                                    turnId = round,
                                    grantedTools = grant.tools,
                                    scopeMode = AcpBookToolScope.LIBRARY,
                                    onToolEvent = { send(it) },
                                    organizationFocusFilter = resolvedOrgFilter
                                ) {
                                    validateTurn()
                                    grant.validateDisclosure()
                                }
                                bookTurn = turn
                                if (effectiveLocal() != local) throw issue(R.string.acp_library_route_changed)
                                remoteConfig.verifySaved(local) { issue(R.string.acp_saved_config_unavailable) }
                                remoteConfig.applyTaskEffort(effort, local) { issue(R.string.acp_task_effort_unavailable) }
                                remoteConfig.verifySaved(local) { issue(R.string.acp_saved_config_unavailable) }
                                validateTurn()
                                client.attachBookTurn(turn)
                                val answer = try {
                                    com.mozhi.reader.ai.client.trackedAcpPrompt(
                                        context, captured.profile.name, com.mozhi.reader.ai.client.AiTask.LIBRARY
                                    ) { client.promptWithBookTools(id, scopedPrompt, round) }
                                } finally {
                                    client.retireBookTurn()
                                }
                                client.awaitNotifications()
                                notificationFailure.takeIf { it.isCompleted }?.let { throw it.await() }
                                if (answer.string("stopReason") == "cancelled") throw issue(R.string.acp_book_interrupted)
                                if (answer.string("stopReason") != "end_turn") throw issue(R.string.acp_task_incomplete)
                                receipts = turn.receiptsSnapshot()
                                val orgReceipt = receipts.singleOrNull { it.ok && it.call.name == "propose_library_organization" }
                                val chartReceipt = receipts.lastOrNull { it.ok && it.call.name == "create_chart" }
                                finalText = reply.toString().ifBlank {
                                    when {
                                        orgReceipt != null -> message(R.string.acp_library_preview_ready)
                                        chartReceipt != null -> message(R.string.acp_library_chart_ready)
                                        else -> throw issue(R.string.acp_book_empty_reply)
                                    }
                                }
                                validateTurn()
                            } else {
                                var prompt = coordinator.first(scopedPrompt)
                                val resolvedText: String
                                while (true) {
                                    validateTurn()
                                    if (effectiveLocal() != local) throw issue(R.string.acp_library_route_changed)
                                    remoteConfig.verifySaved(local) { issue(R.string.acp_saved_config_unavailable) }
                                    remoteConfig.applyTaskEffort(effort, local) { issue(R.string.acp_task_effort_unavailable) }
                                    remoteConfig.verifySaved(local) { issue(R.string.acp_saved_config_unavailable) }
                                    validateTurn()
                                    reply.setLength(0); sentChars = 0
                                    val answer = com.mozhi.reader.ai.client.trackedAcpPrompt(
                                        context, captured.profile.name, com.mozhi.reader.ai.client.AiTask.LIBRARY
                                    ) { client.prompt(id, prompt) }
                                    client.awaitNotifications()
                                    notificationFailure.takeIf { it.isCompleted }?.let { throw it.await() }
                                    if (answer.string("stopReason") == "cancelled") throw issue(R.string.acp_book_interrupted)
                                    if (answer.string("stopReason") != "end_turn") throw issue(R.string.acp_task_incomplete)
                                    if (reply.isBlank()) throw issue(R.string.acp_book_empty_reply)
                                    validateTurn()
                                    val next = coordinator.advance(reply.toString())
                                    if (next.answer != null) { resolvedText = next.answer; break }
                                    prompt = requireNotNull(next.followup)
                                }
                                finalText = resolvedText
                                receipts = coordinator.receipts.toList()
                            }
                            val reasoningText = deliberation.toString().takeIf(String::isNotBlank)
                            val orgOnlyPreview = action != null && receipts.singleOrNull { it.ok && it.call.name == "propose_library_organization" } != null
                            val persisted = if (orgOnlyPreview) {
                                val output = receipts.single { it.ok && it.call.name == "propose_library_organization" }
                                validateTurn()
                                chats.appendLibraryPreview(
                                    conversationId, user.id, currentScopes(), output.result,
                                    finalText.ifBlank { message(R.string.acp_library_preview_ready) }
                                ) { validateRouteAndLookup() }
                            } else if (receipts.isNotEmpty()) {
                                chats.appendCompanionTools(
                                    conversationId, user.id, finalText, round, reasoningText, receipts
                                ) { validateRouteAndLookup() }
                            } else {
                                chats.appendAssistantMessageGuarded(conversationId, finalText, round, reasoningText) {
                                    validateRouteAndLookup()
                                } ?: throw issue(R.string.acp_book_empty_reply)
                            }
                            if (sentChars == 0) send(AgentEvent.Text(persisted.content))
                            send(AgentEvent.RoundCommitted(persisted))
                            completed = true
                        } finally {
                            client.retireBookTurn()
                            bookTurn?.close()
                            activeId.value = null
                            notificationWatch.cancel()
                        }
                    } finally {
                        watchers.forEach { it.cancel() }
                    }
                }
            } finally {
                withContext(NonCancellable) {
                    if (!completed) remoteId?.let { runCatching { client.cancel(it) } }
                    runCatching { client.close() }
                }
            }
        } catch (error: Exception) {
            if (error is CancellationException || error is Issue) throw error
            throw issue(errorResource(error))
        } finally {
            remoteLock.unlock()
        }
    }

    private suspend fun askPermission(
        client: AcpClient, conversationId: Long, agent: String, request: AcpPermissionRequest,
        validate: suspend () -> Unit
    ) {
        val view = AcpLibraryPermission(conversationId, agent, request)
        val waiter = Pending(view, CompletableDeferred())
        var answered = false
        try {
            validate()
            pending = waiter
            requests.value = view
            val outcome = waiter.answer.await()
            validate()
            client.respond(request.requestId, permissionOutcomeJson(outcome))
            answered = true
        } finally {
            if (pending === waiter) { pending = null; requests.value = null }
            if (!answered) withContext(NonCancellable) {
                runCatching { client.respond(request.requestId, permissionOutcomeJson(AcpPermissionOutcome.Cancelled)) }
            }
        }
    }

    suspend fun send(route: AcpBookRouteKey, conversationId: Long, text: String, focus: List<Long>, organize: Boolean = false) = editHistory {
        require(text.isNotBlank() && text.length <= 8_000)
        val turn = prepare(route, conversationId, focus)
        val round = (if (organize) "acp-organize:" else "") + UUID.randomUUID().toString()
        chats.appendUserMessage(conversationId, text, clientRoundId = round, maskId = turn.mask?.id ?: 0L)
        start(turn, round)
    }

    suspend fun editMessage(route: AcpBookRouteKey, conversationId: Long, messageId: Long, text: String) = editHistory {
        require(text.isNotBlank())
        val row = rowsForEdit(conversationId).firstOrNull { it.id == messageId && it.role in setOf("user", "assistant") }
            ?: throw issue(R.string.acp_library_no_question)
        if (row.role == "assistant") {
            validateRoute(route)
            chats.editMessage(messageId, text)
            clear(conversationId)
        } else {
            require(text.length <= 8_000)
            val turn = prepare(route, conversationId, focusFor(row), row)
            chats.editMessage(messageId, text)
            start(turn, chats.ensureUserRoundId(row.id))
        }
    }

    suspend fun retry(route: AcpBookRouteKey, conversationId: Long, assistantId: Long? = null) = editHistory {
        val rows = rowsForEdit(conversationId)
        if (assistantId != null && rows.none { it.id == assistantId && it.role == "assistant" })
            throw issue(R.string.acp_library_no_question)
        val user = rows.lastOrNull { it.role == "user" && (assistantId == null || it.id < assistantId) }
            ?: throw issue(R.string.acp_library_no_question)
        val turn = prepare(route, conversationId, focusFor(user), user)
        if (assistantId == null) chats.prepareRetry(user.id) else chats.prepareReroll(assistantId)
        start(turn, chats.ensureUserRoundId(user.id))
    }

    private suspend fun editHistory(action: suspend () -> Unit) = withContext(Dispatchers.Main.immediate) {
        historyLock.withLock {
            try {
                action()
            } catch (error: Exception) {
                if (error is CancellationException || error is Issue) throw error
                throw issue(errorResource(error))
            }
        }
    }

    private suspend fun rowsForEdit(conversationId: Long): List<MessageEntity> {
        if (tracker.isActive(conversationId)) throw issue(R.string.acp_library_busy)
        return chats.getMessages(conversationId)
    }

    private fun focusFor(user: MessageEntity) =
        user.sourceBookIdsJson?.let(LibraryBookScopes::decodeTurnBooks)?.take(LibraryBookScopes.MAX_FOCUS_BOOKS).orEmpty()

    private suspend fun prepare(route: AcpBookRouteKey, id: Long, focus: List<Long>, user: MessageEntity? = null): Turn {
        validateRoute(route)
        if (tracker.isActive(id)) throw issue(R.string.acp_library_busy)
        if (user != null && !user.attachmentsJson.isNullOrBlank()) throw issue(R.string.acp_library_no_question)
        val conversation = chats.getConversation(id)
            ?.takeIf { it.bookId == null && it.type == LibraryBookScopes.CONVERSATION_TYPE }
            ?: throw issue(R.string.acp_library_scope_changed)
        require(focus.distinct().size == focus.size && focus.size <= LibraryBookScopes.MAX_FOCUS_BOOKS)
        val scopes = try {
            val saved = if (user == null) LibraryBookScopes.decode(conversation.bookScopesJson)
            else LibraryBookScopes.retainedForHistory(conversation.bookScopesJson,
                chats.getMessages(id).filter { it.role == "user" && it.id <= user.id }.map { it.sourceBookIdsJson })
            val refreshed = guard.refresh(saved)
            (refreshed + guard.capture(focus.filter { book -> refreshed.none { it.bookId == book } }))
                .also { LibraryBookScopes.encode(it) }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            throw issue(R.string.acp_library_scope_changed)
        }
        val persona = conversation.personaId?.let { requireNotNull(personas.getPersona(it)) }
        val mask = when {
            user == null -> masks.activeMask()
            user.maskId == 0L -> null
            else -> requireNotNull(masks.settings.first().masks.firstOrNull { it.id == user.maskId })
        }
        validateRoute(route)
        if (tracker.isActive(id)) throw issue(R.string.acp_library_busy)
        return Turn(id, route, scopes, focus, persona, mask)
    }

    private suspend fun start(turn: Turn, round: String) {
        val id = turn.conversationId
        val user = chats.getMessages(id).lastOrNull { it.role == "user" && it.clientRoundId == round }
            ?: throw issue(R.string.acp_library_no_question)
        val sources = LibraryConversationSources(id, round, turn.scopes, guard, chats, turn.focus)
        sources.persist()
        validateRoute(turn.route)
        if (tracker.isActive(id)) throw issue(R.string.acp_library_busy)
        val job = applicationScope.launch(Dispatchers.Main.immediate, start = CoroutineStart.LAZY) {
            val partialText = StringBuilder()
            var activeRoundId: String? = null
            var completedSuccessfully = false
            try {
                val evidence = withContext(Dispatchers.IO) { prefetchedEvidence(turn, sources, user.content) }
                val focused = turn.scopes.filter { it.bookId in turn.focus }
                val savedState = repository.state.value
                val expectedLookup = savedState.libraryLookupRoute()
                val nativeLookupAllowed = expectedLookup != null && savedState.isLibraryLookupAllowed(expectedLookup)
                val webReady = webSearchService?.isConfigured() == true
                val host = tools.forConversation(
                    sources,
                    turn.persona?.id,
                    focusedAcpScopes = null,
                    localRetrievalOnly = true,
                    allowWebSearch = webReady
                )
                val prompt = buildLibraryAcpContext(
                    persona = turn.persona,
                    mask = turn.mask,
                    focused = focused,
                    evidence = evidence,
                    allScopes = sources.all,
                    dynamicToolsEnabled = host.isNotEmpty(),
                    webSearchToolsAvailable = !nativeLookupAllowed && webReady
                )
                val access = if (nativeLookupAllowed) AcpLibraryBookAccess(host) {
                    val state = repository.state.value
                    if (state.libraryRouteKey() != turn.route ||
                        state.libraryLookupRoute() != expectedLookup ||
                        !state.isLibraryLookupAllowed(expectedLookup)) {
                        throw issue(R.string.acp_library_route_changed)
                    }
                    sources.validate()
                } else null
                run(
                    profileId = turn.route.profileId,
                    profileRevision = turn.route.profileRevision,
                    connectionRevision = turn.route.connectionRevision,
                    conversationId = id,
                    scopes = sources.all,
                    systemPrompt = prompt,
                    expectedUserId = user.id,
                    hostTools = host,
                    libraryAccess = access,
                    organizationFocusFilter = turn.focus.takeIf { round.startsWith("acp-organize:") && it.isNotEmpty() }?.toSet(),
                    currentScopes = { sources.all }
                ) {
                    sources.validatePersisted()
                }.collect { event ->
                    when (event) {
                        is AgentEvent.RoundStarted -> {
                            activeRoundId = event.roundId
                            partialText.setLength(0)
                            changeReply(id) { it.copy(roundId = event.roundId, text = "", status = message(R.string.acp_library_replying)) }
                        }
                        is AgentEvent.Text -> {
                            partialText.append(event.text)
                            changeReply(id) { it.copy(text = it.text + event.text) }
                        }
                        is AgentEvent.ToolRun -> changeReply(id) { it.copy(status = event.displayName) }
                        is AgentEvent.ToolFinished -> changeReply(id) {
                            it.copy(status = if (event.succeeded) message(R.string.acp_library_replying) else event.detail.ifBlank { message(R.string.acp_task_action_unavailable) })
                        }
                        is AgentEvent.RoundCommitted -> {
                            if (event.message.clientRoundId == activeRoundId) partialText.setLength(0)
                            changeReply(id) { it.copy(text = "", committed = (it.committed + event.message).distinctBy { row -> row.id }) }
                        }
                        is AgentEvent.Reasoning -> Unit
                    }
                }
                changeReply(id) { it.copy(status = null) }
                completedSuccessfully = true
            } catch (cancelled: CancellationException) {
                withContext(NonCancellable) {
                    savePartialIfCurrent(turn.route, id, sources, partialText.toString(), activeRoundId)
                }
                changeReply(id) { it.copy(status = message(R.string.acp_library_stopped)) }
                throw cancelled
            } catch (error: Exception) {
                changeReply(id) { it.copy(status = null, error = message(errorResource(error))) }
            } finally {
                val selfJob = coroutineContext[Job]
                if (selfJob != null) {
                    tracker.end(id, selfJob, succeeded = completedSuccessfully)
                    if (jobs[id] === selfJob) jobs.remove(id)
                } else {
                    tracker.end(id, succeeded = completedSuccessfully)
                    jobs.remove(id)
                }
                changeReply(id) { it.copy(running = false, text = "") }
                replies.update { states ->
                    val completed = states.filterValues { !it.running }.keys
                    states - completed.take((completed.size - 12).coerceAtLeast(0))
                }
            }
        }
        jobs[id] = job
        tracker.begin(id, job)
        changeReply(id) { LibraryReplyState(running = true, status = message(R.string.acp_library_preparing)) }
        job.start()
    }

    private suspend fun savePartialIfCurrent(
        route: AcpBookRouteKey,
        conversationId: Long,
        sources: LibraryConversationSources,
        text: String,
        roundId: String?
    ) {
        if (text.isBlank() || roundId == null) return
        val valid = withContext(Dispatchers.IO) {
            runCatching {
                validateRoute(route)
                sources.validate()
            }.isSuccess
        }
        if (!valid) return
        runCatching {
            chats.appendAssistantMessageGuarded(conversationId, text, roundId, null) {
                if (repository.state.value.libraryRouteKey() != route) throw issue(R.string.acp_library_route_changed)
            }
        }.getOrNull()?.let { persisted ->
            changeReply(conversationId) { it.copy(committed = (it.committed + persisted).distinctBy { row -> row.id }) }
        }
    }

    private suspend fun prefetchedEvidence(turn: Turn, sources: LibraryConversationSources, question: String): List<String> {
        validateRoute(turn.route)
        if (turn.focus.isEmpty()) return emptyList()
        val section = tools.forConversation(sources, turn.persona?.id, focusedAcpScopes = null, localRetrievalOnly = true)
            .singleOrNull { it.spec.name == "read_book_section" }
        return turn.scopes.filter { it.bookId in turn.focus }.mapNotNull { scope ->
            validateRoute(turn.route)
            guard.validate(scope)
            val requested = explicitLibraryChapter(question)
            if (requested == null) {
                val search = readerTools.forBook(scope.bookId, enabledTools = setOf("search_book"),
                    readingScope = scope.readingScope, memoryScope = MemoryScope(longTermEnabled = false),
                    buildMissingIndex = false, localRetrievalOnly = true).singleOrNull { it.spec.name == "search_book" }
                val matches = search?.execute(buildJsonObject {
                    put("query", question.take(512)); put("top_k", 3); put("sort", "relevance"); put("full_search", true)
                }) as? ToolResult.Success
                guard.validate(scope)
                if (matches != null && matches.content.contains("UTF-16 [")) {
                    return@mapNotNull "Book #${scope.bookId}\n${matches.content.take(5_900)}"
                }
            }
            if (section == null) return@mapNotNull null
            val chapter = requested ?: if (scope.maxCharOffset == 0 && scope.maxChapterIndex > 0)
                scope.maxChapterIndex else scope.maxChapterIndex + 1
            val result = section.execute(buildJsonObject {
                put("book_id", scope.bookId)
                put("from_chapter", chapter)
                put("max_chars", 4_000)
                if (chapter == scope.maxChapterIndex + 1 && requested == null) {
                    put("start_char", (scope.maxCharOffset - 4_000).coerceAtLeast(0))
                }
            })
            guard.validate(scope)
            (result as? ToolResult.Success)?.content?.take(6_000)
        }
    }

    suspend fun stop(conversationId: Long) = withContext(Dispatchers.Main.immediate) {
        jobs[conversationId]?.cancelAndJoin()
    }

    internal fun clear(id: Long) { replies.update { it - id } }
    private fun changeReply(id: Long, edit: (LibraryReplyState) -> LibraryReplyState) {
        replies.update { states -> states + (id to edit(states[id] ?: LibraryReplyState())) }
    }
}
