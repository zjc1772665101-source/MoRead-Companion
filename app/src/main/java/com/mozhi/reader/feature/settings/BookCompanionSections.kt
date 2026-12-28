package com.mozhi.reader.feature.settings

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mozhi.reader.core.database.entity.ModelRole
import com.mozhi.reader.core.database.entity.AiModelType
import com.mozhi.reader.feature.bookdetail.BookIndexCard
import com.mozhi.reader.feature.reader.BookMapControls
import com.mozhi.reader.ui.components.MoReadSection
import com.mozhi.reader.ui.components.MoReadBlock
import com.mozhi.reader.ui.components.MoReadRowDivider

internal fun SettingsUiState.assignedChat(role: ModelRole): String? {
    val id = assignments[role] ?: if (role == ModelRole.PROACTIVE_ANNOTATION) assignments[ModelRole.CHEAP] else null
    return models.firstOrNull { it.id == id && it.type == AiModelType.CHAT && providers.any { provider -> provider.id == it.providerId } }?.modelName
}

@Composable
internal fun BookCompanionStatus(vm: BookCompanionViewModel, settings: SettingsUiState) {
    val book by vm.book.collectAsStateWithLifecycle()
    val chapters by vm.chapters.collectAsStateWithLifecycle()
    val coverage by vm.coverage.collectAsStateWithLifecycle()
    val latest by vm.latestJob.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val working by vm.working.collectAsStateWithLifecycle()
    val current = book
    val mapModel = settings.assignedChat(ModelRole.CHEAP)
    val annotationModel = settings.assignedChat(ModelRole.PROACTIVE_ANNOTATION)
    val chatModel = settings.assignedChat(ModelRole.CHAT)
    MoReadSection(title = current?.title ?: "前情与共读状态") {
        MoReadBlock {
            Text("一份前情，贯穿聊天、段评和讨论", style = MaterialTheme.typography.titleMedium)
            Text("未整理也可共读：先检索已读原文；整理后更容易记住人物关系、跨章伏笔和事件。提前整理的未读内容不会提前显示。",
                color = MaterialTheme.colorScheme.onSurfaceVariant, style = MaterialTheme.typography.bodySmall)
        }
        MoReadRowDivider()
        when {
            current == null -> MoReadBlock { Text("正在读取本书…") }
            current.removedAt != 0L -> MoReadBlock { Text("正文已移除，不能继续生成。") }
            else -> BookMapControls(current, chapters, coverage = coverage, modelConfigured = mapModel != null)
        }
        MoReadRowDivider()
        MoReadBlock {
            val enabled = current != null && settings.autonomy.annotationEnabledFor(current.id)
            val status = when {
                current == null -> "正在读取设置"
                !enabled -> "主动段评关闭；仍能聊天和查前情"
                annotationModel == null -> "等待分配主动段评或轻量模型"
                settings.personas.isEmpty() -> "等待创建伴读角色"
                latest?.status == "FAILED" -> "最近一次段评未完成；检查模型或网络后可以重试"
                latest?.status == "PAUSED" || latest?.status == "PENDING" -> "已有未完成段评，返回阅读后继续"
                !settings.showAiAnnotations -> "段评已开启，但阅读批注显示关闭"
                else -> "已开启，按本书生成方式处理"
            }
            Text(status, style = MaterialTheme.typography.bodyMedium)
            Text("聊天：${chatModel ?: "未分配"}；前情：${mapModel ?: "未分配"}；段评：${annotationModel ?: "未分配"}",
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (latest?.status == "FAILED" && latest?.failureReason != "invalid_paragraph_ledger" && enabled)
                TextButton(onClick = vm::retryAnnotations, enabled = !working) { Text("恢复失败段评") }
            if (message.isNotBlank()) Text(message, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
internal fun BookCompanionSearch(vm: BookCompanionViewModel) {
    val progress by vm.embedding.collectAsStateWithLifecycle()
    val book by vm.book.collectAsStateWithLifecycle()
    val working by vm.working.collectAsStateWithLifecycle()
    var confirmation by remember { mutableStateOf<String?>(null) }
    val state = progress ?: return
    if (book?.removedAt != 0L) return
    BookIndexCard(state,
        onEnabledChange = { enabled ->
            if (!working) { if (enabled) confirmation = "enable" else vm.setEmbedding(false) }
        },
        onRetry = { if (!working) vm.retryEmbedding() },
        onRebuild = { if (!working) confirmation = "rebuild" })
    confirmation?.let { action ->
        AlertDialog(onDismissRequest = { confirmation = null },
            title = { Text(if (action == "rebuild") "重新建立语义索引？" else "开启语义搜索？") },
            text = { Text("语义搜索会把本书正文分块发送给 Embedding 服务，可能包括尚未阅读的章节，并可能产生费用。聊天、段评和前情本身不需要它。未读结果仍受防剧透过滤。") },
            confirmButton = { TextButton(onClick = {
                confirmation = null
                if (action == "rebuild") vm.rebuildEmbedding() else vm.setEmbedding(true)
            }) { Text("确认") } },
            dismissButton = { TextButton(onClick = { confirmation = null }) { Text("取消") } })
    }
}
