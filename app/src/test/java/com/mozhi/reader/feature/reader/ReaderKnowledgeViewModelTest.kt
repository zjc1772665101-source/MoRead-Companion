package com.mozhi.reader.feature.reader

import androidx.lifecycle.ViewModelStore
import com.mozhi.reader.ai.knowledge.*
import com.mozhi.reader.core.database.entity.*
import io.mockk.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

class ReaderKnowledgeViewModelTest {
    @Test fun lateOrBufferedReferenceCannotJumpIntoADifferentBookOrRevision() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val outlines = mockk<ChapterKnowledgeRepository>()
            val characters = mockk<BookCharactersRepository>()
            val runner = mockk<KnowledgeGenerationRunner>()
            every { outlines.observe(any()) } returns MutableStateFlow(KnowledgeSnapshot())
            every { characters.observe(any()) } returns MutableStateFlow(BookCharactersSnapshot())
            every { runner.states } returns MutableStateFlow(emptyMap())
            val entry = ChapterKnowledgeEntity(1,0,"rev",4,"hash","m","m",3,"{}",1)
            val fact = KnowledgeFact("线索","线索正文",0,4)
            val delayed = CompletableDeferred<Pair<Int,Int>>()
            coEvery { outlines.locate(entry,fact) } coAnswers { delayed.await() }
            val model = ReaderKnowledgeViewModel(outlines,characters,runner,mockk(relaxed = true))
            store.put("knowledge",model)
            val events = mutableListOf<KnowledgeLocation>()
            backgroundScope.launch { model.locateEvents.collect { events += it } }
            model.bind(1)
            model.locate(entry,fact)
            runCurrent()
            model.bind(2)
            delayed.complete(0 to 1)
            runCurrent()
            assertTrue(events.isEmpty())
            model.bind(1)
            model.locate(entry,fact)
            runCurrent()
            val first = events.single()
            assertTrue(model.acceptsLocation(first))
            model.bind(1)
            assertFalse(model.acceptsLocation(first))
            model.locate(entry,fact)
            runCurrent()
            assertEquals(2,events.size)
            assertTrue(model.acceptsLocation(events.last()))
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }

    @Test fun sameBookRefreshKeepsVisibleSnapshotWhileWaitingForTheDatabase() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val store = ViewModelStore()
        try {
            val outlines = mockk<ChapterKnowledgeRepository>()
            val characters = mockk<BookCharactersRepository>()
            val runner = mockk<KnowledgeGenerationRunner>()
            val results = MutableSharedFlow<KnowledgeSnapshot>()
            every { outlines.observe(1) } returns results
            every { characters.observe(1) } returns MutableStateFlow(BookCharactersSnapshot())
            every { runner.states } returns MutableStateFlow(emptyMap())
            val model = ReaderKnowledgeViewModel(outlines, characters, runner, mockk(relaxed = true))
            store.put("knowledge", model)
            model.bind(1)
            runCurrent()
            val book = BookEntity(id = 1, title = "书", author = "", coverPath = null, epubPath = "", sourceType = BookSourceType.EPUB, importedAt = 1, totalChapters = 2)
            val snapshot = KnowledgeSnapshot(book)
            results.emit(snapshot)
            runCurrent()
            assertFalse(model.state.value.loading)
            assertEquals(snapshot, model.state.value.snapshot)
            model.bind(1)
            runCurrent() // The new subscription deliberately has not emitted a result yet.
            assertFalse(model.state.value.loading)
            assertEquals(snapshot, model.state.value.snapshot)
            verify(exactly = 0) { runner.stop(any(), any()) }
        } finally {
            store.clear()
            Dispatchers.resetMain()
        }
    }
}
