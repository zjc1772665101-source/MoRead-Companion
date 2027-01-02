package com.mozhi.reader.feature.acp

import com.mozhi.reader.ai.acp.AcpSessionManager
import com.mozhi.reader.ai.acp.AcpSessionUiState
import com.mozhi.reader.core.acp.AcpPersistedState
import com.mozhi.reader.core.acp.AcpRepository
import com.mozhi.reader.core.acp.AcpTranscriptStore
import io.mockk.*
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class AcpChatViewModelTest {
    private val mainDispatcher = StandardTestDispatcher()

    @Before fun setUp() {
        Dispatchers.setMain(mainDispatcher)
    }

    @After fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test fun rapidEditAndClearPreventsStaleInitLoadAndOlderWritesFromResurrectingDraft() = runTest {
        val repo = mockk<AcpRepository>()
        every { repo.state } returns MutableStateFlow(AcpPersistedState())
        val manager = mockk<AcpSessionManager>()
        every { manager.state } returns MutableStateFlow(
            AcpSessionUiState(activeConnectionId = "c1", activeProfileId = "p1", draftScope = "p1:0:0")
        )
        val initGate = CompletableDeferred<Map<String, String>>()
        val firstWriteGate = CompletableDeferred<Unit>()
        val writes = mutableListOf<String>()
        val store = mockk<AcpTranscriptStore>()
        coEvery { store.loadAllDrafts() } coAnswers { initGate.await() }
        coEvery { store.saveDraft(any(), any(), any(), any()) } coAnswers {
            val text = secondArg<String>()
            if (text == "old-typing") firstWriteGate.await()
            writes += text
        }

        val vm = AcpChatViewModel(repo, manager, store)
        // User types then clears before init load completes and before first write finishes.
        vm.setDraft("p1:0:0", "s1", "old-typing")
        vm.setDraft("p1:0:0", "s1", "")
        // Stale draft load returns afterwards; must not resurrect.
        initGate.complete(mapOf("p1:0:0::s1" to "stale-disk-draft"))
        firstWriteGate.complete(Unit)
        advanceUntilIdle()

        assertEquals("", vm.draft("p1:0:0", "s1"))
        assertEquals(listOf(""), writes)
    }
}
