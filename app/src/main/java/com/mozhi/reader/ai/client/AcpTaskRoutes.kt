package com.mozhi.reader.ai.client

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import com.mozhi.reader.core.acp.AcpBookRouteKey
import com.mozhi.reader.core.database.entity.ModelRole
import kotlinx.serialization.json.Json

/** Overlay for explicitly authorized ACP text tasks. API IDs are never rewritten or synthesized. */
internal object AcpTaskRoutes {
    const val PREFIX = "acp.route."
    val textRoles = setOf(ModelRole.CHAT, ModelRole.CHEAP, ModelRole.TRANSLATION,
        ModelRole.PROACTIVE_ANNOTATION, ModelRole.SUGGESTION)
    fun key(role: ModelRole, task: AiTask? = null): String =
        if (task == null || task.assignedByRole) PREFIX + "role." + role.name else PREFIX + "task." + task.name

    fun prefs(context: Context) = context.getSharedPreferences(AiTask.PREFS_NAME, Context.MODE_PRIVATE)
    fun bindings(context: Context): Map<String, AcpBookRouteKey> = prefs(context).all
        .filterKeys { it.startsWith(PREFIX) }.mapValues { (_, raw) ->
            // A broken explicit assignment must never turn into an implicit paid API call.
            runCatching { Json.decodeFromString(AcpBookRouteKey.serializer(), raw as String) }.getOrNull()
                ?: AcpBookRouteKey("", "", -1, -1)
        }
    fun changes(context: Context) = callbackFlow {
        val pref = prefs(context)
        val listener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> trySend(Unit) }
        pref.registerOnSharedPreferenceChangeListener(listener)
        trySend(Unit)
        awaitClose { pref.unregisterOnSharedPreferenceChangeListener(listener) }
    }.conflate()

    const val CHAT_SELECTION = "acp.chat.selection"
    fun save(context: Context, key: String, route: AcpBookRouteKey?, task: AiTask? = null, apiId: Long? = null, effort: String? = null) {
        val pref = prefs(context)
        val edit = pref.edit()
        if (task != null) edit.putLong("${task.name}.model", apiId ?: 0L).putString("${task.name}.effort", effort)
        if (key == AcpTaskRoutes.key(ModelRole.CHAT) && bindings(context)[key] != route)
            edit.putString(CHAT_SELECTION, java.util.UUID.randomUUID().toString())
        if (route == null) edit.remove(key)
        else edit.putString(key, Json.encodeToString(AcpBookRouteKey.serializer(), route))
        edit.apply()
    }

    /** A nearer explicit API choice stops inheritance just as a nearer explicit ACP choice does. */
    fun effective(
        role: ModelRole, task: AiTask?, routes: Map<String, AcpBookRouteKey>,
        apiRoles: Map<ModelRole, Long?>, apiTask: (AiTask) -> Long?
    ): AcpBookRouteKey? {
        // A caller may explicitly fall back to a different role (e.g. LOOK: CHEAP → CHAT).
        val canonical = role
        if (canonical !in textRoles || routes.isEmpty()) return null
        val tasks = when {
            task == AiTask.BAND -> listOf(AiTask.BAND, AiTask.MAP)
            task != null && !task.assignedByRole -> listOf(task)
            else -> emptyList()
        }
        for (t in tasks) {
            routes[key(t.role, t)]?.let { return it }
            if (apiTask(t) != null) return null
        }
        val roles = when (canonical) {
            ModelRole.TRANSLATION -> listOf(canonical, ModelRole.CHAT)
            ModelRole.PROACTIVE_ANNOTATION -> listOf(canonical, ModelRole.CHEAP)
            ModelRole.SUGGESTION -> listOf(canonical, ModelRole.CHEAP, ModelRole.CHAT)
            else -> listOf(canonical)
        }
        for (r in roles) {
            routes[key(r)]?.let { return it }
            if (apiRoles[r] != null) return null
        }
        return null
    }
}
