package com.mozhi.reader.ai.client

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import com.mozhi.reader.core.acp.AcpBookConfigOverride
import com.mozhi.reader.core.acp.AcpBookRouteKey
import com.mozhi.reader.core.acp.AcpTaskModelBinding
import com.mozhi.reader.core.acp.isModelOverride
import com.mozhi.reader.core.database.entity.ModelRole
import kotlinx.serialization.json.Json

internal data class AcpTaskResolution(
    val route: AcpBookRouteKey,
    val modelOverride: AcpBookConfigOverride? = null,
    val modelCorrupt: Boolean = false
)

/** Overlay for explicitly authorized ACP text tasks. API IDs are never rewritten or synthesized. */
internal object AcpTaskRoutes {
    const val PREFIX = "acp.route."
    const val MODEL_PREFIX = "acp.model."
    val CORRUPT_MODEL_BINDING = AcpTaskModelBinding(
        AcpBookRouteKey("", "", -1, -1),
        AcpBookConfigOverride("model", "", category = "model")
    )
    val textRoles = setOf(ModelRole.CHAT, ModelRole.CHEAP, ModelRole.TRANSLATION,
        ModelRole.PROACTIVE_ANNOTATION, ModelRole.SUGGESTION)
    fun key(role: ModelRole, task: AiTask? = null): String =
        if (task == null || task.assignedByRole) PREFIX + "role." + role.name else PREFIX + "task." + task.name
    fun modelKey(role: ModelRole, task: AiTask? = null): String =
        if (task == null || task.assignedByRole) MODEL_PREFIX + "role." + role.name else MODEL_PREFIX + "task." + task.name
    fun AcpTaskModelBinding.isCorrupt(): Boolean =
        route.profileRevision < 0 || route.connectionRevision < 0 || route.profileId.isBlank() ||
            override.value.isBlank() || !override.isModelOverride()

    fun prefs(context: Context) = context.getSharedPreferences(AiTask.PREFS_NAME, Context.MODE_PRIVATE)
    fun bindings(context: Context): Map<String, AcpBookRouteKey> = prefs(context).all
        .filterKeys { it.startsWith(PREFIX) }.mapValues { (_, raw) ->
            // A broken explicit assignment must never turn into an implicit paid API call.
            runCatching { Json.decodeFromString(AcpBookRouteKey.serializer(), raw as String) }.getOrNull()
                ?: AcpBookRouteKey("", "", -1, -1)
        }
    fun modelBindings(context: Context): Map<String, AcpTaskModelBinding> = prefs(context).all
        .filterKeys { it.startsWith(MODEL_PREFIX) }.mapValues { (_, raw) ->
            runCatching { Json.decodeFromString(AcpTaskModelBinding.serializer(), raw as String) }.getOrNull()
                ?.takeUnless { it.isCorrupt() }
                ?: CORRUPT_MODEL_BINDING
        }
    fun changes(context: Context) = callbackFlow {
        val pref = prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(Unit) }
        pref.registerOnSharedPreferenceChangeListener(listener)
        trySend(Unit)
        awaitClose { pref.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate()

    const val CHAT_SELECTION = "acp.chat.selection"
    fun save(
        context: Context,
        key: String,
        route: AcpBookRouteKey?,
        task: AiTask? = null,
        apiId: Long? = null,
        effort: String? = null,
        modelKey: String? = null,
        effectiveRoute: AcpBookRouteKey? = route,
        modelOverride: AcpBookConfigOverride? = null,
        updateModelOverride: Boolean = false
    ) {
        val pref = prefs(context)
        val edit = pref.edit()
        if (task != null) edit.putLong("${task.name}.model", apiId ?: 0L).putString("${task.name}.effort", effort)
        if (key == AcpTaskRoutes.key(ModelRole.CHAT) && bindings(context)[key] != route)
            edit.putString(CHAT_SELECTION, java.util.UUID.randomUUID().toString())
        if (route == null) edit.remove(key)
        else edit.putString(key, Json.encodeToString(AcpBookRouteKey.serializer(), route))
        if (updateModelOverride && modelKey != null) {
            if (modelOverride != null) {
                require(effectiveRoute != null && modelOverride.isModelOverride() && modelOverride.value.isNotBlank())
                edit.putString(
                    modelKey,
                    Json.encodeToString(
                        AcpTaskModelBinding.serializer(),
                        AcpTaskModelBinding(effectiveRoute, modelOverride)
                    )
                )
            } else {
                edit.remove(modelKey)
            }
        } else if (key.startsWith(PREFIX)) {
            val derivedModelKey = MODEL_PREFIX + key.removePrefix(PREFIX)
            val existing = modelBindings(context)[derivedModelKey]
            if (existing != null && (route == null || existing.isCorrupt() || existing.route != route)) {
                edit.remove(derivedModelKey)
            }
        }
        edit.apply()
    }

    fun saveModelOverride(
        context: Context,
        modelKey: String,
        route: AcpBookRouteKey,
        override: AcpBookConfigOverride?
    ) {
        val edit = prefs(context).edit()
        if (override == null) {
            edit.remove(modelKey)
        } else {
            require(override.isModelOverride() && override.value.isNotBlank())
            edit.putString(
                modelKey,
                Json.encodeToString(AcpTaskModelBinding.serializer(), AcpTaskModelBinding(route, override))
            )
        }
        edit.apply()
    }

    /** Resolve effective ACP route and nearest matching sub-model override along the inheritance chain. */
    fun resolve(
        role: ModelRole,
        task: AiTask?,
        routes: Map<String, AcpBookRouteKey>,
        modelBindings: Map<String, AcpTaskModelBinding>,
        apiRoles: Map<ModelRole, Long?>,
        apiTask: (AiTask) -> Long?
    ): AcpTaskResolution? {
        // A caller may explicitly fall back to a different role (e.g. LOOK: CHEAP → CHAT).
        val canonical = role
        if (canonical !in textRoles || routes.isEmpty()) return null
        val tasks = when {
            task == AiTask.BAND -> listOf(AiTask.BAND, AiTask.MAP)
            task != null && !task.assignedByRole -> listOf(task)
            else -> emptyList()
        }
        val chain = mutableListOf<String>()
        var effectiveRoute: AcpBookRouteKey? = null
        for (t in tasks) {
            chain += modelKey(t.role, t)
            routes[key(t.role, t)]?.let {
                effectiveRoute = it
                break
            }
            if (apiTask(t) != null) return null
        }
        if (effectiveRoute == null) {
            val roles = when (canonical) {
                ModelRole.TRANSLATION -> listOf(canonical, ModelRole.CHAT)
                ModelRole.PROACTIVE_ANNOTATION -> listOf(canonical, ModelRole.CHEAP)
                ModelRole.SUGGESTION -> listOf(canonical, ModelRole.CHEAP, ModelRole.CHAT)
                else -> listOf(canonical)
            }
            for (r in roles) {
                chain += modelKey(r)
                routes[key(r)]?.let {
                    effectiveRoute = it
                    break
                }
                if (apiRoles[r] != null) return null
            }
        }
        val resolvedRoute = effectiveRoute ?: return null
        for (mk in chain) {
            val binding = modelBindings[mk] ?: continue
            if (binding.isCorrupt()) return AcpTaskResolution(resolvedRoute, null, modelCorrupt = true)
            if (binding.route == resolvedRoute) return AcpTaskResolution(resolvedRoute, binding.override, modelCorrupt = false)
        }
        return AcpTaskResolution(resolvedRoute, null, modelCorrupt = false)
    }

    /** A nearer explicit API choice stops inheritance just as a nearer explicit ACP choice does. */
    fun effective(
        role: ModelRole, task: AiTask?, routes: Map<String, AcpBookRouteKey>,
        apiRoles: Map<ModelRole, Long?>, apiTask: (AiTask) -> Long?
    ): AcpBookRouteKey? = resolve(role, task, routes, emptyMap(), apiRoles, apiTask)?.route
}
