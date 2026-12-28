package com.mozhi.reader.feature.reader

import androidx.lifecycle.viewModelScope
import android.view.Choreographer
import com.mozhi.reader.ai.agent.AnnotationDiscussionService
import com.mozhi.reader.ai.agent.discussionReplyProvenance
import com.mozhi.reader.core.database.entity.AnnotationReplyEntity
import com.mozhi.reader.core.retrieval.ReadingScope
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.flow
import com.mozhi.reader.core.database.entity.AnnotationEntity
import com.mozhi.reader.core.datastore.ReaderSettingsRepository
import com.mozhi.reader.core.library.AnnotationRepository
import io.mockk.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

class AnnotationDiscussionViewModelTest {
    private val annotation = AnnotationEntity(id = 8, bookId = 7, chapterIndex = 2,
        startCharOffset = 20, endCharOffset = 30, selectedText = "这是一段划线原文。", createdAt = 0)

    @Test fun blankSendInvitesAiWithoutCreatingFakeUserTextAndIgnoresDoubleTap() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repository = mockk<AnnotationRepository>()
        val service = mockk<AnnotationDiscussionService>()
        val settings = mockk<ReaderSettingsRepository>()
        every { settings.discussionPersonaId } returns flowOf(null)
        every { service.respond(7, 8, 3) } returns flowOf(AnnotationDiscussionService.Event.Done(19))
        val vm = AnnotationDiscussionViewModel(repository, service, settings)
        try {
            vm.sendUserReply(7, annotation, "   \n", 3)
            vm.sendUserReply(7, annotation, "", 3)
            assertEquals(3L, vm.uiState.value.streaming?.personaId)
            runCurrent()
            verify(exactly = 1) { service.respond(7, 8, 3) }
            coVerify(exactly = 0) { repository.updateNote(any(), any()) }
            coVerify(exactly = 0) { repository.addReply(any(), any(), any(), any()) }
            assertNull(vm.uiState.value.streaming)
        } finally { vm.viewModelScope.cancel(); Dispatchers.resetMain() }
    }

    @Test fun emptyInputWithoutACompanionDoesNothingAndWrittenNotesStayUserOwned() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repository = mockk<AnnotationRepository>()
        val service = mockk<AnnotationDiscussionService>()
        val settings = mockk<ReaderSettingsRepository>()
        every { settings.discussionPersonaId } returns flowOf(null)
        coEvery { repository.updateNote(8, "我的想法") } just Runs
        val vm = AnnotationDiscussionViewModel(repository, service, settings)
        try {
            vm.sendUserReply(7, annotation, "", null)
            vm.sendUserReply(7, annotation, " 我的想法 ", null)
            runCurrent()
            coVerify(exactly = 1) { repository.updateNote(8, "我的想法") }
            verify(exactly = 0) { service.respond(any(), any(), any()) }
        } finally { vm.viewModelScope.cancel(); Dispatchers.resetMain() }
    }

    @Test fun readerRetreatHidesOldDiscussionAndCancelsPendingReplyButFullReviewKeepsHistory() = runTest {
        Dispatchers.setMain(StandardTestDispatcher(testScheduler))
        val repository=mockk<AnnotationRepository>()
        val service=mockk<AnnotationDiscussionService>()
        val settings=mockk<ReaderSettingsRepository>()
        val early=ReadingScope.upto(3,10)
        val late=ReadingScope.upto(7,100)
        val stored=listOf(
            AnnotationReplyEntity(id=1,annotationId=8,personaId=3,contentMarkdown="EARLY",
                mediaJson=discussionReplyProvenance(early),createdAt=1),
            AnnotationReplyEntity(id=2,annotationId=8,personaId=3,contentMarkdown="EIGHT_UNREAD",
                mediaJson=discussionReplyProvenance(late),createdAt=2),
            AnnotationReplyEntity(id=3,annotationId=8,personaId=3,contentMarkdown="UNKNOWN_SCOPE",createdAt=3)
        )
        every { settings.discussionPersonaId } returns flowOf(null)
        every { repository.observeReplies(listOf(8)) } returns flowOf(stored)
        every { service.respond(7,8,3) } returns flow {
            emit(AnnotationDiscussionService.Event.Text("LATE_STREAM"))
            awaitCancellation()
        }
        // JVM test uses a controlled frame source, so we can prove actual streamed text was
        // present before retreat and that its pending frame is cancelled when scope narrows.
        mockkStatic(Choreographer::class)
        val clock=mockk<Choreographer>()
        val frames=ArrayDeque<Choreographer.FrameCallback>()
        every { Choreographer.getInstance() } returns clock
        every { clock.postFrameCallback(any()) } answers { frames.addLast(firstArg()); Unit }
        every { clock.removeFrameCallback(any()) } answers { frames.remove(firstArg()); Unit }
        val vm=AnnotationDiscussionViewModel(repository,service,settings)
        try {
            vm.open(listOf(8),late); runCurrent()
            assertEquals(listOf("EARLY","EIGHT_UNREAD"),vm.uiState.value.replies.map { it.contentMarkdown })
            vm.respond(7,8,3); runCurrent()
            assertNotNull(vm.uiState.value.streaming)
            frames.removeFirst().doFrame(1L)
            runCurrent()
            assertEquals("LATE_STREAM", vm.uiState.value.streaming?.text)
            vm.open(listOf(8),early); runCurrent()
            assertTrue("old streaming frame removed",frames.isEmpty())
            assertEquals(listOf("EARLY"),vm.uiState.value.replies.map { it.contentMarkdown })
            assertNull(vm.uiState.value.streaming)
            assertEquals(2,vm.uiState.value.hiddenReplyCount)
            vm.open(listOf(8));runCurrent()
            assertEquals(stored,vm.uiState.value.replies)
            coVerify(exactly=0) { repository.deleteReply(any()) }
        } finally {
            vm.viewModelScope.cancel()
            runCurrent()
            unmockkStatic(Choreographer::class)
            Dispatchers.resetMain()
        }
    }

}
