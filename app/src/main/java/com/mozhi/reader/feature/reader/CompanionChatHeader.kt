package com.mozhi.reader.feature.reader

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material3.Surface
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.material.icons.outlined.FormatListBulleted
import androidx.compose.material.icons.outlined.IosShare
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.SwapHoriz
import com.mozhi.reader.feature.companion.ChatModeKind
import com.mozhi.reader.feature.companion.ChatModeSwitchConfig
import com.mozhi.reader.feature.companion.ChatModeSwitcherSheet
import com.mozhi.reader.feature.companion.labelRes
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import com.mozhi.reader.R
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.History
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mozhi.reader.core.database.entity.PersonaEntity
import com.mozhi.reader.ui.components.PersonaAvatarImage

@Composable
internal fun CompanionChatHeader(
    persona: PersonaEntity?,
    personas: List<PersonaEntity>,
    bookTitle: String,
    personaMenuExpanded: Boolean,
    isStreaming: Boolean,
    palette: ReaderPalette,
    onBack: () -> Unit,
    onOpenPersonaMenu: () -> Unit,
    onDismissPersonaMenu: () -> Unit,
    onSelectPersona: (Long) -> Unit,
    onNewConversation: () -> Unit,
    onShowConversations: () -> Unit,
    embedded: Boolean = false,
    isSavingMessage: Boolean = false,
    engineAction: (@Composable () -> Unit)? = null,
    turnCount: Int = 0,
    canExportConversation: Boolean = false,
    onOpenTurnNavigator: (() -> Unit)? = null,
    onExportConversation: (() -> Unit)? = null,
    modeSwitch: ChatModeSwitchConfig? = null
) {
    val sidebar = LocalCompanionSidebarVisible.current
    var moreExpanded by remember { mutableStateOf(false) }
    var showModeSwitcher by remember { mutableStateOf(false) }
    val currentMode = modeSwitch?.current ?: ChatModeKind.SINGLE_BOOK
    val hasMoreMenu = true
    val moreMenuButton: @Composable (androidx.compose.ui.unit.Dp) -> Unit = { buttonSize ->
        Box {
            IconButton(onClick = { moreExpanded = true }, modifier = Modifier.size(buttonSize)) {
                Icon(
                    Icons.Outlined.MoreVert,
                    contentDescription = stringResource(R.string.chat_more_actions),
                    tint = palette.onBackground,
                    modifier = Modifier.size(20.dp)
                )
            }
            DropdownMenu(expanded = moreExpanded, onDismissRequest = { moreExpanded = false }) {
                DropdownMenuItem(
                    text = {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(stringResource(R.string.chat_modes_guide_menu))
                            Text(
                                text = stringResource(currentMode.labelRes()),
                                style = MaterialTheme.typography.labelSmall,
                                color = palette.muted,
                                modifier = Modifier.padding(start = 8.dp)
                            )
                        }
                    },
                    leadingIcon = { Icon(Icons.Outlined.SwapHoriz, null) },
                    onClick = {
                        moreExpanded = false
                        showModeSwitcher = true
                    }
                )
                if (onOpenTurnNavigator != null) {
                    DropdownMenuItem(
                        text = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(stringResource(R.string.chat_turn_navigator_title))
                                if (turnCount > 0) {
                                    Text(
                                        text = stringResource(R.string.chat_turn_count, turnCount),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = palette.muted,
                                        modifier = Modifier.padding(start = 8.dp)
                                    )
                                }
                            }
                        },
                        enabled = turnCount > 0,
                        leadingIcon = { Icon(Icons.Outlined.FormatListBulleted, null) },
                        onClick = {
                            moreExpanded = false
                            onOpenTurnNavigator()
                        }
                    )
                }
                if (onExportConversation != null) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.chat_export_current)) },
                        enabled = canExportConversation,
                        leadingIcon = { Icon(Icons.Outlined.IosShare, null) },
                        onClick = {
                            moreExpanded = false
                            onExportConversation()
                        }
                    )
                }
            }
        }
    }
    if (showModeSwitcher) {
        ChatModeSwitcherSheet(
            config = modeSwitch ?: ChatModeSwitchConfig(current = ChatModeKind.SINGLE_BOOK),
            onDismiss = { showModeSwitcher = false }
        )
    }
    Row(
        modifier = Modifier
            .fillMaxWidth()
            // 全 App 的顶栏都是 8~12dp 起步；这里原来是 4dp，切进聊天页时返回箭头会往左跳一下。
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 顶栏的按钮是浮在纸上的玻璃小件：返回一枚圆钮，右侧会话动作收进一枚胶囊。
        if (!sidebar) HeaderGlass(palette, CircleShape) {
            IconButton(onClick = onBack, modifier = Modifier.size(44.dp)) {
                Icon(
                    if (embedded) Icons.Outlined.Close else Icons.AutoMirrored.Outlined.ArrowBack,
                    contentDescription = if (embedded) "关闭伴读面板" else "返回",
                    tint = palette.onBackground,
                    modifier = Modifier.size(21.dp)
                )
            }
        }
        BoxWithConstraints(Modifier.weight(1f).padding(start = 10.dp)) {
            // A long book name is more useful than a decorative avatar in a narrow pane.
            val showAvatar = maxWidth >= (92f * LocalDensity.current.fontScale.coerceAtLeast(1f)).dp
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(22.dp))
                    .clickable(enabled = !isSavingMessage, onClick = onOpenPersonaMenu)
                    .padding(end = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                if (showAvatar) PersonaAvatarImage(
                    name = persona?.name.orEmpty(),
                    avatarPath = persona?.avatarPath,
                    modifier = Modifier.size(40.dp)
                )
                Column(modifier = Modifier.padding(start = if (showAvatar) 10.dp else 0.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            text = persona?.name ?: "伴读",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.onBackground,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Icon(
                            Icons.Outlined.ExpandMore,
                            contentDescription = "切换角色",
                            tint = palette.muted,
                            modifier = Modifier.padding(start = 2.dp).size(18.dp)
                        )
                    }
                    Text(
                        text = bookTitle.ifBlank { "伴读中" },
                        style = MaterialTheme.typography.labelSmall,
                        color = palette.muted,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                DropdownMenu(
                    expanded = personaMenuExpanded && !isSavingMessage,
                    onDismissRequest = onDismissPersonaMenu
                ) {
                    personas.forEach { candidate ->
                        DropdownMenuItem(
                            text = { Text(candidate.name) },
                            leadingIcon = {
                                PersonaAvatarImage(
                                    name = candidate.name,
                                    avatarPath = candidate.avatarPath,
                                    modifier = Modifier.size(26.dp)
                                )
                            },
                            onClick = { onSelectPersona(candidate.id) }
                        )
                    }
                }
            }
        }
        engineAction?.invoke()
        if (!sidebar) HeaderGlass(palette, RoundedCornerShape(22.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onShowConversations, modifier = Modifier.size(44.dp)) {
                    Icon(
                        Icons.Outlined.History,
                        contentDescription = "会话历史",
                        tint = palette.onBackground,
                        modifier = Modifier.size(21.dp)
                    )
                }
                IconButton(
                    onClick = onNewConversation,
                    enabled = !isStreaming && !isSavingMessage,
                    modifier = Modifier.size(44.dp)
                ) {
                    Icon(
                        Icons.Outlined.EditNote,
                        contentDescription = "新会话",
                        tint = if (isStreaming || isSavingMessage) palette.muted else palette.onBackground,
                        modifier = Modifier.size(22.dp)
                    )
                }
                if (hasMoreMenu) moreMenuButton(40.dp)
            }
        } else if (hasMoreMenu) {
            HeaderGlass(palette, CircleShape) { moreMenuButton(42.dp) }
        }
    }
}

@Composable
private fun HeaderGlass(
    palette: ReaderPalette,
    shape: androidx.compose.ui.graphics.Shape,
    content: @Composable () -> Unit
) {
    Surface(
        shape = shape,
        color = palette.glassStrong,
        contentColor = palette.onBackground,
        border = BorderStroke(0.5.dp, palette.glassBorder),
        shadowElevation = 3.dp,
        content = content
    )
}
