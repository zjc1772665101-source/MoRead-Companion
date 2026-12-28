package com.mozhi.reader.core.library

import android.app.Application
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class BookTextStoreCompressionTest {

    @Test fun expensiveDigestIsCachedAcrossLargeBookReadsAndInvalidatedBySourceChanges() = runTest {
        val store = BookTextStore(RuntimeEnvironment.getApplication())
        val bookId = 22L
        val source = "测试原文甲乙丙丁。".repeat(220_000).toByteArray()
        val file = store.textFile(bookId)
        file.writeBytes(source)
        assertTrue(store.compact(bookId) > 0)
        val initial = store.contentRevision(bookId)
        val parallel = (1..16).map { kotlinx.coroutines.CoroutineScope(coroutineContext).async { store.contentRevision(bookId) } }.awaitAll()
        assertTrue(parallel.all { it == initial })
        repeat(96) { assertEquals(initial, store.contentRevision(bookId)) }
        assertEquals("112 reads share a single archive scan", 1, store.revisionScanCount())

        // A representation change (archive to plain) with no text change must preserve the hash.
        file.writeBytes(source)
        store.invalidate(bookId)
        assertEquals(initial,store.contentRevision(bookId))
        assertEquals(2,store.revisionScanCount())

        // An actual edit that keeps byte size and mtime still invalidates explicitly.
        val changed = "测试原文甲乙丙木。".repeat(220_000).toByteArray()
        val modified = file.lastModified()
        assertEquals(source.size,changed.size)
        file.writeBytes(changed)
        file.setLastModified(modified)
        store.invalidate(bookId)
        val updated = store.contentRevision(bookId)
        assertNotEquals(initial, updated)
        assertEquals(3, store.revisionScanCount())
        assertEquals("测试原文甲乙丙木。",store.readChapterStrict(bookId,0,"测试原文甲乙丙木。".toByteArray().size))
        assertTrue(store.compact(bookId)>0)
        assertEquals(updated,store.contentRevision(bookId))
        assertEquals(4,store.revisionScanCount())
        store.delete(bookId)
        assertTrue(runCatching { store.contentRevision(bookId) }.isFailure)
        store.textFile(bookId).writeBytes(source)
        assertEquals(initial,store.contentRevision(bookId))
    }

    @Test fun compressionPreservesContentRevisionAndStrictUtf16Coordinates() = runTest {
        val store = BookTextStore(RuntimeEnvironment.getApplication())
        val first = "甲🙂乙。".repeat(9000)
        val second = "后半章与批注位置一致。".repeat(4000)
        val firstBytes = first.toByteArray()
        val secondBytes = second.toByteArray()
        store.textFile(7).writeBytes(firstBytes + secondBytes)
        val before = store.contentRevision(7)
        assertTrue(store.compact(7) > 0)
        assertEquals(before, store.contentRevision(7))
        assertEquals(first, store.readChapterStrict(7, 0, firstBytes.size))
        assertEquals(second, store.readChapter(7, firstBytes.size.toLong(), secondBytes.size))
        assertEquals(second, store.readChapterStrict(7, firstBytes.size.toLong(), secondBytes.size))
    }
}
