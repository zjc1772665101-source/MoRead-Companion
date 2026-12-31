package com.mozhi.reader.ai.acp

import android.content.Context
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.protocol.*
import com.mozhi.reader.ai.acp.transport.AcpTransport
import com.mozhi.reader.ai.acp.transport.WebSocketAcpTransport
import com.mozhi.reader.ai.agent.AgentEvent
import com.mozhi.reader.ai.agent.LibraryCompanionToolset
import com.mozhi.reader.ai.agent.MemoryScope
import com.mozhi.reader.ai.agent.ReaderToolset
import com.mozhi.reader.ai.agent.ToolResult
import com.mozhi.reader.ai.chat.AiChatRepository
import com.mozhi.reader.ai.chat.CompanionGenerationTracker
import com.mozhi.reader.ai.companion.*
import com.mozhi.reader.ai.persona.PersonaRepository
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

data class AcpLibraryConfigState(
    val route: AcpBookRouteKey,
    val options: List<AcpConfigOption> = emptyList(),
    val loading: Boolean = false,
    val updatingOptionIds: Set<String> = emptySet(),
    val errorRes: Int? = null
)

@Singleton
class AcpLibraryRunner @Inject constructor(
    @ApplicationContext private val context: Context,
    @ApplicationScope private val applicationScope: CoroutineScope,
    @AcpHttpClient private val http: OkHttpClient,
    private val repository: AcpRepository,
    private val chats: AiChatRepository,
    private val library: LibraryRepository,
    private val guard: LibraryScopeGuard,
    private val tools: LibraryCompanionToolset,
    private val readerTools: ReaderToolset,
    private val personas: PersonaRepository,
    private val masks: UserMaskStore,
    private val tracker: CompanionGenerationTracker
) {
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
    private val requests = MutableStateFlow<AcpLibraryPermission?>(null)
    val permission = requests.asStateFlow()
    @Volatile private var pending: Pending? = null
    internal var transportFactory: ((AcpAgentProfile, AcpConnectionConfig) -> AcpTransport)? = null

    private class Issue(val resource: Int, message: String) : IllegalStateException(message)
    internal fun message(resource: Int): String = context.getString(resource)
    private fun issue(resource: Int) = Issue(resource, message(resource))
    private fun errorResource(error: Throwable): Int = when {
        error is Issue -> error.resource
        else -> when (error.acpKind()) {
            AcpErrorKind.ACCESS_DENIED -> R.string.acp_access_denied
            AcpErrorKind.AUTHENTICATION_REQUIRED -> R.string.acp_authentication_required
            AcpErrorKind.UNAVAILABLE -> R.string.acp_service_busy
            AcpErrorKind.PROTOCOL -> R.string.acp_version_mismatch
            else -> R.string.acp_error
        }
    }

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

    private fun client(route: AcpRepository.RouteSnapshot) = AcpClient(
        transportFactory?.invoke(route.profile, route.connection)
            ?: WebSocketAcpTransport(http, buildWebSocketUrl(route.connection, route.profile.agentId).getOrThrow(), route.token),
        applicationScope
    )

    private fun editConfig(route: AcpBookRouteKey, edit: (AcpLibraryConfigState) -> AcpLibraryConfigState) {
        config.update { if (it?.route == route) edit(it) else it }
    }

    fun invalidateConfig() { config.value = null }

    private fun overrides(route: AcpBookRouteKey) = repository.state.value.libraryConfigOverrides
        ?.takeIf { it.route == route }?.overrides.orEmpty()

    suspend fun loadLibraryConfig() {
        val route = repository.load().libraryRouteKey() ?: return
        if (!remoteLock.tryLock()) {
            config.update { (it?.takeIf { state -> state.route == route } ?: AcpLibraryConfigState(route))
                .copy(errorRes = R.string.acp_library_busy) }
            return
        }
        try {
            config.value = AcpLibraryConfigState(route, loading = true)
            val captured = snapshot(route)
            val options = repository.probeCompanionConfig(captured, ACP_LIBRARY_SESSION_BOOK_ID, client(captured)) {
                validateRoute(route)
            }
            editConfig(route) { it.copy(options = options.previewOverrides(overrides(route))) }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            editConfig(route) { it.copy(errorRes = errorResource(error)) }
        } finally {
            editConfig(route) { it.copy(loading = false) }
            remoteLock.unlock()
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
            repository.setLibraryConfigOverride(route, override)
            editConfig(route) { it.copy(options = it.options.previewOverrides(mapOf(option.id to override))) }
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
        validateScope: suspend () -> Unit
    ): Flow<AgentEvent> = channelFlow {
        if (!remoteLock.tryLock()) throw issue(R.string.acp_library_busy)
        try {
            val route = repository.load().libraryRouteKey()?.takeIf {
                it.profileId == profileId && it.profileRevision == profileRevision && it.connectionRevision == connectionRevision
            } ?: throw issue(R.string.acp_library_route_changed)
            suspend fun validate() {
                validateRoute(route)
                try {
                    guard.validate(scopes)
                    validateScope()
                } catch (error: Exception) {
                    if (error is CancellationException || error is Issue) throw error
                    throw issue(R.string.acp_library_scope_changed)
                }
                validateRoute(route)
            }
            validate()
            val conversation = chats.getConversation(conversationId)
            if (conversation?.bookId != null || conversation?.type != LibraryBookScopes.CONVERSATION_TYPE ||
                LibraryBookScopes.decode(conversation.bookScopesJson) != scopes) throw issue(R.string.acp_library_scope_changed)
            val rows = chats.getMessages(conversationId)
            val user = rows.lastOrNull { it.conversationId == conversationId && it.role == "user" }
                ?.takeIf { it.id == expectedUserId && it.attachmentsJson.isNullOrBlank() }
                ?: throw issue(R.string.acp_library_no_question)
            fun validateUser(messages: List<MessageEntity>) {
                if (messages.lastOrNull { it.conversationId == conversationId && it.role == "user" } != user)
                    throw issue(R.string.acp_library_no_question)
            }
            suspend fun validateTurn() {
                validateUser(chats.getMessages(conversationId))
                validate()
            }
            val focus = user.sourceBookIdsJson?.let(LibraryBookScopes::decodeTurnBooks).orEmpty().toSet()
            if (focus.size > LibraryBookScopes.MAX_FOCUS_BOOKS || focus.any { id -> scopes.none { it.bookId == id } }) {
                throw issue(R.string.acp_library_scope_changed)
            }
            val prompt = libraryAcpTurnPrompt(systemPrompt, rows, conversationId, user, focus)
            val captured = snapshot(route)
            val client = client(captured)
            var remoteId: String? = null
            var completed = false
            try {
                coroutineScope {
                    val activeId = MutableStateFlow<String?>(null)
                    val watchers = listOf(
                        launch(start = CoroutineStart.UNDISPATCHED) { repository.state.collect { validateRoute(route) } },
                        launch { library.observeBooks().collect { validate() } },
                        launch { chats.observeMessages(conversationId).collect(::validateUser) },
                        launch(start = CoroutineStart.UNDISPATCHED) {
                            client.serverRequests.collect { frame ->
                                val params = frame.params as? JsonObject
                                if (params == null) {
                                    client.respondError(frame.id, -32602, "Invalid request")
                                } else {
                                    val request = parsePermissionRequest(frame.id, params)
                                    if (request.sessionId != activeId.value) {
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
                        val result = client.newSession(captured)
                        val id = requireNotNull(result.string("sessionId"))
                        remoteId = id
                        repository.markReaderSession(route.sessionMarker(id, ACP_LIBRARY_SESSION_BOOK_ID))
                        val remoteConfig = AcpRemoteConfig(client, id, parseConfigOptionsFromSessionResult(result)) { options ->
                            editConfig(route) { it.copy(options = options) }
                        }
                        client.notificationHandler = remoteConfig::accept
                        remoteConfig.applySaved(overrides(route)) { validateRoute(route) }
                        config.update { state -> if (state?.route == route) state.copy(options = remoteConfig.options, errorRes = null)
                            else AcpLibraryConfigState(route, remoteConfig.options) }

                        val reply = StringBuilder()
                        val round = UUID.randomUUID().toString()
                        val notificationFailure = CompletableDeferred<Throwable>()
                        val notificationWatch = launch { throw notificationFailure.await() }
                        try {
                            client.notificationHandler = { notification ->
                                try {
                                    val params = notification.params as? JsonObject
                                    if (notification.method == "session/update" && params?.string("sessionId") == id) {
                                        validateRoute(route)
                                        remoteConfig.accept(notification)
                                        when (val update = params.obj("update")?.let(::parseSessionUpdate)) {
                                            is AcpSessionUpdate.AgentMessageChunk -> {
                                                reply.append(update.text)
                                                send(AgentEvent.Text(update.text))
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
                            val answer = client.prompt(id, prompt)
                            client.awaitNotifications()
                            notificationFailure.takeIf { it.isCompleted }?.let { throw it.await() }
                            if (answer.string("stopReason") == "cancelled") throw issue(R.string.acp_book_interrupted)
                            if (reply.isBlank()) throw issue(R.string.acp_book_empty_reply)
                            validateTurn()
                            val persisted = chats.appendAssistantMessageGuarded(conversationId, reply.toString(), round, null) {
                                validateRoute(route)
                            } ?: throw issue(R.string.acp_book_empty_reply)
                            send(AgentEvent.RoundCommitted(persisted))
                            completed = true
                        } finally {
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

    suspend fun send(route: AcpBookRouteKey, conversationId: Long, text: String, focus: List<Long>) = editHistory {
        require(text.isNotBlank() && text.length <= 8_000)
        val turn = prepare(route, conversationId, focus)
        val round = UUID.randomUUID().toString()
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
            try {
                val evidence = withContext(Dispatchers.IO) { prefetchedEvidence(turn, sources, user.content) }
                val focused = turn.scopes.filter { it.bookId in turn.focus }
                val prompt = buildLibraryAcpContext(turn.persona, turn.mask, focused, evidence)
                run(turn.route.profileId, turn.route.profileRevision, turn.route.connectionRevision, id,
                    turn.scopes, prompt, user.id) {
                    val current = chats.getConversation(id)?.bookScopesJson ?: throw issue(R.string.acp_library_scope_changed)
                    if (LibraryBookScopes.decode(current) != turn.scopes) throw issue(R.string.acp_library_scope_changed)
                }.collect { event ->
                    when (event) {
                        is AgentEvent.RoundStarted -> changeReply(id) { it.copy(roundId = event.roundId, status = message(R.string.acp_library_replying)) }
                        is AgentEvent.Text -> changeReply(id) { it.copy(text = it.text + event.text) }
                        is AgentEvent.RoundCommitted -> changeReply(id) { it.copy(text = "", committed = listOf(event.message)) }
                        else -> Unit
                    }
                }
                changeReply(id) { it.copy(status = null) }
            } catch (cancelled: CancellationException) {
                changeReply(id) { it.copy(status = message(R.string.acp_library_stopped)) }
                throw cancelled
            } catch (error: Exception) {
                changeReply(id) { it.copy(status = null, error = message(errorResource(error))) }
            } finally {
                tracker.end(id)
                jobs.remove(id)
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

    private suspend fun prefetchedEvidence(turn: Turn, sources: LibraryConversationSources, question: String): List<String> {
        validateRoute(turn.route)
        if (turn.focus.isEmpty()) return emptyList()
        val section = tools.forConversation(sources, turn.persona?.id)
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
