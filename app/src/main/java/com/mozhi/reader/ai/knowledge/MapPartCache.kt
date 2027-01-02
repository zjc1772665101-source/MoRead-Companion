package com.mozhi.reader.ai.knowledge

import com.mozhi.reader.ai.client.AiJson
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Private, evictable scratch space. Never exposed to readers before the whole chapter commits. */
internal class MapPartCache(root: File, plan: KnowledgeGenerationPlan) {
    private val source = plan.source
    private val folder = File(root, "story-parts/${source.bookId}/${source.chapterIndex}")
    private val identity = ChapterKnowledgeCodec.hash(listOf(source.revision, source.chapterTitle,
        source.bookTitle, ChapterKnowledgeCodec.PROMPT_VERSION, plan.model?.let { it.provider?.id ?: it.sourceIdentity },
        plan.model?.provider?.baseUrl, plan.modelLabel, plan.model?.options).joinToString("|"))
    private fun file(part: KnowledgePart) = File(folder, "${part.start}.json")
    private fun key(part: KnowledgePart) = ChapterKnowledgeCodec.hash("$identity|${part.start}|${part.text}")

    suspend fun read(part: KnowledgePart): ChapterKnowledge? = withContext(Dispatchers.IO) {
        runCatching {
            val lines = file(part).readText().split('\n', limit = 2)
            if (lines.first() != ChapterKnowledgeCodec.hash(key(part) + lines[1])) return@runCatching null
            val value = AiJson.decodeFromString<ChapterKnowledge>(lines[1])
            value.takeIf { it.summary.isNotEmpty() && it.summary.all { fact ->
                val start = fact.start - part.start
                val end = fact.end - part.start
                start >= 0 && end <= part.text.length && start < end && part.text.substring(start,end) == fact.quote
            } }
        }.getOrNull()
    }

    suspend fun write(part: KnowledgePart, value: ChapterKnowledge) = withContext(Dispatchers.IO) {
        // A truncated cache file is a miss. Cache failures must not discard a paid response.
        runCatching {
            folder.mkdirs()
            val json = ChapterKnowledgeCodec.encode(value)
            file(part).writeText(ChapterKnowledgeCodec.hash(key(part) + json) + "\n" + json)
        }
        Unit
    }

    fun complete() {
        folder.listFiles()?.filter { it.name.matches(Regex("[0-9]+\\.json")) }?.forEach { it.delete() }
    }
}
