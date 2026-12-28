package com.mozhi.reader.feature.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mozhi.reader.R
import com.mozhi.reader.ai.companion.ProactiveAnnotationScheduler
import com.mozhi.reader.ai.embedding.EmbeddingProgressTracker
import com.mozhi.reader.ai.knowledge.BookStoryCoverage
import com.mozhi.reader.ai.knowledge.ChapterKnowledgeRepository
import com.mozhi.reader.core.database.MoReadDatabase
import com.mozhi.reader.core.i18n.UiText
import com.mozhi.reader.core.library.LibraryRepository
import com.mozhi.reader.ui.requireBookId
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/** Single book's control center. Existing Room/DataStore/WorkManager remain authoritative. */
@HiltViewModel
class BookCompanionViewModel @Inject constructor(
    saved: SavedStateHandle,
    private val library: LibraryRepository,
    private val knowledge: ChapterKnowledgeRepository,
    private val embeddingTracker: EmbeddingProgressTracker,
    private val annotationScheduler: ProactiveAnnotationScheduler,
    database: MoReadDatabase
) : ViewModel() {
    private val bookId = saved.requireBookId()
    private val jobs = database.proactiveAnnotationJobDao()
    val message = MutableStateFlow<UiText?>(null)
    val working = MutableStateFlow(false)
    val book = library.observeBook(bookId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val chapters = library.observeChapters(bookId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val coverage = knowledge.observeCoverage(bookId).map<BookStoryCoverage, BookStoryCoverage?> { it }.catch { error ->
        if (error is CancellationException) throw error
        message.value = UiText.of(R.string.book_companion_err_coverage)
        emit(null)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val embedding = embeddingTracker.observeBook(bookId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val latestJob = jobs.observeLatest(bookId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val retryableFailedCount = jobs.observeRetryableFailedCount(bookId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), 0)

    private fun action(failureRes: Int, block: suspend () -> Unit) {
        if (working.value) return
        working.value = true
        viewModelScope.launch {
            try {
                message.value = null
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                message.value = UiText.of(failureRes)
            } finally {
                working.value = false
            }
        }
    }

    suspend fun visibleRecap() = knowledge.visibleRecap(bookId)

    fun setEmbedding(enabled: Boolean) = action(R.string.book_companion_err_embedding_save) {
        if (enabled) embeddingTracker.enable(bookId) else embeddingTracker.disable(bookId)
    }

    fun retryEmbedding() = action(R.string.book_companion_err_embedding_retry) {
        if (library.getBook(bookId)?.removedAt != 0L) error("book_removed")
        embeddingTracker.retry(bookId)
    }

    fun rebuildEmbedding() = action(R.string.book_companion_err_embedding_rebuild) {
        embeddingTracker.rebuild(bookId)
    }

    fun retryAnnotations() = action(R.string.book_companion_err_retry_annotations) {
        val count = jobs.allowRetry(bookId)
        if (count > 0) {
            annotationScheduler.resumeBook(bookId)
            message.value = UiText.of(R.string.book_companion_msg_retry_annotations_done, count)
        } else {
            message.value = UiText.of(R.string.book_companion_msg_retry_annotations_none)
        }
    }
}
