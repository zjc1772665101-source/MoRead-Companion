package com.mozhi.reader.core.library

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.attribute.BasicFileAttributes
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Reads chapter bodies out of the per-book `text.mz` blob.
 *
 * One file per book with byte ranges on the chapter rows means a chapter read is a single seek,
 * the index is already in memory from `LibraryRepository.getChapters`, and deleting a book is one
 * directory removal.
 */
@Singleton
class BookTextStore @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val decoded = object : LinkedHashMap<CacheKey, String>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<CacheKey, String>): Boolean =
            size > DECODED_CACHE_SIZE
    }

    // A content digest is expensive: compressed archives may need to decompress the entire book.
    // Keep only identities and digests; sanctioned rewrites also invalidate explicitly.
    private data class ArchiveStamp(val size: Long, val modified: java.nio.file.attribute.FileTime, val key: Any?)
    private data class Revision(val stamp: ArchiveStamp, val hash: String)
    private val revisions = object : LinkedHashMap<Long, Revision>(32, .75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, Revision>) = size > 64
    }
    private val revisionLocks = Array(64) { Mutex() }
    private val revisionEpoch = LongArray(64)
    private val scans = AtomicInteger()
    internal fun revisionScanCount(): Int = scans.get()

    private fun stamp(file: File): ArchiveStamp {
        val attributes = Files.readAttributes(file.toPath(), BasicFileAttributes::class.java)
        return ArchiveStamp(attributes.size(), attributes.lastModifiedTime(), attributes.fileKey())
    }

    fun textFile(bookId: Long): File = File(bookDirectory(bookId), TEXT_FILE_NAME)

    fun hasText(bookId: Long): Boolean = textFile(bookId).isFile

    suspend fun readChapter(bookId: Long, byteOffset: Long, byteLength: Int): String {
        if (byteOffset < 0 || byteLength <= 0) return ""
        val key = CacheKey(bookId, byteOffset, byteLength)
        synchronized(decoded) { decoded[key] }?.let { return it }
        val body = withContext(Dispatchers.IO) {
            val file = textFile(bookId)
            if (!file.isFile) return@withContext ""
            val buffer = BookTextArchive.Reader(file).use { handle ->
                if (byteOffset > handle.length || byteLength > handle.length - byteOffset) return@withContext ""
                handle.read(byteOffset, byteLength)
            }
            String(buffer, Charsets.UTF_8)
        }
        if (body.isNotEmpty()) synchronized(decoded) { decoded[key] = body }
        return body
    }

    /** Retrieval must distinguish missing/invalid text from a legitimate empty chapter. No stale cache. */
    suspend fun readChapterStrict(bookId: Long, byteOffset: Long, byteLength: Int): String =
        readValidatedChapter(bookId, byteOffset, byteLength, forRetrieval = true)

    // Editing already supports chapters larger than the retrieval budget. Keep strict decoding
    // and real range checks for both without imposing an AI-resource limit on a user's book.
    internal suspend fun readValidatedChapter(bookId: Long, byteOffset: Long, byteLength: Int, forRetrieval: Boolean): String =
        withContext(Dispatchers.IO) {
            val file = textFile(bookId)
            if (!file.isFile || byteOffset < 0 || byteLength < 0) {
                throw BookTextException("SOURCE_MISSING", "规范正文尚未就绪或已缺失")
            }
            if (forRetrieval && byteLength > MAX_STRICT_CHAPTER_BYTES) {
                throw BookTextException("RESOURCE_LIMIT", "章节超过本地读取上限（8 MiB）")
            }
            currentCoroutineContext().ensureActive()
            val buffer = BookTextArchive.Reader(file).use { handle ->
                if (byteOffset > handle.length || byteLength > handle.length - byteOffset) {
                    throw BookTextException("SOURCE_MISSING", "章节正文不完整")
                }
                handle.read(byteOffset, byteLength)
            }
            currentCoroutineContext().ensureActive()
            try {
                Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(buffer)).toString()
            } catch (error: java.nio.charset.CharacterCodingException) {
                throw BookTextException("INVALID_TEXT", "章节 UTF-8 解析失败", error)
            }
        }

    /** Content-derived revision, not embedding progress or a coarse timestamp. Entirely local. */
    suspend fun contentRevision(bookId: Long): String = withContext(Dispatchers.IO) {
        val file = textFile(bookId)
        if (!file.isFile) throw BookTextException("SOURCE_MISSING", "规范正文文件缺失")
        val stripe = (bookId and 63L).toInt()
        revisionLocks[stripe].withLock {
            val before = stamp(file)
            val epoch = synchronized(revisions) {
                // Atomic replacement changes file identity; normal in-app mutation also clears
                // this cache even when a rewrite preserves file size and modification time.
                revisions[bookId]?.takeIf { it.stamp == before }?.let { return@withLock it.hash }
                revisionEpoch[stripe]
            }
            val digest = MessageDigest.getInstance("SHA-256")
            val coroutineContext = currentCoroutineContext()
            scans.incrementAndGet()
            BookTextArchive.Reader(file).use { input ->
                if (input.length > MAX_REVISION_BYTES) throw BookTextException("RESOURCE_LIMIT", "正文超过版本校验上限（128 MiB）")
                input.forEachBlock { bytes ->
                    coroutineContext.ensureActive()
                    digest.update(bytes)
                }
            }
            val after = stamp(file)
            val hash = digest.digest().joinToString("") { "%02x".format(it) }
            synchronized(revisions) {
                if (before != after || epoch != revisionEpoch[stripe]) {
                    throw BookTextException("CONTENT_CHANGED", "正文在读取过程中发生变化，请重新查询")
                }
                revisions[bookId] = Revision(after, hash)
            }
            hash
        }
    }

    suspend fun compact(bookId: Long): Long = compactWithResult(bookId).freedBytes

    suspend fun compactWithResult(bookId: Long): BookTextCompactionResult = withContext(Dispatchers.IO) {
        val coroutineContext = currentCoroutineContext()
        BookTextArchive.compactWithResult(textFile(bookId)) { coroutineContext.ensureActive() }
    }

    suspend fun delete(bookId: Long) {
        withContext(Dispatchers.IO) { bookDirectory(bookId).deleteRecursively() }
        invalidate(bookId)
    }

    /** A rewrite changes byte ranges and content, so every decoded slice for this book is stale. */
    fun invalidate(bookId: Long) {
        synchronized(decoded) { decoded.keys.removeAll { it.bookId == bookId } }
        synchronized(revisions) {
            revisions.remove(bookId)
            revisionEpoch[(bookId and 63L).toInt()]++
        }
    }

    fun bookDirectory(bookId: Long): File =
        File(File(context.filesDir, BOOKS_DIRECTORY), bookId.toString()).apply { mkdirs() }

    private data class CacheKey(val bookId: Long, val byteOffset: Long, val byteLength: Int)

    internal companion object {
        private const val BOOKS_DIRECTORY = "book-text"
        private const val TEXT_FILE_NAME = "text.mz"
        private const val DECODED_CACHE_SIZE = 3
        const val MAX_STRICT_CHAPTER_BYTES = 8 * 1024 * 1024
        private const val MAX_REVISION_BYTES = 128L * 1024 * 1024
    }
}

class BookTextException(val code: String, message: String, cause: Throwable? = null) : IOException(message, cause)
