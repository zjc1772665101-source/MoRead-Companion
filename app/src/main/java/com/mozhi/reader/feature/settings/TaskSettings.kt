package com.mozhi.reader.feature.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.mozhi.reader.R
import com.mozhi.reader.ai.client.*
import com.mozhi.reader.ai.knowledge.MapBatchPolicy
import com.mozhi.reader.ai.knowledge.MapPreset
import com.mozhi.reader.ai.provider.ModelProtocolRoute
import com.mozhi.reader.ai.provider.ProviderProtocolPolicy
import com.mozhi.reader.core.database.entity.*
import com.mozhi.reader.ui.components.MoReadNumberRow
import com.mozhi.reader.ui.components.MoReadRow
import com.mozhi.reader.ui.components.MoReadSection
import com.mozhi.reader.ui.components.MoReadSegmented
import com.mozhi.reader.ui.components.MoReadSwitchRow
import kotlinx.serialization.json.*

private val MAP_SETTINGS_KEYS = setOf(
    AiTask.KEY_FOLLOW_READING,
    "mapPreset",
    "mapLimit",
    "mapChapters",
    "mapChars",
    "${AiTask.MAP.name}.model",
    "${AiTask.MAP.name}.effort",
    "${AiTask.BAND.name}.model",
    "${AiTask.BAND.name}.effort"
)

private data class MapTaskSnapshot(
    val follow: Boolean,
    val preset: MapPreset,
    val limit: Int,
    val batch: MapBatchPolicy,
    val mapModelId: Long?,
    val bandModelId: Long?
)

private fun readMapTaskSnapshot(context: Context): MapTaskSnapshot = MapTaskSnapshot(
    follow = AiTask.followReading(context),
    preset = MapPreset.from(AiTask.mapPreset(context)),
    limit = AiTask.mapLimit(context),
    batch = AiTask.mapBatch(context),
    mapModelId = AiTask.MAP.modelId(context),
    bandModelId = AiTask.BAND.modelId(context)
)

@Composable
private fun rememberAiTaskSnapshot(
    relevantKeys: Set<String>,
    read: (Context) -> MapTaskSnapshot
): MapTaskSnapshot {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences(AiTask.PREFS_NAME, Context.MODE_PRIVATE) }
    var snapshot by remember(context, relevantKeys) { mutableStateOf(read(context)) }
    DisposableEffect(prefs, context, relevantKeys) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key in relevantKeys) {
                snapshot = read(context)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        snapshot = read(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return snapshot
}

@Composable
private fun rememberMapTaskSnapshot(): MapTaskSnapshot =
    rememberAiTaskSnapshot(MAP_SETTINGS_KEYS, ::readMapTaskSnapshot)

@Composable
internal fun rememberFollowReading(): Boolean = rememberMapTaskSnapshot().follow

@Composable
internal fun rememberStoryMapModelId(): Long? = rememberMapTaskSnapshot().mapModelId

@Composable
internal fun rememberStoryMapSettingsSummary(): String {
    val snapshot = rememberMapTaskSnapshot()
    val presetLabel = mapPresetName(snapshot.preset)
    return stringResource(
        if (snapshot.follow) R.string.reading_map_summary_on else R.string.reading_map_summary_off,
        presetLabel
    )
}

@Composable
private fun rememberTaskRoutingSnapshot(task: AiTask): Pair<Long?, String?> {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences(AiTask.PREFS_NAME, Context.MODE_PRIVATE) }
    val keys = remember(task) {
        buildSet {
            add("${task.name}.model")
            add("${task.name}.effort")
            if (task == AiTask.BAND) add("${AiTask.MAP.name}.model")
        }
    }
    var state by remember(context, task) {
        mutableStateOf(
            (task.modelId(context) ?: if (task == AiTask.BAND) AiTask.MAP.modelId(context) else null) to
                task.effort(context)
        )
    }
    DisposableEffect(prefs, context, task, keys) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key in keys) {
                state = (task.modelId(context) ?: if (task == AiTask.BAND) AiTask.MAP.modelId(context) else null) to
                    task.effort(context)
            }
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        state = (task.modelId(context) ?: if (task == AiTask.BAND) AiTask.MAP.modelId(context) else null) to
            task.effort(context)
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return state
}

internal data class TaskRoutingHelper(
    val providers: Map<Long, AiProviderEntity>,
    val models: List<AiModelEntity>
) {
    fun model(id: Long?): AiModelEntity? = models.firstOrNull { it.id == id }

    fun fallback(context: Context, state: SettingsUiState, task: AiTask): Long? = when {
        task == AiTask.BAND -> AiTask.MAP.modelId(context) ?: state.assignments[task.role]
        task.role == ModelRole.PROACTIVE_ANNOTATION ->
            state.assignments[task.role] ?: state.assignments[ModelRole.CHEAP]
        else -> state.assignments[task.role]
    }

    fun inheritedEffort(m: AiModelEntity?): String? = m?.let {
        configuredEffort(it.extraJson) ?: providers[it.providerId]?.let { p -> configuredEffort(p.extraJson) }
    }

    fun isResponses(m: AiModelEntity?): Boolean = m?.let {
        providers[it.providerId]?.let { p ->
            (ProviderProtocolPolicy.route(p, it) as? ModelProtocolRoute.Chat)?.dialect
        }
    } == ApiDialect.OPENAI_RESPONSES
}

internal fun taskRoutingHelper(state: SettingsUiState): TaskRoutingHelper {
    val providers = state.providers.associateBy { it.id }
    val models = state.models.filter { m ->
        m.type == AiModelType.CHAT && providers[m.providerId]?.let { ProviderProtocolPolicy.isSupported(it, m) } == true
    }
    return TaskRoutingHelper(providers, models)
}

internal fun SettingsUiState.resolvedStoryMapModelName(mapId: Long?): String? {
    val helper = taskRoutingHelper(this)
    return helper.model(mapId ?: assignments[ModelRole.CHEAP])?.modelName
}

@Composable
internal fun effortName(value: String?): String = when (value) {
    "none" -> stringResource(R.string.ai_none)
    else -> ReasoningEffort.fromWire(value)?.label() ?: stringResource(R.string.ai_default)
}

@Composable
private fun mapPresetName(preset: MapPreset): String = stringResource(when (preset) {
    MapPreset.FINE -> R.string.map_preset_fine
    MapPreset.BALANCED -> R.string.map_preset_balanced
    MapPreset.FAST -> R.string.map_preset_fast
    MapPreset.CUSTOM -> R.string.map_preset_custom
})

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
    val effort = rememberTaskRoutingSnapshot(task).second
    val inherited = configuredEffort(model.extraJson) ?: configuredEffort(provider.extraJson)
    val route = ProviderProtocolPolicy.route(provider, model)
    Box(Modifier.padding(start = 16.dp, end = 16.dp, bottom = 10.dp)) {
        EffortField(effort, stringResource(R.string.ai_follow, effortName(inherited)),
            (route as? ModelProtocolRoute.Chat)?.dialect == ApiDialect.OPENAI_RESPONSES) {
            task.save(context, null, it)
        }
    }
}

@Composable
internal fun StoryMapFollowSwitchRow(
    state: SettingsUiState,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val snapshot = rememberMapTaskSnapshot()
    val helper = remember(state.providers, state.models) { taskRoutingHelper(state) }
    val model = helper.model(snapshot.mapModelId ?: state.assignments[ModelRole.CHEAP])
    MoReadSwitchRow(
        title = stringResource(R.string.reading_setup_map),
        checked = snapshot.follow,
        onCheckedChange = { AiTask.setFollowReading(context, it) },
        modifier = modifier,
        subtitle = if (model == null) stringResource(R.string.reading_setup_missing)
            else stringResource(R.string.reading_setup_map_hint, model.modelName),
        enabled = model != null || snapshot.follow,
        subtitleMaxLines = 4
    )
}

@Composable
private fun MapBatchNumberControls(
    effective: MapBatchPolicy,
    onChange: (limit: Int, chapters: Int, chars: Int) -> Unit
) {
    MoReadNumberRow(
        title = stringResource(R.string.map_parallel),
        subtitle = stringResource(R.string.map_parallel_hint),
        value = effective.maxParallel,
        range = 1..AiTask.MAP_MAX,
        onValueChange = { value -> value?.let { onChange(it, effective.chapters, effective.chars) } }
    )
    MoReadNumberRow(
        title = stringResource(R.string.map_chapter_limit),
        value = effective.chapters,
        range = AiTask.MAP_CHAPTERS,
        onValueChange = { value -> value?.let { onChange(effective.maxParallel, it, effective.chars) } }
    )
    MoReadNumberRow(
        title = stringResource(R.string.map_char_limit),
        value = effective.chars,
        range = AiTask.MAP_CHARS,
        step = 1000,
        onValueChange = { value -> value?.let { onChange(effective.maxParallel, effective.chapters, it) } }
    )
    Text(
        stringResource(R.string.map_adaptive_budget),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
internal fun StoryMapSettingsContent(
    state: SettingsUiState,
    follow: Boolean,
    onFollowChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    val snapshot = rememberMapTaskSnapshot()
    val helper = remember(state.providers, state.models) { taskRoutingHelper(state) }
    val model = helper.model(snapshot.mapModelId ?: state.assignments[ModelRole.CHEAP])
    val effective = snapshot.preset.policy(snapshot.batch, snapshot.limit)
    var advanced by rememberSaveable { mutableStateOf(false) }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        MoReadSwitchRow(
            title = stringResource(R.string.reading_setup_map),
            checked = follow,
            onCheckedChange = onFollowChange,
            subtitle = if (model == null) stringResource(R.string.reading_setup_missing)
                else stringResource(R.string.reading_setup_map_hint, model.modelName),
            enabled = model != null || follow,
            subtitleMaxLines = 4
        )
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.map_preset_title), style = MaterialTheme.typography.titleSmall)
            val presetLabels = MapPreset.entries.associateWith { mapPresetName(it) }
            MoReadSegmented(
                options = MapPreset.entries,
                selected = snapshot.preset,
                onSelect = { AiTask.setMapPreset(context, it.value) },
                label = presetLabels::getValue
            )
        }
        TextButton(onClick = { advanced = !advanced }) {
            Text(
                stringResource(
                    if (advanced) R.string.reading_map_advanced_hide else R.string.reading_map_advanced_show
                )
            )
        }
        if (advanced) {
            TaskOverrideRow(AiTask.MAP, state, stringResource(AiTask.MAP.title))
            TaskOverrideRow(AiTask.BAND, state, stringResource(AiTask.BAND.title))
            MapBatchNumberControls(effective = effective) { limit, chapters, chars ->
                AiTask.setMapLimit(context, limit)
                AiTask.setMapBatch(context, chapters, chars)
                AiTask.setMapPreset(context, MapPreset.CUSTOM.value)
            }
        }
    }
}

@Composable
internal fun StoryMapSettingsDialog(
    state: SettingsUiState,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val snapshot = rememberMapTaskSnapshot()
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Box(
                modifier = Modifier
                    .matchParentSize()
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClickLabel = stringResource(android.R.string.cancel),
                        onClick = onDismiss
                    )
            )
            Box(
                modifier = Modifier
                    .safeDrawingPadding()
                    .imePadding()
                    .padding(horizontal = 20.dp, vertical = 24.dp),
                contentAlignment = Alignment.Center
            ) {
                Surface(
                    modifier = Modifier
                        .widthIn(max = 460.dp)
                        .fillMaxWidth()
                        .heightIn(max = 640.dp)
                        .pointerInput(Unit) { detectTapGestures {} },
                    shape = RoundedCornerShape(24.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    tonalElevation = 6.dp
                ) {
                    Column(modifier = Modifier.padding(20.dp)) {
                        Text(
                            stringResource(R.string.reading_map_settings_title),
                            style = MaterialTheme.typography.headlineSmall
                        )
                        Spacer(Modifier.height(12.dp))
                        Column(
                            modifier = Modifier
                                .weight(1f, fill = false)
                                .verticalScroll(rememberScrollState())
                        ) {
                            StoryMapSettingsContent(
                                state = state,
                                follow = snapshot.follow,
                                onFollowChange = { AiTask.setFollowReading(context, it) }
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.End
                        ) {
                            TextButton(onClick = onDismiss) {
                                Text(stringResource(R.string.reading_map_done))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
internal fun TaskOverrideRow(
    task: AiTask,
    state: SettingsUiState,
    title: String,
    modifier: Modifier = Modifier
) {
    val context = LocalContext.current
    var editing by remember { mutableStateOf(false) }
    val helper = remember(state.providers, state.models) { taskRoutingHelper(state) }
    val (modelId, effort) = rememberTaskRoutingSnapshot(task)
    val effectiveModel = helper.model(modelId ?: helper.fallback(context, state, task))
    val missing = stringResource(R.string.ai_missing)
    val subtitle = if (effectiveModel == null) {
        missing
    } else {
        effectiveModel.modelName + " · " +
            if (effort == null) stringResource(R.string.ai_follow, effortName(helper.inheritedEffort(effectiveModel)))
            else effortName(effort)
    }
    MoReadRow(
        title = title,
        subtitle = subtitle,
        modifier = modifier,
        onClick = { editing = true }
    )
    if (editing) {
        TaskOverrideDialog(
            task = task,
            state = state,
            includeMapPreset = false,
            onDismiss = { editing = false }
        )
    }
}

internal data class RoutingDialogAssignment(
    val title: String,
    val selectedId: Long?,
    val inheritedId: Long?,
    val followLabel: String,
    val modelImpact: String?,
    val onAssign: ((Long?, () -> Unit) -> Unit)?
)

@Composable
internal fun TaskOverrideDialog(
    task: AiTask?,
    state: SettingsUiState,
    includeMapPreset: Boolean,
    assignment: RoutingDialogAssignment? = null,
    onDismiss: () -> Unit
) {
    val context = LocalContext.current
    val helper = remember(state.providers, state.models) { taskRoutingHelper(state) }
    val missing = stringResource(R.string.ai_missing)
    var id by remember(task) { mutableStateOf(if (assignment == null) task?.modelId(context) else assignment.selectedId) }
    var effort by remember(task) { mutableStateOf(task?.effort(context)) }
    var limit by remember(task) { mutableIntStateOf(AiTask.mapLimit(context)) }
    var batch by remember(task) { mutableStateOf(AiTask.mapBatch(context)) }
    var preset by remember(task) { mutableStateOf(MapPreset.from(AiTask.mapPreset(context))) }
    var parameters by remember(task) { mutableStateOf(false) }
    val inheritedId = if (assignment != null) assignment.inheritedId else task?.let { helper.fallback(context, state, it) }
    val m = helper.model(id ?: inheritedId)
    val responses = helper.isResponses(m)
    fun save(modelId: Long?, reasoning: String?) {
        if (assignment?.onAssign != null) {
            val saveEffort: () -> Unit = {
                if (task != null && reasoning != task.effort(context)) task.save(context, null, reasoning)
            }
            if (modelId == assignment.selectedId) saveEffort() else assignment.onAssign.invoke(modelId, saveEffort)
        } else {
            task?.save(context, modelId, reasoning)
        }
        if (includeMapPreset && task == AiTask.MAP) {
            if (preset == MapPreset.CUSTOM) {
                AiTask.setMapLimit(context, limit)
                AiTask.setMapBatch(context, batch.chapters, batch.chars)
            }
            AiTask.setMapPreset(context, preset.value)
        }
        onDismiss()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(assignment?.title ?: stringResource(requireNotNull(task).title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val follow = assignment?.followLabel ?: stringResource(
                    R.string.ai_task_inherit,
                    helper.model(inheritedId)?.modelName ?: missing
                )
                SettingChoiceField(
                    stringResource(R.string.ai_task_model),
                    if (id == null) follow else m?.modelName ?: if (assignment == null) missing
                    else stringResource(R.string.ai_routing_invalid),
                    id?.toString().orEmpty(),
                    listOf(SettingChoice("", follow, "")) + helper.models.map {
                        val provider = helper.providers[it.providerId]?.name.orEmpty()
                        if (assignment == null) SettingChoice(it.id.toString(), it.modelName, provider)
                        else SettingChoice(it.id.toString(), it.modelName, provider, it.type.icon(), modelBrand(it.modelName))
                    },
                    { id = it.toLongOrNull() }
                )
                if (task != null) {
                    EffortField(effort, stringResource(R.string.ai_follow, effortName(helper.inheritedEffort(m))), responses) {
                        effort = it
                    }
                } else {
                    Text(stringResource(R.string.ai_routing_batch_effort), style = MaterialTheme.typography.bodySmall)
                }
                if (assignment != null && task != null && task != AiTask.CHAT && (id != null || effort != null)) {
                    TextButton(onClick = { save(null, null) }) {
                        Text(stringResource(R.string.ai_routing_reset))
                    }
                }
                if (includeMapPreset && task == AiTask.MAP) {
                    val effective = preset.policy(batch, limit)
                    SettingChoiceField(
                        stringResource(R.string.map_preset_title),
                        mapPresetName(preset),
                        preset.value,
                        MapPreset.entries.map { SettingChoice(it.value, mapPresetName(it), "") },
                        { preset = MapPreset.from(it) }
                    )
                    TextButton(onClick = { parameters = !parameters }) {
                        Text(stringResource(if (parameters) R.string.map_hide_parameters else R.string.map_show_parameters))
                    }
                    if (parameters) {
                        MapBatchNumberControls(effective = effective) { nextLimit, nextChapters, nextChars ->
                            batch = effective.copy(chapters = nextChapters, chars = nextChars)
                            limit = nextLimit
                            preset = MapPreset.CUSTOM
                        }
                    }
                }
                val hint = assignment?.modelImpact ?: if (assignment == null) stringResource(R.string.ai_task_hint) else null
                if (hint != null) Text(hint, style = MaterialTheme.typography.bodySmall)
            }
        },
        confirmButton = {
            TextButton(enabled = (id == null || m != null) && (effort != "none" || responses), onClick = { save(id, effort) }) {
                Text(stringResource(android.R.string.ok))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(android.R.string.cancel)) }
        }
    )
}

@Composable
internal fun TaskSettings(state: SettingsUiState) {
    val context = LocalContext.current
    var more by rememberSaveable { mutableStateOf(false) }
    var editing by remember { mutableStateOf<AiTask?>(null) }
    val helper = remember(state.providers, state.models) { taskRoutingHelper(state) }
    val missing = stringResource(R.string.ai_missing)
    MoReadSection(title = stringResource(R.string.ai_tasks)) {
        AiTask.entries.filterNot { it.assignedByRole }.take(if (more) AiTask.entries.size else 5).forEach { task ->
            val (modelId, effort) = rememberTaskRoutingSnapshot(task)
            val m = helper.model(modelId ?: helper.fallback(context, state, task))
            Surface(onClick = { editing = task }, color = Color.Transparent, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
                    Text(stringResource(task.title), style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (m == null) missing else m.modelName + " · " +
                            (if (effort == null) stringResource(R.string.ai_follow, effortName(helper.inheritedEffort(m))) else effortName(effort)),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        TextButton(onClick = { more = !more }) { Text(stringResource(R.string.ai_task_more) + if (more) " −" else " +") }
    }
    editing?.let { task ->
        TaskOverrideDialog(
            task = task,
            state = state,
            includeMapPreset = true,
            onDismiss = { editing = null }
        )
    }
}
