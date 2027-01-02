package com.mozhi.reader.feature.acp

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import android.widget.Toast
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.launch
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.*
import com.mozhi.reader.ai.acp.protocol.AcpToolCallStatus
import com.mozhi.reader.feature.reader.*
import com.mozhi.reader.ui.MoReadWindowWidth
import com.mozhi.reader.ui.rememberMoReadWindowWidth

internal fun acpTailScrollDelta(count: Int, lastVisible: Int?, lastBottom: Int, viewportBottom: Int): Int? =
    if (count == 0) 0 else if (lastVisible != count - 1) null else (lastBottom - viewportBottom).coerceAtLeast(0)

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class, ExperimentalFoundationApi::class)
@Composable
fun AcpChatScreen(
    profileId: String?,
    onBack: () -> Unit,
    onManage: () -> Unit,
    vm: AcpChatViewModel = hiltViewModel(),
    modeSwitch: com.mozhi.reader.feature.companion.ChatModeSwitchConfig? = null
) {
    val saved by vm.saved.collectAsStateWithLifecycle()
    val state by vm.session.collectAsStateWithLifecycle()
    val failed by vm.failed.collectAsStateWithLifecycle()
    val authenticationRequired by vm.authenticationRequired.collectAsStateWithLifecycle()
    val expanded = rememberMoReadWindowWidth() == MoReadWindowWidth.EXPANDED
    val palette = companionChatPalette()
    var showSessions by remember { mutableStateOf(false) }
    var showConfig by remember { mutableStateOf(false) }
    var showActions by remember { mutableStateOf(false) }
    var showTurnNavigator by remember { mutableStateOf(false) }
    var showExport by remember { mutableStateOf(false) }
    var showModesGuide by remember { mutableStateOf(false) }
    val displaySessionId = state.sessionId ?: state.offlineSessionId
    val messages = remember(state.messages, state.liveTurn) { state.messages + listOfNotNull(state.liveTurn) }
    val turnAnchors = remember(messages, state.liveTurn?.id) { extractAcpTurnAnchors(messages, state.liveTurn?.id) }
    val listState = remember(state.activeProfileId, displaySessionId) {
        androidx.compose.foundation.lazy.LazyListState(firstVisibleItemIndex = (messages.lastIndex).coerceAtLeast(0))
    }
    var followTail by remember(state.activeProfileId, displaySessionId) { mutableStateOf(true) }
    val uiScope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current
    val context = LocalContext.current
    val copiedLabel = stringResource(R.string.chat_copied)
    val copiedWholeLabel = stringResource(R.string.chat_copied_whole_reply)
    val copyWholeLabel = stringResource(R.string.chat_copy_whole_reply)
    val input = vm.draft(state.draftScope, displaySessionId)
    var dismissedReplay by remember(state.replayNotice, state.historySource) { mutableStateOf(false) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner, vm) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) vm.onForeground()
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(profileId, saved.profiles, state.activeProfileId) { vm.initialize(profileId) }
    val agent = saved.profiles.find { it.id == state.activeProfileId }
    val sessionBusy = state.isChangingSession || state.isLoadingHistory || state.connectionStatus == AcpConnectionStatus.CONNECTING
    val turnBusy = state.turnState == AcpTurnState.STREAMING || state.turnState == AcpTurnState.CANCELLING
    val configBusy = state.updatingConfigIds.isNotEmpty()
    val canCreate = state.connectionStatus == AcpConnectionStatus.CONNECTED && !sessionBusy && !configBusy && !state.isReconnecting
    val canConfigure = canCreate && state.sessionId != null && !turnBusy
    val canDraft = state.draftScope != null && displaySessionId != null && !sessionBusy
    val canSend = canCreate && canDraft && state.sessionId != null
    LaunchedEffect(canConfigure) { if (!canConfigure) showConfig = false }
    val status = when {
        state.isReconnecting -> stringResource(R.string.acp_reconnecting, state.reconnectAttempt.coerceAtLeast(1), state.reconnectMaxAttempts.coerceAtLeast(1))
        state.isLoadingHistory -> stringResource(R.string.acp_loading_history)
        state.connectionStatus == AcpConnectionStatus.CONNECTING -> stringResource(R.string.acp_connecting)
        state.isChangingSession -> stringResource(R.string.acp_preparing_session)
        else -> stringResource(when (state.connectionStatus) {
            AcpConnectionStatus.CONNECTED -> R.string.acp_connected
            AcpConnectionStatus.CONNECTING -> R.string.acp_connecting
            AcpConnectionStatus.DISCONNECTED -> R.string.acp_disconnected
            AcpConnectionStatus.FAILED -> R.string.acp_failed
        })
    }
    val manage = { showSessions = false; onManage() }
    val select: (String) -> Unit = { vm.select(it); showSessions = false }
    val open: (String) -> Unit = { vm.openSession(it); showSessions = false }
    Scaffold(topBar = {
        TopAppBar(title = {
            Column(
                modifier = if (modeSwitch != null) {
                    Modifier.clickable { showModesGuide = true }
                } else {
                    Modifier
                }
            ) {
                Text(agent?.name ?: stringResource(R.string.acp_chat), maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(status, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }, navigationIcon = { IconButton(onClick = onBack) { Icon(Icons.AutoMirrored.Outlined.ArrowBack, stringResource(R.string.acp_close)) } },
            actions = {
                if (!expanded) IconButton(onClick = { showSessions = true }) { Icon(Icons.Outlined.Menu, stringResource(R.string.acp_sessions)) }
                Box {
                    IconButton(onClick = { showActions = true }) { Icon(Icons.Outlined.MoreVert, stringResource(R.string.acp_more_actions)) }
                    DropdownMenu(expanded = showActions, onDismissRequest = { showActions = false }) {
                        DropdownMenuItem(
                            text = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(stringResource(R.string.chat_modes_guide_menu))
                                    Text(
                                        text = stringResource(R.string.chat_mode_acp_title),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        modifier = Modifier.padding(start = 8.dp)
                                    )
                                }
                            },
                            leadingIcon = { Icon(Icons.Outlined.SwapHoriz, null) },
                            onClick = { showActions = false; showModesGuide = true }
                        )
                        DropdownMenuItem(text = { Text(stringResource(R.string.acp_new_session)) }, enabled = canCreate,
                            leadingIcon = { Icon(Icons.Outlined.Add, null) }, onClick = { showActions = false; vm.newSession() })
                        DropdownMenuItem(text = { Text(stringResource(R.string.acp_config)) }, enabled = canConfigure,
                            leadingIcon = { Icon(Icons.Outlined.Tune, null) }, onClick = { showActions = false; showConfig = true })
                        DropdownMenuItem(
                            text = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Text(stringResource(R.string.chat_turn_navigator_title))
                                    if (turnAnchors.isNotEmpty()) {
                                        Text(
                                            text = stringResource(R.string.chat_turn_count, turnAnchors.size),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.padding(start = 8.dp)
                                        )
                                    }
                                }
                            },
                            enabled = turnAnchors.isNotEmpty(),
                            leadingIcon = { Icon(Icons.Outlined.FormatListBulleted, null) },
                            onClick = { showActions = false; showTurnNavigator = true }
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.chat_export_current)) },
                            enabled = messages.any { it.text.isNotBlank() },
                            leadingIcon = { Icon(Icons.Outlined.IosShare, null) },
                            onClick = { showActions = false; showExport = true }
                        )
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
                    val showErrorCard = failed || state.errorMessage != null
                    val errorShowsNewSession = showErrorCard && canCreate && state.sessionId == null
                    if (showErrorCard) {
                        Surface(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 4.dp), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer) {
                            Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                            Text(stringResource(
                                if (authenticationRequired && state.errorKind != AcpErrorKind.ACCESS_DENIED) R.string.acp_authentication_required
                                else state.errorKind.toStringRes()
                            ), style = MaterialTheme.typography.bodyMedium)
                            FlowRow {
                                if (state.activeProfileId != null && state.connectionStatus != AcpConnectionStatus.CONNECTED) TextButton(onClick = vm::reconnect, enabled = !sessionBusy) { Text(stringResource(R.string.acp_reconnect)) }
                                if (errorShowsNewSession) TextButton(onClick = vm::newSession) { Text(stringResource(R.string.acp_new_session)) }
                                TextButton(onClick = vm::clearError) { Text(stringResource(R.string.acp_close)) }
                            }
                        }
                        }
                    }
                    if (sessionBusy || state.isReconnecting) LinearProgressIndicator(Modifier.fillMaxWidth())
                    if (state.historySource == AcpHistorySource.OFFLINE_CACHE && state.messages.isNotEmpty() && !dismissedReplay) Row(Modifier.padding(8.dp)) {
                        Text(stringResource(R.string.acp_offline_cache_notice), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { dismissedReplay = true }) { Text(stringResource(R.string.acp_close)) }
                    } else if (state.historySource == AcpHistorySource.RESUMED_WITH_LOCAL_CACHE && state.replayNotice != null && !dismissedReplay) Row(Modifier.padding(8.dp)) {
                        Text(stringResource(R.string.acp_resumed_local_cache_notice), Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = { dismissedReplay = true }) { Text(stringResource(R.string.acp_close)) }
                    } else if (state.replayNotice != null && !dismissedReplay) Row(Modifier.padding(8.dp)) {
                        Text(stringResource(if (state.replayNotice == "Session cannot be restored") R.string.acp_no_restore else R.string.acp_replay_notice), Modifier.weight(1f))
                        TextButton(onClick = { dismissedReplay = true }) { Text(stringResource(R.string.acp_close)) }
                    }
                    val trackReader = remember(listState, state.activeProfileId, displaySessionId) { object : NestedScrollConnection {
                        override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                            if (source == NestedScrollSource.UserInput && available.y > 0 && listState.canScrollBackward) followTail = false
                            return Offset.Zero
                        }
                        override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                            if (consumed.y < 0 && !listState.canScrollForward) followTail = true
                            return Offset.Zero
                        }
                    } }
                    LaunchedEffect(listState, followTail, displaySessionId) {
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
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        LazyColumn(Modifier.fillMaxSize().nestedScroll(trackReader).testTag("acp-transcript"), state = listState, contentPadding = PaddingValues(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)) {
                            if (messages.isEmpty()) item {
                                if (canCreate && state.sessionId == null && !errorShowsNewSession)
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
                                            modifier = Modifier
                                                .widthIn(max = 320.dp)
                                                .combinedClickable(
                                                    onClick = {},
                                                    onLongClick = {
                                                        clipboard.setText(AnnotatedString(message.text))
                                                        Toast.makeText(context, copiedLabel, Toast.LENGTH_SHORT).show()
                                                    }
                                                )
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
                                        if (!live && message.text.isNotBlank()) {
                                            IconButton(
                                                onClick = {
                                                    clipboard.setText(AnnotatedString(message.text))
                                                    Toast.makeText(context, copiedWholeLabel, Toast.LENGTH_SHORT).show()
                                                },
                                                modifier = Modifier.size(28.dp)
                                            ) {
                                                Icon(
                                                    Icons.Outlined.ContentCopy,
                                                    contentDescription = copyWholeLabel,
                                                    tint = palette.muted.copy(alpha = 0.55f),
                                                    modifier = Modifier.size(14.dp)
                                                )
                                            }
                                        }
                                    }
                                }
                            }
                        }
                        androidx.compose.animation.AnimatedVisibility(
                            visible = !followTail && messages.isNotEmpty() && listState.canScrollForward,
                            enter = fadeIn(),
                            exit = fadeOut(),
                            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 8.dp)
                        ) {
                            Surface(
                                color = palette.glassStrong,
                                shape = RoundedCornerShape(18.dp),
                                border = BorderStroke(1.dp, palette.glassBorder),
                                modifier = Modifier.clickable {
                                    followTail = true
                                    uiScope.launch {
                                        if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex)
                                    }
                                }
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Icon(Icons.Outlined.ArrowDownward, null, tint = palette.accent, modifier = Modifier.size(15.dp))
                                    Text(
                                        stringResource(R.string.acp_back_to_bottom),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.accent,
                                        modifier = Modifier.padding(start = 4.dp)
                                    )
                                }
                            }
                        }
                    }
                    if (state.pendingPermissions.isNotEmpty()) Text(stringResource(R.string.acp_waiting_permission), Modifier.padding(horizontal = 16.dp))
                    if (state.turnState == AcpTurnState.CANCELLING) Text(stringResource(R.string.acp_cancelling), Modifier.padding(horizontal = 16.dp))
                    CompanionComposer(input, { vm.setDraft(state.draftScope, displaySessionId, it) }, emptyList(), {}, emptyList(),
                        turnBusy, palette,
                        onSend = { vm.send(state.draftScope, state.sessionId, input) }, onStop = vm::stop,
                        placeholder = stringResource(if (canSend) R.string.acp_input else R.string.acp_wait_for_session),
                        enabled = canSend, inputEnabled = canDraft)
                }
            }
        }
    }
    if (showTurnNavigator) {
        val currentTurn = activeTurnNumber(turnAnchors, listState.firstVisibleItemIndex)
        ChatTurnNavigatorSheet(
            anchors = turnAnchors,
            activeTurn = currentTurn,
            onDismiss = { showTurnNavigator = false },
            onSelect = { index ->
                followTail = false
                uiScope.launch {
                    if (index in messages.indices) {
                        if (kotlin.math.abs(index - listState.firstVisibleItemIndex) > 12) listState.scrollToItem(index)
                        else listState.animateScrollToItem(index)
                    }
                }
            },
            onJumpTop = {
                followTail = false
                uiScope.launch { if (messages.isNotEmpty()) listState.scrollToItem(0) }
            },
            onJumpBottom = {
                followTail = true
                uiScope.launch { if (messages.isNotEmpty()) listState.animateScrollToItem(messages.lastIndex) }
            }
        )
    }
    if (showExport) {
        AcpConversationExportDialog(
            title = state.sessionTitle.orEmpty(),
            agentName = agent?.name ?: stringResource(R.string.acp_chat),
            messages = messages,
            onDismiss = { showExport = false }
        )
    }
    if (showModesGuide) {
        com.mozhi.reader.feature.companion.ChatModeSwitcherSheet(
            config = modeSwitch ?: com.mozhi.reader.feature.companion.ChatModeSwitchConfig(
                current = com.mozhi.reader.feature.companion.ChatModeKind.ACP_FREE
            ),
            onDismiss = { showModesGuide = false }
        )
    }
    if (showSessions) AcpSessionSheet(saved, state, { showSessions = false }, select, open, vm::newSession, vm::refresh, manage)
    if (showConfig && canConfigure) AcpConfigSheet(
        state = state,
        onDismiss = { showConfig = false },
        onSelect = vm::update,
        contextToggles = AcpFreeChatContextToggles(
            injectPresets = saved.freeChatInjectPresets,
            injectMask = saved.freeChatInjectMask,
            onPresetsChange = vm::setFreeChatInjectPresets,
            onMaskChange = vm::setFreeChatInjectMask
        )
    )
    val request = state.pendingPermissions.firstOrNull()
    AcpPermissionDialog(request, agent?.name ?: stringResource(R.string.acp_chat)) { outcome ->
        request?.let { vm.respond(it, outcome) }
    }
}
