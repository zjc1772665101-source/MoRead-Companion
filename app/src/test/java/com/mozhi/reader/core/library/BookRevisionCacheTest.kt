package com.mozhi.reader.core.library

import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.BookSourceType
import com.mozhi.reader.core.database.entity.ChapterEntity
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class BookRevisionCacheTest {
    private fun book(n: Int = 1000) = BookEntity(id = 1, title = "测试", author = "",
        coverPath = null, epubPath = "", sourceType = BookSourceType.TXT, importedAt = 5,
        textVersion = 2, totalChapters = n)
    private fun chapters(n: Int) = List(n) { i ->
        ChapterEntity(bookId = 1, chapterIndex = i, title = "$i", href = "", charCount = 5,
            textByteOffset = i * 10L, textByteLength = 10)
    }
    private fun oldHash(book: BookEntity, chapters: List<ChapterEntity>, digest: String): String {
        val raw = listOf(book.id, book.importedAt, book.textVersion, book.totalChapters).joinToString(":") + ";" +
            chapters.sortedBy { it.chapterIndex }.joinToString("") {
                listOf(it.chapterIndex, it.charCount, it.textByteOffset, it.textByteLength).joinToString(":") + ";"
            } + digest
        return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).joinToString("") { "%02x".format(it) }
    }

    @Test fun thousandChapterMapLoadsCoordinateRowsOnlyOnceButRechecksBodyEveryTime() = runTest {
        val cache = BookRevisionCache()
        var book = book()
        val chapters = chapters(1000)
        var rows = 0
        var bodyChecks = 0
        var digest = "body-1"
        suspend fun revision() = cache.revision(1, { book }, { bodyChecks++; digest }, { rows += chapters.size; chapters })
        val expected = oldHash(book, chapters, digest)
        val results = (0 until 1000).map { async { revision() } }.awaitAll()
        assertTrue(results.all { it == expected })
        assertEquals(1000, rows) // Previously 1,000,000 chapter metadata rows.
        assertEquals(1000, bodyChecks)
        book = book.copy(lastReadCharOffset = 0, maxReachedCharOffset = 0, lastReadAt = 1000)
        assertEquals(expected, revision())
        assertEquals(1000, rows)
        digest = "body-edited"
        assertEquals(oldHash(book, chapters, digest), revision())
        assertEquals(2000, rows)
        // New process / restore builds a fresh cache; unchanged content retains the persisted SHA.
        assertEquals(oldHash(book, chapters, digest),
            BookRevisionCache().revision(1, { book }, { digest }, { chapters }))
    }

    @Test fun sameTextResplitSerializesReadersAndFailureStillInvalidatesCoordinates() = runTest {
        val cache = BookRevisionCache()
        val book = book(2)
        val digest = "same-unbroken-text"
        var chapters = chapters(2)
        var scans = 0
        suspend fun revision() = cache.revision(1, { book }, { digest }, { scans++; chapters })
        val first = revision()
        val publishing = CompletableDeferred<Unit>()
        val finishPublication = CompletableDeferred<Unit>()
        val writer = async {
            try {
                cache.mutate(1) {
                    chapters = listOf(chapters[0].copy(charCount = 6, textByteLength = 12),
                        chapters[1].copy(charCount = 4, textByteOffset = 12, textByteLength = 8))
                    publishing.complete(Unit)
                    finishPublication.await()
                    error("write failed after changing coordinates")
                }
            } catch (_: IllegalStateException) { }
        }
        publishing.await()
        val readers = List(16) { async { revision() } }
        yield()
        assertTrue(readers.none { it.isCompleted })
        finishPublication.complete(Unit)
        writer.await()
        val current = oldHash(book, chapters, digest)
        assertNotEquals(first, current)
        assertTrue(readers.awaitAll().all { it == current })
        assertEquals(2, scans)
    }

    @Test fun missingSourceDoesNotReturnWarmCache() = runTest {
        val cache = BookRevisionCache()
        cache.revision(1, { book(2) }, { "body" }, { chapters(2) })
        assertTrue(runCatching { cache.revision(1, { null }, { "body" }, { chapters(2) }) }.isFailure)
        assertTrue(runCatching { cache.revision(1, { book(2) },
            { throw BookTextException("SOURCE_MISSING", "missing") }, { chapters(2) }) }.isFailure)
    }
}
