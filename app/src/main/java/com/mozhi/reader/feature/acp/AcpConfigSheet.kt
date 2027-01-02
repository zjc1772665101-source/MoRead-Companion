package com.mozhi.reader.feature.acp

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.AcpConnectionStatus
import com.mozhi.reader.ai.acp.AcpSessionUiState
import com.mozhi.reader.ai.acp.AcpTurnState
import com.mozhi.reader.ai.acp.displayPriority
import com.mozhi.reader.ai.acp.isEffortOption
import com.mozhi.reader.ai.acp.isModelOption
import com.mozhi.reader.ai.acp.isPermissionMode
import com.mozhi.reader.ai.acp.protocol.AcpConfigOption
import com.mozhi.reader.core.acp.AcpConfigValueType
import com.mozhi.reader.ui.components.MoReadBottomSheet

data class AcpFreeChatContextToggles(
    val injectPresets: Boolean,
    val injectMask: Boolean,
    val onPresetsChange: (Boolean) -> Unit,
    val onMaskChange: (Boolean) -> Unit
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AcpConfigSheet(
    state: AcpSessionUiState,
    onDismiss: () -> Unit,
    onSelect: (AcpConfigOption, String) -> Unit,
    contextToggles: AcpFreeChatContextToggles? = null
) {
    val canChange = state.connectionStatus == AcpConnectionStatus.CONNECTED && state.sessionId != null &&
        !state.isChangingSession && !state.isLoadingHistory && state.updatingConfigIds.isEmpty() &&
        state.turnState != AcpTurnState.STREAMING && state.turnState != AcpTurnState.CANCELLING
    AcpConfigOptionsSheet(
        title = stringResource(R.string.acp_config),
        options = state.configOptions,
        canChange = canChange,
        loading = false,
        updating = state.updatingConfigIds.isNotEmpty(),
        errorText = if (state.errorMessage == "Could not change configuration") stringResource(R.string.acp_error) else null,
        onDismiss = onDismiss,
        onSelect = onSelect,
        hintText = stringResource(R.string.acp_profile_config_hint).takeIf { state.configOptions.isNotEmpty() },
        contextToggles = contextToggles
    )
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
internal fun AcpConfigOptionsSheet(
    title: String,
    options: List<AcpConfigOption>,
    canChange: Boolean,
    loading: Boolean,
    updating: Boolean,
    errorText: String?,
    onDismiss: () -> Unit,
    onSelect: (AcpConfigOption, String) -> Unit,
    onReset: (() -> Unit)? = null,
    scopeToggle: Pair<Boolean, (Boolean) -> Unit>? = null,
    hintText: String? = null,
    resetLabel: String? = null,
    contextToggles: AcpFreeChatContextToggles? = null
) {
    val ordered = remember(options) { options.sortedBy { it.displayOrder() } }
    MoReadBottomSheet(onDismissRequest = onDismiss) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            val enabled = canChange && !loading && !updating
            Text(title, style = MaterialTheme.typography.titleLarge)
            if (scopeToggle != null) {
                val (bookOnly, onScopeChange) = scopeToggle
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerLow,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
                ) {
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 52.dp)
                            .toggleable(bookOnly, enabled = enabled, role = Role.Switch, onValueChange = onScopeChange)
                            .padding(horizontal = 14.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(Modifier.weight(1f).padding(end = 12.dp)) {
                            Text(stringResource(R.string.acp_book_config_only_title), style = MaterialTheme.typography.titleSmall)
                            Text(
                                stringResource(if (bookOnly) R.string.acp_book_config_only_hint else R.string.acp_book_config_sync_hint),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                        Switch(checked = bookOnly, enabled = enabled, onCheckedChange = null)
                    }
                }
            }
            val effectiveHint = hintText ?: if (onReset != null) stringResource(R.string.acp_config_local_hint) else null
            if (!effectiveHint.isNullOrBlank() && scopeToggle == null) {
                Text(
                    effectiveHint,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            if (loading || updating) LinearProgressIndicator(Modifier.fillMaxWidth())
            errorText?.let { Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall) }
            if (ordered.isEmpty() && !loading && contextToggles == null) {
                Text(
                    stringResource(R.string.acp_no_config),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            ordered.forEach { option ->
                when {
                    option.valueType == AcpConfigValueType.BOOLEAN -> SwitchConfigRow(
                        title = option.name,
                        subtitle = option.description,
                        checked = option.currentValue == "true",
                        enabled = enabled,
                        onCheckedChange = { onSelect(option, it.toString()) }
                    )
                    option.isEffortOption() && option.choices.size in 2..6 -> EffortChipConfigRow(option, enabled, onSelect)
                    option.isPermissionMode() || option.choices.size >= 4 -> CollapsibleConfigCard(option, enabled, onSelect)
                    else -> InlineChoiceConfigGroup(option, enabled, onSelect)
                }
            }
            if (contextToggles != null) {
                HorizontalDivider(Modifier.padding(top = 4.dp))
                Text(
                    stringResource(R.string.acp_free_chat_context_section),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.primary
                )
                SwitchConfigRow(
                    title = stringResource(R.string.acp_free_chat_inject_presets),
                    subtitle = stringResource(R.string.acp_free_chat_inject_presets_hint),
                    checked = contextToggles.injectPresets,
                    enabled = enabled,
                    onCheckedChange = contextToggles.onPresetsChange
                )
                SwitchConfigRow(
                    title = stringResource(R.string.acp_free_chat_inject_mask),
                    subtitle = stringResource(R.string.acp_free_chat_inject_mask_hint),
                    checked = contextToggles.injectMask,
                    enabled = enabled,
                    onCheckedChange = contextToggles.onMaskChange
                )
            }
            Row(
                Modifier.fillMaxWidth().padding(top = 4.dp),
                horizontalArrangement = if (onReset != null) Arrangement.SpaceBetween else Arrangement.End,
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (onReset != null) {
                    TextButton(enabled = enabled, onClick = onReset) {
                        Text(resetLabel ?: stringResource(R.string.acp_reset_local_config))
                    }
                }
                TextButton(onClick = onDismiss) { Text(stringResource(R.string.acp_close)) }
            }
        }
    }
}

@Composable
private fun ConfigOptionHeader(title: String, subtitle: String?, maxSubtitleLines: Int = 2) {
    Text(title, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
    subtitle?.takeIf(String::isNotBlank)?.let {
        Text(
            it,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = maxSubtitleLines,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SwitchConfigRow(
    title: String,
    subtitle: String?,
    checked: Boolean,
    enabled: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = onCheckedChange),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f).padding(top = 4.dp, bottom = 4.dp, end = 12.dp)) {
            ConfigOptionHeader(title, subtitle)
        }
        Switch(checked = checked, enabled = enabled, onCheckedChange = null)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun EffortChipConfigRow(
    option: AcpConfigOption,
    enabled: Boolean,
    onSelect: (AcpConfigOption, String) -> Unit
) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        ConfigOptionHeader(option.name, option.description)
        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            option.choices.forEach { choice ->
                val selected = option.currentValue == choice.value
                FilterChip(
                    selected = selected,
                    onClick = { if (!selected) onSelect(option, choice.value) },
                    enabled = enabled,
                    label = { Text(choice.name, maxLines = 1, overflow = TextOverflow.Ellipsis) }
                )
            }
        }
    }
}

@Composable
private fun GroupedChoiceRadioList(
    choices: List<com.mozhi.reader.ai.acp.protocol.AcpConfigOptionChoice>,
    currentValue: String?,
    enabled: Boolean,
    singleLineTitle: Boolean,
    onChoiceClick: (String, Boolean) -> Unit
) {
    choices.groupBy { it.group }.forEach { (group, groupChoices) ->
        if (!group.isNullOrBlank()) {
            Text(
                group,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = if (singleLineTitle) Modifier.padding(top = 6.dp, bottom = 2.dp) else Modifier
            )
        }
        groupChoices.forEach { choice ->
            val selected = currentValue == choice.value
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp)
                    .selectable(
                        selected = selected,
                        enabled = enabled,
                        role = Role.RadioButton,
                        onClick = { onChoiceClick(choice.value, selected) }
                    )
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                RadioButton(selected = selected, enabled = enabled, onClick = null)
                Column(Modifier.weight(1f).padding(start = 10.dp)) {
                    Text(
                        choice.name,
                        style = MaterialTheme.typography.bodyMedium,
                        maxLines = if (singleLineTitle) 1 else Int.MAX_VALUE,
                        overflow = TextOverflow.Ellipsis
                    )
                    choice.description?.takeIf(String::isNotBlank)?.let {
                        Text(
                            it,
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

@Composable
private fun InlineChoiceConfigGroup(
    option: AcpConfigOption,
    enabled: Boolean,
    onSelect: (AcpConfigOption, String) -> Unit
) {
    Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        ConfigOptionHeader(option.name, option.description)
        GroupedChoiceRadioList(
            choices = option.choices,
            currentValue = option.currentValue,
            enabled = enabled,
            singleLineTitle = false,
            onChoiceClick = { value, selected -> if (!selected) onSelect(option, value) }
        )
    }
}

@Composable
private fun CollapsibleConfigCard(
    option: AcpConfigOption,
    enabled: Boolean,
    onSelect: (AcpConfigOption, String) -> Unit
) {
    var expanded by remember(option.id) { mutableStateOf(false) }
    var query by remember(option.id) { mutableStateOf("") }
    val currentLabel = option.choices.find { it.value == option.currentValue }?.name
        ?: option.currentValue
        ?: stringResource(R.string.acp_config_unselected)
    val searchable = option.choices.size >= 8
    LaunchedEffect(searchable) {
        if (!searchable && query.isNotEmpty()) query = ""
    }
    val filtered = remember(option.choices, query, searchable) {
        val needle = query.trim()
        if (!searchable || needle.isEmpty()) option.choices
        else option.choices.filter { choice ->
            choice.name.contains(needle, ignoreCase = true) ||
                choice.value.contains(needle, ignoreCase = true) ||
                choice.group?.contains(needle, ignoreCase = true) == true ||
                choice.description?.contains(needle, ignoreCase = true) == true
        }
    }
    Surface(
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 56.dp)
                    .clickable(role = Role.Button) { expanded = !expanded }
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Column(Modifier.weight(1f)) {
                    ConfigOptionHeader(option.name, option.description, maxSubtitleLines = 1)
                }
                Text(
                    currentLabel,
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.widthIn(max = 160.dp)
                )
                Icon(
                    if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            AnimatedVisibility(visible = expanded) {
                Column(
                    Modifier.fillMaxWidth().selectableGroup().padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    HorizontalDivider(Modifier.padding(bottom = 6.dp))
                    if (searchable) {
                        OutlinedTextField(
                            value = query,
                            onValueChange = { query = it },
                            singleLine = true,
                            leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                            trailingIcon = if (query.isNotEmpty()) {
                                {
                                    IconButton(onClick = { query = "" }) {
                                        Icon(Icons.Outlined.Close, contentDescription = stringResource(R.string.acp_close))
                                    }
                                }
                            } else null,
                            placeholder = { Text(stringResource(R.string.acp_config_search_hint)) },
                            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)
                        )
                    }
                    if (filtered.isEmpty()) {
                        Text(
                            stringResource(R.string.acp_config_search_empty),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(vertical = 8.dp)
                        )
                    } else {
                        GroupedChoiceRadioList(
                            choices = filtered,
                            currentValue = option.currentValue,
                            enabled = enabled,
                            singleLineTitle = true,
                            onChoiceClick = { value, selected ->
                                if (!selected) onSelect(option, value)
                                expanded = false
                                query = ""
                            }
                        )
                    }
                }
            }
        }
    }
}

private fun AcpConfigOption.displayOrder(): Int = when {
    isModelOption() -> 0
    isEffortOption() -> 1
    isPermissionMode() -> 3
    else -> 2
}

@Composable
internal fun List<AcpConfigOption>.selectedSummary(): String =
    sortedBy(AcpConfigOption::displayPriority).mapNotNull { option ->
        val selected = option.currentValue ?: return@mapNotNull null
        if (option.valueType == AcpConfigValueType.BOOLEAN) {
            val label = stringResource(if (selected == "true") R.string.acp_switch_on else R.string.acp_switch_off)
            stringResource(R.string.acp_companion_boolean_summary, option.name, label)
        } else option.choices.find { it.value == selected }?.name ?: selected
    }.take(3).joinToString(" · ")
