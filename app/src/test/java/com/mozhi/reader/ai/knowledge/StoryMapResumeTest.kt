package com.mozhi.reader.ai.knowledge

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class StoryMapResumeTest {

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
        assertEquals(BookMapPass.Outcome.Yield,BookMapPass.run(5,BookMapPass.cursor(record,"hash",5),{},step,save,{true}))
        assertEquals(3,BookMapPass.cursor(record,"hash",5))
        assertEquals(0,BookMapPass.cursor(record,"changed",5))
        assertEquals(BookMapPass.Outcome.Done,BookMapPass.run(5,BookMapPass.cursor(record,"hash",5),{},step,save,{false}))
        assertEquals(listOf(0,1,2,3,4),visited)
    }
}
