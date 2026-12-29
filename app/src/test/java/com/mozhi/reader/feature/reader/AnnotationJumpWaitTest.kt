package com.mozhi.reader.feature.reader

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnotationJumpWaitTest {
    @Test fun sameChapterPagesKeepTheThirtySecondCountdown() {
        val wait = AnnotationJumpWait()
        wait.navigateTo(99)
        assertEquals(30_000L, wait.visible(99, 1_000))
        assertEquals(10_000L, wait.visible(99, 21_000))
        assertFalse(wait.release(99, 30_999))
        assertTrue(wait.release(99, 31_000))
        assertNull(wait.chapter)
    }

    @Test fun backgroundPausesAndChangingDestinationResets() {
        val wait = AnnotationJumpWait()
        wait.navigateTo(99)
        wait.visible(99, 1_000)
        wait.pause(20_000)
        assertFalse(wait.release(99, 50_000))
        assertEquals(11_000L, wait.visible(99, 50_000))
        wait.navigateTo(98)
        assertFalse(wait.release(99, 61_000))
        assertEquals(30_000L, wait.visible(98, 61_000))
        assertTrue(wait.release(98, 91_000))
    }
}
