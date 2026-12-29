package com.mozhi.reader.feature.reader

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.mozhi.reader.ai.knowledge.*
import com.mozhi.reader.core.database.entity.BookCharacterGuideEntity
import com.mozhi.reader.core.database.entity.ChapterKnowledgeEntity
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

private const val ACTION_FAILED = "操作失败，请重试"

data class KnowledgeUiState(
    val bookId: Long = 0, val snapshot: KnowledgeSnapshot = KnowledgeSnapshot(), val loading: Boolean = true,
    val characters: BookCharactersSnapshot = BookCharactersSnapshot(),
    val tasks: Map<Int, KnowledgeTaskState> = emptyMap(), val characterTask: KnowledgeTaskState? = null,
    val pending: KnowledgeGenerationPlan? = null, val pendingCharacters: BookCharactersPlan? = null,
    val previewingChapter: Int? = null, val preparingCharacters: Boolean = false, val error: String? = null,
    val lookThumbnails: Map<String, String> = emptyMap()
)

internal data class KnowledgeLocation(val bookId: Long, val binding: Long, val chapter: Int, val offset: Int)

@HiltViewModel
class ReaderKnowledgeViewModel @Inject constructor(
    private val repository: ChapterKnowledgeRepository,
    private val characters: BookCharactersRepository,
    private val runner: KnowledgeGenerationRunner,
    private val personas: com.mozhi.reader.ai.persona.PersonaRepository
) : ViewModel() {
    private val mutable = MutableStateFlow(KnowledgeUiState())
    val state = mutable.asStateFlow()
    private var observation: Job? = null
    private var previewJob: Job? = null
    private var binding = 0L
    private val locations = Channel<KnowledgeLocation>(Channel.BUFFERED)
    internal val locateEvents = locations.receiveAsFlow()
    internal fun acceptsLocation(event: KnowledgeLocation) = event.bookId == mutable.value.bookId && event.binding == binding

    fun bind(bookId: Long) {
        val generation = ++binding
        previewJob?.cancel()
        previewJob = null
        if (mutable.value.bookId != bookId) {
            mutable.value = KnowledgeUiState(bookId)
        } else {
            // A changed source or a reopened sheet must not carry a stale consent dialog.
            update(bookId) { it.copy(pending = null, pendingCharacters = null, previewingChapter = null, preparingCharacters = false, error = null) }
        }
        // Refresh in place. Clearing a visible snapshot collapses lazy items and loses scroll anchors.
        observation?.cancel()
        observation = viewModelScope.launch {
            try {
                combine(repository.observe(bookId), characters.observe(bookId), runner.states) { outline, people, tasks ->
                    Triple(outline, people, tasks.filterKeys { it.bookId == bookId })
                }.collect { (outline, people, tasks) -> if (binding == generation) update(bookId) {
                    it.copy(snapshot = outline, characters = people, loading = false,
                        tasks = tasks.filterKeys { it.chapterIndex != null }.mapKeys { it.key.chapterIndex!! },
                        characterTask = tasks[KnowledgeTaskKey(bookId)])
                } }
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { if (binding == generation) update(bookId) { it.copy(loading = false, error = error.message ?: "无法读取书籍资料") } }
        }
    }

    suspend fun visibleRecap() = repository.visibleRecap(mutable.value.bookId)

    suspend fun saveOutline(chapterIndex: Int, outline: String) {
        repository.saveManualOutline(mutable.value.bookId, chapterIndex, outline)
    }

    fun preview(chapterIndex: Int) {
        if (mutable.value.tasks[chapterIndex]?.active == true) return
        prepare(chapterIndex) { book, generation ->
            val plan = repository.preview(book, chapterIndex)
            if (binding == generation) update(book) { it.copy(pending = plan) }
        }
    }

    fun previewIsolated(chapterIndex: Int) {
        if (mutable.value.tasks[chapterIndex]?.active == true) return
        prepare(chapterIndex) { book, generation ->
            val plan = repository.previewIsolated(book,chapterIndex)
            if (binding == generation) update(book) { it.copy(pending = plan) }
        }
    }

    fun previewCharacters(progressBounded: Boolean, quick: Boolean = false) {
        if (mutable.value.characterTask?.active == true) return
        prepare(null) { book, generation ->
            val plan = characters.preview(book, progressBounded, quick)
            if (binding == generation) update(book) { it.copy(pendingCharacters = plan) }
        }
    }

    private fun prepare(chapterIndex: Int?, block: suspend (Long,Long) -> Unit) {
        if (previewJob?.isActive == true) return
        val book = mutable.value.bookId
        val generation = binding
        update(book) { it.copy(previewingChapter = chapterIndex, preparingCharacters = chapterIndex == null,
            pending = null, pendingCharacters = null, error = null) }
        previewJob = viewModelScope.launch {
            try { block(book,generation) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { if (binding == generation) update(book) { it.copy(error = error.message ?: "无法准备生成") } }
            finally { if (binding == generation) update(book) { it.copy(previewingChapter = null, preparingCharacters = false) } }
        }
    }

    /** 只看任务进度、不读书籍资料：阅读页的进度球用它，开销与目录弹层是否打开无关。 */
    fun characterTask(bookId: Long): kotlinx.coroutines.flow.Flow<KnowledgeTaskState?> =
        runner.states.map { it[KnowledgeTaskKey(bookId)] }.distinctUntilChanged()

    fun dismissPreview() { mutable.update { it.copy(pending = null, pendingCharacters = null) } }
    fun generate() { mutable.value.pending?.let(runner::generate); dismissPreview() }
    fun generateCharacters() { mutable.value.pendingCharacters?.let(runner::generateCharacters); dismissPreview() }
    fun cancel(chapterIndex: Int) { runner.stop(mutable.value.bookId, chapterIndex) }
    fun cancelCharacters() { runner.stop(mutable.value.bookId) }

    fun delete(chapterIndex: Int) = localAction { book -> repository.delete(book, chapterIndex) }
    fun deleteCharacters() = localAction { book -> characters.delete(book) }
    fun saveCharacter(originalIdentity: String?, name: String, description: String) = localAction { book ->
        characters.saveCharacter(book, originalIdentity, name, description)
    }
    fun saveCharacterCard(card: ExtractedCharacterCard) = localAction { book ->
        val generation = binding
        personas.save(com.mozhi.reader.core.database.entity.PersonaEntity(
            name = card.name, personality = card.description, subtitle = "从书中提取的角色", isRoleplay = true,
            createdAt = System.currentTimeMillis()
        ))
        if (generation == binding) update(book) { it.copy(error = "已保存为伴读角色，可在伴读页继续编辑") }
    }
    fun locate(entry: ChapterKnowledgeEntity, fact: KnowledgeFact) = locateSource(entry.bookId) { repository.locate(entry,fact) }
    fun locateCharacter(entry: BookCharacterGuideEntity, evidence: CharacterEvidence) = locateSource(entry.bookId) { characters.locate(entry,evidence) }
    fun locateAnchor(entry: BookCharacterGuideEntity, anchor: SourceAnchor) = locateSource(entry.bookId) { characters.locate(entry,anchor) }

    private fun locateSource(book: Long, read: suspend () -> Pair<Int,Int>) {
        if (book != mutable.value.bookId) return
        val generation = binding
        update(book) { it.copy(error = null) }
        viewModelScope.launch {
            try {
                val (chapter,offset) = read()
                val event = KnowledgeLocation(book,generation,chapter,offset)
                if (acceptsLocation(event)) locations.send(event)
            } catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) {
                if (binding == generation) update(book) { it.copy(error = error.message ?: ACTION_FAILED) }
            }
        }
    }

    private fun localAction(block: suspend (Long) -> Unit) {
        val book = mutable.value.bookId
        val generation = binding
        update(book) { it.copy(error = null) }
        viewModelScope.launch {
            try { block(book) }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (error: Exception) { if (binding == generation) update(book) { it.copy(error = error.message ?: ACTION_FAILED) } }
        }
    }

    private fun update(bookId: Long, transform: (KnowledgeUiState) -> KnowledgeUiState) {
        mutable.update { if (it.bookId == bookId) transform(it) else it }
    }
}
