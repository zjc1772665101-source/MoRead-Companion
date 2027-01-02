package com.mozhi.reader.feature.settings

import android.content.Context
import com.mozhi.reader.ai.client.AcpTaskRoutes
import com.mozhi.reader.ai.client.AiTask
import com.mozhi.reader.core.acp.AcpBookRouteKey
import com.mozhi.reader.core.acp.AcpRepository
import com.mozhi.reader.core.acp.routeKey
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
    val bookApiOverrides: Map<Long, Long> = emptyMap()
) {
    internal fun effective(role: ModelRole, task: AiTask?, assignments: Map<ModelRole, Long?>,
        exclude: String? = null): AcpBookRouteKey? = AcpTaskRoutes.effective(role, task,
        if (exclude == null) bound else bound - exclude,
        if (exclude == AcpTaskRoutes.key(role)) assignments - role else assignments) {
            if (exclude == AcpTaskRoutes.key(it.role, it)) null else taskModels[it]
        }
}

internal fun taskSources(context: Context, repo: AcpRepository) =
    combine(repo.state.onStart { repo.load() }, AcpTaskRoutes.changes(context)) { state, _ ->
        TaskSourceCatalog(state.profiles.mapNotNull { p -> state.routeKey(p.id)?.let { it to p.name } }.toMap(),
            AcpTaskRoutes.bindings(context), AiTask.entries.associateWith { it.modelId(context) },
            state.connections.associate { it.id to it.name }, state.bookCompanionProfiles, state.bookApiModels)
    }.distinctUntilChanged()
