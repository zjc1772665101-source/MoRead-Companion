package com.mozhi.reader.feature.settings

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.mozhi.reader.R
import com.mozhi.reader.ai.client.*
import com.mozhi.reader.ai.provider.ProviderProtocolPolicy
import com.mozhi.reader.core.database.entity.*
import com.mozhi.reader.ui.components.MoReadSection
import kotlinx.serialization.json.*

@Composable
private fun effortName(value: String?): String = when (value) {
    "none" -> stringResource(R.string.ai_none)
    else -> ReasoningEffort.fromWire(value)?.label() ?: stringResource(R.string.ai_default)
}

@Composable
private fun EffortField(value: String?, inherit: String, responses: Boolean, change: (String?) -> Unit) {
    val choices = buildList {
        add(SettingChoice("", inherit, ""))
        add(SettingChoice("default", stringResource(R.string.ai_default), ""))
        if (responses) add(SettingChoice("none", stringResource(R.string.ai_none), stringResource(R.string.ai_none_hint)))
        ReasoningEffort.entries.forEach { add(SettingChoice(it.wire, it.label(), "")) }
    }
    SettingChoiceField(stringResource(R.string.ai_effort), if (value == null) inherit else effortName(value),
        value.orEmpty(), choices, { change(it.ifEmpty { null }) }, icon = Icons.Outlined.Psychology)
}

@Composable
internal fun ModelEffortField(json: String, provider: String, dialect: ApiDialect, change: (String) -> Unit) {
    EffortField(configuredEffort(json), stringResource(R.string.ai_provider_follow, effortName(configuredEffort(provider))),
        dialect == ApiDialect.OPENAI_RESPONSES) { choice ->
        val root = runCatching { AiJson.parseToJsonElement(json.ifBlank { "{}" }).jsonObject }.getOrNull()
        if (root != null) change(JsonObject(if (choice == null) root - "reasoning" else root + ("reasoning" to JsonPrimitive(choice))).toString())
    }
}

@Composable
internal fun RoleEffort(task: AiTask, model: AiModelEntity, provider: AiProviderEntity) {
    val context = LocalContext.current
    var effort by remember(task, model.id) { mutableStateOf(task.effort(context)) }
    val inherited = configuredEffort(model.extraJson) ?: configuredEffort(provider.extraJson)
    val route = ProviderProtocolPolicy.route(provider, model)
    Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp)) {
        EffortField(effort, stringResource(R.string.ai_follow, effortName(inherited)),
            (route as? com.mozhi.reader.ai.provider.ModelProtocolRoute.Chat)?.dialect == ApiDialect.OPENAI_RESPONSES) {
            task.save(context, null, it)
            effort = it
        }
    }
}

@Composable
internal fun TaskSettings(state: SettingsUiState) {
    val context = LocalContext.current
    var more by rememberSaveable { mutableStateOf(false) }
    var editing by remember { mutableStateOf<AiTask?>(null) }
    val providers = state.providers.associateBy { it.id }
    val models = state.models.filter { m -> m.type == AiModelType.CHAT &&
        providers[m.providerId]?.let { ProviderProtocolPolicy.isSupported(it, m) } == true }
    fun model(id: Long?) = models.firstOrNull { it.id == id }
    fun fallback(task: AiTask) = when {
        task == AiTask.BAND -> AiTask.MAP.modelId(context) ?: state.assignments[task.role]
        task.role == ModelRole.PROACTIVE_ANNOTATION -> state.assignments[task.role] ?: state.assignments[ModelRole.CHEAP]
        else -> state.assignments[task.role]
    }
    fun inherited(m: AiModelEntity?) = m?.let { configuredEffort(it.extraJson)
        ?: providers[it.providerId]?.let { p -> configuredEffort(p.extraJson) } }
    val missing = stringResource(R.string.ai_missing)
    MoReadSection(title = stringResource(R.string.ai_tasks)) {
        AiTask.entries.filterNot { it.assignedByRole }.take(if (more) AiTask.entries.size else 5).forEach { task ->
            val m = model(task.modelId(context) ?: fallback(task))
            val effort = task.effort(context)
            Surface(onClick = { editing = task }, color = androidx.compose.ui.graphics.Color.Transparent,
                modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Text(stringResource(task.title), style = MaterialTheme.typography.titleSmall)
                    Text(if (m == null) missing else m.modelName + " · " +
                        (if (effort == null) stringResource(R.string.ai_follow, effortName(inherited(m))) else effortName(effort)),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        TextButton(onClick = { more = !more }) { Text(stringResource(R.string.ai_task_more) + if (more) " −" else " +") }
    }
    editing?.let { task ->
        var id by remember(task) { mutableStateOf(task.modelId(context)) }
        var effort by remember(task) { mutableStateOf(task.effort(context)) }
        var limit by remember(task) { mutableIntStateOf(AiTask.mapLimit(context)) }
        var batch by remember(task) { mutableStateOf(AiTask.mapBatch(context)) }
        val m = model(id ?: fallback(task))
        val responses = m?.let { providers[it.providerId]?.let { p ->
            (ProviderProtocolPolicy.route(p, it) as? com.mozhi.reader.ai.provider.ModelProtocolRoute.Chat)?.dialect
        } } == ApiDialect.OPENAI_RESPONSES
        AlertDialog(onDismissRequest = { editing = null }, title = { Text(stringResource(task.title)) },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    val follow = stringResource(R.string.ai_task_inherit, model(fallback(task))?.modelName ?: missing)
                    SettingChoiceField(stringResource(R.string.ai_task_model), if (id == null) follow else m?.modelName ?: missing,
                        id?.toString().orEmpty(), listOf(SettingChoice("", follow, "")) + models.map {
                            SettingChoice(it.id.toString(), it.modelName, providers[it.providerId]?.name.orEmpty())
                        }, { id = it.toLongOrNull() })
                    EffortField(effort, stringResource(R.string.ai_follow, effortName(inherited(m))), responses) { effort = it }
                    if (task == AiTask.MAP) {
                        com.mozhi.reader.ui.components.MoReadNumberRow(
                            title = stringResource(R.string.map_parallel), subtitle = stringResource(R.string.map_parallel_hint),
                            value = limit, range = 1..AiTask.MAP_MAX, onValueChange = { it?.let { n -> limit = n } })
                        com.mozhi.reader.ui.components.MoReadNumberRow(
                            title = stringResource(R.string.map_chapter_limit), value = batch.chapters, range = AiTask.MAP_CHAPTERS,
                            onValueChange = { it?.let { n -> batch = batch.copy(chapters = n) } })
                        com.mozhi.reader.ui.components.MoReadNumberRow(
                            title = stringResource(R.string.map_char_limit), value = batch.chars, range = AiTask.MAP_CHARS,
                            step = 1000, onValueChange = { it?.let { n -> batch = batch.copy(chars = n) } })
                        Text(stringResource(R.string.map_batch_budget), style = MaterialTheme.typography.bodySmall)
                    }
                    Text(stringResource(R.string.ai_task_hint), style = MaterialTheme.typography.bodySmall)
                }
            }, confirmButton = {
                TextButton(enabled = effort != "none" || responses, onClick = {
                    task.save(context, id, effort)
                    if (task == AiTask.MAP) {
                        AiTask.setMapLimit(context, limit)
                        AiTask.setMapBatch(context, batch.chapters, batch.chars)
                    }
                    editing = null
                }) { Text(stringResource(android.R.string.ok)) }
            }, dismissButton = {
                TextButton(onClick = { editing = null }) { Text(stringResource(android.R.string.cancel)) }
            })
    }
}
