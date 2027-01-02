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
import androidx.compose.material.icons.outlined.AutoAwesome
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
import com.mozhi.reader.ai.acp.accepts
import com.mozhi.reader.ai.acp.overrideWith
import com.mozhi.reader.ai.client.*
import com.mozhi.reader.ai.knowledge.MapBatchPolicy
import com.mozhi.reader.ai.knowledge.MapPreset
import com.mozhi.reader.ai.provider.ModelProtocolRoute
import com.mozhi.reader.ai.provider.ProviderProtocolPolicy
import com.mozhi.reader.core.acp.AcpBookConfigOverride
import com.mozhi.reader.core.acp.AcpBookRouteKey
import com.mozhi.reader.core.acp.displayLabel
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
    taskSources.resolve(ModelRole.CHEAP, AiTask.MAP, assignments)?.let { resolved ->
        if (resolved.modelCorrupt) return null
        val name = taskSources.profiles[resolved.route] ?: return null
        val model = resolved.modelOverride ?: taskSources.profileModels[resolved.route]
        return model?.let { "$name · ${it.displayLabel()}" } ?: name
    }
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
private fun EffortField(value: String?, inherit: String, responses: Boolean, agent: Boolean = false, change: (String?) -> Unit) {
    val choices = buildList {
        add(SettingChoice("", inherit, ""))
        if (!agent) add(SettingChoice("default", stringResource(R.string.ai_default), ""))
        if (responses) add(SettingChoice("none", stringResource(R.string.ai_none), stringResource(R.string.ai_none_hint)))
        ReasoningEffort.entries.forEach { add(SettingChoice(it.wire, it.label(), "")) }
    }
    SettingChoiceField(stringResource(R.string.ai_effort), if (value == null || (agent && value == "default")) inherit else effortName(value),
        value.takeUnless { agent && it == "default" }.orEmpty(), choices, { change(it.ifEmpty { null }) }, icon = Icons.Outlined.Psychology)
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
    val model = state.resolvedStoryMapModelName(snapshot.mapModelId)
    MoReadSwitchRow(
        title = stringResource(R.string.reading_setup_map),
        checked = snapshot.follow,
        onCheckedChange = { AiTask.setFollowReading(context, it) },
        modifier = modifier,
        subtitle = if (model == null) stringResource(R.string.reading_setup_missing)
            else stringResource(R.string.reading_setup_map_hint, model),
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
    modifier: Modifier = Modifier,
    onProbeAcpModels: (AcpBookRouteKey, Boolean) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current
    val snapshot = rememberMapTaskSnapshot()
    val model = state.resolvedStoryMapModelName(snapshot.mapModelId)
    val effective = snapshot.preset.policy(snapshot.batch, snapshot.limit)
    var advanced by rememberSaveable { mutableStateOf(false) }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(12.dp)) {
        MoReadSwitchRow(
            title = stringResource(R.string.reading_setup_map),
            checked = follow,
            onCheckedChange = onFollowChange,
            subtitle = if (model == null) stringResource(R.string.reading_setup_missing)
                else stringResource(R.string.reading_setup_map_hint, model),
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
            TaskOverrideRow(AiTask.MAP, state, stringResource(AiTask.MAP.title), onProbeAcpModels = onProbeAcpModels)
            TaskOverrideRow(AiTask.BAND, state, stringResource(AiTask.BAND.title), onProbeAcpModels = onProbeAcpModels)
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
    onDismiss: () -> Unit,
    onProbeAcpModels: (AcpBookRouteKey, Boolean) -> Unit = { _, _ -> }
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
                                onFollowChange = { AiTask.setFollowReading(context, it) },
                                onProbeAcpModels = onProbeAcpModels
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
    modifier: Modifier = Modifier,
    onProbeAcpModels: (AcpBookRouteKey, Boolean) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current
    var editing by remember { mutableStateOf(false) }
    val helper = remember(state.providers, state.models) { taskRoutingHelper(state) }
    val (modelId, effort) = rememberTaskRoutingSnapshot(task)
    val effectiveModel = helper.model(modelId ?: helper.fallback(context, state, task))
    val missing = stringResource(R.string.ai_missing)
    val resolution = state.taskSources.resolve(task.role, task, state.assignments)
    val subtitle = if (resolution != null) {
        if (resolution.modelCorrupt) {
            stringResource(R.string.ai_routing_invalid)
        } else {
            state.taskSources.profiles[resolution.route]?.let { agentName ->
                val base = stringResource(R.string.acp_task_profile_label, agentName)
                val model = resolution.modelOverride ?: state.taskSources.profileModels[resolution.route]
                model?.let { "$base · ${it.displayLabel()}" } ?: base
            } ?: stringResource(R.string.ai_routing_invalid)
        }
    } else if (effectiveModel == null) {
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
            onDismiss = { editing = false },
            onProbeAcpModels = onProbeAcpModels
        )
    }
}

internal data class RoutingDialogAssignment(
    val title: String,
    val selectedId: Long?,
    val inheritedId: Long?,
    val followLabel: String,
    val modelImpact: String?,
    val onAssign: ((Long?, () -> Unit) -> Unit)?,
    val role: ModelRole? = null
)

@Composable
internal fun TaskOverrideDialog(
    task: AiTask?,
    state: SettingsUiState,
    includeMapPreset: Boolean,
    assignment: RoutingDialogAssignment? = null,
    onDismiss: () -> Unit,
    onProbeAcpModels: (AcpBookRouteKey, Boolean) -> Unit = { _, _ -> }
) {
    val context = LocalContext.current
    val helper = remember(state.providers, state.models) { taskRoutingHelper(state) }
    val missing = stringResource(R.string.ai_missing)
    val role = assignment?.role ?: requireNotNull(task).role
    val sourceKey = AcpTaskRoutes.key(role, task)
    val modelKey = AcpTaskRoutes.modelKey(role, task)
    val bound = state.taskSources.bound[sourceKey]
    val rawBoundModel = state.taskSources.boundModels[modelKey]
    val initialApiId = if (assignment == null) task?.modelId(context) else assignment.selectedId
    var acp by remember(sourceKey, bound) { mutableStateOf(bound) }
    var id by remember(sourceKey) { mutableStateOf(initialApiId) }
    val parentResolution = state.taskSources.resolve(role, task, state.assignments, exclude = sourceKey, excludeModel = modelKey)
    val parentRoute = parentResolution?.route
    val initialEffectiveRoute = bound ?: parentRoute.takeIf { initialApiId == null }
    val matchingBoundModel = rawBoundModel?.takeIf { !with(AcpTaskRoutes) { it.isCorrupt() } && it.route == initialEffectiveRoute }?.override
    val boundModelCorrupt = rawBoundModel != null && with(AcpTaskRoutes) { rawBoundModel.isCorrupt() }
    var acpModel by remember(sourceKey, bound, rawBoundModel) { mutableStateOf(matchingBoundModel) }
    var acpModelCorrupt by remember(sourceKey, bound, rawBoundModel) { mutableStateOf(boundModelCorrupt) }
    val selectedRoute = acp ?: parentRoute.takeIf { id == null }
    val activeProbe = selectedRoute?.takeIf { it in state.taskSources.profiles }?.let { state.acpModelProbes[it] }
    var effort by remember(task) { mutableStateOf(task?.effort(context)) }
    var limit by remember(task) { mutableIntStateOf(AiTask.mapLimit(context)) }
    var batch by remember(task) { mutableStateOf(AiTask.mapBatch(context)) }
    var preset by remember(task) { mutableStateOf(MapPreset.from(AiTask.mapPreset(context))) }
    var parameters by remember(task) { mutableStateOf(false) }
    var effortOpen by remember(task) { mutableStateOf(effort != null && effort != "default") }
    val inheritedId = if (assignment != null) assignment.inheritedId else task?.let { helper.fallback(context, state, it) }
    val m = helper.model(id ?: inheritedId)
    val responses = helper.isResponses(m)
    LaunchedEffect(selectedRoute, selectedRoute != null && selectedRoute in state.taskSources.profiles) {
        if (selectedRoute != null && selectedRoute in state.taskSources.profiles) {
            onProbeAcpModels(selectedRoute, false)
        }
    }
    fun save(
        modelId: Long?,
        reasoning: String?,
        source: AcpBookRouteKey? = acp,
        nextAcpModel: AcpBookConfigOverride? = if (selectedRoute != null) acpModel else null,
        updateModelOverride: Boolean = true
    ) {
        val nextEffectiveRoute = source ?: parentRoute.takeIf { modelId == null }
        fun saved() {
            val changed = task?.takeIf { assignment?.onAssign == null || reasoning != it.effort(context) }
            AcpTaskRoutes.save(
                context = context,
                key = sourceKey,
                route = source,
                task = changed,
                apiId = if (source != null) changed?.modelId(context) else modelId,
                effort = reasoning,
                modelKey = modelKey,
                effectiveRoute = nextEffectiveRoute,
                modelOverride = nextAcpModel?.takeIf { nextEffectiveRoute != null },
                updateModelOverride = updateModelOverride
            )
            onDismiss()
        }
        if (includeMapPreset && task == AiTask.MAP) {
            if (preset == MapPreset.CUSTOM) {
                AiTask.setMapLimit(context, limit)
                AiTask.setMapBatch(context, batch.chapters, batch.chars)
            }
            AiTask.setMapPreset(context, preset.value)
        }
        if (source == null && assignment?.onAssign != null && modelId != assignment.selectedId)
            assignment.onAssign.invoke(modelId, ::saved)
        else saved()
    }
    val candidateRoutes = if (acp != null) state.taskSources.bound + (sourceKey to acp!!) else state.taskSources.bound - sourceKey
    val candidateModelBindings = when {
        selectedRoute == null || (acpModel == null && !acpModelCorrupt) -> state.taskSources.boundModels - modelKey
        acpModelCorrupt -> state.taskSources.boundModels + (modelKey to AcpTaskRoutes.CORRUPT_MODEL_BINDING)
        else -> state.taskSources.boundModels + (modelKey to com.mozhi.reader.core.acp.AcpTaskModelBinding(selectedRoute, acpModel!!))
    }
    val candidateApiRoles = if (assignment?.role != null && acp == null) {
        if (id != null) state.assignments + (assignment.role to id) else state.assignments - assignment.role
    } else state.assignments
    val candidateResolution = AcpTaskRoutes.resolve(
        role = role,
        task = task,
        routes = candidateRoutes,
        modelBindings = candidateModelBindings,
        apiRoles = candidateApiRoles,
        apiTask = { t ->
            if (assignment == null && t == task && acp == null) id
            else state.taskSources.taskModels[t]
        }
    )
    val inheritedCorrupt = candidateResolution?.modelCorrupt == true
    val effectiveCorrupt = acpModelCorrupt || inheritedCorrupt
    val subModelUnavailable = selectedRoute != null && acpModel != null &&
        activeProbe?.loaded == true && activeProbe.errorRes == null &&
        activeProbe.option?.accepts(acpModel!!) != true
    val canSaveSubModel = selectedRoute == null || (!effectiveCorrupt && !subModelUnavailable)
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(assignment?.title ?: stringResource(requireNotNull(task).title)) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                val follow = parentRoute?.let {
                    stringResource(R.string.ai_routing_follow, state.taskSources.profiles[it] ?: missing)
                } ?: assignment?.followLabel ?: stringResource(
                    R.string.ai_task_inherit,
                    helper.model(inheritedId)?.modelName ?: missing
                )
                SettingChoiceField(
                    stringResource(R.string.ai_task_model),
                    if (acp != null) acp?.let { state.taskSources.profiles[it] }?.let { stringResource(R.string.acp_task_profile_label, it) }
                        ?: stringResource(R.string.ai_routing_invalid)
                    else if (id == null) follow else m?.modelName ?: if (assignment == null) missing
                    else stringResource(R.string.ai_routing_invalid),
                    acp?.let { "acp:" + it.profileId }.orEmpty().ifEmpty { id?.toString().orEmpty() },
                    listOf(SettingChoice("", follow, "")) + state.taskSources.profiles.map { (route, name) ->
                        SettingChoice("acp:" + route.profileId, name, listOfNotNull(state.taskSources.connectionNames[route.connectionId], "ACP").joinToString(" · "))
                    } + helper.models.map {
                        val provider = helper.providers[it.providerId]?.name.orEmpty()
                        if (assignment == null) SettingChoice(it.id.toString(), it.modelName, provider)
                        else SettingChoice(it.id.toString(), it.modelName, provider, it.type.icon(), modelBrand(it.modelName))
                    },
                    { choice ->
                        val nextAcp = if (choice.startsWith("acp:")) state.taskSources.profiles.keys.firstOrNull { it.profileId == choice.removePrefix("acp:") } else null
                        val nextId = choice.toLongOrNull()
                        val nextRoute = nextAcp ?: parentRoute.takeIf { nextId == null }
                        if (nextRoute != selectedRoute) {
                            acpModel = null
                            acpModelCorrupt = false
                        }
                        acp = nextAcp
                        id = nextId
                        if (nextAcp != null && bound != nextAcp) effort = null
                    }
                )
                if (selectedRoute != null && selectedRoute in state.taskSources.profiles) {
                    val agentDefaultName = if (acp == null && parentResolution?.modelOverride != null) {
                        parentResolution.modelOverride.displayLabel()
                    } else {
                        state.taskSources.profileModels[selectedRoute]?.displayLabel()
                            ?: activeProbe?.option?.let { opt ->
                                opt.choices.find { it.value == opt.currentValue }
                                    ?.let { it.name.ifBlank { it.value } }
                                    ?: opt.currentValue?.takeIf(String::isNotBlank)
                            }
                    }
                    val defaultSubModelLabel = when {
                        acp == null && parentResolution?.modelOverride != null ->
                            stringResource(R.string.ai_routing_follow, parentResolution.modelOverride.displayLabel())
                        !agentDefaultName.isNullOrBlank() ->
                            stringResource(R.string.acp_task_submodel_agent_default_named, agentDefaultName)
                        else -> stringResource(R.string.acp_task_agent_default)
                    }
                    val option = activeProbe?.option?.takeIf { it.choices.isNotEmpty() }
                    val selectedSubModel = acpModel
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (option != null) {
                            val distinctChoices = remember(option.choices) { option.choices.distinctBy { it.value } }
                            val selectedLabel = when {
                                acpModelCorrupt -> stringResource(R.string.ai_routing_invalid)
                                selectedSubModel == null -> defaultSubModelLabel
                                option.accepts(selectedSubModel) -> distinctChoices.find { it.value == selectedSubModel.value }
                                    ?.let { it.name.ifBlank { it.value } } ?: selectedSubModel.displayLabel()
                                else -> selectedSubModel.displayLabel()
                            }
                            SettingChoiceField(
                                title = stringResource(R.string.acp_task_submodel_title),
                                value = selectedLabel,
                                selected = selectedSubModel?.value.orEmpty(),
                                choices = listOf(SettingChoice("", defaultSubModelLabel, "", Icons.Outlined.AutoAwesome)) +
                                    distinctChoices.map { choice ->
                                        val label = choice.name.ifBlank { choice.value }
                                        SettingChoice(
                                            key = choice.value,
                                            title = label,
                                            subtitle = choice.description.orEmpty(),
                                            icon = Icons.Outlined.AutoAwesome,
                                            brand = modelBrand(label) ?: modelBrand(choice.value)
                                        )
                                    },
                                onSelect = { picked ->
                                    acpModelCorrupt = false
                                    acpModel = if (picked.isEmpty()) null else option.overrideWith(picked)
                                },
                                icon = Icons.Outlined.AutoAwesome,
                                brand = selectedSubModel?.let { modelBrand(it.displayLabel()) ?: modelBrand(it.value) }
                            )
                            if (effectiveCorrupt || subModelUnavailable) {
                                Text(
                                    stringResource(R.string.acp_task_submodel_unavailable),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                                if (acpModelCorrupt || subModelUnavailable) {
                                    TextButton(onClick = { acpModel = null; acpModelCorrupt = false }) {
                                        Text(stringResource(R.string.acp_task_submodel_clear))
                                    }
                                }
                            }
                            TextButton(
                                enabled = !activeProbe.loading,
                                onClick = { onProbeAcpModels(selectedRoute, true) }
                            ) {
                                if (activeProbe.loading) {
                                    CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(6.dp))
                                }
                                Text(stringResource(R.string.acp_task_submodel_refresh))
                            }
                        } else if (activeProbe?.loading == true) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                Text(
                                    stringResource(R.string.acp_task_submodel_loading),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            if (acpModelCorrupt || selectedSubModel != null) {
                                Text(
                                    if (acpModelCorrupt) stringResource(R.string.acp_task_submodel_unavailable)
                                    else selectedSubModel!!.displayLabel(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (acpModelCorrupt) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                TextButton(onClick = { acpModel = null; acpModelCorrupt = false }) {
                                    Text(stringResource(R.string.acp_task_submodel_clear))
                                }
                            }
                        } else if (activeProbe?.errorRes != null) {
                            Text(
                                stringResource(activeProbe.errorRes),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                            if (acpModelCorrupt || selectedSubModel != null) {
                                Text(
                                    if (acpModelCorrupt) stringResource(R.string.acp_task_submodel_unavailable)
                                    else selectedSubModel!!.displayLabel(),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = if (acpModelCorrupt) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                TextButton(onClick = { acpModel = null; acpModelCorrupt = false }) {
                                    Text(stringResource(R.string.acp_task_submodel_clear))
                                }
                            }
                            TextButton(onClick = { onProbeAcpModels(selectedRoute, true) }) {
                                Text(stringResource(R.string.acp_task_submodel_retry))
                            }
                        } else if (activeProbe?.loaded == true) {
                            Text(
                                stringResource(R.string.acp_task_submodel_none),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                            if (acpModelCorrupt || selectedSubModel != null) {
                                Text(
                                    stringResource(R.string.acp_task_submodel_unavailable),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.error
                                )
                                TextButton(onClick = { acpModel = null; acpModelCorrupt = false }) {
                                    Text(stringResource(R.string.acp_task_submodel_clear))
                                }
                            }
                            TextButton(onClick = { onProbeAcpModels(selectedRoute, true) }) {
                                Text(stringResource(R.string.acp_task_submodel_refresh))
                            }
                        }
                        if (inheritedCorrupt && option == null) {
                            Text(
                                stringResource(R.string.acp_task_submodel_unavailable),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.error
                            )
                        }
                    }
                }
                if (selectedRoute != null) Text(stringResource(R.string.acp_task_scope_hint), style = MaterialTheme.typography.bodySmall)
                if (task != null) {
                    if (selectedRoute != null && !effortOpen) TextButton(onClick = { effortOpen = true }) { Text(stringResource(R.string.ai_effort)) }
                    else EffortField(effort, if (selectedRoute != null) stringResource(R.string.acp_task_agent_default)
                        else stringResource(R.string.ai_follow, effortName(helper.inheritedEffort(m))), responses && selectedRoute == null, agent = selectedRoute != null) {
                        effort = it
                    }
                } else {
                    Text(stringResource(R.string.ai_routing_batch_effort), style = MaterialTheme.typography.bodySmall)
                }
                if (assignment != null && task != null && task != AiTask.CHAT &&
                    (id != null || effort != null || acp != null || matchingBoundModel != null || acpModel != null || acpModelCorrupt)) {
                    TextButton(onClick = {
                        acpModel = null
                        acpModelCorrupt = false
                        save(null, null, null, nextAcpModel = null, updateModelOverride = true)
                    }) {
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
            TextButton(enabled = (acp?.let { it in state.taskSources.profiles } != false) &&
                (acp != null || id == null || m != null) &&
                (effort != "none" || (responses && selectedRoute == null)) &&
                canSaveSubModel,
                onClick = { save(id, effort, acp, nextAcpModel = acpModel.takeIf { selectedRoute != null }, updateModelOverride = true) }) {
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
