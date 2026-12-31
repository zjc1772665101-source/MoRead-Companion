package com.mozhi.reader.feature.companion

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.outlined.CalendarMonth
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.mozhi.reader.R
import com.mozhi.reader.ai.companion.LibraryBookScope
import com.mozhi.reader.ai.companion.LibraryCitation
import com.mozhi.reader.ai.companion.Footnote
import com.mozhi.reader.ai.companion.FootnoteTarget
import com.mozhi.reader.core.database.entity.chatAppearance
import com.mozhi.reader.core.database.entity.MessageEntity
import com.mozhi.reader.feature.reader.*
import com.mozhi.reader.ui.components.*
import java.io.File
import kotlinx.coroutines.launch

@Composable
internal fun LibraryChatConversation(
    session: LibraryChatSession, catalog: LibraryChatCatalog, messages: LibraryChatMessages,
    engine: LibraryCompanionViewModel.LibraryEngine, remoteConfigSummary: String,
    onSelectEngine: (String?) -> Unit, onOpenConfig: () -> Unit,
    onBack: () -> Unit, onHistory: () -> Unit, onNew: () -> Unit, onSelectPersona: (Long) -> Unit,
    onPickBooks: () -> Unit, onOpenStats: () -> Unit, onInfo: () -> Unit,
    onOpenPlans: () -> Unit,
    onInput: (String) -> Unit, onSend: () -> Unit, onStop: () -> Unit,
    isLoading: Boolean, onLocate: (LibraryCitation) -> Unit,
    onEdit: (MessageEntity) -> Unit, onDelete: (MessageEntity) -> Unit,
    onReroll: (MessageEntity) -> Unit, onBranch: (MessageEntity) -> Unit, onRetry: () -> Unit
) {
    val personaId = if (session.conversation != null) session.conversation.personaId else session.selectedPersonaId ?: catalog.activePersonaId
    val persona = catalog.personas.firstOrNull { it.id == personaId }
    val appearance = persona?.chatAppearance() ?: com.mozhi.reader.core.database.entity.PersonaChatAppearance.DEFAULT
    val font = rememberChatFontFamily(appearance.fontId, catalog.settings.fontLibrary)
    val palette = companionChatPalette()
    var personaMenu by remember { mutableStateOf(false) }
    val greeting = persona?.greeting?.ifBlank { null } ?: "今天想聊点什么？找书、聊感受，都可以。"
    val entries = remember(session.scopes, messages, greeting) { libraryChatEntries(session.scopes, messages, greeting) }
    val scroll = rememberCompanionChatScrollState("library:" + session.conversation?.id + ":" + personaId, entries, isLoading)
    val coroutineScope = rememberCoroutineScope()
    MoReadBackdrop {
        catalog.settings.imageLibrary.firstOrNull { it.id == appearance.backgroundImageId }?.let {
            AsyncImage(File(it.filePath), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            Box(Modifier.fillMaxSize().background(palette.background.copy(alpha = appearance.backgroundDim)))
        }
        MoReadBoundedContent(maxWidth = if (LocalCompanionSidebarVisible.current) 880.dp else 720.dp) {
            Column(Modifier.fillMaxSize().safeTopPadding().imePadding()) {
                CompanionChatHeader(
                    persona, catalog.personas, "书库伴读", personaMenu, messages.reply.running || session.busy, palette,
                    onBack, { personaMenu = true }, { personaMenu = false }, { personaMenu = false; onSelectPersona(it) }, onNew, onHistory
                )
                HorizontalDivider(color = palette.glassBorder)
                Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically) {
                    TextButton(onClick = onPickBooks) {
                        Icon(Icons.AutoMirrored.Outlined.MenuBook, null, Modifier.size(16.dp), tint = palette.muted)
                        Text(if (session.selectedBooks.isEmpty()) "选书" else session.selectedBooks.size.toString() + " 本重点", Modifier.padding(start = 6.dp), color = palette.muted)
                    }
                    Spacer(Modifier.weight(1f))
                    IconButton(onClick = onInfo, modifier = Modifier.size(36.dp)) { Icon(Icons.Outlined.Info, "说明", Modifier.size(17.dp), tint = palette.muted) }
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    CompanionChatMessageList(entries, scroll, Modifier.fillMaxSize().padding(horizontal = 16.dp)) { entry ->
                        when (entry) {
                            is ChatEntry.Scene -> ChatSceneDivider(entry.text, palette)
                            is ChatEntry.Bubble -> {
                                CompanionChatBubble(
                                    entry, palette,
                                    persona?.name ?: "伴读", persona?.avatarPath, appearance, font,
                                    readOnlyActions = session.busy || messages.reply.running || isLoading,
                                    onEdit = { scroll.pauseFollowing(); entry.message?.let(onEdit) },
                                    onDelete = { scroll.pauseFollowing(); entry.message?.let(onDelete) },
                                    onReroll = { scroll.requestFollowLatest(); entry.message?.let(onReroll) },
                                    onBranch = { entry.message?.let(onBranch) },
                                    libraryFootnotes = { footnotes -> libraryFootnoteDisplays(footnotes, session.scopes, onLocate) }
                                )
                            }
                            is ChatEntry.Chart -> CompanionChartCard(entry.spec, palette)
                            is ChatEntry.Document -> com.mozhi.reader.feature.reader.CompanionDocumentCard(entry.spec, palette)
                            is ChatEntry.Status -> Text(entry.text, style = MaterialTheme.typography.labelSmall, color = palette.muted)
                            is ChatEntry.ErrorLine -> Text(entry.text, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                            else -> Unit
                        }
                    }
                    if (!scroll.followingLatest) TextButton(onClick = { coroutineScope.launch { scroll.returnToLatest() } }, modifier = Modifier.align(Alignment.BottomCenter)) { Text("回到底部") }
                }
                if (!messages.reply.running && messages.rows.isNotEmpty() &&
                    (messages.reply.error != null || messages.reply.status == "已停止" || messages.rows.last().role == "user")) {
                    TextButton(onClick = { scroll.requestFollowLatest(); onRetry() }, enabled = !session.busy,
                        modifier = Modifier.align(Alignment.CenterHorizontally)) {
                        Text(if (messages.rows.last().role == "user") "继续回复" else "重新生成")
                    }
                }
                messages.organizationPlans.lastOrNull { it.plan.status == "PENDING" }?.let { pending ->
                    Surface(onClick = onOpenPlans, shape = androidx.compose.foundation.shape.RoundedCornerShape(16.dp),
                        color = palette.glassStrong, modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 4.dp)) {
                        Row(Modifier.padding(horizontal = 14.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                            Icon(Icons.Outlined.FolderOpen, null, Modifier.size(18.dp), tint = palette.accent)
                            Text("整理方案 · " + pending.plan.changes.size + " 本书", Modifier.weight(1f).padding(start = 10.dp), style = MaterialTheme.typography.labelLarge)
                            Text("待确认 ›", style = MaterialTheme.typography.labelSmall, color = palette.accent)
                        }
                    }
                }
                if (engine.profiles.isNotEmpty() || engine.profileId != null) {
                    LibraryAcpEngineSelector(engine, remoteConfigSummary, !session.busy && !messages.reply.running,
                        palette, onSelectEngine, onOpenConfig)
                }
                CompanionComposer(
                    input = session.draft, onInputChange = onInput, attachments = emptyList(), onRemoveAttachment = {},
                    actions = listOfNotNull(
                        ComposerAction(Icons.AutoMirrored.Outlined.MenuBook, "选书", onPickBooks),
                        if (engine.profileId == null) ComposerAction(Icons.Outlined.FolderOpen, "整理书架", { onInput("帮我整理书架，先给我看看方案。") }) else null,
                        ComposerAction(Icons.Outlined.CalendarMonth, "陪伴足迹", onOpenStats)
                    ) + if (messages.organizationPlans.isEmpty()) emptyList() else listOf(ComposerAction(Icons.Outlined.FolderOpen, "整理记录", onOpenPlans)),
                    isStreaming = messages.reply.running, palette = palette,
                    onSend = { scroll.requestFollowLatest(); onSend() }, onStop = onStop,
                    enabled = !session.busy && engine.ready && !engine.changing && (engine.profileId == null || engine.route != null),
                    placeholder = "聊聊书，也聊聊你…"
                )
            }
        }
    }
}

@Composable
private fun LibraryAcpEngineSelector(
    engine: LibraryCompanionViewModel.LibraryEngine, configSummary: String, enabled: Boolean,
    palette: ReaderPalette, onSelect: (String?) -> Unit, onOpenConfig: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }
    val selected = engine.selected
    val current = when {
        selected != null -> stringResource(R.string.acp_book_agent_name, selected.name)
        engine.profileId != null -> stringResource(R.string.acp_book_profile_unavailable)
        else -> stringResource(R.string.acp_book_standard)
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp)) {
        Box {
            TextButton(enabled = enabled && engine.ready && !engine.changing, onClick = { expanded = true }) {
                Text(stringResource(R.string.acp_book_engine_label, current), maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 236.dp))
                Icon(Icons.Outlined.ExpandMore, null, Modifier.size(18.dp))
            }
            DropdownMenu(expanded, { expanded = false }, Modifier.widthIn(max = 304.dp)) {
                DropdownMenuItem(
                    text = { Text(stringResource(R.string.acp_book_standard)) },
                    leadingIcon = { if (engine.profileId == null) Icon(Icons.Outlined.Check, null) },
                    onClick = { expanded = false; if (engine.profileId != null) onSelect(null) }
                )
                engine.profiles.forEach { profile ->
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.acp_book_agent_name, profile.name)) },
                        leadingIcon = { if (engine.profileId == profile.id) Icon(Icons.Outlined.Check, null) },
                        onClick = { expanded = false; if (engine.profileId != profile.id) onSelect(profile.id) }
                    )
                }
                if (engine.route != null) DropdownMenuItem(
                    text = { Text(stringResource(R.string.acp_companion_remote_config)) },
                    onClick = { expanded = false; onOpenConfig() }
                )
            }
        }
        if (engine.profileId != null) {
            Text(stringResource(R.string.acp_library_context_mode), style = MaterialTheme.typography.labelSmall,
                color = palette.muted, modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp))
            Text(configSummary.ifBlank { stringResource(R.string.acp_book_model_default) },
                style = MaterialTheme.typography.labelSmall, color = palette.muted,
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 2.dp))
        }
    }
}

internal fun libraryChatEntries(scopes: List<LibraryBookScope>, messages: LibraryChatMessages, greeting: String = ""): List<ChatEntry> = buildList {
    add(ChatEntry.Scene(if (scopes.isEmpty()) "从这里开始聊" else scopes.take(3).joinToString(" · ") { "《" + it.title.take(12) + "》" }))
    if (messages.rows.isEmpty() && greeting.isNotBlank()) add(ChatEntry.Bubble("library-greeting", CompanionBubblePart.Text(greeting), false))
    // Room emits messages ordered by id; chart extraction preserves that same order.
    var nextChart = 0
    fun appendChartsBefore(messageId: Long?) {
        var index = 0
        while (nextChart < messages.charts.size) {
            val (source, spec) = messages.charts[nextChart]
            if (messageId != null && source >= messageId) break
            add(ChatEntry.Chart("library-$source-$index-${spec.title}", spec))
            nextChart++
            index++
        }
    }
    val firstUser = messages.rows.firstOrNull { it.role == "user" }?.id
    messages.rows.forEach { message ->
        appendChartsBefore(message.id)
        add(ChatEntry.Bubble(message.clientRoundId ?: "library-" + message.id, CompanionBubblePart.Text(message.content), message.role == "user", message,
            timestamp = message.createdAt, canReroll = message.role == "assistant" && firstUser != null && firstUser < message.id))
    }
    appendChartsBefore(null)
    val reply = messages.reply
    if (reply.text.isNotBlank() && messages.rows.none { it.clientRoundId == reply.roundId }) {
        add(ChatEntry.Bubble(reply.roundId ?: "library-live", CompanionBubblePart.Text(reply.text), false, streaming = true))
    }
    reply.status?.let { add(ChatEntry.Status(it)) }
    reply.error?.let { add(ChatEntry.ErrorLine(it)) }
}.withBubbleGrouping()

/** 书库脚注：书名与章节作标签，点开时才去正文里核对位置（同原来的跳转胶囊）。 */
@Composable
private fun libraryFootnoteDisplays(
    footnotes: List<Footnote>,
    scopes: List<LibraryBookScope>,
    onLocate: (LibraryCitation) -> Unit
): List<FootnoteDisplay> {
    val chapterLabel = androidx.compose.ui.res.stringResource(com.mozhi.reader.R.string.footnote_book_chapter)
    val uriHandler = androidx.compose.ui.platform.LocalUriHandler.current
    return footnotes.map { footnote ->
        when (val target = footnote.target) {
            is FootnoteTarget.Book -> {
                val book = scopes.firstOrNull { it.bookId == target.bookId }
                val chapter = target.chapterNumber ?: 1
                FootnoteDisplay(
                    number = footnote.number,
                    label = chapterLabel.format(book?.title.orEmpty().take(16), chapter),
                    text = target.quote,
                    onOpen = book?.let { { onLocate(LibraryCitation(it.bookId, chapter - 1, target.quote)) } }
                )
            }
            is FootnoteTarget.Web -> FootnoteDisplay(
                number = footnote.number,
                label = hostOf(target.url),
                text = target.url,
                web = true,
                onOpen = { runCatching { uriHandler.openUri(target.url) } }
            )
        }
    }
}
