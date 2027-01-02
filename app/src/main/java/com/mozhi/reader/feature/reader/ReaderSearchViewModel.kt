package com.mozhi.reader.feature.reader

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mozhi.reader.core.datastore.ChineseConversionMode
import com.mozhi.reader.core.library.BookLayoutStore
import com.mozhi.reader.core.library.LibraryRepository
import com.mozhi.reader.core.text.ChineseTextConverter
import com.mozhi.reader.feature.reader.engine.ChineseChapterPresenter
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

data class ReaderSearchUiState(
    val query: String = "",
    val isSearching: Boolean = false,
    val hits: List<BookSearchHit> = emptyList(),
    /** 已完成一轮完整扫描（区分「没搜到」与「还没搜」）。 */
    val completed: Boolean = false,
    val incomplete: Boolean = false,
    val limited: Boolean = false
)

internal typealias ReaderSearchScan = suspend (
    bookId: Long,
    mode: ChineseConversionMode,
    query: String,
    publish: (List<BookSearchHit>) -> Boolean
) -> Int // number of unreadable chapters

private class ReaderSearchIdentity(
    val bookId: Long,
    val mode: ChineseConversionMode,
    val query: String
)

/** 书内关键词搜索：逐章扫描、边扫边出结果；新查询取消旧任务。 */
@HiltViewModel
class ReaderSearchViewModel internal constructor(
    private val scanBookFull: suspend (
        bookId: Long,
        mode: ChineseConversionMode,
        query: String,
        publish: (List<BookSearchHit>) -> Boolean,
        onTruncated: () -> Unit
    ) -> Int
) : ViewModel() {

    @Inject
    constructor(
        libraryRepository: LibraryRepository,
        layoutStore: BookLayoutStore,
        chapterPresenter: ChineseChapterPresenter,
        chineseTextConverter: ChineseTextConverter
    ) : this(
        scanBookFull = { bookId, mode, query, publish, onTruncated ->
            val chapters = libraryRepository.getChapters(bookId)
            var unreadable = 0
            for (chapter in chapters) {
                val raw = searchChapterOrNull {
                    libraryRepository.readChapterText(bookId, chapter)
                }
                // The display reader returns an empty placeholder for missing ranges.
                // Keep its cache and large-chapter support, but never count a placeholder as searched.
                if (raw == null || raw.length != chapter.charCount) {
                    unreadable++
                    continue
                }
                val layout = readSearchLayout(mode) {
                    layoutStore.readChapter(bookId, chapter.chapterIndex)
                }
                val result = withContext(Dispatchers.Default) {
                    val body = chapterPresenter.present(
                        body = raw,
                        layout = layout,
                        images = emptyList(),
                        mode = mode
                    ).body
                    searchChapterTextBounded(
                        chapterIndex = chapter.chapterIndex,
                        chapterTitle = chineseTextConverter.convert(chapter.title, mode),
                        body = body,
                        query = query
                    )
                }
                if (result.truncated) onTruncated()
                if (result.hits.isNotEmpty() && !publish(result.hits)) break
            }
            unreadable
        }
    )

    internal constructor(scanBook: ReaderSearchScan) : this(
        scanBookFull = { bookId, mode, query, publish, _ -> scanBook(bookId, mode, query, publish) }
    )

    private val _uiState = MutableStateFlow(ReaderSearchUiState())
    val uiState = _uiState.asStateFlow()

    private var bookId: Long = -1
    private var mode = ChineseConversionMode.OFF
    private var searchJob: Job? = null
    private var activeScan: ReaderSearchIdentity? = null

    fun bind(bookId: Long, mode: ChineseConversionMode) {
        if (this.bookId == bookId && this.mode == mode) return
        searchJob?.cancel()
        activeScan = null
        this.bookId = bookId
        this.mode = mode
        _uiState.value = ReaderSearchUiState()
    }

    fun search(query: String) {
        searchJob?.cancel()
        val clean = query.trim()
        activeScan = null
        _uiState.value = ReaderSearchUiState(query = query)
        if (clean.length < MIN_QUERY_CHARS || bookId <= 0) return
        val identity = ReaderSearchIdentity(bookId, mode, clean)
        activeScan = identity
        _uiState.value = _uiState.value.copy(isSearching = true)
        searchJob = viewModelScope.launch {
            val incomplete = try {
                scanBookFull(
                    identity.bookId,
                    identity.mode,
                    identity.query,
                    { hits ->
                        if (activeScan !== identity) {
                            false
                        } else {
                            val current = _uiState.value
                            val batch = hits.take(MAX_TOTAL_HITS - current.hits.size)
                            val reachedGlobalCap = current.hits.size + batch.size >= MAX_TOTAL_HITS
                            _uiState.value = current.copy(
                                hits = current.hits + batch,
                                limited = current.limited || reachedGlobalCap
                            )
                            !reachedGlobalCap
                        }
                    },
                    {
                        if (activeScan === identity) {
                            _uiState.value = _uiState.value.copy(limited = true)
                        }
                    }
                ) > 0
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                true
            }
            if (activeScan === identity) {
                _uiState.value = _uiState.value.copy(isSearching = false, completed = true, incomplete = incomplete)
            }
        }
    }

    fun clear() {
        searchJob?.cancel()
        activeScan = null
        _uiState.value = ReaderSearchUiState()
    }

    private companion object {
        const val MIN_QUERY_CHARS = 1
        const val MAX_TOTAL_HITS = 300
    }
}

// Search consumes only the presented body, which is identical to canonical text in OFF mode.
internal suspend fun <T> readSearchLayout(mode: ChineseConversionMode, load: suspend () -> T?): T? =
    if (mode == ChineseConversionMode.OFF) null else load()

internal suspend fun <T> searchChapterOrNull(block: suspend () -> T): T? = try {
    block()
} catch (cancelled: CancellationException) {
    throw cancelled
} catch (_: Exception) {
    null
}
