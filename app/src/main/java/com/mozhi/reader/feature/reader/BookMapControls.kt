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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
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
import com.mozhi.reader.ai.knowledge.MapBatchPolicy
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
    val recent = active ?: work.filter { BookMapWorker.runTagTime(it.tags) != null }
        .maxByOrNull { BookMapWorker.runTagTime(it.tags) ?: Long.MIN_VALUE } ?: work.lastOrNull()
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
        WorkInfo.State.SUCCEEDED -> stringResource(R.string.story_map_finished_scope)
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
        start = { whole, last, end, revision, policy, bands ->
            BookMapWorker.start(context, book.id, whole, last, end, revision, routes, policy, bands)
        }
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
    val estimatedRequests: Long
)

internal fun estimateBookMapWork(
    target: List<ChapterEntity>,
    whole: Boolean,
    last: Int,
    end: Int,
    cachedCompleteChapters: Set<Int>,
    policy: MapBatchPolicy = MapBatchPolicy()
): BookMapEstimate {
    fun allowedChars(chapter: ChapterEntity): Int =
        if (!whole && chapter.chapterIndex == last) minOf(end, chapter.charCount) else chapter.charCount

    val cached = target.count { it.chapterIndex in cachedCompleteChapters }
    val pending = target.filterNot { it.chapterIndex in cachedCompleteChapters }
    val chars = pending.sumOf { allowedChars(it).toLong().coerceAtLeast(0L) }
    var i = 0
    var calls = 0L
    val limit = com.mozhi.reader.ai.knowledge.ChapterKnowledgeCodec.PART_CHARS
    while (i < target.size) {
        val until = policy.end(i, target.size) { allowedChars(target[it]) }
        val length = (i until until).firstOrNull { target[it].chapterIndex !in cachedCompleteChapters }
            ?.let { allowedChars(target[it]) } ?: 0
        if (length >= 4) {
            val parts = 1 + (length - 1) / limit
            calls += parts + KnowledgeGenerationPlan.mergeCalls(parts)
        }
        i = until
    }
    return BookMapEstimate(
        totalItems = target.size,
        cachedItems = cached,
        pendingItems = pending.size,
        pendingChars = chars,
        estimatedRequests = calls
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
    start: (Boolean, Int, Int, String, MapBatchPolicy, Boolean) -> Unit,
    modelName: String? = null
) {
    var open by rememberSaveable(book.id) { mutableStateOf(false) }
    var whole by rememberSaveable(book.id) { mutableStateOf(false) }
    var strict by rememberSaveable(book.id) { mutableStateOf(false) }
    var bands by rememberSaveable(book.id) { mutableStateOf(false) }
    var consent by remember(book.id) { mutableStateOf<BookMapConsent?>(null) }
    var sourceFailed by remember(book.id) { mutableStateOf(false) }
    var prepareAttempt by remember(book.id) { mutableStateOf(0) }
    LaunchedEffect(open, book.id, prepareAttempt) {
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
    Column(
        Modifier.fillMaxWidth().padding(horizontal = horizontalPadding, vertical = verticalPadding)
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.story_map_title),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall,
                color = palette?.onBackground ?: MaterialTheme.colorScheme.onSurface
            )
            TextButton(
                onClick = {
                    if (active) pause() else { whole = false; bands = false; consent = null; sourceFailed = false; open = true }
                },
                enabled = active || available,
                colors = ButtonDefaults.textButtonColors(contentColor = palette?.accent ?: MaterialTheme.colorScheme.primary),
                modifier = Modifier.defaultMinSize(minHeight = 44.dp)
            ) { Text(stringResource(if (active) R.string.story_map_action_pause else R.string.story_map_action_prepare)) }
        }
        Text(
            stringResource(R.string.story_map_shared_hint),
            style = MaterialTheme.typography.bodySmall,
            color = palette?.muted ?: MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(4.dp))
        Text(
            status,
            style = MaterialTheme.typography.bodySmall,
            color = palette?.muted ?: MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
    if (open) {
        val confirmed = consent
        val limit = confirmed?.readScope
        val selectedLast = confirmed?.chapters?.filter { whole || (limit != null && limit.allowsChapter(it.chapterIndex)) }
            ?.maxByOrNull { it.chapterIndex }
        val last = selectedLast?.chapterIndex ?: -1
        val end = if (whole) Int.MAX_VALUE else if (selectedLast != null && limit != null)
            minOf(selectedLast.charCount,if (last < limit.maxChapterIndex) Int.MAX_VALUE else limit.maxCharOffset)
        else 0
        val target = remember(confirmed, whole, last, end) {
            confirmed?.chapters.orEmpty().filter {
                it.chapterIndex <= last && (whole || it.chapterIndex != last || it.charCount == 0 || end > 0)
            }
        }
        val policy = confirmed?.policy?.let { if (strict) it.copy(chapters = 1) else it } ?: MapBatchPolicy()
        val estimate = remember(confirmed, target, whole, last, end, policy) { confirmed?.let {
            estimateBookMapWork(target, whole, last, end, it.cachedCompleteChapters, policy)
        } }
        val bandRoute = confirmed?.routes?.getOrNull(1)
        val modelLabel = confirmed?.routes?.firstOrNull()?.first ?: modelName?.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.book_companion_model_unassigned)
        AlertDialog(
            onDismissRequest = { open = false },
            title = { Text(stringResource(R.string.story_map_dialog_title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(stringResource(R.string.story_map_dialog_intro), style = MaterialTheme.typography.bodyMedium)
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
                    if (!whole && confirmed != null && target.isNotEmpty()) {
                        Text(stringResource(R.string.map_read_scope_position,last+1,end), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    MapOption(stringResource(R.string.map_isolate), strict) { strict = it }
                    Text(stringResource(if (strict || policy.capacity == 1) R.string.map_isolate_hint
                        else R.string.map_group_hint, policy.capacity, policy.chars), style = MaterialTheme.typography.bodySmall)
                    if (target.size >= 8) {
                        if (bandRoute != null) {
                            MapOption(stringResource(R.string.map_add_bands), bands) { bands = it }
                            if (bands) Text(stringResource(R.string.map_bands_hint, bandRoute.first),
                                style = MaterialTheme.typography.bodySmall)
                        } else Text(stringResource(R.string.map_band_unavailable), style = MaterialTheme.typography.bodySmall)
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
                            estimate.estimatedRequests,
                            modelLabel
                        )
                        else -> stringResource(R.string.story_map_dialog_checking)
                    }
                    Text(detailText, style = MaterialTheme.typography.bodySmall)
                    if (confirmed == null && sourceFailed) {
                        TextButton(onClick = { sourceFailed = false; prepareAttempt++ }) {
                            Text(stringResource(R.string.map_retry_check))
                        }
                    }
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
                    onClick = { confirmed?.let { start(whole, last, end, it.revision, policy, bands && bandRoute != null && target.size >= 8); open = false } },
                    enabled = confirmed != null && target.isNotEmpty() && available && !active
                ) { Text(stringResource(R.string.story_map_dialog_start)) }
            },
            dismissButton = {
                TextButton(onClick = { open = false }) { Text(stringResource(R.string.book_companion_cancel)) }
            }
        )
    }
}

@Composable
private fun MapOption(label: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().defaultMinSize(minHeight = 48.dp)
        .toggleable(checked, role = Role.Checkbox, onValueChange = change), verticalAlignment = Alignment.CenterVertically) {
        Checkbox(checked, onCheckedChange = null)
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
}
