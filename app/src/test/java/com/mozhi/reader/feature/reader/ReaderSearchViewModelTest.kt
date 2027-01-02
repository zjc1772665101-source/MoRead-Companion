package com.mozhi.reader.feature.reader

import com.mozhi.reader.core.datastore.ChineseConversionMode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.coroutines.ContinuationInterceptor

class ReaderSearchViewModelTest {

    @Test
    fun repeatedQueryRejectsOldCallbackAndHardCapsLateBatch() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            lateinit var oldPublish: (List<BookSearchHit>) -> Boolean
            var attempts = 0
            val vm = ReaderSearchViewModel { _, _, q, publish ->
                if (q == "A" && attempts++ == 0) oldPublish = publish
                else if (q == "A") {
                    val hits = List(350) { BookSearchHit(1, "fixture", it, "A", 0, 1) }
                    assertTrue(publish(hits.take(281)))
                    assertTrue(!publish(hits.drop(281)))
                }
                0
            }
            vm.bind(7, ChineseConversionMode.OFF)
            for (query in listOf("A", "B", "A")) { vm.search(query); runCurrent() }
            assertTrue(!oldPublish(listOf(BookSearchHit(99, "stale", 0, "A", 0, 1))))
            assertEquals((0 until 300).toList(), vm.uiState.value.hits.map { it.charOffset })
            assertTrue(vm.uiState.value.limited)
        } finally { Dispatchers.resetMain() }
    }

    @Test
    fun unreadableOrFailedSearchRetainsHitsAndExplicitRetryCanRecover() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            var attempt = 0
            val hit = BookSearchHit(0, "fixture", 0, "A", 0, 1)
            val vm = ReaderSearchViewModel { _, _, _, publish ->
                attempt++
                publish(listOf(hit))
                if (attempt == 1) throw java.io.IOException("synthetic")
                if (attempt == 2) 1 else 0
            }
            vm.bind(7, ChineseConversionMode.OFF)
            repeat(3) {
                vm.search("A"); runCurrent()
                val state = vm.uiState.value
                assertEquals(it < 2, state.incomplete)
                assertTrue(state.completed && !state.isSearching)
                assertEquals(listOf(hit), state.hits)
            }
        } finally { Dispatchers.resetMain() }
    }

    @Test
    fun `canceled scan cannot complete a replacement or cleared query`() = runTest {
        val main = StandardTestDispatcher(testScheduler, "main")
        val worker = StandardTestDispatcher(testScheduler, "worker")
        Dispatchers.setMain(main)
        try {
            val started = List(2) { CompletableDeferred<Unit>() }
            var oldAttempt = 0
            val scannedModes = mutableListOf<ChineseConversionMode>()
            var publicationDispatcher: ContinuationInterceptor? = null
            val oldHit = BookSearchHit(0, "old", 0, "old", 0, 3)
            val newHit = BookSearchHit(0, "new", 0, "new", 0, 3)
            val viewModel = ReaderSearchViewModel { _, mode, query, publish ->
                scannedModes += mode
                if (query == "old") {
                    val attempt = oldAttempt++
                    searchChapterOrNull<Unit> {
                        withContext(worker) {
                            started[attempt].complete(Unit)
                            awaitCancellation()
                        }
                    }
                    publish(listOf(oldHit))
                } else {
                    publicationDispatcher = currentCoroutineContext()[ContinuationInterceptor]
                    publish(listOf(newHit))
                }
                0
            }

            viewModel.bind(1, ChineseConversionMode.OFF)
            viewModel.search("old")
            runCurrent()
            assertTrue(started[0].isCompleted)

            viewModel.search("new")
            runCurrent()
            assertEquals(
                ReaderSearchUiState(
                    query = "new",
                    isSearching = false,
                    hits = listOf(newHit),
                    completed = true
                ),
                viewModel.uiState.value
            )
            assertSame(Dispatchers.Main, publicationDispatcher)

            viewModel.search("old")
            runCurrent()
            assertTrue(started[1].isCompleted)

            viewModel.bind(1, ChineseConversionMode.TW2SP)
            runCurrent()
            assertEquals(ReaderSearchUiState(), viewModel.uiState.value)

            viewModel.search("new")
            runCurrent()
            assertEquals(ChineseConversionMode.TW2SP, scannedModes.last())
        } finally {
            Dispatchers.resetMain()
        }
    }

    @Test
    fun singleChapterTruncationMarksSearchLimitedBelowGlobalCap() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        try {
            val vm = ReaderSearchViewModel(
                scanBookFull = { _, _, _, publish, onTruncated ->
                    onTruncated()
                    val firstChapter = publish(List(50) { BookSearchHit(0, "cap", it, "A", 0, 1) })
                    assertTrue(firstChapter)
                    val secondChapter = publish(listOf(BookSearchHit(1, "next", 0, "A", 0, 1)))
                    assertTrue(secondChapter)
                    0
                }
            )
            vm.bind(1, ChineseConversionMode.OFF)
            vm.search("A")
            runCurrent()
            assertEquals(51, vm.uiState.value.hits.size)
            assertEquals(1, vm.uiState.value.hits.last().chapterIndex)
            assertTrue(vm.uiState.value.limited)
            assertTrue(vm.uiState.value.completed)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
