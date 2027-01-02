package com.mozhi.reader.feature.acp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.*
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.AcpSessionUiState
import com.mozhi.reader.ai.acp.AcpConnectionStatus
import com.mozhi.reader.core.acp.AcpPersistedState
import com.mozhi.reader.ui.components.NavigationSheet

@Composable
internal fun AcpSessionSheet(saved: AcpPersistedState, state: AcpSessionUiState, onDismiss: () -> Unit,
    onSelect: (String) -> Unit, onOpen: (String) -> Unit, onNew: () -> Unit, onRefresh: (Boolean) -> Unit, onManage: () -> Unit) {
    NavigationSheet(onDismissRequest = onDismiss, containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface, scrimColor = MaterialTheme.colorScheme.scrim.copy(alpha = .4f)) {
        AcpSessionList(saved, state, onDismiss, onSelect, onOpen, onNew, onRefresh, onManage)
    }
}

@Composable
internal fun AcpSessionList(saved: AcpPersistedState, state: AcpSessionUiState, onDismiss: (() -> Unit)?,
    onSelect: (String) -> Unit, onOpen: (String) -> Unit, onNew: () -> Unit, onRefresh: (Boolean) -> Unit, onManage: () -> Unit) {
    val switching = state.isChangingSession || state.isLoadingHistory || state.connectionStatus == AcpConnectionStatus.CONNECTING
    val connected = state.connectionStatus == AcpConnectionStatus.CONNECTED && !switching
    val canRestore = connected && (state.capabilities.loadSession || state.capabilities.supportsResumeSession)
    val activeDisplayedId = state.sessionId ?: state.offlineSessionId
    LazyColumn(Modifier.fillMaxSize().padding(16.dp)) {
        item {
            Row { Text(stringResource(R.string.acp_sessions), style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
                if (onDismiss != null) TextButton(onClick = onDismiss) { Text(stringResource(R.string.acp_close)) } }
        }
        saved.profiles.forEach { profile ->
            item(key = "profile:${profile.id}") { TextButton(enabled = !switching && !(connected && profile.id == state.activeProfileId), onClick = { onSelect(profile.id) }) {
                Text(if (profile.id == state.activeProfileId) "✓ ${profile.name}" else profile.name)
            } }
        }
        item { TextButton(onClick = onManage) { Text(stringResource(R.string.acp_manage)) } }
        item { TextButton(onClick = onNew, enabled = connected) { Text(stringResource(R.string.acp_new_session)) } }
        if (state.capabilities.supportsListSessions) {
            item { Text(stringResource(R.string.acp_remote_sessions), style = MaterialTheme.typography.titleMedium)
                TextButton(enabled = connected && !state.isRefreshingSessions, onClick = { onRefresh(false) }) { Text(stringResource(R.string.acp_refresh)) }
                if (state.isRefreshingSessions) LinearProgressIndicator(Modifier.fillMaxWidth())
                if (state.errorMessage == "Could not list sessions") Text(stringResource(R.string.acp_error), color = MaterialTheme.colorScheme.error)
            }
            state.remoteSessions.forEach { session ->
                item(key = "remote:${session.sessionId}") { TextButton(enabled = canRestore && activeDisplayedId != session.sessionId, onClick = { onOpen(session.sessionId) }) { Text(session.title ?: session.sessionId) } }
            }
            if (state.remoteNextCursor != null) item { TextButton(enabled = connected && !state.isRefreshingSessions, onClick = { onRefresh(true) }) { Text(stringResource(R.string.acp_load_more)) } }
        }
        item { Text(stringResource(R.string.acp_recent_sessions), style = MaterialTheme.typography.titleMedium) }
        saved.recentSessions.filter { it.profileId == state.activeProfileId }.forEach { session ->
            val cachedOffline = session.remoteSessionId in state.cachedSessionIds
            val canOpenRecent = (canRestore || (!canRestore && !switching && cachedOffline)) && activeDisplayedId != session.remoteSessionId
            val subtitleRes = when {
                !connected && cachedOffline -> com.mozhi.reader.R.string.acp_session_cached_offline
                connected && state.capabilities.loadSession -> com.mozhi.reader.R.string.acp_session_supports_replay
                connected && state.capabilities.supportsResumeSession -> com.mozhi.reader.R.string.acp_session_resume_only
                cachedOffline -> com.mozhi.reader.R.string.acp_session_cached_offline
                connected && !canRestore -> com.mozhi.reader.R.string.acp_no_restore
                else -> null
            }
            item(key = "recent:${session.remoteSessionId}") {
                Column {
                    TextButton(enabled = canOpenRecent, onClick = { onOpen(session.remoteSessionId) }) { Text(session.title.ifBlank { session.remoteSessionId }) }
                    if (subtitleRes != null) Text(stringResource(subtitleRes), style = MaterialTheme.typography.bodySmall)
                }
            }
        }
    }
}
