package com.mozhi.reader.feature.reader

internal class AnnotationJumpWait {
    var chapter: Int? = null
        private set
    private var remainingMillis = WAIT_MILLIS
    private var visibleSince: Long? = null

    fun navigateTo(chapterIndex: Int) {
        chapter = chapterIndex
        remainingMillis = WAIT_MILLIS
        visibleSince = null
    }

    fun visible(chapterIndex: Int, now: Long): Long? {
        if (chapter != chapterIndex) return null
        val started = visibleSince ?: now.also { visibleSince = it }
        return (remainingMillis - (now - started)).coerceAtLeast(0L)
    }

    fun pause(now: Long) {
        visibleSince?.let { remainingMillis = (remainingMillis - (now - it)).coerceAtLeast(0L) }
        visibleSince = null
    }

    fun release(chapterIndex: Int, now: Long): Boolean {
        if (visibleSince == null || visible(chapterIndex, now) != 0L) return false
        chapter = null
        visibleSince = null
        return true
    }

    companion object {
        const val WAIT_MILLIS = 30_000L
    }
}
