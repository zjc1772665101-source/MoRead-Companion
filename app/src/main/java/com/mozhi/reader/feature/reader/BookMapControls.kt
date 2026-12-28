package com.mozhi.reader.feature.reader

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.mozhi.reader.R
import com.mozhi.reader.ai.knowledge.BookMapConsent
import com.mozhi.reader.ai.knowledge.BookMapWorker
import com.mozhi.reader.ai.knowledge.BookStoryCoverage
import com.mozhi.reader.ai.knowledge.KnowledgeGenerationPlan
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.ChapterEntity
import kotlinx.coroutines.CancellationException

@Composable
internal fun BookMapControls(
    book: BookEntity?,
    chapters: List<ChapterEntity>,
    palette: ReaderPalette? = null,
    coverage: BookStoryCoverage? = null,
    modelConfigured: Boolean = true,
    modelName: String? = null,
    loadRecap: (suspend () -> com.mozhi.reader.ai.knowledge.KnowledgeSnapshot)? = null
) {
    if (book == null || chapters.isEmpty()) return
    val context = LocalContext.current.applicationContext
    // The sheet can be previewed without a WorkManager (e.g. visual tests).
    val manager = remember(context) { runCatching { WorkManager.getInstance(context) }.getOrNull() }
    val flow = remember(manager, book.id) { manager?.getWorkInfosForUniqueWorkFlow(BookMapWorker.name(book.id)) }
    val work = flow?.collectAsStateWithLifecycle(emptyList())?.value.orEmpty()
    val active = work.firstOrNull { !it.state.isFinished }
    val recent = active ?: work.lastOrNull()
    val data = recent?.let { if (it.state.isFinished) it.outputData else it.progress }
    val count = data?.getInt("n", 0) ?: 0
    val total = data?.getInt("total", 0) ?: 0
    val durable = coverage?.let { c ->
        buildString {
            append(stringResource(R.string.story_map_coverage_complete, c.complete, c.total))
            if (c.partial > 0) append(stringResource(R.string.story_map_coverage_partial, c.partial))
            if (c.stale > 0) append(stringResource(R.string.story_map_coverage_stale, c.stale))
            append('\n')
            append(stringResource(R.string.story_map_coverage_unlocked, c.availableAtCursor))
        }
    } ?: stringResource(R.string.story_map_checking)
    val failure = if (recent?.state == WorkInfo.State.FAILED) data?.getString("reason").orEmpty() else ""
    val runtime = when (recent?.state) {
        WorkInfo.State.RUNNING -> stringResource(R.string.story_map_running, count, total.takeIf { it > 0 }?.toString() ?: "…")
        WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> stringResource(R.string.story_map_queued)
        WorkInfo.State.FAILED -> if (failure.isBlank()) stringResource(R.string.story_map_failed_generic) else null
        WorkInfo.State.CANCELLED -> stringResource(R.string.story_map_paused)
        else -> null
    }
    val status = listOfNotNull(
        durable,
        runtime,
        if (data != null && data.getInt("calls", 0) > 0) {
            fun value(key: String) = data.getLong(key, -1).takeIf { it >= 0 }?.toString() ?: "—"
            val reused = data.getInt("reused", 0)
            val elapsed = data.getLong("elapsed", 0)
            val speed = (count - reused) * 60000.0 / elapsed.coerceAtLeast(1)
            listOfNotNull(
                stringResource(R.string.map_usage, reused, data.getInt("calls", 0), data.getInt("retries", 0)),
                stringResource(R.string.map_tokens, value("input"), value("output"), value("thought")),
                if (data.getBoolean("missing", false)) stringResource(R.string.map_partial_usage) else null,
                if (active != null && total > count && speed > 0 && elapsed >= 1000)
                    stringResource(R.string.map_speed, speed, kotlin.math.ceil((total-count)/speed).toInt()) else null
            ).joinToString("\n")
        } else null,
        if (data?.getBoolean("edit", false) == true) stringResource(R.string.map_partial_edit) else null,
        failure.takeIf { it.isNotBlank() },
        if (!modelConfigured) stringResource(R.string.story_map_no_model) else null
    ).joinToString("\n")
    var routes by remember(book.id) { mutableStateOf(emptyList<String>()) }
    BookMapPanel(
        book = book,
        chapters = chapters,
        palette = palette,
        status = status,
        active = active != null,
        available = manager != null && modelConfigured,
        failure = failure,
        modelName = modelName,
        pause = { manager?.cancelUniqueWork(BookMapWorker.name(book.id)); Unit },
        prepare = { BookMapWorker.preview(context, book.id).also { consent -> routes = consent.routes.map { it.second } } },
        start = { whole, last, end, revision -> BookMapWorker.start(context, book.id, whole, last, end, revision, routes) }
    )
    if (loadRecap != null) {
        val horizontalPadding = if (palette == null) 16.dp else 20.dp
        RecapExportButton(
            book = book,
            chapters = chapters,
            label = R.string.recap_view,
            load = loadRecap,
            color = palette?.accent ?: MaterialTheme.colorScheme.primary,
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = horizontalPadding, vertical = 4.dp)
        )
    }
}

internal data class BookMapEstimate(
    val totalItems: Int,
    val cachedItems: Int,
    val pendingItems: Int,
    val pendingChars: Long,
    val maxRequests: Long
)

internal fun estimateBookMapWork(
    target: List<ChapterEntity>,
    whole: Boolean,
    last: Int,
    end: Int,
    cachedCompleteChapters: Set<Int>
): BookMapEstimate {
    fun allowedChars(chapter: ChapterEntity): Int =
        if (!whole && chapter.chapterIndex == last) minOf(end, chapter.charCount) else chapter.charCount

    val cached = target.count { it.chapterIndex in cachedCompleteChapters }
    val pending = target.filterNot { it.chapterIndex in cachedCompleteChapters }
    val chars = pending.sumOf { allowedChars(it).toLong().coerceAtLeast(0L) }
    // A part stops at a sentence boundary in its latter half. This is a deliberately
    // conservative upper estimate for uncached chapters and includes the two-attempt budget.
    val chapterCalls = pending.sumOf { ch ->
        val length = allowedChars(ch).toLong().coerceAtLeast(0L)
        val limit = com.mozhi.reader.ai.knowledge.ChapterKnowledgeCodec.PART_CHARS
        val parts = if (length < 4) 0 else 1 + ((length - limit).coerceAtLeast(0) + limit / 2 - 1).div(limit / 2).toInt()
        2L * (parts + KnowledgeGenerationPlan.mergeCalls(parts))
    }
    val bandCalls = generateSequence(8L) { it * 8 }
        .takeWhile { it <= 32768L }
        .sumOf { width -> 2L * (target.size / width) }
    return BookMapEstimate(
        totalItems = target.size,
        cachedItems = cached,
        pendingItems = pending.size,
        pendingChars = chars,
        maxRequests = chapterCalls + bandCalls
    )
}

@Composable
internal fun BookMapPanel(
    book: BookEntity,
    chapters: List<ChapterEntity>,
    palette: ReaderPalette?,
    status: String,
    active: Boolean,
    available: Boolean,
    failure: String,
    pause: () -> Unit,
    prepare: suspend () -> BookMapConsent,
    start: (Boolean, Int, Int, String) -> Unit,
    modelName: String? = null
) {
    var open by rememberSaveable(book.id) { mutableStateOf(false) }
    var whole by rememberSaveable(book.id) { mutableStateOf(false) }
    var consent by remember(book.id) { mutableStateOf<BookMapConsent?>(null) }
    var sourceFailed by remember(book.id) { mutableStateOf(false) }
    LaunchedEffect(open, book.id) {
        consent = null
        sourceFailed = false
        if (open) try {
            consent = prepare()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            sourceFailed = true
        }
    }
    val horizontalPadding = if (palette == null) 16.dp else 20.dp
    val verticalPadding = if (palette == null) 13.dp else 4.dp
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = horizontalPadding, vertical = verticalPadding),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(R.string.story_map_title),
                style = MaterialTheme.typography.titleSmall,
                color = palette?.onBackground ?: MaterialTheme.colorScheme.onSurface
            )
            Text(
                status,
                style = MaterialTheme.typography.bodySmall,
                color = palette?.muted ?: MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        if (!active) {
            TextButton(
                onClick = { whole = false; consent = null; sourceFailed = false; open = true },
                enabled = available,
                modifier = Modifier.defaultMinSize(minHeight = 44.dp)
            ) {
                Text(
                    stringResource(R.string.story_map_action_prepare),
                    color = palette?.accent ?: MaterialTheme.colorScheme.primary
                )
            }
        } else {
            TextButton(
                onClick = pause,
                modifier = Modifier.defaultMinSize(minHeight = 44.dp)
            ) {
                Text(
                    stringResource(R.string.story_map_action_pause),
                    color = palette?.accent ?: MaterialTheme.colorScheme.primary
                )
            }
        }
    }
    if (open) {
        val confirmed = consent
        val chosen = confirmed?.book
        val last = if (whole) confirmed?.chapters?.maxOfOrNull { it.chapterIndex } ?: -1 else chosen?.maxReachedChapterIndex ?: -1
        val end = if (whole) Int.MAX_VALUE else chosen?.maxReachedCharOffset ?: 0
        val target = confirmed?.chapters.orEmpty().filter {
            it.chapterIndex <= last && (whole || it.chapterIndex != last || it.charCount == 0 || end > 0)
        }
        val estimate = confirmed?.let {
            estimateBookMapWork(target, whole, last, end, it.cachedCompleteChapters)
        }
        val modelLabel = confirmed?.routes?.firstOrNull()?.first ?: modelName?.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.book_companion_model_unassigned)
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(stringResource(R.string.story_map_dialog_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.story_map_dialog_intro), style = MaterialTheme.typography.bodyMedium)
                    confirmed?.routes?.getOrNull(1)?.let {
                        Text(stringResource(R.string.ai_task_band) + " · " + it.first, style = MaterialTheme.typography.bodySmall)
                    }
                    Spacer(Modifier.height(8.dp))
                    listOf(
                        false to stringResource(R.string.story_map_scope_read),
                        true to stringResource(R.string.story_map_scope_whole)
                    ).forEach { (option, label) ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 44.dp)
                                .selectable(selected = whole == option, role = Role.RadioButton, onClick = { whole = option })
                                .padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            RadioButton(selected = whole == option, onClick = null)
                            Spacer(Modifier.width(8.dp))
                            Text(label)
                        }
                    }
                    Spacer(Modifier.height(8.dp))
                    val detailText = when {
                        confirmed == null && sourceFailed -> stringResource(R.string.story_map_dialog_source_error)
                        confirmed == null -> stringResource(R.string.story_map_dialog_checking)
                        target.isEmpty() && !whole -> stringResource(R.string.story_map_dialog_no_read_text)
                        estimate != null && estimate.pendingItems == 0 ->
                            stringResource(R.string.story_map_dialog_all_cached, estimate.totalItems, modelLabel)
                        estimate != null -> stringResource(
                            R.string.story_map_dialog_estimate,
                            estimate.totalItems,
                            estimate.cachedItems,
                            estimate.pendingItems,
                            estimate.pendingChars,
                            estimate.maxRequests,
                            modelLabel
                        )
                        else -> stringResource(R.string.story_map_dialog_checking)
                    }
                    Text(detailText, style = MaterialTheme.typography.bodySmall)
                    if (whole) {
                        Spacer(Modifier.height(6.dp))
                        Text(stringResource(R.string.story_map_dialog_whole_warning), style = MaterialTheme.typography.bodySmall)
                    }
                    if (failure.isNotEmpty()) {
                        Spacer(Modifier.height(6.dp))
                        Text(failure, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = { confirmed?.let { start(whole, last, end, it.revision); open = false } },
                    enabled = confirmed != null && target.isNotEmpty() && available
                ) { Text(stringResource(R.string.story_map_dialog_start)) }
            },
            dismissButton = {
                TextButton(onClick = { open = false }) { Text(stringResource(R.string.book_companion_cancel)) }
            }
        )
    }
}
