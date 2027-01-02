package com.mozhi.reader.ai.client

import android.content.Context
import com.mozhi.reader.R
import com.mozhi.reader.ai.knowledge.MapBatchPolicy
import com.mozhi.reader.core.database.entity.ModelRole
import kotlinx.serialization.json.*

/** Roles select a shared model. A task identifies the operation even on fallback routes. */
enum class AiTask(val role: ModelRole, val title: Int) {
    CHAT(ModelRole.CHAT, R.string.ai_task_chat),
    MAP(ModelRole.CHEAP, R.string.ai_task_map),
    BAND(ModelRole.CHEAP, R.string.ai_task_band),
    DISCUSS(ModelRole.CHAT, R.string.ai_task_discuss),
    ANNOTATE(ModelRole.PROACTIVE_ANNOTATION, R.string.ai_task_annotate),
    SUGGEST(ModelRole.SUGGESTION, R.string.ai_task_suggest),
    TRANSLATE(ModelRole.TRANSLATION, R.string.ai_task_translate),
    OUTLINE(ModelRole.CHEAP, R.string.ai_task_outline),
    CAST(ModelRole.CHEAP, R.string.ai_task_cast),
    LIVE(ModelRole.PROACTIVE_ANNOTATION, R.string.ai_task_live),
    PEER(ModelRole.PROACTIVE_ANNOTATION, R.string.ai_task_peer),
    RESEARCH(ModelRole.CHAT, R.string.ai_task_research),
    LIBRARY(ModelRole.CHAT, R.string.ai_task_library),
    ROLLING(ModelRole.CHEAP, R.string.ai_task_rolling),
    MEMORY(ModelRole.CHEAP, R.string.ai_task_memory),
    NOTICE(ModelRole.CHEAP, R.string.ai_task_notice),
    ANALYZE(ModelRole.CHEAP, R.string.ai_task_analyze),
    ASK(ModelRole.CHEAP, R.string.ai_task_ask),
    ENGLISH(ModelRole.CHEAP, R.string.ai_task_english),
    REVIEW(ModelRole.CHAT, R.string.ai_task_review),
    CHAPTERS(ModelRole.CHEAP, R.string.ai_task_chapters),
    REPLACE(ModelRole.CHAT, R.string.ai_task_replace),
    AUDIO_CAST(ModelRole.CHEAP, R.string.ai_task_audio_cast),
    SCRIPT(ModelRole.CHEAP, R.string.ai_task_script),
    PROOF(ModelRole.CHAT, R.string.ai_task_proof),
    VOICE(ModelRole.CHAT, R.string.ai_task_voice),
    COVER(ModelRole.CHEAP, R.string.ai_task_cover),
    PROMPT(ModelRole.CHAT, R.string.ai_task_prompt),
    LOOK(ModelRole.CHEAP, R.string.ai_task_look),
    STAGE(ModelRole.CHEAP, R.string.ai_task_stage);

    val assignedByRole get() = this in listOf(CHAT, TRANSLATE, ANNOTATE, SUGGEST)
    fun modelId(context: Context) = if (assignedByRole) null else
        preferences(context).getLong("$name.model", 0L).takeIf { it > 0 }
    fun effort(context: Context) = preferences(context).getString("$name.effort", null)
    fun save(context: Context, id: Long?, effort: String?) {
        preferences(context).edit().putLong("$name.model", id ?: 0L)
            .putString("$name.effort", effort).apply()
    }
    private fun preferences(context: Context) =
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    companion object {
        internal const val PREFS_NAME = "ai_task_settings"
        internal const val KEY_FOLLOW_READING = "followReading"

        private fun JsonObject.primitiveOrNull(key: String): JsonPrimitive? =
            this[key]?.takeUnless { it is JsonNull }?.jsonPrimitive

        /** Only export task routing fields: never serialize an entire preferences directory. */
        internal fun backupSettings(context: Context): JsonObject = buildJsonObject {
            put("mapLimit", mapLimit(context))
            put("mapPreset", mapPreset(context))
            put("mapChapters", mapBatch(context).chapters)
            put("mapChars", mapBatch(context).chars)
            entries.forEach { task ->
                task.modelId(context)?.let { put("${task.name}.model", it) }
                task.effort(context)?.let { put("${task.name}.effort", it) }
            }
        }

        internal fun restoreSettings(context: Context, data: JsonObject?) {
            val preferences = MAP.preferences(context)
            val edit = preferences.edit()
            // A restored library is not consent to send any task to this device’s ACP endpoint.
            preferences.all.keys
                .filter { it.startsWith(AcpTaskRoutes.PREFIX) || it.startsWith(AcpTaskRoutes.MODEL_PREFIX) }
                .forEach { edit.remove(it) }
            entries.forEach { task ->
                val key = "${task.name}.model"
                val model = data?.primitiveOrNull(key)?.long
                require(model == null || model > 0L)
                if (model == null) edit.remove(key) else edit.putLong(key, model)
                // Old backups have no task routing information. Inherit restored models rather
                // than reusing a model ID from a different catalog; keep device effort defaults.
                if (data != null) {
                    val effort = data.primitiveOrNull("${task.name}.effort")?.content
                    require(effort == null || effort in listOf("default","none") || ReasoningEffort.fromWire(effort) != null)
                    edit.putString("${task.name}.effort", effort)
                }
            }
            if (data != null) {
                val limit = data.primitiveOrNull("mapLimit")?.int
                val chapters = data.primitiveOrNull("mapChapters")?.int
                val chars = data.primitiveOrNull("mapChars")?.int
                val preset = data.primitiveOrNull("mapPreset")?.content
                val hasExplicitBatch = limit != null || chapters != null || chars != null
                val defaults = MapBatchPolicy()
                edit.putInt("mapLimit", (limit ?: MAP_MAX).coerceIn(1, MAP_MAX))
                edit.putString(
                    "mapPreset",
                    preset?.takeIf { it in presets }
                        ?: if (hasExplicitBatch || preset != null) "custom" else "balanced"
                )
                edit.putInt("mapChapters", (chapters ?: defaults.chapters).coerceIn(MAP_CHAPTERS))
                edit.putInt("mapChars", (chars ?: defaults.chars).coerceIn(MAP_CHARS))
            }
            // Background spending requires local consent, even after restoring another library.
            edit.putBoolean(KEY_FOLLOW_READING, false)
            check(edit.commit()) { "无法还原 AI 任务设置" }
        }

        const val MAP_MAX = 8
        private val presets = setOf("fine", "balanced", "fast", "custom")
        fun mapPreset(context: Context): String {
            val prefs = MAP.preferences(context)
            return prefs.getString("mapPreset", null)?.takeIf { it in presets }
                ?: if (prefs.contains("mapChapters") || prefs.contains("mapLimit") || prefs.contains("mapChars")) "custom" else "balanced"
        }
        fun setMapPreset(context: Context, value: String) {
            require(value in presets)
            MAP.preferences(context).edit().putString("mapPreset", value).apply()
        }
        fun followReading(context: Context) = MAP.preferences(context).getBoolean(KEY_FOLLOW_READING, false)
        fun setFollowReading(context: Context, enabled: Boolean) {
            MAP.preferences(context).edit().putBoolean(KEY_FOLLOW_READING, enabled).apply()
        }
        internal val MAP_CHAPTERS = 1..4096
        internal val MAP_CHARS = 1000..2_000_000
        internal fun mapBatch(context: Context): MapBatchPolicy {
            val prefs = MAP.preferences(context)
            val defaults = MapBatchPolicy()
            return MapBatchPolicy(prefs.getInt("mapChapters", defaults.chapters).coerceIn(MAP_CHAPTERS),
                prefs.getInt("mapChars", defaults.chars).coerceIn(MAP_CHARS))
        }
        internal fun setMapBatch(context: Context, chapters: Int, chars: Int) {
            MAP.preferences(context).edit().putInt("mapChapters", chapters.coerceIn(MAP_CHAPTERS))
                .putInt("mapChars", chars.coerceIn(MAP_CHARS)).apply()
        }
        fun mapLimit(context: Context) = MAP.preferences(context).getInt("mapLimit", MAP_MAX).coerceIn(1,MAP_MAX)
        fun setMapLimit(context: Context, value: Int) {
            MAP.preferences(context).edit().putInt("mapLimit", value.coerceIn(1,MAP_MAX)).apply()
        }
    }
}

internal fun configuredEffort(json: String): String? =
    runCatching { (AiJson.parseToJsonElement(json).jsonObject["reasoning"] as? JsonPrimitive)?.content }.getOrNull()

/** Keep unrelated advanced options, including Responses summary controls. Never mutate a shared client. */
internal fun ChatOptions.withEffort(choice: String?, dialect: ApiDialect): ChatOptions {
    if (choice == null) return this
    val level = ReasoningEffort.fromWire(choice)
    require(level != null || choice == "default" || choice == "none") { "未知思考档位" }
    val body = extraBody.orEmpty().toMutableMap()
    body.remove("reasoning_effort")
    val nested = (body.remove("reasoning") as? JsonObject).orEmpty().toMutableMap()
    nested.remove("effort")
    if (dialect == ApiDialect.OPENAI_RESPONSES) {
        if (choice != "default") nested["effort"] = JsonPrimitive(choice)
        if (nested.isNotEmpty()) body["reasoning"] = JsonObject(nested)
    } else {
        require(choice != "none") { "当前接口无法确认关闭思考，请重新选择思考强度" }
        if (dialect == ApiDialect.CLAUDE) body.remove("thinking")
        if (dialect == ApiDialect.GEMINI) {
            val generation = body["generationConfig"] as? JsonObject
            if (generation != null) {
                val updated = (generation - "thinkingConfig").toMutableMap()
                if (level != null) updated["thinkingConfig"] = buildJsonObject { put("thinkingBudget", level.budgetTokens) }
                body["generationConfig"] = JsonObject(updated)
            }
        }
    }
    return copy(reasoning = level, extraBody = JsonObject(body))
}
