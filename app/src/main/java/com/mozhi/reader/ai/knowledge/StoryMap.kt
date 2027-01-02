package com.mozhi.reader.ai.knowledge

import com.mozhi.reader.core.retrieval.Bm25LexicalRecall
import com.mozhi.reader.core.retrieval.RetrievalCandidate

/** Prompt views, not another vector index. Inputs MUST be source-validated before construction. */
internal data class StoryLeaf(val chapter: Int, val outline: String, val terms: List<String> = emptyList(),
    val facts: List<KnowledgeFact> = emptyList(), val signature: String = "", val bands: List<StoryBand> = emptyList(),
    val userEdited: Boolean = false) {
    val keyText: String get() = (terms + facts.map { it.text + " " + it.quote } + outline).joinToString(" ")
}
internal enum class StoryOverviewMode { NONE, BRIEFS, BANDS, COMPRESSED, SELECTION }
internal data class StoryOverview(val text:String,val mode:StoryOverviewMode)

/** Literal occurrences only. Shared spelling never joins two people or moves an identity claim earlier. */
internal fun earliestStoryMentions(rows: Collection<VisibleChapterKnowledge>, terms: Set<String>):
    Map<String, Pair<com.mozhi.reader.core.database.entity.ChapterKnowledgeEntity, KnowledgeFact>> = buildMap {
    for (row in rows.sortedBy { it.entry.chapterIndex }) {
        for (fact in row.content.evidence().sortedBy { it.start }) {
            for (term in terms) if (term !in this && fact.quote.contains(term)) put(term, row.entry to fact)
        }
        if (size == terms.size) break
    }
}

internal object StoryMap {
    fun clip(s: String, limit: Int): String {
        var n = minOf(s.length, limit.coerceAtLeast(0))
        if (n in 1 until s.length && s[n - 1].isHighSurrogate() && s[n].isLowSurrogate()) n--
        return s.take(n)
    }

    /** Coarse chapter retrieval, then callers score verbatim passages only inside these chapters.
     * A global text fallback is kept for anchors whose words are absent from the chapter abstracts. */
    fun route(rows: List<StoryLeaf>, query: String, count: Int = 6): List<Int> =
        Bm25LexicalRecall.rank(rows.map { RetrievalCandidate(0, it.chapter, 0, it.keyText) }, query.take(800), count)
            .map { it.chapterIndex }

    /** Search full oversized chapter for query terms; tokenize only bounded windows. UTF-16
     * coordinates refer to the original chapter even for a match near its final page. */
    fun sourceCandidates(bookId:Long,chapter:Int,raw:String,query:String):List<RetrievalCandidate> {
        fun chunks(start:Int,end:Int)=com.mozhi.reader.core.vector.ChapterChunker.chunkWithOffsets(raw.substring(start,end)).map { c ->
            val a=start+c.startCharOffset; val b=start+c.endCharOffset
            RetrievalCandidate(bookId,chapter,a,raw.substring(a,b),a,b)
        }
        if(raw.length<=24_000) return chunks(0,raw.length)
        val terms=Bm25LexicalRecall.tokenize(query.take(800)).asReversed().distinct()
            .filter { it.length>=2 }.sortedByDescending { it.length }.take(24)
        val ranges=mutableListOf(0 until minOf(8_000,raw.length))
        for(t in terms) {
            var from=0
            repeat(3) {
                if(from>=0) {
                    val p=raw.indexOf(t,from,ignoreCase=true)
                    if(p<0) from=-1 else {
                        var a=(p-360).coerceAtLeast(0); var b=(p+t.length+360).coerceAtMost(raw.length)
                        if(a>0 && raw[a].isLowSurrogate()) a--
                        if(b<raw.length && raw[b].isLowSurrogate()) b++
                        ranges+=a until b; from=p+maxOf(1,t.length)
                    }
                }
            }
        }
        val merged=mutableListOf<IntRange>()
        for(r in ranges.sortedBy { it.first }) {
            val last=merged.lastOrNull()
            if(last!=null && last.last+1>=r.first) merged[merged.lastIndex]=last.first..maxOf(last.last,r.last)
            else merged+=r
        }
        return merged.flatMap { chunks(it.first,it.last+1) }
    }

    fun fingerprint(rows: List<StoryLeaf>): String = ChapterKnowledgeCodec.hash(rows.joinToString("|") { "${it.chapter}:${it.signature}" })

    /** Only complete, unchanged ranges can be collapsed. Children not yet covered by a persisted
     * interval remain individual chronological entries; future chapters cannot complete a band. */
    fun validBand(band: StoryBand, rows: Map<Int, StoryLeaf>): Boolean {
        if (band.first < 0 || band.last < band.first || band.last-band.first > 40_000 || band.overview.isBlank()) return false
        val range = (band.first..band.last).map { rows[it] ?: return false }
        return range.none { it.signature.isBlank() } && fingerprint(range) == band.fingerprint
    }

    /** A chronological spine is ALWAYS supplied independently of the query. Within budget, preserve
     * every outline. Larger books use bounded chapter digests, then grouped landmark summaries.
     * A grouped band is explicitly a selection, not a claim that every omitted detail is known. */
    fun spine(leaves: List<StoryLeaf>, expectedThrough: Int, budget: Int, firstChapter: Int = 0): String =
        overview(leaves,expectedThrough,budget,firstChapter).text

    fun overview(leaves: List<StoryLeaf>, expectedThrough: Int, budget: Int, firstChapter: Int = 0): StoryOverview {
        if (leaves.isEmpty() || budget < 60) return StoryOverview("",StoryOverviewMode.NONE)
        val rows = leaves.filter { it.chapter in firstChapter..expectedThrough }.distinctBy { it.chapter }.sortedBy { it.chapter }
        if (rows.isEmpty()) return StoryOverview("",StoryOverviewMode.NONE)
        val presentChapters = rows.mapTo(hashSetOf()) { it.chapter }
        val missingChapters = (firstChapter..expectedThrough).filter { it !in presentChapters }
        val missing = missingChapters.size.toLong()
        val heading = if (missing > 0) {
            val preview = missingChapters.take(12).joinToString("、") { (it + 1).toString() }
            if (missing <= 12) "已读脉络（第 ${preview} 章尚无梗概；缺录不是没有发生）"
            else "已读脉络（第 ${preview} 等共 ${missing} 章尚无梗概；缺录不是没有发生）"
        } else "已读脉络（按时间先后）"
        fun line(r: StoryLeaf) = "〔${r.chapter+1}〕" + r.outline
        val fullSize = heading.length.toLong() + rows.sumOf { line(it).length.toLong() + 1 }
        if (fullSize <= budget) return StoryOverview(heading + "\n" + rows.joinToString("\n", transform = ::line),StoryOverviewMode.BRIEFS)
        val byChapter = rows.associateBy { it.chapter }
        val bands = rows.flatMap { it.bands }.filter { it.last <= expectedThrough && validBand(it,byChapter) }
        if (bands.isNotEmpty()) {
            // Compact the oldest ranges first; never use overlapping summaries.
            var level = 8
            while (level <= 32768) {
                val byStart = bands.filter { it.last - it.first + 1 <= level }.groupBy { it.first }
                val blocks = mutableListOf<String>()
                var pos = 0
                while (pos < rows.size) {
                    val row = rows[pos]
                    val band = byStart[row.chapter]?.maxByOrNull { it.last }
                    if (band != null) {
                        blocks += "〔${band.first+1}–${band.last+1} 合卷〕" + band.overview
                        do { pos++ } while (pos < rows.size && rows[pos].chapter <= band.last)
                    } else { blocks += line(row); pos++ }
                }
                val result = heading+"\n"+blocks.joinToString("\n")
                if (result.length <= budget) return StoryOverview(result,StoryOverviewMode.BANDS)
                if (level==32768 || bands.maxOf { it.last-it.first+1 } <= level) {
                    val one = (budget-heading.length-1)/blocks.size-1
                    if (one >= 26) return StoryOverview(heading+"\n"+blocks.joinToString("\n") { clip(it,one) },StoryOverviewMode.BANDS)
                    break
                }
                level *= 8
            }
        }
        val room = budget - heading.length - 1
        fun digest(r: StoryLeaf, n: Int): String {
            val facts = r.facts.map { it.text }.filter { it.isNotBlank() }
            val ordered = (listOfNotNull(facts.firstOrNull(), facts.lastOrNull()) + r.terms.take(3)).distinct()
            val compact = if (r.userEdited || ordered.isEmpty()) r.outline else ordered.joinToString("；")
            if (compact.length <= n) return compact
            if (n < 28) return clip(compact, n)
            val left = clip(compact, n * 2 / 3)
            var right = compact.takeLast((n - left.length - 1).coerceAtLeast(0))
            if (right.firstOrNull()?.isLowSurrogate() == true) right = right.drop(1)
            return left + "…" + right
        }
        // Prefer short per-chapter notes over ever dropping a chapter.
        val base = room / rows.size
        if (base >= 25) return StoryOverview(heading + "\n" + rows.joinToString("\n") {
            val label = "〔${it.chapter+1}〕"
            label + digest(it, base - label.length - 1)
        },StoryOverviewMode.COMPRESSED)
        // Reserve fairly for beginning, middle and end; no future band can enter this function.
        val groups = maxOf(1, room / 108)
        val grouped = rows.chunked((rows.size + groups - 1) / groups)
        val per = room / grouped.size
        val blocks = grouped.map { band ->
            val label = "〔${band.first().chapter+1}–${band.last().chapter+1} 节选〕"
            val landmarks = listOf(band.first(), band[band.size/2], band.last()).distinctBy { it.chapter }
            val each = ((per-label.length-3)/landmarks.size).coerceAtLeast(0)
            label + landmarks.joinToString("；") { digest(it, each) }
        }
        return StoryOverview(clip(heading + "\n" + blocks.joinToString("\n"), budget),StoryOverviewMode.SELECTION)
    }

    fun leafSignature(sourceHash: String, content: ChapterKnowledge): String =
        ChapterKnowledgeCodec.hash(sourceHash + "|" + content.readableOutline + "|" + content.summary.joinToString { it.text } +
            if (content.bandRevision == 0L) "" else "|${content.bandRevision}")

    fun from(visible: VisibleChapterKnowledge): StoryLeaf = with(visible.content) {
        StoryLeaf(visible.entry.chapterIndex, readableOutline, (indexTerms + characters.map { it.name } + mentions.map { it.term }).distinct(),
            evidence().distinctBy { it.start to it.end },
            visible.originalLeafSignature ?: leafSignature(visible.entry.sourceHash, this), bands, userEdited)
    }
}
