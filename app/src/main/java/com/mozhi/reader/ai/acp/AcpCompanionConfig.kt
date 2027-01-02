package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.acp.protocol.*
import com.mozhi.reader.ai.acp.transport.AcpTransport
import com.mozhi.reader.ai.acp.transport.WebSocketAcpTransport
import com.mozhi.reader.core.acp.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.serialization.json.JsonObject
import okhttp3.OkHttpClient

internal fun AcpRepository.RouteSnapshot.createTransport(
    http: OkHttpClient,
    factory: ((AcpAgentProfile, AcpConnectionConfig) -> AcpTransport)? = null
): AcpTransport = factory?.invoke(profile, connection)
    ?: WebSocketAcpTransport(http, buildWebSocketUrl(connection, profile.agentId).getOrThrow(), token)

internal fun AcpRepository.RouteSnapshot.createClient(
    http: OkHttpClient,
    scope: CoroutineScope,
    factory: ((AcpAgentProfile, AcpConnectionConfig) -> AcpTransport)? = null
): AcpClient = AcpClient(createTransport(http, factory), scope)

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

internal data class AcpConfigProbeResult(
    val options: List<AcpConfigOption>,
    val modelConfirmed: Boolean = true,
    val fullSnapshot: Boolean = true
)

internal suspend fun AcpRepository.probeCompanionConfig(
    route: AcpRepository.RouteSnapshot,
    bookId: Long?,
    client: AcpClient,
    applyModelOverride: AcpBookConfigOverride? = null,
    validateRoute: () -> Unit
): AcpConfigProbeResult = try {
    coroutineScope {
        val requests = launch(start = CoroutineStart.UNDISPATCHED) { client.rejectSetupPermissions() }
        val watcher = launch(start = CoroutineStart.UNDISPATCHED) { state.collect { validateRoute() } }
        try {
            validateRoute()
            client.connect()
            client.initialize()
            val result = client.newSession(route)
            val id = requireNotNull(result.string("sessionId"))
            if (bookId != null) markReaderSession(route.key().sessionMarker(id, bookId))
            else markTaskSession(route.key(), id)
            validateRoute()
            val initial = parseConfigOptionsFromSessionResult(result)
            if (applyModelOverride != null && applyModelOverride.isModelOverride()) {
                val modelOption = initial.firstOrNull { it.accepts(applyModelOverride) }
                    ?: return@coroutineScope AcpConfigProbeResult(initial, modelConfirmed = false, fullSnapshot = true)
                if (modelOption.currentValue == applyModelOverride.value) {
                    return@coroutineScope AcpConfigProbeResult(initial, modelConfirmed = true, fullSnapshot = true)
                }
                val remoteConfig = AcpRemoteConfig(client, id, initial) {}
                client.notificationHandler = remoteConfig::accept
                var failed = false
                try {
                    remoteConfig.set(modelOption, applyModelOverride.value)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    failed = true
                }
                validateRoute()
                val confirmed = !failed && remoteConfig.options.any {
                    it.accepts(applyModelOverride) && it.currentValue == applyModelOverride.value
                }
                return@coroutineScope if (confirmed) {
                    AcpConfigProbeResult(remoteConfig.options, modelConfirmed = true, fullSnapshot = true)
                } else {
                    AcpConfigProbeResult(initial, modelConfirmed = false, fullSnapshot = true)
                }
            }
            AcpConfigProbeResult(initial, modelConfirmed = true, fullSnapshot = true)
        } finally {
            watcher.cancel()
            requests.cancel()
        }
    }
} finally {
    withContext(NonCancellable) { runCatching { client.close() } }
}

internal fun Map<String, AcpBookConfigOverride>.incompatibleWith(
    options: List<AcpConfigOption>,
    fullSnapshot: Boolean = true
): Map<String, AcpBookConfigOverride> = filterValues { override ->
    if (override.isModelOverride()) false
    else {
        val matching = options.any { it.id == override.optionId }
        when {
            matching -> options.none { it.accepts(override) }
            fullSnapshot && override.isEffortOverride() -> true
            else -> false
        }
    }
}

internal fun AcpConfigOption.accepts(override: AcpBookConfigOverride): Boolean =
    id == override.optionId && source == override.source && valueType == override.valueType &&
        if (valueType == AcpConfigValueType.BOOLEAN) override.value in setOf("true", "false")
        else choices.any { it.value == override.value }

internal fun AcpConfigOption.overrideWith(value: String) = AcpBookConfigOverride(
    optionId = id,
    value = value,
    source = source,
    valueType = valueType,
    category = category,
    displayValue = if (valueType == AcpConfigValueType.BOOLEAN) null else choices.find { it.value == value }?.name ?: value,
    optionName = name
)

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

    suspend fun applySaved(overrides: Map<String, AcpBookConfigOverride>, unavailable: () -> Throwable, validateRoute: () -> Unit) =
        applyOverrides(
            overrides = overrides,
            excludePermissionMode = false,
            isStrict = { override, option ->
                override.isCritical() || option?.overrideWith(override.value)?.isCritical() == true
            },
            unavailable = unavailable,
            validateRoute = { validateRoute() }
        )

    fun verifySaved(overrides: Map<String, AcpBookConfigOverride>, unavailable: () -> Throwable) =
        verifyOverrides(
            overrides = overrides,
            excludePermissionMode = false,
            isStrict = { override, option ->
                override.isCritical() || option?.overrideWith(override.value)?.isCritical() == true
            },
            unavailable = unavailable
        )

    suspend fun applyProfileDefaults(
        overrides: Map<String, AcpBookConfigOverride>,
        excludePermissionMode: Boolean = false,
        strictModelUnavailable: (() -> Throwable)? = null,
        validateRoute: suspend () -> Unit
    ) = applyOverrides(
        overrides = overrides,
        excludePermissionMode = excludePermissionMode,
        isStrict = { override, option ->
            strictModelUnavailable != null && (override.isModelOverride() || option?.isModelOption() == true)
        },
        unavailable = strictModelUnavailable,
        validateRoute = validateRoute
    )

    fun verifyStrictModels(
        overrides: Map<String, AcpBookConfigOverride>,
        excludePermissionMode: Boolean = false,
        unavailable: () -> Throwable
    ) = verifyOverrides(
        overrides = overrides,
        excludePermissionMode = excludePermissionMode,
        isStrict = { override, option -> override.isModelOverride() || option?.isModelOption() == true },
        unavailable = unavailable
    )

    private suspend fun applyOverrides(
        overrides: Map<String, AcpBookConfigOverride>,
        excludePermissionMode: Boolean,
        isStrict: (AcpBookConfigOverride, AcpConfigOption?) -> Boolean,
        unavailable: (() -> Throwable)?,
        validateRoute: suspend () -> Unit
    ) {
        overrides.values.sortedBy { override ->
            val option = options.find { it.accepts(override) }
            when {
                option?.isModelOption() == true || override.isModelOverride() -> 0
                option?.isPermissionMode() == true || override.isPermissionMode() -> 1
                else -> 2
            }
        }.forEach { override ->
            val option = options.firstOrNull { it.accepts(override) }
            if (excludePermissionMode && (override.isPermissionMode() || option?.isPermissionMode() == true)) {
                return@forEach
            }
            val strict = isStrict(override, option)
            if (option == null) {
                if (strict && unavailable != null) throw unavailable()
                return@forEach
            }
            validateRoute()
            if (option.currentValue != override.value) try {
                set(option, override.value)
            } catch (error: AcpRpcException) {
                validateRoute()
                if (!error.isRejectedConfig()) throw error
                if (strict && unavailable != null) throw unavailable()
            }
            if (strict && unavailable != null && options.none { it.accepts(override) && it.currentValue == override.value }) {
                throw unavailable()
            }
        }
        validateRoute()
        if (unavailable != null) verifyOverrides(overrides, excludePermissionMode, isStrict, unavailable)
    }

    private fun verifyOverrides(
        overrides: Map<String, AcpBookConfigOverride>,
        excludePermissionMode: Boolean,
        isStrict: (AcpBookConfigOverride, AcpConfigOption?) -> Boolean,
        unavailable: () -> Throwable
    ) {
        overrides.values.forEach { override ->
            val option = options.firstOrNull { it.accepts(override) }
            if (excludePermissionMode && (override.isPermissionMode() || option?.isPermissionMode() == true)) return@forEach
            if (isStrict(override, option) && options.none { it.accepts(override) && it.currentValue == override.value }) {
                throw unavailable()
            }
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
    val efforts = options.filter(AcpConfigOption::isEffortOption)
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

internal fun AcpConfigOption.isModelOption(): Boolean =
    source == AcpConfigOptionSource.LEGACY_MODEL || isAcpModelKey(category, id)

internal fun AcpConfigOption.isEffortOption(): Boolean = isAcpEffortKey(category, id)

internal fun AcpConfigOption.isPermissionMode(): Boolean =
    source == AcpConfigOptionSource.LEGACY_MODE || isAcpModeKey(category, id)

internal fun AcpConfigOption.displayPriority(): Int = when {
    isModelOption() -> 0
    isEffortOption() -> 1
    isPermissionMode() -> 2
    else -> 3
}

private fun AcpRpcException.isRejectedConfig(): Boolean {
    if (isAcpAuthenticationRequired()) return false
    if (error.code == -32601 || error.code == -32602) return true
    return listOf("unknown", "invalid", "unsupported", "not found").any { error.message.contains(it, ignoreCase = true) } &&
        listOf("option", "value", "model", "mode").any { error.message.contains(it, ignoreCase = true) }
}
