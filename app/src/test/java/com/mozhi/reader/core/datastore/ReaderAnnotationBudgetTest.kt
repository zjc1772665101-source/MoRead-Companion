package com.mozhi.reader.core.datastore

import org.junit.Assert.*
import org.junit.Test

class ReaderAnnotationBudgetTest {
    private val settings = CompanionAutonomySettings(proactiveAnnotationsEnabled = true,
        annotationLimits = ProactiveAnnotationLimits(dailyMax = 10))

    @Test fun nearLimitAndExhaustedAreSeparateHints() {
        assertNull(settings.readerBudget(1, 2, 7, 0))
        val near = requireNotNull(settings.readerBudget(1, 2, 8, 0))
        val used = requireNotNull(settings.readerBudget(1, 2, 13, 0))
        assertNotEquals(near.key, used.key)
        assertEquals(30, used.suggested)
        assertEquals(0, used.remaining)
    }

    @Test fun boostsAreBoundToDayBookAndOriginalLimit() {
        val raised = settings.copy(dayBoosts = setOf("2:1:false:10:40"))
        assertEquals(40, raised.todayCap(1, false, 2))
        assertEquals(10, raised.todayCap(2, false, 2))
        assertEquals(10, raised.todayCap(1, false, 3))
        assertEquals(6, raised.copy(annotationLimits = ProactiveAnnotationLimits(dailyMax = 6)).todayCap(1, false, 2))
        assertNull(raised.copy(proactiveAnnotationsEnabled = false).readerBudget(1, 2, 40, 0))
    }
}
