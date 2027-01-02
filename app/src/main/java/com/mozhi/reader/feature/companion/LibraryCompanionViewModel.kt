package com.mozhi.reader.feature.companion

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.AcpLibraryPermission
import com.mozhi.reader.ai.acp.AcpLibraryRunner
import com.mozhi.reader.ai.acp.isModelOption
import com.mozhi.reader.ai.acp.protocol.AcpConfigOption
import com.mozhi.reader.ai.acp.protocol.AcpPermissionOutcome
import com.mozhi.reader.ai.chat.AiChatRepository
import com.mozhi.reader.ai.companion.LibraryBookScope
import com.mozhi.reader.ai.companion.LibraryBookScopes
import com.mozhi.reader.ai.companion.LibraryCitation
import com.mozhi.reader.ai.companion.LibraryCitationVerifier
import com.mozhi.reader.ai.companion.LibraryCompanionRunner
import com.mozhi.reader.ai.companion.LibraryReplyState
import com.mozhi.reader.ai.companion.LocatedLibraryCitation
import com.mozhi.reader.ai.companion.LibraryOrganizationCoordinator
import com.mozhi.reader.ai.companion.LibraryOrganizationMessage
import com.mozhi.reader.ai.companion.LibraryOrganizationPlans
import com.mozhi.reader.ai.persona.PersonaRepository
import com.mozhi.reader.core.acp.AcpAgentProfile
import com.mozhi.reader.core.acp.AcpBookLookupGrant
import com.mozhi.reader.core.acp.AcpBookRouteKey
import com.mozhi.reader.core.acp.AcpRepository
import com.mozhi.reader.core.acp.effectiveLibraryOverrides
import com.mozhi.reader.core.acp.isLibraryLookupAllowed
import com.mozhi.reader.core.acp.libraryLookupRoute
import com.mozhi.reader.core.acp.libraryRouteKey
import com.mozhi.reader.core.acp.libraryProfile
import com.mozhi.reader.core.acp.savedSummary
import com.mozhi.reader.core.database.dao.ChatDao
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.ConversationEntity
import com.mozhi.reader.core.database.entity.MessageEntity
import com.mozhi.reader.core.database.entity.PersonaEntity
import com.mozhi.reader.core.datastore.ReaderSettingsRepository
import com.mozhi.reader.core.library.LibraryRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class LibraryChatSession(
    val conversation: ConversationEntity? = null,
    val scopes: List<LibraryBookScope> = emptyList(),
    val selectedBooks: Set<Long> = emptySet(),
    val selectedPersonaId: Long? = null,
    val draft: String = "",
    val busy: Boolean = false,
    val error: String? = null
)

data class LibraryChatCatalog(val books: List<BookEntity> = emptyList(), val personas: List<PersonaEntity> = emptyList(), val activePersonaId: Long? = null,
    val settings: com.mozhi.reader.core.datastore.ReaderSettings = com.mozhi.reader.core.datastore.ReaderSettings())
data class LibraryChatMessages(val rows: List<MessageEntity> = emptyList(), val reply: LibraryReplyState = LibraryReplyState(), val conversationId: Long? = null,
    val organizationPlans: List<LibraryOrganizationMessage> = emptyList(),
    /** 本话题里画出的图：（发起调用的消息编号，图表）。 */
    val charts: List<Pair<Long, com.mozhi.reader.ai.agent.ChartSpec>> = emptyList())

/** Project Room history once per DB emission, not once per streamed text update. */
internal class LibraryHistoryProjection(conversationId: Long, rows: List<MessageEntity>) {
    private val persistedIds = rows.mapTo(hashSetOf()) { it.id }
    private val history = LibraryChatMessages(
        rows = rows.filter(::visible),
        conversationId = conversationId,
        organizationPlans = rows.mapNotNull(LibraryOrganizationPlans::fromMessage),
        charts = libraryCharts(rows)
    )

    fun withReply(reply: LibraryReplyState): LibraryChatMessages {
        // Event-first commits bridge the Room emission; the persisted row wins, even if now hidden.
        val extras = reply.committed.filterNot { it.id in persistedIds }.distinctBy { it.id }.filter(::visible)
        return history.copy(reply = reply, rows = if (extras.isEmpty()) history.rows
            else (history.rows + extras).sortedBy { it.id })
    }

    private fun visible(row: MessageEntity) =
        (row.role == "user" || row.role == "assistant") && row.content.isNotBlank()
}

sealed interface LibraryChatEvent {
    data class Notice(val text: String) : LibraryChatEvent
    data class OpenSource(val location: LocatedLibraryCitation) : LibraryChatEvent
}

@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
@HiltViewModel
class LibraryCompanionViewModel @Inject constructor(
    private val savedState: SavedStateHandle,
    private val chats: AiChatRepository,
    chatDao: ChatDao,
    library: LibraryRepository,
    personas: PersonaRepository,
    settings: ReaderSettingsRepository,
    private val runner: LibraryCompanionRunner,
    private val citations: LibraryCitationVerifier,
    private val organization: LibraryOrganizationCoordinator,
    private val acpRepository: AcpRepository,
    private val acpLibraryRunner: AcpLibraryRunner
) : ViewModel() {
    private val mutable = MutableStateFlow(LibraryChatSession(
        draft = savedState["draft"] ?: "",
        selectedBooks = savedState.get<LongArray>("selectedBooks")?.take(4)?.toSet().orEmpty(),
        selectedPersonaId = savedState["selectedPersonaId"]
    ))
    val session = mutable.asStateFlow()
    private val conversationId = MutableStateFlow<Long?>(null)
    private val channel = Channel<LibraryChatEvent>(Channel.BUFFERED)
    val events = channel.receiveAsFlow()
    private val acpLoaded = MutableStateFlow(false)
    private val selectingEngine = MutableStateFlow(false)
    internal data class LibraryEngine(
        val profileId: String? = null,
        val profiles: List<AcpAgentProfile> = emptyList(),
        val route: AcpBookRouteKey? = null,
        val ready: Boolean = false,
        val changing: Boolean = false, val followsGlobal: Boolean = false,
        val connectionNames: Map<String,String> = emptyMap(),
        val savedConfigSummary: String = "",
        val lookupRoute: AcpBookLookupGrant? = null,
        val lookupAllowed: Boolean = false
    ) {
        val selected: AcpAgentProfile? get() = profiles.find { it.id == profileId }
    }

    internal val libraryEngine = combine(acpRepository.state, acpLoaded, selectingEngine) { state, ready, changing ->
        val route = state.libraryRouteKey()
        val lookupRoute = state.libraryLookupRoute()
        val onLabel = acpLibraryRunner.message(R.string.acp_switch_on)
        val offLabel = acpLibraryRunner.message(R.string.acp_switch_off)
        LibraryEngine(state.libraryProfile(), state.profiles, route, ready, changing,
            state.libraryCompanionProfileId == null && state.globalLibrary != null,
            state.connections.associate { it.id to it.name },
            savedConfigSummary = route?.let { state.effectiveLibraryOverrides(it).savedSummary(onLabel, offLabel) }.orEmpty(),
            lookupRoute = lookupRoute,
            lookupAllowed = lookupRoute != null && state.isLibraryLookupAllowed(lookupRoute))
    }.stateIn(viewModelScope, SharingStarted.Eagerly, LibraryEngine())
    internal val libraryLookupStatus = acpLibraryRunner.lookupStatus
    val libraryAcpConfig = acpLibraryRunner.libraryConfig
    val libraryAcpPermission = acpLibraryRunner.permission
    val catalog = combine(library.observeBooks(), personas.observePersonas(), settings.activePersonaId, settings.settings) { books, roles, active, preferences ->
        LibraryChatCatalog(books, roles, active.takeIf { id -> roles.any { it.id == id } } ?: roles.firstOrNull()?.id, preferences)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LibraryChatCatalog())
    val conversations = chatDao.observeLibraryConversations().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())
    val messages = conversationId.flatMapLatest { id ->
        if (id == null) flowOf(LibraryChatMessages()) else combine(
            chats.observeMessages(id).map { rows -> LibraryHistoryProjection(id, rows) },
            combine(runner.states, acpLibraryRunner.states) { ordinary, acp ->
                val ordinaryReply = ordinary[id]
                val acpReply = acp[id]
                when {
                    acpReply?.running == true -> acpReply
                    ordinaryReply?.running == true -> ordinaryReply
                    else -> acpReply ?: ordinaryReply
                } ?: LibraryReplyState()
            }.distinctUntilChanged()
        ) { history, reply -> history.withReply(reply) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), LibraryChatMessages())

    init {
        viewModelScope.launch {
            try {
                acpRepository.load()
                acpLoaded.value = true
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) {
                channel.send(LibraryChatEvent.Notice(acpLibraryRunner.message(R.string.acp_book_settings_unavailable)))
            }
        }
        val initialId = savedState.get<Long>("conversationId")
            ?: acpLibraryRunner.states.value.entries.firstOrNull { it.value.running }?.key
            ?: runner.states.value.entries.firstOrNull { it.value.running }?.key
            ?: runner.lastActiveConversationId
        initialId?.let { open(it, restoring = true) }
        viewModelScope.launch {
            conversations.collect { rows ->
                val id = conversationId.value
                rows.firstOrNull { it.id == id }?.let { latest ->
                    val scopes = runCatching { LibraryBookScopes.decode(latest.bookScopesJson) }.getOrNull() ?: return@let
                    mutable.update { if (it.conversation?.id == id) it.copy(conversation = latest, scopes = scopes) else it }
                }
            }
        }
    }

    fun selectLibraryEngine(profileId: String?) {
        if (mutable.value.busy || isReplyRunning(conversationId.value) || !acpLoaded.value ||
            !selectingEngine.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                acpRepository.setLibraryCompanionProfile(profileId)
                acpLibraryRunner.invalidateConfig()
                mutable.update { it.copy(error = null) }
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) {
                channel.send(LibraryChatEvent.Notice(acpLibraryRunner.message(R.string.acp_error)))
            } finally {
                selectingEngine.value = false
            }
        }
    }

    fun openLibraryAcpConfig() { viewModelScope.launch { acpLibraryRunner.loadLibraryConfig() } }
    fun resetLibraryAcpConfig() { viewModelScope.launch { acpLibraryRunner.resetLibraryConfig() } }
    fun updateLibraryAcpConfig(option: AcpConfigOption, value: String) {
        viewModelScope.launch {
            acpLibraryRunner.updateLibraryConfig(option, value)
            if (option.isModelOption()) {
                acpLibraryRunner.loadLibraryConfig()
            }
        }
    }
    internal fun setLibraryLookup(engine: LibraryEngine, allow: Boolean) {
        val expected = engine.lookupRoute ?: return
        if (mutable.value.busy || isReplyRunning(conversationId.value) || !acpLoaded.value ||
            !selectingEngine.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                acpRepository.setLibraryLookup(expected, allow)
                acpLibraryRunner.invalidateConfig()
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) {
                channel.send(LibraryChatEvent.Notice(acpLibraryRunner.message(R.string.acp_library_route_changed)))
            } finally {
                selectingEngine.value = false
            }
        }
    }
    fun respondLibraryAcpPermission(view: AcpLibraryPermission, outcome: AcpPermissionOutcome) =
        acpLibraryRunner.respond(view, outcome)

    private fun isReplyRunning(id: Long?) =
        id != null && (runner.states.value[id]?.running == true || acpLibraryRunner.states.value[id]?.running == true)

    private fun engineForTurn(): AcpBookRouteKey? {
        val saved = acpRepository.state.value
        if (saved.libraryProfile() == null) return null
        return saved.libraryRouteKey()
            ?: error(acpLibraryRunner.message(R.string.acp_library_route_changed))
    }

    fun organizeDraft(text: String) {
        savedState["draftOrganization"] = true
        setDraft(text)
    }

    fun setDraft(value: String) {
        if (value.isBlank()) savedState["draftOrganization"] = false
        val bounded = value.take(8_000)
        mutable.update { it.copy(draft = bounded) }
        savedState["draft"] = bounded
    }

    fun toggleBook(id: Long) {
        if (mutable.value.busy) return
        mutable.update {
            val selected = it.selectedBooks
            if (id in selected) it.copy(selectedBooks = selected - id, error = null)
            else if (selected.size < LibraryBookScopes.MAX_FOCUS_BOOKS) it.copy(selectedBooks = selected + id, error = null)
            else it.copy(error = "最多选 4 本重点书籍")
        }
        savedState["selectedBooks"] = mutable.value.selectedBooks.toLongArray()
    }

    fun selectPersona(id: Long) {
        if (!mutable.value.busy && !messages.value.reply.running && mutable.value.draft.isBlank()) {
            if (mutable.value.conversation != null) resetConversation()
            mutable.update { it.copy(selectedPersonaId = id) }
            savedState["selectedPersonaId"] = id
        }
    }

    fun newConversation() {
        if (mutable.value.busy) return
        resetConversation()
    }

    private fun resetConversation() {
        runner.lastActiveConversationId = null
        conversationId.value = null
        savedState["conversationId"] = null
        savedState["draft"] = ""
        savedState["draftOrganization"] = false
        savedState["selectedBooks"] = longArrayOf()
        savedState["selectedPersonaId"] = null
        mutable.value = LibraryChatSession()
    }

    fun open(id: Long, restoring: Boolean = false) {
        if (mutable.value.busy) return
        mutable.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                activate(id, restoring)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { mutable.update { it.copy(error = error.message) } }
            finally { mutable.update { it.copy(busy = false) } }
        }
    }

    private suspend fun activate(id: Long, keepDraft: Boolean = false) {
        val conversation = chats.getConversation(id) ?: error("话题已被删除")
        require(conversation.type == LibraryBookScopes.CONVERSATION_TYPE && conversation.bookId == null)
        val scopes = LibraryBookScopes.decode(conversation.bookScopesJson)
        val draft = if (keepDraft) mutable.value.draft else ""
        if (!keepDraft) savedState["draftOrganization"] = false
        val focused = if (keepDraft) mutable.value.selectedBooks else scopes.take(4).map { it.bookId }.toSet()
        mutable.value = LibraryChatSession(conversation, scopes, focused, conversation.personaId, draft, busy = true)
        conversationId.value = id
        runner.lastActiveConversationId = id
        savedState["conversationId"] = id
        savedState["draft"] = draft
        savedState["selectedBooks"] = focused.toLongArray()
        savedState["selectedPersonaId"] = conversation.personaId
    }

    fun send() {
        val snapshot = mutable.value
        if (snapshot.busy || snapshot.draft.isBlank() || isReplyRunning(conversationId.value) ||
            !acpLoaded.value || selectingEngine.value) return
        val engine = runCatching(::engineForTurn)
        val organize = savedState.get<Boolean>("draftOrganization") == true
        mutable.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try {
                val acp = engine.getOrThrow()
                val conversation = snapshot.conversation ?: withContext(Dispatchers.IO) {
                    val id = chats.startConversation(
                        bookId = null, title = AiChatRepository.NEW_CONVERSATION_TITLE,
                        type = LibraryBookScopes.CONVERSATION_TYPE, systemPrompt = "书库伴读：按需查书，每本书独立限制已读范围。",
                        firstUserMessage = null, personaId = snapshot.selectedPersonaId ?: catalog.value.activePersonaId,
                        bookScopesJson = "[]"
                    )
                    checkNotNull(chats.getConversation(id))
                }
                val scopes = LibraryBookScopes.decode(conversation.bookScopesJson)
                mutable.update { it.copy(conversation = conversation, scopes = scopes) }
                conversationId.value = conversation.id
                runner.lastActiveConversationId = conversation.id
                savedState["conversationId"] = conversation.id
                if (acp == null) {
                    acpLibraryRunner.clear(conversation.id)
                    runner.send(conversation, snapshot.draft.trim(), snapshot.selectedBooks.toList())
                } else acpLibraryRunner.send(acp, conversation.id, snapshot.draft.trim(), snapshot.selectedBooks.toList(), organize)
                // The composer stays editable during preparation; do not erase a newer draft.
                if (mutable.value.draft == snapshot.draft) setDraft("")
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { mutable.update { it.copy(error = error.message ?: "无法发送消息") } }
            finally { mutable.update { it.copy(busy = false) } }
        }
    }

    fun stop() {
        conversationId.value?.let { id ->
            viewModelScope.launch {
                acpLibraryRunner.stop(id)
                runner.stop(id)
            }
        }
    }

    fun editMessage(id: Long, content: String) = engineHistoryAction { conversation, acp ->
        if (acp == null) runner.editMessage(conversation, id, content)
        else acpLibraryRunner.editMessage(acp, conversation, id, content)
    }
    fun deleteMessage(id: Long) = historyAction { conversation ->
        runner.deleteMessage(conversation, id)
        acpLibraryRunner.clear(conversation)
    }
    fun reroll(id: Long) = engineHistoryAction { conversation, acp ->
        if (acp == null) runner.reroll(conversation, id)
        else acpLibraryRunner.retry(acp, conversation, id)
    }
    fun retry() = engineHistoryAction { conversation, acp ->
        if (acp == null) runner.retry(conversation)
        else acpLibraryRunner.retry(acp, conversation)
    }
    fun branchFrom(id: Long) = historyAction { conversation -> activate(runner.branchFrom(conversation, id), keepDraft = true) }

    private fun engineHistoryAction(action: suspend (Long, AcpBookRouteKey?) -> Unit) {
        if (!acpLoaded.value || selectingEngine.value) return
        val engine = runCatching(::engineForTurn)
        historyAction { id ->
            val route = engine.getOrThrow()
            if (route == null) acpLibraryRunner.clear(id)
            action(id, route)
        }
    }

    private fun historyAction(action: suspend (Long) -> Unit) {
        val id = conversationId.value ?: return
        if (mutable.value.busy || isReplyRunning(id)) return
        mutable.update { it.copy(busy = true, error = null) }
        viewModelScope.launch {
            try { action(id) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { channel.send(LibraryChatEvent.Notice(error.message ?: "无法修改这段对话")) }
            finally { mutable.update { it.copy(busy = false) } }
        }
    }

    fun confirmOrganization(messageId: Long, apply: Boolean) {
        if (mutable.value.busy || messages.value.reply.running) return
        mutable.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                val count = withContext(Dispatchers.IO) { organization.confirm(messageId, apply) }
                channel.send(LibraryChatEvent.Notice(if (apply) "已整理 $count 本书" else "已取消方案"))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { channel.send(LibraryChatEvent.Notice(error.message ?: "整理失败")) }
            finally { mutable.update { it.copy(busy = false) } }
        }
    }

    fun delete(id: Long) {
        if (mutable.value.busy) return
        mutable.update { it.copy(busy = true) }
        viewModelScope.launch {
            try {
                acpLibraryRunner.stop(id)
                runner.deleteConversation(id)
                acpLibraryRunner.clear(id)
                if (runner.lastActiveConversationId == id) runner.lastActiveConversationId = null
                if (conversationId.value == id) resetConversation()
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { channel.send(LibraryChatEvent.Notice(error.message ?: "删除失败")) }
            finally { mutable.update { it.copy(busy = false) } }
        }
    }

    fun rename(id: Long, title: String) {
        viewModelScope.launch {
            try {
                chats.renameConversation(id, title)
                val updated = chats.getConversation(id)
                if (conversationId.value == id) mutable.update { it.copy(conversation = updated) }
            }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { channel.send(LibraryChatEvent.Notice(error.message ?: "重命名失败")) }
        }
    }

    fun locate(citation: LibraryCitation) {
        val scopes = mutable.value.scopes
        viewModelScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { citations.locate(citation, scopes) }
                channel.send(if (result == null) LibraryChatEvent.Notice("未找到已读原文，无法跳转") else LibraryChatEvent.OpenSource(result))
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { channel.send(LibraryChatEvent.Notice(error.message ?: "无法核对引文")) }
        }
    }
}

internal fun libraryCharts(rows: List<MessageEntity>): List<Pair<Long, com.mozhi.reader.ai.agent.ChartSpec>> {
    val results = rows.filter { it.role == "tool" && !it.toolCallId.isNullOrBlank() }.associateBy { it.toolCallId.orEmpty() }
    return rows.filter { it.role == "assistant" && it.toolCallsJson != null }.flatMap { message ->
        val calls = runCatching {
            com.mozhi.reader.ai.client.AiJson.decodeFromString(
                kotlinx.serialization.builtins.ListSerializer(com.mozhi.reader.ai.client.ToolCall.serializer()), message.toolCallsJson!!
            )
        }.getOrDefault(emptyList())
        calls.filter { it.name == "create_chart" }.mapNotNull { call ->
            com.mozhi.reader.ai.agent.ChartSpecCodec.fromToolCall(call.arguments, results[call.id]?.content)?.let { message.id to it }
        }
    }
}
