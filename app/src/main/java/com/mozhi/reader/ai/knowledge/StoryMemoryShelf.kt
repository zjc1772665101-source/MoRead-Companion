package com.mozhi.reader.ai.knowledge

import com.mozhi.reader.core.database.MoReadDatabase
import com.mozhi.reader.core.database.dao.StoryIndexRevision
import com.mozhi.reader.core.library.BookContentMutation
import com.mozhi.reader.core.library.LibraryRepository
import com.mozhi.reader.core.retrieval.AnnotationVisibility
import com.mozhi.reader.core.retrieval.Bm25LexicalRecall
import com.mozhi.reader.core.retrieval.LiveReadingCursor
import com.mozhi.reader.core.retrieval.ReadingScope
import com.mozhi.reader.core.retrieval.RetrievalCandidate
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** The three levels share one source of truth. Reading never queues a paid index job. */
@Singleton
class StoryMemoryShelf @Inject constructor(private val library: LibraryRepository, private val db: MoReadDatabase) {
    private data class SourceKey(val book: Long, val chapter: Int, val bookRevision: String, val end: Int, val hash: String)
    private val verified = object : LinkedHashMap<SourceKey,Boolean>(64,.75f,true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SourceKey,Boolean>?): Boolean = size > 8192
    }
    private val indexes = object : LinkedHashMap<Long, StoryIndexSnapshot>(4,.75f,true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long,StoryIndexSnapshot>?) = size > 2
    }

    internal suspend fun isVerified(v: VisibleChapterKnowledge, scope: ReadingScope): Boolean = try {
        verifySource(v, scope)
    } catch (cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
      catch (_: Exception) { false }

    private suspend fun verifySource(v: VisibleChapterKnowledge, scope: ReadingScope): Boolean {
        val s=v.entry
        val k=SourceKey(s.bookId,s.chapterIndex,s.sourceRevision,s.sourceEnd,s.sourceHash)
        if (!ChapterKnowledgeCodec.allowsSource(scope,s.chapterIndex,s.sourceEnd)) return false
        if (synchronized(verified) { verified[k] } == true) return true
        val chapter=library.getChapter(s.bookId,s.chapterIndex) ?: return false
        val text=library.readChapterTextStrict(s.bookId,chapter)
        if (s.sourceEnd > text.length || ChapterKnowledgeCodec.hash(text.take(s.sourceEnd))!=s.sourceHash) return false
        synchronized(verified) { verified[k]=true }
        return true
    }

    /** Validate the evidence itself, not just the chapter digest. A restored/corrupt
     * fact must never be indexed as a verified alias or returned as a literal quotation. */
    private suspend fun grounded(value: VisibleChapterKnowledge, scope: ReadingScope): Boolean {
        val row = value.entry
        if (!ChapterKnowledgeCodec.allowsSource(scope,row.chapterIndex,row.sourceEnd)) return false
        return try {
            val chapter = library.getChapter(row.bookId,row.chapterIndex) ?: return false
            val text = library.readChapterTextStrict(row.bookId,chapter)
            if(row.sourceEnd > text.length || ChapterKnowledgeCodec.hash(text.take(row.sourceEnd)) != row.sourceHash) return false
            val facts = value.content.summary + value.content.characters.flatMap { person ->
                person.facts + person.attributes.map { it.fact } + person.relationships.map { it.fact }
            }
            if(facts.any { it.start < 0 || it.end <= it.start || it.end > row.sourceEnd ||
                    text.substring(it.start,it.end) != it.quote }) return false
            synchronized(verified) { verified[SourceKey(row.bookId,row.chapterIndex,row.sourceRevision,row.sourceEnd,row.sourceHash)] = true }
            true
        } catch(cancelled: kotlinx.coroutines.CancellationException) { throw cancelled }
          catch(_:Exception) { false }
    }

    /** Scope-independent local hints; scope is applied before ANY scoring or delivery. The
     * same projection serves chat, discussion, proactive annotations and explicit queries. */
    internal suspend fun index(bookId: Long, revision: String, through: Int = Int.MAX_VALUE): StoryIndexSnapshot =
        withContext(Dispatchers.IO) { BookContentMutation.withBook(bookId) {
            val stamp = StoryIndexRevision.current(bookId,through)
            val previous = synchronized(indexes) { indexes[bookId] }?.takeIf {
                it.revision == revision && it.stamp == StoryIndexRevision.current(bookId,it.through)
            }
            if (previous != null && previous.through >= through) return@withBook previous
            // Extend a warm snapshot rather than decoding previous chapters when the reader
            // turns a page. Never open raw future chapters merely to prepare a current prompt.
            val first = previous?.through?.plus(1) ?: 0
            val rows = db.chapterKnowledgeDao().range(bookId, first, through)
            val hints = rows.mapNotNull { row ->
                currentCoroutineContext().ensureActive()
                val value = ChapterKnowledgeCodec.visible(row, ReadingScope.WholeBook, revision) ?: return@mapNotNull null
                if (grounded(value, ReadingScope.WholeBook)) IndexedStoryChapter.from(value) else null
            }
            val projection = StoryIndexSnapshot(revision, stamp, previous?.chapters.orEmpty() + hints, through)
            check(isIndexCurrent(bookId, projection)) { "书籍前情已变化，请重试" }
            synchronized(indexes) { indexes[bookId] = projection }
            projection
        } }

    internal suspend fun isIndexCurrent(bookId: Long, index: StoryIndexSnapshot): Boolean =
        isSourceCurrent(bookId,index.revision,index.stamp,index.through)

    internal suspend fun isSourceCurrent(bookId: Long, revision: String, stamp: Long, through: Int): Boolean =
        library.getBook(bookId)?.removedAt == 0L && library.bookTextRevision(bookId) == revision &&
            StoryIndexRevision.current(bookId,through) == stamp

    /** Level 2: only open requested durable outlines. Returning a full recap requires
     * the same source and spoiler verification as the short projection. */
    internal suspend fun details(bookId: Long, scope: ReadingScope, chapters: List<Int>, revision: String): List<VisibleChapterKnowledge> =
        withContext(Dispatchers.IO) {
            chapters.distinct().sorted().mapNotNull { chapter ->
                currentCoroutineContext().ensureActive()
                if (!scope.allowsChapter(chapter)) return@mapNotNull null
                val saved = db.chapterKnowledgeDao().get(bookId, chapter) ?: return@mapNotNull null
                val value = ChapterKnowledgeCodec.visible(saved, scope, revision) ?: return@mapNotNull null
                value.takeIf { grounded(it, scope) }
            }
        }

    /** Level 3: exact text from the source, not from generated interpretations. */
    internal suspend fun sourcePassages(bookId: Long, scope: ReadingScope, leaves: List<StoryLeaf>, query: String): List<RetrievalCandidate> =
        withContext(Dispatchers.IO) {
            leaves.flatMap { leaf ->
                currentCoroutineContext().ensureActive()
                val ch = library.getChapter(bookId, leaf.chapter) ?: return@flatMap emptyList()
                val body = scope.readableText(leaf.chapter, library.readChapterTextStrict(bookId, ch))
                val evidence = leaf.facts.filter { f -> f.start >= 0 && f.end in (f.start + 1)..body.length &&
                    body.substring(f.start,f.end) == f.quote }.mapIndexed { index, fact ->
                    RetrievalCandidate(bookId,leaf.chapter,-(index+1),fact.quote,fact.start,fact.end)
                }
                (evidence + StoryMap.sourceCandidates(bookId,leaf.chapter,body,query)).distinctBy { it.startCharOffset to it.endCharOffset }
            }
        }

    internal suspend fun routeForSearch(bookId: Long, requested: ReadingScope, query: String, first: Int): List<Int> =
        withContext(Dispatchers.IO) {
            val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: return@withContext emptyList()
            val scope = requested.intersect(LiveReadingCursor.scope(book))
            val through = scope.clampLastChapter(book.totalChapters)
            val stamp = StoryIndexRevision.current(bookId,through)
            val projection = index(bookId, library.bookTextRevision(bookId), through)
            val routed = projection.route(scope, query, first, 8).map { it.chapter }
            val now = library.getBook(bookId) ?: return@withContext emptyList()
            if (!LiveReadingCursor.scope(now).contains(scope) || !isSourceCurrent(bookId,projection.revision,stamp,through)) return@withContext emptyList()
            routed
        }

    /** Fast path for clear source-term hits only. If any readable chapter lacks a complete
     * recap, or the query is paraphrased/uncertain, leave the existing full hybrid search intact. */
    internal suspend fun quickSearch(bookId: Long, scope: ReadingScope, query: String, first: Int, limit: Int): List<RetrievalCandidate> =
        withContext(Dispatchers.IO) {
            if (query.length !in 2..80) return@withContext emptyList()
            val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: return@withContext emptyList()
            val last = scope.clampLastChapter(book.totalChapters)
            val stamp = StoryIndexRevision.current(bookId,last)
            val projection = index(bookId,library.bookTextRevision(bookId),last)
            val ends = projection.coveredEnds(scope)
            val chapters = library.getChapters(bookId).filter { it.chapterIndex in first..last }
            if (chapters.size != last-first+1 || chapters.any { chapter ->
                    val need = if(chapter.chapterIndex == scope.maxChapterIndex)
                        minOf(chapter.charCount,scope.maxCharOffset) else chapter.charCount
                    need > 0 && (ends[chapter.chapterIndex] ?: 0) < need
                }) return@withContext emptyList()
            val picked = projection.route(scope,query,first,8)
            if (picked.isEmpty()) return@withContext emptyList()
            val candidates = sourcePassages(bookId,scope,picked,query)
                .filter { it.text.contains(query,ignoreCase=true) }
                .distinctBy { it.chapterIndex to it.startCharOffset }
            val rank = Bm25LexicalRecall.rank(candidates,query,limit)
            if (!isSourceCurrent(bookId,projection.revision,stamp,last)) return@withContext emptyList()
            rank
        }

    internal suspend fun forChat(bookId: Long, requested: ReadingScope, query: String, budget: Int): String =
        withContext(Dispatchers.IO) {
            val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: return@withContext ""
            val scope = requested.intersect(LiveReadingCursor.scope(book))
            val through = scope.clampLastChapter(book.totalChapters)
            val stamp = StoryIndexRevision.current(bookId,through)
            val projection = index(bookId, library.bookTextRevision(bookId),through)
            val rows = projection.leaves(scope)
            if (rows.isEmpty()) return@withContext ""
            // The chronology is independent of what happened to match this particular query.
            val spine = StoryMap.spine(rows, scope.clampLastChapter(book.totalChapters), (budget * .57).toInt())
            val picked = projection.route(scope, query, limit = 5)
            val chunks = sourcePassages(bookId, scope, picked, query)
            val notes = mutableListOf<String>()
            val covered = projection.coveredEnds(scope)
            for (leaf in picked) {
                currentCoroutineContext().ensureActive()
                db.annotationDao().getForChapter(bookId,leaf.chapter).filter { n ->
                    n.note.isNotBlank() && n.endCharOffset in 1..(covered[leaf.chapter] ?: 0) && AnnotationVisibility.isVisible(n,scope)
                }.takeLast(2).forEach { n -> notes += (if(n.personaId == null) "读者想法" else "伴读曾想过")+
                    "（第${leaf.chapter+1}章，不是剧情事实）："+StoryMap.clip(n.note,100) }
            }
            val evidence = Bm25LexicalRecall.rank(chunks,query.take(800),5)
            val excerpts = evidence.map { s ->
                "第 ${s.chapterIndex+1} 章 原文〔UTF-16偏移 ${s.startCharOffset}〕："+StoryMap.clip(s.text,370)
            }
            val hint = if (picked.isEmpty()) "前情索引未命中不代表没有相关情节；需要时用 search_book 扩大检索。"
                else "可按需展开 read_story_memory(detail) 的详细大纲或核对原文。候选章：" + picked.joinToString("、") { (it.chapter+1).toString() }
            val now = library.getBook(bookId) ?: return@withContext ""
            if (!LiveReadingCursor.scope(now).contains(scope) || !isSourceCurrent(bookId,projection.revision,stamp,through)) return@withContext ""
            StoryMap.clip((listOf(hint,spine)+excerpts+notes.take(3)).filter { it.isNotBlank() }.joinToString("\n\n"),budget)
        }
}
