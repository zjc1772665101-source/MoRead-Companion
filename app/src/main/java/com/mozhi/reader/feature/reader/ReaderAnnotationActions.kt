package com.mozhi.reader.feature.reader

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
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
import androidx.compose.material.icons.outlined.ArrowDropDown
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
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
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
    bookId: Long? = null
) {
    val colors = MaterialTheme.colorScheme
    val muted = palette?.muted ?: colors.onSurfaceVariant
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
                            R.string.annotation_upgrade_display,
                            AnnotationDisplay.entries,
                            display,
                            onSetDisplay,
                            palette,
                            scopeLabel = stringResource(R.string.annotation_upgrade_scope_global)
                        ) { option ->
                            when (option) {
                                AnnotationDisplay.SMART -> R.string.annotation_upgrade_display_smart
                                AnnotationDisplay.EXPANDED -> R.string.annotation_upgrade_display_expanded
                                AnnotationDisplay.COLLAPSED -> R.string.annotation_upgrade_display_collapsed
                            }
                        }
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
