package com.mozhi.reader.core.retrieval

import kotlin.math.ln
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Test

class Bm25EfficiencyTest {
    private fun oldTokens(text: String): List<String> {
        val normalized = text.lowercase()
        val terms = mutableListOf<String>()
        Regex("[a-z0-9]+", RegexOption.IGNORE_CASE).findAll(normalized).forEach { terms += it.value }
        Regex("[\\p{IsHan}]+").findAll(normalized).forEach { match ->
            val run = match.value
            if (run.length == 1) terms += run
            for (size in 2..minOf(4, run.length)) {
                for (start in 0..run.length - size) terms += run.substring(start, start + size)
            }
        }
        return terms
    }

    // Previous scoring algorithm retained here only as an independent differential oracle.
    private fun original(candidates: List<RetrievalCandidate>, query: String, limit: Int): List<RetrievalCandidate> {
        if (candidates.isEmpty()) return emptyList()
        val queryTerms = oldTokens(query).distinct()
        if (queryTerms.isEmpty()) return emptyList()
        val docs = candidates.map { c ->
            val tokens = oldTokens(c.text)
            tokens.size to tokens.filter { it in queryTerms }.groupingBy { it }.eachCount()
        }
        val averageLength = docs.map { it.first }.average().coerceAtLeast(1.0)
        val documentFrequency = queryTerms.associateWith { term -> docs.count { term in it.second } }
        return candidates.indices.mapNotNull { index ->
            val (length, frequencies) = docs[index]
            if (length == 0) return@mapNotNull null
            var score = 0.0
            queryTerms.forEach { term ->
                val frequency = frequencies[term] ?: 0
                if (frequency == 0) return@forEach
                val df = documentFrequency.getValue(term)
                val idf = ln(1.0 + (candidates.size - df + 0.5) / (df + 0.5))
                score += idf * (frequency * (1.2 + 1.0) /
                    (frequency + 1.2 * (1.0 - 0.75 + 0.75 * length / averageLength)))
            }
            if (score > 0.0) candidates[index].copy(lexicalScore = score) else null
        }.sortedWith(compareByDescending<RetrievalCandidate> { it.lexicalScore ?: 0.0 }
            .thenBy(RetrievalCandidate::chapterIndex).thenBy(RetrievalCandidate::chunkIndex))
            .take(limit.coerceAtLeast(1))
    }

    @Test fun identicalRankingScoresAndTieOrderForMixedScriptsAndNoHits() {
        val phrases = listOf("AK-12", "林舟", "林舟等候", "網際網路", "主機板", "木", "你好你好", "𠀀𠀁",
            "🙂", "Aİß", "MCP MCP", "database", "", "、")
        val rng = Random(123)
        val docs = (0 until 80).map { i ->
            RetrievalCandidate(1, i / 4, i % 4,
                (1..rng.nextInt(1, 15)).joinToString(" ") { phrases[rng.nextInt(phrases.size)] })
        } + listOf(RetrievalCandidate(1, 98, 0, "同分"), RetrievalCandidate(1, 97, 0, "同分"))
        for (doc in docs) assertEquals(oldTokens(doc.text), Bm25LexicalRecall.tokenize(doc.text))
        for (query in phrases + listOf("同分", "林舟 AK-12 林舟", "MCP database", "没命中")) {
            for (limit in listOf(0, 1, 5, 80)) {
                assertEquals(original(docs, query, limit), Bm25LexicalRecall.rank(docs, query, limit))
            }
        }
        var checks = 0
        Bm25LexicalRecall.rank(docs, "MCP", 5) { checks++ }
        assertEquals(docs.size * 2, checks)
    }
}
