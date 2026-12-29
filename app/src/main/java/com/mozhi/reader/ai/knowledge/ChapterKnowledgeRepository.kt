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
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.mapLatest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.withContext

internal class OutlineAheadOfCursor(message: String? = null) : IllegalStateException(message)

/** Only coordinates of an existing recap; this never contains its hidden prose or terms. */
data class RecapBoundary(val sourceEnd: Int, val batchEnd: Int? = null, val batchOffset: Int = 0) {
    fun locked(scope: ReadingScope, chapter: Int): Boolean =
        !ChapterKnowledgeCodec.allowsSource(scope,chapter,sourceEnd) ||
            batchEnd?.let { !scope.allowsPosition(it,batchOffset) } == true
}

internal fun VisibleChapterKnowledge.boundary() = RecapBoundary(entry.sourceEnd,content.batchEnd,content.batchOffset)

data class KnowledgeSnapshot(val book: BookEntity? = null, val chapters: List<VisibleChapterKnowledge> = emptyList(),
    val staleChapters: Int = 0, val readingScope: ReadingScope? = null,
    val recapBoundaries: Map<Int,RecapBoundary> = emptyMap()) {
    internal fun lockedRecaps(scope: ReadingScope?): Set<Int> {
        if (scope == null) return emptySet()
        val coordinates = chapters.associate { it.entry.chapterIndex to it.boundary() } + recapBoundaries
        return coordinates.mapNotNullTo(mutableSetOf()) { (chapter,boundary) ->
            chapter.takeIf { scope.allowsChapter(it) && boundary.locked(scope,it) }
        } + chapters.filter { it.excerptsOnly && scope.allowsChapter(it.entry.chapterIndex) &&
            it.entry.chapterIndex !in recapBoundaries }.map { it.entry.chapterIndex }
    }
}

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
    internal val manualOutlineAtPreview: String? = null,
    internal val automaticMap: Boolean = false
) {
    val partial: Boolean get() = text.length < chapterLength
}

class KnowledgeGenerationPlan internal constructor(val source: KnowledgeSource, internal val model: ResolvedChatClient?,
    internal val isolatedBase: ChapterKnowledgeEntity? = null, internal val replacement: MapIssue? = null) {
    internal val localSource = if (source.mapPreparation) ChapterKnowledgeCodec.localSourceOnly(source.text) else null
    internal val parts = if (localSource != null) emptyList() else
        ChapterKnowledgeCodec.parts(source.text, enforceChapterLimit = !source.mapPreparation && isolatedBase == null && replacement == null).filter { it.text.isNotBlank() }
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
        val task = com.mozhi.reader.ai.client.AiTask
        return MapPreset.from(task.mapPreset(context)).policy(task.mapBatch(context), task.mapLimit(context)).copy(
            outputTokens = output, thinking = thinking)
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
                valid.count { !it.boundary().locked(cursor,it.entry.chapterIndex) },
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
        val rows = dao.range(bookId, chapters.minOf { it.chapterIndex }, last)
        val revision = library.bookTextRevision(bookId)
        buildSet {
            for (row in rows) {
                currentCoroutineContext().ensureActive()
                val chapter = byIndex[row.chapterIndex] ?: continue
                val visible = ChapterKnowledgeCodec.visible(row, ReadingScope.WholeBook, row.sourceRevision) ?: continue
                if (!visible.content.userEdited && row.sourceEnd != chapter.charCount) continue
                if (visible.content.batchEnd != null && row.sourceRevision != revision) continue
                val raw = library.readChapterTextStrict(bookId, chapter)
                if (row.sourceEnd <= raw.length && ChapterKnowledgeCodec.hash(raw.take(row.sourceEnd)) == row.sourceHash &&
                    visible.content.evidence().all { raw.regionMatches(it.start,it.quote,0,it.quote.length) })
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
                val eligible = rows.filter { scope.allowsChapter(it.chapterIndex) }.mapNotNull {
                    ChapterKnowledgeCodec.visible(it,ReadingScope.WholeBook,revision)
                }.filter {
                    currentCoroutineContext().ensureActive()
                    !it.boundary().locked(scope,it.entry.chapterIndex) || verifiedSources.isVerified(it,ReadingScope.WholeBook)
                }
                val visible = eligible.mapNotNull { it.within(scope) }
                KnowledgeSnapshot(book, visible, rows.size - visible.size,
                    recapBoundaries = eligible.associate { it.entry.chapterIndex to it.boundary() })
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
                // One durable row per chapter. A hidden longer recap or cross-chapter
                // interpretation must not be replaced just because only its safe excerpt is shown.
                if (isProtected(stored,scope,revision,raw)) throw lockedOutline()
                val existing = stored?.takeIf { it.sourceEnd == body.length && it.sourceHash == hash }
                    ?.let { ChapterKnowledgeCodec.visible(it, scope, it.sourceRevision) }
                val content = (existing?.content?.takeIf { it.batchEnd == null } ?: ChapterKnowledge(emptyList())).copy(
                    outline = clean, localSourceOnly = false, userEdited = true, bands = emptyList(), brief = "")
                val entry = ChapterKnowledgeEntity(bookId, chapterIndex, revision, body.length, hash,
                    existing?.entry?.modelKey ?: "user-edited", existing?.entry?.modelLabel ?: context.getString(com.mozhi.reader.R.string.manual_label),
                    ChapterKnowledgeCodec.PROMPT_VERSION, ChapterKnowledgeCodec.encode(content), System.currentTimeMillis())
                val latest = requireNotNull(library.getBook(bookId)?.takeIf { it.removedAt == 0L })
                if (!ChapterKnowledgeCodec.allowsSource(LiveReadingCursor.scope(latest),chapterIndex,body.length)) throw lockedOutline()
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
            val raw = library.readChapterTextStrict(bookId,chapter)
            val body = scope.readableText(chapterIndex,raw)
            require(body.isNotBlank()) { "这一章还没有读到正文" }
            require(body.length <= ChapterKnowledgeCodec.MAX_SOURCE_CHARS) { "本章已读内容超过 60000 字，暂不支持一次整理" }
            val saved = dao.get(bookId, chapterIndex)
            val revision = library.bookTextRevision(bookId)
            val existing = saved?.let { ChapterKnowledgeCodec.visible(it, ReadingScope.WholeBook, revision) }
            if (isProtected(saved,scope,revision,raw)) throw lockedOutline()
            KnowledgeSource(bookId, book.title, chapterIndex, chapter.title, body, chapter.charCount, revision,
                manualOutlineAtPreview = existing?.content?.takeIf { it.userEdited }?.outline)
        }
        KnowledgeGenerationPlan(source, clients.forRole(ModelRole.CHEAP, com.mozhi.reader.ai.client.AiTask.OUTLINE))
    }

    /** Explicit map-builder entry point only. Never used to resolve a prompt's spoiler scope. */
    internal suspend fun previewForMap(bookId: Long, index: Int, whole: Boolean, boundaryChapter: Int,
        boundaryEnd: Int, expectedRevision: String, automatic: Boolean = false): KnowledgeGenerationPlan? = withContext(Dispatchers.IO) {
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
            if (hasManualOutline(saved)) {
                currentCoroutineContext()[MapRun]?.partialEdit = true
                return@withBook null
            }
            KnowledgeSource(bookId, book.title, index, chapter.title, body, raw.length, expectedRevision, whole,
                mapPreparation = true, automaticMap = automatic)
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
        boundaryEnd: Int, revision: String, maxWidth: Int = 32768, live: Boolean = false,
        forceTarget: Pair<Int, Int>? = null,
        onStep: (suspend (Int, Int) -> Unit)? = null,
        onGenerated: (suspend (Int, Int) -> Unit)? = null) = withContext(Dispatchers.IO) {
        var width = 8
        while ((last+1) % width == 0 && width <= maxWidth) {
            currentCoroutineContext().ensureActive()
            val first = last+1-width
            suspend fun scopeNow(): ReadingScope {
                val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: error("书籍已移除")
                BookMapPass.confirmedRevision(revision,library.bookTextRevision(bookId))
                val now = if (live) LiveReadingCursor.scope(book) else ReadingScope.uptoProgress(book)
                if (!whole && !now.contains(ReadingScope.upto(boundaryChapter,boundaryEnd))) throw BookMapConsentChanged()
                return if (whole) ReadingScope.WholeBook else ReadingScope.upto(boundaryChapter,boundaryEnd)
                    .intersect(now)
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
                    ChapterKnowledgeCodec.hash(raw) != v.entry.sourceHash ||
                        v.content.evidence().any { !raw.regionMatches(it.start, it.quote, 0, it.quote.length) }
                }) break
            val leaves = visible.map(StoryMap::from)
            val signature = StoryMap.fingerprint(leaves)
            val host = visible.last()
            val existing = host.content.bands.firstOrNull { it.first == first && it.last == last && it.fingerprint == signature }
            val shouldBuild = existing == null || forceTarget == (first to last)
            if (shouldBuild) {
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
                onStep?.invoke(first, last)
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
                    val updated = dao.updateBands(bookId,last,revision,latest.entry.contentJson,ChapterKnowledgeCodec.encode(next),System.currentTimeMillis())
                    if (updated == 1) onGenerated?.invoke(first, last)
                }
            }
            width *= 8
        }
    }

    /** Reserve only this request. A completed row can be edited while the stream continues. */
    internal suspend fun generateMapBatch(plans: List<KnowledgeGenerationPlan>,
        completed: suspend (Int) -> Unit): List<Int> {
        if (plans.isEmpty()) return emptyList()
        val stats = currentCoroutineContext()[MapRun]
        val first = plans.first().source
        require(plans.all { it.source.mapPreparation && it.source.bookId == first.bookId &&
            it.source.revision == first.revision && it.source.wholeBookConsent == first.wholeBookConsent })
        require(plans.zipWithNext().all { (a,b) -> a.source.chapterIndex < b.source.chapterIndex })
        if (plans.size == 1) {
            try {
                generate(plans.single())
            } catch (_: MapChapterOutputInvalid) {
                return listOf(first.chapterIndex)
            } catch (error: com.mozhi.reader.ai.client.AiClientException.Http) {
                if (!error.batchTooLarge()) throw error
                return listOf(first.chapterIndex)
            }
            completed(first.chapterIndex)
            stats?.completeBatch()
            return emptyList()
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
                reserveMapChapter(key)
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
            if (missing.isNotEmpty()) stats?.shrink(ready.size) else stats?.completeBatch()
        } finally {
            held.forEach { generating.remove(it) }
        }
        return missing.map { it.source.chapterIndex }
    }

    private suspend fun existingFor(plan: KnowledgeGenerationPlan): ChapterKnowledgeEntity? {
        val source = plan.source
        return withContext(Dispatchers.IO) {
            BookContentMutation.withBook(source.bookId) {
                validateLocked(source)
                val saved = dao.get(source.bookId,source.chapterIndex)
                if (plan.isolatedBase != null || plan.replacement != null) {
                    requireExpectedEntry(plan, saved)
                    return@withBook null
                }
                val v = saved?.let { ChapterKnowledgeCodec.visible(it, ReadingScope.WholeBook, source.revision) }
                if (source.mapPreparation && saved != null && hasManualOutline(saved)) return@withBook saved
                if (!source.mapPreparation) {
                    val book = library.getBook(source.bookId)?.takeIf { it.removedAt == 0L } ?: error("原书已移除")
                    if (isProtected(saved,LiveReadingCursor.scope(book),source.revision)) throw lockedOutline()
                }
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
        if (plan.source.mapPreparation) reserveMapChapter(key)
        else BookContentMutation.withBook(plan.source.bookId) {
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
                val old = if (plan.isolatedBase != null || plan.replacement != null) dao.get(source.bookId,source.chapterIndex) else null
                requireExpectedEntry(plan, old)
                val next = if (plan.isolatedBase != null && old != null) {
                    val persisted = AiJson.decodeFromString<ChapterKnowledge>(old.contentJson)
                    old.copy(contentJson = ChapterKnowledgeCodec.encode(persisted.copy(isolated = content)),
                        createdAt = maxOf(entry.createdAt, old.createdAt + 1))
                } else entry
                database.withTransaction { dao.save(next) }
                cache?.complete()
                next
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

    suspend fun delete(bookId: Long, chapterIndex: Int) = withContext(Dispatchers.IO) {
        val key = bookId to chapterIndex
        check(generating.add(key)) { "请先停止这一章的生成" }
        try { BookContentMutation.withBook(bookId) {
            val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: error("原书已移除")
            if (isProtected(dao.get(bookId,chapterIndex),LiveReadingCursor.scope(book),library.bookTextRevision(bookId))) throw lockedOutline()
            dao.delete(bookId, chapterIndex)
        } } finally { generating.remove(key) }
    }

    private fun lockedOutline() = OutlineAheadOfCursor(context.getString(com.mozhi.reader.R.string.recap_ahead_of_cursor))

    private suspend fun isProtected(saved: ChapterKnowledgeEntity?, scope: ReadingScope, revision: String, raw: String? = null): Boolean {
        val row = saved ?: return false
        val full = ChapterKnowledgeCodec.visible(row,ReadingScope.WholeBook,row.sourceRevision) ?: return false
        if (!full.boundary().locked(scope,row.chapterIndex)) return false
        // A cross-chapter interpretation depends on the book revision, unlike a
        // handwritten/isolated outline whose exact source prefix can survive a reimport.
        if (full.content.batchEnd != null && row.sourceRevision != revision) return false
        val body = raw ?: library.readChapterTextStrict(row.bookId,
            requireNotNull(library.getChapter(row.bookId,row.chapterIndex)) { "原文章节暂不可用，请重试" })
        return row.sourceEnd <= body.length && ChapterKnowledgeCodec.hash(body.take(row.sourceEnd)) == row.sourceHash
    }

    private suspend fun validate(source: KnowledgeSource) = withContext(Dispatchers.IO) {
        BookContentMutation.withBook(source.bookId) { validateLocked(source) }
    }

    private suspend fun validateLocked(source: KnowledgeSource) {
        if (source.automaticMap) {
            val choices = MapBookChoices(context, source.bookId)
            if (!com.mozhi.reader.ai.client.AiTask.followReading(context) || source.chapterIndex in choices.ignored(source.revision))
                throw BookMapConsentChanged()
        }
        val book = library.getBook(source.bookId)?.takeIf { it.removedAt == 0L } ?: error("原书已移除，本次整理已取消")
        val scope = if (source.mapPreparation) ReadingScope.uptoProgress(book) else LiveReadingCursor.scope(book)
        require(source.wholeBookConsent || ChapterKnowledgeCodec.allowsSource(scope,source.chapterIndex,source.text.length)) { "已读范围已重置，本次整理已取消" }
        require(library.bookTextRevision(source.bookId) == source.revision) { "正文已变化，请重新整理" }
    }

    private fun requireExpectedEntry(plan: KnowledgeGenerationPlan, saved: ChapterKnowledgeEntity?) {
        if (plan.isolatedBase != null) require(saved == plan.isolatedBase) { context.getString(com.mozhi.reader.R.string.recap_changed) }
        plan.replacement?.let { issue -> require(issue.rowKey == mapRowKey(saved)) { context.getString(com.mozhi.reader.R.string.recap_changed) } }
    }

    private fun hasManualOutline(saved: ChapterKnowledgeEntity?): Boolean = saved?.let {
        runCatching { AiJson.decodeFromString<ChapterKnowledge>(it.contentJson).userEdited }.getOrDefault(false)
    } == true

    private suspend fun reserveMapChapter(key: Pair<Long,Int>) {
        while (!generating.add(key)) delay(120)
    }

    internal suspend fun previewIsolated(bookId: Long, chapterIndex: Int): KnowledgeGenerationPlan = withContext(Dispatchers.IO) {
        val (source, saved) = BookContentMutation.withBook(bookId) {
            val book = requireNotNull(library.getBook(bookId)?.takeIf { it.removedAt == 0L })
            val chapter = requireNotNull(library.getChapter(bookId, chapterIndex))
            val revision = library.bookTextRevision(bookId)
            val scope = LiveReadingCursor.scope(book)
            val raw = library.readChapterTextStrict(bookId, chapter)
            require(scope.readableEnd(chapterIndex, raw) == raw.length && raw.isNotBlank()) {
                context.getString(com.mozhi.reader.R.string.map_isolated_full_read)
            }
            val entry = requireNotNull(dao.get(bookId, chapterIndex))
            val visible = requireNotNull(ChapterKnowledgeCodec.visible(entry, scope, revision))
            require(visible.excerptsOnly && entry.sourceEnd == raw.length && verifiedSources.isVerified(visible, scope))
            KnowledgeSource(bookId,book.title,chapterIndex,chapter.title,raw,raw.length,revision,
                mapPreparation = true) to entry
        }
        val model = clients.forRole(ModelRole.CHEAP, com.mozhi.reader.ai.client.AiTask.MAP)
        KnowledgeGenerationPlan(source.copy(mapPreparation = false), model, isolatedBase = saved)
    }

    internal suspend fun checkMapRun(bookId: Long, revision: String,
        chapters: List<com.mozhi.reader.core.database.entity.ChapterEntity>, requested: ReadingScope,
        autoReview: Boolean = true, followReading: Boolean = false,
        authorized: suspend () -> Boolean = { true }): Unit = withContext(Dispatchers.IO) {
        val store = BookMapReportStore(context)
        val (found, report) = BookContentMutation.withBook(bookId) {
            BookMapPass.confirmedRevision(revision, library.bookTextRevision(bookId))
            val rows = dao.range(bookId, chapters.first().chapterIndex, chapters.last().chapterIndex).associateBy { it.chapterIndex }
            val issues = chapters.flatMap { chapter ->
                currentCoroutineContext().ensureActive()
                val end = if (chapter.chapterIndex == requested.maxChapterIndex)
                    minOf(requested.maxCharOffset, chapter.charCount) else chapter.charCount
                try {
                    val raw = library.readChapterTextStrict(bookId, chapter)
                    BookMapCheck.inspect(chapter.chapterIndex, requested.readableText(chapter.chapterIndex, raw),
                        rows[chapter.chapterIndex], revision, full = end == raw.length)
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    listOf(MapIssue(chapter.chapterIndex, end, MapIssueKind.UNAVAILABLE))
                }
            }
            if (!authorized()) return@withBook null
            val found = BookMapReport(revision, issues)
            val updatedChapters = chapters.mapTo(hashSetOf()) { it.chapterIndex }
            val merged = store.update(bookId) { saved ->
                val previous = saved?.takeIf { it.revision == revision }
                val next = if (followReading && previous != null) previous.copy(
                    issues = previous.issues.filterNot { it.chapter in updatedChapters } + found.issues,
                    reviewed = null, reviewFailed = false
                ) else found
                next.takeUnless { followReading && (previous?.issues == it.issues || previous == null && it.issues.isEmpty()) }
            }
            merged?.let { found to it }
        } ?: return@withContext
        val live = library.getBook(bookId)?.let(LiveReadingCursor::scope) ?: return@withContext
        if (autoReview && found.issues.any { it.visible(live) }) {
            val reviewed = try {
                report.copy(reviewed = reviewMap(bookId, found, null, automatic = true, authorized = authorized))
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                report.copy(reviewFailed = true)
            }
            store.update(bookId) { if (it == report) reviewed else null }
        }
    }

    internal suspend fun reviewMap(bookId: Long, report: BookMapReport, question: String?, automatic: Boolean = false,
        previous: MapReviewAnswer? = null, authorized: suspend () -> Boolean = { true }): MapReviewAnswer = withContext(Dispatchers.IO) {
        val book = requireNotNull(library.getBook(bookId)?.takeIf { it.removedAt == 0L })
        val live = LiveReadingCursor.scope(book)
        val visibleIssues = report.issues.filter { it.visible(live) }.take(12)
        val chapterIds = if (visibleIssues.isNotEmpty()) visibleIssues.map { it.chapter }
        else (maxOf(0, live.maxChapterIndex - 7)..live.maxChapterIndex).toList()
        val checked = verifiedSources.details(bookId,live,chapterIds,report.revision)
        val prior = previous?.takeIf { it.visible(live) }
        val coordinates = visibleIssues.map { it.through to it.throughOffset } + checked.map {
            it.content.batchEnd?.let { end -> end to it.content.batchOffset } ?: (it.entry.chapterIndex to it.entry.sourceEnd)
        } + listOfNotNull(prior?.let { it.through to it.end })
        val (through, end) = coordinates.maxWithOrNull(compareBy<Pair<Int, Int>> { it.first }.thenBy { it.second })
            ?: (live.maxChapterIndex to live.maxCharOffset)
        val bound = ReadingScope.upto(through, end)
        suspend fun validate() {
            if (!authorized()) throw BookMapConsentChanged()
            val now = requireNotNull(library.getBook(bookId)?.takeIf { it.removedAt == 0L })
            BookMapPass.confirmedRevision(report.revision, library.bookTextRevision(bookId))
            if (!LiveReadingCursor.scope(now).contains(bound)) throw BookMapConsentChanged()
        }
        if (automatic) require(visibleIssues.isNotEmpty())
        val material = buildString {
            if (visibleIssues.isEmpty()) {
                append("本地检查已通过：当前范围内章号连续、引文均已核对原文、章纲与摘要字数均在标准范围内。\n")
            } else {
                append("本地检查发现的问题：\n")
                visibleIssues.forEach { issue ->
                    val label = when (issue.kind) {
                        MapIssueKind.MISSING -> "缺少整理结果"
                        MapIssueKind.EVIDENCE -> "引文未通过核验"
                        MapIssueKind.BRIEF_LENGTH -> "摘要过长"
                        MapIssueKind.OUTLINE_LENGTH -> "章纲过长"
                        MapIssueKind.UNAVAILABLE -> "暂时无法读取正文"
                    }
                    append("第 ${issue.chapter + 1} 章：$label\n")
                }
            }
            append("\n待复核的已读章节资料：\n")
            checked.forEach { row ->
                val fullOutline = row.content.readableOutline
                val outline = if (fullOutline.length <= 2400) fullOutline else
                    StoryMap.clip(fullOutline, 2400) + "……（展示已截断，原章纲共 ${fullOutline.length} 字，非内容缺录）"
                append("〔第 ${row.entry.chapterIndex + 1} 章〕\n")
                row.content.brief.takeIf { it.isNotBlank() }?.let { brief ->
                    append("摘要：").append(StoryMap.clip(brief, 600)).append('\n')
                }
                append("章纲：").append(outline).append('\n')
                row.content.summary.take(4).forEach { append('「').append(StoryMap.clip(it.quote, 180)).append("」\n") }
            }
            prior?.let { append("\n上一条建议：").append(StoryMap.clip(it.text, 1400)) }
        }
        val allowedChapters = checked.mapTo(hashSetOf()) { it.entry.chapterIndex }
            .filterTo(hashSetOf()) { live.allowsChapter(it) }
        validate()
        val model = clients.forRole(ModelRole.CHEAP, com.mozhi.reader.ai.client.AiTask.MAP)
        val rawReply = agent.reviewMap(model, material, question?.take(1000), ::validate)
        val (cleanText, suggestions) = parseMapReviewReply(rawReply, allowedChapters)
        MapReviewAnswer(cleanText, through, end, suggestions)
    }

    internal suspend fun chapterManualFlags(bookId: Long, chapters: Set<Int>): Set<Int> = withContext(Dispatchers.IO) {
        if (chapters.isEmpty()) return@withContext emptySet()
        buildSet {
            for (chapterIndex in chapters) {
                if (hasManualOutline(dao.get(bookId, chapterIndex))) add(chapterIndex)
            }
        }
    }

    internal suspend fun repairMap(bookId: Long, report: BookMapReport, selected: Set<MapIssue>, allowManual: Boolean,
        extraRegenerateChapters: Set<Int> = emptySet(), onReport: (BookMapReport) -> Unit): Unit = withContext(Dispatchers.IO) {
        require((selected.isNotEmpty() || extraRegenerateChapters.isNotEmpty()) &&
            report.issues.containsAll(selected) && selected.none { it.kind == MapIssueKind.UNAVAILABLE })
        require(allowManual || selected.none { it.manual })
        val store = BookMapReportStore(context)
        val issuesByChapter = selected.groupBy { it.chapter }
        val allChapters = (issuesByChapter.keys + extraRegenerateChapters).toSortedSet()
        for (chapterIndex in allChapters) {
            val issues = issuesByChapter[chapterIndex].orEmpty()
            val extraRegen = chapterIndex in extraRegenerateChapters
            currentCoroutineContext().ensureActive()
            val (source, old, raw, targetSize, manual) = BookContentMutation.withBook(bookId) {
                val book = requireNotNull(library.getBook(bookId)?.takeIf { it.removedAt == 0L })
                val scope = LiveReadingCursor.scope(book)
                require(issues.all { it.visible(scope) })
                BookMapPass.confirmedRevision(report.revision, library.bookTextRevision(bookId))
                val chapter = requireNotNull(library.getChapter(bookId, chapterIndex))
                val row = dao.get(bookId, chapterIndex)
                val rowManual = hasManualOutline(row)
                if (extraRegen && !allowManual && rowManual) throw IllegalArgumentException("Manual outline requires consent")
                require(issues.all { it.rowKey == mapRowKey(row) })
                val raw = library.readChapterTextStrict(bookId,chapter)
                val size = if (extraRegen) scope.readableEnd(chapterIndex, raw) else issues.maxOf { it.end }
                require(size in 1..raw.length && scope.readableEnd(chapterIndex, raw) >= size)
                val regeneratesNow = extraRegen || issues.any { it.regenerates }
                if (isProtected(row,scope,report.revision,raw) &&
                    (!regeneratesNow || row == null || row.sourceEnd > size)) throw lockedOutline()
                // The model only sees the selected prefix. Keep the local source for the post-write check.
                RepairTarget(
                    KnowledgeSource(bookId,book.title,chapterIndex,chapter.title,raw.take(size),raw.length,report.revision),
                    row, raw, size, rowManual
                )
            }
            val model = clients.forRole(ModelRole.CHEAP, com.mozhi.reader.ai.client.AiTask.MAP)
            val regeneration = issues.firstOrNull { it.regenerates } ?: if (extraRegen) {
                MapIssue(chapterIndex, targetSize, MapIssueKind.MISSING, mapRowKey(old), manual = manual, regenerates = true)
            } else null
            val containingBands = if (old == null) emptySet() else dao.range(bookId,chapterIndex,Int.MAX_VALUE)
                .mapNotNull { row ->
                    val content = ChapterKnowledgeCodec.visible(row,ReadingScope.WholeBook,report.revision)?.content
                    row.chapterIndex.takeIf { content?.bands?.any { band -> chapterIndex in band.first..band.last } == true }
                }.toSet()
            val saved = if (regeneration != null) {
                generate(KnowledgeGenerationPlan(source, model, replacement = regeneration))
            } else {
                val row = requireNotNull(old)
                val content = AiJson.decodeFromString<ChapterKnowledge>(row.contentJson)
                val key = bookId to chapterIndex
                check(generating.add(key))
                try {
                    suspend fun validateRepair() {
                        validate(source)
                        val now = requireNotNull(library.getBook(bookId))
                        if (issues.any { !it.visible(LiveReadingCursor.scope(now)) } || dao.get(bookId,chapterIndex) != row)
                            throw BookMapConsentChanged()
                    }
                    val next = shortenFields(issues, content) { text, limit ->
                        agent.shortenMapField(model, text, limit, ::validateRepair)
                    }
                    BookContentMutation.withBook(bookId) {
                        val now = requireNotNull(library.getBook(bookId))
                        validateLocked(source)
                        if (issues.any { !it.visible(LiveReadingCursor.scope(now)) }) throw BookMapConsentChanged()
                        check(dao.updateBands(bookId,chapterIndex,report.revision,row.contentJson,
                            ChapterKnowledgeCodec.encode(next.copy(bandRevision = content.bandRevision + 1)), System.currentTimeMillis()) == 1)
                        requireNotNull(dao.get(bookId, chapterIndex))
                    }
                } finally { generating.remove(key) }
            }
            val replacedKey = mapRowKey(old)
            val updated = store.update(bookId) { latest ->
                val current = when {
                    latest != null && latest.revision == report.revision -> latest
                    latest == null && extraRegen -> BookMapReport(report.revision, emptyList())
                    else -> return@update null
                }
                // Reinspect only the committed row, never overwrite a newer check or bill for a recheck.
                val (affected, other) = current.issues.partition { it.chapter == chapterIndex && (it.rowKey == replacedKey || extraRegen) }
                if (affected.isEmpty() && !extraRegen) return@update current
                val checkedEnd = if (affected.isEmpty()) targetSize.coerceIn(0, raw.length)
                    else affected.maxOf { it.end }.coerceIn(0, raw.length)
                val remaining = BookMapCheck.inspect(chapterIndex, raw.take(checkedEnd), saved, report.revision,
                    full = checkedEnd == raw.length)
                current.copy(issues = (other + remaining).sortedBy { it.chapter }, reviewed = null, reviewFailed = false,
                    repaired = if (remaining.isEmpty()) current.repaired + chapterIndex else current.repaired - chapterIndex,
                    invalidatedBands = current.invalidatedBands + containingBands)
            } ?: throw BookMapConsentChanged()
            withContext(Dispatchers.Main) { onReport(updated) }
        }
    }

    private data class RepairTarget(
        val source: KnowledgeSource,
        val old: ChapterKnowledgeEntity?,
        val raw: String,
        val targetSize: Int,
        val manual: Boolean
    )

    private suspend fun shortenFields(issues: List<MapIssue>, content: ChapterKnowledge,
        shorten: suspend (String, Int) -> String): ChapterKnowledge {
        var result = content
        for (issue in issues.distinctBy { it.kind }) {
            result = when (issue.kind) {
                MapIssueKind.BRIEF_LENGTH -> result.copy(brief = shorten(result.brief, BookMapCheck.briefLimit(issue.end)))
                MapIssueKind.OUTLINE_LENGTH -> result.copy(outline = shorten(result.outline, BookMapCheck.outlineLimit(issue.end)))
                else -> error("Unsupported field repair")
            }
        }
        return result
    }

    internal suspend fun buildMapBand(
        bookId: Long,
        first: Int,
        last: Int,
        revision: String,
        expectedEnd: Int,
        force: Boolean = false,
        onProgress: (done: Int, total: Int, stepFirst: Int, stepLast: Int) -> Unit = { _, _, _, _ -> }
    ): MapBandBuildResult = withContext(Dispatchers.IO) {
        val width = last - first + 1
        require(width in listOf(8, 64, 512) && first >= 0 && first % width == 0)
        val scope = ReadingScope.upto(last, expectedEnd)
        val book = requireNotNull(library.getBook(bookId)?.takeIf { it.removedAt == 0L })
        BookMapPass.confirmedRevision(revision, library.bookTextRevision(bookId))
        require(LiveReadingCursor.scope(book).contains(scope))
        val rows = verifiedSources.details(bookId, scope, (first..last).toList(), revision)
        val coveredComplete = rows.filter { row ->
            library.getChapter(bookId, row.entry.chapterIndex)?.charCount == row.entry.sourceEnd
        }.mapTo(hashSetOf()) { it.entry.chapterIndex }
        val missing = (first..last).filter { it !in coveredComplete }
        if (missing.isNotEmpty()) {
            val sample = missing.take(5).joinToString("、") { (it + 1).toString() }
            throw MapBandBuildException(context.getString(com.mozhi.reader.R.string.map_band_missing_chapters, missing.size, sample))
        }
        try {
            clients.routeInfo(com.mozhi.reader.ai.client.AiTask.BAND)
        } catch (_: com.mozhi.reader.ai.client.AiClientException.NotConfigured) {
            throw MapBandBuildException(context.getString(com.mozhi.reader.R.string.map_band_unavailable))
        }
        val routes = mapRoutes().map { it.second }
        if (routes.size != 2) {
            throw MapBandBuildException(context.getString(com.mozhi.reader.R.string.map_band_unavailable))
        }
        val leaves = rows.sortedBy { it.entry.chapterIndex }.map(StoryMap::from)
        val byChapter = leaves.associateBy { it.chapter }
        val existingTarget = leaves.last().bands.firstOrNull {
            it.first == first && it.last == last && StoryMap.validBand(it, byChapter)
        }
        if (!force && existingTarget != null) {
            return@withContext MapBandBuildResult(generated = 0, upToDate = true)
        }
        var totalSteps = 0
        var w = 8
        while (w <= width) {
            var blockEnd = first + w - 1
            while (blockEnd <= last) {
                val blockFirst = blockEnd + 1 - w
                val slice = (blockFirst..blockEnd).map { byChapter.getValue(it) }
                val sig = StoryMap.fingerprint(slice)
                val hostBand = slice.last().bands.firstOrNull {
                    it.first == blockFirst && it.last == blockEnd && it.fingerprint == sig
                }
                if (hostBand == null || (force && blockFirst == first && blockEnd == last)) {
                    totalSteps++
                }
                blockEnd += w
            }
            w *= 8
        }
        totalSteps = totalSteps.coerceAtLeast(1)
        var currentStep = 0
        var generated = 0
        val stats = MapRun(limit = 1).apply { this.routes = routes }
        withContext(stats) {
            for (blockEnd in first + 7..last step 8) {
                finishBands(
                    bookId = bookId,
                    last = blockEnd,
                    whole = false,
                    boundaryChapter = last,
                    boundaryEnd = expectedEnd,
                    revision = revision,
                    maxWidth = width,
                    live = true,
                    forceTarget = if (force) first to last else null,
                    onStep = { stepFirst, stepLast ->
                        currentStep++
                        onProgress(currentStep, totalSteps, stepFirst, stepLast)
                    },
                    onGenerated = { _, _ -> generated++ }
                )
            }
        }
        val afterRows = verifiedSources.details(bookId, scope, (first..last).toList(), revision)
        val afterLeaves = afterRows.sortedBy { it.entry.chapterIndex }.map(StoryMap::from)
        val afterByChapter = afterLeaves.associateBy { it.chapter }
        val verifiedTarget = afterLeaves.lastOrNull()?.bands?.firstOrNull {
            it.first == first && it.last == last && StoryMap.validBand(it, afterByChapter)
        }
        if (verifiedTarget == null || (force && generated == 0)) {
            throw MapBandBuildException(context.getString(com.mozhi.reader.R.string.map_band_incomplete_result))
        }
        MapBandBuildResult(generated = generated, upToDate = false)
    }

}
