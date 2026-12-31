package com.mozhi.reader.feature.acp

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import kotlinx.coroutines.flow.conflate
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.*
import com.mozhi.reader.ai.acp.protocol.AcpToolCallStatus
import com.mozhi.reader.feature.reader.*
import com.mozhi.reader.ui.MoReadWindowWidth
import com.mozhi.reader.ui.rememberMoReadWindowWidth

internal fun acpTailScrollDelta(count: Int, lastVisible: Int?, lastBottom: Int, viewportBottom: Int): Int? =
    if (count == 0) 0 else if (lastVisible != count - 1) null else (lastBottom - viewportBottom).coerceAtLeast(0)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun AcpChatScreen(profileId: String?, onBack: () -> Unit, onManage: () -> Unit, vm: AcpChatViewModel = hiltViewModel()) {
    val saved by vm.saved.collectAsStateWithLifecycle()
    val state by vm.session.collectAsStateWithLifecycle()
    val failed by vm.failed.collectAsStateWithLifecycle()
    val authenticationRequired by vm.authenticationRequired.collectAsStateWithLifecycle()
    val expanded = rememberMoReadWindowWidth() == MoReadWindowWidth.EXPANDED
    val palette = companionChatPalette()
    var showSessions by remember { mutableStateOf(false) }
    var showConfig by remember { mutableStateOf(false) }
    var showActions by remember { mutableStateOf(false) }
    val input = vm.draft(state.draftScope, state.sessionId)
    var dismissedReplay by remember(state.replayNotice) { mutableStateOf(false) }
    LaunchedEffect(profileId, saved.profiles, state.activeProfileId) { vm.initialize(profileId) }
    val agent = saved.profiles.find { it.id == state.activeProfileId }
    val sessionBusy = state.isChangingSession || state.isLoadingHistory || state.connectionStatus == AcpConnectionStatus.CONNECTING
    val canCreate = state.connectionStatus == AcpConnectionStatus.CONNECTED && !sessionBusy
    val canConfigure = canCreate && state.sessionId != null && state.configOptions.isNotEmpty()
    val canDraft = state.draftScope != null && state.sessionId != null && !sessionBusy
    LaunchedEffect(canConfigure) { if (!canConfigure) showConfig = false }
    val status = stringResource(when {
        state.isLoadingHistory -> R.string.acp_loading_history
        state.connectionStatus == AcpConnectionStatus.CONNECTING -> R.string.acp_connecting
        state.isChangingSession -> R.string.acp_preparing_session
        else -> when (state.connectionStatus) {
        AcpConnectionStatus.CONNECTED -> R.string.acp_connected
        AcpConnectionStatus.CONNECTING -> R.string.acp_connecting
        AcpConnectionStatus.DISCONNECTED -> R.string.acp_disconnected
        AcpConnectionStatus.FAILED -> R.string.acp_failed
        }
    })
    val manage = { showSessions = false; onManage() }
    val select: (String) -> Unit = { vm.select(it); showSessions = false }
    val open: (String) -> Unit = { vm.openSession(it); showSessions = false }
    Scaffold(topBar = {
        TopAppBar(title = {
            Column {
                Text(agent?.name ?: stringResource(R.string.acp_chat), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(status, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.acp_close)) } },
            actions = {
                if (!expanded) IconButton(onClick = { showSessions = true }) { Icon(Icons.Outlined.Menu, stringResource(R.string.acp_sessions)) }
                Box {
                    IconButton(onClick = { showActions = true }) { Icon(Icons.Outlined.MoreVert, stringResource(R.string.acp_more_actions)) }
                    DropdownMenu(expanded = showActions, onDismissRequest = { showActions = false }) {
                        DropdownMenuItem(text = { Text(stringResource(R.string.acp_new_session)) }, enabled = canCreate,
                            leadingIcon = { Icon(Icons.Outlined.Add, null) }, onClick = { showActions = false; vm.newSession() })
                        DropdownMenuItem(text = { Text(stringResource(R.string.acp_config)) }, enabled = canConfigure,
                            leadingIcon = { Icon(Icons.Outlined.Tune, null) }, onClick = { showActions = false; showConfig = true })
                        DropdownMenuItem(text = { Text(stringResource(R.string.acp_reconnect)) }, enabled = state.activeProfileId != null && !sessionBusy && state.connectionStatus != AcpConnectionStatus.CONNECTED,
                            leadingIcon = { Icon(Icons.Outlined.Refresh, null) }, onClick = { showActions = false; vm.reconnect() })
                        DropdownMenuItem(text = { Text(stringResource(R.string.acp_manage)) },
                            leadingIcon = { Icon(Icons.Outlined.Settings, null) }, onClick = { showActions = false; manage() })
                    }
                }
            })
    }) { padding ->
        Row(Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding()) {
            if (expanded) {
                Box(Modifier.width(280.dp).fillMaxHeight()) {
                    AcpSessionList(saved, state, null, select, open, vm::newSession, vm::refresh, manage)
                }
                VerticalDivider()
            }
            Column(Modifier.weight(1f).fillMaxHeight()) {
                if (saved.profiles.isEmpty()) {
                    Column(Modifier.padding(24.dp)) {
                        Text(stringResource(R.string.acp_no_profiles), style = MaterialTheme.typography.titleLarge)
                        Text(stringResource(R.string.acp_empty_hint))
                        Button(onClick = onManage) { Text(stringResource(R.string.acp_manage)) }
                    }
                } else {
                    if (failed || state.errorMessage != null) {
                        Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer) {
                            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Text(stringResource(when {
                                state.errorKind == AcpErrorKind.ACCESS_DENIED -> R.string.acp_access_denied
                                authenticationRequired || state.errorKind == AcpErrorKind.AUTHENTICATION_REQUIRED -> R.string.acp_authentication_required
                                state.errorKind == AcpErrorKind.RESTORE -> R.string.acp_restore_failed
                                state.errorKind == AcpErrorKind.UNAVAILABLE -> R.string.acp_service_busy
                                state.errorKind == AcpErrorKind.PROTOCOL -> R.string.acp_version_mismatch
                                else -> R.string.acp_error
                            }), style = MaterialTheme.typography.bodyMedium)
                            FlowRow {
                                if (state.activeProfileId != null && state.connectionStatus != AcpConnectionStatus.CONNECTED) TextButton(onClick = vm::reconnect, enabled = !sessionBusy) { Text(stringResource(R.string.acp_reconnect)) }
                                if (canCreate && state.sessionId == null) TextButton(onClick = vm::newSession) { Text(stringResource(R.string.acp_new_session)) }
                                TextButton(onClick = vm::clearError) { Text(stringResource(R.string.acp_close)) }
                            }
                        }
                        }
                    }
                    if (sessionBusy) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (state.replayNotice != null && !dismissedReplay) Row(Modifier.padding(8.dp)) {
                        Text(stringResource(if (state.replayNotice == "Session cannot be restored") R.string.acp_no_restore else R.string.acp_replay_notice), Modifier.weight(1f))
                        TextButton(onClick = { dismissedReplay = true }) { Text(stringResource(R.string.acp_close)) }
                    }
                    val listState = rememberLazyListState()
                    val messages = state.messages + listOfNotNull(state.liveTurn)
                    var followTail by remember(state.activeProfileId, state.sessionId) { mutableStateOf(true) }
                    val trackReader = remember(listState, state.activeProfileId, state.sessionId) { object : NestedScrollConnection {
                        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                            if (source == NestedScrollSource.UserInput && available.y > 0 && listState.canScrollBackward) followTail = false
                            return Offset.Zero
                        }
                        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                            if (consumed.y < 0 && !listState.canScrollForward) followTail = true
                            return Offset.Zero
                        }
                    } }
                    LaunchedEffect(listState, followTail, state.sessionId) {
                        if (!followTail) return@LaunchedEffect
                        snapshotFlow {
                            val layout = listState.layoutInfo
                            val last = layout.visibleItemsInfo.lastOrNull()
                            layout.totalItemsCount to acpTailScrollDelta(layout.totalItemsCount, last?.index,
                                (last?.offset ?: 0) + (last?.size ?: 0), layout.viewportEndOffset - layout.afterContentPadding)
                        }.conflate().collect { (count, delta) ->
                            if (followTail && count > 0 && !listState.isScrollInProgress) {
                                if (delta == null) listState.scrollToItem(count - 1)
                                else if (delta > 0) listState.scrollBy(delta.toFloat())
                            }
                        }
                    }
                    LazyColumn(Modifier.weight(1f).fillMaxWidth().nestedScroll(trackReader).testTag("acp-transcript"), state = listState, contentPadding = PaddingValues(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        if (messages.isEmpty()) item {
                            if (canCreate && state.sessionId == null)
                                TextButton(onClick = vm::newSession) { Text(stringResource(R.string.acp_new_session)) }
                            else Text(stringResource(when {
                                state.isLoadingHistory -> R.string.acp_loading_history
                                sessionBusy -> R.string.acp_preparing_session
                                state.sessionId == null -> R.string.acp_wait_for_session
                                else -> R.string.acp_empty_chat
                            }))
                        }
                        items(messages, key = { it.id }) { message ->
                            if (message.role == "user") {
                                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                                    Surface(
                                        shape = RoundedCornerShape(18.dp),
                                        color = MaterialTheme.colorScheme.primaryContainer,
                                        contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                        modifier = Modifier.widthIn(max = 320.dp)
                                    ) {
                                        Text(
                                            message.text,
                                            style = MaterialTheme.typography.bodyMedium,
                                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp)
                                        )
                                    }
                                }
                            } else {
                                Column {
                                    val live = message.id == state.liveTurn?.id
                                    CompanionProcessCard(message.toolCalls.map { it.toExecutionStep() }, message.thought, palette, live, stateKey = message.id)
                                    if (live) StreamingAiRichText(message.text, palette) else AiRichText(message.text, palette)
                                    message.planEntries.forEach { Text("${it.content} · ${it.status}", style = MaterialTheme.typography.bodySmall) }
                                    if (message.isInterrupted) Text(stringResource(R.string.acp_interrupted))
                                    if (message.stopReason == "cancelled") Text(stringResource(R.string.acp_cancelled))
                                    if (message.toolCalls.any { it.status == AcpToolCallStatus.CANCELLED }) Text(stringResource(R.string.acp_cancelled))
                                }
                            }
                        }
                    }
                    if (state.pendingPermissions.isNotEmpty()) Text(stringResource(R.string.acp_waiting_permission), Modifier.padding(horizontal = 16.dp))
                    if (state.turnState == AcpTurnState.CANCELLING) Text(stringResource(R.string.acp_cancelling), Modifier.padding(horizontal = 16.dp))
                    CompanionComposer(input, { vm.setDraft(state.draftScope, state.sessionId, it) }, emptyList(), {}, listOf(
                        ComposerAction(Icons.Outlined.Add, stringResource(R.string.acp_new_session), vm::newSession, enabled = canCreate),
                        ComposerAction(Icons.Outlined.Tune, stringResource(R.string.acp_config), { showConfig = true }, enabled = canConfigure),
                        ComposerAction(Icons.Outlined.Menu, stringResource(R.string.acp_sessions), { showSessions = true }),
                        ComposerAction(Icons.Outlined.Refresh, stringResource(R.string.acp_reconnect), vm::reconnect, enabled = state.activeProfileId != null && !sessionBusy && state.connectionStatus != AcpConnectionStatus.CONNECTED),
                        ComposerAction(Icons.Outlined.Settings, stringResource(R.string.acp_manage), manage)
                    ), state.turnState == AcpTurnState.STREAMING || state.turnState == AcpTurnState.CANCELLING, palette,
                        onSend = { vm.send(state.draftScope, state.sessionId, input) }, onStop = vm::stop,
                        placeholder = stringResource(if (canDraft) R.string.acp_input else R.string.acp_wait_for_session),
                        enabled = canCreate && canDraft, inputEnabled = canDraft)
                }
            }
        }
    }
    if (showSessions) AcpSessionSheet(saved, state, { showSessions = false }, select, open, vm::newSession, vm::refresh, manage)
    if (showConfig && canConfigure) AcpConfigSheet(state, { showConfig = false }, vm::update)
    val request = state.pendingPermissions.firstOrNull()
    AcpPermissionDialog(request, agent?.name ?: stringResource(R.string.acp_chat)) { outcome ->
        request?.let { vm.respond(it, outcome) }
    }
}
