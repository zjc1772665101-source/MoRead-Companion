package com.mozhi.reader.feature.reader

import com.mozhi.reader.core.epub.EpubTextExtractor
import com.mozhi.reader.feature.reader.engine.dragSelectionHandle

/** Inclusive offsets in the original chapter body, independent of how its pages are laid out. */
@ConsistentCopyVisibility
internal data class ChapterTextSelection private constructor(
    val chapterIndex: Int,
    private val word: IntRange,
    val startOffset: Int,
    val endOffset: Int,
    private val grip: Grip
) {
    constructor(chapterIndex: Int, word: IntRange) :
        this(chapterIndex, word, word.first, word.last, Grip.WORD)

    private enum class Grip { WORD, START, END, RELEASED }

    val dragging: Boolean get() = grip != Grip.RELEASED
    val bodyRange: IntRange get() = startOffset..endOffset

    /** The start handle wins a tie, including when a single cluster's handles overlap. */
    fun grabHandle(startDistance: Float, endDistance: Float, radiusPx: Float): ChapterTextSelection? =
        when {
            startDistance > radiusPx && endDistance > radiusPx -> null
            startDistance <= endDistance -> withBounds(startOffset, endOffset, Grip.START)
            else -> withBounds(startOffset, endOffset, Grip.END)
        }

    /** A long press expands around the original word; a grabbed handle moves one endpoint. */
    fun draggedTo(hit: IntRange): ChapterTextSelection {
        if (grip == Grip.START || grip == Grip.END) {
            val fromStart = grip == Grip.START
            val moved = dragSelectionHandle(
                startOffset, endOffset, if (fromStart) hit.first else hit.last, fromStart
            )
            return withBounds(moved.start, moved.end, if (moved.draggingStart) Grip.START else Grip.END)
        }
        return when {
            hit.first < word.first -> withBounds(hit.first, word.last)
            hit.last > word.last -> withBounds(word.first, hit.last)
            else -> withBounds(word.first, word.last)
        }
    }

    fun released() = withBounds(startOffset, endOffset, Grip.RELEASED)

    fun textIn(body: String?): String {
        if (body == null) return ""
        val start = startOffset.coerceIn(0, body.length)
        val endExclusive = (endOffset + 1).coerceIn(start, body.length)
        return body.substring(start, endExclusive).replace(
            EpubTextExtractor.INLINE_IMAGE_CHAR.toString(), EpubTextExtractor.IMAGE_PLACEHOLDER
        )
    }

    private fun withBounds(start: Int, end: Int, newGrip: Grip = grip): ChapterTextSelection =
        if (start == startOffset && end == endOffset && newGrip == grip) this
        else copy(startOffset = start, endOffset = end, grip = newGrip)
}
