package com.mozhi.reader.feature.reader

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import com.mikepenz.markdown.m3.Markdown
import com.mikepenz.markdown.m3.markdownColor
import com.mikepenz.markdown.m3.markdownTypography
import com.mikepenz.markdown.model.parseMarkdown
import com.mozhi.reader.R
import com.mozhi.reader.ai.knowledge.*
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.ChapterEntity
import com.mozhi.reader.core.retrieval.LiveReadingCursor
import com.mozhi.reader.core.retrieval.ReadingScope
import dagger.hilt.android.EntryPointAccessors
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun afterMapReviewReply(current: String, submitted: String) = if (current == submitted) "" else current

internal data class MapBandRequest(val first: Int, val last: Int, val endOffset: Int, val force: Boolean)

@Composable
internal fun ReviewMarkdownText(
    content: String,
    palette: ReaderPalette? = null,
    modifier: Modifier = Modifier
) {
    val safeMarkdown = remember(content) { AiRichTextNormalizer.toMarkdown(content) }
    val parsed = remember(safeMarkdown) { parseMarkdown(safeMarkdown) }
    val ink = palette?.onBackground ?: AlertDialogDefaults.textContentColor
    val divider = palette?.glassBorder ?: MaterialTheme.colorScheme.outlineVariant
    val colors = markdownColor(
        text = ink,
        codeBackground = ink.copy(alpha = 0.08f),
        dividerColor = divider,
        tableBackground = ink.copy(alpha = 0.04f)
    )
    val body = MaterialTheme.typography.bodySmall
    val heading = MaterialTheme.typography.titleSmall
    val typography = markdownTypography(
        h1 = heading,
        h2 = heading,
        h3 = heading,
        h4 = heading,
        h5 = heading,
        h6 = heading,
        text = body,
        paragraph = body,
        ordered = body,
        bullet = body,
        list = body,
        quote = body
    )
    Markdown(state = parsed, colors = colors, typography = typography, modifier = modifier)
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BookMapReviewControls(
    book: BookEntity,
    chapters: List<ChapterEntity>,
    workId: UUID?,
    workState: WorkInfo.State?,
    available: Boolean,
    loadRecap: (suspend () -> KnowledgeSnapshot)?,
    onLocateChapter: ((Int) -> Unit)?,
    palette: ReaderPalette? = null
) {
    val context = LocalContext.current.applicationContext
    val access = remember(context) {
        runCatching { EntryPointAccessors.fromApplication(context, BookMapEntryPoint::class.java) }.getOrNull()
    } ?: return
    val repository = remember(access) { access.chapterKnowledge() }
    val store = remember(context) { BookMapReportStore(context) }
    val live by LiveReadingCursor.changes.collectAsStateWithLifecycle()
    val bound = remember(book, live) { LiveReadingCursor.scope(book) }
    val motion = rememberCoroutineScope()
    var report by remember(book.id, book.textVersion) { mutableStateOf<BookMapReport?>(null) }
    var hasStoredReport by remember(book.id, book.textVersion) { mutableStateOf(false) }
    var reportOpen by remember(book.id) { mutableStateOf(false) }
    var bandsOpen by remember(book.id) { mutableStateOf(false) }
    var bandConfirm by remember(book.id) { mutableStateOf<MapBandRequest?>(null) }
    var bands by remember(book.id) { mutableStateOf(emptyList<Pair<StoryBand, Int>>()) }
    var expandedBands by remember(book.id) { mutableStateOf(emptySet<Pair<Int, Int>>()) }
    var bandProgressText by remember(book.id) { mutableStateOf<String?>(null) }
    var bandNotice by remember(book.id) { mutableStateOf<String?>(null) }
    var bandError by remember(book.id) { mutableStateOf<String?>(null) }
    var picked by remember(book.id) { mutableStateOf(emptySet<MapIssue>()) }
    var pickedExtra by remember(book.id) { mutableStateOf(emptySet<Int>()) }
    var repair by remember(book.id) { mutableStateOf(false) }
    var repairHasManual by remember(book.id) { mutableStateOf(false) }
    var allowManual by remember(book.id) { mutableStateOf(false) }
    var reviewConfirm by remember(book.id) { mutableStateOf(false) }
    var question by remember(book.id) { mutableStateOf("") }
    var answers by remember(book.id) { mutableStateOf(emptyList<MapReviewAnswer>()) }
    var reportBusyLabel by remember(book.id) { mutableStateOf<String?>(null) }
    var failure by remember(book.id) { mutableStateOf(false) }
    var operation by remember(book.id) { mutableStateOf<Job?>(null) }
    val busy = operation != null

    suspend fun reloadBands() {
        val snapshot = loadRecap?.invoke() ?: repository.visibleRecap(book.id)
        val leaves = snapshot.chapters.map(StoryMap::from).associateBy { it.chapter }
        val ends = snapshot.chapters.associate { it.entry.chapterIndex to it.entry.sourceEnd }
        bands = leaves.values.flatMap { it.bands }.filter { StoryMap.validBand(it, leaves) }
            .distinctBy { it.first to it.last }.sortedByDescending { it.last }
            .mapNotNull { band -> ends[band.last]?.let { band to it } }
    }

    fun act(
        onError: (Exception) -> Unit = { failure = true },
        onDone: () -> Unit = {},
        block: suspend () -> Unit
    ) {
        if (operation != null) return
        failure = false
        val task = motion.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                block()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                onError(error)
            } finally {
                operation = null
                onDone()
            }
        }
        operation = task
        task.start()
    }

    LaunchedEffect(book.id, book.textVersion, workId, workState) {
        val revision = try {
            withContext(Dispatchers.IO) { access.library().bookTextRevision(book.id) }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            report = null
            hasStoredReport = false
            return@LaunchedEffect
        }
        store.observe(book.id).collect { value ->
            val stored = value?.takeIf { it.revision == revision }
            hasStoredReport = stored != null
            val fresh = stored ?: BookMapReport(revision, emptyList())
            if (report != fresh) {
                picked = picked.intersect(fresh.issues.toSet())
                if (report?.revision != fresh.revision) {
                    answers = emptyList()
                    pickedExtra = emptySet()
                }
            }
            report = fresh
        }
    }
    LaunchedEffect(bandsOpen, bound, book.textVersion) {
        if (bandsOpen) {
            try {
                reloadBands()
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                bands = emptyList()
            }
        }
    }
    val visible = report?.issues.orEmpty().filter { it.visible(bound) }
    val selection = picked.intersect(visible.toSet())
    val visibleExtra = pickedExtra.filterTo(hashSetOf()) { bound.allowsChapter(it) }
    if (reportOpen) {
        LaunchedEffect(bound) {
            picked = selection
            pickedExtra = visibleExtra
            answers = answers.filter { it.visible(bound) }
            if (selection.isEmpty() && visibleExtra.isEmpty()) repair = false
        }
    }

    if (report != null && (hasStoredReport || workState == WorkInfo.State.SUCCEEDED)) {
        val openReport: () -> Unit = { failure = false; reportOpen = true }
        if (visible.isNotEmpty()) {
            SuggestionChip(
                onClick = openReport,
                colors = SuggestionChipDefaults.suggestionChipColors(
                    containerColor = palette?.accentContainer ?: MaterialTheme.colorScheme.errorContainer,
                    labelColor = palette?.accent ?: MaterialTheme.colorScheme.onErrorContainer
                ),
                border = null,
                label = { Text(stringResource(R.string.map_check_report_count, visible.size)) }
            )
        } else {
            AssistChip(onClick = openReport, label = { Text(stringResource(R.string.map_check_report)) })
        }
    }
    if (chapters.size >= 8) {
        AssistChip(
            onClick = {
                failure = false
                bandError = null
                bandNotice = null
                bandProgressText = null
                bandsOpen = true
            },
            label = { Text(stringResource(R.string.map_band_title)) }
        )
    }

    val reviewBusyLabel = stringResource(R.string.map_check_working)
    val repairBusyLabel = stringResource(R.string.map_repair_working)
    val bandWorkingLabel = stringResource(R.string.map_band_working)
    val bandDefaultError = stringResource(R.string.map_band_needs_coverage)

    if (reportOpen) {
        val dismissReport: () -> Unit = {
            reportOpen = false
            reviewConfirm = false
            repair = false
            failure = false
            reportBusyLabel = null
            operation?.cancel()
        }
        val current = report
        BookMapReportDialog(
            chapters = chapters,
            bound = bound,
            report = current,
            visible = visible,
            selection = selection,
            pickedExtra = visibleExtra,
            answers = answers,
            question = question,
            busy = busy,
            busyLabel = reportBusyLabel,
            available = available,
            failure = failure,
            palette = palette,
            onQuestionChange = { question = it.take(1000) },
            onToggleIssue = { issue, checked ->
                picked = if (checked) selection + issue else selection - issue
            },
            onToggleExtraChapter = { chapterIndex, checked ->
                pickedExtra = if (checked) visibleExtra + chapterIndex else visibleExtra - chapterIndex
            },
            onLocateChapter = onLocateChapter,
            onOpenDeepCheck = { reviewConfirm = true },
            onSendQuestion = {
                if (current != null) {
                    val submitted = question
                    val prompt = submitted.trim()
                    reportBusyLabel = reviewBusyLabel
                    act(onDone = { reportBusyLabel = null }) {
                        val reply = repository.reviewMap(
                            book.id,
                            current,
                            prompt,
                            previous = (answers.lastOrNull() ?: current.reviewed)
                        )
                        answers = answers + reply
                        question = afterMapReviewReply(question, submitted)
                    }
                }
            },
            onOpenRepair = {
                val baseManual = selection.any { it.manual }
                if (visibleExtra.isEmpty() || baseManual) {
                    repairHasManual = baseManual
                    allowManual = false
                    repair = true
                } else {
                    act {
                        val extraManual = repository.chapterManualFlags(book.id, visibleExtra)
                        repairHasManual = extraManual.isNotEmpty()
                        allowManual = false
                        repair = true
                    }
                }
            },
            onDismiss = dismissReport
        )
    }

    if (reviewConfirm) {
        AlertDialog(
            onDismissRequest = { reviewConfirm = false },
            title = { Text(stringResource(R.string.map_deep_check)) },
            text = { Text(stringResource(R.string.map_check_model_cost)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        reviewConfirm = false
                        report?.let { current ->
                            reportBusyLabel = reviewBusyLabel
                            act(onDone = { reportBusyLabel = null }) {
                                answers = answers + repository.reviewMap(book.id, current, null)
                            }
                        }
                    },
                    enabled = available
                ) { Text(stringResource(R.string.map_deep_check)) }
            },
            dismissButton = {
                TextButton(onClick = { reviewConfirm = false }) { Text(stringResource(android.R.string.cancel)) }
            }
        )
    }

    val repairChapters = (selection.map { it.chapter } + visibleExtra).distinct().sorted()
    if (repair && repairChapters.isNotEmpty()) {
        val regenerateList = (selection.filter { it.regenerates }.map { it.chapter } + visibleExtra)
            .distinct().sorted().joinToString { (it + 1).toString() }
        AlertDialog(
            onDismissRequest = { repair = false },
            title = { Text(stringResource(R.string.map_repair_selected, repairChapters.size)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.map_repair_cost))
                    if (regenerateList.isNotEmpty()) Text(stringResource(R.string.map_repair_regenerate, regenerateList))
                    if (repairHasManual) {
                        Row(
                            Modifier.toggleable(allowManual, role = Role.Checkbox, onValueChange = { allowManual = it }),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Checkbox(allowManual, onCheckedChange = null)
                            Text(stringResource(R.string.map_repair_allow_edit))
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        repair = false
                        report?.let { current ->
                            reportBusyLabel = repairBusyLabel
                            act(onDone = { reportBusyLabel = null }) {
                                repository.repairMap(
                                    bookId = book.id,
                                    report = current,
                                    selected = selection,
                                    allowManual = allowManual,
                                    onReport = { next -> report = next },
                                    extraRegenerateChapters = visibleExtra
                                )
                                picked = emptySet()
                                pickedExtra = emptySet()
                                answers = emptyList()
                            }
                        }
                    },
                    enabled = available && (!repairHasManual || allowManual)
                ) { Text(stringResource(R.string.map_repair_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { repair = false }) { Text(stringResource(android.R.string.cancel)) }
            }
        )
    }

    if (bandsOpen) {
        val dismissBands: () -> Unit = {
            bandsOpen = false
            bandConfirm = null
            failure = false
            bandError = null
            bandNotice = null
            bandProgressText = null
            operation?.cancel()
        }
        val visibleBands = bands.filter { (band, end) -> bound.allowsPosition(band.last, end) }
        BookMapBandsDialog(
            chapters = chapters,
            bound = bound,
            visibleBands = visibleBands,
            expandedBands = expandedBands,
            busy = busy,
            progressText = bandProgressText,
            notice = bandNotice,
            errorText = bandError,
            available = available && report != null,
            palette = palette,
            onToggleExpand = { range ->
                expandedBands = if (range in expandedBands) expandedBands - range else expandedBands + range
            },
            onRequestBuild = { req ->
                bandError = null
                bandNotice = null
                bandConfirm = req
            },
            onDismiss = dismissBands
        )
    }

    bandConfirm?.let { req ->
        val width = req.last - req.first + 1
        val maximum = width / 8 + width / 64 + width / 512
        val titleRes = if (req.force) R.string.map_band_regenerate_title else R.string.map_band_generate
        AlertDialog(
            onDismissRequest = { bandConfirm = null },
            title = { Text(stringResource(titleRes, req.first + 1, req.last + 1)) },
            text = { Text(stringResource(R.string.map_band_confirm, maximum)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        bandConfirm = null
                        val current = report ?: return@TextButton
                        bandError = null
                        bandNotice = null
                        bandProgressText = bandWorkingLabel
                        act(
                            onError = { error ->
                                bandError = (error as? MapBandBuildException)?.userMessage ?: bandDefaultError
                            },
                            onDone = { bandProgressText = null }
                        ) {
                            val result = repository.buildMapBand(
                                bookId = book.id,
                                first = req.first,
                                last = req.last,
                                revision = current.revision,
                                expectedEnd = req.endOffset,
                                force = req.force,
                                onProgress = { done, total, stepFirst, stepLast ->
                                    val text = context.getString(
                                        R.string.map_band_progress,
                                        stepFirst + 1,
                                        stepLast + 1,
                                        done,
                                        total
                                    )
                                    motion.launch(Dispatchers.Main.immediate) {
                                        bandProgressText = text
                                    }
                                }
                            )
                            reloadBands()
                            expandedBands = expandedBands + (req.first to req.last)
                            bandNotice = context.getString(
                                if (result.upToDate) R.string.map_band_up_to_date else R.string.map_band_done,
                                req.first + 1,
                                req.last + 1
                            )
                        }
                    },
                    enabled = available && report != null && bound.allowsPosition(req.last, req.endOffset)
                ) { Text(stringResource(android.R.string.ok)) }
            },
            dismissButton = {
                TextButton(onClick = { bandConfirm = null }) { Text(stringResource(android.R.string.cancel)) }
            }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BookMapReportDialog(
    chapters: List<ChapterEntity>,
    bound: ReadingScope,
    report: BookMapReport?,
    visible: List<MapIssue>,
    selection: Set<MapIssue>,
    pickedExtra: Set<Int>,
    answers: List<MapReviewAnswer>,
    question: String,
    busy: Boolean,
    busyLabel: String?,
    available: Boolean,
    failure: Boolean,
    palette: ReaderPalette? = null,
    onQuestionChange: (String) -> Unit,
    onToggleIssue: (MapIssue, Boolean) -> Unit,
    onToggleExtraChapter: (Int, Boolean) -> Unit,
    onLocateChapter: ((Int) -> Unit)?,
    onOpenDeepCheck: () -> Unit,
    onSendQuestion: () -> Unit,
    onOpenRepair: () -> Unit,
    onDismiss: () -> Unit
) {
    var manualOpen by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val modelNotes = remember(report, answers, bound) {
        listOfNotNull(report?.reviewed?.takeIf { it.visible(bound) }) + answers.filter { it.visible(bound) }
    }
    val suggestedFixes = remember(modelNotes, bound) {
        val seen = mutableSetOf<Int>()
        modelNotes.asReversed()
            .flatMap { it.suggestions }
            .filter { bound.allowsChapter(it.chapter) && seen.add(it.chapter) }
            .sortedBy { it.chapter }
    }
    val localRegenChapters = remember(visible) {
        visible.filter { it.regenerates }.mapTo(hashSetOf()) { it.chapter }
    }
    val manualChapters = remember(chapters, bound, localRegenChapters) {
        chapters.filter { it.charCount > 0 && bound.allowsChapter(it.chapterIndex) && it.chapterIndex !in localRegenChapters }
            .sortedByDescending { it.chapterIndex }
            .take(24)
    }
    val selectedChapterCount = (selection.map { it.chapter } + pickedExtra).distinct().size
    val repairedCount = report?.repaired.orEmpty().count {
        it < bound.maxChapterIndex ||
            (it == bound.maxChapterIndex && chapters.any { chapter -> chapter.chapterIndex == it && chapter.charCount <= bound.maxCharOffset })
    }
    val hasExpiredBands = report?.invalidatedBands.orEmpty().any { index ->
        index < bound.maxChapterIndex ||
            (index == bound.maxChapterIndex && chapters.any { it.chapterIndex == index && it.charCount <= bound.maxCharOffset })
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        CompositionLocalProvider(LocalDensity provides density) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Box(
                    Modifier
                        .matchParentSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClickLabel = stringResource(android.R.string.cancel),
                            onClick = onDismiss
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
                                stringResource(R.string.map_check_report),
                                style = MaterialTheme.typography.headlineSmall,
                                color = AlertDialogDefaults.titleContentColor
                            )
                            if (busy) {
                                Spacer(Modifier.height(8.dp))
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                busyLabel?.takeIf { it.isNotBlank() }?.let { label ->
                                    Spacer(Modifier.height(4.dp))
                                    Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                                }
                            }
                            Spacer(Modifier.height(12.dp))
                            Column(
                                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                val emptyText = if (suggestedFixes.isEmpty() && modelNotes.isEmpty()) {
                                    R.string.map_check_no_issues
                                } else {
                                    R.string.map_check_local_clean
                                }
                                Text(
                                    stringResource(if (visible.isEmpty()) emptyText else R.string.map_check_local),
                                    style = MaterialTheme.typography.bodyMedium
                                )
                                if (visible.isNotEmpty()) {
                                    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                        visible.forEach { issue ->
                                            val kind = stringResource(
                                                when (issue.kind) {
                                                    MapIssueKind.MISSING -> R.string.map_issue_missing
                                                    MapIssueKind.EVIDENCE -> R.string.map_issue_evidence
                                                    MapIssueKind.BRIEF_LENGTH -> R.string.map_issue_brief
                                                    MapIssueKind.OUTLINE_LENGTH -> R.string.map_issue_outline
                                                    MapIssueKind.UNAVAILABLE -> R.string.map_issue_unavailable
                                                }
                                            )
                                            val label = stringResource(R.string.map_issue_at, issue.chapter + 1, kind)
                                            Row(
                                                Modifier
                                                    .fillMaxWidth()
                                                    .heightIn(min = 48.dp)
                                                    .toggleable(
                                                        issue in selection,
                                                        enabled = !busy && issue.kind != MapIssueKind.UNAVAILABLE,
                                                        role = Role.Checkbox
                                                    ) { checked -> onToggleIssue(issue, checked) },
                                                verticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Checkbox(issue in selection, onCheckedChange = null, enabled = issue.kind != MapIssueKind.UNAVAILABLE)
                                                Spacer(Modifier.width(6.dp))
                                                Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                                if (onLocateChapter != null) {
                                                    TextButton(onClick = {
                                                        onDismiss()
                                                        onLocateChapter(issue.chapter)
                                                    }) { Text(stringResource(R.string.map_locate_chapter)) }
                                                }
                                            }
                                        }
                                    }
                                }
                                if (repairedCount > 0) {
                                    Text(stringResource(R.string.map_check_repaired, repairedCount), style = MaterialTheme.typography.bodySmall)
                                }
                                if (hasExpiredBands) {
                                    Text(stringResource(R.string.map_check_expired_bands), style = MaterialTheme.typography.bodySmall)
                                }
                                if (modelNotes.isNotEmpty()) {
                                    Text(stringResource(R.string.map_check_suggestions), style = MaterialTheme.typography.titleSmall)
                                    modelNotes.takeLast(4).forEach { note ->
                                        ReviewMarkdownText(note.text, palette, Modifier.fillMaxWidth())
                                    }
                                }
                                if (suggestedFixes.isNotEmpty()) {
                                    Text(stringResource(R.string.map_check_suggestions_repair), style = MaterialTheme.typography.titleSmall)
                                    suggestedFixes.forEach { item ->
                                        val checked = item.chapter in pickedExtra
                                        Row(
                                            Modifier
                                                .fillMaxWidth()
                                                .heightIn(min = 48.dp)
                                                .toggleable(
                                                    value = checked,
                                                    enabled = !busy,
                                                    role = Role.Checkbox
                                                ) { next -> onToggleExtraChapter(item.chapter, next) },
                                            verticalAlignment = Alignment.CenterVertically
                                        ) {
                                            Checkbox(checked, onCheckedChange = null, enabled = !busy)
                                            Spacer(Modifier.width(6.dp))
                                            Text(
                                                stringResource(R.string.map_check_suggestion_item, item.chapter + 1, item.reason),
                                                Modifier.weight(1f),
                                                style = MaterialTheme.typography.bodySmall
                                            )
                                            if (onLocateChapter != null) {
                                                TextButton(onClick = {
                                                    onDismiss()
                                                    onLocateChapter(item.chapter)
                                                }) { Text(stringResource(R.string.map_locate_chapter)) }
                                            }
                                        }
                                    }
                                }
                                if (report != null && manualChapters.isNotEmpty()) {
                                    TextButton(
                                        onClick = { manualOpen = !manualOpen },
                                        enabled = !busy,
                                        contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
                                    ) {
                                        Text(stringResource(if (manualOpen) R.string.map_check_manual_hide else R.string.map_check_manual_pick))
                                    }
                                    if (manualOpen) {
                                        Text(
                                            stringResource(R.string.map_check_manual_hint),
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                        FlowRow(
                                            Modifier.fillMaxWidth(),
                                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                                            verticalArrangement = Arrangement.spacedBy(4.dp)
                                        ) {
                                            manualChapters.forEach { chapter ->
                                                val chosen = chapter.chapterIndex in pickedExtra
                                                FilterChip(
                                                    selected = chosen,
                                                    onClick = { onToggleExtraChapter(chapter.chapterIndex, !chosen) },
                                                    enabled = !busy,
                                                    label = { Text(stringResource(R.string.map_check_chapter_chip, chapter.chapterIndex + 1)) }
                                                )
                                            }
                                        }
                                    }
                                }
                                if (report?.reviewFailed == true) {
                                    Text(stringResource(R.string.map_check_review_failed), style = MaterialTheme.typography.bodySmall)
                                }
                                if (failure) {
                                    Text(stringResource(R.string.map_action_failed), color = MaterialTheme.colorScheme.error)
                                }
                                if (report != null) {
                                    Text(stringResource(R.string.map_check_model_cost), style = MaterialTheme.typography.bodySmall)
                                    TextButton(onClick = onOpenDeepCheck, enabled = available && !busy) {
                                        Text(stringResource(R.string.map_deep_check))
                                    }
                                    OutlinedTextField(
                                        value = question,
                                        onValueChange = onQuestionChange,
                                        modifier = Modifier.fillMaxWidth(),
                                        maxLines = 3,
                                        label = { Text(stringResource(R.string.map_ask_reviewer)) }
                                    )
                                    TextButton(
                                        onClick = onSendQuestion,
                                        enabled = available && !busy && question.isNotBlank()
                                    ) { Text(stringResource(R.string.map_send_review_question)) }
                                }
                            }
                            Spacer(Modifier.height(16.dp))
                            FlowRow(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                            ) {
                                TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
                                if (selectedChapterCount > 0) {
                                    TextButton(onClick = onOpenRepair, enabled = available && !busy) {
                                        Text(stringResource(R.string.map_repair_selected, selectedChapterCount))
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BookMapBandsDialog(
    chapters: List<ChapterEntity>,
    bound: ReadingScope,
    visibleBands: List<Pair<StoryBand, Int>>,
    expandedBands: Set<Pair<Int, Int>>,
    busy: Boolean,
    progressText: String?,
    notice: String?,
    errorText: String?,
    available: Boolean,
    palette: ReaderPalette? = null,
    onToggleExpand: (Pair<Int, Int>) -> Unit,
    onRequestBuild: (MapBandRequest) -> Unit,
    onDismiss: () -> Unit
) {
    var showAllPending by remember { mutableStateOf(false) }
    val density = LocalDensity.current
    val candidates = remember(chapters, bound, visibleBands) {
        pendingBandCandidates(chapters, bound, visibleBands.map { it.first })
    }
    val completedCount = remember(chapters, bound) {
        chapters.count {
            it.chapterIndex < bound.maxChapterIndex ||
                (it.chapterIndex == bound.maxChapterIndex && it.charCount <= bound.maxCharOffset)
        }
    }
    val defaultPending = remember(candidates) {
        candidates.groupBy { it.width }.toSortedMap().values.map { it.first() }
    }
    val extraPendingCount = (candidates.size - defaultPending.size).coerceAtLeast(0)
    val shownPending = if (showAllPending) candidates else defaultPending
    val border = palette?.glassBorder ?: MaterialTheme.colorScheme.outlineVariant

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        CompositionLocalProvider(LocalDensity provides density) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Box(
                    Modifier
                        .matchParentSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClickLabel = stringResource(android.R.string.ok),
                            onClick = onDismiss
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
                                stringResource(R.string.map_band_title),
                                style = MaterialTheme.typography.headlineSmall,
                                color = AlertDialogDefaults.titleContentColor
                            )
                            Spacer(Modifier.height(6.dp))
                            Text(
                                stringResource(R.string.map_band_intro),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (busy) {
                                Spacer(Modifier.height(8.dp))
                                LinearProgressIndicator(Modifier.fillMaxWidth())
                                progressText?.takeIf { it.isNotBlank() }?.let { text ->
                                    Spacer(Modifier.height(4.dp))
                                    Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                                }
                            }
                            notice?.takeIf { it.isNotBlank() }?.let { text ->
                                Spacer(Modifier.height(6.dp))
                                Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                            }
                            errorText?.takeIf { it.isNotBlank() }?.let { text ->
                                Spacer(Modifier.height(6.dp))
                                Text(text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            }
                            Spacer(Modifier.height(12.dp))
                            Column(
                                Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                                verticalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Text(stringResource(R.string.map_band_pending_section), style = MaterialTheme.typography.titleSmall)
                                if (candidates.isEmpty()) {
                                    Text(
                                        stringResource(if (completedCount < 8) R.string.map_band_need_eight else R.string.map_band_all_ready),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                } else {
                                    shownPending.forEach { candidate ->
                                        Surface(
                                            Modifier.fillMaxWidth(),
                                            shape = MaterialTheme.shapes.medium,
                                            border = BorderStroke(1.dp, border),
                                            color = MaterialTheme.colorScheme.surfaceContainerLow
                                        ) {
                                            FlowRow(
                                                Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp),
                                                horizontalArrangement = Arrangement.SpaceBetween,
                                                verticalArrangement = Arrangement.spacedBy(2.dp),
                                                itemVerticalAlignment = Alignment.CenterVertically
                                            ) {
                                                Text(
                                                    stringResource(
                                                        R.string.map_picker_range,
                                                        candidate.first + 1,
                                                        candidate.last + 1,
                                                        candidate.width
                                                    ),
                                                    style = MaterialTheme.typography.bodyMedium
                                                )
                                                TextButton(
                                                    onClick = {
                                                        onRequestBuild(
                                                            MapBandRequest(
                                                                first = candidate.first,
                                                                last = candidate.last,
                                                                endOffset = candidate.endOffset,
                                                                force = false
                                                            )
                                                        )
                                                    },
                                                    enabled = available && !busy,
                                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp)
                                                ) { Text(stringResource(R.string.map_band_generate_action)) }
                                            }
                                        }
                                    }
                                    if (extraPendingCount > 0) {
                                        TextButton(
                                            onClick = { showAllPending = !showAllPending },
                                            contentPadding = PaddingValues(horizontal = 4.dp, vertical = 2.dp)
                                        ) {
                                            Text(
                                                if (showAllPending) stringResource(R.string.map_band_hide_pending)
                                                else stringResource(R.string.map_band_more_pending, extraPendingCount)
                                            )
                                        }
                                    }
                                }
                                if (visibleBands.isNotEmpty()) {
                                    Spacer(Modifier.height(4.dp))
                                    Text(stringResource(R.string.map_band_ready_section), style = MaterialTheme.typography.titleSmall)
                                    visibleBands.forEach { (band, endOffset) ->
                                        val range = band.first to band.last
                                        val expanded = range in expandedBands
                                        Surface(
                                            Modifier.fillMaxWidth(),
                                            shape = MaterialTheme.shapes.medium,
                                            border = BorderStroke(1.dp, border),
                                            color = MaterialTheme.colorScheme.surfaceContainerLow
                                        ) {
                                            Column(
                                                Modifier.fillMaxWidth().padding(12.dp),
                                                verticalArrangement = Arrangement.spacedBy(6.dp)
                                            ) {
                                                FlowRow(
                                                    Modifier.fillMaxWidth(),
                                                    horizontalArrangement = Arrangement.SpaceBetween,
                                                    verticalArrangement = Arrangement.spacedBy(2.dp),
                                                    itemVerticalAlignment = Alignment.CenterVertically
                                                ) {
                                                    Text(
                                                        stringResource(
                                                            R.string.map_picker_range,
                                                            band.first + 1,
                                                            band.last + 1,
                                                            band.last - band.first + 1
                                                        ),
                                                        style = MaterialTheme.typography.titleSmall
                                                    )
                                                    TextButton(
                                                        onClick = { onToggleExpand(range) },
                                                        contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                                    ) {
                                                        Text(stringResource(if (expanded) R.string.map_collapse_range else R.string.map_expand_range))
                                                    }
                                                }
                                                if (expanded) {
                                                    Text(band.overview, style = MaterialTheme.typography.bodySmall)
                                                    FlowRow(
                                                        Modifier.fillMaxWidth(),
                                                        horizontalArrangement = Arrangement.End
                                                    ) {
                                                        TextButton(
                                                            onClick = {
                                                                onRequestBuild(
                                                                    MapBandRequest(
                                                                        first = band.first,
                                                                        last = band.last,
                                                                        endOffset = endOffset,
                                                                        force = true
                                                                    )
                                                                )
                                                            },
                                                            enabled = available && !busy,
                                                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp)
                                                        ) { Text(stringResource(R.string.map_band_regenerate_action)) }
                                                    }
                                                } else {
                                                    Text(
                                                        band.overview,
                                                        style = MaterialTheme.typography.bodySmall,
                                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                                        maxLines = 2,
                                                        overflow = TextOverflow.Ellipsis
                                                    )
                                                }
                                            }
                                        }
                                    }
                                }
                            }
                            Spacer(Modifier.height(16.dp))
                            FlowRow(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End
                            ) {
                                TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.ok)) }
                            }
                        }
                    }
                }
            }
        }
    }
}
