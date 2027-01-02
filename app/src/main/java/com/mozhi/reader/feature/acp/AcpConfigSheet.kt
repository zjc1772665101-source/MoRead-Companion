package com.mozhi.reader.feature.acp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import com.mozhi.reader.ai.acp.AcpConnectionStatus
import com.mozhi.reader.ai.acp.AcpTurnState
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.AcpSessionUiState
import com.mozhi.reader.ai.acp.protocol.AcpConfigOption
import com.mozhi.reader.core.acp.AcpConfigValueType
import com.mozhi.reader.ui.components.MoReadBottomSheet

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AcpConfigSheet(state: AcpSessionUiState, onDismiss: () -> Unit, onSelect: (AcpConfigOption, String) -> Unit) {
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
        onSelect = onSelect
    )
}

@OptIn(ExperimentalMaterial3Api::class)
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
    onReset: (() -> Unit)? = null
) {
    MoReadBottomSheet(onDismissRequest = onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val enabled = canChange && !loading && !updating
            Text(title, style = MaterialTheme.typography.titleLarge)
            if (onReset != null) Text(stringResource(R.string.acp_config_local_hint), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (options.isEmpty() && !loading) Text(stringResource(R.string.acp_no_config))
            if (loading || updating) LinearProgressIndicator(Modifier.fillMaxWidth())
            errorText?.let { Text(it, color = MaterialTheme.colorScheme.error) }
            options.forEach { option ->
                if (option.valueType == AcpConfigValueType.BOOLEAN) {
                    val checked = option.currentValue == "true"
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .toggleable(checked, enabled = enabled, role = Role.Switch, onValueChange = { onSelect(option, it.toString()) }),
                        verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f).padding(top = 6.dp, bottom = 6.dp, end = 12.dp)) {
                            Text(option.name, style = MaterialTheme.typography.titleMedium)
                            option.description?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                        }
                        Switch(checked = checked, enabled = enabled, onCheckedChange = null)
                    }
                } else {
                    Column(Modifier.fillMaxWidth().selectableGroup()) {
                        Text(option.name, style = MaterialTheme.typography.titleMedium)
                        option.description?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                        option.choices.groupBy { it.group }.forEach { (group, choices) ->
                            if (!group.isNullOrBlank()) Text(group, style = MaterialTheme.typography.labelLarge)
                            choices.forEach { choice ->
                                val selected = option.currentValue == choice.value
                                Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                                    .selectable(selected, enabled = enabled, role = Role.RadioButton,
                                        onClick = { if (!selected) onSelect(option, choice.value) }).padding(vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically) {
                                    RadioButton(selected = selected, enabled = enabled, onClick = null)
                                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                                        Text(choice.name)
                                        choice.description?.let { Text(it, style = MaterialTheme.typography.bodyMedium) }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (onReset != null) TextButton(enabled = enabled, onClick = onReset) {
                Text(stringResource(R.string.acp_reset_local_config))
            }
            TextButton(onClick = onDismiss) { Text(stringResource(R.string.acp_close)) }
        }
    }
}

@Composable
internal fun List<AcpConfigOption>.selectedSummary(): String =
    sortedBy { if (it.category in setOf("model", "mode", "thought_level")) 0 else 1 }
        .mapNotNull { option ->
            val selected = option.currentValue ?: return@mapNotNull null
            if (option.valueType == AcpConfigValueType.BOOLEAN) {
                val label = stringResource(if (selected == "true") R.string.acp_switch_on else R.string.acp_switch_off)
                stringResource(R.string.acp_companion_boolean_summary, option.name, label)
            } else option.choices.find { it.value == selected }?.name ?: selected
        }.take(3).joinToString(" · ")
