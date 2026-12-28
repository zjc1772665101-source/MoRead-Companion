package com.mozhi.reader.core.library

import android.app.Application
import android.content.ContextWrapper
import androidx.room.Room
import com.mozhi.reader.core.database.MoReadDatabase
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.BookSourceType
import com.mozhi.reader.core.datastore.ReaderTextReplacementRule
import dagger.Lazy
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LibraryTextRewriteTest {
    @get:Rule val temporary = TemporaryFolder()
    private lateinit var database: MoReadDatabase
    private lateinit var library: LibraryRepository
    private lateinit var store: BookTextStore
    private val rules = listOf(ReaderTextReplacementRule(1, "correct spelling", "typo", "fixed", isRegex = false))

    @Before fun setUp() {
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getFilesDir() = temporary.root
        }
        database = Room.inMemoryDatabaseBuilder(context, MoReadDatabase::class.java).build()
        store = BookTextStore(context)
        library = LibraryRepository(context, database, database.bookDao(), store, BookTextWriter(),
            BookMediaStore(context), BookLayoutStore(context), Lazy { error("Unused") }, Lazy { error("Unused") })
    }
    @After fun tearDown() { database.close() }

    private suspend fun createBook(): Long {
        val bodies = listOf("typo to repair", "keep this entire chapter", "")
        return library.insertTextBook(BookEntity(title = "Test", author = "", coverPath = null, epubPath = "",
            sourceType = BookSourceType.TXT, importedAt = 1, totalChapters = bodies.size),
            bodies.mapIndexed { index, body -> ChapterDraft(index, "Part $index", "chapter/$index", body.length) },
            bodies.mapIndexed { index, body -> ChapterTextSlice(index, body) })
    }

    /** Simulate stale offsets from an interrupted earlier copy. The complete source is still recoverable. */
    private suspend fun staleIndex(id: Long) {
        val other = requireNotNull(library.getChapter(id, 1))
        database.bookDao().updateChapterTextRange(id, 1, 999_999L, other.textByteLength, other.charCount)
    }

    private suspend fun expectSourcePreserved(id: Long, action: suspend () -> Unit) {
        val before = store.textFile(id).readBytes()
        val metadata = library.getChapters(id)
        val failure = runCatching { action() }.exceptionOrNull()
        assertArrayEquals("Original archive must survive a failed edit", before, store.textFile(id).readBytes())
        assertEquals(metadata, library.getChapters(id))
        assertTrue("Missing bytes must not be interpreted as an empty chapter: $failure", failure is BookTextException)
    }

    @Test fun selectionEditDoesNotEraseUnrelatedChapterWithStaleCoordinates() = runBlocking {
        val id = createBook()
        staleIndex(id)
        expectSourcePreserved(id) { library.replaceChapterText(id, 0, 0..3, "fixed") }
    }

    @Test fun databaseFailureDuringEditLeavesOriginalBytesAndCoordinates() = runBlocking {
        val id = createBook()
        val before = store.textFile(id).readBytes()
        val chapters = library.getChapters(id)
        database.openHelper.writableDatabase.execSQL(
            "CREATE TRIGGER reject_range BEFORE UPDATE ON chapters BEGIN SELECT RAISE(ABORT, 'reject edit'); END")
        val failure = runCatching { library.replaceChapterText(id, 0, 0..3, "much longer body") }.exceptionOrNull()
        assertTrue(failure.toString(), failure?.message.orEmpty().contains("reject edit"))
        assertArrayEquals(before, store.textFile(id).readBytes())
        assertEquals(chapters, library.getChapters(id))
    }

    @Test fun restartRestoresOnlyUncommittedFilesAndIsIdempotent() {
        val context = RuntimeEnvironment.getApplication()
        val dir = File(context.noBackupFilesDir, "text-publication").apply { mkdirs() }
        val target = BookTextStore(context)
        context.openOrCreateDatabase("moread.db", 0, null).use { db ->
            db.execSQL("CREATE TABLE text_publications(book INTEGER PRIMARY KEY, token TEXT NOT NULL)")
            db.execSQL("INSERT INTO text_publications VALUES(2,'saved')")
        }
        File(dir, "1.lost.old").writeText("previous")
        File(dir, "2.saved.old").writeText("previous")
        File(dir, "3.lost.absent").createNewFile()
        for (id in 1L..3L) target.textFile(id).writeText("replacement")
        repeat(2) { TextPublication.recover(context) }
        assertEquals("previous", target.textFile(1).readText())
        assertEquals("replacement", target.textFile(2).readText())
        assertFalse(target.textFile(3).exists())
        assertTrue(dir.listFiles()!!.isEmpty())
    }

    @Test fun cleanupPreviewRejectsUnreadableSourceRatherThanOfferingIncompletePreview() = runBlocking {
        val id = createBook()
        staleIndex(id)
        expectSourcePreserved(id) { library.previewTextReplacementRules(id, rules) }
    }

    @Test fun applyingRulesDoesNotPublishMissingChaptersAsEmpty() = runBlocking {
        val id = createBook()
        staleIndex(id)
        expectSourcePreserved(id) { library.applyTextReplacementRules(id, rules) }
    }

    @Test fun editingLargeValidChaptersIsNotSubjectToTheAiRetrievalBudget() = runBlocking {
        val size = 8 * 1024 * 1024 + 1
        val id = library.insertBook(BookEntity(title = "Test", author = "", coverPath = null, epubPath = "",
            sourceType = BookSourceType.TXT, importedAt = 2, totalChapters = 1),
            listOf(ChapterDraft(0, "Part 0", "chapter/0", size)))
        store.textFile(id).writeBytes(ByteArray(size) { 'q'.code.toByte() })
        database.bookDao().updateChapterTextRange(id, 0, 0L, size, size)
        val chapter = requireNotNull(library.getChapter(id, 0))
        assertEquals("RESOURCE_LIMIT", (runCatching { library.readChapterTextStrict(id, chapter) }
            .exceptionOrNull() as BookTextException).code)
        // An unchanged selection still performs the editor's full strict source read.
        assertEquals(1, library.replaceChapterText(id, 0, 0..0, "q"))
    }

    @Test fun validSourceStillSupportsEditingCleanupAndGenuinelyEmptyChapters() = runBlocking {
        val id = createBook()
        val preview = library.previewTextReplacementRules(id, rules)
        assertEquals(1, preview.matches)
        assertEquals(1, library.applyTextReplacementRules(id, rules, preview.sourceRevision))
        assertEquals(4, library.replaceChapterText(id, 1, 0..3, "read"))
        val actual = library.getChapters(id).map { library.readChapterTextStrict(id, it) }
        assertEquals(listOf("fixed to repair", "read this entire chapter", ""), actual)
    }
}
