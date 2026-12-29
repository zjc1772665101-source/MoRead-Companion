package com.mozhi.reader.ai.knowledge

import android.content.Context
import com.mozhi.reader.ai.client.AiJson
import com.mozhi.reader.core.database.entity.ChapterKnowledgeEntity
import com.mozhi.reader.core.retrieval.ReadingScope
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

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
internal data class MapReviewAnswer(val text: String, val through: Int, val end: Int) {
    fun visible(scope: ReadingScope) = scope.allowsPosition(through, end)
}

@Serializable
internal data class BookMapReport(val revision: String, val issues: List<MapIssue>,
    val reviewed: MapReviewAnswer? = null, val reviewFailed: Boolean = false,
    val repaired: Set<Int> = emptySet(), val invalidatedBands: Set<Int> = emptySet())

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
