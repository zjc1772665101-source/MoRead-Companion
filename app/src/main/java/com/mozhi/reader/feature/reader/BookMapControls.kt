package com.mozhi.reader.feature.reader

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AlertDialogDefaults
import androidx.compose.material3.AssistChip
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.mozhi.reader.R
import com.mozhi.reader.ai.knowledge.BookMapConsent
import com.mozhi.reader.ai.knowledge.BookMapEntryPoint
import com.mozhi.reader.ai.knowledge.BookMapSelection
import com.mozhi.reader.ai.knowledge.BookMapWorker
import com.mozhi.reader.ai.knowledge.MapBookChoices
import com.mozhi.reader.ai.knowledge.MapBatchPolicy
import com.mozhi.reader.ai.knowledge.BookStoryCoverage
import com.mozhi.reader.ai.knowledge.KnowledgeGenerationPlan
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.ChapterEntity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

@Composable
internal fun BookMapControls(
    book: BookEntity?,
    chapters: List<ChapterEntity>,
    palette: ReaderPalette? = null,
    coverage: BookStoryCoverage? = null,
    modelConfigured: Boolean = true,
    modelName: String? = null,
    loadRecap: (suspend () -> com.mozhi.reader.ai.knowledge.KnowledgeSnapshot)? = null,
    onOrganizeToc: (() -> Unit)? = null,
    showExport: Boolean = true,
    onLocateChapter: ((Int) -> Unit)? = null,
    mapSettingsSummary: String? = null,
    onOpenMapSettings: (() -> Unit)? = null
) {
    if (book == null || chapters.isEmpty()) return
    val context = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val localFailure = stringResource(R.string.map_action_failed)
    var submissionError by remember(book.id) { mutableStateOf<String?>(null) }
    var submitting by remember(book.id) { mutableStateOf(false) }
    // The sheet can be previewed without a WorkManager (e.g. visual tests).
    val manager = remember(context) { runCatching { WorkManager.getInstance(context) }.getOrNull() }
    val flow = remember(manager, book.id) { manager?.getWorkInfosForUniqueWorkFlow(BookMapWorker.name(book.id)) }
    val work = flow?.collectAsStateWithLifecycle(emptyList())?.value.orEmpty()
    val localCoverage = remember(context,book.id,coverage == null) {
        if (coverage != null) null else runCatching {
            dagger.hilt.android.EntryPointAccessors.fromApplication(context,BookMapEntryPoint::class.java)
                .chapterKnowledge().observeCoverage(book.id)
        }.getOrNull()
    }?.collectAsStateWithLifecycle(BookStoryCoverage())?.value
    val active = work.firstOrNull { !it.state.isFinished }
    val recent = active ?: work.filter { BookMapWorker.runTagTime(it.tags) != null }
        .maxByOrNull { BookMapWorker.runTagTime(it.tags) ?: Long.MIN_VALUE } ?: work.lastOrNull()
    val data = recent?.let { if (it.state.isFinished) it.outputData else it.progress }
    val count = data?.getInt("n", 0) ?: 0
    val total = data?.getInt("total", 0) ?: 0
    val currentCoverage = coverage ?: localCoverage
    val durable = currentCoverage?.let { c ->
        stringResource(R.string.story_map_coverage_complete, c.complete, c.total)
    } ?: stringResource(R.string.story_map_checking)
    val coverageDetails = currentCoverage?.let { c ->
        buildString {
            append(stringResource(R.string.story_map_coverage_unlocked, c.availableAtCursor))
            if (c.partial > 0) append(stringResource(R.string.story_map_coverage_partial, c.partial))
            if (c.stale > 0) append(stringResource(R.string.story_map_coverage_stale, c.stale))
        }
    }
    val progress = when {
        active != null -> if (total > 0) count.toFloat() / total else null
        currentCoverage != null && currentCoverage.total > 0 -> currentCoverage.complete.toFloat() / currentCoverage.total
        else -> null
    }
    val failure = submissionError ?: if (recent?.state == WorkInfo.State.FAILED) {
        data?.getString("reason")?.takeIf { it.isNotBlank() } ?: stringResource(R.string.story_map_failed_generic)
    } else ""
    val runtime = when (recent?.state) {
        WorkInfo.State.RUNNING -> stringResource(R.string.story_map_running, count, total.takeIf { it > 0 }?.toString() ?: "…")
        WorkInfo.State.ENQUEUED, WorkInfo.State.BLOCKED -> stringResource(R.string.story_map_queued)
        WorkInfo.State.CANCELLED -> stringResource(R.string.story_map_paused)
        WorkInfo.State.SUCCEEDED -> stringResource(R.string.story_map_finished_scope)
        else -> null
    }
    val usage = listOfNotNull(
        coverageDetails,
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
        if (data?.getBoolean("edit", false) == true) stringResource(R.string.map_partial_edit) else null
    ).joinToString("\n")
    val notice = listOfNotNull(
        failure.takeIf { it.isNotBlank() },
        if (!modelConfigured) stringResource(R.string.story_map_no_model) else null
    ).joinToString("\n")
    val canResume = recent?.state in listOf(WorkInfo.State.CANCELLED, WorkInfo.State.FAILED) &&
        BookMapWorker.savedJob(context, book.id) != null
    val choices = remember(context,book.id) { MapBookChoices(context,book.id) }
    fun submit(action: suspend () -> Unit) {
        if (submitting) return
        submitting = true
        submissionError = null
        scope.launch {
            try { action() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { submissionError = localFailure }
            finally { submitting = false }
        }
    }
    BookMapPanel(
        book = book,
        chapters = chapters,
        palette = palette,
        status = listOfNotNull(runtime, durable.takeIf { currentCoverage != null || runtime == null }).joinToString(" · "),
        active = active != null,
        available = manager != null && modelConfigured && !submitting,
        failure = notice,
        modelName = modelName,
        pause = { manager?.cancelUniqueWork(BookMapWorker.name(book.id)) },
        prepare = { BookMapWorker.preview(context, book.id) },
        start = { selection, routes, policy -> submit { BookMapWorker.start(context, book.id, selection, routes, policy) } },
        resume = if (canResume) ({ submit {
            val job = requireNotNull(BookMapWorker.savedJob(context, book.id))
            val state = BookMapWorker.preview(context,book.id)
            require(state.revision == job.selection.revision && state.routes.firstOrNull()?.second == job.routes.firstOrNull())
            BookMapWorker.resume(context,book.id,job)
        } }) else null,
        acceptFallback = { choices.allowFallback(it) },
        saveIgnored = { revision, ignored -> choices.ignore(revision, ignored) },
        onOrganizeToc = onOrganizeToc,
        progress = progress,
        usage = usage,
        reviewTools = {
            BookMapReviewControls(book, chapters, recent?.id, recent?.state, active == null && modelConfigured,
                loadRecap, onLocateChapter, palette)
        },
        mapSettingsSummary = mapSettingsSummary,
        onOpenMapSettings = onOpenMapSettings
    )
    if (loadRecap != null && showExport) {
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
    while (i < pending.size) {
        val until = policy.end(i, pending.size) { allowedChars(pending[it]) }
        val length = allowedChars(pending[i])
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

@OptIn(ExperimentalLayoutApi::class)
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
    start: (BookMapSelection, List<String>, MapBatchPolicy) -> Unit,
    modelName: String? = null,
    resume: (() -> Unit)? = null,
    acceptFallback: (String) -> Unit = {},
    saveIgnored: (String, Set<Int>) -> Unit = { _, _ -> },
    onOrganizeToc: (() -> Unit)? = null,
    progress: Float? = null,
    usage: String = "",
    reviewTools: @Composable () -> Unit = {},
    mapSettingsSummary: String? = null,
    onOpenMapSettings: (() -> Unit)? = null
) {
    var open by rememberSaveable(book.id) { mutableStateOf(false) }
    var whole by rememberSaveable(book.id) { mutableStateOf(false) }
    var details by rememberSaveable(book.id) { mutableStateOf(false) }
    var selected by remember(book.id) { mutableStateOf(emptySet<Int>()) }
    var ignored by remember(book.id) { mutableStateOf(emptySet<Int>()) }
    var fallbackAccepted by remember(book.id) { mutableStateOf(false) }
    var consent by remember(book.id) { mutableStateOf<BookMapConsent?>(null) }
    var sourceFailed by remember(book.id) { mutableStateOf(false) }
    var prepareAttempt by remember(book.id) { mutableStateOf(0) }
    LaunchedEffect(open, book.id, prepareAttempt) {
        consent = null
        sourceFailed = false
        if (open) try {
            consent = prepare().also { value ->
                ignored = value.ignored
                fallbackAccepted = value.fallbackAccepted
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            sourceFailed = true
        }
    }
    val colors = MaterialTheme.colorScheme
    val accent = palette?.accent ?: colors.primary
    val muted = palette?.muted ?: colors.onSurfaceVariant
    val border = palette?.glassBorder ?: colors.outlineVariant
    Surface(
        modifier = Modifier.fillMaxWidth().padding(horizontal = if (palette == null) 16.dp else 0.dp, vertical = 4.dp),
        shape = MaterialTheme.shapes.large,
        color = palette?.glass ?: colors.surfaceContainerLow,
        contentColor = palette?.onBackground ?: colors.onSurface,
        border = BorderStroke(1.dp, border)
    ) {
        Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                itemVerticalAlignment = Alignment.CenterVertically
            ) {
                Text(stringResource(R.string.map_chapter_work), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                if (resume != null && !active) TextButton(onClick = resume, enabled = available,
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 6.dp)) {
                    Text(stringResource(R.string.map_resume_selection))
                }
                FilledTonalButton(
                    onClick = {
                        if (active) pause() else { whole = false; selected = emptySet(); consent = null; sourceFailed = false; open = true }
                    },
                    enabled = active || available,
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = palette?.accentContainer ?: colors.secondaryContainer,
                        contentColor = palette?.accent ?: colors.onSecondaryContainer
                    ),
                    contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 8.dp)
                ) { Text(stringResource(if (active) R.string.story_map_action_pause else R.string.map_fill_backstory)) }
            }
            if (status.isNotBlank()) Text(status, style = MaterialTheme.typography.bodySmall, color = muted)
            if (progress != null) {
                LinearProgressIndicator(
                    progress = { progress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth().height(4.dp).testTag("book-map-progress"),
                    color = accent,
                    trackColor = border
                )
            }
            if (active && progress == null) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(4.dp), color = accent, trackColor = border)
            }
            if (failure.isNotBlank()) Text(failure, style = MaterialTheme.typography.bodySmall, color = colors.error)
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                if (onOpenMapSettings != null) {
                    val label = mapSettingsSummary?.takeIf { it.isNotBlank() }?.let { stringResource(R.string.map_settings_summary, it) }
                        ?: stringResource(R.string.map_settings)
                    AssistChip(onClick = onOpenMapSettings, label = { Text(label) })
                }
                if (onOrganizeToc != null && com.mozhi.reader.ai.knowledge.hasFallbackMapToc(book, chapters)) {
                    AssistChip(onClick = onOrganizeToc, label = { Text(stringResource(R.string.map_organize_toc)) })
                }
                reviewTools()
                if (usage.isNotBlank()) AssistChip(onClick = { details = !details }, label = {
                    Text(stringResource(if (details) R.string.map_hide_usage else R.string.map_show_usage))
                })
            }
            if (details && usage.isNotBlank()) Text(usage, style = MaterialTheme.typography.bodySmall, color = muted)
        }
    }
    if (open) {
        val confirmed = consent
        if (confirmed?.fallbackToc == true && !fallbackAccepted) {
            AlertDialog(onDismissRequest = { open = false }, title = { Text(stringResource(R.string.map_fallback_title)) },
                text = { Text(stringResource(if (onOrganizeToc != null) R.string.map_fallback_body else R.string.map_fallback_settings_body)) },
                confirmButton = { TextButton(onClick = {
                    if (onOrganizeToc != null) { open = false; onOrganizeToc() }
                    else open = false
                }) { Text(stringResource(if (onOrganizeToc != null) R.string.map_organize_toc else android.R.string.cancel)) } },
                dismissButton = { TextButton(onClick = { acceptFallback(confirmed.revision); fallbackAccepted = true }) {
                    Text(stringResource(R.string.map_keep_length_sections))
                } })
            return
        }
        val limit = confirmed?.readScope
        val selectedLast = confirmed?.chapters?.filter { whole || (limit != null && limit.allowsChapter(it.chapterIndex)) }
            ?.maxByOrNull { it.chapterIndex }
        val last = selectedLast?.chapterIndex ?: -1
        val end = if (whole) Int.MAX_VALUE else if (selectedLast != null && limit != null)
            minOf(selectedLast.charCount,if (last < limit.maxChapterIndex) Int.MAX_VALUE else limit.maxCharOffset)
        else 0
        val eligible = remember(confirmed, whole, last, end) {
            BookMapSelection.targets(confirmed?.chapters.orEmpty(), whole, last, end)
        }
        val target = remember(eligible, confirmed) {
            eligible.filter { it.chapterIndex !in confirmed?.cachedCompleteChapters.orEmpty() }
        }
        val chosen = remember(target, selected, ignored) { target.filter { it.chapterIndex in selected && it.chapterIndex !in ignored } }
        val policy = confirmed?.policy ?: MapBatchPolicy()
        val estimate = remember(confirmed, chosen, whole, last, end, policy) { confirmed?.let {
            estimateBookMapWork(chosen, whole, last, end, it.cachedCompleteChapters, policy)
        } }
        val modelLabel = confirmed?.routes?.firstOrNull()?.first ?: modelName?.takeIf { it.isNotBlank() }
            ?: stringResource(R.string.book_companion_model_unassigned)
        // A bounded window keeps IME and text-field remeasurement from looping inside AlertDialog.
        Dialog(
            onDismissRequest = { open = false },
            properties = DialogProperties(usePlatformDefaultWidth = false)
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Box(
                    Modifier
                        .matchParentSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClickLabel = stringResource(android.R.string.cancel),
                            onClick = { open = false }
                        )
                )
                Box(
                    Modifier
                        .safeDrawingPadding()
                        .imePadding()
                        .padding(20.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Surface(
                    modifier = Modifier
                        .widthIn(max = 520.dp)
                        .fillMaxWidth()
                        .pointerInput(Unit) { detectTapGestures { } },
                    shape = AlertDialogDefaults.shape,
                    color = AlertDialogDefaults.containerColor,
                    tonalElevation = AlertDialogDefaults.TonalElevation
                ) {
                    Column(Modifier.padding(24.dp)) {
                        Text(
                            stringResource(R.string.map_fill_backstory),
                            style = MaterialTheme.typography.headlineSmall,
                            color = AlertDialogDefaults.titleContentColor
                        )
                        Spacer(Modifier.height(16.dp))
                        Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                            listOf(
                                false to stringResource(R.string.story_map_scope_read),
                                true to stringResource(R.string.story_map_scope_whole)
                            ).forEach { (option, label) ->
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .defaultMinSize(minHeight = 44.dp)
                                        .selectable(selected = whole == option, role = Role.RadioButton, onClick = {
                                            if (whole != option) selected = emptySet()
                                            whole = option
                                        })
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
                            if (confirmed != null && (target.isNotEmpty() || ignored.isNotEmpty())) {
                                key(whole, confirmed.revision) {
                                    BookMapChapterPicker(target, confirmed.toc, selected, ignored, { selected = it }) { next ->
                                        ignored = next
                                        saveIgnored(confirmed.revision, next)
                                    }
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            val detailText = when {
                                confirmed == null && sourceFailed -> stringResource(R.string.story_map_dialog_source_error)
                                confirmed == null -> stringResource(R.string.story_map_dialog_checking)
                                !whole && eligible.isEmpty() -> stringResource(R.string.readux_map_read_first)
                                target.isEmpty() -> stringResource(R.string.map_no_missing_chapters)
                                chosen.isEmpty() -> stringResource(R.string.map_choose_missing)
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
                        }
                        Spacer(Modifier.height(16.dp))
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                        ) {
                            TextButton(onClick = { open = false }) { Text(stringResource(R.string.book_companion_cancel)) }
                            TextButton(
                                onClick = { confirmed?.let {
                                    start(BookMapSelection(it.revision,whole,last,end,chosen.map { chapter -> chapter.chapterIndex }),
                                        it.routes.map { route -> route.second }, policy)
                                    open = false
                                } },
                                enabled = confirmed != null && chosen.isNotEmpty() && available && !active
                            ) { Text(stringResource(R.string.map_fill_selected,chosen.size)) }
                        }
                    }
                }
                }
            }
        }
    }
}
