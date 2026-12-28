package com.mozhi.reader.ai.knowledge

import com.mozhi.reader.core.database.MoReadDatabase
import com.mozhi.reader.core.library.LibraryRepository
import com.mozhi.reader.core.retrieval.AnnotationVisibility
import com.mozhi.reader.core.retrieval.Bm25LexicalRecall
import com.mozhi.reader.core.retrieval.ReadingScope
import com.mozhi.reader.core.retrieval.RetrievalCandidate
import com.mozhi.reader.core.vector.ChapterChunker
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Reading never queues jobs nor invokes a separate embedding provider. */
@Singleton
class StoryMemoryShelf @Inject constructor(private val library: LibraryRepository, private val db: MoReadDatabase) {
    private data class SourceKey(val book: Long, val chapter: Int, val bookRevision: String, val end: Int, val hash: String)
    // Bounded hashes only. No novel text or prompts survive a request.
    private val verified = object : LinkedHashMap<SourceKey,Boolean>(64,.75f,true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<SourceKey,Boolean>?): Boolean = size > 8192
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

    /** Prioritize chapters from the same evidence used by prompts. Full lexical retrieval remains
     * available, including chapters not yet summarized and exact-query fallbacks. */
    internal suspend fun routeForSearch(bookId: Long, requested: ReadingScope, query: String, first: Int): List<Int> =
        withContext(Dispatchers.IO) {
            val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: return@withContext emptyList()
            val scope = requested.intersect(com.mozhi.reader.core.retrieval.LiveReadingCursor.scope(book))
            if (first > scope.maxChapterIndex) return@withContext emptyList()
            val entries = db.chapterKnowledgeDao().range(bookId, first, scope.maxChapterIndex)
            if (entries.isEmpty()) return@withContext emptyList()
            val revision = library.bookTextRevision(bookId)
            val rows = entries.mapNotNull { ChapterKnowledgeCodec.visible(it, scope, revision) }
                .filter { isVerified(it, scope) }
                .map(StoryMap::from)
            val now = library.getBook(bookId) ?: return@withContext emptyList()
            if (!com.mozhi.reader.core.retrieval.LiveReadingCursor.scope(now).contains(scope) ||
                library.bookTextRevision(bookId) != revision) return@withContext emptyList()
            StoryMap.route(rows, query, 8)
        }

    internal suspend fun forChat(bookId: Long, requested: ReadingScope, query: String, budget: Int): String =
        withContext(Dispatchers.IO) {
            val book = library.getBook(bookId)?.takeIf { it.removedAt == 0L } ?: return@withContext ""
            val cursor = com.mozhi.reader.core.retrieval.LiveReadingCursor.scope(book)
            val scope = requested.intersect(cursor)
            val rawEntries = db.chapterKnowledgeDao().getBefore(bookId, scope.maxChapterIndex + 1)
            if (rawEntries.isEmpty()) return@withContext ""
            val revision = library.bookTextRevision(bookId)
            val entries = rawEntries.mapNotNull { ChapterKnowledgeCodec.visible(it,scope,revision) }.filter { isVerified(it,scope) }
            if (entries.isEmpty()) return@withContext ""
            val rows = entries.map(StoryMap::from)
            val through = if (rows.any { it.chapter == scope.maxChapterIndex }) scope.maxChapterIndex else scope.maxChapterIndex - 1
            val spine = StoryMap.spine(rows, through, (budget * .62).toInt())
            val picked = StoryMap.route(rows, query, 5)
            val chunks = mutableListOf<RetrievalCandidate>()
            val notes = mutableListOf<String>()
            for (i in picked) {
                currentCoroutineContext().ensureActive()
                val ch = library.getChapter(bookId,i) ?: continue
                val body = scope.readableText(i, library.readChapterTextStrict(bookId,ch))
                val saved = entries.first { it.entry.chapterIndex == i }
                if (saved.entry.sourceEnd > body.length ||
                    ChapterKnowledgeCodec.hash(body.take(saved.entry.sourceEnd)) != saved.entry.sourceHash) continue
                chunks+=StoryMap.sourceCandidates(bookId,i,body,query)
                db.annotationDao().getForChapter(bookId,i).filter { n ->
                    n.note.isNotBlank() && n.endCharOffset in 1..body.length && AnnotationVisibility.isVisible(n,scope)
                }.takeLast(2).forEach { n -> notes += (if(n.personaId == null) "读者想法" else "伴读曾想过") + "（第${i+1}章，不是剧情事实）：" + StoryMap.clip(n.note,100) }
            }
            val evidence = Bm25LexicalRecall.rank(chunks,query.take(800),5)
            val excerpts = evidence.map { s ->
                "第 ${s.chapterIndex+1} 章 原文〔UTF-16偏移 ${s.startCharOffset}〕："+StoryMap.clip(s.text,370)
            }
            val now = library.getBook(bookId) ?: return@withContext ""
            if (!com.mozhi.reader.core.retrieval.LiveReadingCursor.scope(now).contains(scope) ||
                library.bookTextRevision(bookId) != revision) return@withContext ""
            StoryMap.clip((listOf(spine)+excerpts+notes.take(3)).filter { it.isNotBlank() }.joinToString("\n\n"),budget)
        }
}
