package com.mozhi.reader.feature.reader

import org.junit.Assert.*
import org.junit.Test

class PlotSummaryRequestTest {
    @Test fun shortcutAndPersistedLegacyTurnRecoverTheSameRequiredTools() {
        assertTrue(PlotSummaryRequest.matches(PlotSummaryRequest.MESSAGE))
        assertTrue(PlotSummaryRequest.matches(PlotSummaryRequest.MESSAGE + "先读前情。最后调用 save_plot_summary 保存。"))
        assertFalse(PlotSummaryRequest.matches("介绍一下剧情梗概工具"))
        assertFalse(PlotSummaryRequest.matches(PlotSummaryRequest.MESSAGE + " 不用保存"))
        assertEquals(setOf("get_reading_progress","read_story_memory","read_book_section","save_plot_summary"),PlotSummaryRequest.tools)
        assertFalse("read_story_memory" in PlotSummaryRequest.MESSAGE)
    }
}
