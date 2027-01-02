package com.mozhi.reader.feature.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.mozhi.reader.R
import com.mozhi.reader.ai.embedding.EmbeddingIndexStage
import com.mozhi.reader.core.database.entity.AiModelType
import com.mozhi.reader.core.database.entity.ModelRole
import com.mozhi.reader.feature.reader.BookMapControls
import com.mozhi.reader.ui.components.MoReadBlock
import com.mozhi.reader.ui.components.MoReadRowDivider
import com.mozhi.reader.ui.components.MoReadSection
import com.mozhi.reader.ui.components.MoReadSwitchRow
import com.mozhi.reader.ui.components.asString
import com.mozhi.reader.ui.theme.SemanticSlot

internal fun SettingsUiState.assignedChat(role: ModelRole): String? {
    taskSources.effective(role, null, assignments)?.let { return taskSources.profiles[it] }
    val id = assignments[role] ?: if (role == ModelRole.PROACTIVE_ANNOTATION) assignments[ModelRole.CHEAP] else null
    return models.firstOrNull { it.id == id && it.type == AiModelType.CHAT && providers.any { provider -> provider.id == it.providerId } }?.modelName
}

@Composable
private fun SettingsUiState.assignedChatLabel(role: ModelRole): String? {
    taskSources.effective(role, null, assignments)?.let { route ->
        return taskSources.profiles[route] ?: stringResource(R.string.ai_routing_invalid)
    }
    return assignedChat(role)
}

@Composable
internal fun BookCompanionStatus(
    vm: BookCompanionViewModel,
    settings: SettingsUiState,
    onEnableShowAiAnnotations: () -> Unit = {},
    onProbeAcpModels: (com.mozhi.reader.core.acp.AcpBookRouteKey, Boolean) -> Unit = { _, _ -> }
) {
    val book by vm.book.collectAsStateWithLifecycle()
    val chapters by vm.chapters.collectAsStateWithLifecycle()
    val coverage by vm.coverage.collectAsStateWithLifecycle()
    val latest by vm.latestJob.collectAsStateWithLifecycle()
    val retryableFailedCount by vm.retryableFailedCount.collectAsStateWithLifecycle()
    val message by vm.message.collectAsStateWithLifecycle()
    val working by vm.working.collectAsStateWithLifecycle()
    val current = book
    val mapId = rememberStoryMapModelId()
    val mapModel = settings.resolvedStoryMapModelName(mapId)
    val annotationModel = settings.assignedChatLabel(ModelRole.PROACTIVE_ANNOTATION)
    val pinned = settings.taskSources.bookOverrides[current?.id]
    val pinnedApi = settings.taskSources.bookApiOverrides[current?.id]
    val chatModel = if (pinnedApi != null) settings.models.firstOrNull { it.id == pinnedApi && it.type == AiModelType.CHAT }?.let { model ->
        settings.providers.firstOrNull { it.id == model.providerId && com.mozhi.reader.ai.provider.ProviderProtocolPolicy.isSupported(it, model) }?.let { model.modelName }
    } ?: stringResource(R.string.ai_routing_invalid) else if (pinned == null) settings.assignedChatLabel(ModelRole.CHAT) else
        settings.taskSources.profiles.entries.firstOrNull { it.key.profileId == pinned }?.value ?: stringResource(R.string.ai_routing_invalid)
    val unassigned = stringResource(R.string.book_companion_model_unassigned)
    val mapSettingsSummary = rememberStoryMapSettingsSummary()
    var mapSettingsOpen by remember { mutableStateOf(false) }

    MoReadSection(title = current?.title ?: stringResource(R.string.book_companion_status_section_fallback)) {
        MoReadBlock {
            Text(
                stringResource(R.string.book_companion_shared_memory_title),
                style = MaterialTheme.typography.titleMedium
            )
            Text(
                stringResource(R.string.book_companion_shared_memory_body),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall
            )
        }
        MoReadRowDivider(inset = 16.dp)
        when {
            current == null -> MoReadBlock { Text(stringResource(R.string.book_companion_loading_book)) }
            current.removedAt != 0L -> MoReadBlock { Text(stringResource(R.string.book_companion_book_removed)) }
            else -> BookMapControls(
                book = current,
                chapters = chapters,
                coverage = coverage,
                modelConfigured = mapModel != null,
                modelName = mapModel,
                loadRecap = vm::visibleRecap,
                mapSettingsSummary = mapSettingsSummary,
                onOpenMapSettings = { mapSettingsOpen = true }
            )
        }
        MoReadRowDivider(inset = 16.dp)
        MoReadBlock {
            val enabled = current != null && settings.autonomy.annotationEnabledFor(current.id)
            val status = when {
                current == null -> stringResource(R.string.book_companion_annotation_loading)
                !enabled -> stringResource(R.string.book_companion_annotation_off)
                annotationModel == null -> stringResource(R.string.book_companion_annotation_no_model)
                settings.personas.isEmpty() -> stringResource(R.string.book_companion_annotation_no_persona)
                retryableFailedCount > 0 -> stringResource(R.string.book_companion_annotation_failed_count, retryableFailedCount)
                latest?.status == "FAILED" -> stringResource(R.string.book_companion_annotation_failed_latest)
                latest?.status == "PAUSED" || latest?.status == "PENDING" -> stringResource(R.string.book_companion_annotation_pending)
                !settings.showAiAnnotations -> stringResource(R.string.book_companion_annotation_hidden_in_reader)
                else -> stringResource(R.string.book_companion_annotation_ready)
            }
            Text(status, style = MaterialTheme.typography.bodyMedium)
            Text(
                stringResource(
                    R.string.book_companion_models_summary,
                    chatModel ?: unassigned,
                    mapModel ?: unassigned,
                    annotationModel ?: unassigned
                ),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (enabled && !settings.showAiAnnotations) {
                TextButton(onClick = onEnableShowAiAnnotations) {
                    Text(stringResource(R.string.book_companion_show_annotations_now))
                }
            }
            if (retryableFailedCount > 0 && enabled && current.removedAt == 0L) {
                TextButton(onClick = vm::retryAnnotations, enabled = !working) {
                    Text(stringResource(R.string.book_companion_retry_annotations))
                }
            }
            message?.let { notice ->
                Text(notice.asString(), style = MaterialTheme.typography.bodySmall)
            }
        }
    }

    if (mapSettingsOpen) {
        StoryMapSettingsDialog(
            state = settings,
            onDismiss = { mapSettingsOpen = false },
            onProbeAcpModels = onProbeAcpModels
        )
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
    val enabled = state.stage != EmbeddingIndexStage.DISABLED
    val hasEmbeddingModel = !state.modelName.isNullOrBlank()
    val problem = state.stage == EmbeddingIndexStage.BLOCKED || state.stage == EmbeddingIndexStage.FAILED

    MoReadSection(
        title = stringResource(R.string.book_companion_semantic_section),
        icon = Icons.Outlined.Search,
        tone = SemanticSlot.AI
    ) {
        MoReadSwitchRow(
            title = stringResource(R.string.book_companion_semantic_title),
            subtitle = stringResource(
                if (enabled) R.string.book_companion_semantic_on_desc
                else if (hasEmbeddingModel) R.string.book_companion_semantic_off_desc
                else R.string.vector_no_model
            ),
            subtitleMaxLines = Int.MAX_VALUE,
            checked = enabled,
            enabled = !working && (enabled || hasEmbeddingModel),
            onCheckedChange = { next ->
                if (!working && (!next || hasEmbeddingModel)) {
                    if (next) confirmation = "enable" else vm.setEmbedding(false)
                }
            }
        )
        if (enabled) {
            MoReadRowDivider(inset = 16.dp)
            MoReadBlock {
                val progressLine = when {
                    state.totalChapters > 0 && state.stage != EmbeddingIndexStage.NOT_CONFIGURED && state.message.isNotBlank() ->
                        stringResource(R.string.book_companion_semantic_progress, state.indexedChapters, state.totalChapters, state.message)
                    state.totalChapters > 0 && state.stage != EmbeddingIndexStage.NOT_CONFIGURED ->
                        stringResource(R.string.book_companion_semantic_chapters, state.indexedChapters, state.totalChapters)
                    else -> state.message
                }
                if (progressLine.isNotBlank()) {
                    Text(
                        text = progressLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = if (problem) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                if (state.stage == EmbeddingIndexStage.INDEXING || state.stage == EmbeddingIndexStage.QUEUED) {
                    LinearProgressIndicator(
                        progress = { state.fraction },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
                if (state.stage != EmbeddingIndexStage.INDEXING && state.stage != EmbeddingIndexStage.NOT_CONFIGURED) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End
                    ) {
                        if (state.stage != EmbeddingIndexStage.READY) {
                            TextButton(onClick = { if (!working) vm.retryEmbedding() }, enabled = !working) {
                                Text(stringResource(R.string.book_companion_semantic_retry))
                            }
                        }
                        TextButton(onClick = { if (!working) confirmation = "rebuild" }, enabled = !working) {
                            Text(stringResource(R.string.book_companion_semantic_rebuild))
                        }
                    }
                }
            }
        }
    }

    confirmation?.let { action ->
        AlertDialog(
            onDismissRequest = { confirmation = null },
            title = {
                Text(
                    stringResource(
                        if (action == "rebuild") R.string.book_companion_semantic_dialog_rebuild_title
                        else R.string.book_companion_semantic_dialog_enable_title
                    )
                )
            },
            text = { Text(stringResource(R.string.book_companion_semantic_dialog_body)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmation = null
                    if (action == "rebuild") vm.rebuildEmbedding() else vm.setEmbedding(true)
                }) { Text(stringResource(R.string.book_companion_confirm)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmation = null }) {
                    Text(stringResource(R.string.book_companion_cancel))
                }
            }
        )
    }
}
