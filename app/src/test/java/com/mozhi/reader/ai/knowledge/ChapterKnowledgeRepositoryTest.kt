package com.mozhi.reader.ai.knowledge

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.mozhi.reader.ai.agent.AgentLoop
import com.mozhi.reader.ai.client.*
import com.mozhi.reader.core.database.MoReadDatabase
import com.mozhi.reader.core.database.dao.ChatDao
import com.mozhi.reader.core.database.entity.*
import com.mozhi.reader.core.library.LibraryRepository
import io.mockk.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = android.app.Application::class, sdk = [35])
class ChapterKnowledgeRepositoryTest {
    private val readText = "林舟在灯塔等候。小满带来一封信。"
    private val sourceText = readText + "凶手身份属于未读部分。"
    private val raw = """{"outline":"林舟在灯塔等候，小满随后送来了一封信。","summary":[{"text":"小满送来一封信。","quote":"小满带来一封信。"}],"characters":[{"name":"林舟","facts":[{"text":"在灯塔等候。","quote":"林舟在灯塔等候。"}]}]}"""
    private var book = BookEntity(id = 1, title = "灯塔来信", author = "示例", coverPath = null, epubPath = "", sourceType = BookSourceType.EPUB,
        importedAt = 1, totalChapters = 1, lastReadCharOffset = readText.length, maxReachedChapterIndex = 0, maxReachedCharOffset = readText.length)
    private var revision = "a".repeat(64)
    private val chapter = ChapterEntity(id = 1, bookId = 1, chapterIndex = 0, title = "第一章 来信", href = "", charCount = sourceText.length)
    private val library = mockk<LibraryRepository>()
    private val factory = mockk<AiClientFactory>()
    private val chatDao = mockk<ChatDao>(relaxed = true)
    private lateinit var database: MoReadDatabase
    private lateinit var repository: ChapterKnowledgeRepository
    private val client = ScriptedClient()

    @Before fun setup() = runBlocking {
        database = Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), MoReadDatabase::class.java).allowMainThreadQueries().build()
        database.bookDao().insertBook(book)
        coEvery { library.getBook(1) } answers { book }
        coEvery { library.getChapter(1, 0) } returns chapter
        coEvery { library.readChapterTextStrict(1, chapter) } returns sourceText
        coEvery { library.bookTextRevision(1) } answers { revision }
        every { library.observeBook(1) } returns MutableStateFlow(book)
        val provider = AiProviderEntity(id = 1, name = "测试模型", baseUrl = "https://example.test", apiKeyAlias = "alias", type = AiProviderType.CHAT, createdAt = 1)
        coEvery { factory.forRole(ModelRole.CHEAP, any()) } returns ResolvedChatClient(client, ChatOptions.Default, provider, "test-extractor")
        val loop = AgentLoop(chatDao, dagger.Lazy { error("Use resolved model") }, dagger.Lazy { error("No attachments") }, dagger.Lazy { error("No summaries") }, com.mozhi.reader.ai.agent.AgentToolExecutor { })
        repository = ChapterKnowledgeRepository(library, database, factory, ChapterKnowledgeAgent(loop, KnowledgeRequestLimiter()),
            ApplicationProvider.getApplicationContext())
    }

    @After fun close() { database.close() }

    @Test fun previewAndViewingAreLocalAndAgentSubmitsOnlyVerifiedReadContent() = runBlocking {
        assertTrue(repository.observe(1).first().chapters.isEmpty())
        val plan = repository.preview(1, 0)
        assertTrue(plan.source.partial)
        assertEquals(readText, plan.source.text)
        assertEquals(0, client.requests)
        val entry = repository.generate(plan)
        assertEquals(readText.length, entry.sourceEnd)
        assertEquals(1, client.requests) // No pointless second model call after a successful submit.
        assertFalse(client.received.flatten().any { "凶手身份" in it.content })
        assertEquals(entry, database.chapterKnowledgeDao().get(1, 0))
        val fact = ChapterKnowledgeCodec.visible(entry, com.mozhi.reader.core.retrieval.ReadingScope.uptoProgress(book), revision)!!.content.summary.single()
        assertEquals(0 to readText.indexOf(fact.quote), repository.locate(entry, fact))
        coVerify(exactly = 0) { chatDao.insertMessage(any()) }
        coVerify(exactly = 0) { chatDao.insertConversation(any()) }
    }

    @Test fun failedLongChapterResumesOnlyItsUnfinishedPart() = runBlocking {
        val text = "林舟在灯塔等候。小满带来一封信。" + "甲".repeat(10_000-readText.length) + "雨后灯塔亮起。"
        val longChapter = chapter.copy(charCount = text.length)
        coEvery { library.getChapter(1,0) } returns longChapter
        coEvery { library.readChapterTextStrict(1, longChapter) } returns text
        client.onStream = { if (client.requests == 2) error("interrupted") }
        val plan = requireNotNull(repository.previewForMap(1,0,true,0,Int.MAX_VALUE,revision))
        assertEquals(2,plan.parts.size)
        assertTrue(runCatching { repository.generate(plan) }.isFailure)
        assertNull(database.chapterKnowledgeDao().get(1,0))
        client.onStream = {}
        client.responses += """{"outline":"雨后灯塔亮起。","summary":[{"text":"灯亮","quote":"雨后灯塔亮起。"}]}"""
        client.responses += """{"outline":"小满送信，雨后灯塔亮起。"}"""
        repository.generate(requireNotNull(repository.previewForMap(1,0,true,0,Int.MAX_VALUE,revision)))
        assertEquals(4,client.requests)
        assertEquals(1,client.received.count { history -> history.any { "甲甲甲" in it.content } })
        assertNotNull(database.chapterKnowledgeDao().get(1,0))
    }

    @Test fun hiddenPreparedChapterShowsOnlyLockAndCannotBeOverwrittenOrDeleted() = runBlocking {
        val full = ChapterKnowledge(listOf(KnowledgeFact(sourceText,sourceText,0,sourceText.length)),outline=sourceText)
        val saved = ChapterKnowledgeEntity(1,0,revision,sourceText.length,ChapterKnowledgeCodec.hash(sourceText),
            "m","m",ChapterKnowledgeCodec.PROMPT_VERSION,ChapterKnowledgeCodec.encode(full),3)
        database.chapterKnowledgeDao().save(saved)
        val snap = repository.observe(1).first()
        val scope = com.mozhi.reader.core.retrieval.ReadingScope.upto(0,readText.length)
        assertTrue(snap.chapters.isEmpty())
        assertEquals(setOf(0),snap.lockedRecaps(scope))
        assertTrue(runCatching { repository.preview(1,0) }.exceptionOrNull() is OutlineAheadOfCursor)
        assertTrue(runCatching { repository.saveManualOutline(1,0,"前情") }.exceptionOrNull() is OutlineAheadOfCursor)
        assertTrue(runCatching { repository.delete(1,0) }.exceptionOrNull() is OutlineAheadOfCursor)
        assertEquals(saved,database.chapterKnowledgeDao().get(1,0))
        assertEquals(0,client.requests)
    }

    @Test fun earlierChapterWithLaterBatchInterpretationCannotBeSilentlyReplaced() = runBlocking {
        book = book.copy(totalChapters=2,lastReadChapterIndex=0,lastReadCharOffset=sourceText.length,
            maxReachedChapterIndex=1,maxReachedCharOffset=20)
        val payload = ChapterKnowledge(listOf(KnowledgeFact(readText,readText,0,readText.length)),
            outline="未读后文的解释",batchEnd=1,batchOffset=20)
        val saved = ChapterKnowledgeEntity(1,0,revision,sourceText.length,ChapterKnowledgeCodec.hash(sourceText),
            "m","m",ChapterKnowledgeCodec.PROMPT_VERSION,ChapterKnowledgeCodec.encode(payload),3)
        database.chapterKnowledgeDao().save(saved)
        val scope = com.mozhi.reader.core.retrieval.ReadingScope.upto(0,sourceText.length)
        val snap = repository.observe(1).first()
        assertEquals(setOf(0),snap.lockedRecaps(scope))
        assertTrue(runCatching { repository.preview(1,0) }.exceptionOrNull() is OutlineAheadOfCursor)
        assertTrue(runCatching { repository.saveManualOutline(1,0,"新前情") }.exceptionOrNull() is OutlineAheadOfCursor)
        assertTrue(runCatching { repository.delete(1,0) }.exceptionOrNull() is OutlineAheadOfCursor)
        assertEquals(saved,database.chapterKnowledgeDao().get(1,0))
        assertEquals(0,client.requests)
    }

    @Test fun transientSourceFailureIsRetriedWithoutChangingRevisionOrIndexStamp() = runBlocking {
        val content = ChapterKnowledge(listOf(KnowledgeFact(readText,readText,0,readText.length)),outline=readText)
        database.chapterKnowledgeDao().save(ChapterKnowledgeEntity(1,0,revision,readText.length,
            ChapterKnowledgeCodec.hash(readText),"m","m",ChapterKnowledgeCodec.PROMPT_VERSION,ChapterKnowledgeCodec.encode(content),3))
        var reads = 0
        coEvery { library.readChapterTextStrict(1,chapter) } answers {
            if (++reads == 1) throw java.io.IOException("temporarily inaccessible") else sourceText
        }
        val shelf = StoryMemoryShelf(library,database)
        val first = shelf.index(1,revision,0)
        assertEquals(setOf(0),first.retryableMisses)
        assertTrue(first.chapters.isEmpty())
        val second = shelf.index(1,revision,0)
        assertEquals(first.stamp,second.stamp)
        assertTrue(second.retryableMisses.isEmpty())
        assertEquals(1,second.chapters.size)
        assertEquals(0,client.requests)
    }

    @Test fun repeatedMapPlanDoesNotBillAgainOrReplaceAheadOfReaderWithPartial() = runBlocking {
        val plan = repository.previewForMap(1,0,true,0,Int.MAX_VALUE,revision)!!
        val saved = repository.generate(plan)
        assertEquals(sourceText.length,saved.sourceEnd)
        val count = client.requests
        assertEquals(saved,repository.generate(plan))
        assertEquals(count,client.requests)
        assertTrue(runCatching { repository.preview(1,0) }.isFailure)
        assertEquals(saved,database.chapterKnowledgeDao().get(1,0))
        assertEquals(count,client.requests)
    }

    @Test fun threeChapterMapIsSharedByChatAnnotationAndSearchWithoutEmbeddingAndRespectsRewind() = runBlocking {
        val texts = listOf("阿青把铜钥匙交给叶舟。", "叶舟拿着铜钥匙寻找旧门。", "未读秘密：幕后主使是蓝衣人。")
        val chapters = texts.mapIndexed { i, text -> chapter.copy(id=i+1L,chapterIndex=i,title="第${i+1}章",charCount=text.length) }
        book=book.copy(totalChapters=3,lastReadChapterIndex=1,lastReadCharOffset=texts[1].length,
            maxReachedChapterIndex=1,maxReachedCharOffset=texts[1].length)
        every { library.observeBook(1) } answers { flowOf(book) }
        every { library.observeChapters(1) } returns flowOf(chapters)
        coEvery { library.getChapters(1) } returns chapters
        for ((i,text) in texts.withIndex()) {
            coEvery { library.getChapter(1,i) } returns chapters[i]
            coEvery { library.readChapterTextStrict(1,chapters[i]) } returns text
            val content = ChapterKnowledge(listOf(KnowledgeFact(text,text,0,text.length)),
                outline=text,indexTerms=if (i<2) listOf("铜钥匙","叶舟") else listOf("蓝衣人"))
            database.chapterKnowledgeDao().save(ChapterKnowledgeEntity(1,i,revision,text.length,ChapterKnowledgeCodec.hash(text),"m","m",
                ChapterKnowledgeCodec.PROMPT_VERSION,ChapterKnowledgeCodec.encode(content),3))
        }
        val shelf = StoryMemoryShelf(library,database)
        val scope = com.mozhi.reader.core.retrieval.ReadingScope.upto(1,texts[1].length)
        val coverage = repository.observeCoverage(1).first()
        assertEquals(BookStoryCoverage(3,3,0,2,0),coverage)
        val memory = shelf.forChat(1,scope,"铜钥匙",4000)
        assertTrue(memory.contains(texts[0]))
        assertFalse(memory.contains("蓝衣人"))
        val annotationContext = com.mozhi.reader.ai.companion.ProactiveAnnotationContextRepository(library,database,shelf).prepare(1,1)
        val paragraph = com.mozhi.reader.ai.companion.ProactiveAnnotationParagraph(0,texts[1].length)
        val background = annotationContext.forParagraph(texts[1],paragraph,8000).background
        assertTrue(background.contains("铜钥匙"))
        assertFalse(background.contains("蓝衣人"))
        var embeddings=0
        val search = com.mozhi.reader.ai.agent.SearchBookTool(
            bookId=1,getBook={book},chapterTitle={chapters[it].title},embedQuery={ embeddings++; error("不要调用 Embedding") },
            store={error("无需向量库")},readingScope=scope,loadChapter={com.mozhi.reader.ai.agent.ChapterDocument(it,chapters[it].title,texts[it])},
            currentScope={com.mozhi.reader.core.retrieval.ReadingScope.upto(book.lastReadChapterIndex,book.lastReadCharOffset)},
            indexingEnabled={false},sourceRevision={revision},routeStory={s,q,f->shelf.routeForSearch(1,s,q,f)})
        val result=search.execute(kotlinx.serialization.json.buildJsonObject { put("query",kotlinx.serialization.json.JsonPrimitive("铜钥匙")) }).content
        assertTrue(result.contains("铜钥匙"))
        assertFalse(result.contains("蓝衣人"))
        assertEquals(0,embeddings)
        book=book.copy(lastReadChapterIndex=0,lastReadCharOffset=0)
        assertTrue(shelf.forChat(1,scope,"铜钥匙",4000).isBlank())
        assertTrue(shelf.routeForSearch(1,scope,"铜钥匙",0).isEmpty())
        assertEquals(0,repository.observeCoverage(1).first().availableAtCursor)
        assertEquals(0,client.requests)
    }

    @Test fun agentCanCorrectAnUnverifiableQuoteWithinTheTwoRoundBudget() = runBlocking {
        client.responses += raw.replace("小满带来一封信。\"", "不存在的原文。\"")
        client.responses += raw
        val entry = repository.generate(repository.preview(1, 0))
        assertEquals(2, client.requests)
        assertTrue(client.received.last().any { it.role == ChatRole.SYSTEM && it.content.contains("只修正") })
        assertFalse(client.received.last().any { it.content.contains("林舟在灯塔等候时") })
        assertNotNull(database.chapterKnowledgeDao().get(entry.bookId, entry.chapterIndex))
    }

    @Test fun unreadOrRewoundSourcesFailBeforeCallingTheModel() = runBlocking {
        val plan = repository.preview(1, 0)
        book = book.copy(maxReachedCharOffset = 0)
        assertTrue(runCatching { repository.generate(plan) }.isFailure)
        assertEquals(0, client.requests)
        assertNull(database.chapterKnowledgeDao().get(1, 0))
        assertTrue(runCatching { repository.preview(1, 0) }.isFailure)
    }

    @Test fun sourceChangesDuringGenerationDoNotReplaceAnExistingOutline() = runBlocking {
        val old = repository.generate(repository.preview(1, 0))
        client.onStream = { revision = "b".repeat(64) }
        val plan = repository.preview(1, 0)
        assertTrue(runCatching { repository.generate(plan) }.isFailure)
        assertEquals(old, database.chapterKnowledgeDao().get(1, 0))
        assertTrue(repository.observe(1).first().chapters.isEmpty())
    }

    @Test fun cancellationKeepsSavedResultsAndReleasesGenerationOwnership() = runBlocking {
        val old = repository.generate(repository.preview(1, 0))
        val entered = CompletableDeferred<Unit>()
        client.onStream = { entered.complete(Unit); awaitCancellation() }
        val plan = repository.preview(1, 0)
        val job = launch { repository.generate(plan) }
        withTimeout(5_000) { entered.await() }
        job.cancelAndJoin()
        assertEquals(old, database.chapterKnowledgeDao().get(1, 0))
        client.onStream = {}
        assertNotNull(repository.generate(plan))
    }

    @Test fun textFallbackStillRequiresExactEvidenceAndPermanentBookDeletionCascades() = runBlocking {
        client.textOnly = true
        val entry = repository.generate(repository.preview(1, 0))
        val fact = ChapterKnowledgeCodec.visible(entry, com.mozhi.reader.core.retrieval.ReadingScope.uptoProgress(book), revision)!!.content.summary.single()
        assertTrue(runCatching { repository.locate(entry, fact.copy(quote = "不存在的引文")) }.isFailure)
        database.openHelper.writableDatabase.execSQL("DELETE FROM books WHERE id = 1")
        assertNull(database.chapterKnowledgeDao().get(1, 0))
    }

    @Test fun longChapterGetsOneConnectedSynthesisAfterItsOrderedParts() = runBlocking {
        val longText = ("段".repeat(9700) + readText + "\n").repeat(2)
        val longChapter = chapter.copy(charCount = longText.length)
        book = book.copy(lastReadCharOffset = longText.length, maxReachedCharOffset = longText.length)
        coEvery { library.getChapter(1, 0) } returns longChapter
        coEvery { library.readChapterTextStrict(1, longChapter) } returns longText
        val synthesis = "林舟在灯塔等来了小满和她带来的信。全章围绕这次送信展开，信件把二人的行动联系在一起。"
        client.responses += listOf(raw, raw, """{"outline":"$synthesis"}""")
        val plan = repository.preview(1, 0)
        assertEquals(3, plan.requestCount)
        assertEquals(6, plan.maximumRequests)
        val entry = repository.generate(plan)
        val content = AiJson.decodeFromString<ChapterKnowledge>(entry.contentJson)
        assertEquals(synthesis, content.outline)
        assertEquals(3, client.requests)
        assertTrue(client.received.last().first().content.contains("连贯的整章梗概"))
        assertTrue(client.received.last().last().content.indexOf("第1段") < client.received.last().last().content.indexOf("第2段"))
    }

    @Test fun repositoryDoesNotSerializeDifferentChaptersBehindOneBookMutex() = runBlocking {
        val next = chapter.copy(id = 2, chapterIndex = 1)
        book = book.copy(totalChapters = 2, lastReadChapterIndex = 1, maxReachedChapterIndex = 1, maxReachedCharOffset = readText.length)
        coEvery { library.getChapter(1, 1) } returns next
        coEvery { library.readChapterTextStrict(1, next) } returns sourceText
        val both = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        var entered = 0
        client.onStream = { entered++; if (entered == 2) both.complete(Unit); finish.await() }
        val first = repository.preview(1, 0)
        val second = repository.preview(1, 1)
        val firstJob = launch { repository.generate(first) }
        val secondJob = launch { repository.generate(second) }
        withTimeout(10_000) { both.await() }
        firstJob.cancelAndJoin()
        finish.complete(Unit)
        secondJob.join()
        assertNull(database.chapterKnowledgeDao().get(1, 0))
        assertNotNull(database.chapterKnowledgeDao().get(1, 1))
    }

    @Test fun wholeMapCanReadAheadButNeitherReaderNorChatCanReadFutureNotes() = runBlocking {
        val plan = repository.previewForMap(1,0,true,0,Int.MAX_VALUE,revision)!!
        assertEquals(sourceText,plan.source.text)
        client.responses += raw.replace("林舟在灯塔等候，小满随后送来了一封信。","林舟等来一封信。未来隐藏句属于这章最后一行。")
        val row=repository.generate(plan)
        assertEquals(sourceText.length,row.sourceEnd)
        assertTrue(repository.observe(1).first().chapters.isEmpty())
        val shelf=StoryMemoryShelf(library,database)
        val whole=com.mozhi.reader.core.retrieval.ReadingScope.WholeBook
        assertEquals("",shelf.forChat(1,whole,"灯塔",1000))
        assertNull(repository.previewForMap(1,0,true,0,Int.MAX_VALUE,revision))
        assertEquals(1,client.requests)
        val prior=currentRevision()
        revision="b".repeat(64)
        assertNull(repository.previewForMap(1,0,true,0,Int.MAX_VALUE,revision))
        assertEquals(revision,database.chapterKnowledgeDao().get(1,0)!!.sourceRevision)
        assertNotEquals(prior,revision)
        assertEquals(1,client.requests)
        book=book.copy(lastReadCharOffset=sourceText.length,maxReachedCharOffset=sourceText.length)
        val shown=shelf.forChat(1,whole,"灯塔",1800)
        assertTrue(shown.contains("未来隐藏句"))
        book=book.copy(lastReadCharOffset=2)
        assertEquals("",shelf.forChat(1,whole,"灯塔",1800))
    }
    @Test fun actualPaintedEndBeatsPageStartButRereadingRevokesAccess() = runBlocking {
        val p=repository.previewForMap(1,0,true,0,Int.MAX_VALUE,revision)!!
        repository.generate(p)
        book=book.copy(maxReachedCharOffset=sourceText.length,lastReadCharOffset=1)
        val cursor=com.mozhi.reader.core.retrieval.LiveReadingCursor
        val shelf=StoryMemoryShelf(library,database)
        try {
            cursor.at(1,0,sourceText.length)
            assertTrue(shelf.forChat(1,com.mozhi.reader.core.retrieval.ReadingScope.WholeBook,"灯塔",3000).contains("小满"))
            cursor.at(1,0,1)
            assertEquals("",shelf.forChat(1,com.mozhi.reader.core.retrieval.ReadingScope.WholeBook,"灯塔",3000))
        } finally { cursor.leave(1) }
    }

    @Test fun manualPrefixSurvivesQueuedAndResumedWholeBookPreparation() = runBlocking {
        val queued = repository.previewForMap(1, 0, true, 0, Int.MAX_VALUE, revision)!!
        val manual = repository.saveManualOutline(1, 0, "  A reader recap  ")
        assertEquals(manual, repository.generate(queued))
        assertEquals(setOf(0), repository.verifiedCompleteChapters(1, listOf(chapter)))
        revision = "updated"
        assertNull(repository.previewForMap(1, 0, true, 0, Int.MAX_VALUE, revision))
        val visible = repository.visibleRecap(1).chapters.single()
        assertEquals("A reader recap", visible.content.outline)
        assertTrue(visible.content.userEdited)
        assertEquals(readText.length, visible.entry.sourceEnd)
        assertEquals(0, client.requests)
    }

    @Test fun rewindingCannotReplaceLongerPersonalOutlineAndReturningUnlocksIt() = runBlocking {
        val cursor = com.mozhi.reader.core.retrieval.LiveReadingCursor
        val stored = repository.saveManualOutline(1, 0, "My longer recap")
        try {
            cursor.at(1, 0, 1)
            assertTrue(repository.visibleRecap(1).chapters.isEmpty())
            val failure = runCatching { repository.saveManualOutline(1, 0, "Short replacement") }.exceptionOrNull()
            assertTrue(failure is OutlineAheadOfCursor)
            assertEquals(stored, database.chapterKnowledgeDao().get(1, 0))
            cursor.at(1, 0, readText.length)
            repository.saveManualOutline(1, 0, "Updated after reread")
            assertEquals("Updated after reread", repository.visibleRecap(1).chapters.single().content.outline)
            assertEquals(0, client.requests)
        } finally { cursor.leave(1) }
    }

    @Test fun changedSourceDoesNotLockAnObsoleteLongerOutline() = runBlocking {
        val cursor = com.mozhi.reader.core.retrieval.LiveReadingCursor
        repository.saveManualOutline(1, 0, "Original")
        try {
            coEvery { library.readChapterTextStrict(1, chapter) } returns "新".repeat(sourceText.length)
            cursor.at(1, 0, 1)
            assertEquals(1, repository.saveManualOutline(1, 0, "Different text").sourceEnd)
            assertEquals(0, client.requests)
        } finally { cursor.leave(1) }
    }

    @Test fun evidenceJumpHonoursCurrentViewportEvenWhenItChangesDuringDiskRead() = runBlocking {
        val cursor = com.mozhi.reader.core.retrieval.LiveReadingCursor
        val fact = KnowledgeFact("原文", readText, 0, readText.length)
        val entry = ChapterKnowledgeEntity(1, 0, revision, readText.length, ChapterKnowledgeCodec.hash(readText),
            "m", "m", ChapterKnowledgeCodec.PROMPT_VERSION, ChapterKnowledgeCodec.encode(ChapterKnowledge(listOf(fact))), 3)
        try {
            cursor.at(1, 0, readText.length)
            assertEquals(0 to 0, repository.locate(entry, fact))
            cursor.at(1, 0, 1)
            assertTrue(runCatching { repository.locate(entry, fact) }.isFailure)
            cursor.at(1, 0, readText.length)
            coEvery { library.readChapterTextStrict(1, chapter) } answers { cursor.at(1, 0, 1); sourceText }
            assertTrue(runCatching { repository.locate(entry, fact) }.isFailure)
            assertEquals(0, client.requests)
        } finally { cursor.leave(1) }
    }

    @Test fun shortContextOpensLongRecapOnDemandAndInvalidatesSameTimestampEdits() = runBlocking {
        coEvery { library.getChapters(1) } returns listOf(chapter)
        val scope = com.mozhi.reader.core.retrieval.ReadingScope.uptoProgress(book)
        val content = ChapterKnowledge(listOf(KnowledgeFact("小满送信",readText,0,readText.length)),
            outline = "详细的章节前情。".repeat(70) + "长稿独有的字句。",
            indexTerms = listOf("灯塔"), brief = "灯塔来信")
        val dao = database.chapterKnowledgeDao()
        val stored = ChapterKnowledgeEntity(1,0,revision,readText.length,ChapterKnowledgeCodec.hash(readText),
            "m","m",3,ChapterKnowledgeCodec.encode(content),7)
        dao.save(stored)
        val shelf = StoryMemoryShelf(library,database)
        val cold = shelf.index(1,revision)
        assertSame(cold,shelf.index(1,revision))
        coVerify(exactly = 1) { library.readChapterTextStrict(1,chapter) }
        val prompt = shelf.forChat(1,scope,"灯塔",4000)
        assertTrue(prompt.contains("灯塔来信"))
        assertFalse(prompt.contains("长稿独有的字句"))
        val cursor = com.mozhi.reader.core.retrieval.LiveReadingCursor
        val tool = com.mozhi.reader.ai.agent.ReadStoryMemoryTool(1,library,shelf,scope) { cursor.scope(book) }
        val query = kotlinx.serialization.json.buildJsonObject {
            put("mode",kotlinx.serialization.json.JsonPrimitive("detail"))
            put("from_chapter",kotlinx.serialization.json.JsonPrimitive(1))
        }
        try {
            cursor.at(1,0,readText.length)
            assertTrue(tool.execute(query).toString().contains("长稿独有的字句"))
            assertTrue(shelf.quickSearch(1,scope,"灯塔",0,4).isNotEmpty())
            assertTrue(shelf.quickSearch(1,scope,"不存在的线索",0,4).isEmpty())
            cursor.at(1,0,1)
            assertFalse(tool.execute(query).toString().contains("长稿独有的字句"))
            cursor.at(1,0,readText.length)
            dao.save(stored.copy(contentJson=ChapterKnowledgeCodec.encode(content.copy(brief="修订后摘要"))))
            val changed = shelf.index(1,revision)
            assertNotSame(cold,changed)
            assertEquals("修订后摘要",changed.leaves(scope).single().outline)
            // A superficially valid restored row with a real source hash but fabricated
            // evidence is not a trustworthy index or detail entry.
            val unjustified = content.copy(summary=listOf(KnowledgeFact("假依据","新".repeat(readText.length),0,readText.length)))
            dao.save(stored.copy(contentJson=ChapterKnowledgeCodec.encode(unjustified)))
            assertTrue(shelf.index(1,revision).leaves(scope).isEmpty())
            assertFalse(tool.execute(query).toString().contains("假依据"))
            dao.delete(1,0)
            assertTrue(shelf.index(1,revision).leaves(scope).isEmpty())
            assertEquals(0,client.requests)
        } finally { cursor.leave(1) }
    }

    @Test fun incompleteMapFallsBackAndReportsCoverageGapsRatherThanPretendingToKnowEverything() = runBlocking {
        val second = chapter.copy(id=2,chapterIndex=1,title="第二章",charCount=readText.length)
        book = book.copy(totalChapters=2,lastReadChapterIndex=1,lastReadCharOffset=readText.length,
            maxReachedChapterIndex=1,maxReachedCharOffset=readText.length)
        coEvery { library.getChapters(1) } returns listOf(chapter,second)
        repository.saveManualOutline(1,0,"第一章的前情")
        val scope = com.mozhi.reader.core.retrieval.ReadingScope.uptoProgress(book)
        val shelf = StoryMemoryShelf(library,database)
        assertTrue(shelf.quickSearch(1,scope,"灯塔",0,4).isEmpty())
        val tool = com.mozhi.reader.ai.agent.ReadStoryMemoryTool(1,library,shelf,scope) { scope }
        val result = tool.execute(kotlinx.serialization.json.buildJsonObject {
            put("mode",kotlinx.serialization.json.JsonPrimitive("overview"))
        })
        assertTrue(result.toString().contains("需读取原文补齐的章：2"))
        assertEquals(0,client.requests)
    }

    @Test fun markdownOmitsRecapAndChapterHeadingAfterRewind() = runBlocking {
        repository.saveManualOutline(1, 0, "Private recap")
        fun markdown(snapshot: KnowledgeSnapshot) = com.mozhi.reader.feature.reader.recapMarkdown(
            snapshot, listOf(chapter), "Scope", "Edited", "Partial", "Empty").joinToString("\n")
        val unlocked = markdown(repository.visibleRecap(1))
        assertTrue(unlocked.contains("Private recap"))
        assertTrue(unlocked.contains("Edited · Partial"))
        val cursor = com.mozhi.reader.core.retrieval.LiveReadingCursor
        try {
            cursor.at(1, 0, 1)
            val hidden = markdown(repository.visibleRecap(1))
            assertTrue(hidden.contains("Empty"))
            assertFalse(hidden.contains(chapter.title))
            assertFalse(hidden.contains("Private recap"))
        } finally { cursor.leave(1) }
    }

    @Test fun optedInIntervalCanUseVerifiedQuotesWithoutSendingOrUnmaskingLaterInterpretations() = runBlocking {
        val dao = database.chapterKnowledgeDao()
        val texts = (0 until 8).map { "第${it+1}段的原文线索在这里。" }
        for ((i, text) in texts.withIndex()) {
            val ch = chapter.copy(id = i+1L, chapterIndex = i, charCount = text.length)
            coEvery { library.getChapter(1,i) } returns ch
            coEvery { library.readChapterTextStrict(1,ch) } returns text
            val content = ChapterKnowledge(listOf(KnowledgeFact("第九章秘密",text,0,text.length)),
                outline = "第九章秘密", batchEnd = 9, batchOffset = 40)
            dao.save(ChapterKnowledgeEntity(1,i,revision,text.length,ChapterKnowledgeCodec.hash(text),"m","m",
                ChapterKnowledgeCodec.PROMPT_VERSION,ChapterKnowledgeCodec.encode(content),3))
        }
        book = book.copy(totalChapters = 10,lastReadChapterIndex = 7,lastReadCharOffset = texts.last().length,
            maxReachedChapterIndex = 7,maxReachedCharOffset = texts.last().length)
        val recap = "一至八章的旅人留下线索，沿着路标继续前行。"
        client.responses += """{"outline":"$recap"}"""
        repository.finishBands(1,7,false,7,texts.last().length,revision)
        assertEquals(1,client.requests)
        val prompt = client.received.single().last().content
        texts.forEach { assertTrue(prompt.contains(it)) }
        assertFalse(prompt.contains("第九章秘密"))
        val host = requireNotNull(dao.get(1,7))
        val original = AiJson.decodeFromString<ChapterKnowledge>(host.contentJson)
        assertEquals("第九章秘密",original.outline)
        assertEquals(9,original.batchEnd)
        val reached = com.mozhi.reader.core.retrieval.ReadingScope.upto(7,texts.last().length)
        val projected = dao.range(1,0,7).map { StoryMap.from(ChapterKnowledgeCodec.visible(it,reached,revision)!!) }
        assertFalse(projected.any { it.outline.contains("第九章秘密") })
        assertTrue(StoryMap.validBand(projected.last().bands.single(),projected.associateBy { it.chapter }))
        assertNull(ChapterKnowledgeCodec.visible(host,com.mozhi.reader.core.retrieval.ReadingScope.upto(6,99),revision))
        repository.finishBands(1,7,true,9,Int.MAX_VALUE,revision)
        assertEquals("A wider reading scope must not rebill this interval",1,client.requests)
    }

    private fun currentRevision()=revision

    @Test fun oneIntervalUsesEveryChildAndPersistenceSkipsRepeatedProviderCall() = runBlocking {
        val bodies=(0 until 8).map { i -> "第"+(i+1)+"段："+
            if(i==2) "胡桃把蓝绳打成双结，只有她知道原因。" else "小船穿过第"+i+"座桥，旅人继续寻找红灯。" }
        book=book.copy(totalChapters=8,lastReadChapterIndex=7,lastReadCharOffset=bodies.last().length,
            maxReachedChapterIndex=7,maxReachedCharOffset=bodies.last().length)
        val dao=database.chapterKnowledgeDao()
        for ((i,text) in bodies.withIndex()) {
            val ch=chapter.copy(id=i+1L,chapterIndex=i,charCount=text.length)
            coEvery { library.getChapter(1,i) } returns ch
            coEvery { library.readChapterTextStrict(1,ch) } returns text
            val content=ChapterKnowledge(listOf(KnowledgeFact("线索"+i,text,0,text.length)),outline=text)
            dao.save(ChapterKnowledgeEntity(1,i,revision,text.length,ChapterKnowledgeCodec.hash(text),"m","m",
                ChapterKnowledgeCodec.PROMPT_VERSION,ChapterKnowledgeCodec.encode(content),3))
        }
        val synthesis="第一至八章的旅人先后过桥，第3章胡桃把蓝绳打成双结，这件小事改变了大家寻找红灯的方向。"
        client.responses += """{"outline":"$synthesis"}"""
        repository.finishBands(1,7,true,7,Int.MAX_VALUE,revision)
        assertEquals(1,client.requests)
        val prompt=client.received.single().last().content
        bodies.forEach { text -> assertTrue("missing "+text,prompt.contains(text)) }
        val host=AiJson.decodeFromString<ChapterKnowledge>(dao.get(1,7)!!.contentJson)
        assertEquals(synthesis,host.bands.single().overview)
        repository.finishBands(1,7,true,7,Int.MAX_VALUE,revision)
        assertEquals(1,client.requests)
        val shelf=StoryMemoryShelf(library,database)
        val upto=com.mozhi.reader.core.retrieval.ReadingScope.WholeBook
        assertTrue(shelf.forChat(1,upto,"蓝绳双结",225).contains("蓝绳"))
        // A stale/non-query-matching prior chapter must not enter the narrative spine either.
        val old=dao.get(1,1)!!
        dao.save(old.copy(sourceHash="00"))
        val rerun=shelf.forChat(1,upto,"红灯",4000)
        assertFalse(rerun.contains(bodies[1]))
        assertTrue(rerun.contains("尚无梗概"))
        book=book.copy(lastReadChapterIndex=1,lastReadCharOffset=0)
        assertFalse(shelf.forChat(1,upto,"蓝绳",4000).contains("胡桃"))
    }


    @Test fun emptyVolumeStartsAndSubFourCharacterEndMarkersHaveSourceNodesNotInventedFacts() = runBlocking {
        val texts=listOf("", "完", "END", " \n")
        val dao=database.chapterKnowledgeDao()
        for ((i,body) in texts.withIndex()) {
            val ch=chapter.copy(id=i+1L,chapterIndex=i,charCount=body.length)
            coEvery { library.getChapter(1,i) } returns ch
            coEvery { library.readChapterTextStrict(1,ch) } returns body
            val before=client.requests
            val plan=repository.previewForMap(1,i,true,3,Int.MAX_VALUE,revision)!!
            assertEquals(0,plan.requestCount)
            val row=repository.generate(plan)
            assertEquals(body.length,row.sourceEnd)
            assertEquals(ChapterKnowledgeCodec.hash(body),row.sourceHash)
            val content=ChapterKnowledgeCodec.visible(row,com.mozhi.reader.core.retrieval.ReadingScope.WholeBook,revision)!!.content
            assertTrue(content.localSourceOnly)
            assertTrue(content.summary.isEmpty())
            assertTrue(content.characters.isEmpty())
            assertEquals(before,client.requests)
            assertNull(repository.previewForMap(1,i,true,3,Int.MAX_VALUE,revision))
            assertNotNull(dao.get(1,i))
        }
        assertEquals(0,client.requests)
    }

    @Test fun everyOneOf224RealChaptersIn256DirectorySlotsReachesValidatedIntervalComposition()=runBlocking {
        val count=256
        fun marker(i:Int)="CORD"+i.toString().padStart(3,'0')
        val texts=(0 until count).map { i -> if (i%8==0) "" else marker(i)+"：独有的前情事实。" }
        val dao=database.chapterKnowledgeDao()
        book=book.copy(totalChapters=count,lastReadChapterIndex=count-1,lastReadCharOffset=texts.last().length,
            maxReachedChapterIndex=count-1,maxReachedCharOffset=texts.last().length)
        for ((i,body) in texts.withIndex()) {
            val ch=chapter.copy(id=i+1L,chapterIndex=i,charCount=body.length)
            coEvery { library.getChapter(1,i) } returns ch
            coEvery { library.readChapterTextStrict(1,ch) } returns body
            // Existing paragraphs are the real cache reuse case; blank headings had no old row.
            if (body.isNotEmpty()) {
                val content=ChapterKnowledge(listOf(KnowledgeFact("事实"+i,body,0,body.length)),outline=body)
                dao.save(ChapterKnowledgeEntity(1,i,revision,body.length,ChapterKnowledgeCodec.hash(body),"m","m",
                    ChapterKnowledgeCodec.PROMPT_VERSION,ChapterKnowledgeCodec.encode(content),3))
            }
        }
        for (i in texts.indices) {
            val plan=repository.previewForMap(1,i,true,count-1,Int.MAX_VALUE,revision)
            if (i%8==0) {
                assertNotNull("Missing blank volume node at "+i,plan)
                repository.generate(plan!!)
            } else assertNull("Previously verified real row should not incur a new model call",plan)
            if ((i+1)%8!=0) continue
            val widths = if ((i+1)%64==0) listOf(8,64) else listOf(8)
            val before=client.requests
            for (width in widths) {
                val all=(i+1-width..i).filter { texts[it].isNotEmpty() }.map(::marker)
                client.responses += """{"outline":"${all.joinToString("；")}"}"""
            }
            repository.finishBands(1,i,true,count-1,Int.MAX_VALUE,revision)
            assertEquals(before+widths.size,client.requests)
            widths.forEachIndexed { level,width ->
                val prompt=client.received[before+level].last().content
                for(j in i+1-width..i) {
                    if (texts[j].isNotEmpty()) assertTrue("No chapter sampling: "+marker(j),prompt.contains(marker(j)))
                }
            }
        }
        assertEquals(36,client.requests)
        val scope=com.mozhi.reader.core.retrieval.ReadingScope.WholeBook
        val leaves=dao.getBefore(1,count).map { StoryMap.from(ChapterKnowledgeCodec.visible(it,scope,revision)!!) }
        assertEquals(count,leaves.size)
        assertEquals(32,leaves.count { it.facts.isEmpty() })
        val compact=StoryMap.spine(leaves,count-1,2600)
        assertTrue(compact.contains("合卷"))
        assertFalse(compact.contains("节选"))
        for(i in texts.indices.filter { texts[it].isNotEmpty() }) assertTrue("Missing real chapter "+i,compact.contains(marker(i)))
        for(i in 63 until count step 64) {
            val band=leaves[i].bands.single { it.last-it.first==63 }
            assertTrue(StoryMap.validBand(band,leaves.associateBy { it.chapter }))
        }
        // Pause/resume after a fresh confirmation reuses both local rows and complete bands.
        for(i in texts.indices) assertNull(repository.previewForMap(1,i,true,count-1,Int.MAX_VALUE,revision))
        repository.finishBands(1,63,true,count-1,Int.MAX_VALUE,revision)
        assertEquals(36,client.requests)
    }

    @Test fun oldConfirmedScopeFailsBeforeAnyNewModelCallAndFreshScopeReusesUnchangedRows()=runBlocking {
        val accepted=revision
        repository.generate(repository.previewForMap(1,0,true,0,Int.MAX_VALUE,accepted)!!)
        assertEquals(1,client.requests)
        revision="new-source-version"
        assertTrue(runCatching { repository.previewForMap(1,0,true,0,Int.MAX_VALUE,accepted) }.exceptionOrNull() is BookMapConsentChanged)
        assertEquals(1,client.requests)
        assertNull(repository.previewForMap(1,0,true,0,Int.MAX_VALUE,revision))
        assertEquals(1,client.requests)
        assertEquals(revision,database.chapterKnowledgeDao().get(1,0)!!.sourceRevision)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun repairingOneFieldLeavesTheOtherActionableButRejectsTheOldReport() = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val content = ChapterKnowledge(listOf(KnowledgeFact(readText, readText, 0, readText.length)),
                outline = "x".repeat(650), brief = "y".repeat(240))
            val old = ChapterKnowledgeEntity(1, 0, revision, readText.length, ChapterKnowledgeCodec.hash(readText),
                "m", "m", ChapterKnowledgeCodec.PROMPT_VERSION, ChapterKnowledgeCodec.encode(content), 1)
            val dao = database.chapterKnowledgeDao()
            dao.save(old)
            val store = BookMapReportStore(ApplicationProvider.getApplicationContext())
            val report = BookMapReport(revision, BookMapCheck.inspect(0, readText, old, revision, full = false))
            store.update(1) { report }
            val brief = report.issues.single { it.kind == MapIssueKind.BRIEF_LENGTH }
            val outline = report.issues.single { it.kind == MapIssueKind.OUTLINE_LENGTH }
            client.responses += """{"outline":"The bell rang."}"""
            client.responses += """{"outline":"A letter arrived."}"""
            repository.repairMap(1, report, setOf(brief), false) {}
            val afterFirst = requireNotNull(store.read(1))
            val saved = requireNotNull(dao.get(1, 0))
            val firstContent = AiJson.decodeFromString<ChapterKnowledge>(saved.contentJson)
            assertEquals("The bell rang.", firstContent.brief)
            assertEquals(content.outline, firstContent.outline)
            assertEquals(1, client.requests)
            assertTrue(runCatching { repository.repairMap(1, report, setOf(outline), false) {} }.isFailure)
            assertEquals(1, client.requests)
            assertEquals(BookMapCheck.inspect(0, readText, saved, revision, full = false), afterFirst.issues)
            assertFalse(0 in afterFirst.repaired)
            repository.repairMap(1, afterFirst, setOf(afterFirst.issues.single()), false) {}
            assertEquals(2, client.requests)
            val finalContent = AiJson.decodeFromString<ChapterKnowledge>(requireNotNull(dao.get(1, 0)).contentJson)
            assertEquals("The bell rang.", finalContent.brief)
            assertEquals("A letter arrived.", finalContent.outline)
            assertTrue(requireNotNull(store.read(1)).issues.isEmpty())
            assertTrue(0 in requireNotNull(store.read(1)).repaired)
        } finally { Dispatchers.resetMain() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun aRegeneratedChapterIsLocallyCheckedBeforeItsReportClaimsSuccess() = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val store = BookMapReportStore(ApplicationProvider.getApplicationContext())
            val report = BookMapReport(revision, BookMapCheck.inspect(0, readText, null, revision, full = false))
            store.update(1) { report }
            client.responses += """{"outline":"${"x".repeat(650)}","summary":[{"text":"read","quote":"$readText"}]}"""
            repository.repairMap(1, report, setOf(report.issues.single()), false) {}
            val saved = requireNotNull(database.chapterKnowledgeDao().get(1, 0))
            val expected = BookMapCheck.inspect(0, readText, saved, revision, full = false)
            assertEquals(listOf(MapIssueKind.OUTLINE_LENGTH), expected.map { it.kind })
            assertEquals(expected, requireNotNull(store.read(1)).issues)
            assertFalse(0 in requireNotNull(store.read(1)).repaired)
            assertEquals(1, client.requests)
        } finally { Dispatchers.resetMain() }
    }

    @Test fun reviewMapUsesChineseStatusPreservesFullOutlineAndParsesSuggestions() = runBlocking {
        val longOutline = "开头剧情推进。".repeat(160) + "结尾关键句在此。"
        val content = ChapterKnowledge(listOf(KnowledgeFact("read", readText, 0, readText.length)), outline = longOutline)
        val saved = ChapterKnowledgeEntity(1, 0, revision, readText.length, ChapterKnowledgeCodec.hash(readText),
            "m", "m", ChapterKnowledgeCodec.PROMPT_VERSION, ChapterKnowledgeCodec.encode(content), 1)
        database.chapterKnowledgeDao().save(saved)
        client.textOnly = true
        client.responses += "第 1 章结尾完整，但中段表述略显重复。\nREPAIR_CHAPTERS: [{\"chapter\": 1, \"reason\": \"中段略显重复\"}, {\"chapter\": 9, \"reason\": \"未读越界\"}]"
        val report = BookMapReport(revision, emptyList())
        val answer = repository.reviewMap(1, report, null)
        val sentPrompt = client.received.single().joinToString("\n") { it.content }
        assertFalse(sentPrompt.contains("EVIDENCE"))
        assertFalse(sentPrompt.contains("BRIEF_LENGTH"))
        assertFalse(sentPrompt.contains("OUTLINE_LENGTH"))
        assertTrue(sentPrompt.contains("本地检查已通过"))
        assertTrue(sentPrompt.contains("结尾关键句在此。"))
        assertFalse(answer.text.contains("REPAIR_CHAPTERS"))
        assertEquals(listOf(MapReviewSuggestion(0, "中段略显重复")), answer.suggestions)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun repairMapSupportsExtraRegenerateChaptersWithManualConsentAndReportUpdate() = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val manualContent = ChapterKnowledge(
                listOf(KnowledgeFact("read", readText, 0, readText.length)),
                outline = "旧手改大纲",
                userEdited = true
            )
            val old = ChapterKnowledgeEntity(1, 0, revision, readText.length, ChapterKnowledgeCodec.hash(readText),
                "m", "m", ChapterKnowledgeCodec.PROMPT_VERSION, ChapterKnowledgeCodec.encode(manualContent), 1)
            database.chapterKnowledgeDao().save(old)
            val store = BookMapReportStore(ApplicationProvider.getApplicationContext())
            val report = BookMapReport(revision, emptyList(), reviewed = MapReviewAnswer("建议重做", 0, readText.length,
                listOf(MapReviewSuggestion(0, "内容待补充"))))
            store.update(1) { report }

            assertTrue(runCatching {
                repository.repairMap(1, report, emptySet(), allowManual = false, onReport = {}, extraRegenerateChapters = setOf(0))
            }.isFailure)
            assertEquals(0, client.requests)

            client.responses += raw
            var latest: BookMapReport? = null
            repository.repairMap(1, report, emptySet(), allowManual = true, onReport = { latest = it }, extraRegenerateChapters = setOf(0))
            assertEquals(1, client.requests)
            val committed = requireNotNull(database.chapterKnowledgeDao().get(1, 0))
            assertFalse(AiJson.decodeFromString<ChapterKnowledge>(committed.contentJson).userEdited)
            assertTrue(0 in requireNotNull(latest).repaired)
            assertNull(latest.reviewed)
        } finally { Dispatchers.resetMain() }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun repairMapCreatesReportWhenStoreIsEmptyAndExtraChapterIsRegenerated() = runBlocking {
        Dispatchers.setMain(Dispatchers.Unconfined)
        try {
            val store = BookMapReportStore(ApplicationProvider.getApplicationContext())
            assertNull(store.read(1))
            val syntheticReport = BookMapReport(revision, emptyList())
            client.responses += raw
            var latest: BookMapReport? = null
            repository.repairMap(1, syntheticReport, emptySet(), allowManual = true, extraRegenerateChapters = setOf(0)) { latest = it }
            assertEquals(1, client.requests)
            assertTrue(0 in requireNotNull(latest).repaired)
            assertTrue(0 in requireNotNull(store.read(1)).repaired)
        } finally { Dispatchers.resetMain() }
    }

    @Test fun buildMapBandReportsMissingChaptersAndSkipsExistingUnlessForced() = runBlocking {
        val texts = List(8) { "第${it + 1}章的故事。" }
        val chapters = texts.mapIndexed { i, t -> ChapterEntity(id = i + 1L, bookId = 1, chapterIndex = i, title = "#${i + 1}", href = "", charCount = t.length) }
        book = book.copy(totalChapters = 8, lastReadChapterIndex = 7, lastReadCharOffset = texts.last().length,
            maxReachedChapterIndex = 7, maxReachedCharOffset = texts.last().length)
        database.bookDao().updateBook(book)
        val dao = database.chapterKnowledgeDao()
        texts.forEachIndexed { i, t ->
            coEvery { library.getChapter(1, i) } returns chapters[i]
            coEvery { library.readChapterTextStrict(1, chapters[i]) } returns t
            if (i != 2) {
                val content = ChapterKnowledge(listOf(KnowledgeFact("事$i", t, 0, t.length)), outline = t)
                dao.save(ChapterKnowledgeEntity(1, i, revision, t.length, ChapterKnowledgeCodec.hash(t), "m", "m",
                    ChapterKnowledgeCodec.PROMPT_VERSION, ChapterKnowledgeCodec.encode(content), 1))
            }
        }
        coEvery { factory.routeInfo(any()) } answers {
            val task = firstArg<AiTask>()
            "m" to "route-${task.name}"
        }
        val missingError = runCatching {
            repository.buildMapBand(1, 0, 7, revision, texts.last().length)
        }.exceptionOrNull()
        assertTrue(missingError is MapBandBuildException)
        assertTrue(missingError!!.message!!.contains("3"))
        assertEquals(0, client.requests)

        val missingContent = ChapterKnowledge(listOf(KnowledgeFact("事2", texts[2], 0, texts[2].length)), outline = texts[2])
        dao.save(ChapterKnowledgeEntity(1, 2, revision, texts[2].length, ChapterKnowledgeCodec.hash(texts[2]), "m", "m",
            ChapterKnowledgeCodec.PROMPT_VERSION, ChapterKnowledgeCodec.encode(missingContent), 1))

        val progress = mutableListOf<String>()
        client.responses += """{"outline":"第一版合卷总结"}"""
        val first = repository.buildMapBand(1, 0, 7, revision, texts.last().length, force = false) { done, total, f, l ->
            progress += "$done/$total:$f-$l"
        }
        assertEquals(MapBandBuildResult(generated = 1, upToDate = false), first)
        assertEquals(listOf("1/1:0-7"), progress)
        assertEquals(1, client.requests)

        val second = repository.buildMapBand(1, 0, 7, revision, texts.last().length, force = false)
        assertEquals(MapBandBuildResult(generated = 0, upToDate = true), second)
        assertEquals(1, client.requests)

        client.responses += """{"outline":"第二版合卷总结"}"""
        val forced = repository.buildMapBand(1, 0, 7, revision, texts.last().length, force = true)
        assertEquals(MapBandBuildResult(generated = 1, upToDate = false), forced)
        assertEquals(2, client.requests)
        val storedBand = AiJson.decodeFromString<ChapterKnowledge>(requireNotNull(dao.get(1, 7)).contentJson).bands.single()
        assertEquals("第二版合卷总结", storedBand.overview)
    }

    private inner class ScriptedClient : ChatApiClient {
        var requests = 0
        val received = mutableListOf<List<ChatMessage>>()
        val responses = mutableListOf<String>()
        var onStream: suspend () -> Unit = {}
        var textOnly = false
        override fun chatStream(messages: List<ChatMessage>, tools: List<ToolSpec>, options: ChatOptions): Flow<ChatDelta> = flow {
            requests++
            received += messages.toList()
            onStream()
            val response = if (responses.isNotEmpty()) responses.removeAt(0) else raw
            if (textOnly) emit(ChatDelta.Text(response))
            else emit(ChatDelta.ToolCalls(listOf(ToolCall("submit-$requests", tools.single().name, response))))
        }
        override suspend fun chat(messages: List<ChatMessage>, options: ChatOptions): String = error("Use the detached agent")
        override suspend fun embed(texts: List<String>): List<FloatArray> = error("No embeddings")
    }
}
