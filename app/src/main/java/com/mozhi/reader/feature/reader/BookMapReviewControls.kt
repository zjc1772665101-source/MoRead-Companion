package com.mozhi.reader.feature.reader

import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.work.WorkInfo
import com.mozhi.reader.R
import com.mozhi.reader.ai.knowledge.*
import com.mozhi.reader.core.database.entity.BookEntity
import com.mozhi.reader.core.database.entity.ChapterEntity
import com.mozhi.reader.core.retrieval.LiveReadingCursor
import dagger.hilt.android.EntryPointAccessors
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal fun afterMapReviewReply(current: String, submitted: String) = if (current == submitted) "" else current

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun BookMapReviewControls(book: BookEntity, chapters: List<ChapterEntity>, workId: UUID?,
    workState: WorkInfo.State?, available: Boolean, loadRecap: (suspend () -> KnowledgeSnapshot)?,
    onLocateChapter: ((Int) -> Unit)?, palette: ReaderPalette? = null) {
    val context = LocalContext.current.applicationContext
    val access = remember(context) { runCatching { EntryPointAccessors.fromApplication(context, BookMapEntryPoint::class.java) }.getOrNull() }
        ?: return
    val repository = remember(access) { access.chapterKnowledge() }
    val store = remember(context) { BookMapReportStore(context) }
    val live by LiveReadingCursor.changes.collectAsStateWithLifecycle()
    val bound = remember(book,live) { LiveReadingCursor.scope(book) }
    val motion = rememberCoroutineScope()
    var report by remember(book.id, book.textVersion) { mutableStateOf<BookMapReport?>(null) }
    var hasStoredReport by remember(book.id, book.textVersion) { mutableStateOf(false) }
    var reportOpen by remember(book.id) { mutableStateOf(false) }
    var bandsOpen by remember(book.id) { mutableStateOf(false) }
    var bandConfirm by remember(book.id) { mutableStateOf<Triple<Int, Int, Int>?>(null) }
    var bands by remember(book.id) { mutableStateOf(emptyList<Pair<StoryBand,Int>>()) }
    var picked by remember(book.id) { mutableStateOf(emptySet<MapIssue>()) }
    var repair by remember(book.id) { mutableStateOf(false) }
    var allowManual by remember(book.id) { mutableStateOf(false) }
    var reviewConfirm by remember(book.id) { mutableStateOf(false) }
    var question by remember(book.id) { mutableStateOf("") }
    var answers by remember(book.id) { mutableStateOf(emptyList<MapReviewAnswer>()) }
    var failure by remember(book.id) { mutableStateOf(false) }
    var operation by remember(book.id) { mutableStateOf<Job?>(null) }
    val busy = operation != null

    suspend fun reloadBands() {
        val snapshot = loadRecap?.invoke() ?: repository.visibleRecap(book.id)
        val leaves = snapshot.chapters.map(StoryMap::from).associateBy { it.chapter }
        val ends = snapshot.chapters.associate { it.entry.chapterIndex to it.entry.sourceEnd }
        bands = leaves.values.flatMap { it.bands }.filter { StoryMap.validBand(it,leaves) }
            .distinctBy { it.first to it.last }.sortedByDescending { it.last }
            .mapNotNull { band -> ends[band.last]?.let { band to it } }
    }

    fun act(block: suspend () -> Unit) {
        if (operation != null) return
        failure = false
        val task = motion.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try { block() }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { failure = true }
            finally { operation = null }
        }
        operation = task
        task.start()
    }

    LaunchedEffect(book.id, book.textVersion, workId, workState) {
        val revision = try { withContext(Dispatchers.IO) { access.library().bookTextRevision(book.id) } }
            catch (cancelled: CancellationException) { throw cancelled }
            catch (_: Exception) { report = null; hasStoredReport = false; return@LaunchedEffect }
        store.observe(book.id).collect { value ->
            val stored = value?.takeIf { it.revision == revision }
            hasStoredReport = stored != null
            val fresh = stored ?: BookMapReport(revision, emptyList())
            if (report != fresh) {
                picked = picked.intersect(fresh.issues.toSet())
                if (report?.revision != fresh.revision) answers = emptyList()
            }
            report = fresh
        }
    }
    LaunchedEffect(bandsOpen, bound, book.textVersion) {
        if (bandsOpen) try { reloadBands() }
        catch (cancelled: CancellationException) { throw cancelled }
        catch (_: Exception) { bands = emptyList() }
    }
    val visible = report?.issues.orEmpty().filter { it.visible(bound) }
    val selection = picked.intersect(visible.toSet())
    if (reportOpen) {
        LaunchedEffect(bound) {
            picked = selection
            answers = answers.filter { it.visible(bound) }
            if (selection.isEmpty()) repair = false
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
        } else AssistChip(onClick = openReport, label = { Text(stringResource(R.string.map_check_report)) })
    }
    if (chapters.size >= 8) AssistChip(onClick = { failure = false; bandsOpen = true },
        label = { Text(stringResource(R.string.map_band_title)) })
    if (reportOpen && !repair && !reviewConfirm) {
        val dismissReport: () -> Unit = { reportOpen = false; failure = false; operation?.cancel() }
        Dialog(
            onDismissRequest = dismissReport,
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
                            onClick = dismissReport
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
                        Spacer(Modifier.height(16.dp))
                        Column(
                            Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState()),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            val current = report
                            Text(stringResource(if (visible.isEmpty()) R.string.map_check_no_issues else R.string.map_check_local),
                                style = MaterialTheme.typography.bodyMedium)
                            if (visible.isNotEmpty()) LazyColumn(Modifier.fillMaxWidth().heightIn(max = 220.dp)) {
                                items(visible, key = { "${it.chapter}/${it.kind.name}" }) { issue ->
                                    val kind = stringResource(when (issue.kind) {
                                        MapIssueKind.MISSING -> R.string.map_issue_missing
                                        MapIssueKind.EVIDENCE -> R.string.map_issue_evidence
                                        MapIssueKind.BRIEF_LENGTH -> R.string.map_issue_brief
                                        MapIssueKind.OUTLINE_LENGTH -> R.string.map_issue_outline
                                        MapIssueKind.UNAVAILABLE -> R.string.map_issue_unavailable
                                    })
                                    val label = stringResource(R.string.map_issue_at,issue.chapter + 1,kind)
                                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(issue in selection,
                                        enabled = !busy && issue.kind != MapIssueKind.UNAVAILABLE, role = Role.Checkbox) { checked ->
                                        picked = if (checked) selection + issue else selection - issue
                                    }, verticalAlignment = Alignment.CenterVertically) {
                                        Checkbox(issue in selection, onCheckedChange = null, enabled = issue.kind != MapIssueKind.UNAVAILABLE)
                                        Spacer(Modifier.width(6.dp))
                                        Text(label, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                        if (onLocateChapter != null) TextButton(onClick = {
                                            dismissReport()
                                            onLocateChapter(issue.chapter)
                                        }) { Text(stringResource(R.string.map_locate_chapter)) }
                                    }
                                }
                            }
                            val repaired = current?.repaired.orEmpty().count { it < bound.maxChapterIndex ||
                                it == bound.maxChapterIndex && chapters.any { chapter -> chapter.chapterIndex == it && chapter.charCount <= bound.maxCharOffset } }
                            if (repaired > 0) Text(stringResource(R.string.map_check_repaired,repaired), style = MaterialTheme.typography.bodySmall)
                            if (current?.invalidatedBands.orEmpty().any { index -> index < bound.maxChapterIndex ||
                                    index == bound.maxChapterIndex && chapters.any { it.chapterIndex == index && it.charCount <= bound.maxCharOffset } }) {
                                Text(stringResource(R.string.map_check_expired_bands), style = MaterialTheme.typography.bodySmall)
                            }
                            val modelNotes = listOfNotNull(current?.reviewed?.takeIf { it.visible(bound) }) + answers.filter { it.visible(bound) }
                            if (modelNotes.isNotEmpty()) {
                                Text(stringResource(R.string.map_check_suggestions), style = MaterialTheme.typography.titleSmall)
                                modelNotes.takeLast(4).forEach { Text(it.text, style = MaterialTheme.typography.bodySmall) }
                            }
                            if (current?.reviewFailed == true) Text(stringResource(R.string.map_check_review_failed), style = MaterialTheme.typography.bodySmall)
                            if (failure) Text(stringResource(R.string.map_action_failed), color = MaterialTheme.colorScheme.error)
                            if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                            if (current != null) {
                                Text(stringResource(R.string.map_check_model_cost), style = MaterialTheme.typography.bodySmall)
                                TextButton(onClick = { reviewConfirm = true }, enabled = available && !busy) {
                                    Text(stringResource(R.string.map_deep_check))
                                }
                                OutlinedTextField(question,{ question = it.take(1000) },Modifier.fillMaxWidth(),maxLines = 3,
                                    label = { Text(stringResource(R.string.map_ask_reviewer)) })
                                TextButton(onClick = {
                                    val submitted = question
                                    val prompt = submitted.trim()
                                    act {
                                        val reply = repository.reviewMap(book.id, current, prompt,
                                            previous = (answers.lastOrNull() ?: current.reviewed))
                                        answers = answers + reply
                                        question = afterMapReviewReply(question, submitted)
                                    }
                                }, enabled = available && !busy && question.isNotBlank()) { Text(stringResource(R.string.map_send_review_question)) }
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)
                        ) {
                            TextButton(onClick = dismissReport) { Text(stringResource(android.R.string.cancel)) }
                            if (selection.isNotEmpty()) TextButton(onClick = { allowManual = false; repair = true }, enabled = available && !busy) {
                                Text(stringResource(R.string.map_repair_selected, selection.map { it.chapter }.distinct().size))
                            }
                        }
                    }
                }
                }
            }
        }
    }

    if (reviewConfirm) AlertDialog(onDismissRequest = { reviewConfirm = false },
        title = { Text(stringResource(R.string.map_deep_check)) }, text = { Text(stringResource(R.string.map_check_model_cost)) },
        confirmButton = { TextButton(onClick = {
            reviewConfirm = false
            report?.let { current -> act { answers = answers + repository.reviewMap(book.id,current,null) } }
        }, enabled = available) { Text(stringResource(R.string.map_deep_check)) } },
        dismissButton = { TextButton(onClick = { reviewConfirm = false }) { Text(stringResource(android.R.string.cancel)) } })

    if (repair && selection.isNotEmpty()) {
        val manual = selection.any { it.manual }
        val regenerate = selection.filter { it.regenerates }.map { it.chapter + 1 }.distinct().sorted().joinToString()
        AlertDialog(onDismissRequest = { repair = false }, title = {
            Text(stringResource(R.string.map_repair_selected, selection.map { it.chapter }.distinct().size))
        }, text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(stringResource(R.string.map_repair_cost))
                if (regenerate.isNotEmpty()) Text(stringResource(R.string.map_repair_regenerate,regenerate))
                if (manual) Row(Modifier.toggleable(allowManual, role = Role.Checkbox, onValueChange = { allowManual = it }),
                    verticalAlignment = Alignment.CenterVertically) {
                    Checkbox(allowManual,onCheckedChange = null); Text(stringResource(R.string.map_repair_allow_edit))
                }
            }
        }, confirmButton = { TextButton(onClick = {
            repair = false
            report?.let { current -> act {
                repository.repairMap(book.id,current,selection,allowManual) { next -> report = next }
                picked = emptySet()
                answers = emptyList()
            } }
        }, enabled = available && (!manual || allowManual)) { Text(stringResource(R.string.map_repair_confirm)) } },
            dismissButton = { TextButton(onClick = { repair = false }) { Text(stringResource(android.R.string.cancel)) } })
    }

    if (bandsOpen && bandConfirm == null) {
        val dismissBands: () -> Unit = { bandsOpen = false; failure = false; operation?.cancel() }
        val last = chapters.lastOrNull { it.chapterIndex < bound.maxChapterIndex ||
            it.chapterIndex == bound.maxChapterIndex && it.charCount <= bound.maxCharOffset }?.chapterIndex ?: -1
        AlertDialog(onDismissRequest = dismissBands, title = { Text(stringResource(R.string.map_band_title)) },
            text = { Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (failure) Text(stringResource(R.string.map_band_needs_coverage), color = MaterialTheme.colorScheme.error)
                listOf(8,64,512).forEach { width ->
                    val end = (last + 1) / width * width - 1
                    val endChapter = chapters.firstOrNull { it.chapterIndex == end }
                    if (endChapter != null && end >= width - 1) {
                        val first = end + 1 - width
                        TextButton(onClick = { bandConfirm = Triple(first,end,endChapter.charCount) }, enabled = available && !busy) {
                            Text(stringResource(R.string.map_band_generate, first + 1, end + 1))
                        }
                    }
                }
                bands.filter { (band,end) -> bound.allowsPosition(band.last,end) }.forEach { (band,_) ->
                    Text(stringResource(R.string.map_picker_range,band.first+1,band.last+1,band.last-band.first+1),
                        style = MaterialTheme.typography.titleSmall)
                    Text(band.overview, style = MaterialTheme.typography.bodySmall)
                }
            } }, confirmButton = { TextButton(onClick = dismissBands) { Text(stringResource(android.R.string.ok)) } })
    }
    bandConfirm?.let { (first,last,end) ->
        val width = last - first + 1
        val maximum = width / 8 + width / 64 + width / 512
        AlertDialog(onDismissRequest = { bandConfirm = null }, title = { Text(stringResource(R.string.map_band_generate,first+1,last+1)) },
            text = { Text(stringResource(R.string.map_band_confirm,maximum)) },
            confirmButton = { TextButton(onClick = {
                bandConfirm = null
                report?.let { current -> act { repository.buildMapBand(book.id,first,last,current.revision,end); reloadBands() } }
            }, enabled = available && report != null && bound.allowsPosition(last,end)) { Text(stringResource(android.R.string.ok)) } },
            dismissButton = { TextButton(onClick = { bandConfirm = null }) { Text(stringResource(android.R.string.cancel)) } })
    }
}
