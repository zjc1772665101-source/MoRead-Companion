package com.mozhi.reader.feature.acp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.SmartToy
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.toStringRes
import com.mozhi.reader.core.acp.*
import com.mozhi.reader.ui.components.*
import java.util.UUID

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun AcpConnectionsScreen(onBack: () -> Unit, onChat: (String) -> Unit, vm: AcpConnectionsViewModel = hiltViewModel()) {
    val state by vm.state.collectAsStateWithLifecycle()
    val busy by vm.busy.collectAsStateWithLifecycle()
    val failed by vm.failed.collectAsStateWithLifecycle()
    val authenticationRequired by vm.authenticationRequired.collectAsStateWithLifecycle()
    val discovered by vm.discovered.collectAsStateWithLifecycle()
    val testResult by vm.testResult.collectAsStateWithLifecycle()
    val errorKind by vm.errorKind.collectAsStateWithLifecycle()
    val testedProfileName by vm.testedProfileName.collectAsStateWithLifecycle()
    val profileConfig by vm.profileConfig.collectAsStateWithLifecycle()
    val onLabel = stringResource(R.string.acp_switch_on)
    val offLabel = stringResource(R.string.acp_switch_off)
    var connection by remember { mutableStateOf<AcpConnectionConfig?>(null) }
    var editingConnection by remember { mutableStateOf(false) }
    var profile by remember { mutableStateOf<AcpAgentProfile?>(null) }
    var deleteAction by remember { mutableStateOf<(() -> Unit)?>(null) }

    MoReadSecondaryPage(title = stringResource(R.string.acp_connections), onBack = onBack,
        subtitle = stringResource(R.string.acp_empty_hint).takeIf { state.connections.isEmpty() },
        actions = { if (busy) CircularProgressIndicator(Modifier.padding(end = 12.dp).size(22.dp), strokeWidth = 2.dp) }
    ) {
        if (busy) item(key = "connection-working") {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(stringResource(R.string.acp_connection_working), style = MaterialTheme.typography.bodyMedium)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
        }
        item {
            MoReadSection {
                MoReadSwitchRow(
                    title = stringResource(R.string.acp_default_lookup_title),
                    subtitle = stringResource(R.string.acp_default_lookup_summary),
                    checked = state.defaultAllowBookLookup,
                    enabled = !busy,
                    onCheckedChange = vm::setDefaultAllowBookLookup,
                    subtitleMaxLines = 4
                )
            }
        }
        item { DashedAddRow(stringResource(R.string.acp_add_connection), enabled = !busy, onClick = {
            connection = AcpConnectionConfig(UUID.randomUUID().toString(), "", "")
            editingConnection = true
        }) }
        items(state.connections, key = { it.id }) { item ->
            MoReadSection(title = item.name, icon = Icons.Outlined.SmartToy) {
                MoReadRow(title = item.endpointUrl, subtitle = stringResource(if (item.mode == AcpEndpointMode.BRIDGE) R.string.acp_bridge else R.string.acp_direct))
                FlowRow {
                    TextButton(enabled = !busy, onClick = { connection = item; editingConnection = true }) { Text(stringResource(R.string.acp_edit)) }
                    TextButton(enabled = !busy, onClick = { deleteAction = { vm.deleteConnection(item.id) } }) { Text(stringResource(R.string.acp_delete)) }
                    if (item.mode == AcpEndpointMode.BRIDGE) TextButton(onClick = { vm.discover(item) }, enabled = !busy) { Text(stringResource(R.string.acp_discover)) }
                }
                state.profiles.filter { it.connectionId == item.id }.forEach { agent ->
                    MoReadRowDivider()
                    val defaultsSummary = state.routeKey(agent.id)
                        ?.let { state.effectiveProfileOverrides(it).savedSummary(onLabel, offLabel) }
                        .orEmpty()
                    val subtitle = listOfNotNull(
                        agent.description.takeIf(String::isNotBlank),
                        defaultsSummary.takeIf(String::isNotBlank)?.let { stringResource(R.string.acp_profile_defaults_summary, it) }
                    ).joinToString("\n")
                    MoReadRow(title = agent.name, subtitle = subtitle)
                    FlowRow {
                        TextButton(enabled = !busy, onClick = { profile = agent }) { Text(stringResource(R.string.acp_edit)) }
                        TextButton(enabled = !busy, onClick = { vm.openProfileConfig(agent.id) }) { Text(stringResource(R.string.acp_profile_defaults)) }
                        TextButton(enabled = !busy, onClick = { deleteAction = { vm.deleteProfile(agent.id) } }) { Text(stringResource(R.string.acp_delete)) }
                        TextButton(onClick = { vm.test(agent.id) }, enabled = !busy) { Text(stringResource(R.string.acp_test)) }
                        TextButton(enabled = !busy, onClick = { onChat(agent.id) }) { Text(stringResource(R.string.acp_start)) }
                    }
                }
                DashedAddRow(stringResource(R.string.acp_add_agent), enabled = !busy, onClick = {
                    profile = AcpAgentProfile(UUID.randomUUID().toString(), item.id, "", "")
                })
            }
        }
    }
    if (editingConnection && connection != null) ConnectionEditor(connection!!, busy, state.connections.any { it.id == connection!!.id }, onDismiss = { editingConnection = false }) { value, token, clear ->
        vm.saveConnection(value, token, clear) { editingConnection = false }
    }
    profile?.let { agent ->
        val mode = state.connections.find { it.id == agent.connectionId }?.mode
        ProfileEditor(agent, mode == AcpEndpointMode.BRIDGE, busy, state.profiles.any { it.id == agent.id }, onDismiss = { profile = null }) { vm.saveProfile(it) { profile = null } }
    }
    deleteAction?.let { action ->
        AlertDialog(onDismissRequest = { deleteAction = null }, title = { Text(stringResource(R.string.acp_delete)) },
            text = { Text(stringResource(R.string.acp_confirm_delete)) },
            confirmButton = { TextButton(enabled = !busy, onClick = { action(); deleteAction = null }) { Text(stringResource(R.string.acp_delete)) } },
            dismissButton = { TextButton(onClick = { deleteAction = null }) { Text(stringResource(R.string.acp_cancel)) } })
    }
    discovered?.let { result ->
        var selected by remember(result) { mutableStateOf(result.agents.map { it.id }.toSet()) }
        AlertDialog(onDismissRequest = vm::dismissDiscovery, title = { Text(stringResource(R.string.acp_discover)) },
            text = { Column(Modifier.heightIn(max = 400.dp).verticalScroll(rememberScrollState())) {
                if (result.agents.isEmpty()) Text(stringResource(R.string.acp_no_discovery))
                result.agents.forEach { agent ->
                    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(agent.id in selected, enabled = !busy, role = Role.Checkbox,
                        onValueChange = { selected = if (it) selected + agent.id else selected - agent.id }).padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(agent.id in selected, onCheckedChange = null, enabled = !busy)
                        Column(Modifier.weight(1f).padding(start = 12.dp)) {
                            Text(agent.name); Text(agent.id, style = MaterialTheme.typography.bodySmall)
                            if (agent.description.isNotBlank()) Text(agent.description)
                        }
                    }
                }
            } },
            confirmButton = { TextButton(enabled = selected.isNotEmpty() && !busy, onClick = { vm.import(result, selected) }) { Text(stringResource(R.string.acp_import)) } },
            dismissButton = { TextButton(onClick = vm::dismissDiscovery) { Text(stringResource(R.string.acp_cancel)) } })
    }
    testResult?.let { result ->
        val yes = stringResource(R.string.acp_yes); val no = stringResource(R.string.acp_no)
        fun label(value: Boolean) = if (value) yes else no
        val init = result.init
        AlertDialog(onDismissRequest = vm::dismissTest, title = { Text(stringResource(R.string.acp_test_result)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(listOfNotNull(init.agentInfo?.title?.takeIf { it.isNotBlank() }
                        ?: init.agentInfo?.name?.takeIf { it.isNotBlank() } ?: testedProfileName, init.agentInfo?.version).joinToString(" "))
                    Text(stringResource(R.string.acp_test_handshake_ready, init.protocolVersion))
                    Text(stringResource(R.string.acp_test_session_ready, label(result.sessionReady)))
                    if (result.authRequired) Text(stringResource(R.string.acp_authentication_required))
                    Text(stringResource(R.string.acp_capabilities, label(init.capabilities.supportsListSessions),
                        label(init.capabilities.loadSession), label(init.capabilities.supportsResumeSession)))
                    Text(stringResource(R.string.acp_test_book_lookup, label(result.bookLookupSupported)))
                    if (result.sessionReady && !result.authRequired) Text(stringResource(R.string.ai_companion_adopt_hint), style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = {
                if (result.sessionReady && !result.authRequired)
                    TextButton(enabled = !busy, onClick = { vm.useTestedAsCompanion(onBack) }) { Text(stringResource(R.string.ai_companion_adopt)) }
                else TextButton(onClick = vm::dismissTest) { Text(stringResource(R.string.acp_ok)) }
            }, dismissButton = {
                if (result.sessionReady && !result.authRequired) TextButton(onClick = vm::dismissTest) { Text(stringResource(R.string.ai_companion_keep)) }
            })
    }
    profileConfig?.let { cfg ->
        val agentName = state.profiles.find { it.id == cfg.profileId }?.name
        AcpConfigOptionsSheet(
            title = agentName?.let { "${stringResource(R.string.acp_profile_defaults)} · $it" } ?: stringResource(R.string.acp_profile_defaults),
            options = cfg.options,
            canChange = !busy,
            loading = cfg.loading,
            updating = cfg.updatingOptionIds.isNotEmpty(),
            errorText = cfg.errorRes?.let { stringResource(it) },
            onDismiss = vm::dismissProfileConfig,
            onSelect = vm::updateProfileConfig,
            onReset = vm::resetProfileConfig,
            hintText = stringResource(R.string.acp_profile_config_hint),
            resetLabel = stringResource(R.string.acp_reset_profile_config)
        )
    }
    if (failed) AlertDialog(onDismissRequest = vm::dismissError, text = { Text(stringResource(
            if (authenticationRequired && errorKind != com.mozhi.reader.ai.acp.AcpErrorKind.ACCESS_DENIED) R.string.acp_authentication_required
            else errorKind.toStringRes()
        )) },
        confirmButton = { TextButton(onClick = vm::dismissError) { Text(stringResource(R.string.acp_ok)) } })
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
private fun ConnectionEditor(initial: AcpConnectionConfig, busy: Boolean, editing: Boolean, onDismiss: () -> Unit, onSave: (AcpConnectionConfig, String, Boolean) -> Unit) {
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var endpoint by remember(initial.id) { mutableStateOf(initial.endpointUrl) }
    var mode by remember(initial.id) { mutableStateOf(initial.mode) }
    var cleartext by remember(initial.id) { mutableStateOf(initial.allowCleartext) }
    var token by remember(initial.id) { mutableStateOf("") }
    var clear by remember { mutableStateOf(false) }
    val valid = validateAndNormalizeEndpoint(endpoint, mode, cleartext).isSuccess
    MoReadBottomSheet(onDismissRequest = onDismiss) {
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        fun finishInput() { focus.clearFocus(force = true); keyboard?.hide() }
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(if (editing) R.string.acp_edit_connection else R.string.acp_add_connection), style = MaterialTheme.typography.titleLarge)
            OutlinedTextField(name, { name = it }, singleLine = true, enabled = !busy, label = { Text(stringResource(R.string.acp_name)) }, modifier = Modifier.fillMaxWidth())
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) { AcpEndpointMode.entries.forEach { value ->
                FilterChip(selected = mode == value, enabled = !busy, onClick = { mode = value },
                    label = { Text(stringResource(if (value == AcpEndpointMode.BRIDGE) R.string.acp_bridge else R.string.acp_direct)) })
            } }
            OutlinedTextField(endpoint, { endpoint = it }, singleLine = true, enabled = !busy, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                label = { Text(stringResource(R.string.acp_endpoint)) }, isError = endpoint.isNotBlank() && !valid, modifier = Modifier.fillMaxWidth())
            if (endpoint.isNotBlank() && !valid) Text(stringResource(R.string.acp_endpoint_invalid), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            OutlinedTextField(token, { token = it }, label = { Text(stringResource(R.string.acp_token)) },
                supportingText = { Text(stringResource(if (editing) R.string.acp_token_hint else R.string.acp_token_optional)) },
                singleLine = true, enabled = !busy && !clear, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
            if (editing) Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(clear, enabled = !busy && token.isBlank(), role = Role.Checkbox, onValueChange = { clear = it }),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Checkbox(clear, onCheckedChange = null, enabled = !busy && token.isBlank())
                Text(stringResource(R.string.acp_clear_token), Modifier.weight(1f))
            }
            if (initial.endpointUrl.isNotBlank() && endpointOrigin(initial.endpointUrl) != endpointOrigin(endpoint) && token.isBlank())
                Text(stringResource(R.string.acp_origin_changed), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .toggleable(cleartext, enabled = !busy, role = Role.Switch, onValueChange = { cleartext = it }),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Switch(cleartext, onCheckedChange = null, enabled = !busy)
                Text(stringResource(R.string.acp_cleartext), Modifier.weight(1f))
            }
            Text(stringResource(R.string.acp_cleartext_warning), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                TextButton(onClick = { finishInput(); onDismiss() }) { Text(stringResource(R.string.acp_cancel)) }
                Button(onClick = { finishInput(); onSave(initial.copy(name = name.trim(), endpointUrl = endpoint, mode = mode, allowCleartext = cleartext), token, clear) },
                    enabled = !busy && name.isNotBlank() && valid) { Text(stringResource(R.string.acp_save)) }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ProfileEditor(initial: AcpAgentProfile, bridge: Boolean, busy: Boolean, editing: Boolean, onDismiss: () -> Unit, onSave: (AcpAgentProfile) -> Unit) {
    var name by remember(initial.id) { mutableStateOf(initial.name) }
    var agentId by remember(initial.id) { mutableStateOf(initial.agentId) }
    var description by remember(initial.id) { mutableStateOf(initial.description) }
    var workingDirectory by remember(initial.id) { mutableStateOf(initial.workingDirectory) }
    MoReadBottomSheet(onDismissRequest = onDismiss) {
        val focus = LocalFocusManager.current
        val keyboard = LocalSoftwareKeyboardController.current
        fun finishInput() { focus.clearFocus(force = true); keyboard?.hide() }
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Text(stringResource(if (editing) R.string.acp_edit_agent else R.string.acp_add_agent), style = MaterialTheme.typography.titleLarge)
            OutlinedTextField(name, { name = it }, singleLine = true, enabled = !busy, label = { Text(stringResource(R.string.acp_name)) }, modifier = Modifier.fillMaxWidth())
            if (bridge) OutlinedTextField(agentId, { agentId = it }, singleLine = true, enabled = !busy, label = { Text(stringResource(R.string.acp_agent_id)) },
                isError = agentId.isNotBlank() && !validBridgeAgentId(agentId.trim()),
                supportingText = { Text(stringResource(R.string.acp_agent_id_hint)) }, modifier = Modifier.fillMaxWidth())
            if (!bridge) OutlinedTextField(workingDirectory, { workingDirectory = it }, singleLine = true, enabled = !busy, label = { Text(stringResource(R.string.acp_working_directory)) }, modifier = Modifier.fillMaxWidth())
            OutlinedTextField(description, { description = it }, enabled = !busy, label = { Text(stringResource(R.string.acp_description)) }, modifier = Modifier.fillMaxWidth())
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End)) {
                TextButton(onClick = { finishInput(); onDismiss() }) { Text(stringResource(R.string.acp_cancel)) }
                Button(enabled = !busy && name.isNotBlank() && (!bridge || validBridgeAgentId(agentId.trim())), onClick = {
                    finishInput()
                    onSave(initial.copy(name = name.trim(), agentId = agentId.trim(), description = description.trim(), workingDirectory = workingDirectory.trim()))
                }) { Text(stringResource(R.string.acp_save)) }
            }
        }
    }
}
