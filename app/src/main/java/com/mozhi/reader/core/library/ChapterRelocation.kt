package com.mozhi.reader.core.library

import com.mozhi.reader.core.database.entity.AnnotationEntity
import com.mozhi.reader.core.database.entity.AnnotationReplyEntity
import kotlinx.serialization.json.*
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.BookmarkEntity
import com.mozhi.reader.core.datastore.ChineseConversionMode

internal data class ChapterRelocation(
    val original: List<EditableChapterDraft>,
    val originalStarts: List<Int>,
    val chapters: List<EditableChapterDraft>,
    val starts: List<Int>
) {
    private data class Position(val chapter: Int, val offset: Int)

    // Both sets of intervals refer to the same reconstructed UTF-16 buffer. Never search by quote.
    private fun locate(index: Int, offset: Int, end: Int = offset, anchor: String? = null, beginning: Boolean = false): Position? {
        val body = original.getOrNull(index)?.body ?: return null
        if (offset !in 0..body.length || end !in offset..body.length) return null
        if (!anchor.isNullOrBlank()) {
            val saved = ReaderTextAnchorCodec.decode(anchor) ?: return null
            val current = ReaderTextAnchors.create(body, offset, end, ChineseConversionMode.OFF)
            if (saved != current) return null
        }
        // A new heading may consume the former first line. The beginning remains the beginning.
        if (beginning && index == 0 && offset == 0 && end == 0 && originalStarts[0] <= starts[0]) return Position(0, 0)
        val absolute = originalStarts[index] + offset
        val target = starts.binarySearch(absolute).let { if (it >= 0) it else -it - 2 }
        val next = chapters.getOrNull(target)?.body ?: return null
        val from = absolute - starts[target]
        val until = from + (end - offset)
        if (until > next.length || !next.regionMatches(from, body, offset, end - offset)) return null
        return Position(target, from)
    }

    private fun Position.anchor(length: Int = 0) = ReaderTextAnchorCodec.encode(
        ReaderTextAnchors.create(chapters[chapter].body, offset, offset + length, ChineseConversionMode.OFF)
    )

    fun book(row: BookEntity): BookEntity? {
        val current = locate(row.lastReadChapterIndex, row.lastReadCharOffset, anchor = row.lastReadLocator, beginning = true)
            ?: return null
        val furthest = locate(row.maxReachedChapterIndex, row.maxReachedCharOffset, beginning = true) ?: return null
        return row.copy(lastReadChapterIndex = current.chapter, lastReadCharOffset = current.offset,
            lastReadLocator = current.anchor(), maxReachedChapterIndex = furthest.chapter,
            maxReachedCharOffset = furthest.offset)
    }

    fun bookmark(row: BookmarkEntity): BookmarkEntity? {
        val point = locate(row.chapterIndex, row.charOffset, anchor = row.locatorJson) ?: return null
        if (row.locatorJson.isBlank() && row.excerpt.isBlank()) return null
        if (row.excerpt.isNotBlank() && !original[row.chapterIndex].body.substring(row.charOffset)
                .lineSequence().firstOrNull().orEmpty().trim().startsWith(row.excerpt)) return null
        if (row.excerpt.isNotBlank() && !chapters[point.chapter].body.substring(point.offset)
                .lineSequence().firstOrNull().orEmpty().trim().startsWith(row.excerpt)) return null
        return row.copy(chapterIndex = point.chapter, charOffset = point.offset, locatorJson = point.anchor())
    }

    fun reply(row: AnnotationReplyEntity): AnnotationReplyEntity? {
        val data = try { Json.parseToJsonElement(row.mediaJson).jsonObject }
            catch (_: IllegalArgumentException) { return null }
        if ("replyScopeChapter" !in data && "replyScopeOffset" !in data) return row
        val position = locate((data["replyScopeChapter"] as? JsonPrimitive)?.intOrNull ?: return null,
            (data["replyScopeOffset"] as? JsonPrimitive)?.intOrNull ?: return null) ?: return null
        return row.copy(mediaJson = JsonObject(data + mapOf("replyScopeChapter" to JsonPrimitive(position.chapter),
            "replyScopeOffset" to JsonPrimitive(position.offset))).toString())
    }

    fun annotation(row: AnnotationEntity): AnnotationEntity? {
        val point = locate(row.chapterIndex, row.startCharOffset, row.endCharOffset, row.textAnchorJson)
            ?: return null
        if (row.selectedText.isEmpty() || original[row.chapterIndex].body.substring(
                row.startCharOffset, row.endCharOffset) != row.selectedText) return null
        val scope = if (row.sourceScopeChapterIndex == null && row.sourceScopeCharOffset == null) null
            else locate(row.sourceScopeChapterIndex ?: return null, row.sourceScopeCharOffset ?: return null)
                ?: return null
        return row.copy(chapterIndex = point.chapter, startCharOffset = point.offset,
            endCharOffset = point.offset + row.selectedText.length, textAnchorJson = point.anchor(row.selectedText.length),
            sourceScopeChapterIndex = scope?.chapter, sourceScopeCharOffset = scope?.offset)
    }
}
