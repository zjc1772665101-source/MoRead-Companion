package com.mozhi.reader.feature.companion

import androidx.annotation.StringRes
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Book
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.LibraryBooks
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mozhi.reader.R
import com.mozhi.reader.ui.components.MoReadBottomSheet
import com.mozhi.reader.ui.theme.MoReadTokens

enum class ChatModeKind {
    SINGLE_BOOK,
    LIBRARY,
    ACP_FREE
}

@StringRes
fun ChatModeKind.labelRes(): Int = when (this) {
    ChatModeKind.SINGLE_BOOK -> R.string.chat_mode_book_title
    ChatModeKind.LIBRARY -> R.string.chat_mode_library_title
    ChatModeKind.ACP_FREE -> R.string.chat_mode_acp_title
}

data class ChatSwitchBookOption(val id: Long, val title: String)

data class ChatModeSwitchConfig(
    val current: ChatModeKind,
    val books: List<ChatSwitchBookOption> = emptyList(),
    val preferredBookId: Long? = null,
    val onSwitchToBook: ((Long) -> Unit)? = null,
    val onSwitchToLibrary: (() -> Unit)? = null,
    val onSwitchToAcp: (() -> Unit)? = null
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatModeSwitcherSheet(
    config: ChatModeSwitchConfig,
    onDismiss: () -> Unit
) {
    val defaultBook = remember(config.books, config.preferredBookId) {
        config.books.firstOrNull { it.id == config.preferredBookId } ?: config.books.firstOrNull()
    }
    var bookListExpanded by remember { mutableStateOf(false) }
    val isBookCurrent = config.current == ChatModeKind.SINGLE_BOOK
    val isLibraryCurrent = config.current == ChatModeKind.LIBRARY
    val isAcpCurrent = config.current == ChatModeKind.ACP_FREE
    val canSwitchToBookCard = !isBookCurrent && defaultBook != null && config.onSwitchToBook != null
    val canPickBook = config.onSwitchToBook != null && config.books.size > 1
    val canSwitchToLibrary = !isLibraryCurrent && config.onSwitchToLibrary != null
    val canSwitchToAcp = !isAcpCurrent && config.onSwitchToAcp != null

    MoReadBottomSheet(onDismissRequest = onDismiss) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp)
                .padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = stringResource(R.string.chat_modes_guide_title),
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    text = stringResource(R.string.chat_mode_switch_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            ChatModeSwitchCard(
                icon = Icons.Outlined.Book,
                title = stringResource(R.string.chat_mode_book_title),
                description = stringResource(R.string.chat_mode_book_desc),
                isCurrent = isBookCurrent,
                clickable = canSwitchToBookCard,
                onClick = {
                    val target = defaultBook ?: return@ChatModeSwitchCard
                    onDismiss()
                    config.onSwitchToBook?.invoke(target.id)
                },
                footer = {
                    if (defaultBook != null || (config.books.isEmpty() && config.onSwitchToBook != null)) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 6.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = if (defaultBook != null) {
                                    stringResource(R.string.chat_mode_switch_book_target, defaultBook.title)
                                } else {
                                    stringResource(R.string.chat_mode_no_books)
                                },
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f)
                            )
                            if (canPickBook) {
                                TextButton(
                                    onClick = { bookListExpanded = !bookListExpanded },
                                    contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp)
                                ) {
                                    Text(
                                        text = stringResource(
                                            if (bookListExpanded) R.string.chat_mode_pick_book_collapse
                                            else R.string.chat_mode_pick_book
                                        ),
                                        style = MaterialTheme.typography.labelSmall
                                    )
                                    Icon(
                                        imageVector = if (bookListExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                }
                            }
                        }
                    }
                    if (bookListExpanded && canPickBook) {
                        HorizontalDivider(
                            modifier = Modifier.padding(top = 4.dp, bottom = 2.dp),
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f)
                        )
                        LazyColumn(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(max = 200.dp)
                        ) {
                            items(config.books, key = ChatSwitchBookOption::id) { book ->
                                val isCurrentBook = isBookCurrent && book.id == config.preferredBookId
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            if (isCurrentBook) {
                                                onDismiss()
                                            } else {
                                                onDismiss()
                                                config.onSwitchToBook?.invoke(book.id)
                                            }
                                        }
                                        .padding(horizontal = 6.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(
                                        text = book.title,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (isCurrentBook) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.onSurface
                                        },
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        modifier = Modifier.weight(1f)
                                    )
                                    if (isCurrentBook) {
                                        CurrentModeBadge()
                                    }
                                }
                            }
                        }
                    }
                }
            )

            ChatModeSwitchCard(
                icon = Icons.Outlined.LibraryBooks,
                title = stringResource(R.string.chat_mode_library_title),
                description = stringResource(R.string.chat_mode_library_desc),
                isCurrent = isLibraryCurrent,
                clickable = canSwitchToLibrary,
                onClick = {
                    onDismiss()
                    config.onSwitchToLibrary?.invoke()
                }
            )

            ChatModeSwitchCard(
                icon = Icons.Outlined.AutoAwesome,
                title = stringResource(R.string.chat_mode_acp_title),
                description = stringResource(R.string.chat_mode_acp_desc),
                isCurrent = isAcpCurrent,
                clickable = canSwitchToAcp,
                onClick = {
                    onDismiss()
                    config.onSwitchToAcp?.invoke()
                }
            )
        }
    }
}

@Composable
private fun ChatModeSwitchCard(
    icon: ImageVector,
    title: String,
    description: String,
    isCurrent: Boolean,
    clickable: Boolean,
    onClick: () -> Unit,
    footer: (@Composable () -> Unit)? = null
) {
    val shape = RoundedCornerShape(16.dp)
    val borderColor = if (isCurrent) {
        MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
    } else {
        MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    }
    val containerColor = if (isCurrent) {
        MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.28f)
    } else {
        MaterialTheme.colorScheme.surfaceContainerLow
    }
    Surface(
        shape = shape,
        color = containerColor,
        border = BorderStroke(if (isCurrent) 1.dp else 0.5.dp, borderColor),
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .then(if (clickable) Modifier.clickable(onClick = onClick) else Modifier)
                .padding(horizontal = 14.dp, vertical = 12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = icon,
                    contentDescription = null,
                    modifier = Modifier.size(18.dp),
                    tint = if (isCurrent) {
                        MaterialTheme.colorScheme.primary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Spacer(modifier = Modifier.weight(1f))
                if (isCurrent) {
                    CurrentModeBadge()
                } else if (clickable) {
                    Text(
                        text = stringResource(R.string.chat_mode_tap_to_switch),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary.copy(alpha = 0.85f)
                    )
                }
            }
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(top = 6.dp)
            )
            footer?.invoke()
        }
    }
}

@Composable
private fun CurrentModeBadge() {
    Surface(
        shape = MoReadTokens.CapsuleShape,
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.8f),
        contentColor = MaterialTheme.colorScheme.onSecondaryContainer
    ) {
        Text(
            text = stringResource(R.string.chat_mode_current),
            style = MaterialTheme.typography.labelSmall,
            modifier = Modifier.padding(horizontal = 7.dp, vertical = 2.dp)
        )
    }
}

@Composable
fun ChatModesGuideDialog(
    current: ChatModeKind? = null,
    onDismiss: () -> Unit
) {
    if (current != null) {
        ChatModeSwitcherSheet(
            config = ChatModeSwitchConfig(current = current),
            onDismiss = onDismiss
        )
        return
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.chat_modes_guide_title)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                ChatModeGuideItem(
                    title = stringResource(R.string.chat_mode_book_title),
                    description = stringResource(R.string.chat_mode_book_desc)
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                ChatModeGuideItem(
                    title = stringResource(R.string.chat_mode_library_title),
                    description = stringResource(R.string.chat_mode_library_desc)
                )
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
                ChatModeGuideItem(
                    title = stringResource(R.string.chat_mode_acp_title),
                    description = stringResource(R.string.chat_mode_acp_desc)
                )
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.chat_modes_guide_close))
            }
        }
    )
}

@Composable
private fun ChatModeGuideItem(
    title: String,
    description: String
) {
    Column(verticalArrangement = Arrangement.spacedBy(3.dp)) {
        Text(title, style = MaterialTheme.typography.titleSmall)
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
