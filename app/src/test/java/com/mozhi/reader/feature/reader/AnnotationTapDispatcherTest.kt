package com.mozhi.reader.feature.reader

import androidx.compose.ui.geometry.Offset
import com.mozhi.reader.core.datastore.AnnotationOpenTrigger
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AnnotationTapDispatcherTest {
    @Test fun nonAnnotationTapFallsBackImmediately() = runTest {
        val dispatcher = AnnotationTapDispatcher(backgroundScope, doubleTapTimeoutMs = 220L, doubleTapSlopPx = 48f)
        var opened = 0
        var fallback = 0
        dispatcher.dispatch(
            trigger = AnnotationOpenTrigger.DOUBLE_TAP,
            position = Offset(10f, 10f),
            annotationIds = emptyList(),
            onOpenAnnotation = { opened++ },
            onFallback = { fallback++ }
        )
        assertEquals(0, opened)
        assertEquals(1, fallback)
    }

    @Test fun singleTapOpensAnnotationImmediately() = runTest {
        val dispatcher = AnnotationTapDispatcher(backgroundScope, doubleTapTimeoutMs = 220L, doubleTapSlopPx = 48f)
        var openedIds: List<Long> = emptyList()
        var fallback = 0
        dispatcher.dispatch(
            trigger = AnnotationOpenTrigger.SINGLE_TAP,
            position = Offset(10f, 10f),
            annotationIds = listOf(1L, 2L),
            onOpenAnnotation = { openedIds = it },
            onFallback = { fallback++ }
        )
        assertEquals(listOf(1L, 2L), openedIds)
        assertEquals(0, fallback)
    }

    @Test fun doubleTapSingleClickFallsBackAfterTimeout() = runTest {
        val dispatcher = AnnotationTapDispatcher(backgroundScope, doubleTapTimeoutMs = 220L, doubleTapSlopPx = 48f)
        var opened = 0
        var fallback = 0
        dispatcher.dispatch(
            trigger = AnnotationOpenTrigger.DOUBLE_TAP,
            position = Offset(10f, 10f),
            annotationIds = listOf(7L),
            onOpenAnnotation = { opened++ },
            onFallback = { fallback++ }
        )
        advanceTimeBy(219L)
        runCurrent()
        assertEquals(0, opened)
        assertEquals(0, fallback)
        advanceTimeBy(1L)
        runCurrent()
        assertEquals(0, opened)
        assertEquals(1, fallback)
    }

    @Test fun doubleTapSecondClickWithinWindowOpensAnnotationWithoutFallback() = runTest {
        val dispatcher = AnnotationTapDispatcher(backgroundScope, doubleTapTimeoutMs = 220L, doubleTapSlopPx = 48f)
        val opened = mutableListOf<List<Long>>()
        var fallback = 0
        dispatcher.dispatch(
            trigger = AnnotationOpenTrigger.DOUBLE_TAP,
            position = Offset(100f, 100f),
            annotationIds = listOf(7L),
            onOpenAnnotation = { opened += it },
            onFallback = { fallback++ }
        )
        advanceTimeBy(120L)
        runCurrent()
        dispatcher.dispatch(
            trigger = AnnotationOpenTrigger.DOUBLE_TAP,
            position = Offset(120f, 110f),
            annotationIds = listOf(7L, 8L),
            onOpenAnnotation = { opened += it },
            onFallback = { fallback++ }
        )
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(listOf(listOf(7L, 8L)), opened)
        assertEquals(0, fallback)
    }

    @Test fun cancelPreventsPendingFallback() = runTest {
        val dispatcher = AnnotationTapDispatcher(backgroundScope, doubleTapTimeoutMs = 220L, doubleTapSlopPx = 48f)
        var fallback = 0
        dispatcher.dispatch(
            trigger = AnnotationOpenTrigger.DOUBLE_TAP,
            position = Offset(50f, 50f),
            annotationIds = listOf(9L),
            onOpenAnnotation = {},
            onFallback = { fallback++ }
        )
        dispatcher.cancel()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(0, fallback)
    }

    @Test fun bypassDoubleTapFallsBackImmediately() = runTest {
        val dispatcher = AnnotationTapDispatcher(backgroundScope, doubleTapTimeoutMs = 220L, doubleTapSlopPx = 48f)
        var opened = 0
        var fallback = 0
        dispatcher.dispatch(
            trigger = AnnotationOpenTrigger.DOUBLE_TAP,
            position = Offset(50f, 50f),
            annotationIds = listOf(9L),
            bypassDoubleTap = true,
            onOpenAnnotation = { opened++ },
            onFallback = { fallback++ }
        )
        assertEquals(0, opened)
        assertEquals(1, fallback)
        assertTrue(true)
    }

    @Test fun pointerDownWithinSlopPausesTimeoutSoSlowSecondTapStillOpensAnnotation() = runTest {
        val dispatcher = AnnotationTapDispatcher(backgroundScope, doubleTapTimeoutMs = 220L, doubleTapSlopPx = 48f)
        val opened = mutableListOf<List<Long>>()
        var fallback = 0
        dispatcher.dispatch(
            trigger = AnnotationOpenTrigger.DOUBLE_TAP,
            position = Offset(100f, 100f),
            annotationIds = listOf(7L),
            onOpenAnnotation = { opened += it },
            onFallback = { fallback++ }
        )
        advanceTimeBy(150L)
        runCurrent()
        dispatcher.onPointerDown(Offset(110f, 105f))
        advanceTimeBy(150L)
        runCurrent()
        // 总时长 300ms > 220ms，但手指仍按在双击容差内，不能抢先翻页
        assertEquals(0, fallback)
        assertTrue(opened.isEmpty())
        advanceTimeBy(10L)
        runCurrent()
        dispatcher.dispatch(
            trigger = AnnotationOpenTrigger.DOUBLE_TAP,
            position = Offset(110f, 105f),
            annotationIds = listOf(7L),
            onOpenAnnotation = { opened += it },
            onFallback = { fallback++ }
        )
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(listOf(listOf(7L)), opened)
        assertEquals(0, fallback)
    }

    @Test fun pointerDownOutsideSlopCancelsPendingFallback() = runTest {
        val dispatcher = AnnotationTapDispatcher(backgroundScope, doubleTapTimeoutMs = 220L, doubleTapSlopPx = 48f)
        var fallback = 0
        dispatcher.dispatch(
            trigger = AnnotationOpenTrigger.DOUBLE_TAP,
            position = Offset(100f, 100f),
            annotationIds = listOf(7L),
            onOpenAnnotation = {},
            onFallback = { fallback++ }
        )
        advanceTimeBy(100L)
        runCurrent()
        dispatcher.onPointerDown(Offset(250f, 100f))
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(0, fallback)
    }

    @Test fun pointerDownFollowedByCancelSimulatingLongPressOrDragPreventsFallback() = runTest {
        val dispatcher = AnnotationTapDispatcher(backgroundScope, doubleTapTimeoutMs = 220L, doubleTapSlopPx = 48f)
        var fallback = 0
        dispatcher.dispatch(
            trigger = AnnotationOpenTrigger.DOUBLE_TAP,
            position = Offset(100f, 100f),
            annotationIds = listOf(7L),
            onOpenAnnotation = {},
            onFallback = { fallback++ }
        )
        advanceTimeBy(100L)
        runCurrent()
        dispatcher.onPointerDown(Offset(105f, 100f))
        dispatcher.cancel()
        advanceTimeBy(500L)
        runCurrent()
        assertEquals(0, fallback)
    }
}
