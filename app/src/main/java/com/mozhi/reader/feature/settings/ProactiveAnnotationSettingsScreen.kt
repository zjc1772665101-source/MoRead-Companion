package com.mozhi.reader.feature.settings

import com.mozhi.reader.core.datastore.todayCap

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import com.mozhi.reader.R
import com.mozhi.reader.ai.client.AiTask
import com.mozhi.reader.ui.theme.MoReadSpacing
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BorderColor
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.Groups
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mozhi.reader.core.datastore.AnnotationContextMode
import com.mozhi.reader.core.datastore.AnnotationDisplay
import com.mozhi.reader.core.datastore.AnnotationPreparation
import com.mozhi.reader.core.datastore.MAX_LIVE_DECISION_SECONDS
import com.mozhi.reader.core.datastore.MIN_LIVE_DECISION_SECONDS
import com.mozhi.reader.core.datastore.ProactiveAnnotationContextSettings
import com.mozhi.reader.core.datastore.BookProactiveAnnotationLimits
import com.mozhi.reader.core.datastore.ProactiveAnnotationLimits
import com.mozhi.reader.core.datastore.ProactiveAnnotationNotice
import com.mozhi.reader.core.datastore.ProactiveAnnotationTiming
import com.mozhi.reader.ui.components.MoReadBlock
import com.mozhi.reader.ui.components.MoReadNumberRow
import com.mozhi.reader.ui.components.MoReadRow
import com.mozhi.reader.ui.components.MoReadRowDivider
import com.mozhi.reader.ui.components.MoReadSecondaryPage
import com.mozhi.reader.ui.components.MoReadSection
import com.mozhi.reader.ui.components.MoReadSegmented
import com.mozhi.reader.ui.components.MoReadSlider
import com.mozhi.reader.ui.components.MoReadSwitchRow
import com.mozhi.reader.ui.components.MoReadValueRow
import com.mozhi.reader.ui.components.PersonaAvatarImage

/**
 * 全局页配置默认段评参数；[bookId] 非空时进入统一的本书共读控制中心。
 * 本书启停单独决定，修改参数即形成覆盖，可分别恢复各自的默认值。
 */
@Composable
fun ProactiveAnnotationSettingsScreen(
    bookId: Long?,
    onBack: () -> Unit,
    onOpenPrompts: () -> Unit = {},
    viewModel: SettingsViewModel = hiltViewModel()
) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val usedToday by viewModel.todayAnnotationCount.collectAsStateWithLifecycle()
    val mediaToday by viewModel.todayAnnotationMedia.collectAsStateWithLifecycle()
    val decisionsToday by viewModel.todayLiveDecisionCount.collectAsStateWithLifecycle()
    val bookViewModel = if (bookId != null) hiltViewModel<BookCompanionViewModel>() else null
    ProactiveAnnotationSettingsContent(
        bookId, state, onBack, viewModel::setAnnotationLimits,
        viewModel::setBookAnnotationLimits, viewModel::setProactiveAnnotations,
        viewModel::setAnnotationNotice, viewModel::setAnnotationPersonas, onOpenPrompts, viewModel::toggleAnnotationPersona,
        usedToday, mediaToday, viewModel::setAnnotationInterplay, viewModel::setAnnotationLiveDecision,
        onSetBookActivation = viewModel::setBookAnnotationActivation,
        onDecisionLimits = viewModel::setLiveDecisionLimits,
        onSetDisplay = viewModel::setAnnotationDisplay,
        onSetBarColor = viewModel::setInlineNoteBarColor,
        onSetInlineNoteFontScale = viewModel::setInlineNoteFontScale,
        decisionsToday = decisionsToday,
        bookStatus = {
            bookViewModel?.let {
                BookCompanionStatus(
                    vm = it,
                    settings = state,
                    onEnableShowAiAnnotations = { viewModel.setShowAiAnnotations(true) },
                    onProbeAcpModels = viewModel::probeAcpModels
                )
            }
        },
        bookSearch = { bookViewModel?.let { BookCompanionSearch(it) } },
        onSetOpenTrigger = viewModel::setAnnotationOpenTrigger,
        onSetGenerationMode = viewModel::setAnnotationGenerationMode,
        onProbeAcpModels = viewModel::probeAcpModels
    )
}

@Composable
internal fun ProactiveAnnotationSettingsContent(
    bookId: Long?,
    state: SettingsUiState,
    onBack: () -> Unit,
    onSetLimits: (ProactiveAnnotationLimits) -> Unit,
    onSetBookLimits: (Long, BookProactiveAnnotationLimits?) -> Unit,
    onSetEnabled: (Boolean) -> Unit,
    onSetNotice: (ProactiveAnnotationNotice) -> Unit,
    onSetPersonas: (Set<Long>) -> Unit = {},
    onOpenPrompts: () -> Unit = {},
    onTogglePersona: (Long) -> Unit = {},
    usedToday: Int = 0,
    mediaToday: com.mozhi.reader.core.datastore.ProactiveAnnotationQuotaState? = null,
    onSetInterplay: (Boolean) -> Unit = {},
    onSetLiveDecision: (Boolean) -> Unit = {},
    onDecisionLimits: (Int?, Int?) -> Unit = { _, _ -> },
    onSetDisplay: (AnnotationDisplay) -> Unit = {},
    onSetBarColor: (String) -> Unit = {},
    onSetInlineNoteFontScale: (Float) -> Unit = {},
    decisionsToday: Int = 0,
    onSetBookActivation: (Long, Boolean?) -> Unit = { _, _ -> },
    bookStatus: @Composable () -> Unit = {},
    bookSearch: @Composable () -> Unit = {},
    onSetOpenTrigger: (com.mozhi.reader.core.datastore.AnnotationOpenTrigger) -> Unit = {},
    onSetGenerationMode: (com.mozhi.reader.core.datastore.AnnotationGenerationMode) -> Unit = {},
    onProbeAcpModels: (com.mozhi.reader.core.acp.AcpBookRouteKey, Boolean) -> Unit = { _, _ -> }
) {
    val global = state.autonomy.annotationLimits
    val override = bookId?.let { state.autonomy.annotationLimitsByBook[it] }
    val perBookActive = override?.enabled == true
    val editing = if (bookId == null || !perBookActive) global else override.limits
    val preparation = AnnotationPreparation.from(editing)
    // Keep the persisted editor separate from the temporary, book-specific allowance.
    val effectiveToday = if (bookId == null) editing else
        editing.copy(dailyMax = state.autonomy.todayCap(bookId, false))

    val enabled = bookId?.let(state.autonomy::annotationEnabledFor) ?: state.autonomy.proactiveAnnotationsEnabled
    val guard = rememberUnreadPreparationGuard(listOf(bookId, editing, global, enabled))
    val currentAhead = preparation.unreadAhead(editing.aheadChapters)
    fun commit(next: ProactiveAnnotationLimits) {
        val nextAhead = AnnotationPreparation.from(next).unreadAhead(next.aheadChapters)
        guard(currentAhead, nextAhead) {
            if (bookId == null) onSetLimits(next)
            else onSetBookLimits(bookId, BookProactiveAnnotationLimits(true, next, override?.activation))
        }
    }

    var page by rememberSaveable(bookId) { mutableStateOf("overview") }
    var help by rememberSaveable { mutableStateOf(false) }
    var mapSettingsOpen by rememberSaveable { mutableStateOf(false) }
    val pages = rememberSaveableStateHolder()
    val editable = true // Editing a per-book value creates its override; no extra activation switch.
    val title = when (page) {
        "personas" -> stringResource(R.string.reading_annotation_personas_title)
        "context" -> stringResource(R.string.reading_annotation_context_title)
        "limits" -> stringResource(R.string.reading_annotation_limits_title)
        "notice" -> stringResource(R.string.reading_annotation_notice_title)
        else -> if (bookId == null) stringResource(R.string.reading_annotation_page_title)
        else stringResource(R.string.book_companion_page_title)
    }
    BackHandler(page != "overview") { page = "overview" }
    pages.SaveableStateProvider(page) {
        MoReadSecondaryPage(
            title = title,
            onBack = { if (page == "overview") onBack() else page = "overview" },
            listState = rememberLazyListState(),
            actions = {
                IconButton(onClick = { help = true }) {
                    Icon(
                        Icons.Outlined.Info,
                        if (bookId != null && page == "overview") stringResource(R.string.book_companion_info_desc)
                        else stringResource(R.string.reading_annotation_help_title)
                    )
                }
            }
        ) {
            if (!state.isLoaded) return@MoReadSecondaryPage
            if (page == "overview") {
                if (bookId == null) {
                    item {
                        MoReadSection(title = stringResource(R.string.book_companion_default_section)) {
                            MoReadSwitchRow(
                                icon = Icons.Outlined.BorderColor,
                                title = stringResource(R.string.settings_proactive_annotations),
                                subtitle = stringResource(R.string.book_companion_default_switch_subtitle),
                                checked = state.autonomy.proactiveAnnotationsEnabled,
                                onCheckedChange = { next ->
                                    guard(-1, if (next) currentAhead else -1) { onSetEnabled(next) }
                                }
                            )
                        }
                    }
                    item {
                        MoReadSection(title = stringResource(R.string.reading_map_settings_title)) {
                            StoryMapFollowSwitchRow(state)
                            MoReadRowDivider()
                            MoReadRow(
                                title = stringResource(R.string.reading_map_settings_entry),
                                subtitle = rememberStoryMapSettingsSummary(),
                                onClick = { mapSettingsOpen = true }
                            )
                        }
                    }
                } else {
                    item(key = "book-companion-status") { bookStatus() }
                    item(key = "book-companion-activation") {
                        MoReadSection(
                            title = stringResource(R.string.book_companion_activation_section),
                            footer = stringResource(R.string.book_companion_activation_footer)
                        ) {
                            MoReadSwitchRow(
                                icon = Icons.Outlined.BorderColor,
                                title = stringResource(R.string.book_companion_activation_title),
                                subtitle = stringResource(
                                    if (override?.activation == null) R.string.book_companion_activation_follow
                                    else R.string.book_companion_activation_override
                                ),
                                checked = state.autonomy.annotationEnabledFor(bookId),
                                onCheckedChange = { next ->
                                    guard(-1, if (next) currentAhead else -1) {
                                        onSetBookActivation(bookId, next.takeUnless { it == state.autonomy.proactiveAnnotationsEnabled })
                                    }
                                }
                            )

                            MoReadRowDivider()
                            if (perBookActive) {
                                MoReadRow(
                                    title = stringResource(R.string.book_companion_reset_limits),
                                    subtitle = stringResource(R.string.book_companion_custom_limits_summary),
                                    onClick = {
                                        val restored = AnnotationPreparation.from(global).unreadAhead(global.aheadChapters)
                                        guard(currentAhead, restored) { onSetBookLimits(bookId, null) }
                                    }
                                )
                            } else {
                                MoReadBlock {
                                    Text(
                                        stringResource(R.string.book_companion_default_limits_hint),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                        }
                    }
                }
                val preparationContent: @Composable () -> Unit = {
                    MoReadBlock(title = stringResource(R.string.annotation_upgrade_preparation)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val preparationLabels = AnnotationPreparation.entries.associateWith { mode ->
                                stringResource(
                                    if (mode == AnnotationPreparation.CURRENT_AND_NEXT)
                                        R.string.reading_annotation_prepare_next_short
                                    else mode.labelRes()
                                )
                            }
                            MoReadSegmented(
                                options = AnnotationPreparation.entries,
                                selected = preparation,
                                onSelect = { commit(it.applyTo(editing)) },
                                label = preparationLabels::getValue
                            )
                            val preparationHint = when (preparation) {
                                AnnotationPreparation.FOLLOW_READING -> stringResource(
                                    if (editing.timing == ProactiveAnnotationTiming.AFTER_CHAPTER_COMPLETE)
                                        R.string.annotation_upgrade_prepare_legacy
                                    else R.string.annotation_upgrade_prepare_follow_hint
                                )
                                AnnotationPreparation.CURRENT_CHAPTER ->
                                    stringResource(R.string.reading_annotation_prepare_current_hint)
                                AnnotationPreparation.CURRENT_AND_NEXT ->
                                    stringResource(R.string.reading_annotation_prepare_next_hint)
                                AnnotationPreparation.CUSTOM ->
                                    stringResource(R.string.reading_annotation_prepare_custom_hint, editing.aheadChapters)
                            }
                            Text(
                                text = stringResource(preparation.labelRes()) + " · " + preparationHint,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    if (preparation == AnnotationPreparation.CUSTOM) {
                        MoReadRowDivider()
                        MoReadNumberRow(
                            title = stringResource(R.string.annotation_ahead_title),
                            subtitle = stringResource(R.string.annotation_ahead_summary),
                            value = editing.aheadChapters,
                            range = 2..ProactiveAnnotationLimits.MAX_AHEAD_CHAPTERS,
                            unit = stringResource(R.string.annotation_unit_chapter),
                            enabled = editable,
                            onValueChange = { next -> next?.let { commit(preparation.applyTo(editing, it)) } }
                        )
                    }
                }
                val globalInteractionContent: @Composable () -> Unit = {
                    MoReadBlock(title = stringResource(R.string.annotation_upgrade_display)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val displayLabels = AnnotationDisplay.entries.associateWith { stringResource(it.labelRes()) }
                            MoReadSegmented(
                                options = AnnotationDisplay.entries,
                                selected = state.autonomy.annotationDisplay,
                                onSelect = onSetDisplay,
                                label = displayLabels::getValue
                            )
                            Text(
                                text = stringResource(R.string.annotation_upgrade_display_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (state.autonomy.annotationDisplay != AnnotationDisplay.COLLAPSED) {
                                com.mozhi.reader.feature.reader.InlineNoteBarColorPicker(
                                    selected = state.autonomy.inlineNoteBarColor,
                                    onSelect = onSetBarColor
                                )
                                com.mozhi.reader.feature.reader.InlineNoteFontSizeControl(
                                    scale = state.autonomy.inlineNoteFontScale,
                                    onSelect = onSetInlineNoteFontScale
                                )
                            }
                        }
                    }
                    MoReadRowDivider()
                    MoReadBlock(title = stringResource(R.string.annotation_open_trigger)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val triggerLabels = com.mozhi.reader.core.datastore.AnnotationOpenTrigger.entries.associateWith {
                                stringResource(
                                    when (it) {
                                        com.mozhi.reader.core.datastore.AnnotationOpenTrigger.DOUBLE_TAP ->
                                            R.string.annotation_open_trigger_double_tap
                                        com.mozhi.reader.core.datastore.AnnotationOpenTrigger.SINGLE_TAP ->
                                            R.string.annotation_open_trigger_single_tap
                                    }
                                )
                            }
                            MoReadSegmented(
                                options = com.mozhi.reader.core.datastore.AnnotationOpenTrigger.entries,
                                selected = state.autonomy.annotationOpenTrigger,
                                onSelect = onSetOpenTrigger,
                                label = triggerLabels::getValue
                            )
                            Text(
                                text = stringResource(R.string.annotation_open_trigger_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    MoReadRowDivider()
                    MoReadBlock(title = stringResource(R.string.annotation_generation_mode)) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            val modeLabels = com.mozhi.reader.core.datastore.AnnotationGenerationMode.entries.associateWith {
                                stringResource(
                                    when (it) {
                                        com.mozhi.reader.core.datastore.AnnotationGenerationMode.CHAPTER_BATCH ->
                                            R.string.annotation_generation_mode_batch
                                        com.mozhi.reader.core.datastore.AnnotationGenerationMode.CACHED_PER_PARAGRAPH ->
                                            R.string.annotation_generation_mode_cached
                                        com.mozhi.reader.core.datastore.AnnotationGenerationMode.PER_PARAGRAPH ->
                                            R.string.annotation_generation_mode_per_paragraph
                                    }
                                )
                            }
                            MoReadSegmented(
                                options = com.mozhi.reader.core.datastore.AnnotationGenerationMode.entries,
                                selected = state.autonomy.annotationGenerationMode,
                                onSelect = onSetGenerationMode,
                                label = modeLabels::getValue
                            )
                            Text(
                                text = stringResource(
                                    when (state.autonomy.annotationGenerationMode) {
                                        com.mozhi.reader.core.datastore.AnnotationGenerationMode.CHAPTER_BATCH ->
                                            R.string.annotation_generation_mode_batch_hint
                                        com.mozhi.reader.core.datastore.AnnotationGenerationMode.CACHED_PER_PARAGRAPH ->
                                            R.string.annotation_generation_mode_cached_hint
                                        com.mozhi.reader.core.datastore.AnnotationGenerationMode.PER_PARAGRAPH ->
                                            R.string.annotation_generation_mode_per_paragraph_hint
                                    }
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    MoReadRowDivider()
                    MoReadSwitchRow(
                        title = stringResource(R.string.dwell_improv),
                        subtitle = stringResource(R.string.reading_annotation_live_hint),
                        checked = state.autonomy.annotationLiveDecision,
                        onCheckedChange = onSetLiveDecision
                    )
                    if (state.autonomy.annotationLiveDecision) {
                        MoReadRowDivider()
                        MoReadNumberRow(
                            title = stringResource(R.string.annotation_upgrade_interval),
                            subtitle = stringResource(R.string.annotation_upgrade_interval_hint),
                            value = (state.autonomy.decisionPause / 1000).toInt(),
                            range = MIN_LIVE_DECISION_SECONDS..MAX_LIVE_DECISION_SECONDS,
                            unit = stringResource(R.string.annotation_upgrade_seconds),
                            onValueChange = { onDecisionLimits(null, it) }
                        )
                        MoReadRowDivider()
                        MoReadNumberRow(
                            title = stringResource(R.string.cadence_cap),
                            value = state.autonomy.decisionCap,
                            range = 1..1440,
                            onValueChange = { onDecisionLimits(it, null) }
                        )
                        MoReadRowDivider()
                        val todayDecisionCap = bookId?.let { state.autonomy.todayCap(it, true) } ?: state.autonomy.decisionCap
                        MoReadValueRow(
                            title = stringResource(R.string.annotation_upgrade_decisions_today),
                            subtitle = stringResource(R.string.book_companion_used_today_shared),
                            value = "$decisionsToday / $todayDecisionCap"
                        )
                        MoReadRowDivider()
                        TaskOverrideRow(
                            task = AiTask.LIVE,
                            state = state,
                            title = stringResource(R.string.reading_annotation_live_model),
                            onProbeAcpModels = onProbeAcpModels
                        )
                    }
                }
                if (bookId == null) {
                    item {
                        MoReadSection(title = stringResource(R.string.reading_annotation_section_interaction)) {
                            preparationContent()
                            MoReadRowDivider()
                            globalInteractionContent()
                        }
                    }
                } else {
                    item {
                        MoReadSection(title = stringResource(R.string.reading_annotation_section_book_prepare)) {
                            preparationContent()
                        }
                    }
                    item {
                        MoReadSection(
                            title = stringResource(R.string.reading_annotation_section_global_interaction),
                            footer = stringResource(R.string.reading_annotation_global_scope_hint)
                        ) {
                            globalInteractionContent()
                            MoReadRowDivider()
                            val selected = state.autonomy.annotationPersonaIds
                            MoReadRow(
                                icon = Icons.Outlined.Groups,
                                title = stringResource(R.string.reading_annotation_personas_title),
                                subtitle = if (selected.isEmpty()) stringResource(R.string.reading_annotation_personas_follow)
                                else stringResource(R.string.reading_annotation_personas_count, selected.size),
                                onClick = { page = "personas" }
                            )
                        }
                    }
                }
                item {
                    MoReadSection(title = stringResource(R.string.reading_annotation_section_limits)) {
                        MoReadRow(
                            title = stringResource(R.string.reading_annotation_limits_title),
                            subtitle = if (editing.adaptiveDensity)
                                stringResource(R.string.annotation_upgrade_density_summary, editing.minPerChapter, editing.maxPerChapter)
                            else editing.summary(),
                            onClick = { page = "limits" }
                        )
                        MoReadRowDivider()
                        MoReadValueRow(
                            title = stringResource(R.string.book_companion_used_today_title),
                            subtitle = stringResource(R.string.book_companion_used_today_shared),
                            value = when {
                                effectiveToday.dailyUnlimited ->
                                    stringResource(R.string.reading_annotation_used_count, usedToday)
                                usedToday >= effectiveToday.dailyMax ->
                                    stringResource(R.string.reading_annotation_used_progress_reset, usedToday, effectiveToday.dailyMax)
                                else ->
                                    stringResource(R.string.reading_annotation_used_progress, usedToday, effectiveToday.dailyMax)
                            }
                        )
                    }
                }
                if (bookId == null) item {
                    MoReadSection(title = stringResource(R.string.reading_annotation_section_personas)) {
                        val selected = state.autonomy.annotationPersonaIds
                        MoReadRow(
                            icon = Icons.Outlined.Groups,
                            title = stringResource(R.string.reading_annotation_personas_title),
                            subtitle = if (selected.isEmpty()) stringResource(R.string.reading_annotation_personas_follow)
                            else stringResource(R.string.reading_annotation_personas_count, selected.size),
                            onClick = { page = "personas" }
                        )
                        MoReadRowDivider()
                        MoReadRow(
                            icon = Icons.Outlined.EditNote,
                            title = stringResource(R.string.reading_annotation_prompts_title),
                            subtitle = stringResource(
                                R.string.reading_annotation_prompts_enabled,
                                state.autonomy.annotationPrompts.count { it.enabled }
                            ),
                            onClick = onOpenPrompts
                        )
                        MoReadRowDivider()
                        MoReadRow(
                            title = stringResource(R.string.reading_annotation_notice_title),
                            subtitle = noticeLabel(state.autonomy.annotationNotice),
                            onClick = { page = "notice" }
                        )
                    }
                }
                item {
                    MoReadSection(
                        title = stringResource(R.string.reading_annotation_section_more),
                        footer = if (bookId != null) stringResource(R.string.book_companion_global_scope_note) else null
                    ) {
                        MoReadRow(
                            title = stringResource(R.string.reading_annotation_context_title),
                            subtitle = stringResource(
                                R.string.reading_annotation_context_summary,
                                editing.context.mode.label,
                                editing.context.budgetChars
                            ),
                            onClick = { page = "context" }
                        )
                    }
                }
                if (bookId != null) item(key = "book-companion-search") { bookSearch() }
            }
            if (page == "personas") item {
                val selected = state.autonomy.annotationPersonaIds
                val followName = state.personas.firstOrNull { it.id == state.activePersonaId }?.name
                    ?: state.personas.firstOrNull()?.name
                    ?: stringResource(R.string.reading_annotation_personas_none)
                MoReadSection(title = "选择伴读", footer = "可多选；每日额度由所有伴读共享。") {
                    MoReadRow(title = "跟随当前伴读", subtitle = followName,
                        onClick = { onSetPersonas(emptySet()) }, trailing = { RadioButton(selected.isEmpty(), { onSetPersonas(emptySet()) }) })
                    state.personas.forEach { persona ->
                        MoReadRowDivider()
                        MoReadRow(title = persona.name, onClick = { onTogglePersona(persona.id) }, trailing = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                PersonaAvatarImage(persona.name, persona.avatarPath, Modifier.size(32.dp))
                                Checkbox(persona.id in selected, { onTogglePersona(persona.id) })
                            }
                        })
                    }
                }
            }
            // 只有一位伴读时没有「互相」可言，开关不出现。
            if (page == "personas" && state.autonomy.annotationPersonaIds.size >= 2) item {
                MoReadSection(title = stringResource(R.string.annotation_interplay_section),
                    footer = stringResource(R.string.annotation_interplay_footer)) {
                    MoReadSwitchRow(title = stringResource(R.string.annotation_interplay),
                        subtitle = stringResource(R.string.annotation_interplay_summary),
                        checked = state.autonomy.annotationInterplay, onCheckedChange = onSetInterplay)
                }
            }
            if (page == "context") item {
                MoReadSection(title = "阅读资料预算", footer = stringResource(R.string.annotation_context_auto_lookup)) {
                    MoReadBlock {
                        MoReadSegmented(options = AnnotationContextMode.entries.toList(), selected = editing.context.mode,
                            onSelect = { commit(editing.copy(context = editing.context.copy(mode = it))) }, enabled = editable, label = { it.label })
                    }
                    MoReadValueRow(title = "阅读资料上限", value = "每次 ${editing.context.budgetChars} 字符")
                    if (editing.context.mode == AnnotationContextMode.CUSTOM) MoReadBlock {
                        MoReadNumberRow(title = "自定义上限", value = editing.context.budgetChars, enabled = editable, step = 1000,
                            range = ProactiveAnnotationContextSettings.MIN_CHARS..ProactiveAnnotationContextSettings.MAX_CHARS,
                            onValueChange = { next -> next?.let { commit(editing.copy(context = editing.context.copy(customChars = it).normalized())) } })
                    }
                }
            }
            if (page == "limits") {
                item { AnnotationUsageCard(effectiveToday, usedToday, mediaToday) }
                if (editable) item {
                    val preset = editing.copy(minPerChapter = 7, maxPerChapter = 10, adaptiveDensity = true).normalized()
                    MoReadSection {
                        MoReadRow(title = stringResource(R.string.annotation_upgrade_density_default),
                            subtitle = stringResource(R.string.annotation_upgrade_density_summary, 7, 10),
                            onClick = { if (editing != preset) commit(preset) })
                    }
                }
                item {
                    val unit = stringResource(R.string.annotation_unit_count)
                    MoReadSection(title = stringResource(R.string.annotation_limits_chapter_section),
                        footer = stringResource(R.string.annotation_limits_chapter_footer)) {
                        MoReadNumberRow(title = stringResource(R.string.annotation_limits_min),
                            subtitle = stringResource(R.string.annotation_limits_min_summary),
                            value = editing.minPerChapter, range = 0..ProactiveAnnotationLimits.MAX_PER_CHAPTER,
                            unit = unit, enabled = editable,
                            onValueChange = { next -> next?.let { commit(editing.withMinPerChapter(it)) } })
                        MoReadRowDivider(inset = MoReadSpacing.l)
                        MoReadNumberRow(title = stringResource(R.string.annotation_limits_max),
                            subtitle = stringResource(R.string.annotation_limits_max_summary),
                            value = editing.maxPerChapter.orNullIfUnlimited(), range = 1..ProactiveAnnotationLimits.MAX_PER_CHAPTER,
                            unit = unit, allowUnlimited = true, enabled = editable,
                            onValueChange = { commit(editing.copy(maxPerChapter = it.orUnlimited(), adaptiveDensity = false).normalized()) })
                    }
                }
                item {
                    MoReadSection(title = stringResource(R.string.annotation_limits_image_section),
                        footer = stringResource(R.string.annotation_limits_image_footer)) {
                        MoReadNumberRow(title = stringResource(R.string.annotation_limits_image_chapter),
                            subtitle = stringResource(R.string.annotation_limits_image_chapter_summary),
                            value = editing.maxImagesPerChapter, range = 1..ProactiveAnnotationLimits.MAX_IMAGES_PER_CHAPTER,
                            unit = stringResource(R.string.annotation_unit_image), enabled = editable,
                            onValueChange = { next -> next?.let { commit(editing.copy(maxImagesPerChapter = it).normalized()) } })
                    }
                }
                item {
                    val unit = stringResource(R.string.annotation_unit_count)
                    MoReadSection(title = stringResource(R.string.annotation_limits_daily_section),
                        footer = stringResource(R.string.annotation_limits_daily_footer)) {
                        MoReadNumberRow(title = stringResource(R.string.annotation_limits_daily_comments),
                            subtitle = stringResource(R.string.annotation_limits_daily_comments_summary),
                            value = editing.dailyMax.orNullIfUnlimited(), range = 1..ProactiveAnnotationLimits.MAX_DAILY,
                            unit = unit, allowUnlimited = true, enabled = editable,
                            onValueChange = { commit(editing.copy(dailyMax = it.orUnlimited()).normalized()) })
                        MoReadRowDivider(inset = MoReadSpacing.l)
                        MoReadNumberRow(title = stringResource(R.string.annotation_limits_daily_voice),
                            subtitle = stringResource(R.string.annotation_limits_daily_voice_summary),
                            value = editing.dailyVoiceMax.orNullIfUnlimited(), range = 0..ProactiveAnnotationLimits.MAX_DAILY,
                            unit = unit, allowUnlimited = true, enabled = editable,
                            onValueChange = { commit(editing.copy(dailyVoiceMax = it.orUnlimited()).normalized()) })
                        MoReadRowDivider(inset = MoReadSpacing.l)
                        MoReadNumberRow(title = stringResource(R.string.annotation_limits_daily_image),
                            subtitle = stringResource(R.string.annotation_limits_daily_image_summary),
                            value = editing.dailyImageMax.orNullIfUnlimited(), range = 0..ProactiveAnnotationLimits.MAX_DAILY,
                            unit = unit, allowUnlimited = true, enabled = editable,
                            onValueChange = { commit(editing.copy(dailyImageMax = it.orUnlimited()).normalized()) })
                    }
                }
            }
            if (page == "notice" && bookId == null) item {
                MoReadSection(title = "提示方式", footer = "点开页边的原句，可以接着和伴读聊。") {
                    ProactiveAnnotationNotice.entries.forEach { mode ->
                        MoReadRow(title = noticeLabel(mode), subtitle = when (mode) {
                            ProactiveAnnotationNotice.OFF -> "静默写入"
                            ProactiveAnnotationNotice.BUILT_IN -> "不额外调用模型"
                            ProactiveAnnotationNotice.FAST_MODEL -> "每次额外一次快速模型调用"
                        }, onClick = { onSetNotice(mode) }, trailing = { RadioButton(state.autonomy.annotationNotice == mode, { onSetNotice(mode) }) })
                    }
                    if (state.autonomy.annotationNotice != ProactiveAnnotationNotice.OFF) MoReadBlock {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(9.dp)) {
                            PersonaAvatarImage("知墨", null, Modifier.size(30.dp))
                            Text(if (state.autonomy.annotationNotice == ProactiveAnnotationNotice.FAST_MODEL) "还挺有意思，你怎么看？" else "知墨 写了 3 条段评",
                                style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }
            }
        }
    }
    if (mapSettingsOpen) {
        StoryMapSettingsDialog(state = state, onDismiss = { mapSettingsOpen = false }, onProbeAcpModels = onProbeAcpModels)
    }
    if (help) AlertDialog(
        onDismissRequest = { help = false },
        title = {
            Text(
                if (bookId != null && page == "overview") stringResource(R.string.book_companion_info_desc)
                else stringResource(R.string.reading_annotation_help_title)
            )
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(when (page) {
                    "context" -> stringResource(R.string.annotation_help_context)
                    "limits" -> stringResource(R.string.annotation_help_limits)
                    "notice" -> stringResource(R.string.annotation_help_notice)
                    "personas" -> stringResource(R.string.annotation_help_personas)
                    else -> stringResource(R.string.book_companion_help_overview)
                })
            }
        },
        confirmButton = {
            TextButton(onClick = { help = false }) {
                Text(stringResource(R.string.reading_annotation_help_ok))
            }
        }
    )
}

internal fun AnnotationPreparation.labelRes(): Int = when (this) {
    AnnotationPreparation.FOLLOW_READING -> R.string.annotation_upgrade_prepare_follow
    AnnotationPreparation.CURRENT_CHAPTER -> R.string.annotation_upgrade_prepare_current
    AnnotationPreparation.CURRENT_AND_NEXT -> R.string.annotation_upgrade_prepare_next
    AnnotationPreparation.CUSTOM -> R.string.annotation_upgrade_prepare_custom
}

private fun AnnotationDisplay.labelRes(): Int = when (this) {
    AnnotationDisplay.SMART -> R.string.annotation_upgrade_display_smart
    AnnotationDisplay.EXPANDED -> R.string.annotation_upgrade_display_expanded
    AnnotationDisplay.COLLAPSED -> R.string.annotation_upgrade_display_collapsed
}

/** Opening up unread chapters is a change in disclosure, not just a presentation setting. */
@Composable
internal fun rememberUnreadPreparationGuard(owner: Any?): (Int, Int, () -> Unit) -> Unit {
    var pending by androidx.compose.runtime.remember(owner) { mutableStateOf<Pair<Int, () -> Unit>?>(null) }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_PAUSE) { pending = null }
    pending?.let { (ahead, apply) ->
        AlertDialog(
            onDismissRequest = { pending = null },
            title = { Text(stringResource(R.string.annotation_upgrade_preparation)) },
            text = { Text(stringResource(R.string.annotation_unread_consent, ahead + 1)) },
            confirmButton = { TextButton(onClick = { if (pending != null) { pending = null; apply() } }) {
                Text(stringResource(android.R.string.ok))
            } },
            dismissButton = { TextButton(onClick = { pending = null }) { Text(stringResource(android.R.string.cancel)) } }
        )
    }
    return { from, to, change -> if (to > from) pending = to to change else change() }
}

private fun noticeLabel(mode: ProactiveAnnotationNotice): String = when (mode) {
    ProactiveAnnotationNotice.OFF -> "不提示"
    ProactiveAnnotationNotice.BUILT_IN -> "内置提示"
    ProactiveAnnotationNotice.FAST_MODEL -> "快速模型 · 角色互动"
}

private fun Int.orNullIfUnlimited(): Int? = takeUnless { it == ProactiveAnnotationLimits.UNLIMITED }
private fun Int?.orUnlimited(): Int = this ?: ProactiveAnnotationLimits.UNLIMITED

/** 额度页顶部的今日用量：大号计数 + 一条进度轨，让「还剩多少」不用自己算。 */
@Composable
private fun AnnotationUsageCard(
    limits: ProactiveAnnotationLimits,
    usedToday: Int,
    mediaToday: com.mozhi.reader.core.datastore.ProactiveAnnotationQuotaState? = null
) {
    val reached = !limits.dailyUnlimited && usedToday >= limits.dailyMax
    MoReadSection {
        MoReadBlock {
            Text(stringResource(R.string.annotation_usage_title), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row {
                Text(usedToday.toString(), style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Medium,
                    color = if (reached) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.alignByBaseline())
                Text(
                    if (limits.dailyUnlimited) stringResource(R.string.annotation_usage_unlimited)
                    else stringResource(R.string.annotation_usage_of, limits.dailyMax),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.alignByBaseline().padding(start = MoReadSpacing.xs).weight(1f)
                )
                if (!limits.dailyUnlimited) Text(
                    if (reached) stringResource(R.string.annotation_usage_reached)
                    else stringResource(R.string.annotation_usage_remaining, limits.dailyMax - usedToday),
                    style = MaterialTheme.typography.labelMedium,
                    color = if (reached) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    modifier = Modifier.alignByBaseline()
                )
            }
            if (!limits.dailyUnlimited) {
                val fraction = (usedToday.toFloat() / limits.dailyMax.coerceAtLeast(1)).coerceIn(0f, 1f)
                Box(Modifier.fillMaxWidth().height(6.dp).clip(CircleShape)
                    .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.16f))) {
                    Box(Modifier.fillMaxWidth(fraction).height(6.dp).clip(CircleShape)
                        .background(if (reached) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary))
                }
            }
            val noLimit = stringResource(R.string.annotation_usage_extra_unlimited)
            Text(limits.summary(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            // 语音与插图写「已用 / 上限」：只写上限的话，用户分不清是没生成还是没轮到。
            Text(
                stringResource(R.string.annotation_usage_media,
                    mediaToday?.voiceCount ?: 0, limits.dailyVoiceMax.orNullIfUnlimited()?.toString() ?: noLimit,
                    mediaToday?.imageCount ?: 0, limits.dailyImageMax.orNullIfUnlimited()?.toString() ?: noLimit),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            val failures = mediaToday?.imageFailureCount ?: 0
            if (failures > 0) Text(
                pluralStringResource(R.plurals.annotation_usage_image_failures, failures, failures),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error
            )
        }
    }
}
