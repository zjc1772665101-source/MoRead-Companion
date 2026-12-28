package com.mozhi.reader.feature.settings

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mozhi.reader.ai.embedding.EmbeddingProgressTracker
import com.mozhi.reader.ai.knowledge.BookStoryCoverage
import com.mozhi.reader.ai.knowledge.ChapterKnowledgeRepository
import com.mozhi.reader.core.database.MoReadDatabase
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
    knowledge: ChapterKnowledgeRepository,
    private val embeddingTracker: EmbeddingProgressTracker,
    database: MoReadDatabase
) : ViewModel() {
    private val bookId = saved.requireBookId()
    private val jobs = database.proactiveAnnotationJobDao()
    val message = MutableStateFlow("")
    val working = MutableStateFlow(false)
    val book = library.observeBook(bookId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val chapters = library.observeChapters(bookId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())
    val coverage = knowledge.observeCoverage(bookId).map<BookStoryCoverage, BookStoryCoverage?> { it }.catch { error ->
        if (error is CancellationException) throw error
        message.value = "正文或前情资料无法核对，请重新打开本书。"
        emit(null)
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val embedding = embeddingTracker.observeBook(bookId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)
    val latestJob = jobs.observeLatest(bookId).stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    private fun action(failure: String, block: suspend () -> Unit) {
        if (working.value) return
        working.value = true
        viewModelScope.launch {
            try {
                message.value = ""
                block()
            } catch (cancelled: CancellationException) { throw cancelled }
              catch (_: Exception) { message.value = failure }
            finally { working.value = false }
        }
    }
    fun setEmbedding(enabled: Boolean) = action("语义搜索设置未能保存。") {
        if (enabled) embeddingTracker.enable(bookId) else embeddingTracker.disable(bookId)
    }
    fun retryEmbedding() = action("语义搜索未能继续。") {
        if (library.getBook(bookId)?.removedAt != 0L) error("书籍已移除")
        embeddingTracker.retry(bookId)
    }
    fun rebuildEmbedding() = action("语义搜索未能重建。") { embeddingTracker.rebuild(bookId) }
    fun retryAnnotations() = action("无法恢复段评任务。") {
        val n = jobs.allowRetry(bookId)
        message.value = if (n > 0) "失败段评已允许重试，返回阅读后继续。现有段评不会重复生成。" else "没有可重新尝试的失败段评。"
    }
}
