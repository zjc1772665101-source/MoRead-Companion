package com.mozhi.reader.feature.acp

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.protocol.AcpPermissionOutcome
import com.mozhi.reader.ai.acp.protocol.AcpPermissionRequest

@Composable
internal fun AcpPermissionDialog(
    request: AcpPermissionRequest?,
    agentName: String,
    onRespond: (AcpPermissionOutcome) -> Unit
) {
    if (request == null) return
    AlertDialog(
        onDismissRequest = { onRespond(AcpPermissionOutcome.Cancelled) },
        title = { Text(stringResource(R.string.acp_permission_title, agentName)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(request.title)
                request.kind?.let { Text(it) }
                if (!request.inputSummary.isNullOrBlank()) {
                    Text(stringResource(R.string.acp_permission_parameters))
                    Surface(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.small) {
                        Text(request.inputSummary, Modifier.padding(8.dp), fontFamily = FontFamily.Monospace)
                    }
                }
            }
        },
        confirmButton = {
            Column(Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())) {
                request.options.sortedBy { permissionPriority(it.kind) }.forEach { option ->
                    val respond = { onRespond(AcpPermissionOutcome.Selected(option.optionId)) }
                    val label: @Composable () -> Unit = {
                        Column {
                            Text(option.name)
                            val scope = when (option.kind) {
                                "allow_once" -> R.string.acp_permission_allow_once
                                "allow_always" -> R.string.acp_permission_allow_always
                                "reject_once" -> R.string.acp_permission_reject_once
                                "reject_always" -> R.string.acp_permission_reject_always
                                else -> null
                            }
                            if (scope != null) Text(stringResource(scope), style = MaterialTheme.typography.bodySmall)
                        }
                    }
                    when (option.kind) {
                        "allow_once" -> FilledTonalButton(onClick = respond) { label() }
                        "allow_always" -> {
                            Text(stringResource(R.string.acp_permission_persistent_risk),
                                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            TextButton(onClick = respond) { label() }
                        }
                        else -> OutlinedButton(onClick = respond) { label() }
                    }
                }
            }
        },
        dismissButton = {
            TextButton(onClick = { onRespond(AcpPermissionOutcome.Cancelled) }) {
                Text(stringResource(R.string.acp_cancel))
            }
        }
    )
}

internal fun permissionPriority(kind: String?) = when (kind) {
    "allow_once" -> 0
    "allow_always" -> 2
    else -> 1
}
