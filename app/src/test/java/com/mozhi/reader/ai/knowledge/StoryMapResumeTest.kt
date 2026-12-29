package com.mozhi.reader.ai.knowledge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class StoryMapResumeTest {
    private suspend fun BookMapPass.run(total: Int, start: Int, progress: suspend (Int) -> Unit,
        step: suspend (Int) -> Unit, save: (Int) -> Unit, shouldYield: () -> Boolean, window: () -> Int = { 1 }): MapSelectionPass.Outcome {
        var cursor = start
        return MapSelectionPass.run(total,start,MapBatchPolicy(chapters = 1),{ 1000 },{ 1 },window,shouldYield,
            progress = { count,prefix ->
                if (cursor != prefix) { cursor = prefix; save(prefix) }
                progress(count)
            }) { rows, done ->
            val row = rows.single()
            step(row)
            done(row)
            emptyList()
        }
    }

    @Test fun availableSlotStartsNextChapterBeforeTheSlowestFinishes() = runTest {
        val starts = mutableMapOf<Int, Long>()
        var cursor = 0
        BookMapPass.run(4, 0, {}, { i ->
            starts[i] = testScheduler.currentTime
            kotlinx.coroutines.delay(if (i == 0) 1000L else 50L)
        }, { cursor = it }, { false }, { 2 })
        assertEquals(50L, starts[2])
        assertEquals(100L, starts[3])
        assertEquals(4, cursor)
    }

    @Test fun simultaneousChaptersNeverSkipAHoleAndResumeFromStoredResults() = runTest {
        val saved = mutableSetOf<Int>()
        val billed = mutableListOf<Int>()
        val visited = mutableListOf<Int>()
        var cursor = 0
        var broken = true
        suspend fun pass() = BookMapPass.run(20, cursor, {}, { index ->
            visited += index
            if (index !in saved) {
                billed += index
                kotlinx.coroutines.delay(if (index % 2 == 0) 100L else 20L)
                if (broken && index == 4) error("invalid")
                saved += index
            }
        }, { cursor = it }, { false }, { 3 })
        assertTrue(runCatching { pass() }.isFailure)
        assertEquals(4, cursor)
        assertTrue(5 in saved)
        assertFalse(4 in saved)
        broken = false
        pass()
        assertEquals(20, cursor)
        assertEquals(1, visited.count { it == 3 })
        assertEquals(2, visited.count { it == 5 })
        assertEquals(21, billed.size)
        assertEquals(2, billed.count { it == 4 })
    }

    @Test fun firstChapterFailureCheckpointsTheAttemptWithoutSkippingTheHole() = runTest {
        val saved = mutableListOf<Int>()
        val completed = mutableSetOf<Int>()
        val failure = IllegalStateException("failed chapter")
        val result = runCatching {
            BookMapPass.run(4, 0, {}, { chapter ->
                if (chapter == 0) throw failure
                completed += chapter
            }, { saved += it }, { true }, { 3 })
        }
        // Coroutine stack-trace recovery may copy the exception and retain the original as cause.
        val thrown = requireNotNull(result.exceptionOrNull())
        assertEquals(failure.javaClass, thrown.javaClass)
        assertSame(failure, thrown.cause ?: thrown)
        assertTrue(saved.isEmpty())
        assertEquals(setOf(1, 2), completed)
    }

    @Test fun twentyChapterSyntheticRunPreservesAllWorkAndReducesElapsedTime() = runTest {
        suspend fun measure(width: Int): Long {
            val start = testScheduler.currentTime
            val seen = mutableSetOf<Int>()
            BookMapPass.run(20, 0, {}, { chapter ->
                kotlinx.coroutines.delay(if (chapter % 3 == 0) 300L else 100L)
                assertTrue(seen.add(chapter))
            }, {}, { false }, { width })
            assertEquals(20, seen.size)
            return testScheduler.currentTime - start
        }
        val serial = measure(1)
        val parallel = measure(3)
        println("20 simulated chapters: serial=$serial ms, concurrent=$parallel ms")
        assertTrue(parallel < serial)
    }

    @Test fun aQueuedOrRetryingRequestCannotAcceptSourceEditedAfterConfirmation()=runTest {
        var calls=0
        suspend fun execute(confirmed:String?,current:String) {
            BookMapPass.confirmedRevision(confirmed,current)
            BookMapPass.run(2,0,{}, { calls++ },{}, { false })
        }
        assertTrue(runCatching { execute(null,"new") }.exceptionOrNull() is BookMapConsentChanged)
        assertTrue(runCatching { execute("old","new") }.exceptionOrNull() is BookMapConsentChanged)
        assertEquals(0,calls)
        execute("new","new")
        assertEquals(2,calls)
    }

    @Test fun processLossOrFailureResumesAtLastFinishedChapterAndEditInvalidatesCursor()=runTest {
        var record:String?=null
        val visited=mutableListOf<Int>(); val saved=mutableListOf<Int>()
        var loss=true
        val step:suspend(Int)->Unit={i -> if(i==2 && loss) throw CancellationException("closed");visited+=i}
        val save:(Int)->Unit={n->saved+=n; record="hash:"+n}
        try { BookMapPass.run(5,0,{},step,save,{false}); fail("cancel must propagate") } catch (_:CancellationException) {}
        assertEquals(listOf(0,1),visited);assertEquals(listOf(1,2),saved)
        loss=false
        assertTrue(BookMapPass.run(5,BookMapPass.cursor(record,"hash",5),{},step,save,{true}).yielded)
        assertEquals(3,BookMapPass.cursor(record,"hash",5))
        assertEquals(0,BookMapPass.cursor(record,"changed",5))
        assertFalse(BookMapPass.run(5,BookMapPass.cursor(record,"hash",5),{},step,save,{false}).yielded)
        assertEquals(listOf(0,1,2,3,4),visited)
    }
}
