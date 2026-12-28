package com.mozhi.reader.feature.reader

import com.mozhi.reader.core.datastore.ChineseConversionMode
import com.mozhi.reader.core.library.*
import com.mozhi.reader.core.text.ChineseTextConverter
import com.mozhi.reader.feature.reader.engine.ChineseChapterPresenter
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

class ReaderSearchLayoutTest {
    @Test fun searchSkipsOnlyUnusedLayoutAndKeepsOriginalHits() = runTest {
        val converter = ChineseTextConverter()
        val presenter = ChineseChapterPresenter(converter)
        val raw = "網際網路\n\uFFFC主機板🙂與数据库\n主機板"
        val layout = EpubLayoutChapterBundle(
            document = EpubLayoutChapter(chapterIndex = 0, href = "ch.xhtml", textLength = raw.length,
                blocks = listOf(
                    EpubLayoutBlock(orderIndex = 0, kind = EpubLayoutBlockKind.PARAGRAPH, textStart = 0,
                        textEnd = 4, element = EpubElementRef(tag = "p")),
                    EpubLayoutBlock(orderIndex = 1, kind = EpubLayoutBlockKind.PARAGRAPH, textStart = 6,
                        textEnd = raw.length, element = EpubElementRef(tag = "p"))
                )), resourcePaths = emptyMap(), fontPaths = emptyMap()
        )
        for (mode in ChineseConversionMode.entries) {
            var layoutReads = 0
            repeat(20) {
                val old = presenter.present(raw, layout, emptyList(), mode).body
                val optimized = presenter.present(raw, readSearchLayout(mode) {
                    layoutReads++
                    layout
                }, emptyList(), mode).body
                assertEquals(old, optimized)
                for (query in listOf("網際網路", "互联网", "主機板", "主板", "🙂", "\uFFFC")) {
                    assertEquals(searchChapterText(0, "標題", old, query),
                        searchChapterText(0, "標題", optimized, query))
                }
            }
            assertEquals(if (mode == ChineseConversionMode.OFF) 0 else 20, layoutReads)
        }
    }
}
