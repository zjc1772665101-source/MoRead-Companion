package com.mozhi.reader.feature.reader

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.Warning
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.mozhi.reader.R
import com.mozhi.reader.core.acp.AcpAgentProfile
import com.mozhi.reader.ui.components.MoReadBottomSheet

/** The toolbar is quiet when reading. Details and switches live in one sheet in both chat modes. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun CompanionEnginePicker(
    profileId: String?, profiles: List<AcpAgentProfile>, routeAvailable: Boolean, enabled: Boolean, palette: ReaderPalette,
    onSelect: (String?) -> Unit, configSummary: String, onOpenConfig: (() -> Unit)?,
    scopeHint: String, lookupStatus: String? = null, lookupAction: String? = null,
    onLookup: (() -> Unit)? = null, followsGlobal: Boolean = false, connectionNames: Map<String,String> = emptyMap(),
    apiModelId: Long? = null, apiModels: Map<Long,String> = emptyMap(), globalSourceName: String? = null,
    onSelectApi: ((Long) -> Unit)? = null, bookChatOnly: Boolean = false,
    onManageServices: (() -> Unit)? = null,
    lookupDetail: String? = null
) {
    var open by remember { mutableStateOf(false) }
    val active = profiles.firstOrNull { it.id == profileId }
    val duplicateNames = remember(profiles) { profiles.groupingBy { it.name }.eachCount().filterValues { it > 1 }.keys }
    val duplicateWithConnection = remember(profiles, connectionNames) {
        profiles.groupingBy { it.name to connectionNames[it.connectionId].orEmpty() }.eachCount().filterValues { it > 1 }.keys
    }
    fun display(profile: AcpAgentProfile): String = when {
        profile.name !in duplicateNames -> profile.name
        (profile.name to connectionNames[profile.connectionId].orEmpty()) !in duplicateWithConnection ->
            listOfNotNull(profile.name, connectionNames[profile.connectionId]?.takeIf { it.isNotBlank() }).joinToString(" · ")
        else -> listOfNotNull(
            profile.name,
            connectionNames[profile.connectionId]?.takeIf { it.isNotBlank() },
            profile.agentId.takeIf { it.isNotBlank() }
        ).joinToString(" · ")
    }
    val standard = stringResource(R.string.acp_book_standard)
    val resolvedGlobal = globalSourceName ?: active?.takeIf { followsGlobal }?.let(::display)
    val followLabel = resolvedGlobal?.let { stringResource(R.string.ai_routing_follow, it) } ?: standard
    val current = when {
        apiModelId != null -> apiModels[apiModelId] ?: stringResource(R.string.ai_routing_invalid)
        profileId == null -> followLabel
        active != null && routeAvailable -> display(active)
        else -> stringResource(R.string.acp_book_profile_unavailable)
    }
    val label = stringResource(R.string.acp_book_engine_label, current)
    IconButton(onClick = { open = true }, modifier = Modifier.size(48.dp)) {
        when {
            apiModelId != null && apiModelId !in apiModels -> Icon(Icons.Outlined.Warning, label, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
            profileId == null -> Icon(Icons.Outlined.Tune, label, Modifier.size(18.dp), tint = palette.muted)
            active == null || !routeAvailable -> Icon(Icons.Outlined.Warning, label, Modifier.size(18.dp), tint = MaterialTheme.colorScheme.error)
            else -> Icon(Icons.Outlined.Tune, label, Modifier.size(18.dp), tint = palette.accent)
        }
    }
    if (!open) return
    MoReadBottomSheet(onDismissRequest = { open = false }) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Text(stringResource(R.string.companion_engine_title), style = MaterialTheme.typography.titleLarge)
            if (bookChatOnly) Text(stringResource(R.string.acp_book_chat_only), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if ((profileId != null && lookupStatus == null) || !bookChatOnly) Text(scopeHint, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (apiModelId != null && apiModelId !in apiModels) Text(stringResource(R.string.acp_book_api_unavailable), color = MaterialTheme.colorScheme.error)
            if (profileId != null && (active == null || !routeAvailable)) Text(current, color = MaterialTheme.colorScheme.error)
            Column(Modifier.selectableGroup()) {
                EngineOption(followLabel, selected = apiModelId == null && (profileId == null || followsGlobal), enabled = enabled) {
                    open = false
                    if (apiModelId != null || (profileId != null && !followsGlobal)) onSelect(null)
                }
                profiles.forEach { profile ->
                    EngineOption(display(profile), profileId == profile.id && !followsGlobal, enabled) {
                        open = false
                        if (apiModelId != null || profile.id != profileId || followsGlobal) onSelect(profile.id)
                    }
                }
                if (onSelectApi != null && apiModels.isNotEmpty()) {
                    Text(stringResource(R.string.acp_choose_api_model), modifier = Modifier.padding(top = 8.dp), style = MaterialTheme.typography.labelMedium)
                    apiModels.forEach { (id, name) ->
                        EngineOption(name, apiModelId == id, enabled) {
                            open = false
                            if (apiModelId != id) onSelectApi(id)
                        }
                    }
                }
            }
            if (active != null && routeAvailable) {
                HorizontalDivider()
                Text(configSummary.ifBlank { stringResource(R.string.acp_book_model_default) },
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (onOpenConfig != null) TextButton(enabled = enabled, onClick = { open = false; onOpenConfig() }) {
                    Text(stringResource(R.string.acp_companion_remote_config))
                }
                if (lookupAction != null && onLookup != null) {
                    Text(lookupDetail ?: stringResource(R.string.acp_book_lookup_detail), style = MaterialTheme.typography.bodySmall)
                    if (lookupStatus != null) Text(lookupStatus, style = MaterialTheme.typography.bodySmall)
                    TextButton(enabled = enabled, onClick = onLookup) { Text(lookupAction) }
                }
            }
            if (onManageServices != null) TextButton(enabled = enabled, onClick = { open = false; onManageServices() }) {
                Text(stringResource(R.string.settings_ai_services))
            }
            TextButton(onClick = { open = false }, modifier = Modifier.align(Alignment.End)) {
                Text(stringResource(R.string.acp_close))
            }
        }
    }
}

@Composable
private fun EngineOption(title: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
        .selectable(selected = selected, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, enabled = enabled, onClick = null)
        Text(title, modifier = Modifier.padding(start = 12.dp, top = 6.dp, bottom = 6.dp))
    }
}
