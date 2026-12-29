package com.mozhi.reader.core.database.dao

import java.util.TreeMap

/**
 * Process-local invalidation of reconstructible indexes. Track prefix revisions:
 * finishing tomorrow's chapter must not invalidate today's already-read context.
 * The bounded journal is not persisted; eviction conservatively invalidates caches.
 */
internal object StoryIndexRevision {
    private class Stamp(var floor: Long, val rows: TreeMap<Int,Long> = TreeMap())
    private var clock = 0L
    private val books = object : LinkedHashMap<Long,Stamp>(16,.75f,true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long,Stamp>?) = size > 16
    }
    private fun state(bookId: Long) = books.getOrPut(bookId) { Stamp(++clock) }

    @Synchronized fun current(bookId: Long, through: Int = Int.MAX_VALUE): Long {
        val stamp = state(bookId)
        return stamp.rows.headMap(through,true).values.maxOrNull()?.coerceAtLeast(stamp.floor) ?: stamp.floor
    }

    @Synchronized private fun touch(bookId: Long, chapter: Int) {
        val stamp = state(bookId)
        stamp.rows[chapter] = ++clock
        if (stamp.rows.size > 30_000) {
            stamp.floor = clock
            stamp.rows.clear()
        }
    }

    suspend fun <T> writing(bookId: Long, chapter: Int, block: suspend () -> T): T {
        touch(bookId,chapter)
        return try { block() } finally { touch(bookId,chapter) }
    }
}
