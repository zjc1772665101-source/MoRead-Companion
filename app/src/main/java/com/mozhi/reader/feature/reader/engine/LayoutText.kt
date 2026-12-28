package com.mozhi.reader.feature.reader.engine

/**
 * Text measured by the layout engines, with a UTF-16 boundary map back to the source.
 * Inserted illustration placeholders occupy layout space but consume no source characters.
 */
internal data class LayoutText(
    val text: String,
    val sourceBoundary: IntArray,
    val markersByIndex: Map<Int, InlineMarkerReservation>
) {
    companion object {
        fun identity(text: String) = LayoutText(text, IntArray(text.length + 1) { it }, emptyMap())
    }
}

internal fun buildLayoutText(
    text: String,
    bodyOffset: Int,
    markers: List<InlineMarkerReservation>
): LayoutText {
    val byLocalOffset = markers
        .filter { it.charOffset in (bodyOffset + 1)..(bodyOffset + text.length) }
        .distinctBy { it.charOffset to it.kind }
        .groupBy { it.charOffset - bodyOffset }
    if (byLocalOffset.isEmpty()) return LayoutText.identity(text)
    val builder = StringBuilder(text.length + byLocalOffset.size)
    val boundaries = ArrayList<Int>(text.length + byLocalOffset.size + 1).apply { add(0) }
    val markerMap = mutableMapOf<Int, InlineMarkerReservation>()
    text.forEachIndexed { index, char ->
        builder.append(char)
        boundaries += index + 1
        byLocalOffset[index + 1].orEmpty().sortedBy { it.kind.ordinal }.forEach { marker ->
            markerMap[builder.length] = marker
            builder.append(MARKER_PLACEHOLDER)
            boundaries += index + 1
        }
    }
    return LayoutText(builder.toString(), boundaries.toIntArray(), markerMap)
}

private const val MARKER_PLACEHOLDER = '\u3000'
