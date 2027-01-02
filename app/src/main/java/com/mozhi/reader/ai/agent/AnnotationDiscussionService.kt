package com.mozhi.reader.ai.agent

import com.mozhi.reader.ai.client.ChatMessage
import com.mozhi.reader.ai.client.ChatRole
import com.mozhi.reader.ai.persona.PersonaRepository
import com.mozhi.reader.ai.prompt.WebSearchPrompts
import com.mozhi.reader.ai.search.WebSearchService
import com.mozhi.reader.core.database.entity.AnnotationEntity
import com.mozhi.reader.core.database.entity.AnnotationReplyEntity
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.PersonaEntity
import com.mozhi.reader.core.library.AnnotationRepository
import com.mozhi.reader.core.library.AnnotationMedia
import com.mozhi.reader.core.retrieval.LiveReadingCursor
import com.mozhi.reader.core.retrieval.ReadingScopeResolver
import com.mozhi.reader.core.library.LibraryRepository
import com.mozhi.reader.core.retrieval.ReadingScope
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.first

/**
 * 段评讨论串的 AI 应答：以角色身份对一条批注的讨论作答。
 *
 * 走 [AgentLoop.runDetached]——讨论内容归 annotation_replies，绝不落聊天会话
 * （否则污染统计口径与记忆固化）。工具白名单只留检索类；上下文 = 人设 +
 * 锚点原文邻域 + 完整讨论串，防剧透照旧（邻域截到用户当前阅读位置）。
 */
@Singleton
class AnnotationDiscussionService private constructor(
    private val agentLoop: AgentLoop,
    private val toolset: ReaderToolset,
    private val libraryRepository: LibraryRepository,
    private val annotationRepository: AnnotationRepository,
    private val personaRepository: PersonaRepository,
    private val settingsRepository: com.mozhi.reader.core.datastore.ReaderSettingsRepository,
    private val userMaskStore: com.mozhi.reader.core.datastore.UserMaskStore,
    private val storyMemoryShelf: com.mozhi.reader.ai.knowledge.StoryMemoryShelf,
    private val webSearchService: WebSearchService?,
    @Suppress("UNUSED_PARAMETER") compatMarker: Boolean
) {
    @Inject constructor(
        agentLoop: AgentLoop,
        toolset: ReaderToolset,
        libraryRepository: LibraryRepository,
        annotationRepository: AnnotationRepository,
        personaRepository: PersonaRepository,
        settingsRepository: com.mozhi.reader.core.datastore.ReaderSettingsRepository,
        userMaskStore: com.mozhi.reader.core.datastore.UserMaskStore,
        storyMemoryShelf: com.mozhi.reader.ai.knowledge.StoryMemoryShelf,
        webSearchService: WebSearchService
    ) : this(
        agentLoop, toolset, libraryRepository, annotationRepository, personaRepository,
        settingsRepository, userMaskStore, storyMemoryShelf, webSearchService, false
    )

    internal constructor(
        agentLoop: AgentLoop,
        toolset: ReaderToolset,
        libraryRepository: LibraryRepository,
        annotationRepository: AnnotationRepository,
        personaRepository: PersonaRepository,
        settingsRepository: com.mozhi.reader.core.datastore.ReaderSettingsRepository,
        userMaskStore: com.mozhi.reader.core.datastore.UserMaskStore,
        storyMemoryShelf: com.mozhi.reader.ai.knowledge.StoryMemoryShelf
    ) : this(
        agentLoop, toolset, libraryRepository, annotationRepository, personaRepository,
        settingsRepository, userMaskStore, storyMemoryShelf, null, true
    )
    sealed interface Event {
        data class Text(val delta: String) : Event
        data class ToolActivity(val label: String) : Event
        data class Done(val replyId: Long) : Event
        data class Failed(val message: String) : Event
    }

    private suspend fun liveScope(bookId: Long, external: Boolean = false): ReadingScope {
        val book = libraryRepository.getBook(bookId) ?: error("书籍不存在")
        return ReadingScopeResolver.forLiveReader(
            external || settingsRepository.companionSpoilerProtectionEnabled.first(), book)
    }

    suspend fun addUserReply(bookId: Long, annotationId: Long, content: String): Long {
        val scope = liveScope(bookId)
        return annotationRepository.addReply(annotationId, personaId = null, contentMarkdown = content,
            mediaJson = discussionReplyProvenance(scope))
    }

    /**
     * 让 [personaId] 回复 [annotationId] 的讨论串（最新一条用户发言视为被回复对象）。
     * 完成时把全文写入 annotation_replies 并发出 [Event.Done]。
     *
     * [roundtable]＝读者点了「大家聊聊」：几个角色轮流各说一句。每个人开口前都重新读一遍讨论串，
     * 所以看得到前一位刚说的话；提示词要求接着别人的话说、不重复、更短。
     */
    fun respond(bookId: Long, annotationId: Long, personaId: Long, roundtable: Boolean = false): Flow<Event> = flow {
        try {
            val persona = personaRepository.getPersona(personaId)
                ?: run { emit(Event.Failed("角色不存在或已删除")); return@flow }
            val annotation = annotationRepository.getAnnotation(annotationId)
                ?: run { emit(Event.Failed("这条批注已被删除")); return@flow }
            val book = libraryRepository.getBook(bookId)
                ?: run { emit(Event.Failed("书籍不存在")); return@flow }
            val external = agentLoop.selectedAcp(com.mozhi.reader.ai.client.AiTask.DISCUSS) != null
            val scope = liveScope(bookId,external)
            val guard = ReadingTurnGuard(scope, { liveScope(bookId,external) }) {
                if (scope.isWholeBook) null else LiveReadingCursor.snapshot(bookId)
            }
            if (annotation.bookId != bookId) {
                emit(Event.Failed("这条批注不属于当前书籍")); return@flow
            }
            if (!discussionAnchorAllowed(annotation, scope)) {
                emit(Event.Failed("批注超出眼前可读范围。请读到原句及批注来源后再继续聊。")); return@flow
            }
            guard.validate()
            val replies = discussionRepliesInScope(annotationRepository.getReplies(annotationId), scope)
            val personaNames = personaRepository.getPersonas().associate { it.id to it.name }
            val neighborhood = loadAnchorNeighborhood(book, annotation, scope)
            val transcript = buildDiscussionTranscript(annotation, replies, personaNames)
            val story = try {
                val budget = settingsRepository.companionAutonomySettings.first().annotationLimitsFor(bookId).context.budgetChars / 3
                val query = listOf(
                    annotation.selectedText,
                    annotation.note,
                    replies.lastOrNull()?.contentMarkdown.orEmpty()
                ).filter { it.isNotBlank() }.joinToString("\n")
                storyMemoryShelf.forChat(bookId, scope, query, budget.coerceIn(2000, 12000))
            } catch (cancelled: CancellationException) { throw cancelled } catch (_: Exception) { "" }
            guard.validate()
            val activeMask = userMaskStore.activeMask()
            val webReady = !external && (webSearchService?.isConfigured() == true)
            val system = buildDiscussionSystemPrompt(
                persona = persona,
                book = book,
                chapterTitle = libraryRepository.getChapterTitle(bookId, annotation.chapterIndex),
                chapterNumber = annotation.chapterIndex + 1,
                quote = annotation.selectedText,
                neighborhood = neighborhood,
                transcript = transcript,
                readingScope = scope,
                roundtable = roundtable,
                storyMemory = story,
                userMask = activeMask,
                webSearchEnabled = webReady,
                externalAcp = external
            )
            val latestUser = replies.lastOrNull { it.personaId == null }?.contentMarkdown
                ?: annotation.note.takeIf { annotation.personaId == null && it.isNotBlank() }
            val memorySettings = settingsRepository.companionMemorySettings.first()
            val memoryEnabled = persona.memoryEnabled && memorySettings.longTermEnabled
            val enabledTools = CompanionToolRouter.forDiscussion(memoryEnabled, webSearchEnabled = webReady)
            val tools = toolset.forBook(
                bookId = bookId,
                personaId = personaId,
                enabledTools = enabledTools,
                readingScope = scope,
                readingGuard = guard,
                memoryScope = MemoryScope(
                    longTermEnabled = memoryEnabled,
                    crossBookChatSearch = memorySettings.crossBookChatSearchEnabled,
                    maskId = activeMask?.id ?: 0L
                )
            )
            val history = listOf(
                ChatMessage(ChatRole.SYSTEM, system),
                ChatMessage(
                    ChatRole.USER,
                    discussionRequest(persona.name, latestUser, roundtable,
                        othersSpoke = replies.any { it.personaId != null && it.personaId != personaId } ||
                            (annotation.personaId != null && annotation.personaId != personaId && annotation.note.isNotBlank()))
                )
            )
            val text = StringBuilder()
            guard.validate()
            agentLoop.runDetached(history, tools, maxRounds = 5, readingGuard = guard, expectedExternal = external).collect { event ->
                guard.validateStream()
                when (event) {
                    is AgentEvent.Text -> {
                        text.append(event.text)
                        emit(Event.Text(event.text))
                    }
                    is AgentEvent.RoundStarted -> Unit
                    is AgentEvent.RoundCommitted -> Unit
                    // 讨论串是段落里的一条短发言，不该被一大段思维链压住。
                    is AgentEvent.Reasoning -> Unit
                    is AgentEvent.ToolRun -> emit(Event.ToolActivity(event.displayName))
                    is AgentEvent.ToolFinished -> Unit
                }
            }
            val content = text.toString().trim()
            if (content.isEmpty()) {
                emit(Event.Failed("角色没有说出话来，请重试"))
                return@flow
            }
            libraryRepository.getBook(bookId) ?: return@flow
            val currentAnnotation = annotationRepository.getAnnotation(annotationId) ?: return@flow
            if (currentAnnotation.bookId != bookId) return@flow
            guard.validate()
            val replyId = annotationRepository.addReply(
                annotationId = annotationId,
                personaId = personaId,
                contentMarkdown = content.take(MAX_REPLY_CHARS),
                mediaJson = discussionReplyProvenance(scope)
            )
            emit(Event.Done(replyId))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            emit(Event.Failed(error.message ?: "生成失败，请重试"))
        }
    }

    /** 锚点原文邻域：前后各 ~[NEIGHBORHOOD_RADIUS] 字；当前章截到用户实际阅读位置。 */
    private suspend fun loadAnchorNeighborhood(
        book: BookEntity,
        annotation: AnnotationEntity,
        scope: ReadingScope
    ): String {
        val chapter = libraryRepository.getChapters(book.id)
            .firstOrNull { it.chapterIndex == annotation.chapterIndex }
            ?: error("原文章节已不存在")
        val body = libraryRepository.readChapterText(book.id, chapter)
        val readLimit = scope.readableEnd(annotation.chapterIndex, body)
        return extractAnchorNeighborhood(
            chapterText = body,
            start = annotation.startCharOffset,
            end = annotation.endCharOffset,
            readLimit = readLimit,
            radius = NEIGHBORHOOD_RADIUS
        )
    }

    private companion object {
        const val NEIGHBORHOOD_RADIUS = 500
        const val MAX_REPLY_CHARS = 5_000
    }
}

/** 这一次发言的请求语。「大家聊聊」时让角色接着别人的话说，而不是各自对着原文再点评一遍。 */
internal fun discussionRequest(personaName: String, latestUser: String?, roundtable: Boolean, othersSpoke: Boolean): String = buildString {
    when {
        roundtable && latestUser != null -> append("用户在这段讨论里说：「").append(latestUser).append("」，并请大家一起聊聊。\n")
        roundtable -> append("用户请大家一起聊聊这段划线原文。\n")
        latestUser != null -> append("用户在这段讨论里说：「").append(latestUser).append("」\n")
        else -> append("用户邀请你点评这段划线原文，没有附加想法。\n")
    }
    if (roundtable && othersSpoke) append("前面已经有人说过了：接着他们的话说，可以点名赞同、反驳或补充，别重复已经说过的意思。\n")
    append("请以").append(personaName).append("的身份直接给出你在讨论串里的下一条发言。")
}

/** 锚点邻域抽取；[readLimit] 非空时整段截到该 UTF-16 偏移（防剧透当前章后半）。 */
internal fun extractAnchorNeighborhood(
    chapterText: String,
    start: Int,
    end: Int,
    readLimit: Int?,
    radius: Int
): String {
    if (chapterText.isEmpty()) return ""
    val limit = (readLimit ?: chapterText.length).coerceIn(0, chapterText.length)
    val safeStart = start.coerceIn(0, limit)
    val safeEnd = end.coerceIn(safeStart, limit)
    val from = (safeStart - radius).coerceAtLeast(0)
    val to = (safeEnd + radius).coerceAtMost(limit)
    if (from >= to) return ""
    return buildString {
        if (from > 0) append("……")
        append(chapterText, from, to)
        if (to < limit) append("……")
    }
}

/** 讨论串转写成给模型看的对话记录；楼主层在最前。 */
internal fun buildDiscussionTranscript(
    annotation: AnnotationEntity,
    replies: List<AnnotationReplyEntity>,
    personaNames: Map<Long, String>
): String = buildString {
    val opener = annotation.personaId?.let { personaNames[it] ?: "已删除角色" } ?: "用户"
    append(opener).append("：")
    append(annotation.note.ifBlank { "（只划了这段原文，没有写想法）" })
    replies.forEach { reply ->
        val speaker = reply.personaId?.let { personaNames[it] ?: "已删除角色" } ?: "用户"
        append('\n').append(speaker).append("：").append(reply.contentMarkdown)
    }
}

internal fun buildDiscussionSystemPrompt(
    persona: PersonaEntity,
    book: BookEntity,
    chapterTitle: String?,
    chapterNumber: Int,
    quote: String,
    neighborhood: String,
    transcript: String,
    readingScope: ReadingScope,
    roundtable: Boolean = false,
    storyMemory: String = "",
    userMask: com.mozhi.reader.core.datastore.UserMask? = null,
    webSearchEnabled: Boolean = false,
    externalAcp: Boolean = false
): String = buildString {
    append("你是「").append(persona.name).append("」。")
    if (persona.personality.isNotBlank()) {
        append('\n').append(persona.personality.trim())
    }
    if (persona.speakingStyle.isNotBlank()) {
        append("\n说话风格：").append(persona.speakingStyle.trim())
    }
    com.mozhi.reader.ai.prompt.CompanionContextBuilder.userMaskBlock(userMask)?.let {
        append("\n\n").append(it)
    }
    append("\n\n你正在和用户共读《").append(book.title).append("》")
    if (readingScope.isWholeBook) append("，用户已关闭防剧透限制。")
    else append("，当前可阅读范围截至第 ").append(readingScope.maxChapterIndex + 1).append(" 章内，工具只提供已读部分。")
    append("你们在第 ").append(chapterNumber).append(" 章")
    chapterTitle?.takeIf(String::isNotBlank)?.let { append("「").append(it).append("」") }
    append("的一段原文旁展开段落讨论。")
    append("\n\n被讨论的原文：\n“").append(quote.take(600)).append("”")
    if (neighborhood.isNotBlank()) {
        append("\n\n这段原文的上下文：\n").append(neighborhood)
    }
    if (storyMemory.isNotBlank()) append("\n\n【截至读到此处的故事地图：梗概和读者观点不是原文】\n").append(storyMemory)
    append("\n\n目前的讨论串：\n").append(transcript)
    append("\n\n规则：")
    if (roundtable) {
        append("\n- 这是几个人轮流各说一句的闲聊：只说一个观点，两三句话，不超过 80 字；讨论串里别人的发言是别人说的，不要当成你自己的话")
    } else {
        append("\n- 先接住读者刚说的那一点。像朋友一起读书，语气自然，简单的回应可以很短，碰到微妙之处可以多聊几句，说清是哪个细节让你这样想。别写成点评或例行追问。")
    }
    append("\n- 不用 Markdown 标题和列表，像聊天一样自然")
    if (!readingScope.isWholeBook) {
        append("\n- 只谈用户已读到的内容，绝不涉及第 ")
            .append(readingScope.maxChapterIndex + 1)
            .append(" 章未读部分及之后的剧情；以工具提供的可读范围为准")
    }
    append("\n- 涉及前文人物、承诺、伏笔或因果而当前材料不足时，先用 search_book / grep_book 查找，再用 read_book_section 核对。检索范围覆盖所有允许读取的章节，不限最近几章；不能把少量命中当作完整结论")
    if (!persona.isRoleplay) {
        append("\n- 你是阅读助手：观点务实、聚焦文本本身")
    }
    append(WebSearchPrompts.discussionGuidance(webSearchEnabled, externalAcp))
}


/** An annotation's anchor and the source scope used to create its commentary are distinct. */
internal fun discussionAnchorAllowed(annotation: AnnotationEntity, scope: ReadingScope): Boolean {
    if (scope.isWholeBook) return true
    if (annotation.chapterIndex < 0 || annotation.startCharOffset < 0 ||
        annotation.endCharOffset <= annotation.startCharOffset ||
        !scope.allowsPosition(annotation.chapterIndex, annotation.endCharOffset)) return false
    val source = annotation.sourceScopeChapterIndex
    val offset = annotation.sourceScopeCharOffset
    return annotation.personaId == null || (source != null && offset != null &&
        source >= 0 && offset >= 0 && scope.allowsPosition(source, offset))
}

internal fun discussionReplyProvenance(scope: ReadingScope): String =
    AnnotationMedia(replyScopeChapter = scope.maxChapterIndex, replyScopeOffset = scope.maxCharOffset).encode()

internal fun discussionRepliesInScope(replies: List<AnnotationReplyEntity>, scope: ReadingScope): List<AnnotationReplyEntity> {
    if (scope.isWholeBook) return replies
    return replies.filter { reply ->
        val provenance = AnnotationMedia.decode(reply.mediaJson)
        val chapter = provenance.replyScopeChapter
        val offset = provenance.replyScopeOffset
        chapter != null && offset != null && chapter >= 0 && offset >= 0 &&
            scope.allowsPosition(chapter, offset)
    }
}
