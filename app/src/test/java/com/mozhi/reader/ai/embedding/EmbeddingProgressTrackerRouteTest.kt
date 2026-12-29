package com.mozhi.reader.ai.embedding

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.mozhi.reader.core.database.dao.AiProviderDao
import com.mozhi.reader.core.database.entity.*
import com.mozhi.reader.core.datastore.BookEmbeddingSettingsStore
import com.mozhi.reader.core.library.LibraryRepository
import com.mozhi.reader.core.vector.VectorQueries
import io.objectbox.BoxStore
import io.mockk.*
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(application = Application::class, sdk = [35])
class EmbeddingProgressTrackerRouteTest {
    private val book = BookEntity(id = 1, title = "Fixture", author = "", coverPath = null, epubPath = "",
        sourceType = BookSourceType.TXT, importedAt = 1, totalChapters = 1,
        textVersion = LibraryRepository.CURRENT_TEXT_VERSION)
    private val provider = AiProviderEntity(id = 2, name = "Fixture", baseUrl = "https://example.invalid",
        apiKeyAlias = "", type = AiProviderType.CHAT, adapter = AiProviderAdapter.CUSTOM,
        apiFormat = "OPENAI", createdAt = 1)
    private val model = AiModelEntity(id = 3, providerId = 2, modelName = "synthetic-vector",
        type = AiModelType.EMBEDDING, createdAt = 1)
    private val providers = MutableStateFlow(listOf(provider))
    private val models = MutableStateFlow(listOf(model))
    private val store = mockk<BookEmbeddingSettingsStore>(relaxed = true)
    private val scheduler = mockk<BookEmbeddingScheduler>(relaxed = true)
    private val vectorAccesses = AtomicInteger()
    private fun tracker(box: BoxStore? = null): EmbeddingProgressTracker {
        val dao = mockk<AiProviderDao>()
        every { dao.observeAssignments() } returns flowOf(listOf(ModelAssignmentEntity(ModelRole.EMBEDDING, model.id)))
        every { dao.observeModels() } returns models
        every { dao.observeProviders() } returns providers
        every { store.enabledBookIds } returns MutableStateFlow(setOf(book.id))
        val library = mockk<LibraryRepository>()
        every { library.observeBook(book.id) } returns flowOf(book)
        every { library.observeBooks() } returns flowOf(listOf(book))
        every { library.observeChapters(book.id) } returns flowOf(emptyList())
        coEvery { library.getBook(book.id) } returns book
        coEvery { library.getBooks() } returns listOf(book)
        return EmbeddingProgressTracker(library, dao, dagger.Lazy {
            vectorAccesses.incrementAndGet()
            box ?: error("No real vector storage in this fixture")
        }, scheduler, store, ApplicationProvider.getApplicationContext())
    }

    @Test fun onlyChangingTheProviderUpdatesBothOpenStatusScreens() = runBlocking {
        val tracker = tracker()
        val collect = CoroutineScope(coroutineContext + SupervisorJob())
        try {
            val single = tracker.observeBook(book.id).stateIn(collect, SharingStarted.Eagerly, null)
            val all = tracker.observeLibrary().stateIn(collect, SharingStarted.Eagerly, null)
            suspend fun expect(name: String?) = withTimeout(12_000) {
                assertEquals(name, single.filterNotNull().first { it.modelName == name }.modelName)
                assertEquals(name, all.filterNotNull().first { it.modelName == name }.modelName)
            }
            expect(model.modelName)
            providers.value = listOf(provider.copy(apiFormat = "CLAUDE"))
            assertNull(tracker.observeBook(book.id).first().modelName)
            expect(null)
            assertEquals(EmbeddingIndexStage.NOT_CONFIGURED, single.value?.stage)
            assertEquals(EmbeddingIndexStage.NOT_CONFIGURED, all.value?.stage)
            providers.value = listOf(provider)
            expect(model.modelName)
            models.value = listOf(model.copy(type = AiModelType.CHAT))
            expect(null)
            verify(exactly = 0) { scheduler.enqueueForBook(any(), any()) }
        } finally { collect.cancel() }
    }

    @Test fun staleConfirmationCannotClearCachesOrEnqueueAnUnsupportedRoute() = runBlocking {
        val box = mockk<BoxStore>()
        val retained = mutableSetOf(book.id)
        val tracker = tracker(box)
        providers.value = listOf(provider.copy(apiFormat = "CLAUDE"))
        mockkStatic(VectorQueries::class)
        try {
            every { VectorQueries.removeChunksForBook(box, book.id) } answers { retained.remove(book.id); Unit }
            val single = runCatching { tracker.rebuild(book.id) }
            val enable = runCatching { tracker.enable(book.id) }
            tracker.retry(book.id)
            tracker.rebuildAll()
            tracker.retryAll()
            assertEquals("Invalid routes must preserve the existing index", setOf(book.id), retained)
            assertEquals(0, vectorAccesses.get())
            assertTrue(single.isFailure)
            assertTrue(enable.isFailure)
            verify(exactly = 0) { scheduler.enqueueForBook(any(), any()) }
            coVerify(exactly = 0) { store.setEnabled(any(), any()) }
        } finally { unmockkStatic(VectorQueries::class) }
    }
}
