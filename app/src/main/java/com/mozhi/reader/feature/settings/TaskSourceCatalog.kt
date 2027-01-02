package com.mozhi.reader.feature.settings

import android.content.Context
import com.mozhi.reader.R
import com.mozhi.reader.ai.client.AcpTaskResolution
import com.mozhi.reader.ai.client.AcpTaskRoutes
import com.mozhi.reader.ai.client.AiTask
import com.mozhi.reader.core.acp.AcpBookConfigOverride
import com.mozhi.reader.core.acp.AcpBookRouteKey
import com.mozhi.reader.core.acp.AcpRepository
import com.mozhi.reader.core.acp.AcpTaskModelBinding
import com.mozhi.reader.core.acp.effectiveProfileOverrides
import com.mozhi.reader.core.acp.isModelOverride
import com.mozhi.reader.core.acp.routeKey
import com.mozhi.reader.core.acp.savedSummary
import com.mozhi.reader.core.acp.withModelOverride
import com.mozhi.reader.core.database.entity.ModelRole
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.onStart

/** Presentation projection only. No endpoint URLs, remote sessions, grants, or credentials in UI state. */
data class TaskSourceCatalog(
    val profiles: Map<AcpBookRouteKey, String> = emptyMap(),
    val bound: Map<String, AcpBookRouteKey> = emptyMap(),
    val taskModels: Map<AiTask, Long?> = emptyMap(),
    val connectionNames: Map<String, String> = emptyMap(),
    val bookOverrides: Map<Long, String> = emptyMap(),
    val bookApiOverrides: Map<Long, Long> = emptyMap(),
    val profileSummaries: Map<AcpBookRouteKey, String> = emptyMap(),
    val boundModels: Map<String, AcpTaskModelBinding> = emptyMap(),
    val profileModels: Map<AcpBookRouteKey, AcpBookConfigOverride> = emptyMap(),
    val profileOverrides: Map<AcpBookRouteKey, Map<String, AcpBookConfigOverride>> = emptyMap()
) {
    internal fun resolve(
        role: ModelRole,
        task: AiTask?,
        assignments: Map<ModelRole, Long?>,
        exclude: String? = null,
        excludeModel: String? = null
    ): AcpTaskResolution? = AcpTaskRoutes.resolve(
        role,
        task,
        if (exclude == null) bound else bound - exclude,
        if (excludeModel == null) boundModels else boundModels - excludeModel,
        if (exclude == AcpTaskRoutes.key(role)) assignments - role else assignments
    ) {
        if (exclude == AcpTaskRoutes.key(it.role, it)) null else taskModels[it]
    }

    internal fun effective(role: ModelRole, task: AiTask?, assignments: Map<ModelRole, Long?>,
        exclude: String? = null): AcpBookRouteKey? = resolve(role, task, assignments, exclude)?.route

    internal fun explicitModel(
        role: ModelRole,
        task: AiTask?,
        effectiveRoute: AcpBookRouteKey?
    ): AcpTaskModelBinding? {
        val binding = boundModels[AcpTaskRoutes.modelKey(role, task)] ?: return null
        return binding.takeIf { with(AcpTaskRoutes) { it.isCorrupt() } || (effectiveRoute != null && it.route == effectiveRoute) }
    }

    internal fun effectiveDetailSummary(
        route: AcpBookRouteKey,
        modelOverride: AcpBookConfigOverride?,
        onLabel: String,
        offLabel: String
    ): String = profileOverrides[route].orEmpty()
        .withModelOverride(modelOverride)
        .savedSummary(onLabel, offLabel)
}

internal fun taskSources(context: Context, repo: AcpRepository) =
    combine(repo.state.onStart { repo.load() }, AcpTaskRoutes.changes(context)) { state, _ ->
        val onLabel = context.getString(R.string.acp_switch_on)
        val offLabel = context.getString(R.string.acp_switch_off)
        val routes = state.profiles.mapNotNull { p -> state.routeKey(p.id)?.let { it to p.name } }.toMap()
        val overrides = routes.keys.associateWith { route -> state.effectiveProfileOverrides(route) }
        val summaries = overrides.mapNotNull { (route, values) ->
            values.savedSummary(onLabel, offLabel).takeIf(String::isNotBlank)?.let { route to it }
        }.toMap()
        val profileModels = overrides.mapNotNull { (route, values) ->
            values.values.firstOrNull { it.isModelOverride() }?.let { route to it }
        }.toMap()
        TaskSourceCatalog(
            profiles = routes,
            bound = AcpTaskRoutes.bindings(context),
            taskModels = AiTask.entries.associateWith { it.modelId(context) },
            connectionNames = state.connections.associate { it.id to it.name },
            bookOverrides = state.bookCompanionProfiles,
            bookApiOverrides = state.bookApiModels,
            profileSummaries = summaries,
            boundModels = AcpTaskRoutes.modelBindings(context),
            profileModels = profileModels,
            profileOverrides = overrides
        )
    }.distinctUntilChanged()
