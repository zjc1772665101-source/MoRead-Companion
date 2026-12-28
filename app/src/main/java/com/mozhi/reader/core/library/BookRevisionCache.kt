package com.mozhi.reader.core.library

import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.ChapterEntity
import java.security.MessageDigest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * The body store still checks the source archive and its digest on EVERY revision request.
 * Only the expensive, stable chapter-coordinate portion is reused. Coordinate publication
 * (including a same-text re-split) must hold the same stripe until its DB commit, and invalidate
 * even on failure. Never cache reading position, scope, or chapter bodies here.
 *
 * Lock order: BookContentMutation (if held) -> revision stripe -> body store. Callers of
 * [mutate] must not recursively call [revision] on the same stripe. The cache never persists,
 * so a backup restored before application initialization is always rechecked.
 */
internal class BookRevisionCache {
    private data class Key(
        val importedAt: Long, val textVersion: Int, val totalChapters: Int, val bodyDigest: String
    )
    private data class Entry(val key: Key, val revision: String)
    private val locks = Array(64) { Mutex() }
    private val cached = object : LinkedHashMap<Long, Entry>(32, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Entry>?) = size > 64
    }

    private fun lock(bookId: Long) = locks[(bookId and 63).toInt()]

    suspend fun revision(
        bookId: Long,
        readBook: suspend () -> BookEntity?,
        readDigest: suspend () -> String,
        readChapters: suspend () -> List<ChapterEntity>
    ): String = lock(bookId).withLock {
        val book = readBook() ?: throw BookTextException("SOURCE_MISSING", "书籍已不存在")
        val bodyDigest = readDigest()
        val key = Key(book.importedAt, book.textVersion, book.totalChapters, bodyDigest)
        synchronized(cached) { cached[bookId] }?.takeIf { it.key == key }?.let { return@withLock it.revision }
        // Keep the original persisted fingerprint format so existing chapter/map rows remain valid.
        val metadata = buildString {
            append(book.id).append(':').append(book.importedAt).append(':')
            append(book.textVersion).append(':').append(book.totalChapters).append(';')
            readChapters().sortedBy { it.chapterIndex }.forEach { chapter ->
                append(chapter.chapterIndex).append(':').append(chapter.charCount).append(':')
                append(chapter.textByteOffset).append(':').append(chapter.textByteLength).append(';')
            }
            append(bodyDigest)
        }
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(metadata.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        synchronized(cached) { cached[bookId] = Entry(key, hash) }
        hash
    }

    suspend fun <T> mutate(bookId: Long, publish: suspend () -> T): T = lock(bookId).withLock {
        synchronized(cached) { cached.remove(bookId) }
        // No other revision request for this stripe can cache an intermediate publication state.
        publish()
    }
}
