package com.mozhi.reader.feature.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Psychology
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import com.mozhi.reader.R
import com.mozhi.reader.ai.client.AiTask
import com.mozhi.reader.ai.client.AcpTaskRoutes
import com.mozhi.reader.core.database.entity.ModelRole
import com.mozhi.reader.ui.theme.sectionCardColor
import com.mozhi.reader.ui.theme.sectionHairline

private class RoutingNode(
    val title: Int,
    val task: AiTask? = null,
    val role: ModelRole? = null,
    val children: List<RoutingNode> = emptyList()
) {
    val id = role?.name ?: task?.name ?: title.toString()
    val isGroup = role == null && task == null
    val descendants: List<RoutingNode> = children.flatMap { listOf(it) + it.descendants }
}

private fun task(task: AiTask, vararg children: RoutingNode) =
    RoutingNode(task.title, task = task, children = children.toList())

private fun more(title: Int, vararg tasks: AiTask) = RoutingNode(title, children = tasks.map { task(it) })

private val routingRoots = listOf(
    RoutingNode(R.string.ai_routing_chat, AiTask.CHAT, ModelRole.CHAT, listOf(
        RoutingNode(AiTask.TRANSLATE.title, AiTask.TRANSLATE, ModelRole.TRANSLATION),
        task(AiTask.DISCUSS), task(AiTask.RESEARCH), task(AiTask.LIBRARY),
        more(R.string.ai_routing_more_chat, AiTask.REVIEW, AiTask.REPLACE, AiTask.PROOF, AiTask.VOICE, AiTask.PROMPT)
    )),
    RoutingNode(R.string.batch_label, role = ModelRole.CHEAP, children = listOf(
        RoutingNode(AiTask.ANNOTATE.title, AiTask.ANNOTATE, ModelRole.PROACTIVE_ANNOTATION,
            listOf(task(AiTask.LIVE), task(AiTask.PEER))),
        RoutingNode(AiTask.SUGGEST.title, AiTask.SUGGEST, ModelRole.SUGGESTION),
        task(AiTask.MAP, task(AiTask.BAND)),
        task(AiTask.OUTLINE), task(AiTask.CAST), task(AiTask.ROLLING), task(AiTask.MEMORY),
        task(AiTask.NOTICE), task(AiTask.ANALYZE),
        more(R.string.ai_routing_more_batch, AiTask.ASK, AiTask.ENGLISH, AiTask.CHAPTERS, AiTask.AUDIO_CAST,
            AiTask.SCRIPT, AiTask.COVER, AiTask.LOOK, AiTask.STAGE)
    ))
)

private enum class RoutingFilter(val label: Int, val tasks: Set<AiTask> = emptySet()) {
    ALL(R.string.ai_routing_all),
    COMMENTS(R.string.ai_routing_comments, setOf(AiTask.ANNOTATE, AiTask.LIVE, AiTask.PEER, AiTask.NOTICE, AiTask.DISCUSS)),
    MAP(R.string.ai_routing_map, setOf(AiTask.MAP, AiTask.BAND, AiTask.OUTLINE)),
    INDEPENDENT(R.string.ai_routing_independent_only)
}

private data class TaskRoutingOverride(val modelId: Long?, val effort: String?)

@Composable
private fun rememberRoutingOverrides(): Map<AiTask, TaskRoutingOverride> {
    val context = LocalContext.current
    val prefs = remember(context) { context.getSharedPreferences(AiTask.PREFS_NAME, Context.MODE_PRIVATE) }
    fun read() = AiTask.entries.associateWith { TaskRoutingOverride(it.modelId(context), it.effort(context)) }
    var values by remember(prefs) { mutableStateOf(read()) }
    DisposableEffect(prefs) {
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
            if (key == null || key.endsWith(".model") || key.endsWith(".effort")) values = read()
        }
        prefs.registerOnSharedPreferenceChangeListener(listener)
        values = read()
        onDispose { prefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    return values
}

private data class RoutingImpact(val following: Int, val independent: Int)

private class RoutingState(
    private val assignments: Map<ModelRole, Long?>,
    private val overrides: Map<AiTask, TaskRoutingOverride>,
    val catalog: TaskRoutingHelper,
    val sources: TaskSourceCatalog
) {
    fun explicitAcp(node: RoutingNode) = (node.role ?: node.task?.role)?.let {
        sources.bound[AcpTaskRoutes.key(it, node.task)]
    }
    fun effectiveAcpResolution(node: RoutingNode) = (node.role ?: node.task?.role)?.let {
        sources.resolve(it, node.task, assignments)
    }
    fun effectiveAcp(node: RoutingNode) = effectiveAcpResolution(node)?.route
    fun explicitAcpModel(node: RoutingNode) = (node.role ?: node.task?.role)?.let {
        sources.explicitModel(it, node.task, effectiveAcp(node))
    }
    fun independent(node: RoutingNode) =
        explicitAcp(node) != null || explicitId(node) != null || explicitAcpModel(node) != null
    fun explicitId(node: RoutingNode) = if (node.role != null) assignments[node.role] else overrides[node.task]?.modelId
    fun effort(node: RoutingNode) = overrides[node.task]?.effort
    fun invalid(node: RoutingNode) = effectiveAcpResolution(node)?.let {
        it.modelCorrupt || it.route !in sources.profiles
    } ?: (explicitId(node)?.let { catalog.model(it) == null } == true)
    fun suggestionUsesChat() = assignments[ModelRole.CHEAP] == null && AcpTaskRoutes.key(ModelRole.CHEAP) !in sources.bound

    fun inheritedId(node: RoutingNode, parentId: Long?): Long? =
        if (node.role == ModelRole.SUGGESTION && suggestionUsesChat()) assignments[ModelRole.CHAT] else parentId

    fun visible(node: RoutingNode, filter: RoutingFilter): Boolean = when (filter) {
        RoutingFilter.ALL -> true
        RoutingFilter.INDEPENDENT -> invalid(node) ||
            (node.role != ModelRole.CHAT && node.role != ModelRole.CHEAP && independent(node)) ||
            effort(node) != null || node.children.any { visible(it, filter) }
        else -> node.task in filter.tasks || node.children.any { visible(it, filter) }
    }

    fun impact(node: RoutingNode): RoutingImpact {
        // A model override cuts the path through that node, including descendants following it.
        // Task effort is scoped to one request type and does not cut model inheritance.
        fun following(parent: RoutingNode): Int = parent.children.sumOf { child ->
            if (independent(child)) 0 else following(child) + if (child.isGroup) 0 else 1
        }
        val count = following(node)
        val extra = if (node.role == ModelRole.CHAT && suggestionUsesChat() && assignments[ModelRole.SUGGESTION] == null &&
            AcpTaskRoutes.key(ModelRole.SUGGESTION) !in sources.bound) 1 else 0
        return RoutingImpact(count + extra, node.descendants.count { !it.isGroup } - count)
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun ModelRoutingTree(
    state: SettingsUiState,
    onProbeAcpModels: (com.mozhi.reader.core.acp.AcpBookRouteKey, Boolean) -> Unit = { _, _ -> },
    onAssign: (ModelRole, Long?, () -> Unit) -> Unit
) {
    val overrides = rememberRoutingOverrides()
    val catalog = remember(state.providers, state.models) { taskRoutingHelper(state) }
    val routes = remember(state.assignments, overrides, catalog, state.taskSources) { RoutingState(state.assignments, overrides, catalog, state.taskSources) }
    var filter by rememberSaveable { mutableStateOf(RoutingFilter.ALL) }
    var editing by remember { mutableStateOf<RoutingNode?>(null) }
    val roots = routingRoots.filter { routes.visible(it, filter) }
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Text(stringResource(R.string.ai_routing_title), style = MaterialTheme.typography.titleMedium)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            RoutingFilter.entries.forEach { option ->
                FilterChip(selected = filter == option, onClick = { filter = option },
                    label = { Text(stringResource(option.label)) }, modifier = Modifier.testTag("routing-filter-${option.name}"))
            }
        }
        if (roots.isEmpty()) {
            Surface(color = sectionCardColor(), shape = RoundedCornerShape(16.dp), modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.ai_routing_empty), Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        key(filter) {
            roots.forEach { node ->
                key(node.id) { RoutingBranch(node, null, routes, filter, { editing = it }, root = true, last = true) }
            }
        }
    }
    editing?.let { node ->
        TaskOverrideDialog(
            task = node.task,
            state = state,
            includeMapPreset = node.task == AiTask.MAP,
            assignment = RoutingDialogAssignment(
                title = stringResource(node.title),
                role = node.role,
                selectedId = routes.explicitId(node),
                inheritedId = inheritedIdFor(node, routes),
                followLabel = routingFollowLabel(node, routes),
                modelImpact = if (node.children.isEmpty()) null else routes.impact(node).let {
                    stringResource(R.string.ai_routing_impact, it.following, it.independent)
                },
                onAssign = node.role?.let { role -> { id, onAssigned -> onAssign(role, id, onAssigned) } }
            ),
            onDismiss = { editing = null },
            onProbeAcpModels = onProbeAcpModels
        )
    }
}

private fun inheritedIdFor(target: RoutingNode, routes: RoutingState): Long? {
    fun inheritedBy(node: RoutingNode, parentId: Long?): Long? {
        val inherited = routes.inheritedId(node, parentId)
        if (node == target) return inherited
        val branch = node.children.first { it == target || target in it.descendants }
        return inheritedBy(branch, routes.explicitId(node) ?: inherited)
    }
    return inheritedBy(routingRoots.first { it == target || target in it.descendants }, null)
}

@Composable
private fun routingFollowLabel(node: RoutingNode, routes: RoutingState): String {
    val inherited = inheritedIdFor(node, routes)
    return when (node.role) {
        ModelRole.CHAT, ModelRole.CHEAP -> stringResource(R.string.ai_routing_unassigned)
        ModelRole.PROACTIVE_ANNOTATION -> stringResource(R.string.batch_fallback)
        ModelRole.SUGGESTION -> stringResource(
            if (routes.suggestionUsesChat()) R.string.ai_routing_suggest_chat else R.string.batch_fallback
        )
        else -> stringResource(R.string.ai_routing_follow, routes.catalog.model(inherited)?.modelName
            ?: stringResource(R.string.ai_missing))
    }
}

@Composable
private fun RoutingBranch(
    node: RoutingNode,
    parentId: Long?,
    routes: RoutingState,
    filter: RoutingFilter,
    onEdit: (RoutingNode) -> Unit,
    root: Boolean,
    last: Boolean
) {
    val children = node.children.filter { routes.visible(it, filter) }
    val invalidDescendants = node.descendants.filter(routes::invalid)
    var expanded by rememberSaveable { mutableStateOf(filter != RoutingFilter.ALL || invalidDescendants.isNotEmpty()) }
    LaunchedEffect(invalidDescendants) {
        if (invalidDescendants.isNotEmpty()) expanded = true
    }
    val inheritedId = routes.inheritedId(node, parentId)
    val explicitId = routes.explicitId(node)
    val effectiveId = explicitId ?: inheritedId
    val independent = !root && routes.independent(node)
    val invalid = routes.invalid(node)
    val colors = MaterialTheme.colorScheme
    val rail = colors.primary.copy(alpha = 0.55f)
    val statusColor = when {
        invalid -> colors.error
        independent -> colors.tertiary
        else -> rail
    }
    val canExpand = children.isNotEmpty()
    Column {
        Column(
            if (root) Modifier else Modifier.routingRail(rail, statusColor, independent, last)
                .padding(start = RoutingIndent, bottom = 5.dp)
        ) {
            if (node.isGroup) {
                Row(
                    Modifier.fillMaxWidth().heightIn(min = 48.dp)
                        .expandable(expanded) { expanded = !expanded }.padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(stringResource(node.title, children.size), Modifier.weight(1f),
                        style = MaterialTheme.typography.labelLarge, color = colors.primary)
                    RoutingDisclosure(expanded)
                }
            } else {
                RoutingNodeCard(node, routes, effectiveId, root, invalid, independent, statusColor,
                    canExpand, expanded, onToggle = { expanded = !expanded }, onEdit = { onEdit(node) })
            }
        }
        AnimatedVisibility(visible = canExpand && expanded) {
            val continuation = if (root || last) Modifier else Modifier.drawBehind {
                val x = if (layoutDirection == LayoutDirection.Ltr) RailAxis.toPx() else size.width - RailAxis.toPx()
                drawLine(rail, Offset(x, 0f), Offset(x, size.height), 1.5.dp.toPx())
            }
            Column(continuation.padding(start = if (root) 12.dp else RoutingIndent, top = if (root) 6.dp else 0.dp)) {
                children.forEachIndexed { index, child ->
                    key(child.id) {
                        RoutingBranch(child, effectiveId, routes, filter, onEdit, root = false, last = index == children.lastIndex)
                    }
                }
            }
        }
    }
}

@Composable
private fun RoutingNodeCard(
    node: RoutingNode,
    routes: RoutingState,
    effectiveId: Long?,
    root: Boolean,
    invalid: Boolean,
    independent: Boolean,
    statusColor: Color,
    canExpand: Boolean,
    expanded: Boolean,
    onToggle: () -> Unit,
    onEdit: () -> Unit
) {
    val colors = MaterialTheme.colorScheme
    val typography = MaterialTheme.typography
    val title = stringResource(node.title)
    val resolution = routes.effectiveAcpResolution(node)
    val acp = resolution?.route
    val model = if (acp == null) routes.catalog.model(effectiveId) else null
    val effort = routes.effort(node)
    val corner = if (root) 20.dp else 12.dp
    val shape = RoundedCornerShape(corner)
    val outline = if (invalid || independent) statusColor else sectionHairline()
    val content = if (canExpand) Modifier.expandable(expanded, onToggle)
        else Modifier.clickable(role = Role.Button, onClick = onEdit)
    Row(
        Modifier.fillMaxWidth().clip(shape).background(sectionCardColor())
            .routingOutline(outline, corner, independent),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            Modifier.weight(1f).heightIn(min = 48.dp).then(content).testTag("routing-${node.id}")
                .padding(horizontal = if (root) 12.dp else 9.dp, vertical = 8.dp),
            verticalAlignment = Alignment.Top,
            horizontalArrangement = Arrangement.spacedBy(if (root) 10.dp else 7.dp)
        ) {
            val iconSize = if (root) 34.dp else 24.dp
            if (node.role != null) AiIdentityIcon(null, node.role.icon(), size = iconSize)
            else if (model != null) ModelIdentityIcon(model.modelName, model.type, size = iconSize)
            else AiIdentityIcon(null, Icons.Outlined.Psychology, size = iconSize)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, style = if (root) typography.titleMedium else typography.titleSmall)
                Text(
                    when {
                        invalid -> stringResource(R.string.ai_routing_invalid)
                        acp != null -> stringResource(R.string.acp_task_profile_label, routes.sources.profiles[acp].orEmpty())
                        model != null -> model.modelName
                        else -> stringResource(R.string.ai_missing)
                    },
                    style = if (root) typography.bodyMedium else typography.bodySmall,
                    color = if (invalid) colors.error else colors.onSurface
                )
                if (model != null) {
                    Text(stringResource(R.string.ai_routing_model_detail, routes.catalog.providers.getValue(model.providerId).name,
                        effortName(effort ?: routes.catalog.inheritedEffort(model))),
                        style = typography.bodySmall, color = colors.onSurfaceVariant)
                } else if (acp != null && !invalid) {
                    val onLabel = stringResource(R.string.acp_switch_on)
                    val offLabel = stringResource(R.string.acp_switch_off)
                    val acpDetail = listOfNotNull(
                        routes.sources.effectiveDetailSummary(acp, resolution.modelOverride, onLabel, offLabel)
                            .takeIf(String::isNotBlank),
                        effort?.takeUnless { it == "default" }?.let { effortName(it) }
                    ).joinToString(" · ")
                    if (acpDetail.isNotBlank()) {
                        Text(acpDetail, style = typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
                RoutingBadges(node, routes, root, independent, effort, statusColor)
            }
            if (canExpand) RoutingDisclosure(expanded)
        }
        if (node.children.isNotEmpty()) {
            val editLabel = stringResource(R.string.ai_routing_edit_node, title)
            TextButton(onClick = onEdit, modifier = Modifier.padding(end = 3.dp).testTag("routing-edit-${node.id}")
                .semantics { contentDescription = editLabel }) {
                Text(stringResource(R.string.ai_routing_edit))
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RoutingBadges(
    node: RoutingNode, routes: RoutingState, root: Boolean, independent: Boolean,
    effort: String?, statusColor: Color
) {
    val colors = MaterialTheme.colorScheme
    val impact = if (node.children.isNotEmpty()) routes.impact(node) else null
    if (impact == null && !independent && (root || effort == null) && node.role != ModelRole.SUGGESTION) return
    FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(3.dp),
        modifier = Modifier.padding(top = 2.dp)) {
        if (independent) RoutingBadge(stringResource(R.string.ai_routing_independent), statusColor)
        if (!root && effort != null && !independent) {
            RoutingBadge(stringResource(R.string.ai_routing_effort_override), colors.tertiary)
        }
        if (node.role == ModelRole.SUGGESTION && !independent && routes.suggestionUsesChat()) {
            RoutingBadge(stringResource(R.string.ai_routing_suggest_chat), colors.primary)
        }
        if (impact != null) {
            RoutingBadge(
                if (impact.independent == 0) stringResource(R.string.ai_routing_all_follow, impact.following)
                else stringResource(R.string.ai_routing_counts, impact.following, impact.independent),
                colors.primary
            )
        }
    }
}

@Composable
private fun RoutingBadge(label: String, color: Color) {
    Surface(color = color.copy(alpha = 0.10f), shape = RoundedCornerShape(6.dp)) {
        Text(label, Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
            style = MaterialTheme.typography.labelSmall, color = color)
    }
}

@Composable
private fun RoutingDisclosure(expanded: Boolean) {
    Icon(if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore, contentDescription = null,
        modifier = Modifier.size(18.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
}

@Composable
private fun Modifier.expandable(expanded: Boolean, toggle: () -> Unit): Modifier {
    val description = stringResource(if (expanded) R.string.ai_routing_expanded else R.string.ai_routing_collapsed)
    return semantics { stateDescription = description }.clickable(role = Role.Button, onClick = toggle)
}

private val RoutingIndent = 16.dp
private val RailAxis = 5.dp

private fun Modifier.routingRail(rail: Color, branch: Color, dashed: Boolean, last: Boolean) = drawBehind {
    val direction = if (layoutDirection == LayoutDirection.Ltr) 1 else -1
    val axis = if (direction == 1) RailAxis.toPx() else size.width - RailAxis.toPx()
    val end = axis + (RoutingIndent - RailAxis).toPx() * direction
    val center = (size.height - 5.dp.toPx()) / 2f
    val radius = 6.dp.toPx()
    val stroke = 1.5.dp.toPx()
    val elbow = Path().apply {
        moveTo(axis, 0f)
        lineTo(axis, center - radius)
        quadraticTo(axis, center, axis + radius * direction, center)
        lineTo(end, center)
    }
    if (!last) drawLine(rail, Offset(axis, center - radius), Offset(axis, size.height), stroke)
    drawPath(elbow, branch, style = Stroke(stroke, cap = StrokeCap.Round,
        pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())) else null))
}

private fun Modifier.routingOutline(color: Color, radius: Dp, dashed: Boolean) = drawBehind {
    val inset = 0.5.dp.toPx()
    drawRoundRect(color, topLeft = Offset(inset, inset), size = Size(size.width - 2 * inset, size.height - 2 * inset),
        cornerRadius = CornerRadius(radius.toPx()), style = Stroke(2 * inset,
            pathEffect = if (dashed) PathEffect.dashPathEffect(floatArrayOf(4.dp.toPx(), 3.dp.toPx())) else null))
}
