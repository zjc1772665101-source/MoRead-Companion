package com.mozhi.reader.feature.reader.engine

/**
 * 排进段落之间的纸书式夹批：零原文坐标占位，不写角色名，左侧配一条可调色的柔和细竖线。
 * 所有 [TextColumn.sourceLength] 与 [TextLine.charLength] 均为 0，划词、书签、听书与阅读进度不受影响。
 */
data class InlineNoteBlock(
    val anchor: Int,
    val annotationIds: List<Long>,
    val text: String,
    val extraCount: Int = 0,
    val maxLines: Int = 3,
    val barColorArgb: Int,
    val textColorArgb: Int,
    val fontScale: Float = com.mozhi.reader.core.datastore.DEFAULT_INLINE_NOTE_FONT_SCALE
)

/** 提取落在当前段落 [[start], [end]) 内的夹批；同段多条自动合并为一块，避免刷屏。 */
internal fun List<InlineNoteBlock>.anchoredIn(start: Int, end: Int): List<InlineNoteBlock> {
    if (isEmpty()) return emptyList()
    val matched = filter { it.anchor in start until maxOf(end, start + 1) && it.text.isNotBlank() }
        .sortedBy { it.anchor }
    if (matched.size <= 1) return matched
    val head = matched.first()
    val mergedIds = matched.flatMap { it.annotationIds }.distinct()
    val mergedExtra = matched.sumOf { it.extraCount } + (matched.size - 1)
    return listOf(head.copy(annotationIds = mergedIds, extraCount = mergedExtra))
}

/** 夹批上方紧贴所评段落，下方仍按标准段距拉开，归属一眼可辨。 */
internal fun inlineNoteTopGap(spec: TypesetSpec): Float =
    maxOf(spec.paragraphSpacing * 0.32f, spec.contentLineStep * 0.22f)

internal fun inlineNoteScale(
    spec: TypesetSpec,
    requestedScale: Float = com.mozhi.reader.core.datastore.DEFAULT_INLINE_NOTE_FONT_SCALE
): Float {
    val base = spec.contentFontSizePx.coerceAtLeast(1f)
    val requested = com.mozhi.reader.core.datastore.normalizeInlineNoteFontScale(requestedScale)
    val floor = if (spec.inlineNoteMinSizePx > 0f) spec.inlineNoteMinSizePx / base else 0f
    return maxOf(requested, floor).coerceAtMost(com.mozhi.reader.core.datastore.MAX_INLINE_NOTE_FONT_SCALE)
}

internal fun inlineNoteLines(
    block: InlineNoteBlock,
    left: Float,
    width: Float,
    spec: TypesetSpec,
    measure: TextMeasure,
    paragraphEnd: Int
): List<TextLine> {
    val cleaned = block.text.trim()
    if (cleaned.isEmpty() || width <= 0f) return emptyList()
    val scale = inlineNoteScale(spec, block.fontScale)
    val style = MeasuredTextStyle(false, textSizeScale = scale)
    val metrics = measure.metrics(style)
    val step = maxOf(metrics.textHeight * 1.34f, spec.contentLineStep * scale)
    val barWidth = if (spec.inlineNoteBarWidthPx > 0f) spec.inlineNoteBarWidthPx else maxOf(2f, spec.contentFontSizePx * 0.08f)
    val indent = spec.contentFontSizePx * 1.1f
    val barGap = maxOf(barWidth * 3.5f, spec.contentFontSizePx * 0.38f)
    val maxLeftShift = (width * 0.3f).coerceAtLeast(0f)
    val barLeft = left + indent.coerceAtMost(maxLeftShift)
    val textLeft = (barLeft + barWidth + barGap).coerceAtMost(left + width * 0.5f)
    val textWidth = (left + width - textLeft).coerceAtLeast(1f)
    val lineWidthInStyle = textWidth / scale

    val rawLines = mutableListOf<String>()
    cleaned.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.forEach { para ->
        val starts = measure.breakLines(para, false, lineWidthInStyle, 0f)
        starts.forEachIndexed { i, start ->
            val end = starts.getOrElse(i + 1) { para.length }
            rawLines += para.substring(start, end)
        }
    }
    if (rawLines.isEmpty()) return emptyList()
    val maxAllowed = block.maxLines.coerceAtLeast(1)
    val truncated = rawLines.size > maxAllowed
    val kept = rawLines.take(maxAllowed).toMutableList()
    val tailSuffix = buildString {
        if (truncated) append('…')
        if (block.extraCount > 0) append(" · +").append(block.extraCount)
    }
    if (tailSuffix.isNotEmpty()) {
        var last = kept.last()
        val widthsOfSuffix = measure.charWidths(tailSuffix, style).sum()
        while (last.isNotEmpty() && measure.charWidths(last, style).sum() + widthsOfSuffix > textWidth) {
            last = if (last.length >= 2 && last[last.length - 1].isLowSurrogate() && last[last.length - 2].isHighSurrogate()) {
                last.dropLast(2)
            } else {
                last.dropLast(1)
            }
        }
        kept[kept.lastIndex] = last.trimEnd() + tailSuffix
    }

    val radius = barWidth / 2f
    val edgePad = (step - metrics.textHeight).coerceAtLeast(0f) * 0.35f
    return kept.mapIndexed { index, segment ->
        val widths = measure.charWidths(segment, style)
        val clusters = mutableListOf<String>()
        val advances = mutableListOf<Float>()
        clusterText(segment, widths, 0, segment.length, clusters, advances)
        var x = textLeft
        val columns = clusters.mapIndexed { i, ch ->
            TextColumn(
                start = x,
                end = x + advances[i],
                charData = ch,
                syntaxColorArgb = block.textColorArgb,
                textSizeScale = scale,
                sourceLength = 0
            ).also { x += advances[i] }
        }
        val first = index == 0
        val last = index == kept.lastIndex
        val barTop = if (first) edgePad else 0f
        val barBottom = if (last) (step - edgePad).coerceAtLeast(barTop + barWidth) else step
        val bar = TextBlockDecoration(
            left = barLeft,
            top = barTop,
            right = barLeft + barWidth,
            bottom = barBottom,
            backgroundColorArgb = block.barColorArgb,
            borderTopLeftRadius = if (first) radius else 0f,
            borderTopRightRadius = if (first) radius else 0f,
            borderBottomLeftRadius = if (last) radius else 0f,
            borderBottomRightRadius = if (last) radius else 0f
        )
        TextLine(
            text = segment,
            columns = columns,
            lineTop = 0f,
            lineBase = metrics.textHeight - metrics.descent + edgePad * 0.5f,
            lineBottom = step,
            startX = barLeft,
            isTitle = false,
            isParagraphEnd = last,
            chapterPosition = paragraphEnd,
            charLength = 0,
            inlineDecorations = listOf(bar),
            inlineNoteIds = block.annotationIds
        )
    }
}

internal fun TextLine.moveInlineNoteTo(top: Float) {
    val delta = top - lineTop
    lineTop += delta
    lineBase += delta
    lineBottom += delta
    inlineDecorations = inlineDecorations.map { dec ->
        dec.copy(top = dec.top + delta, bottom = dec.bottom + delta)
    }
}

/** 命中段间夹批（包含左侧细竖线至行尾）即返回对应批注 ID。 */
fun TextPage.inlineNoteIdsAt(x: Float, y: Float): List<Long> =
    lines.firstOrNull { line ->
        if (line.inlineNoteIds.isEmpty() || y < line.lineTop || y >= line.lineBottom) return@firstOrNull false
        val end = line.columns.lastOrNull()?.end ?: line.startX
        x >= line.startX - 12f && x <= end + 16f
    }?.inlineNoteIds.orEmpty()
