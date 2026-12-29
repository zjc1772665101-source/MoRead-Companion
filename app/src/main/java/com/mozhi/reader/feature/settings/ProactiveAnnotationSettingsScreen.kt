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
    val bookViewModel = if (bookId != null) hiltViewModel<BookCompanionViewModel>() else null
    ProactiveAnnotationSettingsContent(
        bookId, state, onBack, viewModel::setAnnotationLimits,
        viewModel::setBookAnnotationLimits, viewModel::setProactiveAnnotations,
        viewModel::setAnnotationNotice, viewModel::setAnnotationPersonas, onOpenPrompts, viewModel::toggleAnnotationPersona,
        usedToday, mediaToday, viewModel::setAnnotationInterplay, viewModel::setAnnotationDwell, viewModel::setAnnotationLiveDecision, viewModel::setAnnotationLiveCadence,
        onSetBookActivation = viewModel::setBookAnnotationActivation,
        onDecisionLimits = viewModel::setDecisionLimits,
        bookStatus = {
            bookViewModel?.let {
                BookCompanionStatus(
                    vm = it,
                    settings = state,
                    onEnableShowAiAnnotations = { viewModel.setShowAiAnnotations(true) }
                )
            }
        },
        bookSearch = { bookViewModel?.let { BookCompanionSearch(it) } }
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
    onSetDwell: (Boolean) -> Unit = {},
    onSetLiveDecision: (Boolean) -> Unit = {},
    onSetCadence: (com.mozhi.reader.core.datastore.LiveCadence) -> Unit = {},
    onDecisionLimits: (Int?, Int?) -> Unit = { _, _ -> },
    onSetBookActivation: (Long, Boolean?) -> Unit = { _, _ -> },
    bookStatus: @Composable () -> Unit = {},
    bookSearch: @Composable () -> Unit = {}
) {
    val global = state.autonomy.annotationLimits
    val override = bookId?.let { state.autonomy.annotationLimitsByBook[it] }
    val perBookActive = override?.enabled == true
    val editing = if (bookId == null || !perBookActive) global else override.limits
    // Keep the persisted editor separate from the temporary, book-specific allowance.
    val effectiveToday = if (bookId == null) editing else
        editing.copy(dailyMax = state.autonomy.todayCap(bookId, false))

    fun commit(next: ProactiveAnnotationLimits) {
        if (bookId == null) {
            onSetLimits(next)
        } else {
            onSetBookLimits(bookId, BookProactiveAnnotationLimits(true, next, override?.activation))
        }
    }

    var page by rememberSaveable(bookId) { mutableStateOf("overview") }
    var help by rememberSaveable { mutableStateOf(false) }
    val pages = rememberSaveableStateHolder()
    val editable = true // Editing a per-book value creates its override; no extra activation switch.
    val title = when (page) {
        "personas" -> "参与段评的伴读"
        "timing" -> stringResource(R.string.interaction_settings)
        "context" -> "前文与上下文"
        "limits" -> "数量与额度"
        "notice" -> "伴读弹幕"
        else -> if (bookId == null) "随读段评" else stringResource(R.string.book_companion_page_title)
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
                        if (bookId != null && page == "overview") stringResource(R.string.book_companion_info_desc) else "段评说明"
                    )
                }
            }
        ) {
            if (!state.isLoaded) return@MoReadSecondaryPage
            if (page == "overview") {
                if (bookId == null) item {
                    MoReadSection(title = stringResource(R.string.book_companion_default_section)) {
                        MoReadSwitchRow(
                            icon = Icons.Outlined.BorderColor,
                            title = stringResource(R.string.settings_proactive_annotations),
                            subtitle = stringResource(R.string.book_companion_default_switch_subtitle),
                            checked = state.autonomy.proactiveAnnotationsEnabled,
                            onCheckedChange = onSetEnabled
                        )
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
                                    onSetBookActivation(bookId, next.takeUnless { it == state.autonomy.proactiveAnnotationsEnabled })
                                }
                            )

                            MoReadRowDivider()
                            if (perBookActive) {
                                MoReadRow(
                                    title = stringResource(R.string.book_companion_reset_limits),
                                    subtitle = stringResource(R.string.book_companion_custom_limits_summary),
                                    onClick = { onSetBookLimits(bookId, null) }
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
                item {
                    MoReadSection(title = "生成与用量") {
                        val generation = if (editing.timing == ProactiveAnnotationTiming.ON_CHAPTER_ENTRY)
                            "进入章节预生成 · 额外提前 ${editing.aheadChapters} 章" else "读完后生成上一章"
                        val interaction = when {
                            !state.autonomy.annotationDwell -> stringResource(R.string.dwell_off)
                            state.autonomy.annotationLiveDecision -> stringResource(R.string.dwell_live, stringResource(state.autonomy.liveCadence.labelRes()))
                            else -> stringResource(R.string.dwell_saved)
                        }
                        MoReadRow(title = stringResource(R.string.interaction_settings), subtitle = "$generation · $interaction",
                            onClick = { page = "timing" })
                        MoReadRowDivider()
                        MoReadRow(title = "数量与额度", subtitle = editing.summary(), onClick = { page = "limits" })
                        MoReadRowDivider()
                        MoReadValueRow(
                            title = stringResource(R.string.book_companion_used_today_title),
                            subtitle = stringResource(R.string.book_companion_used_today_shared),
                            value = if (effectiveToday.dailyUnlimited) "$usedToday 条"
                            else "$usedToday / ${effectiveToday.dailyMax} 条" + if (usedToday >= effectiveToday.dailyMax) " · 明天恢复" else ""
                        )
                    }
                }
                if (bookId == null) item {
                    MoReadSection(title = "伴读与表达") {
                        val selected = state.autonomy.annotationPersonaIds
                        MoReadRow(icon = Icons.Outlined.Groups, title = "参与段评的伴读",
                            subtitle = if (selected.isEmpty()) "跟随当前伴读" else "已选择 ${selected.size} 位伴读",
                            onClick = { page = "personas" })
                        MoReadRowDivider()
                        MoReadRow(icon = Icons.Outlined.EditNote, title = "主动段评提示词",
                            subtitle = "${state.autonomy.annotationPrompts.count { it.enabled }} 条启用", onClick = onOpenPrompts)
                        MoReadRowDivider()
                        MoReadRow(title = "伴读弹幕", subtitle = noticeLabel(state.autonomy.annotationNotice), onClick = { page = "notice" })
                    }
                }
                item {
                    MoReadSection(
                        title = "更多设置",
                        footer = if (bookId != null) stringResource(R.string.book_companion_global_scope_note) else null
                    ) {
                        MoReadRow(title = "前文与上下文", subtitle = "${editing.context.mode.label} · 每次 ${editing.context.budgetChars} 字符",
                            onClick = { page = "context" })
                    }
                }
                if (bookId != null) item(key = "book-companion-search") { bookSearch() }
            }
            if (page == "personas" && bookId == null) item {
                val selected = state.autonomy.annotationPersonaIds
                MoReadSection(title = "选择伴读", footer = "可多选；每日额度由所有伴读共享。") {
                    MoReadRow(title = "跟随当前伴读", subtitle = state.personas.firstOrNull { it.id == state.activePersonaId }?.name ?: "尚未选择伴读",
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
            if (page == "personas" && bookId == null && state.autonomy.annotationPersonaIds.size >= 2) item {
                MoReadSection(title = stringResource(R.string.annotation_interplay_section),
                    footer = stringResource(R.string.annotation_interplay_footer)) {
                    MoReadSwitchRow(title = stringResource(R.string.annotation_interplay),
                        subtitle = stringResource(R.string.annotation_interplay_summary),
                        checked = state.autonomy.annotationInterplay, onCheckedChange = onSetInterplay)
                }
            }
            if (page == "timing") {
                item {
                    MoReadSection(title = if (bookId == null) "何时生成" else stringResource(R.string.timing_book), footer = stringResource(R.string.annotation_timing_cost)) {
                        ProactiveAnnotationTiming.entries.forEach { timing ->
                            MoReadRow(title = if (timing == ProactiveAnnotationTiming.ON_CHAPTER_ENTRY) "进入章节预生成" else "读完后生成上一章",
                                subtitle = if (timing == ProactiveAnnotationTiming.ON_CHAPTER_ENTRY) "读到对应段落时显示" else "只读取已读正文",
                                onClick = { if (editable) commit(editing.copy(timing = timing)) }, trailing = {
                                    RadioButton(editing.timing == timing, { if (editable) commit(editing.copy(timing = timing)) }, enabled = editable)
                                })
                        }
                    }
                }
                if (editing.timing == ProactiveAnnotationTiming.ON_CHAPTER_ENTRY) item {
                    MoReadSection(title = stringResource(R.string.annotation_ahead_section)) {
                        MoReadNumberRow(title = stringResource(R.string.annotation_ahead_title),
                            subtitle = stringResource(R.string.annotation_ahead_summary),
                            value = editing.aheadChapters, range = 0..ProactiveAnnotationLimits.MAX_AHEAD_CHAPTERS,
                            unit = stringResource(R.string.annotation_unit_chapter), enabled = editable,
                            onValueChange = { next -> next?.let { commit(editing.copy(aheadChapters = it).normalized()) } })
                    }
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
                    val preset = editing.copy(minPerChapter=5, maxPerChapter=8, dailyMax=100,
                        timing=ProactiveAnnotationTiming.ON_CHAPTER_ENTRY, aheadChapters=1).normalized()
                    MoReadSection(title = "常用搭配") {
                        MoReadRow(title = "丰富共读", subtitle = if (editing == preset) "已采用 · 每章 5–8 条、每日上限 100 条，提前准备下一章"
                            else "采用每章 5–8 条、每日上限 100 条，并将下一章发给已配置的模型提前生成。",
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
                            onValueChange = { commit(editing.copy(maxPerChapter = it.orUnlimited()).normalized()) })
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
            if (page == "timing") item {
                MoReadSection(title = stringResource(R.string.dwell_global)) {
                    MoReadSwitchRow(title = stringResource(R.string.dwell_title), subtitle = stringResource(R.string.dwell_hint),
                        checked = state.autonomy.annotationDwell, onCheckedChange = onSetDwell)
                    if (state.autonomy.annotationDwell) MoReadSwitchRow(title = stringResource(R.string.dwell_improv),
                        subtitle = stringResource(R.string.dwell_improv_hint),
                        checked = state.autonomy.annotationLiveDecision, onCheckedChange = onSetLiveDecision)
                    if (state.autonomy.annotationDwell && state.autonomy.annotationLiveDecision) {
                        val choices = com.mozhi.reader.core.datastore.LiveCadence.entries
                        val cadence = state.autonomy.liveCadence
                        SettingChoiceField(stringResource(R.string.cadence_title, stringResource(cadence.labelRes())),
                            stringResource(R.string.cadence_hint, state.autonomy.decisionPause / 60_000, state.autonomy.decisionCap),
                            cadence.name, choices.map { SettingChoice(it.name, stringResource(it.labelRes())) },
                            { name -> onSetCadence(choices.first { it.name == name }) })
                        if (cadence == com.mozhi.reader.core.datastore.LiveCadence.CUSTOM) {
                            MoReadNumberRow(title = stringResource(R.string.cadence_cap), value = state.autonomy.decisionCap,
                                range = 1..1440, onValueChange = { onDecisionLimits(it, null) })
                            MoReadNumberRow(title = stringResource(R.string.cadence_gap), value = state.autonomy.customPauseMinutes,
                                range = 1..1440, onValueChange = { onDecisionLimits(null, it) })
                            MoReadBlock { Text(stringResource(R.string.cadence_help), style = MaterialTheme.typography.bodySmall) }
                        }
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
    if (help) AlertDialog(
        onDismissRequest = { help = false },
        title = { Text(if (bookId != null && page == "overview") stringResource(R.string.book_companion_info_desc) else "段评说明") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(when (page) {
                    "timing" -> stringResource(R.string.timing_help)
                    "context" -> stringResource(R.string.annotation_help_context)
                    "limits" -> stringResource(R.string.annotation_help_limits)
                    "notice" -> stringResource(R.string.annotation_help_notice)
                    "personas" -> stringResource(R.string.annotation_help_personas)
                    else -> stringResource(R.string.book_companion_help_overview)
                })
            }
        },
        confirmButton = { TextButton(onClick = { help = false }) { Text("知道了") } }
    )
}

private fun com.mozhi.reader.core.datastore.LiveCadence.labelRes(): Int = when (this) {
    com.mozhi.reader.core.datastore.LiveCadence.QUIET -> R.string.cadence_quiet
    com.mozhi.reader.core.datastore.LiveCadence.BALANCED -> R.string.cadence_balanced
    com.mozhi.reader.core.datastore.LiveCadence.LIVELY -> R.string.cadence_lively
    com.mozhi.reader.core.datastore.LiveCadence.CUSTOM -> R.string.cadence_custom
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
