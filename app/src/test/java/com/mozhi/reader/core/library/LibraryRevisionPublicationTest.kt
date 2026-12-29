package com.mozhi.reader.core.library

import android.app.Application
import android.content.ContextWrapper
import androidx.room.Room
import com.mozhi.reader.core.database.MoReadDatabase
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.BookSourceType
import dagger.Lazy
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LibraryRevisionPublicationTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun sameBytesNewBoundariesAndTextEditsInvalidateTheWarmRevision() = runBlocking {
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getFilesDir() = File(temporary.root, "files").apply { mkdirs() }
            override fun getCacheDir() = File(temporary.root, "cache").apply { mkdirs() }
        }
        val database = Room.inMemoryDatabaseBuilder(context, MoReadDatabase::class.java).build()
        fun repository(store: BookTextStore) = LibraryRepository(context, database, database.bookDao(), store,
            BookTextWriter(), BookMediaStore(context), BookLayoutStore(context),
            Lazy { error("not needed") }, Lazy { error("not needed") })
        try {
            val store = BookTextStore(context)
            val library = repository(store)
            val book = BookEntity(title = "测试", author = "", coverPath = null, epubPath = "",
                sourceType = BookSourceType.TXT, importedAt = 1, totalChapters = 2)
            val id = library.insertBook(book, listOf(ChapterDraft(0, "一", "", 4), ChapterDraft(1, "二", "", 4)))
            library.materializeBookText(id, listOf(ChapterTextInput(0, "ABCD"), ChapterTextInput(1, "EFGH")))
            val initial = library.bookTextRevision(id)
            val bodyDigest = store.contentRevision(id)
            val relocation = ChapterRelocation(
                listOf(EditableChapterDraft(0, "一", "", "ABCD"), EditableChapterDraft(1, "二", "", "EFGH")),
                listOf(0, 4), listOf(EditableChapterDraft(0, "一", "", "ABCDEF"),
                    EditableChapterDraft(1, "二", "", "GH")), listOf(0, 6))
            library.saveProgress(id, "", 1, 1)
            library.markVisibleReadEnd(id, 1, 3)
            assertNull(library.copyReason(id, relocation))
            library.replaceBookChapters(id, relocation)
            val relocated = requireNotNull(library.getBook(id))
            assertEquals(0, relocated.lastReadChapterIndex)
            assertEquals(5, relocated.lastReadCharOffset)
            assertEquals(1, relocated.maxReachedChapterIndex)
            assertEquals(1, relocated.maxReachedCharOffset)
            assertEquals(bodyDigest, store.contentRevision(id))
            val resplit = library.bookTextRevision(id)
            assertNotEquals(initial, resplit)
            assertEquals(resplit, repository(BookTextStore(context)).bookTextRevision(id))
            library.replaceChapterText(id, 0, 0..0, "X")
            val edited = library.bookTextRevision(id)
            assertNotEquals(resplit, edited)
            assertEquals(edited, repository(BookTextStore(context)).bookTextRevision(id))
            assertEquals("XBCDEF", library.readChapterTextStrict(id, library.getChapters(id).first()))
            library.saveProgress(id, "{}", 1, 1)
            library.resetReadingHighWater(id)
            assertEquals(edited, library.bookTextRevision(id))
            library.removeBookKeepingRecords(requireNotNull(library.getBook(id)))
            assertTrue(runCatching { library.bookTextRevision(id) }.isFailure)
        } finally { database.close() }
    }
}
