package com.mozhi.reader.feature.reader

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.mozhi.reader.R
import com.mozhi.reader.ai.acp.AcpMessageItem
import com.mozhi.reader.ai.acp.stripFreeChatInjection
import com.mozhi.reader.ui.components.MoReadBottomSheet
import com.mozhi.reader.ui.components.blockSheetDrag
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

internal data class ChatTurnAnchor(
    val turnNumber: Int,
    val targetIndex: Int,
    val questionPreview: String,
    val answerPreview: String?,
    val timestamp: Long?,
    val isLive: Boolean = false
)

internal fun extractCompanionTurnAnchors(entries: List<ChatEntry>): List<ChatTurnAnchor> {
    val result = mutableListOf<ChatTurnAnchor>()
    var index = 0
    while (index < entries.size) {
        val bubble = entries[index] as? ChatEntry.Bubble
        if (bubble != null && bubble.fromUser && bubble.showAvatar) {
            var answerPreview: String? = null
            var isLive = false
            var look = index + 1
            while (look < entries.size) {
                val next = entries[look] as? ChatEntry.Bubble
                if (next != null && next.fromUser && next.showAvatar) break
                if (next != null && !next.fromUser) {
                    if (next.streaming) isLive = true
                    if (answerPreview == null) {
                        answerPreview = next.part.text.previewLine(48)
                    }
                }
                if (next == null && entries[look] is ChatEntry.Status) isLive = true
                look++
            }
            result += ChatTurnAnchor(
                turnNumber = result.size + 1,
                targetIndex = index,
                questionPreview = bubble.part.text.previewLine(80).orEmpty(),
                answerPreview = answerPreview,
                timestamp = bubble.message?.createdAt ?: bubble.timestamp,
                isLive = isLive
            )
        }
        index++
    }
    return result
}

internal fun extractAcpTurnAnchors(messages: List<AcpMessageItem>, liveTurnId: String?): List<ChatTurnAnchor> {
    val result = mutableListOf<ChatTurnAnchor>()
    var index = 0
    while (index < messages.size) {
        val msg = messages[index]
        if (msg.role == "user") {
            var answerPreview: String? = null
            var isLive = false
            var look = index + 1
            while (look < messages.size && messages[look].role != "user") {
                val reply = messages[look]
                if (reply.id == liveTurnId) isLive = true
                if (answerPreview == null) {
                    answerPreview = reply.text.previewLine(48)
                }
                look++
            }
            result += ChatTurnAnchor(
                turnNumber = result.size + 1,
                targetIndex = index,
                questionPreview = stripFreeChatInjection(msg.text).previewLine(80).orEmpty(),
                answerPreview = answerPreview,
                timestamp = msg.createdAt.takeIf { it > 0L },
                isLive = isLive
            )
        }
        index++
    }
    return result
}

internal fun activeTurnNumber(anchors: List<ChatTurnAnchor>, firstVisibleIndex: Int): Int? {
    if (anchors.isEmpty()) return null
    return anchors.lastOrNull { it.targetIndex <= firstVisibleIndex }?.turnNumber
        ?: anchors.first().turnNumber
}

private fun String.previewLine(maxChars: Int): String? {
    val clean = lineSequence().map(String::trim).filter(String::isNotEmpty).joinToString(" ")
    if (clean.isEmpty()) return null
    return if (clean.length <= maxChars) clean else clean.take(maxChars) + "…"
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ChatTurnNavigatorSheet(
    anchors: List<ChatTurnAnchor>,
    activeTurn: Int?,
    onDismiss: () -> Unit,
    onSelect: (Int) -> Unit,
    onJumpTop: () -> Unit,
    onJumpBottom: () -> Unit
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(anchors, query) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) anchors
        else anchors.filter {
            it.questionPreview.contains(trimmed, ignoreCase = true) ||
                it.answerPreview?.contains(trimmed, ignoreCase = true) == true
        }
    }
    val formatter = remember { SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()) }
    val liveLabel = stringResource(R.string.chat_turn_live)
    val noReplyLabel = stringResource(R.string.chat_turn_no_reply)

    MoReadBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ) {
        Column(modifier = Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stringResource(R.string.chat_turn_navigator_title),
                    style = MaterialTheme.typography.titleMedium,
                    modifier = Modifier.padding(end = 8.dp)
                )
                Text(
                    text = stringResource(R.string.chat_turn_count, anchors.size),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { onDismiss(); onJumpTop() }) {
                    Text(stringResource(R.string.chat_jump_top))
                }
                TextButton(onClick = { onDismiss(); onJumpBottom() }) {
                    Text(stringResource(R.string.chat_jump_bottom))
                }
            }
            if (anchors.size >= 6) {
                OutlinedTextField(
                    value = query,
                    onValueChange = { query = it },
                    placeholder = { Text(stringResource(R.string.chat_turn_filter_hint)) },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp, bottom = 8.dp)
                )
            }
            val listState = rememberLazyListState()
            if (filtered.isEmpty()) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(vertical = 28.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        stringResource(R.string.chat_turn_empty),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier
                        .heightIn(max = 420.dp)
                        .blockSheetDrag(listState)
                        .padding(bottom = 20.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(filtered, key = { it.turnNumber }) { anchor ->
                        val isActive = anchor.turnNumber == activeTurn
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(
                                    if (isActive) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                                    else MaterialTheme.colorScheme.surface
                                )
                                .clickable {
                                    onDismiss()
                                    onSelect(anchor.targetIndex)
                                }
                                .padding(horizontal = 10.dp, vertical = 9.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Surface(
                                shape = RoundedCornerShape(8.dp),
                                color = if (isActive) MaterialTheme.colorScheme.primaryContainer
                                else MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier.padding(end = 10.dp, top = 2.dp)
                            ) {
                                Text(
                                    text = "#${anchor.turnNumber}",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                                    color = if (isActive) MaterialTheme.colorScheme.onPrimaryContainer
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = anchor.questionPreview.ifBlank { "…" },
                                    style = MaterialTheme.typography.bodyMedium,
                                    fontWeight = if (isActive) FontWeight.Medium else FontWeight.Normal,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val subtitleParts = buildList {
                                    anchor.timestamp?.let { add(formatter.format(Date(it))) }
                                    when {
                                        anchor.isLive -> add(liveLabel)
                                        !anchor.answerPreview.isNullOrBlank() -> add(anchor.answerPreview)
                                        else -> add(noReplyLabel)
                                    }
                                }
                                Text(
                                    text = subtitleParts.joinToString(" · "),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.padding(top = 2.dp)
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
