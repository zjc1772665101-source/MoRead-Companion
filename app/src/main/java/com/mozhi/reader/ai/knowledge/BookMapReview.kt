package com.mozhi.reader.ai.knowledge

import android.content.Context
import com.mozhi.reader.ai.client.AiJson
import com.mozhi.reader.core.database.entity.ChapterEntity
import com.mozhi.reader.core.database.entity.ChapterKnowledgeEntity
import com.mozhi.reader.core.retrieval.ReadingScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

@Serializable
internal enum class MapIssueKind { MISSING, EVIDENCE, BRIEF_LENGTH, OUTLINE_LENGTH, UNAVAILABLE }

@Serializable
internal data class MapIssue(
    val chapter: Int,
    val end: Int,
    val kind: MapIssueKind,
    val rowKey: String? = null,
    val manual: Boolean = false,
    val regenerates: Boolean = kind in setOf(MapIssueKind.MISSING, MapIssueKind.EVIDENCE),
    val through: Int = chapter,
    val throughOffset: Int = end
) {
    fun visible(scope: ReadingScope) = scope.allowsPosition(chapter, end) && scope.allowsPosition(through, throughOffset)
}

@Serializable
internal data class MapReviewSuggestion(val chapter: Int, val reason: String)

@Serializable
internal data class MapReviewAnswer(
    val text: String,
    val through: Int,
    val end: Int,
    val suggestions: List<MapReviewSuggestion> = emptyList()
) {
    fun visible(scope: ReadingScope) = scope.allowsPosition(through, end)
}

internal class MapBandBuildException(val userMessage: String) : IllegalStateException(userMessage)

internal data class MapBandBuildResult(val generated: Int, val upToDate: Boolean)

internal data class MapBandCandidate(val first: Int, val last: Int, val endOffset: Int, val width: Int)

@Serializable
internal data class BookMapReport(val revision: String, val issues: List<MapIssue>,
    val reviewed: MapReviewAnswer? = null, val reviewFailed: Boolean = false,
    val repaired: Set<Int> = emptySet(), val invalidatedBands: Set<Int> = emptySet())

private val repairLineRegex = Regex("""(?im)^[ \t]*(?:[-*][ \t]*)?\**REPAIR_CHAPTERS\**[ \t]*[:：][ \t]*(.*?)[ \t]*$""")
private val codeFenceRegex = Regex("""^```(?:json)?\s*([\s\S]*?)\s*```$""", RegexOption.IGNORE_CASE)

internal fun parseMapReviewReply(raw: String, allowedChapters: Set<Int>): Pair<String, List<MapReviewSuggestion>> {
    val lines = raw.lines()
    var matchIndex = -1
    var endIndex = -1
    var jsonPayload: String? = null
    for (index in lines.indices.reversed()) {
        val line = lines[index].trim()
        val match = repairLineRegex.matchEntire(line)
        if (match != null) {
            matchIndex = index
            endIndex = index
            val inline = match.groupValues[1].trim()
            if (inline.startsWith("```") && !inline.endsWith("```") && index + 1 < lines.size) {
                val collected = mutableListOf(inline)
                var cursor = index + 1
                while (cursor < lines.size) {
                    collected += lines[cursor]
                    endIndex = cursor
                    if (lines[cursor].trim() == "```") break
                    cursor++
                }
                jsonPayload = collected.joinToString("\n").trim()
            } else if (inline.isEmpty() && index + 1 < lines.size && lines[index + 1].trim().startsWith("```")) {
                val collected = mutableListOf<String>()
                var cursor = index + 1
                while (cursor < lines.size) {
                    collected += lines[cursor]
                    endIndex = cursor
                    if (cursor > index + 1 && lines[cursor].trim() == "```") break
                    cursor++
                }
                jsonPayload = collected.joinToString("\n").trim()
            } else {
                jsonPayload = inline
            }
            break
        }
    }
    if (matchIndex < 0 || jsonPayload == null) return raw.trim() to emptyList()
    val unwrapped = codeFenceRegex.matchEntire(jsonPayload)?.groupValues?.get(1)?.trim() ?: jsonPayload
    val arrayStart = unwrapped.indexOf('[')
    val arrayEnd = unwrapped.lastIndexOf(']')
    val parsedSuggestions = if (arrayStart in 0..arrayEnd) {
        runCatching {
            val array = AiJson.parseToJsonElement(unwrapped.substring(arrayStart, arrayEnd + 1)).jsonArray
            val seen = mutableSetOf<Int>()
            array.mapNotNull { item ->
                val obj = runCatching { item.jsonObject }.getOrNull() ?: return@mapNotNull null
                val number = obj["chapter"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null
                val chapterIndex = number - 1
                if (chapterIndex !in allowedChapters || !seen.add(chapterIndex)) return@mapNotNull null
                val reason = obj["reason"]?.jsonPrimitive?.content?.trim()?.take(120).orEmpty()
                    .ifEmpty { "建议重新生成本章" }
                MapReviewSuggestion(chapterIndex, reason)
            }
        }.getOrNull()
    } else null
    if (parsedSuggestions == null) return raw.trim() to emptyList()
    val cleanedLines = lines.toMutableList().apply { subList(matchIndex, endIndex + 1).clear() }
    val cleaned = cleanedLines.joinToString("\n").trim()
        .ifEmpty { if (parsedSuggestions.isEmpty()) raw.trim() else "模型建议重新生成以下章节。" }
    return cleaned to parsedSuggestions
}

internal fun pendingBandCandidates(
    chapters: List<ChapterEntity>,
    bound: ReadingScope,
    existing: Collection<StoryBand>
): List<MapBandCandidate> {
    val completed = chapters.filter {
        it.chapterIndex < bound.maxChapterIndex ||
            (it.chapterIndex == bound.maxChapterIndex && it.charCount <= bound.maxCharOffset)
    }.associateBy { it.chapterIndex }
    if (completed.isEmpty()) return emptyList()
    val existingRanges = existing.mapTo(hashSetOf()) { it.first to it.last }
    val maxChapter = completed.keys.maxOrNull() ?: return emptyList()
    return buildList {
        for (width in listOf(8, 64, 512)) {
            val maxEnd = (maxChapter + 1) / width * width - 1
            var end = maxEnd
            while (end >= width - 1) {
                val first = end + 1 - width
                if ((first to end) !in existingRanges) {
                    val endChapter = completed[end]
                    if (endChapter != null && (first..end).all { it in completed }) {
                        add(MapBandCandidate(first, end, endChapter.charCount, width))
                    }
                }
                end -= width
            }
        }
    }
}

internal class BookMapReportStore(context: Context) {
    private val prefs = context.getSharedPreferences("companion_map_report", Context.MODE_PRIVATE)
    fun read(book: Long): BookMapReport? = prefs.getString("book/$book", null)?.let {
        runCatching { AiJson.decodeFromString<BookMapReport>(it) }.getOrNull()
    }

    /** All workers and screens in this process share the same read/merge/write boundary. */
    fun update(book: Long, change: (BookMapReport?) -> BookMapReport?): BookMapReport? = synchronized(lock) {
        val current = read(book)
        val next = change(current) ?: return@synchronized null
        if (current != next) check(prefs.edit().putString("book/$book", AiJson.encodeToString(next)).commit())
        next
    }

    fun observe(book: Long) = kotlinx.coroutines.flow.callbackFlow {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key == "book/$book") trySend(Unit)
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        trySend(Unit)
        awaitClose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate().map { read(book) }.distinctUntilChanged().flowOn(kotlinx.coroutines.Dispatchers.IO)

    private companion object { val lock = Any() }
}

internal fun mapRowKey(row: ChapterKnowledgeEntity?): String? = row?.let {
    ChapterKnowledgeCodec.hash("${it.sourceRevision}|${it.sourceHash}|${it.sourceEnd}|${it.createdAt}|${it.contentJson}")
}

internal object BookMapCheck {
    fun outlineLimit(length: Int) = (480L + length / 5).coerceAtMost(2400).toInt()
    fun briefLimit(length: Int) = (140L + length / 18).coerceAtMost(600).toInt()

    fun inspect(chapter: Int, body: String, row: ChapterKnowledgeEntity?, revision: String, full: Boolean = true): List<MapIssue> {
        val key = mapRowKey(row)
        val content = row?.let { runCatching { AiJson.decodeFromString<ChapterKnowledge>(it.contentJson) }.getOrNull() }
        val manual = content?.userEdited == true
        fun issue(kind: MapIssueKind) = MapIssue(chapter, body.length, kind, key, manual)
        if (row == null) return if (body.isBlank()) emptyList() else listOf(issue(MapIssueKind.MISSING))
        if (content == null || row.sourceEnd < 0) return listOf(issue(MapIssueKind.EVIDENCE))
        if (row.sourceEnd > body.length) return if (full) listOf(issue(MapIssueKind.EVIDENCE)) else emptyList()
        if (row.sourceRevision != revision || ChapterKnowledgeCodec.hash(body.take(row.sourceEnd)) != row.sourceHash ||
            row.sourceEnd < body.length && !manual) return listOf(issue(MapIssueKind.MISSING))
        fun lengthIssue(kind: MapIssueKind) = issue(kind).copy(end = row.sourceEnd,
            through = content.batchEnd ?: chapter, throughOffset = if (content.batchEnd == null) row.sourceEnd else content.batchOffset)
        return buildList {
            if (content.evidenceWarnings || content.evidence().any { fact ->
                    fact.start < 0 || fact.end <= fact.start || fact.end > row.sourceEnd ||
                        fact.end - fact.start != fact.quote.length || !body.regionMatches(fact.start, fact.quote, 0, fact.quote.length)
                } || !manual && !content.localSourceOnly && content.summary.isEmpty()) add(issue(MapIssueKind.EVIDENCE))
            if (!content.localSourceOnly && content.outline.length > outlineLimit(row.sourceEnd)) add(lengthIssue(MapIssueKind.OUTLINE_LENGTH))
            if (!content.localSourceOnly && content.brief.length > briefLimit(row.sourceEnd)) add(lengthIssue(MapIssueKind.BRIEF_LENGTH))
        }
    }
}
