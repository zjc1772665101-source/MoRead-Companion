package com.mozhi.reader.feature.reader.engine

import com.mozhi.reader.core.datastore.InlineNoteBarColors
import com.mozhi.reader.feature.reader.render.AnnotationInk
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class InlineNoteLayoutTest {
    private val measure = object : TextMeasure {
        override fun metrics(isTitle: Boolean): LineMetrics {
            val h = if (isTitle) 24f else 20f
            return LineMetrics(textHeight = h, descent = 4f)
        }

        override fun charWidths(text: String, isTitle: Boolean): FloatArray =
            FloatArray(text.length) { if (isTitle) 22f else 18f }

        override fun breakLines(text: String, isTitle: Boolean, availableWidth: Float, firstLineIndent: Float): IntArray {
            val step = (availableWidth / 18f).toInt().coerceAtLeast(1)
            val list = mutableListOf(0)
            var i = step
            while (i < text.length) {
                list += i
                i += step
            }
            return list.toIntArray()
        }

        override fun indentColumnWidth(): Float = 18f
    }

    private fun spec(fontPx: Float = 20f, minPx: Float = 11.5f): TypesetSpec = TypesetSpec(
        visibleWidth = 240f,
        visibleHeight = 600f,
        contentLineStep = fontPx * 1.6f,
        titleLineStep = fontPx * 1.8f,
        paragraphSpacing = fontPx * 0.8f,
        blankLineSpacing = fontPx,
        titleTopSpacing = 12f,
        titleBottomSpacing = 12f,
        contentFontSizePx = fontPx,
        titleFontSizePx = fontPx * 1.2f,
        inlineNoteMinSizePx = minPx,
        inlineNoteBarWidthPx = 3f
    )

    @Test fun scaleRespectsUserFreedomClampsRangeAndKeepsCrashFloor() {
        assertEquals(0.74f, inlineNoteScale(spec(fontPx = 20f, minPx = 7f)), 0.001f)
        assertEquals(0.55f, inlineNoteScale(spec(fontPx = 20f, minPx = 7f), 0.55f), 0.001f)
        assertEquals(1.20f, inlineNoteScale(spec(fontPx = 20f, minPx = 7f), 1.20f), 0.001f)
        assertEquals(0.55f, inlineNoteScale(spec(fontPx = 20f, minPx = 7f), 0.20f), 0.001f)
        assertEquals(1.20f, inlineNoteScale(spec(fontPx = 20f, minPx = 7f), 2.00f), 0.001f)
        assertEquals(0.74f, inlineNoteScale(spec(fontPx = 20f, minPx = 7f), Float.NaN), 0.001f)
        assertEquals(0.70f, inlineNoteScale(spec(fontPx = 10f, minPx = 7f), 0.55f), 0.001f)
    }

    @Test fun inlineNoteBlockUsesRequestedFontScaleInTypesetColumns() {
        val body = "正文段落用来校验夹批字号缩放。"
        val small = ChapterTypesetter(spec(fontPx = 20f, minPx = 7f), measure).typeset(
            chapterIndex = 0,
            title = "测试",
            body = body,
            inlineNotes = listOf(
                InlineNoteBlock(anchor = 4, annotationIds = listOf(1), text = "小号夹批", barColorArgb = 0x38202020, textColorArgb = 0xA8202020.toInt(), fontScale = 0.58f)
            )
        ).pages.flatMap { it.lines }.first { it.inlineNoteIds.isNotEmpty() }
        val large = ChapterTypesetter(spec(fontPx = 20f, minPx = 7f), measure).typeset(
            chapterIndex = 0,
            title = "测试",
            body = body,
            inlineNotes = listOf(
                InlineNoteBlock(anchor = 4, annotationIds = listOf(2), text = "大号夹批", barColorArgb = 0x38202020, textColorArgb = 0xA8202020.toInt(), fontScale = 1.15f)
            )
        ).pages.flatMap { it.lines }.first { it.inlineNoteIds.isNotEmpty() }
        assertEquals(0.58f, small.columns.first().textSizeScale, 0.001f)
        assertEquals(1.15f, large.columns.first().textSizeScale, 0.001f)
        assertTrue(large.lineBottom - large.lineTop > small.lineBottom - small.lineTop)
    }

    @Test fun multipleNotesInSameParagraphMergeIntoOneBlockWithZeroSourceLengthAndEllipsis() {
        val body = "这是第一段正文，用来测试夹批排版和零原文坐标。\n这是第二段正文。"
        val firstEnd = body.indexOf('\n')
        val longText = "这是一条足够长的伴读夹批内容，需要超过三行显示并在第三行末尾优雅省略。".repeat(3)
        val blocks = listOf(
            InlineNoteBlock(anchor = 4, annotationIds = listOf(11), text = longText, maxLines = 3, barColorArgb = 0x38202020, textColorArgb = 0xA8202020.toInt()),
            InlineNoteBlock(anchor = firstEnd - 1, annotationIds = listOf(12), text = "第二条", maxLines = 3, barColorArgb = 0x38202020, textColorArgb = 0xA8202020.toInt())
        )
        val merged = blocks.anchoredIn(0, firstEnd)
        assertEquals(1, merged.size)
        assertEquals(listOf(11L, 12L), merged.single().annotationIds)
        assertEquals(1, merged.single().extraCount)

        val chapter = ChapterTypesetter(spec(), measure).typeset(
            chapterIndex = 0,
            title = "测试章",
            body = body,
            inlineNotes = blocks
        )
        val noteLines = chapter.pages.flatMap { it.lines }.filter { it.inlineNoteIds.isNotEmpty() }
        assertEquals(3, noteLines.size)
        assertTrue(noteLines.all { it.charLength == 0 })
        assertTrue(noteLines.all { it.columns.all { col -> col.sourceLength == 0 } })
        assertTrue(noteLines.all { it.inlineDecorations.size == 1 })
        assertTrue(noteLines.last().text.endsWith("… · +1"))

        val hitPage = chapter.pages.first { page -> page.lines.any { it.inlineNoteIds.isNotEmpty() } }
        val targetLine = hitPage.lines.first { it.inlineNoteIds.isNotEmpty() }
        val hitY = (targetLine.lineTop + targetLine.lineBottom) / 2f
        assertEquals(listOf(11L, 12L), hitPage.inlineNoteIdsAt(targetLine.startX + 4f, hitY))
    }

    @Test fun softDefaultBarColorIsSubtleAndPresetsNormalizeSafely() {
        val text = 0xFF222222.toInt()
        val accent = 0xFF815400.toInt()
        val softLight = AnnotationInk.inlineNoteBarColor(InlineNoteBarColors.SOFT, false, text, accent)
        val softDark = AnnotationInk.inlineNoteBarColor(InlineNoteBarColors.SOFT, true, 0xFFEAEAEA.toInt(), accent)
        assertTrue(((softLight ushr 24) and 0xFF) in 48..68)
        assertTrue(((softDark ushr 24) and 0xFF) in 52..72)

        val multi = AnnotationInk.inlineNoteBarColor(
            InlineNoteBarColors.SOFT, false, text, accent, personaColorTag = "bamboo", multiPersona = true
        )
        assertNotEquals(softLight, multi)
        assertEquals(InlineNoteBarColors.SOFT, InlineNoteBarColors.normalize("unknown"))
        assertEquals("#336699", InlineNoteBarColors.normalize("#336699"))
        assertEquals(InlineNoteBarColors.AMBER, InlineNoteBarColors.normalize("AMBER"))
    }

    @Test fun adjacentHalfOpenParagraphsDoNotDuplicateEndAnchoredNote() {
        val blocks = listOf(
            InlineNoteBlock(anchor = 19, annotationIds = listOf(1), text = "第一段末批注", barColorArgb = 0x38202020, textColorArgb = 0xA8202020.toInt()),
            InlineNoteBlock(anchor = 20, annotationIds = listOf(2), text = "第二段首批注", barColorArgb = 0x38202020, textColorArgb = 0xA8202020.toInt())
        )
        assertEquals(listOf(listOf(1L)), blocks.anchoredIn(0, 20).map { it.annotationIds })
        assertEquals(listOf(listOf(2L)), blocks.anchoredIn(20, 40).map { it.annotationIds })
    }

    @Test fun drawnSourceEndIncludesInterParagraphNewlinesAndFallsBackOnNoteOnlyPage() {
        val body = "第一段文字内容\n\n第二段文字内容"
        val chapter = ChapterTypesetter(spec(), measure).typeset(
            chapterIndex = 0,
            title = "",
            body = body
        )
        val page = chapter.pages.first()
        // 漏算中间两个 '\n' 时 chapterPosition + charLength 会小于 body.length
        assertTrue(page.chapterPosition + page.charLength < body.length)
        assertEquals(body.length, page.drawnSourceEnd())

        val overflowNote = inlineNoteLines(
            block = InlineNoteBlock(
                anchor = 4,
                annotationIds = listOf(99),
                text = "一段很长的溢出夹批",
                barColorArgb = 0x38202020,
                textColorArgb = 0xA8202020.toInt()
            ),
            left = 0f,
            width = 240f,
            spec = spec(),
            measure = measure,
            paragraphEnd = 42
        )
        val noteOnlyPage = TextPage(index = 1, lines = overflowNote, chapterPosition = 42, charLength = 0, height = 40f)
        assertEquals(42, noteOnlyPage.drawnSourceEnd())
    }

    @Test fun selfContainedNotesStayVisibleAndCrossParagraphNotesLatchWithinSamePage() {
        val body = "第一段正文内容足够长。\n第二段正文内容也很长。\n第三段正文。"
        val firstParagraphEnd = body.indexOf('\n')
        val selfContained = com.mozhi.reader.core.database.entity.AnnotationEntity(
            id = 1, bookId = 1, personaId = 7, chapterIndex = 0,
            startCharOffset = 0, endCharOffset = 5, selectedText = body.substring(0, 5),
            note = "段内夹批", proactiveJobId = 10,
            sourceScopeChapterIndex = 0, sourceScopeCharOffset = firstParagraphEnd, createdAt = 1
        )
        val crossParagraph = selfContained.copy(
            id = 2, note = "引用后文的夹批", sourceScopeCharOffset = body.length
        )
        assertTrue(isParagraphSelfContainedAnnotation(selfContained, body))
        assertFalse(isParagraphSelfContainedAnnotation(crossParagraph, body))

        val admission = InlineNoteAdmission()
        val beforeReach = admission.admit(
            listOf(selfContained, crossParagraph),
            currentChapter = 0, currentCharOffset = 0,
            readFrontier = com.mozhi.reader.core.retrieval.ReadingScope.upto(0, 0),
            chapterSourceBody = { body }
        )
        assertEquals(listOf(1L), beforeReach.map { it.id })

        val afterReach = admission.admit(
            listOf(selfContained, crossParagraph),
            currentChapter = 0, currentCharOffset = 0,
            readFrontier = com.mozhi.reader.core.retrieval.ReadingScope.upto(0, body.length),
            chapterSourceBody = { body }
        )
        assertEquals(listOf(1L, 2L), afterReach.map { it.id })

        // 同一页因夹批展开挤走后行导致 visibleSourceEnd 缩减时，已展开的跨段批注不反悔
        val shrunkSamePage = admission.admit(
            listOf(selfContained, crossParagraph),
            currentChapter = 0, currentCharOffset = 0,
            readFrontier = com.mozhi.reader.core.retrieval.ReadingScope.upto(0, firstParagraphEnd - 1),
            chapterSourceBody = { body }
        )
        assertEquals(listOf(1L, 2L), shrunkSamePage.map { it.id })

        // 真正往回翻或换章后重置锁存
        val turnedBack = admission.admit(
            listOf(selfContained, crossParagraph),
            currentChapter = 0, currentCharOffset = 10,
            readFrontier = com.mozhi.reader.core.retrieval.ReadingScope.upto(0, firstParagraphEnd - 1),
            chapterSourceBody = { body }
        )
        assertEquals(listOf(1L, 2L), turnedBack.map { it.id })
        val afterBackward = admission.admit(
            listOf(selfContained, crossParagraph),
            currentChapter = 0, currentCharOffset = 0,
            readFrontier = com.mozhi.reader.core.retrieval.ReadingScope.upto(0, firstParagraphEnd - 1),
            chapterSourceBody = { body }
        )
        assertEquals(listOf(1L), afterBackward.map { it.id })
    }

    @Test fun bottomAlignShiftsInlineNoteDecorationBarWithItsLine() {
        val body = "第一段正文用来撑满页面。\n".repeat(12) + "最后一段正文。"
        val noteSpec = spec(fontPx = 20f).copy(visibleHeight = 320f, bottomAlign = true)
        val chapter = ChapterTypesetter(noteSpec, measure).typeset(
            chapterIndex = 0,
            title = "",
            body = body,
            inlineNotes = listOf(
                InlineNoteBlock(
                    anchor = 5,
                    annotationIds = listOf(7),
                    text = "夹批竖线对齐验证",
                    barColorArgb = 0x38202020,
                    textColorArgb = 0xA8202020.toInt()
                )
            )
        )
        val noteLine = chapter.pages.first().lines.first { it.inlineNoteIds.isNotEmpty() }
        val bar = noteLine.inlineDecorations.single()
        assertTrue(bar.top >= noteLine.lineTop - 0.1f)
        assertTrue(bar.bottom <= noteLine.lineBottom + 0.1f)
        assertTrue(bar.bottom > bar.top)
    }
}
