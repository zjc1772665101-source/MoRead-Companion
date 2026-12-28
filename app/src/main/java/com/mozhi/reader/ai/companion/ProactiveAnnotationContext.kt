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
        val entries = database.chapterKnowledgeDao().getBefore(bookId, chapterIndex)
        val stamp = (entries.maxOfOrNull { it.createdAt } ?: 0L) + entries.size
        val titles = mutableMapOf<Int, String>()
        // Once a continuous map exists, don't re-chunk an entire novel on every new chapter.
        // Verify the stored evidence; load raw candidates only after the current sentence is known.
        if (entries.size == chapterIndex && chapterIndex >= 8) {
            val leaves = entries.mapNotNull { row ->
                val v=ChapterKnowledgeCodec.visible(row,scope,revision) ?: return@mapNotNull null
                if (shelf.isVerified(v,scope)) AnnotationOutline(row.chapterIndex,v.content.readableOutline,StoryMap.from(v)) else null
            }
            if (leaves.size==chapterIndex) {
                library.getChapters(bookId).filter { it.chapterIndex < chapterIndex }.forEach { titles[it.chapterIndex]=it.title }
                check(isCurrent(bookId,revision)) { "正文已变化" }
                return@withContext PreparedAnnotationContext(revision, emptyList(), leaves, titles, false, stamp) { selected, query ->
                    withContext(Dispatchers.IO) {
                        selected.flatMap { i ->
                            currentCoroutineContext().ensureActive()
                            if (i !in 0 until chapterIndex) return@flatMap emptyList()
                            val ch=library.getChapter(bookId,i) ?: return@flatMap emptyList()
                            val raw=library.readChapterTextStrict(bookId,ch)
                            // Normal chapters are complete. For very long single chapters, exact indexed
                            // evidence is included independently, not only the opening slice.
                            val leaf=leaves.first { it.chapterIndex==i }.leaf
                            val evidence=leaf.facts.filter { f -> f.start>=0 && f.end<=raw.length && f.end>f.start &&
                                raw.substring(f.start,f.end)==f.quote }.take(48).mapIndexed { j,f ->
                                RetrievalCandidate(bookId,i,-(j+1),f.quote,f.start,f.end) }
                            evidence + StoryMap.sourceCandidates(bookId,i,raw,query)
                        }
                    }
                }
            }
        }
        // The target chapter is already loaded; old imports may have a stale chapter count.
        val corpus = loadReadableCorpus(bookId, maxOf(book.totalChapters, chapterIndex), scope,
            loadChapter = { index -> library.getChapter(bookId, index)?.let { chapter ->
                titles[index] = chapter.title
                ChapterDocument(index, chapter.title, library.readChapterTextStrict(bookId, chapter))
            } }, loadChaptersThrough = { emptyList() })
        val outlines = entries.mapNotNull { entry ->
            currentCoroutineContext().ensureActive()
            val body = corpus.bodies[entry.chapterIndex]
            if (body != null) validatedAnnotationOutline(entry, scope, revision, body)
            else ChapterKnowledgeCodec.visible(entry,scope,revision)?.takeIf { shelf.isVerified(it,scope) }
                ?.let { AnnotationOutline(entry.chapterIndex,it.content.readableOutline,StoryMap.from(it)) }
        }
        check(isCurrent(bookId, revision)) { "正文已变化，请重新准备段评上下文" }
        PreparedAnnotationContext(revision, corpus.candidates, outlines, titles, !corpus.complete, (entries.maxOfOrNull { it.createdAt } ?: 0L) + entries.size)
    }

    internal suspend fun mapStamp(bookId: Long, chapter: Int): Long =
        if (chapter <= 0) 0 else database.chapterKnowledgeDao().mapStamp(bookId, chapter)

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
    private val loadRouted: (suspend (List<Int>, String) -> List<RetrievalCandidate>)? = null
) {
    suspend fun forParagraph(body: String, paragraph: ProactiveAnnotationParagraph, budgetChars: Int): AnnotationReadingContext =
        withContext(Dispatchers.Default) {
            val context = currentCoroutineContext()
            val budget = budgetChars.coerceIn(ProactiveAnnotationContextSettings.MIN_CHARS, ProactiveAnnotationContextSettings.MAX_CHARS)
            val target = body.substring(paragraph.start, paragraph.end)
            // Target is repeated for reliable quote grounding. Its two copies both consume budget.
            val backgroundBudget = ((budget - target.length * 2).coerceAtLeast(0) * 0.45).toInt()
            val query = ProactiveAnnotationParagraphs.prefix(body, paragraph, target.length + 400)
            val leaves = outlines.map { it.leaf }
            val routed = StoryMap.route(leaves, query).toSet()
            // Also search unindexed chapters; the absence of a chapter abstract isn't evidence.
            val indexed = leaves.mapTo(hashSetOf()) { it.chapter }
            val focus = if (loadRouted != null)
                loadRouted.invoke(routed.ifEmpty { leaves.takeLast(2).map { it.chapter }.toSet() }.toList(),query)
                else if (routed.isEmpty()) candidates else candidates.filter { it.chapterIndex in routed || it.chapterIndex !in indexed }
            val routeHits = Bm25LexicalRecall.rank(focus, query, 48) { context.ensureActive() }
            val ranked = if (routeHits.isEmpty() && focus.size<candidates.size)
                Bm25LexicalRecall.rank(candidates, query, 48) { context.ensureActive() } else routeHits
            val best = ranked.firstOrNull()?.lexicalScore ?: 0.0
            val hits = RetrievalSelection.select(
                ranked.filter { (it.lexicalScore ?: 0.0) >= best * 0.35 },
                topK = 12, maxPerChapter = 2, literalKeys = emptySet(), literalReserve = 0
            ).selected
            fun chapterLabel(index: Int): String = "第 "+ (index + 1) + " 章" +
                titles[index]?.takeIf { it.isNotBlank() }?.let { "「" + it.take(80) + "」" }.orEmpty()
            val chronology = StoryMap.spine(leaves, maxOf(titles.keys.maxOrNull() ?: -1, leaves.maxOfOrNull { it.chapter } ?: -1), backgroundBudget * 3 / 5 - 12)
            val summaries = if (chronology.isBlank()) "" else "梗概（以原文为准）：\n" + chronology
            val snippets = packAnnotationBackground(hits.map {
                chapterLabel(it.chapterIndex) + "原文（偏移 ${it.startCharOffset}）：\n" + it.text
            }, (backgroundBudget - summaries.length - 2).coerceAtLeast(0))
            val warning = if (partial) "前文检索只覆盖部分正文；未命中不代表书中没有。" else ""
            val background = packAnnotationBackground(listOf(warning, summaries, snippets), backgroundBudget)
            val prefix = ProactiveAnnotationParagraphs.prefix(body, paragraph, budget - target.length - background.length)
            AnnotationReadingContext(prefix, target, background)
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
