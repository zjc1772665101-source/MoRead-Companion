package com.mozhi.reader.ai.knowledge

import androidx.room.withTransaction
import com.mozhi.reader.ai.client.AiClientFactory
import com.mozhi.reader.ai.client.AiJson
import com.mozhi.reader.ai.client.ResolvedChatClient
import com.mozhi.reader.core.database.MoReadDatabase
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.ChapterKnowledgeEntity
import com.mozhi.reader.core.database.entity.ModelRole
import com.mozhi.reader.core.library.BookContentMutation
import com.mozhi.reader.core.library.LibraryRepository
import com.mozhi.reader.core.retrieval.LiveReadingCursor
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

internal class OutlineAheadOfCursor : IllegalStateException()

data class KnowledgeSnapshot(val book: BookEntity? = null, val chapters: List<VisibleChapterKnowledge> = emptyList(),
    val staleChapters: Int = 0, val readingScope: ReadingScope? = null)

data class BookStoryCoverage(
    val total: Int = 0,
    val complete: Int = 0,
    val partial: Int = 0,
    val availableAtCursor: Int = 0,
    val stale: Int = 0
)

data class KnowledgeSource(
    val bookId: Long, val bookTitle: String, val chapterIndex: Int, val chapterTitle: String,
    val text: String, val chapterLength: Int, val revision: String,
    internal val wholeBookConsent: Boolean = false,
    internal val mapPreparation: Boolean = false,
    internal val manualOutlineAtPreview: String? = null
) {
    val partial: Boolean get() = text.length < chapterLength
}

class KnowledgeGenerationPlan internal constructor(val source: KnowledgeSource, internal val model: ResolvedChatClient?) {
    internal val localSource = if (source.mapPreparation) ChapterKnowledgeCodec.localSourceOnly(source.text) else null
    internal val parts = if (localSource != null) emptyList() else
        ChapterKnowledgeCodec.parts(source.text, enforceChapterLimit = !source.mapPreparation).filter { it.text.isNotBlank() }
    val requestCount: Int get() = parts.count { !source.mapPreparation || ChapterKnowledgeCodec.localSourceOnly(it.text) == null } + mergeCalls(parts.size)
    companion object {
        /** Small bounded groups even when an imported TXT is one enormous chapter. */
        internal fun mergeCalls(count: Int): Int {
            var size = count; var calls = 0
            while (size > 1) { calls += size / 8 + if (size % 8 >= 2) 1 else 0; size = (size + 7) / 8 }
            return calls
        }
    }
    val maximumRequests: Int get() = requestCount * 2
    val modelLabel: String get() = model?.modelName ?: "本地原文"
}

@Singleton
class ChapterKnowledgeRepository @Inject constructor(
    private val library: LibraryRepository,
    private val database: MoReadDatabase,
    private val clients: AiClientFactory,
    private val agent: ChapterKnowledgeAgent,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
    private val verifiedSources: StoryMemoryShelf = StoryMemoryShelf(library,database)
) {
    private val dao get() = database.chapterKnowledgeDao()
    private val generating = ConcurrentHashMap.newKeySet<Pair<Long, Int>>()
    internal suspend fun mapRoutes() = buildList {
        add(clients.routeInfo(com.mozhi.reader.ai.client.AiTask.MAP))
        try {
            add(clients.routeInfo(com.mozhi.reader.ai.client.AiTask.BAND))
        } catch (_: com.mozhi.reader.ai.client.AiClientException.NotConfigured) {
            // A removed override for optional digests must not block chapter preprocessing.
        }
    }

    internal suspend fun mapPolicy(): MapBatchPolicy {
        val (output, thinking) = clients.mapBudget()
        return com.mozhi.reader.ai.client.AiTask.mapBatch(context).copy(
            outputTokens = output ?: KnowledgeJsonRequest.DEFAULT_MAX_TOKENS, thinking = thinking)
    }

    /** Count real valid rows, independent of old task runs; never expose unread contents. */
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun observeCoverage(bookId: Long): Flow<BookStoryCoverage> =
        combine(library.observeBook(bookId), library.observeChapters(bookId), dao.observe(bookId)) { book, chapters, rows ->
            Triple(book, chapters, rows)
        }.mapLatest { (book, chapters, rows) -> withContext(Dispatchers.IO) {
            if (book == null || book.removedAt != 0L) return@withContext BookStoryCoverage()
            val nonEmpty = chapters.filter { it.charCount > 0 }.associateBy { it.chapterIndex }
            if (rows.isEmpty()) return@withContext BookStoryCoverage(total = nonEmpty.size)
            val revision = library.bookTextRevision(bookId)
            val cursor = com.mozhi.reader.core.retrieval.LiveReadingCursor.scope(book)
            val valid = buildList {
                for (row in rows) {
                    currentCoroutineContext().ensureActive()
                    if (row.chapterIndex !in nonEmpty) continue
                    val visible = ChapterKnowledgeCodec.visible(row, ReadingScope.WholeBook, revision) ?: continue
                    if (verifiedSources.isVerified(visible, ReadingScope.WholeBook)) add(visible)
                }
            }
            val complete = valid.count { it.entry.sourceEnd == nonEmpty[it.entry.chapterIndex]?.charCount }
            BookStoryCoverage(nonEmpty.size, complete, valid.size-complete,
                valid.count { ChapterKnowledgeCodec.allowsSource(cursor,it.entry.chapterIndex,it.entry.sourceEnd) },
                rows.count { it.chapterIndex in nonEmpty }-valid.size)
        } }

    /** Chapters with verified complete knowledge that [previewForMap] will reuse without billing again. */
    internal suspend fun verifiedCompleteChapters(
        bookId: Long,
        chapters: List<com.mozhi.reader.core.database.entity.ChapterEntity>
    ): Set<Int> = withContext(Dispatchers.IO) {
        if (chapters.isEmpty()) return@withContext emptySet()
        val byIndex = chapters.associateBy { it.chapterIndex }
        val last = chapters.maxOf { it.chapterIndex }
        val rows = dao.range(bookId, 0, last)
        buildSet {
            for (row in rows) {
                currentCoroutineContext().ensureActive()
                val chapter = byIndex[row.chapterIndex] ?: continue
                val visible = ChapterKnowledgeCodec.visible(row, ReadingScope.WholeBook, row.sourceRevision) ?: continue
                if (!visible.content.userEdited && row.sourceEnd != chapter.charCount) continue
                if (visible.content.batchEnd != null && row.sourceRevision != library.bookTextRevision(bookId)) continue
                val raw = library.readChapterTextStrict(bookId, chapter)
                if (row.sourceEnd <= raw.length && ChapterKnowledgeCodec.hash(raw.take(row.sourceEnd)) == row.sourceHash)
                    add(row.chapterIndex)
            }
        }
    }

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

    suspend fun visibleRecap(bookId: Long): KnowledgeSnapshot = withContext(Dispatchers.IO) {
        BookContentMutation.withBook(bookId) {
            val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: return@withBook KnowledgeSnapshot()
            val scope = LiveReadingCursor.scope(book)
            val revision = library.bookTextRevision(bookId)
            val rows = dao.range(bookId, 0, scope.maxChapterIndex)
                .mapNotNull { ChapterKnowledgeCodec.visible(it, scope, revision) }
                .filter { verifiedSources.isVerified(it, scope) }
            val latest = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: return@withBook KnowledgeSnapshot()
            val bound = scope.intersect(LiveReadingCursor.scope(latest))
            KnowledgeSnapshot(latest, rows.mapNotNull { it.within(bound) },
                readingScope = bound)
        }
    }

    suspend fun saveManualOutline(bookId: Long, chapterIndex: Int, outline: String): ChapterKnowledgeEntity = withContext(Dispatchers.IO) {
        BookContentMutation.withBook(bookId) {
            val key = bookId to chapterIndex
            check(generating.add(key))
            try {
                val clean = outline.trim()
                require(clean.length in 1..4000)
                val book = requireNotNull(library.getBook(bookId)?.takeIf { it.removedAt == 0L })
                val scope = LiveReadingCursor.scope(book)
                require(scope.allowsChapter(chapterIndex))
                val chapter = requireNotNull(library.getChapter(bookId, chapterIndex))
                val raw = library.readChapterTextStrict(bookId, chapter)
                val body = scope.readableText(chapterIndex, raw)
                require(body.isNotBlank())
                val revision = library.bookTextRevision(bookId)
                val hash = ChapterKnowledgeCodec.hash(body)
                val stored = dao.get(bookId, chapterIndex)
                // Each chapter has a single row. A rewind must not replace a still-valid longer
                // recap with a new prefix, even when that longer recap is hidden by spoiler rules.
                if (stored != null && stored.sourceEnd > body.length && stored.sourceEnd <= raw.length &&
                    stored.sourceHash == ChapterKnowledgeCodec.hash(raw.take(stored.sourceEnd))) {
                    throw OutlineAheadOfCursor()
                }
                val existing = stored?.takeIf { it.sourceEnd == body.length && it.sourceHash == hash }
                    ?.let { ChapterKnowledgeCodec.visible(it, scope, it.sourceRevision) }
                val content = (existing?.content?.takeIf { it.batchEnd == null } ?: ChapterKnowledge(emptyList())).copy(
                    outline = clean, localSourceOnly = false, userEdited = true, bands = emptyList(), brief = "")
                val entry = ChapterKnowledgeEntity(bookId, chapterIndex, revision, body.length, hash,
                    existing?.entry?.modelKey ?: "user-edited", existing?.entry?.modelLabel ?: context.getString(com.mozhi.reader.R.string.manual_label),
                    ChapterKnowledgeCodec.PROMPT_VERSION, ChapterKnowledgeCodec.encode(content), System.currentTimeMillis())
                require(ChapterKnowledgeCodec.allowsSource(LiveReadingCursor.scope(book), chapterIndex, body.length))
                dao.save(entry)
                entry
            } finally { generating.remove(key) }
        }
    }

    /** Local preview only. Selecting a tab or a chapter never makes a paid model request. */
    suspend fun preview(bookId: Long, chapterIndex: Int): KnowledgeGenerationPlan = withContext(Dispatchers.IO) {
        val source = BookContentMutation.withBook(bookId) {
            val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: error("书籍正文已移除")
            val scope = LiveReadingCursor.scope(book)
            require(scope.allowsChapter(chapterIndex)) { "这一章还没有读到" }
            val chapter = library.getChapter(bookId, chapterIndex) ?: error("章节不存在")
            val body = scope.readableText(chapterIndex, library.readChapterTextStrict(bookId, chapter))
            require(body.isNotBlank()) { "这一章还没有读到正文" }
            require(body.length <= ChapterKnowledgeCodec.MAX_SOURCE_CHARS) { "本章已读内容超过 60000 字，暂不支持一次整理" }
            val saved = dao.get(bookId, chapterIndex)
            val revision = library.bookTextRevision(bookId)
            val existing = saved?.let { ChapterKnowledgeCodec.visible(it, ReadingScope.WholeBook, revision) }
            if (existing != null && existing.entry.sourceEnd > body.length &&
                verifiedSources.isVerified(existing, ReadingScope.WholeBook)) {
                error("完整章节已提前整理，读到相应位置后会自动解锁。无需重复生成。")
            }
            KnowledgeSource(bookId, book.title, chapterIndex, chapter.title, body, chapter.charCount, revision,
                manualOutlineAtPreview = existing?.content?.takeIf { it.userEdited }?.outline)
        }
        KnowledgeGenerationPlan(source, clients.forRole(ModelRole.CHEAP, com.mozhi.reader.ai.client.AiTask.OUTLINE))
    }

    /** Explicit map-builder entry point only. Never used to resolve a prompt's spoiler scope. */
    internal suspend fun previewForMap(bookId: Long, index: Int, whole: Boolean, boundaryChapter: Int,
        boundaryEnd: Int, expectedRevision: String): KnowledgeGenerationPlan? = withContext(Dispatchers.IO) {
        val source = BookContentMutation.withBook(bookId) {
            val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: error("书籍已移除")
            BookMapPass.confirmedRevision(expectedRevision,library.bookTextRevision(bookId))
            if (!whole && !ReadingScope.uptoProgress(book).contains(ReadingScope.upto(boundaryChapter,boundaryEnd))) throw BookMapConsentChanged()
            val allowed = if (whole) ReadingScope.WholeBook else
                ReadingScope.upto(boundaryChapter, boundaryEnd).intersect(ReadingScope.uptoProgress(book))
            val chapter = library.getChapter(bookId, index) ?: error("找不到第 ${index+1} 章")
            if (!allowed.allowsChapter(index)) return@withBook null
            val raw = library.readChapterTextStrict(bookId, chapter)
            val body = allowed.readableText(index, raw)
            // Only a fully covered empty chapter is a valid source node, never an unread prefix.
            if (body.isEmpty() && raw.isNotEmpty()) return@withBook null
            val saved = dao.get(bookId, index)
            val cached = saved?.let { ChapterKnowledgeCodec.visible(it, ReadingScope.WholeBook, it.sourceRevision) }
            if (saved != null && cached != null && saved.sourceEnd <= raw.length &&
                (cached.content.batchEnd == null || saved.sourceRevision == expectedRevision) &&
                (saved.sourceEnd >= body.length || cached.content.userEdited) &&
                ChapterKnowledgeCodec.hash(raw.take(saved.sourceEnd)) == saved.sourceHash) {
                if (saved.sourceRevision != expectedRevision) dao.save(saved.copy(sourceRevision = expectedRevision))
                if (cached.content.userEdited && saved.sourceEnd < body.length) currentCoroutineContext()[MapRun]?.partialEdit = true
                return@withBook null
            }
            KnowledgeSource(bookId, book.title, index, chapter.title, body, raw.length, expectedRevision, whole, mapPreparation = true)
        }
        source?.let { KnowledgeGenerationPlan(it, if (ChapterKnowledgeCodec.localSourceOnly(it.text) != null) null else clients.forRole(ModelRole.CHEAP, com.mozhi.reader.ai.client.AiTask.MAP)) }
    }

    /** The smallest discussion budget is 2000 characters, 62% reserved for chronology. */
    internal suspend fun needsBands(bookId: Long, stop: Int, end: Int, whole: Boolean, revision: String): Boolean {
        val scope = if (whole) ReadingScope.WholeBook else ReadingScope.upto(stop, end)
        var size = 0
        for (entry in dao.range(bookId, 0, stop)) {
            val row = ChapterKnowledgeCodec.visible(entry, scope, revision) ?: continue
            size += row.content.readableOutline.length + 6
            if (size > 1240) return true
        }
        return false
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
                BookMapPass.confirmedRevision(revision,library.bookTextRevision(bookId))
                if (!whole && !ReadingScope.uptoProgress(book).contains(ReadingScope.upto(boundaryChapter,boundaryEnd))) throw BookMapConsentChanged()
                return if (whole) ReadingScope.WholeBook else ReadingScope.upto(boundaryChapter,boundaryEnd)
                    .intersect(ReadingScope.uptoProgress(book))
            }
            val scope = scopeNow()
            val entries = dao.range(bookId,first,last)
            // Even on a whole-book run the model only receives material visible at THIS band's end.
            // A cached batch spanning later chapters contributes its own chapter's verbatim evidence.
            fun bandScope(s: ReadingScope) = s.intersect(ReadingScope.upto(last, Int.MAX_VALUE))
            val visible = entries.mapNotNull { ChapterKnowledgeCodec.visible(it, bandScope(scope), revision) }
            // Never combine an incomplete chapter into an ostensibly complete block.
            if (visible.size != width || visible.any { v ->
                    val chapter = library.getChapter(bookId,v.entry.chapterIndex) ?: return@any true
                    if (chapter.charCount != v.entry.sourceEnd) return@any true
                    val raw = library.readChapterTextStrict(bookId,chapter)
                    ChapterKnowledgeCodec.hash(raw) != v.entry.sourceHash || v.excerptsOnly &&
                        v.content.summary.any { !raw.regionMatches(it.start, it.quote, 0, it.quote.length) }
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
                val digest = agent.composeBand(clients.forRole(ModelRole.CHEAP, com.mozhi.reader.ai.client.AiTask.BAND),first,last,children) {
                    val bound=scopeNow()
                    require(ChapterKnowledgeCodec.allowsSource(bound,last,host.entry.sourceEnd)) { "已读范围已缩小" }
                }
                BookContentMutation.withBook(bookId) {
                    val bound=scopeNow()
                    if (!ChapterKnowledgeCodec.allowsSource(bound,last,host.entry.sourceEnd)) return@withBook
                    val now = dao.range(bookId,first,last).mapNotNull { ChapterKnowledgeCodec.visible(it,bandScope(bound),revision) }
                    if (now.size!=width || StoryMap.fingerprint(now.map(StoryMap::from))!=signature) return@withBook
                    val latest=now.last()
                    // Only append the digest. Never replace the saved complete chapter with its
                    // spoiler-safe presentation (nor expose the unfiltered payload to the model).
                    val persisted = AiJson.decodeFromString<ChapterKnowledge>(latest.entry.contentJson)
                    val next=persisted.copy(bands=persisted.bands.filterNot { it.first==first && it.last==last } +
                        StoryBand(first,last,signature,digest))
                    dao.updateBands(bookId,last,revision,latest.entry.contentJson,ChapterKnowledgeCodec.encode(next),System.currentTimeMillis())
                }
            }
            width *= 8
        }
    }

    /** Reserve only this request. A completed row can be edited while the stream continues. */
    internal suspend fun generateMapBatch(plans: List<KnowledgeGenerationPlan>,
        completed: suspend (Int) -> Unit) {
        if (plans.isEmpty()) return
        val stats = currentCoroutineContext()[MapRun]
        val first = plans.first().source
        require(plans.all { it.source.mapPreparation && it.source.bookId == first.bookId &&
            it.source.revision == first.revision && it.source.wholeBookConsent == first.wholeBookConsent })
        require(plans.zipWithNext().all { (a,b) -> a.source.chapterIndex < b.source.chapterIndex })
        if (plans.size == 1) {
            generate(plans.single())
            completed(first.chapterIndex)
            return
        }
        require(plans.all { it.parts.size == 1 && it.model != null && it.source.text.length <= ChapterKnowledgeCodec.PART_CHARS })
        val held = mutableSetOf<Pair<Long,Int>>()
        fun release(plan: KnowledgeGenerationPlan) {
            val key = first.bookId to plan.source.chapterIndex
            if (held.remove(key)) generating.remove(key)
        }
        val missing: List<KnowledgeGenerationPlan>
        try {
            val ready = mutableListOf<KnowledgeGenerationPlan>()
            for (plan in plans) {
                val source = plan.source
                val key = source.bookId to source.chapterIndex
                check(generating.add(key)) { "这一章正在生成" }
                held.add(key)
                if (existingFor(plan) == null) ready.add(plan) else {
                    release(plan)
                    completed(source.chapterIndex)
                }
            }
            if (ready.size < 2) {
                ready.forEach { release(it) }
                return generateMapBatch(ready, completed)
            }
            val last = ready.last().source
            missing = agent.extractBatch(ready, { validate(last) }) { plan, content ->
                val source = plan.source
                val entry = entryFor(plan, content)
                BookContentMutation.withBook(source.bookId) {
                    validateLocked(last)
                    database.withTransaction { dao.save(entry) }
                }
                release(plan)
                completed(source.chapterIndex)
            }
            if (missing.isNotEmpty()) stats?.shrink(ready.size)
        } finally {
            held.forEach { generating.remove(it) }
        }
        if (missing.isEmpty()) return
        // A partial response never causes a replay of already verified chapters.
        val width = maxOf(1, minOf(plans.size / 2, stats?.batchCap ?: Int.MAX_VALUE))
        for (group in missing.chunked(width)) {
            currentCoroutineContext().ensureActive()
            stats?.retry(backoff = false)
            generateMapBatch(group, completed)
        }
    }

    private suspend fun existingFor(plan: KnowledgeGenerationPlan): ChapterKnowledgeEntity? {
        val source = plan.source
        return withContext(Dispatchers.IO) {
            BookContentMutation.withBook(source.bookId) {
                validateLocked(source)
                val saved = dao.get(source.bookId,source.chapterIndex)
                val v = saved?.let { ChapterKnowledgeCodec.visible(it, ReadingScope.WholeBook, source.revision) }
                if (!source.mapPreparation && v?.content?.userEdited == true) {
                    check(v.content.outline == source.manualOutlineAtPreview) { context.getString(com.mozhi.reader.R.string.recap_changed) }
                }
                if (v != null && (source.mapPreparation && (v.content.userEdited || v.entry.sourceEnd >= source.text.length) ||
                        v.entry.sourceEnd > source.text.length) && verifiedSources.isVerified(v,ReadingScope.WholeBook))
                    v.entry else null
            }
        }
    }

    private fun entryFor(plan: KnowledgeGenerationPlan, content: ChapterKnowledge): ChapterKnowledgeEntity {
        val source = plan.source
        return ChapterKnowledgeEntity(source.bookId, source.chapterIndex, source.revision, source.text.length,
            ChapterKnowledgeCodec.hash(source.text),
            plan.model?.let { ChapterKnowledgeCodec.hash("${it.provider.id}|${it.provider.baseUrl}|${it.modelName}|${it.options}") } ?: "local-source",
            plan.modelLabel, ChapterKnowledgeCodec.PROMPT_VERSION, ChapterKnowledgeCodec.encode(content), System.currentTimeMillis())
    }

    suspend fun generate(plan: KnowledgeGenerationPlan, onProgress: (Int, Int) -> Unit = { _, _ -> }): ChapterKnowledgeEntity {
        val key = plan.source.bookId to plan.source.chapterIndex
        BookContentMutation.withBook(plan.source.bookId) {
            check(generating.add(key)) { "这一章正在生成" }
        }
        try {
            val source = plan.source
            // Another entry point may have completed this chapter after preview, before this call.
            val existing = existingFor(plan)
            if (existing != null) {
                require(source.mapPreparation || existing.sourceEnd <= source.text.length) { "完整章节已提前整理，读到相应位置后解锁。" }
                return existing
            }
            val results = mutableListOf<ChapterKnowledge>()
            val cache = if (plan.parts.size > 1 && source.mapPreparation)
                MapPartCache(context.cacheDir, plan) else null
            var finishedRequests = 0
            for (part in plan.parts) {
                validate(source)
                val localPart = if (source.mapPreparation) ChapterKnowledgeCodec.localSourceOnly(part.text) else null
                val result = localPart ?: cache?.read(part) ?: run {
                    onProgress(++finishedRequests, plan.requestCount)
                    agent.extract(plan, part) { validate(source) }.also { value ->
                        validate(source)
                        cache?.write(part, value)
                    }
                }
                validate(source)
                results += result
            }
            val content = plan.localSource ?: ChapterKnowledgeCodec.merge(results).let { merged ->
                if (results.size == 1) merged else {
                    var level = results.toList()
                    var done = finishedRequests
                    while (level.size > 1) {
                        val intermediate = level.size > 8
                        level = level.chunked(8).map { group ->
                            if (group.size == 1) group.single()
                            else {
                                onProgress(++done, plan.requestCount)
                                val (outline, brief) = agent.composeChapter(plan, group, intermediate) { validate(source) }
                                group.first().copy(outline = outline, brief = brief)
                            }
                        }
                    }
                    merged.copy(outline = level.single().outline, brief = level.single().brief)
                }
            }
            val entry = entryFor(plan, content)
            // One atomic replacement, after every part has succeeded and the source is still valid.
            return withContext(Dispatchers.IO) { BookContentMutation.withBook(source.bookId) {
                validateLocked(source)
                database.withTransaction { dao.save(entry) }
                cache?.complete()
                entry
            } }
        } finally { generating.remove(key) }
    }

    suspend fun locate(entry: ChapterKnowledgeEntity, fact: KnowledgeFact): Pair<Int, Int> = withContext(Dispatchers.IO) {
        BookContentMutation.withBook(entry.bookId) {
            val book = library.getBook(entry.bookId)?.takeIf { it.removedAt == 0L } ?: error("原书已移除，无法核对")
            val chapter = library.getChapter(entry.bookId, entry.chapterIndex) ?: error("原章节不存在")
            val revision = library.bookTextRevision(entry.bookId)
            require(ChapterKnowledgeCodec.visible(entry, LiveReadingCursor.scope(book), revision) != null) {
                "阅读范围或正文已变化，请重新整理"
            }
            val text = library.readChapterTextStrict(entry.bookId, chapter)
            require(entry.sourceEnd <= text.length && ChapterKnowledgeCodec.hash(text.take(entry.sourceEnd)) == entry.sourceHash) { "正文已变化，请重新整理" }
            require(fact.start >= 0 && fact.end <= entry.sourceEnd && fact.end > fact.start && text.substring(fact.start, fact.end) == fact.quote) { "无法核对这条原文" }
            // Disk verification can suspend; use the most recent viewport before dispatching a jump.
            val latest = library.getBook(entry.bookId)?.takeIf { it.removedAt == 0L } ?: error("原书已移除，无法核对")
            require(LiveReadingCursor.scope(latest).allowsChunk(entry.chapterIndex, fact.start, fact.end)) {
                context.getString(com.mozhi.reader.R.string.recap_position_changed)
            }
            entry.chapterIndex to fact.start
        }
    }

    suspend fun delete(bookId: Long, chapterIndex: Int) {
        val key = bookId to chapterIndex
        check(generating.add(key)) { "请先停止这一章的生成" }
        try { BookContentMutation.withBook(bookId) { dao.delete(bookId, chapterIndex) } } finally { generating.remove(key) }
    }

    private suspend fun validate(source: KnowledgeSource) = withContext(Dispatchers.IO) {
        BookContentMutation.withBook(source.bookId) { validateLocked(source) }
    }

    private suspend fun validateLocked(source: KnowledgeSource) {
        val book = library.getBook(source.bookId)?.takeIf { it.removedAt == 0L } ?: error("原书已移除，本次整理已取消")
        val scope = if (source.mapPreparation) ReadingScope.uptoProgress(book) else LiveReadingCursor.scope(book)
        require(source.wholeBookConsent || ChapterKnowledgeCodec.allowsSource(scope,source.chapterIndex,source.text.length)) { "已读范围已重置，本次整理已取消" }
        require(library.bookTextRevision(source.bookId) == source.revision) { "正文已变化，请重新整理" }
    }

}
