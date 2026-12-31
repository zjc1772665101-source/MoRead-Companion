package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.acp.protocol.*
import com.mozhi.reader.core.acp.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.JsonObject

internal suspend fun AcpClient.newSession(route: AcpRepository.RouteSnapshot): JsonObject =
    if (route.connection.mode == AcpEndpointMode.BRIDGE) newSession()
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

internal fun AcpConfigOption.overrideWith(value: String) = AcpBookConfigOverride(id, value, source, valueType)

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

private fun List<AcpConfigOption>.replaceModernConfig(options: List<AcpConfigOption>): List<AcpConfigOption> =
    options + filter { legacy ->
        legacy.source != AcpConfigOptionSource.CONFIG_OPTION &&
            options.none { it.id == legacy.id || it.category == legacy.category }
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

    suspend fun applySaved(overrides: Map<String, AcpBookConfigOverride>, validateRoute: () -> Unit) {
        overrides.values.sortedBy { override ->
            val option = options.find { it.accepts(override) }
            when (option?.category) { "model" -> 0; "mode" -> 1; else -> 2 }
        }.forEach { override ->
            val option = options.firstOrNull { it.accepts(override) } ?: return@forEach
            validateRoute()
            if (option.currentValue == override.value) return@forEach
            try {
                set(option, override.value)
            } catch (error: AcpRpcException) {
                validateRoute()
                if (!error.isRejectedConfig()) throw error
            }
        }
        validateRoute()
    }

    suspend fun set(option: AcpConfigOption, value: String) {
        val result = when (option.source) {
            AcpConfigOptionSource.CONFIG_OPTION -> client.setConfigOption(id, option.id, value, option.valueType)
            AcpConfigOptionSource.LEGACY_MODEL -> client.setModel(id, value)
            AcpConfigOptionSource.LEGACY_MODE -> client.setMode(id, value)
        }
        client.awaitNotifications()
        update { current ->
            if ("configOptions" in result) {
                current.replaceModernConfig(parseConfigOptionsArray(result["configOptions"]))
            } else {
                current.map { actual ->
                    if (option == actual && actual.accepts(option.overrideWith(value))) actual.copy(currentValue = value)
                    else actual
                }
            }
        }
    }
}

private fun AcpRpcException.isRejectedConfig(): Boolean {
    if (isAcpAuthenticationRequired()) return false
    if (error.code == -32601 || error.code == -32602) return true
    return listOf("unknown", "invalid", "unsupported", "not found").any { error.message.contains(it, ignoreCase = true) } &&
        listOf("option", "value", "model", "mode").any { error.message.contains(it, ignoreCase = true) }
}
