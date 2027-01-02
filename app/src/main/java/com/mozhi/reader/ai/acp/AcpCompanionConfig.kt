package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.acp.protocol.*
import com.mozhi.reader.core.acp.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.JsonObject

internal suspend fun AcpClient.newSession(route: AcpRepository.RouteSnapshot): JsonObject =
    if (route.connection.mode == AcpEndpointMode.BRIDGE) newSession(cwd = null, mcpServers = emptyList())
    else newSession(route.profile.workingDirectory.trim().ifBlank { "/" }, emptyList())

internal suspend fun AcpClient.rejectSetupPermissions() = serverRequests.collect { frame ->
    respond(frame.id, permissionOutcomeJson(AcpPermissionOutcome.Cancelled))
}

internal fun AcpBookRouteKey.sessionMarker(sessionId: String, bookId: Long) =
    AcpReaderSessionMarker(profileId, connectionId, profileRevision, connectionRevision, sessionId, bookId)

internal fun AcpRepository.RouteSnapshot.key() =
    AcpBookRouteKey(profile.id, connection.id, profile.routeRevision, connection.routeRevision)

internal suspend fun AcpRepository.probeCompanionConfig(
    route: AcpRepository.RouteSnapshot,
    bookId: Long,
    client: AcpClient,
    validateRoute: () -> Unit
): List<AcpConfigOption> = try {
    coroutineScope {
        val requests = launch(start = CoroutineStart.UNDISPATCHED) { client.rejectSetupPermissions() }
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) { state.collect { validateRoute() } }
        try {
            validateRoute()
            client.connect()
            client.initialize()
            val result = client.newSession(route)
            val id = requireNotNull(result.string("sessionId"))
            markReaderSession(route.key().sessionMarker(id, bookId))
            validateRoute()
            parseConfigOptionsFromSessionResult(result)
        } finally {
            watcher.cancel()
            requests.cancel()
        }
    }
} finally {
    withContext(NonCancellable) { runCatching { client.close() } }
}

internal fun AcpConfigOption.accepts(override: AcpBookConfigOverride): Boolean =
    id == override.optionId && source == override.source && valueType == override.valueType &&
        if (valueType == AcpConfigValueType.BOOLEAN) override.value in setOf("true", "false")
        else choices.any { it.value == override.value }

internal fun AcpConfigOption.overrideWith(value: String) = AcpBookConfigOverride(id, value, source, valueType, category)

internal fun List<AcpConfigOption>.previewOverrides(overrides: Map<String, AcpBookConfigOverride>) = map { option ->
    overrides[option.id]?.takeIf(option::accepts)?.let { option.copy(currentValue = it.value) } ?: option
}

internal fun List<AcpConfigOption>.updatedBy(update: AcpSessionUpdate): List<AcpConfigOption> =
    when (update) {
        is AcpSessionUpdate.ConfigOptionsUpdate -> replaceModernConfig(update.configOptions)
        is AcpSessionUpdate.CurrentModeUpdate -> map {
            if ((it.category == "mode" || it.id == "mode") && update.currentModeId.isNotBlank())
                it.copy(currentValue = update.currentModeId) else it
        }
        else -> this
    }

internal fun List<AcpConfigOption>.replaceModernConfig(options: List<AcpConfigOption>): List<AcpConfigOption> =
    options + filter { legacy ->
        legacy.source != AcpConfigOptionSource.CONFIG_OPTION &&
            options.none { it.id == legacy.id || it.category == legacy.category }
    }

/** Merge a config setter result without dropping unrelated options or fabricating legacy model confirmation. */
internal fun List<AcpConfigOption>.mergeConfigSetResult(
    option: AcpConfigOption,
    requestedValue: String,
    result: JsonObject
): Pair<List<AcpConfigOption>, Boolean> {
    if ("configOptions" in result) {
        val merged = replaceModernConfig(parseConfigOptionsArray(result["configOptions"]))
        return merged to true
    }
    if ("models" in result && option.source == AcpConfigOptionSource.LEGACY_MODEL) {
        val modelId = result.obj("models")?.string("currentModelId") ?: result.string("currentModelId")
        val updated = if (modelId != null) {
            map { actual ->
                if (actual.id == option.id && actual.source == option.source && actual.accepts(option.overrideWith(modelId)))
                    actual.copy(currentValue = modelId)
                else actual
            }
        } else this
        return updated to (modelId != null)
    }
    if ("modes" in result && option.source == AcpConfigOptionSource.LEGACY_MODE) {
        val modeId = result.obj("modes")?.string("currentModeId") ?: result.string("currentModeId")
        val effective = modeId ?: requestedValue
        val updated = map { actual ->
            if (actual.id == option.id && actual.source == option.source && actual.accepts(option.overrideWith(effective)))
                actual.copy(currentValue = effective)
            else actual
        }
        return updated to true
    }
    val critical = option.overrideWith(requestedValue).isCritical()
    val confirmed = if (option.source == AcpConfigOptionSource.LEGACY_MODEL)
        result.obj("models")?.string("currentModelId") ?: result.string("currentModelId")
    else null
    val effective = confirmed ?: requestedValue.takeUnless { critical }
    val updated = map { actual ->
        if (option == actual && effective != null && actual.accepts(option.overrideWith(effective)))
            actual.copy(currentValue = effective)
        else actual
    }
    return updated to (!critical || confirmed != null)
}

internal class AcpRemoteConfig(
    private val client: AcpClient,
    private val id: String,
    initial: List<AcpConfigOption>,
    private val publish: (List<AcpConfigOption>) -> Unit
) {
    private val lock = Any()
    @Volatile var options = initial
        private set

    private fun update(transform: (List<AcpConfigOption>) -> List<AcpConfigOption>) = synchronized(lock) {
        options = transform(options)
        publish(options)
    }

    fun accept(notification: AcpClientNotification) {
        val params = notification.params as? JsonObject ?: return
        if (notification.method != "session/update" || params.string("sessionId") != id) return
        val raw = params.obj("update") ?: return
        if (raw.string("sessionUpdate") !in setOf("config_option_update", "current_mode_update")) return
        val change = parseSessionUpdate(raw)
        update { it.updatedBy(change) }
    }

    suspend fun applySaved(overrides: Map<String, AcpBookConfigOverride>, unavailable: () -> Throwable, validateRoute: () -> Unit) {
        overrides.values.sortedBy { override ->
            val option = options.find { it.accepts(override) }
            when (option?.category) { "model" -> 0; "mode" -> 1; else -> 2 }
        }.forEach { override ->
            val critical = override.isCritical() || options.any { it.id == override.optionId && it.overrideWith(override.value).isCritical() }
            val option = options.firstOrNull { it.accepts(override) }
            if (option == null) {
                if (critical) throw unavailable()
                return@forEach
            }
            validateRoute()
            if (option.currentValue != override.value) try {
                set(option, override.value)
            } catch (error: AcpRpcException) {
                validateRoute()
                if (!error.isRejectedConfig()) throw error
                if (critical) throw unavailable()
            }
            if (critical && options.none { it.accepts(override) && it.currentValue == override.value }) throw unavailable()
        }
        validateRoute()
        verifySaved(overrides, unavailable)
    }

    fun verifySaved(overrides: Map<String, AcpBookConfigOverride>, unavailable: () -> Throwable) {
        // A later setting or reused session may change the model after it was accepted.
        overrides.values.filter { override -> override.isCritical() ||
            options.any { it.id == override.optionId && it.overrideWith(override.value).isCritical() }
        }.forEach { override ->
            if (options.none { it.accepts(override) && it.currentValue == override.value }) throw unavailable()
        }
    }

    suspend fun set(option: AcpConfigOption, value: String) {
        val result = when (option.source) {
            AcpConfigOptionSource.CONFIG_OPTION -> client.setConfigOption(id, option.id, value, option.valueType)
            AcpConfigOptionSource.LEGACY_MODEL -> client.setModel(id, value)
            AcpConfigOptionSource.LEGACY_MODE -> client.setMode(id, value)
        }
        client.awaitNotifications()
        update { current ->
            current.mergeConfigSetResult(option, value, result).first
        }
    }
}

/** Only change a setting that this exact agent advertised. Explicit per-book overrides take precedence. */
internal suspend fun AcpRemoteConfig.applyTaskEffort(value: String?, local: Map<String, AcpBookConfigOverride> = emptyMap(),
    unavailable: () -> Throwable) {
    if (value == null || value == "default") return
    val efforts = options.filter { it.category?.lowercase() in effortIds || it.id.lowercase() in effortIds }
    if (efforts.any { opt -> local[opt.id]?.let { opt.accepts(it) && opt.currentValue == it.value } == true }) return
    val (option, choice) = efforts.firstNotNullOfOrNull { opt ->
        opt.choices.firstOrNull { it.value.equals(value, ignoreCase = true) }?.let { opt to it.value }
    } ?: throw unavailable()
    if (option.currentValue != choice) try {
        set(option, choice)
    } catch (error: AcpRpcException) {
        if (!error.isRejectedConfig()) throw error
        throw unavailable()
    }
    if (options.none { it.accepts(option.overrideWith(choice)) && it.currentValue == choice }) throw unavailable()
}

private val effortIds = setOf("effort", "thought_level", "reasoning", "reasoning_effort", "reasoning_level", "thinking", "thinking_level")
internal fun AcpBookConfigOverride.isCritical(): Boolean =
    source == AcpConfigOptionSource.LEGACY_MODEL || category?.lowercase() == "model" || optionId.lowercase() == "model" ||
        category?.lowercase() in effortIds || optionId.lowercase() in effortIds

private fun AcpRpcException.isRejectedConfig(): Boolean {
    if (isAcpAuthenticationRequired()) return false
    if (error.code == -32601 || error.code == -32602) return true
    return listOf("unknown", "invalid", "unsupported", "not found").any { error.message.contains(it, ignoreCase = true) } &&
        listOf("option", "value", "model", "mode").any { error.message.contains(it, ignoreCase = true) }
}
