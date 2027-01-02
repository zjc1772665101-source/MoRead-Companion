package com.mozhi.reader.feature.reader

import com.mozhi.reader.ai.acp.protocol.AcpConfigOption
import com.mozhi.reader.core.acp.AcpBookRouteKey
import com.mozhi.reader.core.acp.bookRouteKey
import com.mozhi.reader.core.acp.bookProfile
import com.mozhi.reader.core.acp.bookFollowsGlobal
import com.mozhi.reader.core.acp.effectiveBookOverrides
import com.mozhi.reader.core.acp.hasBookOnlyConfig
import com.mozhi.reader.core.acp.memoryRequiresApi
import com.mozhi.reader.core.acp.routeKey
import com.mozhi.reader.core.acp.savedSummary
import com.mozhi.reader.ai.provider.AiProviderRepository
import com.mozhi.reader.ai.provider.ProviderProtocolPolicy
import com.mozhi.reader.core.database.entity.AiModelType
import com.mozhi.reader.core.database.entity.ModelRole

import androidx.lifecycle.ViewModel
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.AcpReaderBookAccess
import com.mozhi.reader.ai.acp.eligibleBookTools
import com.mozhi.reader.core.acp.AcpBookLookupGrant
import com.mozhi.reader.core.acp.lookupRoute
import com.mozhi.reader.ai.acp.AcpReaderRunner
import com.mozhi.reader.ai.acp.AcpReaderIdentity
import com.mozhi.reader.ai.acp.readerContextWithEvidence
import com.mozhi.reader.ai.acp.AcpReaderPermission
import com.mozhi.reader.ai.acp.protocol.AcpPermissionOutcome
import com.mozhi.reader.core.acp.AcpRepository
import com.mozhi.reader.core.acp.AcpAgentProfile
import com.mozhi.reader.ai.agent.ToolResult
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import androidx.lifecycle.viewModelScope
import com.mozhi.reader.ai.agent.AgentEvent
import com.mozhi.reader.ai.agent.AgentTool
import com.mozhi.reader.ai.agent.AgentLoop
import com.mozhi.reader.ai.agent.CompanionToolRouter
import com.mozhi.reader.ai.agent.ReaderToolset
import com.mozhi.reader.ai.chat.AiChatRepository
import com.mozhi.reader.ai.chat.CompanionGenerationTracker
import com.mozhi.reader.ai.chat.ReplySuggestionService
import com.mozhi.reader.ai.client.AiClientException
import com.mozhi.reader.ai.agent.MemoryScope
import com.mozhi.reader.ai.agent.ReadingPositionChangedException
import com.mozhi.reader.ai.agent.ReadingTurnGuard
import com.mozhi.reader.ai.agent.ReadingTurnHistory
import com.mozhi.reader.core.retrieval.LiveReadingCursor
import com.mozhi.reader.core.retrieval.ReadingScope
import com.mozhi.reader.ai.memory.MemoryConsolidationScheduler
import com.mozhi.reader.ai.embedding.BookEmbeddingProgress
import com.mozhi.reader.ai.embedding.EmbeddingIndexStage
import com.mozhi.reader.ai.embedding.EmbeddingProgressTracker
import com.mozhi.reader.ai.media.AiMediaGenerationService
import com.mozhi.reader.ai.persona.PersonaRepository
import com.mozhi.reader.ai.prompt.CompanionContextBuilder
import com.mozhi.reader.ai.prompt.ConversationShape
import com.mozhi.reader.ai.search.WebSearchSettingsStore
import com.mozhi.reader.core.database.entity.ConversationEntity
import com.mozhi.reader.core.database.entity.MessageEntity
import com.mozhi.reader.core.database.entity.PersonaChatAppearance
import com.mozhi.reader.core.database.entity.PersonaEntity
import com.mozhi.reader.core.database.entity.chatAppearance
import com.mozhi.reader.core.database.entity.enabledTools
import com.mozhi.reader.core.datastore.CompanionAutonomySettings
import com.mozhi.reader.core.datastore.ReaderSettings
import com.mozhi.reader.core.datastore.ReaderSettingsRepository
import com.mozhi.reader.core.di.ApplicationScope
import com.mozhi.reader.core.datastore.UserMaskStore
import com.mozhi.reader.core.library.AttachmentStore
import com.mozhi.reader.core.library.LibraryRepository
import com.mozhi.reader.core.retrieval.ReadingScopeResolver
import com.mozhi.reader.core.library.MessageAttachment
import dagger.hilt.android.lifecycle.HiltViewModel
import java.util.concurrent.atomic.AtomicLong
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import com.mozhi.reader.core.library.QuoteChapter
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * 伴读会话（阅读页悬浮球 / dock「伴读」）：当前角色来自伴读页选定的
 * activePersonaId（DataStore，双向同步），对话经 AgentLoop 真跑——
 * 系统提示词每轮由 CompanionContextBuilder 按最新进度、记忆与世界书重建，
 * 工具集按角色白名单过滤。会话按（书, 角色）持久续接，切角色即切会话。
 */
@HiltViewModel
class ReaderCompanionViewModel @Inject constructor(
    private val personaRepository: PersonaRepository,
    private val settingsRepository: ReaderSettingsRepository,
    private val chatRepository: AiChatRepository,
    private val agentLoop: AgentLoop,
    private val readerToolset: ReaderToolset,
    private val contextBuilder: CompanionContextBuilder,
    private val memoryScheduler: MemoryConsolidationScheduler,
    private val embeddingProgressTracker: EmbeddingProgressTracker,
    private val attachmentStore: AttachmentStore,
    private val libraryRepository: LibraryRepository,
    private val suggestionService: ReplySuggestionService,
    private val mediaService: AiMediaGenerationService,
    private val webSearchSettingsStore: WebSearchSettingsStore,
    private val userMaskStore: UserMaskStore,
    private val generationTracker: CompanionGenerationTracker,
    private val genUiRuntimeAssets: com.mozhi.reader.ai.genui.runtime.GenUiRuntimeAssets,
    private val acpRepository: AcpRepository,
    private val acpReaderRunner: AcpReaderRunner,
    private val aiProviders: AiProviderRepository,
    @ApplicationScope private val applicationScope: CoroutineScope
) : ViewModel() {

    /**
     * 互动回答会话：本聊天页内所有消息的界面程序共用一个引擎（离开页面即释放）。
     * 状态按消息身份落库；动作交给页面，经白名单与参数校验后执行。
     */
    val genUi = com.mozhi.reader.ai.genui.runtime.GenUiSession(
        scope = viewModelScope,
        runtimeScript = { genUiRuntimeAssets.runtimeScript() },
        callbacks = object : com.mozhi.reader.ai.genui.runtime.GenUiSession.Callbacks {
            override fun onAction(messageKey: String, action: com.mozhi.reader.ai.genui.GenUiAction) {
                eventChannel.trySend(CompanionChatEvent.GenUi(messageKey, action))
            }

            override suspend fun persistState(messageKey: String, state: kotlinx.serialization.json.JsonObject) {
                val message = session.value.messages.firstOrNull { (it.clientRoundId ?: it.id.toString()) == messageKey }
                    ?.takeIf { it.role == "assistant" } ?: return
                withContext(Dispatchers.IO) { chatRepository.updateMessageUiState(message.id, state.toString()) }
            }
        }
    )

    val genUiSettings = settingsRepository.companionGenUi
        .stateIn(viewModelScope, SharingStarted.Eagerly, com.mozhi.reader.core.datastore.CompanionGenUiSettings())

    /** 悬浮球开关；读到值之前为 null，界面先不画球，关掉的用户进书时不会闪一下。 */
    val orbVisible: StateFlow<Boolean?> = settingsRepository.companionOrbVisible
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private var genUiBookData: kotlinx.serialization.json.JsonObject? = null
    private var genUiDarkPaper = false
    private val genUiQuoteCache = HashMap<String, LocatedCompanionCitation?>()

    /** 纸色明暗由页面告知（程序里 `app.theme.dark` 用）。 */
    fun setGenUiDarkPaper(dark: Boolean) {
        if (genUiDarkPaper == dark && genUiBookData != null) return
        genUiDarkPaper = dark
        publishGenUiAppData()
    }

    private fun publishGenUiAppData() {
        genUi.setAppData(kotlinx.serialization.json.buildJsonObject {
            genUiBookData?.let { put("book", it) }
            uiState.value.activePersona?.name?.let { name ->
                put("persona", kotlinx.serialization.json.buildJsonObject { put("name", kotlinx.serialization.json.JsonPrimitive(name)) })
            }
            put("theme", kotlinx.serialization.json.buildJsonObject { put("dark", kotlinx.serialization.json.JsonPrimitive(genUiDarkPaper)) })
        })
    }

    /** `app.book`：只到「已读」粒度（当前章、进度），不含任何正文。 */
    private suspend fun refreshGenUiBookData(book: Long) {
        val entity = libraryRepository.getBook(book) ?: return
        val current = libraryRepository.getChapter(book, entity.lastReadChapterIndex)
        val total = entity.totalChapters.coerceAtLeast(1)
        genUiBookData = kotlinx.serialization.json.buildJsonObject {
            put("title", kotlinx.serialization.json.JsonPrimitive(entity.title))
            put("chapter", kotlinx.serialization.json.JsonPrimitive(entity.lastReadChapterIndex + 1))
            current?.title?.let { put("chapterTitle", kotlinx.serialization.json.JsonPrimitive(it)) }
            put("totalChapters", kotlinx.serialization.json.JsonPrimitive(entity.totalChapters))
            put("progress", kotlinx.serialization.json.JsonPrimitive(((entity.lastReadChapterIndex + 1) * 100 / total).coerceIn(0, 100)))
        }
        publishGenUiAppData()
    }

    /**
     * 互动界面里的 `<Quote>`：在已读范围内核对引文，找得到才以原文卡显示并可跳转。
     * 结果按「章 + 引文」缓存，同一张卡重组不会重复扫描正文。
     */
    suspend fun verifyGenUiQuote(chapterNumber: Int?, quote: String): LocatedCompanionCitation? {
        val clean = quote.trim()
        if (clean.length < 2) return null
        val cacheKey = "${chapterNumber ?: 0}\u0000$clean"
        if (genUiQuoteCache.containsKey(cacheKey)) return genUiQuoteCache[cacheKey]
        val located = try {
            withContext(Dispatchers.IO) {
                val currentBookId = bookId.value ?: return@withContext null
                val book = libraryRepository.getBook(currentBookId) ?: return@withContext null
                val scope = ReadingScopeResolver.forLiveReader(settingsRepository.companionSpoilerProtectionEnabled.first(), book)
                val chapters = libraryRepository.getChapters(currentBookId).filter { scope.allowsChapter(it.chapterIndex) }
                val requested = chapterNumber?.minus(1)
                val ordered = chapters.partition { it.chapterIndex == requested }.let { (first, rest) -> first + rest }
                var scanned = 0
                val quoteChapters = buildList {
                    ordered.forEach { chapter ->
                        if (chapter.chapterIndex != requested && scanned >= MAX_LOCATE_CHARS) return@forEach
                        val readable = scope.readableText(chapter.chapterIndex, libraryRepository.readChapterText(currentBookId, chapter))
                        scanned += readable.length
                        add(QuoteChapter(chapter.chapterIndex, readable))
                    }
                }
                CompanionCitationVerifier.locate(listOf(CompanionCitation(chapterNumber, clean)), quoteChapters, scope).firstOrNull()
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            null
        }
        genUiQuoteCache[cacheKey] = located
        return located
    }

    /** 最近几条带互动的回复里用户改过的状态（发消息时附给模型，不显示）。 */
    private fun genUiContextJson(scope: ReadingScope): String? {
        if (!genUiSettings.value.enabled) return null
        val keys = ReadingTurnHistory.filter(session.value.messages, scope)
            .filter { it.role == "assistant" && com.mozhi.reader.ai.genui.GenUiDocument.mightContainDil(it.content) }
            .map { it.clientRoundId ?: it.id.toString() }
        return genUi.digest(keys)?.let(com.mozhi.reader.ai.genui.GenUiStateDigest::encodeContext)
    }

    internal fun updateComposerDraft(book: Long, personaId: Long?, conversation: Long?, text: String) {
        val s = session.value
        if (s.bookId == book && s.personaId == personaId && s.conversationId == conversation)
            session.value = s.copy(composerDraft = s.composerDraft.edit(personaId, text))
    }

    internal fun editAttachments(book: Long, personaId: Long?, conversation: Long?,
        edit: (List<PendingAttachment>) -> List<PendingAttachment>) {
        val s = session.value
        if (s.bookId != book || s.personaId != personaId || s.conversationId != conversation) return
        session.value = s.copy(composerDraft = s.composerDraft.copy(attachments = edit(s.composerDraft.attachments)
            .distinctBy { it.uri }))
    }

    internal fun sendComposer(book: Long, personaId: Long?, conversation: Long?, sceneQuote: String) {
        val s = session.value
        if (s.bookId != book || s.personaId != personaId || s.conversationId != conversation) return
        val draft = s.composerDraft
        sendWithRequiredTools(draft.text, sceneQuote, emptySet(), draft.attachments, draft)
    }

    private val bookId = MutableStateFlow<Long?>(null)
    private val session = MutableStateFlow(SessionState())
    private val acpLoaded = MutableStateFlow(false)
    private val acpSelecting = MutableStateFlow(false)
    internal data class BookEngine(
        val profileId: String? = null, val profiles: List<AcpAgentProfile> = emptyList(),
        val ready: Boolean = false, val changing: Boolean = false,
        val book: Long? = null, val lookupRoute: AcpBookLookupGrant? = null, val lookupAllowed: Boolean = false,
        val configRoute: AcpBookRouteKey? = null, val followsGlobal: Boolean = false,
        val connectionNames: Map<String,String> = emptyMap(),
        val apiModelId: Long? = null, val apiModels: Map<Long,String> = emptyMap(),
        val globalSourceName: String? = null,
        val savedConfigSummary: String = "",
        val hasBookOnlyConfig: Boolean = false
    ) {
        val selected: AcpAgentProfile? get() = profiles.find { it.id == profileId }
        val available: Boolean get() = if (apiModelId != null) apiModelId in apiModels else
            profileId == null || (selected != null && configRoute != null)
    }
    private val apiChoices = combine(aiProviders.observeModels(), aiProviders.observeProviders(), aiProviders.observeAssignments()) { models, providers, assignments ->
        val byId = providers.associateBy { it.id }
        val choices = models.filter { it.type == AiModelType.CHAT }.mapNotNull { model ->
            byId[model.providerId]?.takeIf { ProviderProtocolPolicy.isSupported(it, model) }?.let {
                model.id to "${model.modelName} · ${it.name}"
            }
        }.toMap(LinkedHashMap())
        choices to assignments.firstOrNull { it.role == ModelRole.CHAT }?.modelId?.let { choices[it] }
    }
    internal val bookEngine = combine(bookId, acpRepository.state, acpLoaded, acpSelecting, apiChoices) { id, saved, loaded, selecting, api ->
        val route = id?.let(saved::lookupRoute)
        val configRoute = id?.let(saved::bookRouteKey)
        val onLabel = acpReaderRunner.message(R.string.acp_switch_on)
        val offLabel = acpReaderRunner.message(R.string.acp_switch_off)
        BookEngine(id?.let { saved.bookProfile(it) }, saved.profiles, loaded, selecting,
            id, route, route != null && saved.bookLookupGrants[id] == route, configRoute,
            id != null && saved.bookFollowsGlobal(id),
            saved.connections.associate { it.id to it.name }, id?.let { saved.bookApiModels[it] }, api.first,
            saved.globalBook?.let { global ->
                saved.profiles.firstOrNull { it.id == global.profileId && saved.routeKey(it.id) == global }?.let { profile ->
                    if (saved.profiles.count { it.name == profile.name } == 1) profile.name
                    else listOfNotNull(profile.name, saved.connections.firstOrNull { it.id == profile.connectionId }?.name).joinToString(" · ")
                } ?: acpReaderRunner.message(R.string.ai_routing_invalid)
            } ?: api.second,
            savedConfigSummary = if (id != null && configRoute != null) {
                saved.effectiveBookOverrides(id, configRoute).savedSummary(onLabel, offLabel)
            } else "",
            hasBookOnlyConfig = id != null && configRoute != null && saved.hasBookOnlyConfig(id, configRoute)
        )
    }.stateIn(viewModelScope, SharingStarted.Eagerly, BookEngine())
    internal val bookLookupStatus = acpReaderRunner.lookupStatus
    val acpReaderPermission = acpReaderRunner.permission
    val bookAcpConfig = acpReaderRunner.bookConfig

    fun openBookAcpConfig() {
        val book = bookId.value ?: return
        viewModelScope.launch { acpReaderRunner.loadBookConfig(book) }
    }

    fun resetBookAcpConfig() {
        val book = bookId.value ?: return
        viewModelScope.launch { acpReaderRunner.resetBookConfig(book) }
    }

    fun setBookAcpConfigOnly(bookOnly: Boolean) {
        val book = bookId.value ?: return
        viewModelScope.launch { acpReaderRunner.setBookConfigOnly(book, bookOnly) }
    }

    fun updateBookAcpConfig(option: AcpConfigOption, value: String) {
        val book = bookId.value ?: return
        viewModelScope.launch { acpReaderRunner.updateBookConfig(book, option, value) }
    }
    fun respondAcpReaderPermission(request: AcpReaderPermission, outcome: AcpPermissionOutcome) =
        acpReaderRunner.respond(request, outcome)
    fun selectBookEngine(profileId: String?, apiModelId: Long? = null) {
        val book = bookId.value ?: return
        val current = session.value
        if (current.isStreaming || current.pendingPost != null || current.stoppedReply != null ||
            !acpLoaded.value || !acpSelecting.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                if (apiModelId != null) agentLoop.pinnedBookApiIdentity(apiModelId)
                acpRepository.setBookCompanionProfile(book, profileId, apiModelId)
                acpReaderRunner.invalidate(book)
                if (bookId.value == book) session.value = session.value.copy(error = null, suggestions = emptyList())
                suggestionJob?.cancel()
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { eventChannel.trySend(CompanionChatEvent.Message(acpReaderRunner.message(R.string.acp_error))) }
            finally { acpSelecting.value = false }
        }
    }

    internal fun setBookLookup(engine: BookEngine, allow: Boolean) {
        val book = engine.book ?: return
        val route = engine.lookupRoute ?: return
        val current = session.value
        if (bookId.value != book || current.bookId != book || current.isStreaming || current.pendingPost != null ||
            current.stoppedReply != null || !acpLoaded.value || !acpSelecting.compareAndSet(false, true)) return
        viewModelScope.launch {
            try {
                if (bookId.value != book) return@launch
                acpRepository.setBookLookup(book, route, allow)
                acpReaderRunner.invalidate(book)
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { eventChannel.trySend(CompanionChatEvent.Message(acpReaderRunner.message(R.string.acp_book_route_changed))) }
            finally { acpSelecting.value = false }
        }
    }

    private data class TurnEngine(val profileId: String?, val profileRevision: Long = 0, val connectionRevision: Long = 0,
        val lookup: AcpBookLookupGrant? = null, val apiModelId: Long? = null, val apiIdentity: String? = null)
    private suspend fun currentBookEngine(book: Long): TurnEngine {
        val saved = acpRepository.load()
        saved.bookApiModels[book]?.let { modelId ->
            return TurnEngine(null, apiModelId = modelId, apiIdentity = agentLoop.pinnedBookApiIdentity(modelId))
        }
        val id = saved.bookProfile(book) ?: return TurnEngine(null)
        if (saved.bookRouteKey(book) == null) throw IllegalStateException(acpReaderRunner.message(R.string.acp_task_reselect))
        val profile = saved.profiles.find { it.id == id }
            ?: throw IllegalStateException(acpReaderRunner.message(R.string.acp_book_profile_unavailable))
        val connection = saved.connections.find { it.id == profile.connectionId }
            ?: throw IllegalStateException(acpReaderRunner.message(R.string.acp_book_profile_unavailable))
        return TurnEngine(id, profile.routeRevision, connection.routeRevision,
            saved.lookupRoute(book)?.takeIf { it == saved.bookLookupGrants[book] })
    }
    private fun onConversationClosed() {
        val old = session.value
        old.conversationId?.let { id -> afterScopedTurn(old.bookId,id,closing=true) }
    }
    private var streamJob: Job? = null
    private var messagesJob: Job? = null
    private var conversationsJob: Job? = null
    private var suggestionJob: Job? = null
    private var generationJob: Job? = null
    private val nextLiveEntrySequence = AtomicLong(0L)
    private val eventChannel = Channel<CompanionChatEvent>(Channel.BUFFERED)
    val events = eventChannel.receiveAsFlow()

    /** Mutable buffers are exclusively owned by the Main event/frame reducer. */
    private val streaming = CompanionStreamingReducer()
    private val messageReconciler = CompanionMessageReconciler()

    private data class SessionState(
        val bookId: Long? = null,
        val personaId: Long? = null,
        val composerDraft: CompanionComposerDraft = CompanionComposerDraft(personaId),
        val pendingPost: Any? = null,
        val stoppedReply: StoppedCompanionReply? = null,
        val isSavingStoppedReply: Boolean = false,
        val conversationId: Long? = null,
        val isLoadingMessages: Boolean = true,
        val conversations: List<ConversationEntity> = emptyList(),
        val messages: List<MessageEntity> = emptyList(),
        val liveEntryId: String = "live-initial",
        val locatedCitations: Map<Long, List<LocatedCompanionCitation>> = emptyMap(),
        val streamingText: String? = null,
        val streamingReasoning: String? = null,
        val isStreaming: Boolean = false,
        val toolStatus: String? = null,
        val executionSteps: List<AgentExecutionStep> = emptyList(),
        val suggestions: List<String> = emptyList(),
        val voiceClips: Map<String, VoiceClipState> = emptyMap(),
        val error: String? = null
    )

    private val activePersona = combine(
        personaRepository.observePersonas(),
        settingsRepository.activePersonaId
    ) { personas, storedId ->
        personas to (personas.find { it.id == storedId } ?: personas.firstOrNull())
    }

    private val embeddingProgress = bookId
        .filterNotNull()
        .flatMapLatest(embeddingProgressTracker::observeBook)

    /**
     * 独立全屏聊天页用：书名 + 当前进度章节题（作为 sceneQuote）。
     *
     * 常驻而非按订阅启停：只有聊天页订阅它，若每次进页才开始观察，章节题总是晚半拍到达，
     * 列表顶部的场景分隔与顶栏书名就会在页面落定后再变一次。阅读页绑定书籍后它就热着，
     * 从侧栏/悬浮球推进聊天页时首帧即完整。
     */
    val chatContext = bookId
        .filterNotNull()
        .flatMapLatest { id ->
            combine(
                libraryRepository.observeBook(id),
                libraryRepository.observeChapters(id)
            ) { book, chapters ->
                val chapterTitle = book?.lastReadChapterIndex
                    ?.let { chapters.getOrNull(it)?.title }
                    .orEmpty()
                CompanionChatContext(
                    bookTitle = book?.title.orEmpty(),
                    sceneQuote = chapterTitle.ifBlank { book?.title.orEmpty() }
                )
            }
        }
        .stateIn(
            scope = viewModelScope,
            started = SharingStarted.Eagerly,
            initialValue = CompanionChatContext()
        )

    /** 界面用得到的开关：多气泡决定气泡怎么拆，语音决定语音气泡要不要合成。 */
    private data class CompanionToggles(
        val multiBubble: Boolean,
        val autonomy: CompanionAutonomySettings
    )

    private val toggles = combine(
        settingsRepository.companionMultiBubbleEnabled,
        settingsRepository.companionAutonomySettings
    ) { multiBubble, autonomy -> CompanionToggles(multiBubble, autonomy) }

    val uiState = combine(
        activePersona,
        session,
        embeddingProgress,
        settingsRepository.companionSpoilerProtectionEnabled,
        settingsRepository.settings,
        toggles
    ) { values ->
        @Suppress("UNCHECKED_CAST")
        val (personas, active) = values[0] as Pair<List<PersonaEntity>, PersonaEntity?>
        val session = values[1] as SessionState
        val embedding = values[2] as BookEmbeddingProgress?
        val spoilerProtectionEnabled = values[3] as Boolean
        val readerSettings = values[4] as ReaderSettings
        val toggles = values[5] as CompanionToggles
        val appearance = active?.chatAppearance() ?: PersonaChatAppearance.DEFAULT
        CompanionChatUiState(
            personas = personas,
            activePersona = active,
            conversationId = session.conversationId,
            isLoadingMessages = session.isLoadingMessages ||
                !companionSessionMatches(bookId.value, session.bookId, active?.id, session.personaId),
            conversations = session.conversations,
            messages = session.messages,
            composerDraft = session.composerDraft.visibleTo(active?.id),
            pendingAttachments = session.composerDraft.attachments.takeIf {
                companionSessionMatches(bookId.value, session.bookId, active?.id, session.personaId)
            }.orEmpty(),
            preparingMessage = session.pendingPost != null,
            stoppedReply = session.stoppedReply,
            isSavingStoppedReply = session.isSavingStoppedReply,
            liveEntryId = session.liveEntryId,
            locatedCitations = session.locatedCitations,
            streamingText = session.streamingText,
            streamingReasoning = session.streamingReasoning,
            isStreaming = session.isStreaming,
            toolStatus = session.toolStatus,
            executionSteps = session.executionSteps,
            embeddingProgress = embedding,
            spoilerProtectionEnabled = spoilerProtectionEnabled,
            suggestions = session.suggestions,
            appearance = appearance,
            backgroundImagePath = readerSettings.imageLibrary
                .firstOrNull { it.id == appearance.backgroundImageId }
                ?.filePath,
            fontLibrary = readerSettings.fontLibrary,
            multiBubbleEnabled = toggles.multiBubble,
            // 角色没绑音色就等于没有这项能力，界面也不该显示语音入口。
            voiceRepliesEnabled = toggles.autonomy.voiceRepliesEnabled &&
                active?.voiceId?.isNotBlank() == true,
            voiceClips = session.voiceClips,
            error = session.error
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = CompanionChatUiState()
    )

    init {
        viewModelScope.launch {
            try { acpRepository.load(); acpLoaded.value = true }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { eventChannel.trySend(CompanionChatEvent.Message(acpReaderRunner.message(R.string.acp_book_settings_unavailable))) }
        }
        // （书, 角色）变化 → 挂到最近会话，同时持续观察该组合的全部历史；用户可随时
        // 新建、切换或删除，不再把一整本书锁死为单一会话。
        viewModelScope.launch {
            combine(bookId, activePersona) { book, (_, active) -> book to active?.id }
                .distinctUntilChanged()
                .collectLatest { (book, personaId) ->
                    onConversationClosed()
                    streamJob?.cancel()
                    messagesJob?.cancel()
                    generationJob?.cancel()
                    conversationsJob?.cancel()
                    suggestionJob?.cancel()
                    messageReconciler.clear()
                    session.value = SessionState(bookId = book, personaId = personaId)
                    if (book != null && personaId != null) {
                        val existing = chatRepository.findLatestConversation(
                            bookId = book,
                            personaId = personaId,
                            type = CONVERSATION_TYPE
                        )
                        messageReconciler.clear(existing?.id)
                        session.value = session.value.copy(
                            conversationId = existing?.id,
                            isLoadingMessages = existing != null
                        )
                        existing?.id?.let {
                            observeMessages(it)
                            observeGeneration(it)
                        }
                        observeConversations(book, personaId)
                    } else {
                        session.value = SessionState(bookId = book, personaId = personaId, isLoadingMessages = book == null)
                    }
                }
        }
    }

    fun bind(bookId: Long) {
        val changed = this.bookId.value != bookId
        if (changed) genUiQuoteCache.clear()
        this.bookId.value = bookId
        // 历史消息里的互动界面一打开就要用到 app.book
        if (changed || genUiBookData == null) viewModelScope.launch { refreshGenUiBookData(bookId) }
    }

    /** 切换伴读角色：写 DataStore，与伴读页共用同一份选择。 */
    fun selectPersona(personaId: Long) {
        if (session.value.stoppedReply != null || session.value.pendingPost != null) return
        viewModelScope.launch { settingsRepository.setActivePersonaId(personaId) }
    }

    fun setSpoilerProtectionEnabled(value: Boolean) {
        viewModelScope.launch { settingsRepository.setCompanionSpoilerProtectionEnabled(value) }
    }

    fun setMultiBubbleEnabled(value: Boolean) {
        viewModelScope.launch { settingsRepository.setCompanionMultiBubbleEnabled(value) }
    }

    /**
     * 手动朗读某条气泡：AI 自主发语音之外的兜底入口。用当前角色绑定的音色合成，
     * 命中缓存就直接播（同文本同音色永不重复计费）。
     */
    fun speak(text: String, onReady: (String) -> Unit) {
        val book = bookId.value ?: return
        val clean = text.trim().take(MAX_SPEAK_CHARS)
        if (clean.isEmpty()) return
        val persona = uiState.value.activePersona
        viewModelScope.launch {
            runCatching {
                mediaService.synthesizeSpeech(
                    bookId = book,
                    text = clean,
                    voiceId = persona?.voiceId?.takeIf(String::isNotBlank),
                    emotion = persona?.voiceEmotion?.takeIf(String::isNotBlank)
                )
            }.onSuccess { onReady(it.path) }
                .onFailure { error ->
                    eventChannel.send(
                        CompanionChatEvent.Message(error.userMessage())
                    )
                }
        }
    }

    /** 历史语音先只查缓存；自主语音开启时才允许后台补合成。 */
    fun prepareVoiceClip(key: String, text: String) {
        if (session.value.voiceClips.containsKey(key)) return
        loadVoiceClip(key, text, allowGenerate = uiState.value.voiceRepliesEnabled)
    }

    /** 用户点“重新合成”属于显式操作，不受自主语音开关约束。 */
    fun regenerateVoiceClip(key: String, text: String) {
        loadVoiceClip(key, text, allowGenerate = true)
    }

    private fun loadVoiceClip(key: String, text: String, allowGenerate: Boolean) {
        val book = bookId.value ?: return
        val persona = uiState.value.activePersona ?: return
        if (persona.voiceId.isBlank()) {
            session.value = session.value.copy(
                voiceClips = session.value.voiceClips + (key to VoiceClipState(failed = true))
            )
            return
        }
        session.value = session.value.copy(
            voiceClips = session.value.voiceClips + (key to VoiceClipState(loading = true))
        )
        viewModelScope.launch {
            val cached = runCatching {
                mediaService.peekCachedSpeech(
                    bookId = book,
                    text = text,
                    voiceId = persona.voiceId,
                    emotion = persona.voiceEmotion.takeIf(String::isNotBlank)
                )
            }.getOrNull()
            val generated = if (cached == null && allowGenerate) {
                runCatching {
                    mediaService.synthesizeSpeech(
                        bookId = book,
                        text = text,
                        voiceId = persona.voiceId,
                        emotion = persona.voiceEmotion.takeIf(String::isNotBlank)
                    )
                }
            } else {
                null
            }
            val resolved = cached ?: generated?.getOrNull()
            session.value = session.value.copy(
                voiceClips = session.value.voiceClips + (
                    key to when {
                        resolved != null -> VoiceClipState(path = resolved.path)
                        generated?.isFailure == true -> VoiceClipState(failed = true)
                        else -> VoiceClipState(missing = true)
                    }
                )
            )
        }
    }

    /**
     * 用户显式要一张插图。走 requiredTools 强制注册 generate_image——
     * 这是用户点的按钮，不受「自主生图」开关约束（那个管的是 AI 自己决定的调用）。
     */
    fun requestIllustration(sceneQuote: String) {
        sendWithRequiredTools(
            text = ILLUSTRATION_PROMPT,
            sceneQuote = sceneQuote,
            requiredTools = ILLUSTRATION_TOOLS,
            clientRoundId = ILLUSTRATION_ROUND_PREFIX + java.util.UUID.randomUUID()
        )
    }

    fun retryEmbedding() {
        val book = bookId.value ?: return
        // 语义搜索为可选增强，须在本书共读页确认后开启；聊天页仅重试已启用的索引任务。
        if (uiState.value.embeddingProgress?.stage == EmbeddingIndexStage.DISABLED) return
        viewModelScope.launch {
            embeddingProgressTracker.retry(book)
        }
    }

    fun newConversation() {
        val book = bookId.value ?: return
        val persona = uiState.value.activePersona ?: return
        if (session.value.isStreaming || session.value.pendingPost != null || session.value.stoppedReply != null) return
        viewModelScope.launch {
            runCatching {
                onConversationClosed()
                createConversation(book, persona)
            }.onFailure { error ->
                session.value = session.value.copy(error = error.userMessage())
            }
        }
    }

    fun selectConversation(conversationId: Long) {
        if (conversationId == session.value.conversationId || session.value.pendingPost != null || session.value.isStreaming || session.value.stoppedReply != null) return
        if (session.value.conversations.none { it.id == conversationId }) return
        onConversationClosed()
        activateConversation(conversationId)
    }

    fun renameConversation(conversationId: Long, title: String) {
        if (session.value.isStreaming || session.value.stoppedReply != null) return
        viewModelScope.launch {
            runCatching { chatRepository.renameConversation(conversationId, title) }
                .onFailure { error ->
                    session.value = session.value.copy(error = error.userMessage())
                }
        }
    }

    fun deleteConversation(conversationId: Long) {
        if (session.value.isStreaming || session.value.stoppedReply != null) return
        viewModelScope.launch {
            runCatching { chatRepository.deleteConversation(conversationId) }
                .onSuccess {
                    if (session.value.conversationId == conversationId) {
                        val fallback = session.value.conversations.firstOrNull {
                            it.id != conversationId
                        }?.id
                        if (fallback == null) {
                            messagesJob?.cancel()
                            messageReconciler.clear()
                            session.value = session.value.copy(
                                conversationId = null,
                                isLoadingMessages = false,
                                messages = emptyList(),
                                executionSteps = emptyList()
                            )
                        } else {
                            activateConversation(fallback)
                        }
                    }
                }
                .onFailure { error ->
                    session.value = session.value.copy(error = error.userMessage())
                }
        }
    }

    private suspend fun <T> removingMessages(rows: List<MessageEntity>, mutation: suspend () -> T): T {
        val conversationId = session.value.conversationId
        val ids = rows.mapTo(hashSetOf()) { it.id }
        messageReconciler.forget(ids)
        val removesLiveRound = rows.any { it.clientRoundId == session.value.liveEntryId }
        session.value = session.value.copy(
            messages = session.value.messages.filterNot { it.id in ids },
            // Removed persisted tool rows must not reappear through the leftover live pipeline.
            executionSteps = if (removesLiveRound) emptyList() else session.value.executionSteps,
            streamingText = if (removesLiveRound) null else session.value.streamingText,
            streamingReasoning = if (removesLiveRound) null else session.value.streamingReasoning,
            toolStatus = if (removesLiveRound) null else session.value.toolStatus
        )
        try {
            return withContext(Dispatchers.IO) { mutation() }
        } catch (error: Throwable) {
            if (session.value.conversationId == conversationId) {
                messageReconciler.restore(rows)
                session.value = session.value.copy(
                    messages = (session.value.messages + rows).distinctBy { it.id }.sortedBy { it.id })
            }
            throw error
        }
    }

    fun editMessage(messageId: Long, content: String, sceneQuote: String) {
        if (session.value.isStreaming || session.value.stoppedReply != null) return
        val book = bookId.value ?: return
        val persona = uiState.value.activePersona ?: return
        viewModelScope.launch {
            val target = session.value.messages.firstOrNull { it.id == messageId } ?: return@launch
            val removed = if (target.role == "user") session.value.messages.filter { it.id > messageId } else emptyList()
            runCatching { removingMessages(removed) { chatRepository.editMessage(messageId, content) } }
                .onSuccess { result ->
                    if (result.shouldRegenerate && result.conversationId == session.value.conversationId) {
                        stream(book, persona, result.conversationId, sceneQuote, content.trim())
                    }
                }
                .onFailure { error ->
                    if (session.value.conversationId == target.conversationId) {
                        session.value = session.value.copy(error = error.userMessage())
                    }
                }
        }
    }

    fun deleteMessage(messageId: Long) {
        if (session.value.isStreaming || session.value.stoppedReply != null) return
        viewModelScope.launch {
            val messages = session.value.messages
            val target = messages.firstOrNull { it.id == messageId } ?: return@launch
            val nextUser = messages.firstOrNull { it.id > messageId && it.role == "user" }?.id ?: Long.MAX_VALUE
            val removed = messages.filter {
                if (target.role == "user") it.id >= messageId && it.id < nextUser else it.id == messageId
            }
            runCatching { removingMessages(removed) { chatRepository.deleteMessage(messageId) } }
                .onFailure { error ->
                    if (session.value.conversationId == target.conversationId) {
                        session.value = session.value.copy(error = error.userMessage())
                    }
                }
        }
    }

    fun reroll(messageId: Long, sceneQuote: String) {
        if (session.value.isStreaming || session.value.stoppedReply != null) return
        val book = bookId.value ?: return
        val persona = uiState.value.activePersona ?: return
        viewModelScope.launch {
            val precedingUser = session.value.messages.lastOrNull { it.id < messageId && it.role == "user" }
                ?: return@launch
            val removed = session.value.messages.filter { it.id > precedingUser.id }
            runCatching { removingMessages(removed) { chatRepository.prepareReroll(messageId) } }
                .onSuccess { conversationId ->
                    if (session.value.conversationId == conversationId) stream(book, persona, conversationId, sceneQuote, memoryQuery = null)
                }
                .onFailure { error ->
                    if (session.value.conversationId == precedingUser.conversationId) {
                        session.value = session.value.copy(error = error.userMessage())
                    }
                }
        }
    }

    fun branchFrom(messageId: Long) {
        val currentConversation = session.value.conversationId ?: return
        if (session.value.isStreaming || session.value.stoppedReply != null) return
        viewModelScope.launch {
            runCatching {
                chatRepository.branchConversation(currentConversation, messageId)
            }.onSuccess { activateConversation(it) }
                .onFailure { error ->
                    session.value = session.value.copy(error = error.userMessage())
                }
        }
    }

    /** [sceneQuote] 为当前阅读位置附近的原文/章节题，作为场景与世界书触发材料。 */
    fun send(
        text: String,
        sceneQuote: String,
        attachments: List<PendingAttachment> = emptyList()
    ) {
        sendWithRequiredTools(text, sceneQuote, emptySet(), attachments)
    }

    fun generatePlotSummary(sceneQuote: String) {
        sendWithRequiredTools(
            text = PlotSummaryRequest.MESSAGE,
            sceneQuote = sceneQuote,
            requiredTools = PlotSummaryRequest.tools
        )
    }

    private fun sendWithRequiredTools(
        text: String,
        sceneQuote: String,
        requiredTools: Set<String>,
        attachments: List<PendingAttachment> = emptyList(),
        composer: CompanionComposerDraft? = null,
        clientRoundId: String? = null
    ) {
        val trimmed = text.trim()
        val current = session.value
        if ((trimmed.isEmpty() && attachments.isEmpty()) || acpSelecting.value || current.pendingPost != null ||
            current.isLoadingMessages || current.isStreaming || current.stoppedReply != null) return
        val book = bookId.value ?: return
        val persona = uiState.value.activePersona ?: return
        if (com.mozhi.reader.BuildConfig.BUILD_TYPE != "release" && trimmed == GENUI_DEMO_COMMAND) {
            insertGenUiDemo(book, persona)
            if (composer != null) session.value = current.copy(composerDraft = current.composerDraft.afterSaved(composer))
            return
        }
        if (!companionSessionMatches(book, current.bookId, persona.id, current.personaId)) return
        val post = Any()
        session.value = current.copy(pendingPost = post)
        viewModelScope.launch {
            val prepared = mutableListOf<MessageAttachment>()
            var destination = current.conversationId
            var committed = false
            fun ownsPost() = session.value.pendingPost === post && bookId.value == book && session.value.personaId == persona.id
            try {
                val selectedEngine = currentBookEngine(book)
                val profileId = selectedEngine.profileId
                if (profileId != null && acpRepository.state.value.profiles.none { it.id == profileId })
                    throw IllegalStateException(acpReaderRunner.message(R.string.acp_book_profile_unavailable))
                val conversationId = destination ?: createConversation(book, persona, post)
                destination = conversationId
                for (pending in attachments) {
                    check(ownsPost())
                    val file = if (pending.isImage) attachmentStore.saveImage(conversationId, pending.uri)
                        else attachmentStore.saveTextFile(conversationId, pending.uri, pending.name)
                    prepared += file ?: throw attachmentStore.unreadable(pending.name, pending.isImage)
                }
                val bookEntity = libraryRepository.getBook(book) ?: error("未找到当前书籍")
                val readingScope = ReadingScopeResolver.forLiveReader(
                    profileId != null || PlotSummaryRequest.matches(trimmed) || "save_plot_summary" in requiredTools ||
                        settingsRepository.companionSpoilerProtectionEnabled.first(),
                    bookEntity
                )
                val maskId = userMaskStore.activeMask()?.id ?: 0L
                val interaction = genUiContextJson(readingScope)
                if (!ownsPost() || session.value.conversationId != conversationId) return@launch
                // Complete this single local write or leave the draft alone; a cancelled UI must not
                // delete files after Room has already committed their paths.
                withContext(kotlinx.coroutines.NonCancellable) {
                    chatRepository.appendUserMessage(
                        conversationId = conversationId,
                        content = trimmed.ifEmpty { "（发来附件）" },
                        attachmentsJson = MessageAttachment.encode(prepared),
                        maskId = maskId,
                        sourceScopeChapterIndex = readingScope.maxChapterIndex,
                        sourceScopeCharOffset = readingScope.maxCharOffset,
                        clientRoundId = clientRoundId,
                        uiContextJson = interaction
                    )
                    committed = true
                }
                if (!ownsPost()) return@launch
                if (composer != null) session.value = session.value.copy(composerDraft = session.value.composerDraft.afterSaved(composer))
                stream(
                    book = book,
                    persona = persona,
                    conversationId = conversationId,
                    sceneQuote = sceneQuote,
                    memoryQuery = trimmed,
                    requiredTools = requiredTools,
                    sentScope = readingScope,
                    engineChoice = selectedEngine
                )
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                if (ownsPost()) {
                    if (committed) session.value = session.value.copy(error = error.userMessage())
                    else eventChannel.trySend(CompanionChatEvent.Message(error.userMessage()))
                }
            } finally {
                if (session.value.pendingPost === post) session.value = session.value.copy(pendingPost = null)
                val id = destination
                if (!committed && id != null && prepared.isNotEmpty()) withContext(kotlinx.coroutines.NonCancellable) {
                    attachmentStore.discardPrepared(id, prepared)
                }
            }
        }
    }

    /** Cancels the stream and keeps whatever arrived as a persisted partial reply. */
    fun stop() {
        if (session.value.stoppedReply != null) return
        val conversationId = session.value.conversationId ?: return
        val draft = StoppedCompanionReply(conversationId, session.value.liveEntryId, streaming.text, streaming.reasoning)
        val cancelledJob = streamJob
        cancelledJob?.cancel()
        streamJob = null
        generationTracker.cancel(conversationId)
        streaming.clear()
        val hasPartial = draft.text.isNotBlank() || draft.reasoning.isNotBlank()
        session.value = session.value.copy(
            isStreaming = false,
            stoppedReply = draft.takeIf { hasPartial },
            streamingText = draft.text.takeIf(String::isNotBlank),
            streamingReasoning = draft.reasoning.takeIf(String::isNotBlank),
            toolStatus = null
        )
        if (hasPartial) saveStoppedReply(cancelledJob)
    }

    fun retryStoppedReply() { saveStoppedReply() }

    fun discardStoppedReply() {
        if (session.value.isSavingStoppedReply) return
        session.value = session.value.copy(stoppedReply = null, error = null)
    }

    private fun saveStoppedReply(cancelledJob: Job? = null) {
        val draft = session.value.stoppedReply ?: return
        if (session.value.isSavingStoppedReply) return
        session.value = session.value.copy(isSavingStoppedReply = true, error = null)
        applicationScope.launch(Dispatchers.Main.immediate) {
            try {
                cancelledJob?.cancelAndJoin()
                val saved = withContext(Dispatchers.IO) {
                    chatRepository.appendAssistantMessage(draft.conversationId, draft.text,
                        clientRoundId = draft.roundId, reasoningContent = draft.reasoning)
                } ?: error("没有可保存的回复")
                if (session.value.conversationId == draft.conversationId && session.value.stoppedReply == draft) {
                    check(messageReconciler.committed(saved)) { "该回复已被删除，无法恢复到当前会话" }
                    session.value = session.value.copy(
                        messages = (session.value.messages + saved).distinctBy { it.id }.sortedBy { it.id },
                        stoppedReply = null, isSavingStoppedReply = false,
                        streamingText = null, streamingReasoning = null, error = null)
                }
                afterScopedTurn(bookId.value,draft.conversationId)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                if (session.value.conversationId == draft.conversationId && session.value.stoppedReply == draft) {
                    // The immutable recovery draft, including reasoning, survives repeated failures.
                    session.value = session.value.copy(isSavingStoppedReply = false,
                        streamingText = null, streamingReasoning = null,
                        error = "停止的回复未能保存；残段已保留，可重试保存或明确舍弃。${error.message.orEmpty()}")
                }
            }
        }
    }

    /** A persisted user turn with no following assistant/tool turn can be resumed explicitly,
     * without appending another copy, replaying a half-complete tool, or widening the read scope. */
    fun resumeSavedMessage(messageId: Long, sceneQuote: String) {
        val current = session.value
        val book = bookId.value ?: return
        val persona = uiState.value.activePersona ?: return
        val conversation = current.conversationId ?: return
        if (!companionSessionMatches(book, current.bookId, persona.id, current.personaId) ||
            current.isLoadingMessages || current.isStreaming || current.pendingPost != null ||
            current.stoppedReply != null || current.error != null ||
            current.messages.unansweredUserMessageId(conversation) != messageId ||
            generationTracker.isActive(conversation)) return
        stream(book, persona, conversation, sceneQuote, memoryQuery = null)
    }

    fun retry(sceneQuote: String) {
        if (session.value.pendingPost != null) return
        if (session.value.stoppedReply != null) { retryStoppedReply(); return }
        val book = bookId.value ?: return
        val persona = uiState.value.activePersona ?: return
        val conversationId = session.value.conversationId ?: return
        if (session.value.isStreaming || session.value.stoppedReply != null) return
        session.value = session.value.copy(error = null)
        viewModelScope.launch {
            stream(book, persona, conversationId, sceneQuote, memoryQuery = null)
        }
    }

    /** 用户明确划掉建议条时调用；下轮 AI 回复后会重新生成。 */
    fun dismissSuggestions() {
        suggestionJob?.cancel()
        session.value = session.value.copy(suggestions = emptyList())
    }

    /**
     * AI 回合收尾后为用户拟建议回复。独立 job：不阻塞流式收尾，切会话/新发送
     * 时取消；生成失败静默丢弃（建议属于锦上添花，不值得打扰）。
     */
    private fun afterScopedTurn(book: Long?, conversation: Long, closing: Boolean = false,
        expectedAcp: AcpBookRouteKey? = null, requireApi: Boolean = false) {
        val saved = acpRepository.state.value
        val external = book?.let { saved.bookProfile(it) } != null
        val receiver = book?.let { saved.bookRouteKey(it) }
        val apiOnly = book?.let { saved.memoryRequiresApi(it, requireApi) } ?: requireApi
        if ((apiOnly && receiver != null) || (external && receiver == null) ||
            (expectedAcp != null && receiver != expectedAcp)) return
        applicationScope.launch(Dispatchers.IO) {
            if (receiver != null) {
                // A different/absent receiver is not background permission to send this chat to an API.
                if (agentLoop.selectedAcp(com.mozhi.reader.ai.client.AiTask.MEMORY) != receiver &&
                    agentLoop.selectedAcp(com.mozhi.reader.ai.client.AiTask.ROLLING) != receiver) return@launch
            }
            if (closing) memoryScheduler.onConversationClosed(conversation, receiver, apiOnly)
            else memoryScheduler.afterTurn(conversation, receiver, apiOnly)
        }
    }

    private fun refreshSuggestions(persona: PersonaEntity, conversationId: Long, guard: ReadingTurnGuard,
        receiver: com.mozhi.reader.core.acp.AcpBookRouteKey? = null, requireApi: Boolean = false) {
        suggestionJob?.cancel()
        suggestionJob = viewModelScope.launch {
            if (!settingsRepository.suggestionRepliesEnabled.first()) return@launch
            if (receiver != null && agentLoop.selectedAcp(com.mozhi.reader.ai.client.AiTask.SUGGEST) != receiver) return@launch
            val suggestions = runCatching {
                suggestionService.suggest(
                    personaName = persona.name,
                    bookTitle = chatContext.value.bookTitle,
                    history = chatRepository.getMessages(conversationId),
                    readingGuard = guard, expectedAcp = receiver, requireApi = requireApi
                )
            }.getOrDefault(emptyList())
            if (suggestions.isNotEmpty() &&
                session.value.conversationId == conversationId &&
                !session.value.isStreaming
            ) {
                if (runCatching { guard.validate() }.isSuccess) session.value = session.value.copy(suggestions = suggestions)
            }
        }
    }

    private suspend fun createConversation(book: Long, persona: PersonaEntity, post: Any? = null): Long {
        val conversationId = prepareCompanionContext {
            val conversationId = chatRepository.startConversation(
                bookId = book,
                title = AiChatRepository.NEW_CONVERSATION_TITLE,
                type = CONVERSATION_TYPE,
                // 落库的 system 只是快照；每轮真正生效的由 ContextBuilder 重建。
                systemPrompt = contextBuilder.build(
                    persona = persona,
                    bookId = book,
                    acpLocalContext = acpRepository.load().bookProfile(book) != null,
                    readingScope = libraryRepository.getBook(book)?.let { entity ->
                        ReadingScopeResolver.forLiveReader(
                            acpRepository.state.value.bookProfile(book) != null || settingsRepository.companionSpoilerProtectionEnabled.first(),
                            entity
                        )
                    } ?: error("未找到当前书籍")
                ),
                firstUserMessage = null,
                personaId = persona.id
            )
            if (persona.greeting.isNotBlank()) {
                chatRepository.appendAssistantMessage(conversationId, persona.greeting)
            }
            conversationId
        }
        if (session.value.personaId != persona.id || bookId.value != book ||
            post != null && session.value.pendingPost !== post) throw CancellationException("伴读会话已切换")
        activateConversation(conversationId, keepPendingPost = post != null)
        return conversationId
    }

    private fun activateConversation(conversationId: Long, keepPendingPost: Boolean = false) {
        streamJob?.cancel()
        suggestionJob?.cancel()
        streaming.clear()
        messageReconciler.clear(conversationId)
        session.value = session.value.copy(
            composerDraft = if (keepPendingPost) session.value.composerDraft else CompanionComposerDraft(session.value.personaId),
            pendingPost = if (keepPendingPost) session.value.pendingPost else null,
            conversationId = conversationId,
            isLoadingMessages = true,
            messages = emptyList(),
            locatedCitations = emptyMap(),
            liveEntryId = newLiveEntryId(conversationId),
            streamingText = null,
            streamingReasoning = null,
            // 上一次离开时这轮生成可能还在后台跑；接着显示等待态，也别让用户再发一条。
            isStreaming = generationTracker.isActive(conversationId),
            toolStatus = null,
            executionSteps = emptyList(),
            suggestions = emptyList(),
            error = null
        )
        observeMessages(conversationId)
        observeGeneration(conversationId)
    }

    /** 后台那轮跑完时把等待态收掉；本地正在流式时以本地状态为准，不受它干扰。 */
    private fun observeGeneration(conversationId: Long) {
        generationJob?.cancel()
        generationJob = viewModelScope.launch {
            generationTracker.observe(conversationId).collect { active ->
                if (!active && streamJob?.isActive != true) {
                    session.value = session.value.copy(isStreaming = false, toolStatus = null)
                } else if (active && streamJob?.isActive != true) {
                    session.value = session.value.copy(isStreaming = true)
                }
            }
        }
    }

    private fun observeConversations(book: Long, personaId: Long) {
        conversationsJob?.cancel()
        conversationsJob = viewModelScope.launch {
            chatRepository.observeConversations(book, personaId, CONVERSATION_TYPE)
                .collect { conversations ->
                    session.value = session.value.copy(conversations = conversations)
                }
        }
    }

    private fun observeMessages(conversationId: Long) {
        messagesJob?.cancel()
        messagesJob = viewModelScope.launch {
            // 首次揭示：历史里的引用胶囊定位完再一起亮相（有上限），否则列表刚贴底就因胶囊
            // 长出来再抽一次。后续增量仍先显消息、再补胶囊——那是尾部生长，由跟随逻辑接住。
            var initialReveal = session.value.isLoadingMessages
            chatRepository.observeMessages(conversationId).collectLatest { messages ->
                if (session.value.conversationId != conversationId) return@collectLatest
                // 保留隐藏 tool 管道，界面会把它重建为可折叠执行时间线；system 仍不展示。
                val visibleMessages = messageReconciler.observe(messages.filter { it.role != "system" })
                val previousMessages = session.value.messages.associateBy { it.id }
                val currentMessages = visibleMessages.associateBy { it.id }
                val retainedCitations = session.value.locatedCitations.filterKeys { id ->
                    currentMessages[id]?.content == previousMessages[id]?.content && id in currentMessages
                }
                val pending = visibleMessages.filterNot { it.id in retainedCitations }
                val preLocated = if (initialReveal) {
                    withTimeoutOrNull(INITIAL_CITATION_LOCATE_MS) { locateCitationsQuietly(pending) }
                } else {
                    null
                }
                if (session.value.conversationId != conversationId) return@collectLatest
                initialReveal = false
                session.value = session.value.copy(
                    messages = visibleMessages,
                    isLoadingMessages = false,
                    locatedCitations = retainedCitations + preLocated.orEmpty()
                )
                if (preLocated != null) return@collectLatest
                // Existing chips keep their height while only new/edited rows are resolved.
                val located = locateCitationsQuietly(pending)
                if (session.value.conversationId == conversationId && session.value.messages == visibleMessages) {
                    session.value = session.value.copy(locatedCitations = retainedCitations + located)
                }
            }
        }
    }

    private suspend fun locateCitationsQuietly(
        messages: List<MessageEntity>
    ): Map<Long, List<LocatedCompanionCitation>> = try {
        withContext(Dispatchers.IO) { locateMessageCitations(messages) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        emptyMap()
    }

    private suspend fun locateMessageCitations(
        messages: List<MessageEntity>
    ): Map<Long, List<LocatedCompanionCitation>> {
        val candidates = messages.mapNotNull { message ->
            if (message.role != "assistant") return@mapNotNull null
            CompanionCitationParser.parse(message.content).citations
                .takeIf { it.isNotEmpty() }
                ?.let { message.id to it }
        }
        if (candidates.isEmpty()) return emptyMap()

        val currentBookId = bookId.value ?: return emptyMap()
        val book = libraryRepository.getBook(currentBookId) ?: return emptyMap()
        val scope = ReadingScopeResolver.forLiveReader(
            settingsRepository.companionSpoilerProtectionEnabled.first(), book
        )
        val chapters = libraryRepository.getChapters(currentBookId)
            .filter { scope.allowsChapter(it.chapterIndex) }
        val requestedChapterIndexes = candidates
            .flatMap { (_, citations) -> citations.mapNotNull { it.chapterNumber?.minus(1) } }
            .toSet()
        val (requestedChapters, remainingChapters) = chapters.partition {
            it.chapterIndex in requestedChapterIndexes
        }
        val orderedChapters = requestedChapters + remainingChapters
        var scannedChars = 0
        val quoteChapters = buildList {
            orderedChapters.forEach { chapter ->
                val explicitlyRequested = chapter.chapterIndex in requestedChapterIndexes
                if (!explicitlyRequested && scannedChars >= MAX_LOCATE_CHARS) return@forEach
                val fullText = libraryRepository.readChapterText(currentBookId, chapter)
                val readableText = scope.readableText(chapter.chapterIndex, fullText)
                scannedChars += readableText.length
                add(QuoteChapter(chapter.chapterIndex, readableText))
            }
        }

        return candidates.mapNotNull { (messageId, citations) ->
            CompanionCitationVerifier.locate(citations, quoteChapters, scope)
                .takeIf { it.isNotEmpty() }
                ?.let { messageId to it }
        }.toMap()
    }

    private data class PreparedTurn(
        val tools: List<AgentTool>, val prompt: String, val guard: ReadingTurnGuard,
        val plotSummary: Boolean, val acpUserId: Long? = null, val acpSourceRevision: String? = null,
        val explicitIllustration: Boolean = false,
        val acpUserMask: com.mozhi.reader.core.datastore.UserMask? = null
    )

    private fun stream(
        book: Long,
        persona: PersonaEntity,
        conversationId: Long,
        sceneQuote: String,
        memoryQuery: String?,
        requiredTools: Set<String> = emptySet(),
        sentScope: ReadingScope? = null,
        engineChoice: TurnEngine? = null
    ) {
        streamJob?.cancel()
        suggestionJob?.cancel()
        // 生成挂在应用作用域而不是 viewModelScope：退出聊天页不该把已经流了一半的回复
        // 连同它一起取消。AgentLoop 完成时会把回复落库，用户回来就能在列表里看到它。
        // UI actions, Room reconciliation, frame snapshots and stream reduction all have
        // ONE Main owner. The buffered upstream is a channel: network/tool work never
        // writes session state or touches either mutable buffer.
        streamJob = applicationScope.launch(Dispatchers.Main.immediate) {
            val currentLiveEntryId = newLiveEntryId(conversationId)
            session.value = session.value.copy(
                isStreaming = true,
                streamingText = "",
                streamingReasoning = null,
                liveEntryId = currentLiveEntryId,
                toolStatus = null,
                executionSteps = emptyList(),
                suggestions = emptyList(),
                error = null
            )
            streaming.clear()
            val ticker = viewModelScope.launchStreamingTicker(::publishStreamingSnapshot)
            try {
                val chosen = engineChoice ?: currentBookEngine(book)
                suspend fun verifyEngine() {
                    if (currentBookEngine(book) != chosen)
                        throw IllegalStateException(acpReaderRunner.message(R.string.acp_book_route_changed))
                }
                verifyEngine()
                val acpProfile = chosen.profileId
                val turnReceiver = if (acpProfile == null) null else acpRepository.state.value.bookRouteKey(book)
                    ?: throw IllegalStateException(acpReaderRunner.message(R.string.acp_book_route_changed))
                val (tools, systemPrompt, guard, plotSummary, acpUserId, acpSourceRevision, explicitIllustration, acpUserMask) = prepareCompanionContext {
                    val webSearchEnabled = webSearchSettingsStore.current().enabled
                    val latestUser = chatRepository.getMessages(conversationId).lastOrNull { it.role == "user" }
                    val summary = "save_plot_summary" in requiredTools || PlotSummaryRequest.matches(latestUser?.content.orEmpty())
                    val illustration = isExplicitIllustrationTurn(requiredTools, latestUser)
                    val requestedTools = buildSet {
                        addAll(requiredTools)
                        if (summary) addAll(PlotSummaryRequest.tools)
                        if (illustration) addAll(ILLUSTRATION_TOOLS)
                    }
                    suspend fun currentScope(): ReadingScope {
                        val entity = libraryRepository.getBook(book) ?: error("未找到当前书籍")
                        return ReadingScopeResolver.forLiveReader(
                            acpProfile != null || summary || settingsRepository.companionSpoilerProtectionEnabled.first(), entity)
                    }
                    val live = currentScope()
                    val original = sentScope ?: latestUser?.takeIf {
                        it.sourceScopeChapterIndex >= 0 && it.sourceScopeCharOffset >= 0
                    }?.let { ReadingScope.upto(it.sourceScopeChapterIndex, it.sourceScopeCharOffset) }
                    // A retry/edit cannot silently switch the original turn to a later reading scope.
                    val readingScope = original?.intersect(live) ?: live
                    if (latestUser == null || !ReadingTurnHistory.allows(latestUser, readingScope))
                        throw ReadingPositionChangedException()
                    val guard = ReadingTurnGuard(readingScope, ::currentScope) {
                        if (readingScope.isWholeBook) null else LiveReadingCursor.snapshot(book)
                    }
                    guard.validate()
                    if (acpProfile != null) {
                        val frozenMask = userMaskStore.activeMask()
                        val frozenMaskId = frozenMask?.id ?: 0L
                        val sourceRevision = libraryRepository.bookTextRevision(book)
                        val bookEntity = libraryRepository.getBook(book) ?: throw ReadingPositionChangedException()
                        val chapterIndex = if (readingScope.isWholeBook) bookEntity.lastReadChapterIndex else readingScope.clampLastChapter(bookEntity.totalChapters)
                        val chapter = libraryRepository.getChapter(book, chapterIndex)
                        val scene = chapter?.let {
                            readingScope.readableText(it.chapterIndex, libraryRepository.readChapterTextStrict(book, it)).takeLast(8_000)
                        }
                        val localSearch = readerToolset.forBook(bookId = book, personaId = persona.id,
                            conversationId = conversationId, enabledTools = setOf("search_book"),
                            readingScope = readingScope, buildMissingIndex = false, readingGuard = guard,
                            localRetrievalOnly = true).firstOrNull { it.spec.name == "search_book" }
                        val query = latestUser.content.trim().take(512)
                        val evidence = if (query.isBlank()) null else try {
                            (localSearch?.execute(buildJsonObject { put("query", query); put("top_k", 8) }) as? ToolResult.Success)?.content
                        } catch (e: CancellationException) { throw e } catch (_: Exception) { null }
                        guard.validate()
                        val memory = settingsRepository.companionMemorySettings.first()
                        val autonomy = settingsRepository.companionAutonomySettings.first()
                        val multiBubble = settingsRepository.companionMultiBubbleEnabled.first()
                        val genUiSettings = settingsRepository.companionGenUi.first()
                        refreshGenUiBookData(book)
                        val voiceEnabled = autonomy.voiceRepliesEnabled && persona.voiceId.isNotBlank()
                        val enabled = CompanionToolRouter.available(persona.enabledTools().toSet(),requestedTools,webSearchEnabled,
                            memory.longTermEnabled && persona.memoryEnabled)
                            .let { if (autonomy.imageRepliesEnabled || "generate_image" in requestedTools) it else it - "generate_image" }
                            .let { if (voiceEnabled) it else it - "synthesize_speech" }
                        val host = readerToolset.forBook(book,persona.id,conversationId,enabledTools=enabled,
                            readingScope=readingScope,buildMissingIndex=false,readingGuard=guard,localRetrievalOnly=true,
                            memoryScope=MemoryScope(longTermEnabled=memory.longTermEnabled && persona.memoryEnabled,
                                crossBookChatSearch=false,maskId=frozenMaskId))
                        val imageEnabled = autonomy.imageRepliesEnabled && chosen.lookup == null &&
                            host.any { it.spec.name == "generate_image" }
                        val prompt = contextBuilder.build(persona = persona, bookId = book,
                            scene = scene, memoryQuery = query, readingScope = readingScope,
                            conversationShape = ConversationShape(
                                multiBubble = multiBubble,
                                voiceEnabled = voiceEnabled,
                                imageEnabled = imageEnabled,
                                genUi = com.mozhi.reader.ai.genui.GenUiCapabilities(
                                    level = genUiSettings.level,
                                    freeStyle = genUiSettings.style == com.mozhi.reader.core.datastore.GenUiStyleFreedom.FREE,
                                    book = true,
                                    characters = true
                                )
                            ),
                            budgetChars = 48_000, acpLocalContext = true, deferBookTools = true,
                            frozenUserMask = frozenMask, useFrozenUserMask = true)
                        guard.validate()
                        if (libraryRepository.bookTextRevision(book) != sourceRevision ||
                            userMaskStore.activeMask() != frozenMask) throw ReadingPositionChangedException()
                        val proof = if (summary) contextBuilder.completeAcpRecap(book,readingScope,sourceRevision,
                            chosen.lookup != null) ?: throw IllegalStateException(acpReaderRunner.message(R.string.acp_recap_incomplete)) else null
                        val guidance = if (proof == null) "" else "\n\nEvery chapter up to the reader's position is represented below. Distinguish verified plot from interpretation; include only supported events. For the final, partly read chapter mention only the portion supplied. Save exactly one rolling note about this range.\n" + proof
                        return@prepareCompanionContext PreparedTurn(host, readerContextWithEvidence(prompt, evidence) + guidance,
                            guard, summary, latestUser.id, sourceRevision, illustration, frozenMask)
                    }
                    val memorySettings = settingsRepository.companionMemorySettings.first()
                    val autonomy = settingsRepository.companionAutonomySettings.first()
                    val multiBubble = settingsRepository.companionMultiBubbleEnabled.first()
                    // 语音要「开关开着」且「这个角色真绑了音色」两个条件都成立才算有这项能力。
                    val voiceEnabled = autonomy.voiceRepliesEnabled && persona.voiceId.isNotBlank()
                    // 主伴读会话始终把角色获准的完整工具集交给模型，让模型自己决定是否调用。
                    // 之前按关键词裁剪会让大量正常说法落成空 tools，模型只能回答“没有工具”。
                    val enabledTools = CompanionToolRouter.available(
                        personaEnabledTools = persona.enabledTools().toSet(),
                        requiredTools = requestedTools,
                        webSearchEnabled = webSearchEnabled,
                        longTermMemoryEnabled = memorySettings.longTermEnabled && persona.memoryEnabled
                    ).let { selected ->
                        // 自主生图关着就直接把工具摘掉：留一个用了会被拒的工具只会诱导模型去调。
                        // 用户在扩展面板里显式点「生成插图」时走 requiredTools，不受此限。
                        if (autonomy.imageRepliesEnabled || "generate_image" in requestedTools) {
                            selected
                        } else {
                            selected - "generate_image"
                        }
                    }
                    val tools = readerToolset.forBook(
                        bookId = book,
                        personaId = persona.id,
                        conversationId = conversationId,
                        enabledTools = enabledTools,
                        readingScope = readingScope,
                        readingGuard = guard,
                        memoryScope = MemoryScope(
                            longTermEnabled = memorySettings.longTermEnabled && persona.memoryEnabled,
                            crossBookChatSearch = memorySettings.crossBookChatSearchEnabled,
                            maskId = userMaskStore.activeMask()?.id ?: 0L
                        )
                    )
                    val genUiSettings = settingsRepository.companionGenUi.first()
                    refreshGenUiBookData(book)
                    val systemPrompt = contextBuilder.build(
                        persona = persona,
                        bookId = book,
                        // The UI title flow can lag after a chapter change. Use the frozen source, not a stale UI string.
                        scene = if (readingScope.isWholeBook) sceneQuote.takeIf(String::isNotBlank)
                            else libraryRepository.getChapterTitle(book, readingScope.maxChapterIndex),
                        memoryQuery = memoryQuery,
                        readingScope = readingScope,
                        conversationShape = ConversationShape(
                            multiBubble = multiBubble,
                            voiceEnabled = voiceEnabled,
                            imageEnabled = autonomy.imageRepliesEnabled && tools.any { it.spec.name == "generate_image" },
                            // 只宣告已经实现的宿主能力：插图、语音、小程序随后续批次打开
                            genUi = com.mozhi.reader.ai.genui.GenUiCapabilities(
                                level = genUiSettings.level,
                                freeStyle = genUiSettings.style == com.mozhi.reader.core.datastore.GenUiStyleFreedom.FREE,
                                book = true,
                                characters = true
                            )
                        )
                    )
                    guard.validate()
                    PreparedTurn(tools, if (summary) "$systemPrompt\n\n${PlotSummaryRequest.INSTRUCTIONS}" else systemPrompt, guard, summary, explicitIllustration = illustration)
                }
                if (session.value.conversationId != conversationId) return@launch
                verifyEngine()
                val events = if (acpProfile != null) {
                    val capturedMask = acpUserMask?.id ?: 0L
                    val access = chosen.lookup?.let { expected ->
                        AcpReaderBookAccess.fromSelection(readerToolset, book, persona.id, conversationId, guard, eligibleBookTools) {
                            val active = session.value
                            val saved = acpRepository.state.value
                            if (bookId.value != book || active.bookId != book || active.conversationId != conversationId ||
                                active.personaId != persona.id || activePersona.first().second != persona ||
                                userMaskStore.activeMask() != acpUserMask ||
                                saved.lookupRoute(book) != expected || saved.bookLookupGrants[book] != expected)
                                throw ReadingPositionChangedException()
                        }
                    }
                    acpReaderRunner.run(acpProfile, chosen.profileRevision, chosen.connectionRevision,
                        AcpReaderIdentity(book, persona.id, conversationId,
                            requireNotNull(acpSourceRevision), persona.hashCode(), capturedMask),
                        systemPrompt, guard, requireNotNull(acpUserId), bookAccess = access,
                        loadAttachments = { raw -> attachmentStore.acpParts(conversationId, raw) },
                        hostTools = tools.filterNot { it.spec.name == "save_plot_summary" && !plotSummary },
                        action = (if (plotSummary) "save_plot_summary" else "generate_image".takeIf { explicitIllustration })
                            ?.let { name -> tools.firstOrNull { it.spec.name == name }
                                ?: throw IllegalStateException(acpReaderRunner.message(R.string.acp_task_action_unavailable)) }
                            ?.let { tool -> com.mozhi.reader.ai.acp.AcpHostAction(tool) { args ->
                                tool.spec.name != "save_plot_summary" || ("note_id" !in args && args["as_new"]?.toString() != "true" &&
                                    (args["from_chapter"]?.toString()?.toIntOrNull() ?: 1) == 1 &&
                                    (args["to_chapter"]?.toString()?.toIntOrNull() ?: guard.frozen.maxChapterIndex + 1) == guard.frozen.maxChapterIndex + 1)
                            } }, validateSource = {
                            if (libraryRepository.bookTextRevision(book) != acpSourceRevision ||
                                userMaskStore.activeMask() != acpUserMask) throw ReadingPositionChangedException()
                        })
                } else agentLoop.run(conversationId, tools, systemPrompt, validateContext = { verifyEngine() }, readingGuard = guard,
                    allowVerifiedSummary = true, pinnedBookApi = chosen.apiModelId) // AgentLoop only admits a summary with in-scope provenance
                events
                    .buffer(Channel.BUFFERED)
                    .flowOn(Dispatchers.Default)
                    .collect { event ->
                    if (session.value.conversationId != conversationId) return@collect
                    guard.validateStream()
                    if (event is AgentEvent.RoundCommitted && !messageReconciler.committed(event.message)) return@collect
                    streaming.reduce(event)
                    when (event) {
                        is AgentEvent.RoundStarted -> {
                            session.value = session.value.copy(
                                liveEntryId = event.roundId,
                                streamingText = "",
                                streamingReasoning = null
                            )
                        }
                        is AgentEvent.Text -> {
                            // 正文一到就撤下工具状态行；文本快照本身交给节拍器。
                            if (session.value.toolStatus != null) {
                                session.value = session.value.copy(toolStatus = null)
                            }
                        }
                        is AgentEvent.Reasoning -> Unit
                        is AgentEvent.RoundCommitted -> {
                            val messages = session.value.messages
                            session.value = session.value.copy(
                                messages = if (messages.any { it.id == event.message.id }) {
                                    messages
                                } else {
                                    messages + event.message
                                },
                                streamingText = "",
                                streamingReasoning = null
                            )
                        }
                        is AgentEvent.ToolRun -> session.value = session.value.copy(
                            toolStatus = runningToolStatus(event.displayName),
                            executionSteps = session.value.executionSteps
                                .filterNot { it.callId == event.callId } + AgentExecutionStep(
                                callId = event.callId,
                                toolName = event.toolName,
                                displayName = event.displayName,
                                state = AgentStepState.RUNNING,
                                arguments = event.arguments
                            )
                        )
                        is AgentEvent.ToolFinished -> session.value = session.value.copy(
                            // 并行调用时其余查询可能还在跑：状态行改说仍在进行的那一项。
                            toolStatus = session.value.executionSteps
                                .lastOrNull { it.state == AgentStepState.RUNNING && it.callId != event.callId }
                                ?.let { runningToolStatus(it.displayName) },
                            executionSteps = session.value.executionSteps.map { step ->
                                if (step.callId == event.callId) {
                                    step.copy(
                                        state = if (event.succeeded) {
                                            AgentStepState.SUCCEEDED
                                        } else {
                                            AgentStepState.FAILED
                                        },
                                        detail = event.detail,
                                        resultPreview = event.resultPreview
                                    )
                                } else {
                                    step
                                }
                            }
                        )
                    }
                }
                if (plotSummary && session.value.executionSteps.none {
                        it.toolName == "save_plot_summary" && it.state == AgentStepState.SUCCEEDED
                    }
                ) {
                    throw IllegalStateException("模型没有调用保存工具，剧情梗概尚未入库；可重试或换用支持工具调用的模型")
                }
                afterScopedTurn(book, conversationId, expectedAcp = turnReceiver, requireApi = chosen.apiModelId != null)
                if (session.value.conversationId != conversationId) return@launch
                streaming.clear()
                session.value = session.value.copy(
                    isStreaming = false,
                    streamingText = null,
                    streamingReasoning = null,
                    toolStatus = null
                )
                if (acpProfile == null || acpRepository.state.value.bookRouteKey(book) == turnReceiver)
                    refreshSuggestions(persona,conversationId,guard,turnReceiver,chosen.apiModelId != null)
            } catch (error: Throwable) {
                if (error is CancellationException) throw error
                if (session.value.conversationId != conversationId) return@launch
                // A narrower reading boundary invalidates the old partial reply. Keep ordinary
                // network-error drafts, but never display or save one from the abandoned scope.
                if (error is ReadingPositionChangedException) streaming.clear()
                // 已到达的残段完整亮出来，和错误行一起停留在气泡里等重试。
                session.value = session.value.copy(
                    isStreaming = false,
                    toolStatus = null,
                    streamingText = streaming.text.takeIf(String::isNotBlank),
                    // 失败时思维链尤其有用：它常常说明模型卡在了哪一步。
                    streamingReasoning = streaming.reasoning.takeIf(String::isNotBlank),
                    error = error.userMessage()
                )
            } finally {
                ticker.cancel()
                generationTracker.end(conversationId)
            }
        }
        // 登记在册，退出界面后回来仍能看到等待态、也仍能按「停止」把它停下来。
        streamJob?.let { generationTracker.begin(conversationId, it) }
    }

    /** 引用胶囊展示前已经完成定位，点击时只分发坐标，不再重复扫描正文。 */
    fun locate(citation: LocatedCompanionCitation) {
        viewModelScope.launch {
            eventChannel.send(
                CompanionChatEvent.LocateInBook(
                    chapterIndex = citation.chapterIndex,
                    startCharOffset = citation.startCharOffset,
                    endCharOffset = citation.endCharOffset,
                    sourceAnchorJson = citation.sourceAnchorJson
                )
            )
        }
    }

    /**
     * 开发与验收包（非 release）：把提示词里的两个示例当作一条 AI 回复插进当前会话，
     * 不调用模型也能验证互动界面的渲染、交互、持久化与重开恢复。
     */
    private fun insertGenUiDemo(book: Long, persona: PersonaEntity) {
        viewModelScope.launch {
            val conversationId = session.value.conversationId ?: createConversation(book, persona)
            val content = com.mozhi.reader.ai.genui.GenUiPromptExamples.QUIZ + "\n\n" +
                com.mozhi.reader.ai.genui.GenUiPromptExamples.STYLED
            withContext(Dispatchers.IO) { chatRepository.appendAssistantMessage(conversationId, content) }
        }
    }

    /** 节拍器回调：把缓冲区快照发布给 UI，仅在流式进行且内容变化时触发重组。 */
    private fun publishStreamingSnapshot() {
        val current = session.value
        if (!current.isStreaming) return
        val frame = streaming.frame()
        val text = frame.text
        val reasoning = frame.reasoning
        if (current.streamingText != text || current.streamingReasoning != reasoning) {
            session.value = current.copy(streamingText = text, streamingReasoning = reasoning)
        }
    }

    private fun newLiveEntryId(conversationId: Long): String =
        "live-$conversationId-${nextLiveEntrySequence.incrementAndGet()}"

    override fun onCleared() {
        onConversationClosed()
        // streamJob 故意不取消：它在应用作用域里，要把这轮回复写完再退场。
        messagesJob?.cancel()
        generationJob?.cancel()
        conversationsJob?.cancel()
        suggestionJob?.cancel()
        genUi.close()
    }

    private fun Throwable.userMessage(): String = when (this) {
        is AiClientException -> message ?: "请求失败"
        else -> "请求失败：${message ?: javaClass.simpleName}"
    }

    private companion object {
        const val CONVERSATION_TYPE = "COMPANION"
        /** 开发与验收包（非 release）：发这条命令插入互动回答示例（不调用模型）。 */
        const val GENUI_DEMO_COMMAND = "/genui-demo"
        /** 定位兜底扫描的字符上限：约 60 万字，足够覆盖绝大多数书的已读部分。 */
        const val MAX_LOCATE_CHARS = 600_000
        /** 手动朗读单条气泡的字数上限：再长就不是「听一句」了。 */
        const val MAX_SPEAK_CHARS = 2_000
        /** 首次揭示前等待引用定位的上限：超时就先显消息，胶囊随后补上。 */
        const val INITIAL_CITATION_LOCATE_MS = 600L
        val ILLUSTRATION_TOOLS = setOf("get_reading_progress", "generate_image")
    }
}

internal const val ILLUSTRATION_ROUND_PREFIX = "acp-illustrate:"
internal const val ILLUSTRATION_PROMPT = "请为我当前读到的场景画一张插图：先确认我的阅读进度与场景，再调用 generate_image 生成并保存。"

internal fun isExplicitIllustrationTurn(requiredTools: Set<String>, latestUser: MessageEntity?): Boolean =
    "generate_image" in requiredTools ||
        (latestUser?.clientRoundId?.startsWith(ILLUSTRATION_ROUND_PREFIX) == true &&
            latestUser.content.trim() == ILLUSTRATION_PROMPT)

private fun runningToolStatus(displayName: String): String = "正在$displayName…"
