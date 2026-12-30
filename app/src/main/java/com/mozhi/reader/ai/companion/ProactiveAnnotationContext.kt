package com.mozhi.reader.ai.companion

import com.mozhi.reader.ai.agent.ChapterDocument
import com.mozhi.reader.ai.agent.loadReadableCorpus
import com.mozhi.reader.ai.knowledge.StoryMap
import com.mozhi.reader.ai.knowledge.StoryLeaf
import com.mozhi.reader.ai.knowledge.ChapterKnowledgeCodec
import com.mozhi.reader.core.database.MoReadDatabase
import com.mozhi.reader.core.database.entity.ChapterKnowledgeEntity
import com.mozhi.reader.core.datastore.ProactiveAnnotationContextSettings
import com.mozhi.reader.core.library.LibraryRepository
import com.mozhi.reader.core.retrieval.Bm25LexicalRecall
import com.mozhi.reader.core.retrieval.ReadingScope
import com.mozhi.reader.core.retrieval.RetrievalCandidate
import com.mozhi.reader.core.retrieval.RetrievalSelection
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import com.mozhi.reader.core.database.dao.StoryIndexRevision

/** Only prior chapters are cached, for the lifetime of one chapter job. No paid embedding calls. */
@Singleton
class ProactiveAnnotationContextRepository @Inject constructor(
    private val library: LibraryRepository,
    private val database: MoReadDatabase,
    private val shelf: com.mozhi.reader.ai.knowledge.StoryMemoryShelf =
        com.mozhi.reader.ai.knowledge.StoryMemoryShelf(library, database)
) {
    internal suspend fun prepare(bookId: Long, chapterIndex: Int): PreparedAnnotationContext = withContext(Dispatchers.IO) {
        val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: error("书籍正文已移除")
        val revision = library.bookTextRevision(bookId)
        if (chapterIndex <= 0) return@withContext PreparedAnnotationContext(revision)
        val scope = ReadingScope.upto(chapterIndex - 1, Int.MAX_VALUE)
        val stamp = StoryIndexRevision.current(bookId,chapterIndex-1)
        val projection = shelf.index(bookId,revision,chapterIndex-1)
        val leaves = projection.leaves(scope).map { AnnotationOutline(it.chapter,it.outline,it) }
        val titles = mutableMapOf<Int, String>()
        // Once a continuous map exists, don't re-chunk an entire novel on every new chapter.
        // Verify the stored evidence; load raw candidates only after the current sentence is known.
        if (leaves.size == chapterIndex && chapterIndex >= 8) {
            val metadata = library.getChapters(bookId).filter { it.chapterIndex < chapterIndex }
            val ends = projection.coveredEnds(scope)
            if (metadata.size == chapterIndex && metadata.all { it.charCount == 0 || (ends[it.chapterIndex] ?: 0) >= it.charCount }) {
                metadata.forEach { titles[it.chapterIndex] = it.title }
                check(shelf.isSourceCurrent(bookId,revision,stamp,chapterIndex-1)) { "正文或前情已变化" }
                val lookup = leaves.associateBy { it.chapterIndex }
                return@withContext PreparedAnnotationContext(revision, emptyList(), leaves, titles, false, stamp,
                    selectChapters = { query -> projection.route(scope,query).map { it.chapter } }) { selected, query ->
                    val routed = if (selected.isEmpty()) null else
                        shelf.sourcePassages(bookId,scope,selected.mapNotNull { lookup[it]?.leaf },query)
                    val candidates = if (routed == null || routed.unavailable.isNotEmpty()) {
                        // A local index miss is not evidence of absence. Keep the complete,
                        // bounded lexical fallback, without sending the whole corpus to a model.
                        loadReadableCorpus(bookId,maxOf(book.totalChapters,chapterIndex),scope,
                            loadChapter = { i -> library.getChapter(bookId,i)?.let { ch ->
                                ChapterDocument(i,ch.title,library.readChapterTextStrict(bookId,ch))
                            } }, loadChaptersThrough = { emptyList() }).candidates
                    } else routed.rows
                    check(shelf.isSourceCurrent(bookId,revision,stamp,chapterIndex-1)) { "正文或前情已变化" }
                    candidates
                }
            }
        }
        // The target chapter is already loaded; old imports may have a stale chapter count.
        val corpus = loadReadableCorpus(bookId, maxOf(book.totalChapters, chapterIndex), scope,
            loadChapter = { index -> library.getChapter(bookId, index)?.let { chapter ->
                titles[index] = chapter.title
                ChapterDocument(index, chapter.title, library.readChapterTextStrict(bookId, chapter))
            } }, loadChaptersThrough = { emptyList() })
        check(shelf.isSourceCurrent(bookId,revision,stamp,chapterIndex-1)) { "正文或前情已变化，请重新准备段评上下文" }
        PreparedAnnotationContext(revision, corpus.candidates, leaves, titles, !corpus.complete, stamp,
            cacheable = projection.retryableMisses.isEmpty() && corpus.failureCount == 0,
            selectChapters = { query -> projection.route(scope,query).map { it.chapter } })
    }

    internal suspend fun mapStamp(bookId: Long, chapter: Int): Long =
        if (chapter <= 0) 0 else StoryIndexRevision.current(bookId,chapter-1)

    internal suspend fun isCurrent(bookId: Long, revision: String): Boolean = try {
        library.getBook(bookId)?.removedAt == 0L && library.bookTextRevision(bookId) == revision
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) { false }
}

internal data class AnnotationOutline(val chapterIndex: Int, val text: String, val leaf: StoryLeaf = StoryLeaf(chapterIndex, text))

/** Never reuse a whole-chapter outline whose source reaches beyond the allowed boundary. */
internal fun validatedAnnotationOutline(
    entry: ChapterKnowledgeEntity, scope: ReadingScope, revision: String, body: String?
): AnnotationOutline? {
    val visible = ChapterKnowledgeCodec.visible(entry, scope, revision) ?: return null
    if (body == null || entry.sourceEnd > body.length ||
        ChapterKnowledgeCodec.hash(body.take(entry.sourceEnd)) != entry.sourceHash) return null
    return AnnotationOutline(entry.chapterIndex, visible.content.readableOutline, StoryMap.from(visible))
}

internal data class AnnotationReadingContext(val prefix: String, val target: String, val background: String) {
    val chars: Int get() = prefix.length + target.length + background.length
}

internal class PreparedAnnotationContext(
    val revision: String,
    private val candidates: List<RetrievalCandidate> = emptyList(),
    private val outlines: List<AnnotationOutline> = emptyList(),
    private val titles: Map<Int, String> = emptyMap(),
    private val partial: Boolean = false,
    val mapStamp: Long = 0,
    val cacheable: Boolean = true,
    private val selectChapters: (suspend (String) -> List<Int>)? = null,
    private val loadRouted: (suspend (List<Int>, String) -> List<RetrievalCandidate>)? = null
) {
    suspend fun forParagraph(body: String, paragraph: ProactiveAnnotationParagraph, budgetChars: Int): AnnotationReadingContext =
        withContext(Dispatchers.Default) {
            val budget = budgetChars.coerceIn(ProactiveAnnotationContextSettings.MIN_CHARS, ProactiveAnnotationContextSettings.MAX_CHARS)
            val target = body.substring(paragraph.start, paragraph.end)
            // Target is repeated for reliable quote grounding. Its two copies both consume budget.
            val backgroundBudget = ((budget - target.length * 2).coerceAtLeast(0) * 0.45).toInt()
            val query = ProactiveAnnotationParagraphs.prefix(body, paragraph, target.length + 400)
            val background = buildBackground(query, backgroundBudget)
            val prefix = ProactiveAnnotationParagraphs.prefix(body, paragraph, budget - target.length - background.length)
            AnnotationReadingContext(prefix, target, background)
        }

    /** 整章共享的前文资料：供「缓存逐段」与「整章一次」复用，保证同一章内背景字节级稳定。 */
    suspend fun forChapterShared(
        body: String,
        startAt: Int,
        budgetChars: Int,
        backgroundRatio: Double = 0.35
    ): String = withContext(Dispatchers.Default) {
        val budget = budgetChars.coerceIn(ProactiveAnnotationContextSettings.MIN_CHARS, ProactiveAnnotationContextSettings.MAX_CHARS)
        val backgroundBudget = (budget * backgroundRatio).toInt().coerceAtLeast(0)
        if (backgroundBudget <= 0 || body.isEmpty()) return@withContext ""
        val from = startAt.coerceIn(0, body.length)
        var end = minOf(from + 1_200, body.length)
        if (end < body.length && end > 0 && body[end - 1].isHighSurrogate() && body[end].isLowSurrogate()) end--
        val query = body.substring(from, end).ifBlank { body.take(1_200) }
        buildBackground(query, backgroundBudget)
    }

    private suspend fun buildBackground(query: String, backgroundBudget: Int): String {
        val context = currentCoroutineContext()
        val leaves = outlines.map { it.leaf }
        val routed = (selectChapters?.invoke(query) ?: StoryMap.route(leaves, query)).toSet()
        // Also search unindexed chapters; the absence of a chapter abstract isn't evidence.
        val indexed = leaves.mapTo(hashSetOf()) { it.chapter }
        val focus = if (loadRouted != null)
            loadRouted.invoke(routed.toList(), query)
        else if (routed.isEmpty()) candidates else candidates.filter { it.chapterIndex in routed || it.chapterIndex !in indexed }
        val routeHits = Bm25LexicalRecall.rank(focus, query, 48) { context.ensureActive() }
        val ranked = when {
            routeHits.isEmpty() && loadRouted != null && routed.isNotEmpty() ->
                Bm25LexicalRecall.rank(loadRouted.invoke(emptyList(), query), query, 48) { context.ensureActive() }
            routeHits.isEmpty() && focus.size < candidates.size ->
                Bm25LexicalRecall.rank(candidates, query, 48) { context.ensureActive() }
            else -> routeHits
        }
        val best = ranked.firstOrNull()?.lexicalScore ?: 0.0
        val hits = RetrievalSelection.select(
            ranked.filter { (it.lexicalScore ?: 0.0) >= best * 0.35 },
            topK = 12, maxPerChapter = 2, literalKeys = emptySet(), literalReserve = 0
        ).selected
        fun chapterLabel(index: Int): String = "第 " + (index + 1) + " 章" +
            titles[index]?.takeIf { it.isNotBlank() }?.let { "「" + it.take(80) + "」" }.orEmpty()
        val chronology = StoryMap.spine(leaves, maxOf(titles.keys.maxOrNull() ?: -1, leaves.maxOfOrNull { it.chapter } ?: -1), backgroundBudget * 3 / 5 - 12)
        val summaries = if (chronology.isBlank()) "" else "梗概（以原文为准）：\n" + chronology
        val snippets = packAnnotationBackground(hits.map {
            chapterLabel(it.chapterIndex) + "原文（偏移 ${it.startCharOffset}）：\n" + it.text
        }, (backgroundBudget - summaries.length - 2).coerceAtLeast(0))
        val warning = if (partial) "前文检索只覆盖部分正文；未命中不代表书中没有。"
        else if (loadRouted != null) "前文原文按相关线索选取；未命中不代表书中没有。" else ""
        return packAnnotationBackground(listOf(warning, summaries, snippets), backgroundBudget)
    }
}

/** Clip on a UTF-16 boundary; labels and separators count against the same reading budget. */
private fun packAnnotationBackground(blocks: List<String>, budget: Int): String = buildString {
    for (block in blocks.filter { it.isNotBlank() }) {
        val separator = if (isEmpty()) "" else "\n\n"
        val room = budget - length - separator.length
        if (room <= 0) break
        var end = minOf(room, block.length)
        if (end < block.length && end > 0 && block[end - 1].isHighSurrogate() && block[end].isLowSurrogate()) end--
        if (end <= 0) break
        append(separator).append(block, 0, end)
    }
}
