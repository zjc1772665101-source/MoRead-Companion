package com.mozhi.reader.feature.reader.engine

/** Immutable provenance of a rendered bitmap or scroll frame, never inferred from prefetch. */
data class ReaderVisibleReadSnapshot(
    val layoutGeneration: Int,
    val chapterIndex: Int,
    val pages: List<RenderPage.Laid>,
    val displayEnd: Int,
    val source: ReaderChapterSource
)

/** The last successfully mapped range, independent of paint/layout generation.
 * A same-source forward repaint may keep the older, narrower scope until mapping finishes.
 * Backward motion or changed source cannot reuse it. */
internal data class DrawnSourceBoundary(
    val chapterIndex: Int,
    val source: ReaderChapterSource,
    val displayStart: Int?,
    val displayEnd: Int
) {
    fun canRetain(previous: DrawnSourceBoundary): Boolean =
        chapterIndex > previous.chapterIndex ||
            (chapterIndex == previous.chapterIndex && source == previous.source && displayEnd >= previous.displayEnd)
}

/**
 * Exact exclusive body offset of the last drawn source character on this page.
 * Unlike `chapterPosition + charLength`, this accounts for inter-paragraph newlines and blank lines
 * skipped between lines, while falling back cleanly on synthetic-only pages (such as an overflowed
 * inline note page whose lines carry `chapterPosition = paragraphEnd` and `charLength = 0`).
 */
internal fun TextPage.drawnSourceEnd(): Int =
    lines.asSequence()
        .filter { it.charLength > 0 }
        .maxOfOrNull { it.chapterPosition + it.charLength }
        ?: (chapterPosition + charLength)

internal fun List<RenderPage.Laid>.drawnSourceEnd(): Int =
    asSequence()
        .flatMap { it.page.lines.asSequence() }
        .filter { it.charLength > 0 }
        .maxOfOrNull { it.chapterPosition + it.charLength }
        ?: lastOrNull()?.page?.drawnSourceEnd()
        ?: 0

/** Only fully drawn source lines/glyphs may extend the scroll viewport's spoiler boundary. */
internal fun TextPage.visibleReadEnd(clipTop: Float, clipBottom: Float): Int? {
    var end: Int? = null
    if (!isVertical) {
        for (line in lines) {
            if (line.charLength > 0 && line.lineBottom > clipTop && line.lineBottom <= clipBottom) {
                end = maxOf(end ?: 0, line.chapterPosition + line.charLength)
            }
        }
    } else {
        // In vertical writing frame x is physical y. Do not leap past an unread tail of
        // the first column just because a later, shorter column also fits on screen.
        reading@ for (line in lines) {
            if (line.charLength <= 0) continue
            var offset = line.chapterPosition
            for (column in line.columns) {
                if (column.sourceLength <= 0) continue
                if (column.end > clipBottom) break@reading
                offset += column.sourceLength
                if (column.end > clipTop) end = maxOf(end ?: 0, offset)
            }
        }
    }
    return end
}
