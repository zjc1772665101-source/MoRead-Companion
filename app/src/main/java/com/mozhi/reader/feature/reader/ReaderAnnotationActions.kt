package com.mozhi.reader.feature.reader

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.ArrowDropDown
import androidx.compose.material.icons.outlined.Remove
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.runtime.setValue
import kotlin.math.roundToInt
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mozhi.reader.R
import com.mozhi.reader.core.datastore.ANNOTATION_APPEND_COUNTS
import com.mozhi.reader.core.datastore.AnnotationDisplay
import com.mozhi.reader.core.datastore.AnnotationPreparation
import com.mozhi.reader.feature.settings.labelRes
import com.mozhi.reader.feature.settings.rememberUnreadPreparationGuard

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ReaderAnnotationActions(
    currentReady: Boolean,
    canAppend: Boolean,
    hasNextChapter: Boolean,
    appendCount: Int,
    onGenerate: (includeNext: Boolean, append: Boolean) -> Unit,
    onSetCount: (Int) -> Unit,
    onDismiss: () -> Unit,
    display: AnnotationDisplay,
    preparation: AnnotationPreparation,
    customAheadChapters: Int,
    onSetDisplay: (AnnotationDisplay) -> Unit,
    onSetPreparation: (AnnotationPreparation) -> Unit,
    onOpenSettings: () -> Unit,
    palette: ReaderPalette? = null,
    bookId: Long? = null,
    barColor: String = com.mozhi.reader.core.datastore.InlineNoteBarColors.SOFT,
    onSetBarColor: (String) -> Unit = {},
    inlineNoteFontScale: Float = com.mozhi.reader.core.datastore.DEFAULT_INLINE_NOTE_FONT_SCALE,
    onSetInlineNoteFontScale: (Float) -> Unit = {},
    openTrigger: com.mozhi.reader.core.datastore.AnnotationOpenTrigger =
        com.mozhi.reader.core.datastore.AnnotationOpenTrigger.DOUBLE_TAP,
    onSetOpenTrigger: (com.mozhi.reader.core.datastore.AnnotationOpenTrigger) -> Unit = {},
    generationMode: com.mozhi.reader.core.datastore.AnnotationGenerationMode =
        com.mozhi.reader.core.datastore.AnnotationGenerationMode.CHAPTER_BATCH,
    onSetGenerationMode: (com.mozhi.reader.core.datastore.AnnotationGenerationMode) -> Unit = {}
) {
    val colors = MaterialTheme.colorScheme
    val muted = palette?.muted ?: colors.onSurfaceVariant
    var globalOptionsOpen by rememberSaveable(bookId) { mutableStateOf(false) }
    val density = LocalDensity.current
    val guard = rememberUnreadPreparationGuard(Triple(bookId, preparation, customAheadChapters))
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        CompositionLocalProvider(LocalDensity provides density) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(
                Modifier.matchParentSize().clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClickLabel = stringResource(android.R.string.cancel),
                    onClick = onDismiss
                )
            )
            Box(Modifier.safeDrawingPadding().padding(16.dp), contentAlignment = Alignment.Center) {
                Surface(
                    modifier = Modifier.widthIn(max = 460.dp).fillMaxWidth()
                        .pointerInput(Unit) { detectTapGestures { } },
                    shape = MaterialTheme.shapes.extraLarge,
                    color = palette?.glassStrong ?: colors.surfaceContainerHigh,
                    contentColor = palette?.onBackground ?: colors.onSurface,
                    border = palette?.let { BorderStroke(1.dp, it.glassBorder) }
                ) {
                    Column(
                        Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 18.dp, vertical = 14.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        FlowRow(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            itemVerticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                stringResource(R.string.annotation_upgrade_annotations),
                                style = MaterialTheme.typography.titleLarge
                            )
                            TextButton(onClick = onOpenSettings) {
                                Text(
                                    stringResource(R.string.annotation_upgrade_more_settings),
                                    color = palette?.accent ?: colors.primary
                                )
                            }
                        }
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            ReaderAnnotationGenerateButtons(
                                currentReady, canAppend, hasNextChapter, appendCount, onGenerate, onSetCount, palette
                            )
                            Text(
                                stringResource(R.string.annotation_upgrade_manual_cost),
                                color = muted,
                                style = MaterialTheme.typography.bodySmall
                            )
                        }
                        HorizontalDivider(color = palette?.glassBorder ?: colors.outlineVariant)
                        ReaderAnnotationChoices(
                            R.string.annotation_upgrade_preparation,
                            listOf(
                                AnnotationPreparation.FOLLOW_READING,
                                AnnotationPreparation.CURRENT_CHAPTER,
                                AnnotationPreparation.CURRENT_AND_NEXT
                            ),
                            preparation,
                            { target -> guard(preparation.unreadAhead(customAheadChapters), target.unreadAhead(customAheadChapters)) { onSetPreparation(target) } },
                            palette,
                            summary = if (preparation == AnnotationPreparation.CUSTOM) {
                                stringResource(R.string.annotation_upgrade_prepare_custom_summary, customAheadChapters)
                            } else {
                                null
                            },
                            scopeLabel = stringResource(R.string.annotation_upgrade_scope_book),
                            footer = if (preparation != AnnotationPreparation.FOLLOW_READING) {
                                stringResource(R.string.annotation_upgrade_preparation_cost)
                            } else {
                                null
                            },
                            label = AnnotationPreparation::labelRes
                        )
                        val disclosure = stringResource(if (globalOptionsOpen) R.string.readux_expanded else R.string.readux_collapsed)
                        Surface(
                            onClick = { globalOptionsOpen = !globalOptionsOpen },
                            shape = MaterialTheme.shapes.medium,
                            color = palette?.glass ?: colors.surfaceContainerLow,
                            modifier = Modifier.fillMaxWidth().testTag("reader-annotation-global")
                                .semantics { stateDescription = disclosure }
                        ) {
                            Row(Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(stringResource(R.string.readux_global_options), style = MaterialTheme.typography.titleSmall)
                                    Text(stringResource(R.string.readux_global_options_hint),
                                        color = muted, style = MaterialTheme.typography.bodySmall)
                                }
                                Icon(if (globalOptionsOpen) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                    contentDescription = null, tint = muted)
                            }
                        }
                        if (globalOptionsOpen) {
                            ReaderAnnotationChoices(
                                R.string.annotation_upgrade_display,
                                AnnotationDisplay.entries,
                                display,
                                onSetDisplay,
                                palette,
                                scopeLabel = stringResource(R.string.annotation_upgrade_scope_global),
                                footer = stringResource(R.string.annotation_upgrade_display_hint)
                            ) { option ->
                                when (option) {
                                    AnnotationDisplay.SMART -> R.string.annotation_upgrade_display_smart
                                    AnnotationDisplay.EXPANDED -> R.string.annotation_upgrade_display_expanded
                                    AnnotationDisplay.COLLAPSED -> R.string.annotation_upgrade_display_collapsed
                                }
                            }
                            if (display != AnnotationDisplay.COLLAPSED) {
                                InlineNoteBarColorPicker(
                                    selected = barColor,
                                    onSelect = onSetBarColor,
                                    palette = palette
                                )
                                InlineNoteFontSizeControl(
                                    scale = inlineNoteFontScale,
                                    onSelect = onSetInlineNoteFontScale,
                                    palette = palette
                                )
                            }
                            ReaderAnnotationChoices(
                                R.string.annotation_open_trigger,
                                com.mozhi.reader.core.datastore.AnnotationOpenTrigger.entries,
                                openTrigger,
                                onSetOpenTrigger,
                                palette,
                                scopeLabel = stringResource(R.string.annotation_upgrade_scope_global),
                                footer = stringResource(R.string.annotation_open_trigger_hint)
                            ) { option ->
                                when (option) {
                                    com.mozhi.reader.core.datastore.AnnotationOpenTrigger.DOUBLE_TAP ->
                                        R.string.annotation_open_trigger_double_tap
                                    com.mozhi.reader.core.datastore.AnnotationOpenTrigger.SINGLE_TAP ->
                                        R.string.annotation_open_trigger_single_tap
                                }
                            }
                            ReaderAnnotationChoices(
                                R.string.annotation_generation_mode,
                                com.mozhi.reader.core.datastore.AnnotationGenerationMode.entries,
                                generationMode,
                                onSetGenerationMode,
                                palette,
                                scopeLabel = stringResource(R.string.annotation_upgrade_scope_global),
                                footer = stringResource(
                                    when (generationMode) {
                                        com.mozhi.reader.core.datastore.AnnotationGenerationMode.CHAPTER_BATCH ->
                                            R.string.annotation_generation_mode_batch_hint
                                        com.mozhi.reader.core.datastore.AnnotationGenerationMode.CACHED_PER_PARAGRAPH ->
                                            R.string.annotation_generation_mode_cached_hint
                                        com.mozhi.reader.core.datastore.AnnotationGenerationMode.PER_PARAGRAPH ->
                                            R.string.annotation_generation_mode_per_paragraph_hint
                                    }
                                )
                            ) { option ->
                                when (option) {
                                    com.mozhi.reader.core.datastore.AnnotationGenerationMode.CHAPTER_BATCH ->
                                        R.string.annotation_generation_mode_batch
                                    com.mozhi.reader.core.datastore.AnnotationGenerationMode.CACHED_PER_PARAGRAPH ->
                                        R.string.annotation_generation_mode_cached
                                    com.mozhi.reader.core.datastore.AnnotationGenerationMode.PER_PARAGRAPH ->
                                        R.string.annotation_generation_mode_per_paragraph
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

@Composable
private fun ReaderAnnotationGenerateButtons(
    enabled: Boolean,
    canAppend: Boolean,
    hasNextChapter: Boolean,
    appendCount: Int,
    onGenerate: (Boolean, Boolean) -> Unit,
    onSetCount: (Int) -> Unit,
    palette: ReaderPalette?
) {
    var choosingCount by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    val accentContainer = palette?.accentContainer ?: colors.secondaryContainer
    val accentContent = palette?.onBackground ?: colors.onSecondaryContainer
    val buttonPadding = PaddingValues(horizontal = 12.dp, vertical = 8.dp)
    val currentAction: @Composable (Modifier) -> Unit = { modifier ->
        Row(
            modifier = modifier,
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            FilledTonalButton(
                onClick = { onGenerate(false, canAppend) },
                enabled = enabled,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp).testTag("reader-annotation-generate-current"),
                shape = if (canAppend) {
                    RoundedCornerShape(topStart = 24.dp, bottomStart = 24.dp, topEnd = 6.dp, bottomEnd = 6.dp)
                } else {
                    ButtonDefaults.shape
                },
                contentPadding = buttonPadding,
                colors = ButtonDefaults.filledTonalButtonColors(containerColor = accentContainer, contentColor = accentContent)
            ) {
                val label = if (canAppend) stringResource(R.string.annotation_upgrade_append, appendCount)
                else stringResource(R.string.annotation_upgrade_prepare_current)
                Text(label, modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
            }
            if (canAppend) {
                Box {
                    FilledTonalIconButton(
                        onClick = { choosingCount = true },
                        enabled = enabled,
                        modifier = Modifier.size(48.dp),
                        shape = RoundedCornerShape(topStart = 6.dp, bottomStart = 6.dp, topEnd = 24.dp, bottomEnd = 24.dp),
                        colors = IconButtonDefaults.filledTonalIconButtonColors(containerColor = accentContainer, contentColor = accentContent)
                    ) {
                        Icon(Icons.Outlined.ArrowDropDown, stringResource(R.string.annotation_upgrade_append_count))
                    }
                    DropdownMenu(expanded = choosingCount, onDismissRequest = { choosingCount = false }) {
                        ANNOTATION_APPEND_COUNTS.forEach { count ->
                            DropdownMenuItem(text = { Text(count.toString()) }, onClick = {
                                onSetCount(count)
                                choosingCount = false
                            })
                        }
                    }
                }
            }
        }
    }
    val nextAction: @Composable (Modifier) -> Unit = { modifier ->
        OutlinedButton(
            onClick = { onGenerate(true, false) },
            enabled = enabled,
            modifier = modifier.heightIn(min = 48.dp).testTag("reader-annotation-generate-next"),
            contentPadding = buttonPadding,
            colors = ButtonDefaults.outlinedButtonColors(contentColor = palette?.onBackground ?: colors.primary)
        ) {
            Text(stringResource(R.string.annotation_upgrade_prepare_next), modifier = Modifier.fillMaxWidth(), textAlign = TextAlign.Center)
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val sideBySide = maxWidth >= 336.dp * LocalDensity.current.fontScale.coerceAtLeast(1f)
        if (sideBySide) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                currentAction(Modifier.weight(1f))
                if (hasNextChapter) nextAction(Modifier.weight(1f))
            }
        } else {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                currentAction(Modifier.fillMaxWidth())
                if (hasNextChapter) nextAction(Modifier.fillMaxWidth())
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> ReaderAnnotationChoices(
    @StringRes title: Int,
    options: List<T>,
    selected: T,
    onSelect: (T) -> Unit,
    palette: ReaderPalette?,
    summary: String? = null,
    scopeLabel: String? = null,
    footer: String? = null,
    label: (T) -> Int
) {
    val colors = MaterialTheme.colorScheme
    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(title),
                modifier = Modifier.weight(1f),
                style = MaterialTheme.typography.titleSmall
            )
            if (scopeLabel != null) {
                Text(
                    scopeLabel,
                    color = palette?.muted ?: colors.onSurfaceVariant,
                    style = MaterialTheme.typography.labelSmall
                )
            }
        }
        if (summary != null) Text(summary, color = palette?.muted ?: colors.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        FlowRow(Modifier.fillMaxWidth().selectableGroup(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            options.forEach { option ->
                FilterChip(
                    selected = selected == option,
                    onClick = { if (selected != option) onSelect(option) },
                    label = { Text(stringResource(label(option))) },
                    colors = FilterChipDefaults.filterChipColors(
                        labelColor = palette?.onBackground ?: colors.onSurfaceVariant,
                        selectedContainerColor = palette?.accentContainer ?: colors.secondaryContainer,
                        selectedLabelColor = palette?.onBackground ?: colors.onSecondaryContainer
                    )
                )
            }
        }
        if (footer != null) {
            Text(
                footer,
                color = palette?.muted ?: colors.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
        }
    }
}

@Composable
internal fun ReaderAnnotationOverageDialog(remaining: Int, planned: Int, onAnswer: (Boolean) -> Unit) {
    AlertDialog(onDismissRequest = { onAnswer(false) },
        title = { Text(stringResource(R.string.annotation_upgrade_overage_title)) },
        text = { Text(stringResource(R.string.annotation_upgrade_overage_body, remaining, planned)) },
        confirmButton = { TextButton(onClick = { onAnswer(true) }) { Text(stringResource(R.string.annotation_upgrade_overage_go)) } },
        dismissButton = { TextButton(onClick = { onAnswer(false) }) { Text(stringResource(android.R.string.cancel)) } }
    )
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun InlineNoteBarColorPicker(
    selected: String,
    onSelect: (String) -> Unit,
    palette: ReaderPalette? = null
) {
    val colors = MaterialTheme.colorScheme
    val normalized = com.mozhi.reader.core.datastore.InlineNoteBarColors.normalize(selected)
    val bg = palette?.background ?: colors.surface
    val isDark = bg.red * 0.299f + bg.green * 0.587f + bg.blue * 0.114f < 0.5f
    val fg = palette?.onBackground ?: colors.onSurface
    val textArgb = android.graphics.Color.argb(255, (fg.red * 255).toInt(), (fg.green * 255).toInt(), (fg.blue * 255).toInt())
    val accent = palette?.accent ?: colors.primary
    val accentArgb = android.graphics.Color.argb(255, (accent.red * 255).toInt(), (accent.green * 255).toInt(), (accent.blue * 255).toInt())
    val ringColor = palette?.accent ?: colors.primary
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(
            stringResource(R.string.annotation_inline_bar_color),
            style = MaterialTheme.typography.labelLarge
        )
        FlowRow(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            com.mozhi.reader.core.datastore.InlineNoteBarColors.PRESETS.forEach { preset ->
                val labelRes = when (preset) {
                    com.mozhi.reader.core.datastore.InlineNoteBarColors.ACCENT -> R.string.annotation_inline_bar_accent
                    com.mozhi.reader.core.datastore.InlineNoteBarColors.AMBER -> R.string.annotation_inline_bar_amber
                    com.mozhi.reader.core.datastore.InlineNoteBarColors.BAMBOO -> R.string.annotation_inline_bar_bamboo
                    com.mozhi.reader.core.datastore.InlineNoteBarColors.INDIGO -> R.string.annotation_inline_bar_indigo
                    com.mozhi.reader.core.datastore.InlineNoteBarColors.ROSE -> R.string.annotation_inline_bar_rose
                    else -> R.string.annotation_inline_bar_soft
                }
                val active = normalized == preset
                val swatchArgb = com.mozhi.reader.feature.reader.render.AnnotationInk.inlineNoteSwatchColor(
                    colorTag = preset,
                    isDark = isDark,
                    textColor = textArgb,
                    accentColor = accentArgb
                )
                Surface(
                    selected = active,
                    onClick = { onSelect(preset) },
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(50),
                    color = if (active) (palette?.accentContainer ?: colors.secondaryContainer)
                    else androidx.compose.ui.graphics.Color.Transparent,
                    border = BorderStroke(
                        width = if (active) 1.5.dp else 1.dp,
                        color = if (active) ringColor else (palette?.glassBorder ?: colors.outlineVariant)
                    ),
                    modifier = Modifier.semantics {
                        role = androidx.compose.ui.semantics.Role.RadioButton
                    }
                ) {
                    Row(
                        Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        Box(
                            Modifier
                                .size(12.dp)
                                .background(androidx.compose.ui.graphics.Color(swatchArgb), androidx.compose.foundation.shape.CircleShape)
                        )
                        Text(
                            stringResource(labelRes),
                            style = MaterialTheme.typography.labelMedium,
                            color = palette?.onBackground ?: colors.onSurface
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun InlineNoteFontSizeControl(
    scale: Float,
    onSelect: (Float) -> Unit,
    palette: ReaderPalette? = null
) {
    val colors = MaterialTheme.colorScheme
    val min = com.mozhi.reader.core.datastore.MIN_INLINE_NOTE_FONT_SCALE
    val max = com.mozhi.reader.core.datastore.MAX_INLINE_NOTE_FONT_SCALE
    val normalized = com.mozhi.reader.core.datastore.normalizeInlineNoteFontScale(scale)
    var sliderValue by remember(normalized) { mutableFloatStateOf(normalized) }
    val percent = (sliderValue * 100f).roundToInt()
    val accent = palette?.accent ?: colors.primary
    val fg = palette?.onBackground ?: colors.onSurface
    val muted = palette?.muted ?: colors.onSurfaceVariant
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                stringResource(R.string.annotation_inline_font_size),
                style = MaterialTheme.typography.labelLarge,
                color = fg
            )
            Text(
                stringResource(R.string.annotation_inline_font_size_value, percent),
                style = MaterialTheme.typography.bodySmall,
                color = muted
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = {
                    val next = com.mozhi.reader.core.datastore.normalizeInlineNoteFontScale(
                        ((sliderValue - 0.05f) * 100f).roundToInt() / 100f
                    )
                    sliderValue = next
                    onSelect(next)
                },
                enabled = sliderValue > min + 0.001f,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    Icons.Outlined.Remove,
                    contentDescription = stringResource(R.string.annotation_inline_font_smaller),
                    tint = if (sliderValue > min + 0.001f) fg else muted.copy(alpha = 0.4f)
                )
            }
            Slider(
                value = sliderValue,
                onValueChange = { raw ->
                    sliderValue = com.mozhi.reader.core.datastore.normalizeInlineNoteFontScale(
                        (raw * 100f).roundToInt() / 100f
                    )
                },
                onValueChangeFinished = { onSelect(sliderValue) },
                valueRange = min..max,
                modifier = Modifier.weight(1f),
                colors = SliderDefaults.colors(
                    thumbColor = accent,
                    activeTrackColor = accent,
                    inactiveTrackColor = palette?.glassBorder ?: colors.outlineVariant
                )
            )
            IconButton(
                onClick = {
                    val next = com.mozhi.reader.core.datastore.normalizeInlineNoteFontScale(
                        ((sliderValue + 0.05f) * 100f).roundToInt() / 100f
                    )
                    sliderValue = next
                    onSelect(next)
                },
                enabled = sliderValue < max - 0.001f,
                modifier = Modifier.size(48.dp)
            ) {
                Icon(
                    Icons.Outlined.Add,
                    contentDescription = stringResource(R.string.annotation_inline_font_larger),
                    tint = if (sliderValue < max - 0.001f) fg else muted.copy(alpha = 0.4f)
                )
            }
        }
    }
}
