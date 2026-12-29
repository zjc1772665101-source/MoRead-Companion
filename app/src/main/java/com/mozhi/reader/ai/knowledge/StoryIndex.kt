package com.mozhi.reader.ai.knowledge

import com.mozhi.reader.core.retrieval.Bm25LexicalRecall
import com.mozhi.reader.core.retrieval.ReadingScope
import com.mozhi.reader.core.retrieval.RetrievalCandidate
import kotlin.math.ln
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Level 1: reconstructible, compact chapter hints. No full outline or unbounded raw body. */
internal data class IndexedStoryChapter(
    val chapter: Int,
    val sourceEnd: Int,
    private val batchEnd: Int?,
    private val batchOffset: Int,
    private val full: StoryLeaf,
    private val localQuotes: StoryLeaf?,
    private val independentOutline: Boolean = false
) {
    internal fun variants(): List<StoryLeaf> = listOfNotNull(full,localQuotes)

    fun hasFullRecap(scope: ReadingScope): Boolean = ChapterKnowledgeCodec.allowsSource(scope, chapter, sourceEnd) &&
        (independentOutline || batchEnd == null || scope.allowsPosition(batchEnd, batchOffset))

    fun visible(scope: ReadingScope): StoryLeaf? {
        if (!ChapterKnowledgeCodec.allowsSource(scope, chapter, sourceEnd)) return null
        return if (batchEnd == null || scope.allowsPosition(batchEnd, batchOffset)) full else localQuotes
    }

    companion object {
        fun from(verified: VisibleChapterKnowledge): IndexedStoryChapter {
            val v = verified.content
            val source = verified.entry
            val full = compact(verified)
            val fallback = if (v.batchEnd != null) verified.within(ReadingScope.upto(source.chapterIndex, source.sourceEnd))
                ?.takeIf { it.excerptsOnly || it.isolatedRecap } else null
            return IndexedStoryChapter(source.chapterIndex, source.sourceEnd, v.batchEnd, v.batchOffset, full,
                fallback?.let(::compact), fallback?.isolatedRecap == true)
        }

        private fun compact(verified: VisibleChapterKnowledge): StoryLeaf {
            val leaf = StoryMap.from(verified)
            // A character label alone is not a verified alias. Use only an explicit alias
            // whose evidence actually contains both names; ordinary source terms still route independently.
            val aliases = verified.content.characters.flatMap { person ->
                person.attributes.filter {
                    it.kind == CharacterAttributeKind.ALIAS && it.fact.quote.contains(it.value) &&
                        it.fact.quote.contains(person.name)
                }.map { it.value }
            }
            // Keep every stored event and exact quote in the retrieval view. Only the
            // automatically injected narrative is shortened; no first-N event cutoff.
            val outline = shortOutline(verified,leaf.facts.size)
            return leaf.copy(outline = outline, terms = (leaf.terms + aliases).distinct())
        }

        fun shortOutline(value: VisibleChapterKnowledge, factCount: Int = value.content.summary.size): String {
            val limit = (360L + value.entry.sourceEnd / 32L + factCount * 12L).coerceAtMost(1200L).toInt()
            return ChapterKnowledgeCodec.normalizedBrief(value.content.brief).ifBlank { shortDigest(value.content.readableOutline,limit) }
        }

        private fun shortDigest(text: String, limit: Int): String {
            if (text.length <= limit) return text
            val third = (limit - 2) / 3
            var middle = text.length / 2 - third / 2
            if (text[middle].isLowSurrogate()) middle++
            val last = text.takeLast(third).let { if (it.firstOrNull()?.isLowSurrogate() == true) it.drop(1) else it }
            return StoryMap.clip(text, third) + "…" + StoryMap.clip(text.substring(middle), third) + "…" + last
        }
    }
}

/** Stable source coordinates and bounded hints. Construct once per revision/map mutation,
 * then restrict both the chronology and scoring to the requested reading scope. */
internal class StoryIndexSnapshot(
    val revision: String,
    val stamp: Long,
    val chapters: List<IndexedStoryChapter>,
    val through: Int = Int.MAX_VALUE,
    val retryableMisses: Set<Int> = emptySet()
) {
    // Derived once, then reused by successive turns and annotations; the bounded
    // fallback still scans only compact hints when a very large book exceeds the budget.
    private val termLock = Mutex()
    private var termsReady = false
    private var termIndex: StoryTermIndex? = null

    fun leaves(scope: ReadingScope, first: Int = 0): List<StoryLeaf> =
        chapters.asSequence().filter { it.chapter in first..scope.maxChapterIndex }
            .mapNotNull { it.visible(scope) }.toList()

    fun coveredEnds(scope: ReadingScope): Map<Int, Int> =
        chapters.filter { it.hasFullRecap(scope) }.associate { it.chapter to it.sourceEnd }

    /** Candidate hints, not claims of a verified relationship or a literal search. */
    suspend fun route(scope: ReadingScope, query: String, first: Int = 0, limit: Int = 8): List<StoryLeaf> {
        val context = currentCoroutineContext()
        val terms = termLock.withLock {
            if (!termsReady) {
                termIndex = StoryTermIndex.build(chapters) { context.ensureActive() }
                termsReady = true
            }
            termIndex
        }
        terms?.let { return it.route(scope,query,first,limit) { context.ensureActive() } }
        val leaves = leaves(scope, first)
        val byIndex = leaves.associateBy { it.chapter }
        return Bm25LexicalRecall.rank(leaves.map { RetrievalCandidate(0, it.chapter, 0, it.keyText) },
            query.take(800), limit) { context.ensureActive() }.mapNotNull { byIndex[it.chapterIndex] }
    }
}

/** Local inverted term index. Score only currently visible document variants so
 * later chapters cannot contribute words, aliases or document-frequency signals. */
private class StoryTermIndex private constructor(
    private val docs: List<Document>,
    private val postings: Map<String,IntArray>
) {
    private data class Document(val chapter: IndexedStoryChapter,val leaf: StoryLeaf,val length: Int)
    fun route(scope: ReadingScope, query: String, first: Int, limit: Int, checkActive: () -> Unit): List<StoryLeaf> {
        val tokens = Bm25LexicalRecall.tokenize(query.take(800)).distinct()
        if(tokens.isEmpty()) return emptyList()
        val visible = BooleanArray(docs.size)
        var count = 0
        var total = 0L
        docs.forEachIndexed { index, doc ->
            checkActive()
            if(doc.leaf.chapter >= first && doc.chapter.visible(scope) === doc.leaf) {
                visible[index] = true; count++; total += doc.length
            }
        }
        if(count == 0) return emptyList()
        val average = (total.toDouble()/count).coerceAtLeast(1.0)
        val scores = mutableMapOf<Int,Double>()
        for (token in tokens) {
            checkActive()
            val hits = postings[token] ?: continue
            var df = 0
            for(i in hits.indices step 2) if(visible[hits[i]]) df++
            if(df == 0) continue
            val idf = ln(1.0+(count-df+0.5)/(df+0.5))
            for(i in hits.indices step 2) {
                val index = hits[i]
                if(!visible[index]) continue
                val frequency = hits[i+1]
                val length = docs[index].length
                val score = idf * frequency * 2.2 / (frequency+1.2*(0.25+0.75*length/average))
                scores[index] = (scores[index] ?: 0.0)+score
            }
        }
        return scores.entries.sortedWith(compareByDescending<Map.Entry<Int,Double>> { it.value }
            .thenBy { docs[it.key].leaf.chapter }).take(limit.coerceAtLeast(1)).map { docs[it.key].leaf }
    }

    companion object {
        // Limit postings rather than truncate chapters/terms. Over this bound, the
        // caller uses the lossless-in-hints BM25 implementation instead.
        private const val MAX_POSTINGS = 350_000
        fun build(chapters: List<IndexedStoryChapter>, checkActive: () -> Unit): StoryTermIndex? {
            val rows = mutableListOf<Document>()
            val terms = mutableMapOf<String,MutableList<Int>>()
            var count = 0
            for(chapter in chapters) for(leaf in chapter.variants()) {
                checkActive()
                val tokens = Bm25LexicalRecall.tokenize(leaf.keyText)
                val frequencies = tokens.groupingBy { it }.eachCount()
                count += frequencies.size
                if(count > MAX_POSTINGS) return null
                frequencies.forEach { (token, frequency) ->
                    terms.getOrPut(token) { mutableListOf() }.apply { add(rows.size); add(frequency) }
                }
                rows += Document(chapter,leaf,tokens.size)
            }
            return StoryTermIndex(rows,terms.mapValues { it.value.toIntArray() })
        }
    }
}
