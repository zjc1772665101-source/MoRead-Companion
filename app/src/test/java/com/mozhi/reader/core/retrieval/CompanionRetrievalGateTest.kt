package com.mozhi.reader.core.retrieval

import com.mozhi.reader.ai.agent.ChapterDocument
import com.mozhi.reader.ai.agent.ReadBookSectionTool
import com.mozhi.reader.ai.agent.SearchBookTool
import com.mozhi.reader.ai.agent.ToolResult
import com.mozhi.reader.ai.agent.demoteAuthorNoteCandidates
import com.mozhi.reader.ai.agent.formatBookSection
import com.mozhi.reader.ai.chat.CompanionChatKeepAlive
import com.mozhi.reader.ai.chat.CompanionGenerationTracker
import com.mozhi.reader.ai.knowledge.ChapterKnowledge
import com.mozhi.reader.ai.knowledge.ChapterKnowledgeCodec
import com.mozhi.reader.ai.knowledge.KnowledgeFact
import com.mozhi.reader.ai.knowledge.StoryMemoryShelf
import com.mozhi.reader.ai.knowledge.rankStoryExcerptsByRecency
import com.mozhi.reader.ai.client.AiJson
import com.mozhi.reader.core.database.MoReadDatabase
import com.mozhi.reader.core.database.dao.AnnotationDao
import com.mozhi.reader.core.database.dao.ChapterKnowledgeDao
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.BookSourceType
import com.mozhi.reader.core.database.entity.ChapterEntity
import com.mozhi.reader.core.database.entity.ChapterKnowledgeEntity
import com.mozhi.reader.core.library.LibraryRepository
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CompanionRetrievalGateTest {

    @Test fun retrievalGateSkipsMetaChatAndKeepsBookQuestions() {
        assertFalse(CompanionRetrievalGate.shouldSearchBookContext("喵"))
        assertFalse(CompanionRetrievalGate.shouldSearchBookContext("？？？"))
        assertFalse(CompanionRetrievalGate.shouldSearchBookContext("写成便于一键复制的格式"))
        assertFalse(CompanionRetrievalGate.shouldSearchBookContext("修一下这个 bug"))
        assertFalse(CompanionRetrievalGate.shouldSearchBookContext("谢谢"))
        assertTrue(CompanionRetrievalGate.shouldSearchBookContext("第 12 章为什么会出现蓝绳？"))
        assertTrue(CompanionRetrievalGate.shouldSearchBookContext("林雾在港口遇到了谁"))
        assertTrue(CompanionRetrievalGate.shouldSearchBookContext("把第10章的剧情用markdown格式总结一下"))
    }

    @Test fun sanitizesStitchedAndDialoguePollutedChapterTitlesWhileKeepingNormalTitles() {
        assertEquals("第一章 空铃", CompanionRetrievalGate.sanitizeChapterTitleForPrompt("第一章 空铃"))
        assertEquals(
            "关于第3章的回忆",
            CompanionRetrievalGate.sanitizeChapterTitleForPrompt("关于第3章的回忆")
        )
        assertEquals(
            "第174章愿他万年（二十三）",
            CompanionRetrievalGate.sanitizeChapterTitleForPrompt(
                "德斯帝诺：*脸红了，结结巴巴地口吃*我……嗯，嗯，什第174章愿他万年（二十三）"
            )
        )
        assertNull(
            CompanionRetrievalGate.sanitizeChapterTitleForPrompt(
                "角色甲：*震惊地捂住嘴巴喊出来，竟然发生了一件谁也没想到的事情，太离谱了……*"
            )
        )
    }

    @Test fun locatesEndOfChapterAuthorNoteWithoutMatchingFirstHalfDialogue() {
        val firstHalf = "作者说了一句关于写作的话。\n" + "正文剧情推进中。".repeat(30)
        val noteHeader = "作者有话说：\n"
        val noteBody = "这里是一个剧透小剧场。"
        val body = firstHalf + "\n" + noteHeader + noteBody
        val offset = CompanionRetrievalGate.authorNoteStartOffset(body)
        assertNotNull(offset)
        assertTrue(body.substring(offset!!).startsWith("作者有话说："))

        assertTrue(CompanionRetrievalGate.queryTargetsAuthorNote("作者有话说里写了什么？"))
        assertFalse(CompanionRetrievalGate.queryTargetsAuthorNote("蓝绳打的是什么结？"))
    }

    @Test fun generationTrackerTriggersKeepAliveTracksCountAndCancelsAll() = runTest {
        var started = 0
        val fakeKeepAlive = object : CompanionChatKeepAlive() {
            override fun onGenerationStarted() {
                started++
            }
        }
        val tracker = CompanionGenerationTracker(fakeKeepAlive)
        assertEquals(0, tracker.currentActiveCount())

        val j1 = launch { CompletableDeferred<Unit>().await() }
        val j2 = launch { CompletableDeferred<Unit>().await() }
        tracker.begin(1L, j1)
        tracker.begin(2L, j2)
        runCurrent()
        assertEquals(2, started)
        assertEquals(2, tracker.activeCount.first())
        assertEquals(2, tracker.currentActiveCount())

        tracker.cancelAll()
        runCurrent()
        assertEquals(0, tracker.currentActiveCount())
        assertEquals(0, tracker.activeCount.first())
        assertTrue(j1.isCancelled)
        assertTrue(j2.isCancelled)
    }

    @Test fun readBookSectionHidesUnreadCurrentChapterTitleAndHandlesZeroProgress() = runTest {
        val book = BookEntity(
            id = 1L,
            title = "测试书",
            author = "作者",
            coverPath = null,
            epubPath = "/tmp/book.epub",
            sourceType = BookSourceType.EPUB,
            totalChapters = 2,
            importedAt = 1L,
            lastReadChapterIndex = 1,
            lastReadCharOffset = 0,
            removedAt = 0L
        )
        val ch1 = ChapterEntity(id = 10L, bookId = 1L, chapterIndex = 1, title = "剧透标题：*脸红*其实真相是", href = "c2.xhtml", charCount = 500)
        val library = mockk<LibraryRepository>()
        coEvery { library.getBook(1L) } returns book
        coEvery { library.getChapters(1L) } returns listOf(ch1)
        coEvery { library.readChapterText(1L, ch1) } returns "第二章未读正文"

        val tool = ReadBookSectionTool(library, 1L, ReadingScope.upto(1, 0))
        val result = tool.execute(buildJsonObject { put("from_chapter", 2) })
        assertTrue(result is ToolResult.Success)
        val text = (result as ToolResult.Success).content
        assertFalse(text.contains("剧透标题"))
        assertTrue(text.contains("尚未开读"))

        val direct = formatBookSection(
            chapters = listOf(ChapterDocument(chapterIndex = 1, title = "", body = "")),
            fromChapter = 2,
            toChapter = 2,
            startChar = 0,
            maxChars = 2000
        ) as ToolResult.Success
        assertTrue(direct.content.contains("0%"))
    }

    @Test fun demotesAndAnnotatesAuthorNoteWindowsAndRanksRecentStoryExcerptsHigher() = runTest {
        val bodyPart = "蓝绳线索出现在第三章的木盒里。".repeat(12)
        val notePart = "作者有话说：\n蓝绳蓝绳蓝绳蓝绳蓝绳蓝绳小剧场玩梗。"
        val fullBody = bodyPart + "\n" + notePart
        val noteOffset = CompanionRetrievalGate.authorNoteStartOffset(fullBody)!!

        val demoted = demoteAuthorNoteCandidates(
            ranked = listOf(
                RetrievalCandidate(1L, 0, 1, notePart, startCharOffset = noteOffset, endCharOffset = fullBody.length, lexicalScore = 10.0),
                RetrievalCandidate(1L, 0, 0, bodyPart, startCharOffset = 0, endCharOffset = bodyPart.length, lexicalScore = 6.0)
            ),
            noteStartFor = { noteOffset },
            limit = 2
        )
        assertEquals(0, demoted.first().startCharOffset)

        val recencyRanked = rankStoryExcerptsByRecency(
            chunks = listOf(
                RetrievalCandidate(1L, 1, 0, "蓝绳出现在旧港口", startCharOffset = 0, endCharOffset = 9),
                RetrievalCandidate(1L, 20, 0, "蓝绳出现在近港口", startCharOffset = 0, endCharOffset = 9)
            ),
            query = "蓝绳 港口",
            referenceChapter = 20,
            limit = 2
        )
        assertEquals(20, recencyRanked.first().chapterIndex)

        val book = BookEntity(
            id = 1L,
            title = "测试书",
            author = "作者",
            coverPath = null,
            epubPath = "/tmp/book.epub",
            sourceType = BookSourceType.EPUB,
            totalChapters = 1,
            importedAt = 1L,
            lastReadChapterIndex = 0,
            lastReadCharOffset = fullBody.length,
            removedAt = 0L
        )
        val ch = ChapterEntity(id = 1L, bookId = 1L, chapterIndex = 0, title = "第1章", href = "c1.xhtml", charCount = fullBody.length)
        val searchTool = SearchBookTool(
            bookId = 1L,
            getBook = { book },
            chapterTitle = { "第1章" },
            embedQuery = { FloatArray(0) },
            store = { mockk(relaxed = true) },
            readingScope = ReadingScope.WholeBook,
            loadChapter = { ChapterDocument(0, "第1章", fullBody) },
            loadChaptersThrough = { listOf(ChapterDocument(0, "第1章", fullBody)) },
            indexingEnabled = { false },
            canRequestIndex = false
        )
        val res = searchTool.execute(buildJsonObject {
            put("query", "蓝绳")
            put("top_k", 3)
            put("full_search", true)
        }) as ToolResult.Success
        assertTrue(res.content.contains("注意：本窗口包含章末「作者有话说/附言」"))
    }

    @Test fun storyMemoryShelfSkipsExcerptsForMetaChatAndFiltersAuthorNoteSnippets() = runTest {
        val bodyText = "林雾在码头打开铁盒，里面放着一根蓝绳。".repeat(12)
        val noteText = "作者有话说：\n这里偷偷剧透蓝绳其实是钥匙。"
        val chapterText = bodyText + "\n" + noteText
        val noteStart = CompanionRetrievalGate.authorNoteStartOffset(chapterText)!!
        val bodyHash = ChapterKnowledgeCodec.hash(chapterText)
        val bodyQuote = "林雾在码头打开铁盒，里面放着一根蓝绳。"
        val noteQuote = "这里偷偷剧透蓝绳其实是钥匙。"
        val noteQuoteStart = chapterText.indexOf(noteQuote)
        val content = ChapterKnowledge(
            summary = listOf(
                KnowledgeFact("发现蓝绳", bodyQuote, 0, bodyQuote.length),
                KnowledgeFact("作者附言", noteQuote, noteQuoteStart, noteQuoteStart + noteQuote.length)
            ),
            outline = "林雾在码头发现蓝绳线索。",
            indexTerms = listOf("蓝绳", "钥匙")
        )
        val entity = ChapterKnowledgeEntity(
            bookId = 1L,
            chapterIndex = 0,
            sourceRevision = "rev1",
            sourceEnd = chapterText.length,
            sourceHash = bodyHash,
            modelKey = "m",
            modelLabel = "M",
            promptVersion = ChapterKnowledgeCodec.PROMPT_VERSION,
            contentJson = AiJson.encodeToString(ChapterKnowledge.serializer(), content),
            createdAt = 1L
        )
        val book = BookEntity(
            id = 1L,
            title = "测试书",
            author = "作者",
            coverPath = null,
            epubPath = "/tmp/book.epub",
            sourceType = BookSourceType.EPUB,
            totalChapters = 1,
            importedAt = 1L,
            lastReadChapterIndex = 0,
            lastReadCharOffset = chapterText.length,
            removedAt = 0L
        )
        val chapter = ChapterEntity(id = 1L, bookId = 1L, chapterIndex = 0, title = "第1章", href = "c1.xhtml", charCount = chapterText.length)
        val library = mockk<LibraryRepository>()
        val db = mockk<MoReadDatabase>()
        val knowledgeDao = mockk<ChapterKnowledgeDao>()
        val annotationDao = mockk<AnnotationDao>()
        every { db.chapterKnowledgeDao() } returns knowledgeDao
        every { db.annotationDao() } returns annotationDao
        coEvery { library.getBook(1L) } returns book
        coEvery { library.bookTextRevision(1L) } returns "rev1"
        coEvery { library.getChapter(1L, 0) } returns chapter
        coEvery { library.readChapterTextStrict(1L, chapter) } returns chapterText
        coEvery { knowledgeDao.range(1L, any(), any()) } returns listOf(entity)
        coEvery { annotationDao.getForChapter(1L, 0) } returns emptyList()

        val shelf = StoryMemoryShelf(library, db)
        val metaResult = shelf.forChat(1L, ReadingScope.upto(0, chapterText.length), "一键复制", 4000, allowExcerpts = false)
        assertTrue(metaResult.contains("蓝绳线索"))
        assertFalse(metaResult.contains("局部参考片段"))
        assertFalse(metaResult.contains("候选章："))

        val storyResult = shelf.forChat(1L, ReadingScope.upto(0, chapterText.length), "蓝绳 钥匙", 4000, allowExcerpts = true)
        assertTrue(storyResult.contains("林雾在码头打开铁盒"))
        assertFalse(storyResult.contains("这里偷偷剧透蓝绳其实是钥匙。"))
    }
}
