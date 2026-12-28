package com.mozhi.reader.ai.knowledge

import androidx.room.withTransaction
import com.mozhi.reader.ai.client.AiClientFactory
import com.mozhi.reader.ai.client.ResolvedChatClient
import com.mozhi.reader.core.database.MoReadDatabase
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.ChapterKnowledgeEntity
import com.mozhi.reader.core.database.entity.ModelRole
import com.mozhi.reader.core.library.BookContentMutation
import com.mozhi.reader.core.library.LibraryRepository
import com.mozhi.reader.core.retrieval.ReadingScope
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapLatest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.withContext

data class KnowledgeSnapshot(val book: BookEntity? = null, val chapters: List<VisibleChapterKnowledge> = emptyList(), val staleChapters: Int = 0)

data class KnowledgeSource(
    val bookId: Long, val bookTitle: String, val chapterIndex: Int, val chapterTitle: String,
    val text: String, val chapterLength: Int, val revision: String,
    internal val wholeBookConsent: Boolean = false,
    internal val mapPreparation: Boolean = false
) {
    val partial: Boolean get() = text.length < chapterLength
}

class KnowledgeGenerationPlan internal constructor(val source: KnowledgeSource, internal val model: ResolvedChatClient) {
    internal val parts = ChapterKnowledgeCodec.parts(source.text, enforceChapterLimit = !source.mapPreparation).filter { it.text.isNotBlank() }
    val requestCount: Int get() = parts.size + mergeCalls(parts.size)
    companion object {
        /** Small bounded groups even when an imported TXT is one enormous chapter. */
        internal fun mergeCalls(count: Int): Int {
            var size = count; var calls = 0
            while (size > 1) { calls += size / 8 + if (size % 8 >= 2) 1 else 0; size = (size + 7) / 8 }
            return calls
        }
    }
    val maximumRequests: Int get() = requestCount * 2
    val modelLabel: String get() = model.modelName
}

@Singleton
class ChapterKnowledgeRepository @Inject constructor(
    private val library: LibraryRepository,
    private val database: MoReadDatabase,
    private val clients: AiClientFactory,
    private val agent: ChapterKnowledgeAgent
) {
    private val dao get() = database.chapterKnowledgeDao()
    private val generating = ConcurrentHashMap.newKeySet<Pair<Long, Int>>()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun observe(bookId: Long): Flow<KnowledgeSnapshot> = combine(library.observeBook(bookId), dao.observe(bookId)) { book, rows -> book to rows }
        .mapLatest { (_, rows) -> withContext(Dispatchers.IO) {
            BookContentMutation.withBook(bookId) {
                val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: return@withBook KnowledgeSnapshot()
                val revision = if (rows.isEmpty()) "" else library.bookTextRevision(bookId)
                val scope = ReadingScope.uptoProgress(book)
                val visible = rows.mapNotNull { ChapterKnowledgeCodec.visible(it, scope, revision) }
                KnowledgeSnapshot(book, visible, rows.size - visible.size)
            }
        } }

    /** Local preview only. Selecting a tab or a chapter never makes a paid model request. */
    suspend fun preview(bookId: Long, chapterIndex: Int): KnowledgeGenerationPlan = withContext(Dispatchers.IO) {
        val source = BookContentMutation.withBook(bookId) {
            val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: error("书籍正文已移除")
            val scope = ReadingScope.uptoProgress(book)
            require(scope.allowsChapter(chapterIndex)) { "这一章还没有读到" }
            val chapter = library.getChapter(bookId, chapterIndex) ?: error("章节不存在")
            val body = scope.readableText(chapterIndex, library.readChapterTextStrict(bookId, chapter))
            require(body.isNotBlank()) { "这一章还没有读到正文" }
            require(body.length <= ChapterKnowledgeCodec.MAX_SOURCE_CHARS) { "本章已读内容超过 60000 字，暂不支持一次整理" }
            KnowledgeSource(bookId, book.title, chapterIndex, chapter.title, body, chapter.charCount, library.bookTextRevision(bookId))
        }
        KnowledgeGenerationPlan(source, clients.forRole(ModelRole.CHEAP))
    }

    /** Explicit map-builder entry point only. Never used to resolve a prompt's spoiler scope. */
    internal suspend fun previewForMap(bookId: Long, index: Int, whole: Boolean, boundaryChapter: Int,
        boundaryEnd: Int, expectedRevision: String): KnowledgeGenerationPlan? = withContext(Dispatchers.IO) {
        val source = BookContentMutation.withBook(bookId) {
            val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: error("书籍已移除")
            require(library.bookTextRevision(bookId) == expectedRevision) { "正文已变化，请重新启动以复用未改章节" }
            val allowed = if (whole) ReadingScope.WholeBook else
                ReadingScope.upto(boundaryChapter, boundaryEnd).intersect(ReadingScope.uptoProgress(book))
            val chapter = library.getChapter(bookId, index) ?: error("找不到第 ${index+1} 章")
            if (!allowed.allowsChapter(index)) return@withBook null
            val raw = library.readChapterTextStrict(bookId, chapter)
            val body = allowed.readableText(index, raw)
            if (body.isBlank()) return@withBook null
            val saved = dao.get(bookId, index)
            if (saved != null && saved.sourceEnd in body.length..raw.length &&
                ChapterKnowledgeCodec.hash(raw.take(saved.sourceEnd)) == saved.sourceHash &&
                saved.promptVersion in 1..ChapterKnowledgeCodec.PROMPT_VERSION) {
                if (saved.sourceRevision != expectedRevision) dao.save(saved.copy(sourceRevision = expectedRevision))
                return@withBook null
            }
            KnowledgeSource(bookId, book.title, index, chapter.title, body, raw.length, expectedRevision, whole, mapPreparation = true)
        }
        source?.let { KnowledgeGenerationPlan(it, clients.forRole(ModelRole.CHEAP)) }
    }

    /** A completed block of 8, 64, ... chapters gets a reusable interval digest, hosted only
     * in its final chapter's row (no DB migration). Every child is input; no chapter sampling. */
    internal suspend fun finishBands(bookId: Long, last: Int, whole: Boolean, boundaryChapter: Int,
        boundaryEnd: Int, revision: String) = withContext(Dispatchers.IO) {
        var width = 8
        while ((last+1) % width == 0 && width <= 32768) {
            currentCoroutineContext().ensureActive()
            val first = last+1-width
            suspend fun scopeNow(): ReadingScope {
                val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: error("书籍已移除")
                require(library.bookTextRevision(bookId)==revision) { "正文已变化，区间未保存" }
                return if (whole) ReadingScope.WholeBook else ReadingScope.upto(boundaryChapter,boundaryEnd)
                    .intersect(ReadingScope.uptoProgress(book))
            }
            val scope = scopeNow()
            val entries = dao.range(bookId,first,last)
            val visible = entries.mapNotNull { ChapterKnowledgeCodec.visible(it,scope,revision) }
            // Never combine an incomplete chapter into an ostensibly complete block.
            if (visible.size != width || visible.any { v ->
                    library.getChapter(bookId,v.entry.chapterIndex)?.charCount != v.entry.sourceEnd
                }) break
            val leaves = visible.map(StoryMap::from)
            val signature = StoryMap.fingerprint(leaves)
            val host = visible.last()
            val existing = host.content.bands.firstOrNull { it.first == first && it.last == last && it.fingerprint == signature }
            if (existing == null) {
                val children = if (width == 8) leaves.map { leaf ->
                    "〔第${leaf.chapter+1}章〕"+leaf.outline+"\n核对过的关键事实："+leaf.facts.take(6).joinToString("；"){ it.text }
                } else {
                    val byChapter = leaves.associateBy { it.chapter }
                    leaves.chunked(width/8).map { child ->
                        val b=child.last().bands.firstOrNull { it.first==child.first().chapter && it.last==child.last().chapter && StoryMap.validBand(it,byChapter) }
                            ?: return@withContext
                        "〔${b.first+1}–${b.last+1}章〕"+b.overview
                    }
                }
                val digest = agent.composeBand(clients.forRole(ModelRole.CHEAP),first,last,children) {
                    val bound=scopeNow()
                    require(bound.allowsChunk(last,0,host.entry.sourceEnd)) { "已读范围已缩小" }
                }
                BookContentMutation.withBook(bookId) {
                    val bound=scopeNow()
                    if (!bound.allowsChunk(last,0,host.entry.sourceEnd)) return@withBook
                    val now = dao.range(bookId,first,last).mapNotNull { ChapterKnowledgeCodec.visible(it,bound,revision) }
                    if (now.size!=width || StoryMap.fingerprint(now.map(StoryMap::from))!=signature) return@withBook
                    val latest=now.last()
                    val next=latest.content.copy(bands=latest.content.bands.filterNot { it.first==first && it.last==last } +
                        StoryBand(first,last,signature,digest))
                    dao.updateBands(bookId,last,revision,latest.entry.contentJson,ChapterKnowledgeCodec.encode(next),System.currentTimeMillis())
                }
            }
            width *= 8
        }
    }

    suspend fun generate(plan: KnowledgeGenerationPlan, onProgress: (Int, Int) -> Unit = { _, _ -> }): ChapterKnowledgeEntity {
        val key = plan.source.bookId to plan.source.chapterIndex
        check(generating.add(key)) { "这一章正在生成" }
        try {
            val source = plan.source
            val results = mutableListOf<ChapterKnowledge>()
            for ((index, part) in plan.parts.withIndex()) {
                validate(source)
                onProgress(index + 1, plan.requestCount)
                val result = agent.extract(plan, part) { validate(source) }
                validate(source)
                results += result
            }
            val content = ChapterKnowledgeCodec.merge(results).let { merged ->
                if (results.size == 1) merged else {
                    var level = results.toList()
                    var done = results.size
                    while (level.size > 1) {
                        val intermediate = level.size > 8
                        level = level.chunked(8).map { group ->
                            if (group.size == 1) group.single()
                            else {
                                onProgress(++done, plan.requestCount)
                                val outline = agent.composeChapter(plan, group, intermediate) { validate(source) }
                                group.first().copy(outline = outline)
                            }
                        }
                    }
                    merged.copy(outline = level.single().outline)
                }
            }
            val entry = ChapterKnowledgeEntity(source.bookId, source.chapterIndex, source.revision, source.text.length,
                ChapterKnowledgeCodec.hash(source.text),
                ChapterKnowledgeCodec.hash("${plan.model.provider.id}|${plan.model.provider.baseUrl}|${plan.model.modelName}|${plan.model.options}"),
                plan.modelLabel, ChapterKnowledgeCodec.PROMPT_VERSION, ChapterKnowledgeCodec.encode(content), System.currentTimeMillis())
            // One atomic replacement, after every part has succeeded and the source is still valid.
            return withContext(Dispatchers.IO) { BookContentMutation.withBook(source.bookId) {
                validateLocked(source)
                database.withTransaction { dao.save(entry) }
                entry
            } }
        } finally { generating.remove(key) }
    }

    suspend fun locate(entry: ChapterKnowledgeEntity, fact: KnowledgeFact): Pair<Int, Int> = withContext(Dispatchers.IO) {
        BookContentMutation.withBook(entry.bookId) {
            val book = library.getBook(entry.bookId)?.takeIf { it.removedAt == 0L } ?: error("原书已移除，无法核对")
            val chapter = library.getChapter(entry.bookId, entry.chapterIndex) ?: error("原章节不存在")
            require(ChapterKnowledgeCodec.visible(entry, ReadingScope.uptoProgress(book), library.bookTextRevision(entry.bookId)) != null) {
                "阅读范围或正文已变化，请重新整理"
            }
            val text = library.readChapterTextStrict(entry.bookId, chapter)
            require(entry.sourceEnd <= text.length && ChapterKnowledgeCodec.hash(text.take(entry.sourceEnd)) == entry.sourceHash) { "正文已变化，请重新整理" }
            require(fact.start >= 0 && fact.end <= entry.sourceEnd && fact.end > fact.start && text.substring(fact.start, fact.end) == fact.quote) { "无法核对这条原文" }
            entry.chapterIndex to fact.start
        }
    }

    suspend fun delete(bookId: Long, chapterIndex: Int) {
        val key = bookId to chapterIndex
        check(generating.add(key)) { "请先停止这一章的生成" }
        try { dao.delete(bookId, chapterIndex) } finally { generating.remove(key) }
    }

    private suspend fun validate(source: KnowledgeSource) = withContext(Dispatchers.IO) {
        BookContentMutation.withBook(source.bookId) { validateLocked(source) }
    }

    private suspend fun validateLocked(source: KnowledgeSource) {
        val book = library.getBook(source.bookId)?.takeIf { it.removedAt == 0L } ?: error("原书已移除，本次整理已取消")
        require(source.wholeBookConsent || ReadingScope.uptoProgress(book).allowsChunk(source.chapterIndex, 0, source.text.length)) { "已读范围已重置，本次整理已取消" }
        require(library.bookTextRevision(source.bookId) == source.revision) { "正文已变化，请重新整理" }
    }

}
