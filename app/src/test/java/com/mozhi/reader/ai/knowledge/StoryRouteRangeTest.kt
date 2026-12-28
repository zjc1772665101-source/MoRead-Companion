package com.mozhi.reader.ai.knowledge

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.mozhi.reader.core.database.MoReadDatabase
import com.mozhi.reader.core.database.entity.*
import com.mozhi.reader.core.library.LibraryRepository
import com.mozhi.reader.core.retrieval.ReadingScope
import io.mockk.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class StoryRouteRangeTest {
    @Test fun sqlRangeKeepsChapterOrderAndExcludesUnreadBoundaryAndOtherBooks() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), MoReadDatabase::class.java).build()
        try {
            var book = BookEntity(id = 1, title = "测试", author = "", coverPath = null, epubPath = "",
                sourceType = BookSourceType.TXT, importedAt = 1, totalChapters = 4,
                lastReadChapterIndex = 2, maxReachedChapterIndex = 2, lastReadCharOffset = 1, maxReachedCharOffset = 1)
            val other = book.copy(id = 2)
            db.bookDao().insertBook(book)
            db.bookDao().insertBook(other)
            val text = "线索和铜钥匙"
            val revision = "a".repeat(64)
            val library = mockk<LibraryRepository>()
            coEvery { library.getBook(1) } answers { book }
            coEvery { library.bookTextRevision(1) } returns revision
            for (i in 0..3) {
                val chapter = ChapterEntity(bookId = 1, chapterIndex = i, title = "", href = "", charCount = text.length)
                coEvery { library.getChapter(1, i) } returns chapter
                coEvery { library.readChapterTextStrict(1, chapter) } returns text
                val content = ChapterKnowledge(listOf(KnowledgeFact(text,text,0,text.length)),
                    outline = text, indexTerms = listOf("线索"))
                val knowledge = ChapterKnowledgeEntity(1,i,revision,text.length,ChapterKnowledgeCodec.hash(text),"m","m",
                    ChapterKnowledgeCodec.PROMPT_VERSION,ChapterKnowledgeCodec.encode(content),3)
                db.chapterKnowledgeDao().save(knowledge)
                db.chapterKnowledgeDao().save(knowledge.copy(bookId = 2))
            }
            val shelf = StoryMemoryShelf(library, db)
            val requested = ReadingScope.WholeBook
            assertEquals(listOf(0,1), shelf.routeForSearch(1, requested,"线索",0))
            assertEquals(listOf(1), shelf.routeForSearch(1, requested,"线索",1))
            assertEquals(emptyList<Int>(), shelf.routeForSearch(1, requested,"线索",2))
            assertEquals(emptyList<Int>(), shelf.routeForSearch(1, requested,"线索",3))
            book = book.copy(lastReadChapterIndex=1,lastReadCharOffset=0)
            assertEquals(listOf(0), shelf.routeForSearch(1, requested,"线索",0))
            assertEquals(emptyList<Int>(), shelf.routeForSearch(1, requested,"线索",1))
        } finally { db.close() }
    }
}
