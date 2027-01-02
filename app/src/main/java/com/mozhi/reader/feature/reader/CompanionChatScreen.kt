package com.mozhi.reader.feature.reader

import com.mozhi.reader.R
import androidx.compose.ui.res.stringResource
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import com.mozhi.reader.feature.acp.AcpPermissionDialog
import com.mozhi.reader.feature.acp.AcpConfigOptionsSheet
import com.mozhi.reader.feature.acp.selectedSummary
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil3.compose.AsyncImage
import com.mozhi.reader.core.database.entity.MessageEntity
import com.mozhi.reader.ui.components.MoReadBackdrop
import com.mozhi.reader.ui.components.MoReadBoundedContent
import com.mozhi.reader.ui.components.rememberChatFontFamily
import com.mozhi.reader.ui.components.safeTopInset
import com.mozhi.reader.ui.components.safeTopPadding
import androidx.compose.ui.graphics.Brush
import java.io.File
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * 独立全屏伴读聊天页（路由 companion-chat/{bookId}）：顶栏角色切换 + 会话管理，
 * 消息区复用弹层时代的 timeline 组件，输入区支持图片/文本文件附件。
 */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun CompanionChatScreen(
    bookId: Long,
    onBack: () -> Unit,
    onLocateInBook: (
        chapterIndex: Int,
        startCharOffset: Int,
        endCharOffset: Int,
        sourceAnchorJson: String
    ) -> Unit = { _, _, _, _ -> },
    companionViewModel: ReaderCompanionViewModel = hiltViewModel(),
    mediaViewModel: ReaderSelectionMediaViewModel = hiltViewModel(),
    onManageServices: (() -> Unit)? = null,
    modeSwitch: com.mozhi.reader.feature.companion.ChatModeSwitchConfig? = null
) {
    CompanionChatPane(
        bookId = bookId,
        onClose = onBack,
        companionViewModel = companionViewModel,
        mediaViewModel = mediaViewModel,
        onLocateInBook = onLocateInBook,
        embedded = false,
        onManageServices = onManageServices,
        modeSwitch = modeSwitch
    )
}

/** Reuses the reader-owned VMs; embedding must never create a second chat session. */
@OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)
@Composable
fun CompanionChatPane(
    bookId: Long,
    onClose: () -> Unit,
    companionViewModel: ReaderCompanionViewModel,
    mediaViewModel: ReaderSelectionMediaViewModel,
    onLocateInBook: (Int, Int, Int, String) -> Unit = { _, _, _, _ -> },
    embedded: Boolean = true,
    onManageServices: (() -> Unit)? = null,
    modeSwitch: com.mozhi.reader.feature.companion.ChatModeSwitchConfig? = null
) {
    val onBack = onClose
    val state by companionViewModel.uiState.collectAsStateWithLifecycle()
    val engine by companionViewModel.bookEngine.collectAsStateWithLifecycle()
    val remoteConfig by companionViewModel.bookAcpConfig.collectAsStateWithLifecycle()
    val bookConfig = remoteConfig?.takeIf { it.bookId == bookId && it.route == engine.configRoute }
    var showRemoteConfig by remember(bookId, engine.configRoute) { mutableStateOf(false) }
    if (showRemoteConfig && engine.configRoute != null) {
        val isBookOnly = bookConfig?.bookOnly ?: engine.hasBookOnlyConfig
        AcpConfigOptionsSheet(
            title = stringResource(R.string.acp_companion_remote_config),
            options = bookConfig?.options.orEmpty(),
            canChange = !state.isStreaming && !state.preparingMessage,
            loading = bookConfig?.loading ?: true,
            updating = !bookConfig?.updatingOptionIds.isNullOrEmpty(),
            errorText = bookConfig?.errorRes?.let { stringResource(it) },
            onDismiss = { showRemoteConfig = false },
            onSelect = companionViewModel::updateBookAcpConfig,
            onReset = companionViewModel::resetBookAcpConfig,
            scopeToggle = isBookOnly to companionViewModel::setBookAcpConfigOnly,
            hintText = stringResource(if (isBookOnly) R.string.acp_book_config_only_hint else R.string.acp_book_config_sync_hint),
            resetLabel = stringResource(if (isBookOnly) R.string.acp_reset_book_only_config else R.string.acp_reset_profile_config)
        )
    }
    val lookup by companionViewModel.bookLookupStatus.collectAsStateWithLifecycle()
    val pendingAcpPermission by companionViewModel.acpReaderPermission.collectAsStateWithLifecycle()
    val currentPermission = pendingAcpPermission?.takeIf { it.conversationId == state.conversationId }
    AcpPermissionDialog(currentPermission?.request, currentPermission?.agentName.orEmpty()) { outcome ->
        currentPermission?.let { companionViewModel.respondAcpReaderPermission(it, outcome) }
    }
    val acpSelected = engine.profileId != null
    val chatContext by companionViewModel.chatContext.collectAsStateWithLifecycle()
    LaunchedEffect(bookId) { companionViewModel.bind(bookId) }

    val palette = companionChatPalette()
    val persona = state.activePersona
    val sceneQuote = chatContext.sceneQuote

    val input = state.composerDraft
    val pendingAttachments = state.pendingAttachments
    val attachmentOwner = "$bookId:${persona?.id}:${state.conversationId}"
    var pickerOwner by rememberSaveable { mutableStateOf<String?>(null) }
    fun addPicked(files: List<PendingAttachment>) {
        if (pickerOwner == attachmentOwner) {
            companionViewModel.editAttachments(bookId, persona?.id, state.conversationId) { it + files }
        }
        pickerOwner = null
    }
    var personaMenuExpanded by remember { mutableStateOf(false) }
    var showConversations by remember { mutableStateOf(false) }
    var showTurnNavigator by remember { mutableStateOf(false) }
    var showCurrentExport by remember { mutableStateOf(false) }
    var renamingConversationId by remember { mutableStateOf<Long?>(null) }
    var conversationTitle by remember { mutableStateOf("") }
    var deletingConversationId by remember { mutableStateOf<Long?>(null) }
    var deletingConversationTitle by remember { mutableStateOf("") }
    var editingMessage by remember { mutableStateOf<MessageEntity?>(null) }
    var editText by remember { mutableStateOf("") }
    var showImageStudio by remember { mutableStateOf(false) }
    var previewImagePath by remember { mutableStateOf<String?>(null) }

    val context = LocalContext.current
    val clipboard = androidx.compose.ui.platform.LocalClipboardManager.current
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    val genUiSettings by companionViewModel.genUiSettings.collectAsStateWithLifecycle()
    LaunchedEffect(palette.isDark) { companionViewModel.setGenUiDarkPaper(palette.isDark) }
    var pendingGenUiUrl by remember { mutableStateOf<com.mozhi.reader.ai.genui.GenUiCommand.OpenUrl?>(null) }
    // 「发消息」要和输入框发送走同一条路（锚定滚动）；列表状态在下面才建好，这里先占位。
    val genUiSendRef = remember { arrayOfNulls<(String) -> Unit>(1) }

    LaunchedEffect(companionViewModel) {
        companionViewModel.events.collect { event ->
            when (event) {
                is CompanionChatEvent.LocateInBook -> onLocateInBook(
                    event.chapterIndex,
                    event.startCharOffset,
                    event.endCharOffset,
                    event.sourceAnchorJson
                )
                // 定位失败要说出来：静默无反应会让人以为是点击没生效，反复戳。
                is CompanionChatEvent.Message ->
                    Toast.makeText(context, event.text, Toast.LENGTH_SHORT).show()
                // 互动界面的动作：先过白名单与参数校验，再在这里执行
                is CompanionChatEvent.GenUi -> when (val command = com.mozhi.reader.ai.genui.GenUiActions.validate(event.action)) {
                    is com.mozhi.reader.ai.genui.GenUiCommand.Send ->
                        if (companionViewModel.uiState.value.isStreaming) {
                            Toast.makeText(context, context.getString(R.string.genui_send_busy), Toast.LENGTH_SHORT).show()
                        } else {
                            genUiSendRef[0]?.invoke(command.text)
                        }
                    is com.mozhi.reader.ai.genui.GenUiCommand.Copy -> {
                        clipboard.setText(androidx.compose.ui.text.AnnotatedString(command.text))
                        Toast.makeText(context, context.getString(R.string.genui_copied), Toast.LENGTH_SHORT).show()
                    }
                    is com.mozhi.reader.ai.genui.GenUiCommand.Jump -> {
                        val located = companionViewModel.verifyGenUiQuote(command.chapterNumber, command.quote)
                        if (located != null) {
                            companionViewModel.locate(located)
                        } else {
                            Toast.makeText(context, context.getString(R.string.genui_quote_missing), Toast.LENGTH_SHORT).show()
                        }
                    }
                    is com.mozhi.reader.ai.genui.GenUiCommand.Speak ->
                        companionViewModel.speak(command.text, mediaViewModel::playCachedSpeech)
                    is com.mozhi.reader.ai.genui.GenUiCommand.OpenUrl -> pendingGenUiUrl = command
                    null -> Unit
                }
            }
        }
    }
    pendingGenUiUrl?.let { command ->
        AlertDialog(
            onDismissRequest = { pendingGenUiUrl = null },
            title = { Text(androidx.compose.ui.res.stringResource(R.string.genui_open_url_title)) },
            text = { Text(androidx.compose.ui.res.stringResource(R.string.genui_open_url_body, command.host, command.url)) },
            confirmButton = {
                TextButton(onClick = {
                    pendingGenUiUrl = null
                    runCatching { uriHandler.openUri(command.url) }
                }) { Text(androidx.compose.ui.res.stringResource(R.string.genui_open_url_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingGenUiUrl = null }) {
                    Text(androidx.compose.ui.res.stringResource(R.string.genui_open_url_cancel))
                }
            }
        )
    }
    val genUiController = remember(companionViewModel, genUiSettings) {
        CompanionGenUiController(
            session = companionViewModel.genUi,
            settings = genUiSettings,
            verifyQuote = companionViewModel::verifyGenUiQuote,
            onLocate = companionViewModel::locate
        )
    }

    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(maxItems = 4)
    ) { uris ->
        addPicked(uris.map { uri -> PendingAttachment(uri = uri, isImage = true, name = "图片") })
    }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null && pickerOwner == attachmentOwner) {
            val name = runCatching { context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0 && cursor.moveToFirst()) cursor.getString(index) else null
            } }.getOrNull() ?: "文件"
            addPicked(listOf(PendingAttachment(uri = uri, isImage = false, name = name)))
        } else pickerOwner = null
    }

    val timeline = remember(state.messages) { buildCompanionTimeline(state.messages) }
    val webSources = remember(state.messages) { com.mozhi.reader.ai.companion.companionWebSources(state.messages) }
    val lastAssistantMessageId = remember(timeline) {
        timeline.filterIsInstance<CompanionTimelineItem.Bubble>()
            .lastOrNull { it.message.role == "assistant" }
            ?.message?.id
    }
    val liveExecutionSteps = remember(timeline, state.executionSteps) {
        val historicalCallIds = timeline.filterIsInstance<CompanionTimelineItem.Process>()
            .flatMap { it.steps }
            .mapTo(hashSetOf()) { it.callId }
        state.executionSteps.filterNot { it.callId in historicalCallIds }
    }
    val entries = remember(
        timeline,
        liveExecutionSteps,
        state.streamingText,
        state.streamingReasoning,
        state.isStreaming,
        state.toolStatus,
        state.error,
        state.embeddingProgress,
        state.conversationId,
        state.isLoadingMessages,
        state.multiBubbleEnabled,
        state.liveEntryId,
        lastAssistantMessageId,
        persona?.name,
        persona?.greeting,
        sceneQuote
    ) {
        if (state.isLoadingMessages) emptyList() else buildCompanionChatEntries(
            timeline = timeline,
            liveSteps = liveExecutionSteps,
            liveReasoning = state.streamingReasoning,
            streamingText = state.streamingText,
            isStreaming = state.isStreaming,
            toolStatus = state.toolStatus,
            thinkingLabel = "${persona?.name.orEmpty()}正在思考…",
            error = state.error,
            greeting = persona?.greeting?.takeIf { state.conversationId == null },
            embeddingProgress = state.embeddingProgress,
            sceneQuote = sceneQuote,
            multiBubble = state.multiBubbleEnabled,
            lastAssistantMessageId = lastAssistantMessageId,
            liveEntryId = state.liveEntryId
        )
    }
    val turnAnchors = remember(entries) { extractCompanionTurnAnchors(entries) }
    val scrollState = rememberCompanionChatScrollState(
        sessionKey = "$bookId:${persona?.id}:${state.conversationId}",
        entries = entries,
        isLoadingMessages = state.isLoadingMessages
    )
    val messageListState = scrollState.listState
    val followScope = rememberCoroutineScope()
    val activeConversation = state.conversations.firstOrNull { it.id == state.conversationId }
    val canExportCurrent = activeConversation != null && state.messages.any { it.role == "user" || it.role == "assistant" }
    val isAtBottom by remember(messageListState) {
        derivedStateOf { messageListState.isAtLatest() }
    }

    val density = LocalDensity.current
    val returnButtonShowPx = with(density) { 200.dp.roundToPx() }
    val returnButtonHidePx = with(density) { 48.dp.roundToPx() }
    var showReturnToBottom by remember(state.conversationId) { mutableStateOf(false) }
    LaunchedEffect(messageListState, state.conversationId, returnButtonShowPx, returnButtonHidePx) {
        snapshotFlow { messageListState.distanceFromLatest() }
            .distinctUntilChanged()
            .collect { distance ->
                showReturnToBottom = if (showReturnToBottom) {
                    distance > returnButtonHidePx
                } else {
                    distance > returnButtonShowPx
                }
            }
    }

    fun send() {
        val clean = input.trim()
        if ((clean.isEmpty() && pendingAttachments.isEmpty()) || state.isStreaming || state.isLoadingMessages ||
            state.stoppedReply != null || !engine.ready || engine.changing || !engine.available) return
        scrollState.requestFollowLatest()
        companionViewModel.sendComposer(bookId, persona?.id, state.conversationId, sceneQuote)
    }
    androidx.compose.runtime.SideEffect {
        genUiSendRef[0] = { text ->
            scrollState.requestFollowLatest()
            companionViewModel.send(text, sceneQuote)
        }
    }

    val chatFont = rememberChatFontFamily(state.appearance.fontId, state.fontLibrary)

    var confirmPlotSummary by remember(bookId, persona?.id, state.conversationId) { mutableStateOf(false) }
    val composerActions = companionComposerActions(
        isStreaming = state.isStreaming,
        spoilerProtectionEnabled = state.spoilerProtectionEnabled,
        multiBubbleEnabled = state.multiBubbleEnabled,
        limitToReadProgress = acpSelected,
        onPickImage = {
            pickerOwner = attachmentOwner
            imagePicker.launch(
                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
            )
        },
        onPickTextFile = { pickerOwner = attachmentOwner; filePicker.launch(arrayOf("text/*")) },
        onGeneratePlotSummary = { confirmPlotSummary = true },
        onGenerateIllustration = {
            showImageStudio = true
        },
        onToggleSpoilerProtection = {
            companionViewModel.setSpoilerProtectionEnabled(!state.spoilerProtectionEnabled)
        },
        onToggleMultiBubble = {
            companionViewModel.setMultiBubbleEnabled(!state.multiBubbleEnabled)
        }
    )

    if (confirmPlotSummary) AlertDialog(
        onDismissRequest = { confirmPlotSummary = false },
        title = { Text(stringResource(R.string.plot_summary_confirm_title)) },
        text = { Text(stringResource(R.string.plot_summary_confirm_body)) },
        confirmButton = { TextButton(enabled = !state.isStreaming && !state.isLoadingMessages && state.stoppedReply == null,
            onClick = {
                confirmPlotSummary = false
                scrollState.requestFollowLatest()
                companionViewModel.generatePlotSummary(sceneQuote)
            }) { Text(stringResource(R.string.plot_summary_confirm_action)) } },
        dismissButton = { TextButton(onClick = { confirmPlotSummary = false }) { Text(stringResource(android.R.string.cancel)) } }
    )

    if (state.isSavingStoppedReply) AlertDialog(
        onDismissRequest = {}, title = { Text("正在保存停止的回复") },
        text = { CircularProgressIndicator() }, confirmButton = {}
    )
    state.stoppedReply?.takeIf { !state.isSavingStoppedReply && state.error != null }?.let { draft ->
        AlertDialog(
            onDismissRequest = {},
            title = { Text("回复尚未保存") },
            text = { Text(state.error.orEmpty() + "\n\n" +
                (draft.text.ifBlank { draft.reasoning }).take(600)) },
            confirmButton = { TextButton(onClick = companionViewModel::retryStoppedReply) { Text("重试保存") } },
            dismissButton = { TextButton(onClick = companionViewModel::discardStoppedReply) { Text("舍弃残段") } }
        )
    }

    CompanionWorkspace(state.conversations, state.conversationId, "阅读伴读", !state.isStreaming,
        onBack, companionViewModel::newConversation, companionViewModel::selectConversation,
        onManage = { showConversations = true }, embedded = embedded) {
    MoReadBackdrop {
        // 角色自定义的聊天背景：铺在最底，上面压一层主题底色做蒙版，
        // 蒙版强度由用户拉——图看得见和字看得清之间的取舍只有他自己知道。
        state.backgroundImagePath?.let { path ->
            AsyncImage(
                model = java.io.File(path),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize()
            )
            Box(
                Modifier
                    .fillMaxSize()
                    .background(palette.background.copy(alpha = state.appearance.backgroundDim))
            )
        }
        MoReadBoundedContent(maxWidth = if (LocalCompanionSidebarVisible.current) 880.dp else 720.dp) {
        // 没有顶栏：返回、角色、会话按钮是浮在对话上方的玻璃小件，消息从它们底下滚过，
        // 顶部一层渐隐的纸色让穿过的文字淡出，而不是被一条硬边截断。
        // 顶部留白取「忽略可见性」的稳定安全区：从沉浸阅读推进来时状态栏晚一拍恢复，不能让列表跟着跳。
        val headerInset = safeTopInset() + CHAT_FLOATING_HEADER_HEIGHT
        Column(
            modifier = Modifier
                .fillMaxSize()
                .imePadding()
        ) {
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
            ) {
                androidx.compose.runtime.CompositionLocalProvider(
                    LocalCompanionWebSources provides webSources,
                    LocalCompanionGenUi provides genUiController
                ) {
                CompanionChatMessageList(
                    entries = entries,
                    scrollState = scrollState,
                    topInset = headerInset,
                    modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp)
                ) { entry ->
                            when (entry) {
                                is ChatEntry.Scene -> ChatSceneDivider(entry.text, palette)
                                is ChatEntry.Embedding -> EmbeddingProgressCapsule(
                                    progress = entry.progress,
                                    palette = palette,
                                    onRetry = companionViewModel::retryEmbedding
                                )
                                is ChatEntry.Process -> CompanionProcessCard(
                                    steps = entry.steps,
                                    reasoning = entry.reasoning,
                                    palette = palette,
                                    isLive = entry.isLive,
                                    stateKey = entry.key,
                                    onUserToggle = scrollState::pauseFollowing
                                )
                                is ChatEntry.Bubble -> CompanionChatBubble(
                                    entry = entry,
                                    palette = palette,
                                    personaName = persona?.name.orEmpty(),
                                    personaAvatarPath = persona?.avatarPath,
                                    appearance = state.appearance,
                                    fontFamily = chatFont,
                                    locatedCitations = entry.message
                                        ?.let { state.locatedCitations[it.id] }
                                        .orEmpty(),
                                    onLocateCitation = companionViewModel::locate,
                                    onEdit = {
                                        entry.message?.let { message ->
                                            editingMessage = message
                                            editText = message.content
                                        }
                                    },
                                    onDelete = {
                                        entry.message?.let { companionViewModel.deleteMessage(it.id) }
                                    },
                                    onReroll = {
                                        entry.message?.let {
                                            scrollState.requestFollowLatest()
                                            companionViewModel.reroll(it.id, sceneQuote)
                                        }
                                    },
                                    onBranch = {
                                        entry.message?.let { companionViewModel.branchFrom(it.id) }
                                    },
                                    onSpeak = { text ->
                                        companionViewModel.speak(text, mediaViewModel::playCachedSpeech)
                                    },
                                    voiceClip = state.voiceClips[entry.key],
                                    onPrepareVoice = {
                                        companionViewModel.prepareVoiceClip(entry.key, entry.part.text)
                                    },
                                    onRegenerateVoice = {
                                        companionViewModel.regenerateVoiceClip(entry.key, entry.part.text)
                                    },
                                    onPlayVoice = mediaViewModel::playCachedSpeech
                                )
                                is ChatEntry.Chart -> CompanionChartCard(entry.spec, palette)
                                is ChatEntry.Document -> CompanionDocumentCard(entry.spec, palette)
                                is ChatEntry.Media -> CompanionMediaBubble(
                                    result = entry.result,
                                    palette = palette,
                                    onOpenImage = { path, _ -> previewImagePath = path },
                                    onPlayAudio = mediaViewModel::playCachedSpeech
                                )
                                is ChatEntry.Status -> Text(
                                    text = entry.text,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = palette.muted,
                                    modifier = Modifier.padding(
                                        start = 4.dp,
                                        top = 2.dp,
                                        bottom = 2.dp
                                    )
                                )
                                is ChatEntry.ErrorLine -> Row(
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = entry.text,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.error,
                                        modifier = Modifier.weight(1f)
                                    )
                                    TextButton(
                                        onClick = {
                                            scrollState.requestFollowLatest()
                                            companionViewModel.retry(sceneQuote)
                                        }
                                    ) { Text("重试") }
                                }
                    }
                }
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .background(
                            Brush.verticalGradient(
                                0f to palette.background.copy(alpha = 0.96f),
                                0.62f to palette.background.copy(alpha = 0.82f),
                                1f to palette.background.copy(alpha = 0f)
                            )
                        )
                        .safeTopPadding()
                ) {
                CompanionChatHeader(
                    embedded = embedded,
                    persona = persona,
                    personas = state.personas,
                    bookTitle = chatContext.bookTitle,
                    personaMenuExpanded = personaMenuExpanded,
                    isStreaming = state.isStreaming,
                    isSavingMessage = state.preparingMessage,
                    palette = palette,
                    onBack = onBack,
                    onOpenPersonaMenu = { personaMenuExpanded = true },
                    onDismissPersonaMenu = { personaMenuExpanded = false },
                    onSelectPersona = { personaId ->
                        personaMenuExpanded = false
                        companionViewModel.selectPersona(personaId)
                    },
                    onNewConversation = companionViewModel::newConversation,
                    onShowConversations = { showConversations = true },
                    engineAction = {
                        if (engine.profiles.isNotEmpty() || acpSelected || engine.apiModels.isNotEmpty() || engine.apiModelId != null || onManageServices != null) {
                            CompanionBookEngineSelector(
                                engine = engine, spoilerProtection = state.spoilerProtectionEnabled,
                                enabled = !state.isStreaming && !state.preparingMessage && state.stoppedReply == null,
                                palette = palette,
                                onSelect = { companionViewModel.selectBookEngine(it) },
                                onSelectApi = { companionViewModel.selectBookEngine(null, it) },
                                onManageServices = onManageServices,
                                lookupSupported = lookup?.takeIf { it.bookId == engine.book && it.route == engine.lookupRoute }?.available,
                                onLookup = companionViewModel::setBookLookup,
                                remoteConfigSummary = bookConfig?.options?.selectedSummary()?.takeIf(String::isNotBlank) ?: engine.savedConfigSummary,
                                onOpenConfig = {
                                    showRemoteConfig = true
                                    companionViewModel.openBookAcpConfig()
                                }
                            )
                        }
                    },
                    turnCount = turnAnchors.size,
                    canExportConversation = canExportCurrent,
                    onOpenTurnNavigator = { showTurnNavigator = true },
                    onExportConversation = { showCurrentExport = true },
                    modeSwitch = modeSwitch
                )
                }

                androidx.compose.animation.AnimatedVisibility(
                    visible = scrollState.initiallyPositioned && showReturnToBottom && entries.isNotEmpty() && !state.isLoadingMessages,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 8.dp)
                ) {
                    Surface(
                        color = palette.glassStrong,
                        shape = RoundedCornerShape(18.dp),
                        border = BorderStroke(1.dp, palette.glassBorder),
                        modifier = Modifier.clickable(enabled = !scrollState.returningToLatest) {
                            followScope.launch { scrollState.returnToLatest() }
                        }
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(
                                Icons.Outlined.ArrowDownward,
                                contentDescription = null,
                                tint = palette.accent,
                                modifier = Modifier.size(15.dp)
                            )
                            Text(
                                "回到底部",
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.accent,
                                modifier = Modifier.padding(start = 4.dp)
                            )
                        }
                    }
                }

                // AI 建议回复：输入框上方横排悬浮胶囊，可左右滑动，点按即替用户发送。
                androidx.compose.animation.AnimatedVisibility(
                    visible = state.suggestions.isNotEmpty() &&
                        !state.isStreaming &&
                        isAtBottom,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 4.dp)
                ) {
                    SuggestionStrip(
                        suggestions = state.suggestions,
                        palette = palette,
                        onPick = { text ->
                            scrollState.requestFollowLatest()
                            companionViewModel.send(text, sceneQuote)
                        },
                        onDismiss = companionViewModel::dismissSuggestions
                    )
                }
            }

            if (state.preparingMessage) {
                Text(stringResource(R.string.chat_saving_message),
                    style = MaterialTheme.typography.labelSmall, color = palette.muted,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp))
            } else if (!state.isLoadingMessages && !state.isStreaming && state.stoppedReply == null &&
                state.error == null && isAtBottom) {
                val waiting = state.messages.unansweredUserMessageId(state.conversationId)
                if (waiting != null) TextButton(onClick = {
                    scrollState.requestFollowLatest()
                    companionViewModel.resumeSavedMessage(waiting, sceneQuote)
                }) { Text(stringResource(R.string.chat_resume_saved)) }
            }
            val composerIssue = when {
                engine.ready && engine.apiModelId != null && !engine.available -> R.string.acp_book_api_unavailable
                acpSelected && engine.ready && engine.configRoute == null -> R.string.acp_book_profile_unavailable
                else -> null
            }
            if (composerIssue != null) {
                Text(stringResource(composerIssue), style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(horizontal = 16.dp))
            }
            CompanionComposer(
                input = input,
                onInputChange = { companionViewModel.updateComposerDraft(bookId, persona?.id, state.conversationId, it) },
                attachments = pendingAttachments,
                onRemoveAttachment = { index ->
                    companionViewModel.editAttachments(bookId, persona?.id, state.conversationId) { files ->
                        files.filterIndexed { i, _ -> i != index }
                    }
                },
                actions = composerActions,
                isStreaming = state.isStreaming,
                palette = palette,
                onSend = { send() },
                onStop = companionViewModel::stop,
                enabled = persona != null && !state.preparingMessage && !state.isLoadingMessages &&
                    state.stoppedReply == null && engine.ready && !engine.changing && engine.available &&
                    (!acpSelected || engine.configRoute != null)
            )
        }
        }
    }
    }

    if (showTurnNavigator) {
        val currentTurn = activeTurnNumber(turnAnchors, messageListState.firstVisibleItemIndex)
        ChatTurnNavigatorSheet(
            anchors = turnAnchors,
            activeTurn = currentTurn,
            onDismiss = { showTurnNavigator = false },
            onSelect = { index -> followScope.launch { scrollState.jumpToIndex(index) } },
            onJumpTop = { followScope.launch { scrollState.jumpToIndex(0) } },
            onJumpBottom = { followScope.launch { scrollState.returnToLatest() } }
        )
    }

    if (showCurrentExport && activeConversation != null) {
        ConversationExportDialog(activeConversation, onDismiss = { showCurrentExport = false })
    }

    if (showConversations) {
        CompanionConversationSheet(
            conversations = state.conversations,
            activeConversationId = state.conversationId,
            isStreaming = state.isStreaming || state.preparingMessage,
            onDismiss = { showConversations = false },
            onNewConversation = {
                companionViewModel.newConversation()
                showConversations = false
            },
            onSelectConversation = { conversationId ->
                companionViewModel.selectConversation(conversationId)
                showConversations = false
            },
            onRenameConversation = { conversation ->
                renamingConversationId = conversation.id
                conversationTitle = conversation.title
            },
            onDeleteConversation = { conversation ->
                deletingConversationId = conversation.id
                deletingConversationTitle = conversation.title
            }
        )
    }

    RenameConversationDialog(
        conversationId = renamingConversationId,
        title = conversationTitle,
        onTitleChange = { conversationTitle = it },
        onDismiss = { renamingConversationId = null },
        onConfirm = { conversationId, title ->
            companionViewModel.renameConversation(conversationId, title)
            renamingConversationId = null
        }
    )

    DeleteConversationDialog(
        conversationId = deletingConversationId,
        title = deletingConversationTitle,
        onDismiss = { deletingConversationId = null },
        onConfirm = { conversationId ->
            companionViewModel.deleteConversation(conversationId)
            deletingConversationId = null
        }
    )

    EditCompanionMessageDialog(
        message = editingMessage,
        text = editText,
        onTextChange = { editText = it },
        onDismiss = { editingMessage = null },
        onConfirm = { message, text ->
            companionViewModel.editMessage(message.id, text, sceneQuote)
            editingMessage = null
        }
    )

    if (showImageStudio || previewImagePath != null) {
        com.mozhi.reader.feature.illustration.ImageStudio(bookId,
            com.mozhi.reader.feature.illustration.StudioEntry(page = com.mozhi.reader.feature.illustration.StudioPage.GENERATE,
                source = sceneQuote.orEmpty(), imagePath = previewImagePath),
            onDismiss = { showImageStudio = false; previewImagePath = null })
    }
}

/** 浮动顶部按钮行的高度（最大 48dp 按钮 + 上下 8dp），列表据此留出顶部空间。 */
private val CHAT_FLOATING_HEADER_HEIGHT = 64.dp

/** A per-book choice in the existing conversation; the configured ACP endpoint receives only
 * the context assembled for this turn. No secondary chat or silent fallback is created. */
@Composable
internal fun CompanionBookEngineSelector(
    engine: ReaderCompanionViewModel.BookEngine,
    spoilerProtection: Boolean,
    enabled: Boolean,
    palette: ReaderPalette,
    onSelect: (String?) -> Unit,
    onSelectApi: (Long) -> Unit,
    onManageServices: (() -> Unit)? = null,
    lookupSupported: Boolean? = null,
    onLookup: (ReaderCompanionViewModel.BookEngine, Boolean) -> Unit,
    remoteConfigSummary: String = "",
    onOpenConfig: () -> Unit = {}
) {
    CompanionEnginePicker(
        profileId = engine.profileId, profiles = engine.profiles, connectionNames = engine.connectionNames, followsGlobal = engine.followsGlobal, routeAvailable = engine.configRoute != null, enabled = enabled && engine.ready && !engine.changing,
        palette = palette, onSelect = onSelect, configSummary = remoteConfigSummary,
        apiModelId = engine.apiModelId, apiModels = engine.apiModels, globalSourceName = engine.globalSourceName,
        onSelectApi = onSelectApi, bookChatOnly = true, onManageServices = onManageServices,
        onOpenConfig = onOpenConfig.takeIf { engine.configRoute != null },
        scopeHint = stringResource(if (spoilerProtection) R.string.acp_book_context_mode else R.string.acp_book_whole_scope),
        lookupStatus = if (engine.lookupAllowed) stringResource(when (lookupSupported) {
            true -> R.string.acp_book_lookup_supported
            false -> R.string.acp_book_lookup_unsupported
            null -> R.string.acp_book_lookup_pending
        }) else null,
        lookupAction = engine.lookupRoute?.let {
            stringResource(if (engine.lookupAllowed) R.string.acp_book_lookup_revoke else R.string.acp_book_lookup_allow)
        },
        onLookup = { onLookup(engine, !engine.lookupAllowed) }
    )
}
