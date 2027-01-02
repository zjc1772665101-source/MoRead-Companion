package com.mozhi.reader.core.acp

import kotlinx.serialization.Serializable

@Serializable enum class AcpEndpointMode { BRIDGE, DIRECT_WEBSOCKET }
@Serializable data class AcpConnectionConfig(val id: String, val name: String, val endpointUrl: String, val mode: AcpEndpointMode = AcpEndpointMode.BRIDGE, val allowCleartext: Boolean = false, val createdAt: Long = 0L, val updatedAt: Long = 0L, val routeRevision: Long = 0L)
@Serializable data class AcpAgentProfile(val id: String, val connectionId: String, val name: String, val agentId: String, val description: String = "", val tags: List<String> = emptyList(), val createdAt: Long = 0L, val updatedAt: Long = 0L, val workingDirectory: String = "", val routeRevision: Long = 0L)
data class AcpDiscoveredAgent(val id: String, val name: String, val description: String = "", val tags: List<String> = emptyList())
internal fun AcpConnectionConfig.sameRoute(other: AcpConnectionConfig) =
    mode == other.mode && allowCleartext == other.allowCleartext &&
        validateAndNormalizeEndpoint(endpointUrl, mode, allowCleartext).getOrNull() == validateAndNormalizeEndpoint(other.endpointUrl, other.mode, other.allowCleartext).getOrNull()
internal fun AcpAgentProfile.sameRoute(other: AcpAgentProfile) = connectionId == other.connectionId && agentId == other.agentId && workingDirectory == other.workingDirectory
@Serializable data class AcpRecentSessionRecord(val profileId: String, val connectionId: String, val remoteSessionId: String, val title: String = "", val updatedAt: Long = 0L, val supportsLoad: Boolean? = null, val supportsResume: Boolean? = null)
@Serializable data class AcpReaderSessionMarker(val profileId: String, val connectionId: String, val profileRevision: Long, val connectionRevision: Long, val remoteSessionId: String, val bookId: Long)

@Serializable enum class AcpConfigOptionSource { CONFIG_OPTION, LEGACY_MODEL, LEGACY_MODE }
@Serializable enum class AcpConfigValueType { SELECT, BOOLEAN }

@Serializable
data class AcpBookRouteKey(
    val profileId: String,
    val connectionId: String,
    val profileRevision: Long,
    val connectionRevision: Long
)

@Serializable
data class AcpBookConfigOverride(
    val optionId: String,
    val value: String,
    val source: AcpConfigOptionSource = AcpConfigOptionSource.CONFIG_OPTION,
    val valueType: AcpConfigValueType = AcpConfigValueType.SELECT,
    val category: String? = null,
    val displayValue: String? = null,
    val optionName: String? = null
)

@Serializable
data class AcpBookRouteConfig(
    val route: AcpBookRouteKey,
    val overrides: Map<String, AcpBookConfigOverride> = emptyMap()
)

@Serializable
data class AcpTaskModelBinding(
    val route: AcpBookRouteKey,
    val override: AcpBookConfigOverride
)

@Serializable
data class AcpPersistedState(
    val version: Int = 1,
    val connections: List<AcpConnectionConfig> = emptyList(),
    val profiles: List<AcpAgentProfile> = emptyList(),
    val recentSessions: List<AcpRecentSessionRecord> = emptyList(),
    val lastActiveProfileId: String? = null,
    val bookCompanionProfiles: Map<Long, String> = emptyMap(),
    val readerSessions: List<AcpReaderSessionMarker> = emptyList(),
    val bookLookupGrants: Map<Long, AcpBookLookupGrant> = emptyMap(),
    val libraryLookupGrant: AcpBookLookupGrant? = null,
    val defaultAllowBookLookup: Boolean = false,
    val bookLookupDenials: Map<Long, AcpBookLookupGrant> = emptyMap(),
    val libraryLookupDenial: AcpBookLookupGrant? = null,
    val bookConfigOverrides: Map<Long, AcpBookRouteConfig> = emptyMap(),
    val libraryCompanionProfileId: String? = null,
    val libraryConfigOverrides: AcpBookRouteConfig? = null,
    val profileConfigOverrides: Map<String, AcpBookRouteConfig> = emptyMap(),
    val freeChatInjectPresets: Boolean = false,
    val freeChatInjectMask: Boolean = false,
    // Explicit API choices are local-device references; absent means inherit unless an ACP profile is pinned.
    val bookApiModels: Map<Long, Long> = emptyMap(),
    // Derived from this device's task picker; never duplicated in ACP JSON or a backup.
    @kotlinx.serialization.Transient val globalBook: AcpBookRouteKey? = null,
    @kotlinx.serialization.Transient val globalLibrary: AcpBookRouteKey? = null,
    @kotlinx.serialization.Transient val globalChatSelection: String? = null,
    @kotlinx.serialization.Transient val globalBookModel: AcpBookConfigOverride? = null,
    @kotlinx.serialization.Transient val globalBookModelCorrupt: Boolean = false,
    @kotlinx.serialization.Transient val globalLibraryModel: AcpBookConfigOverride? = null,
    @kotlinx.serialization.Transient val globalLibraryModelCorrupt: Boolean = false
)

internal fun AcpPersistedState.bookProfile(book: Long) = if (book in bookApiModels) null
    else bookCompanionProfiles[book] ?: globalBook?.profileId
internal fun AcpPersistedState.bookFollowsGlobal(book: Long) =
    book !in bookApiModels && book !in bookCompanionProfiles
/** Retain the API-only scope captured when a derived task was scheduled, even after a route change. */
internal fun AcpPersistedState.memoryRequiresApi(book: Long, capturedApiOnly: Boolean): Boolean =
    capturedApiOnly || book in bookApiModels
internal fun AcpPersistedState.libraryProfile() = libraryCompanionProfileId ?: globalLibrary?.profileId
fun AcpPersistedState.bookRouteKey(book: Long): AcpBookRouteKey? =
    if (book in bookApiModels) null
    else if (book in bookCompanionProfiles) routeKey(bookCompanionProfiles[book])
    else globalBook?.takeIf { routeKey(it.profileId) == it }
fun AcpPersistedState.libraryRouteKey(): AcpBookRouteKey? =
    if (libraryCompanionProfileId != null) routeKey(libraryCompanionProfileId)
    else globalLibrary?.takeIf { routeKey(it.profileId) == it }

internal fun AcpPersistedState.routeKey(profileId: String?): AcpBookRouteKey? {
    val profile = profiles.find { it.id == profileId } ?: return null
    val connection = connections.find { it.id == profile.connectionId } ?: return null
    return AcpBookRouteKey(profile.id, connection.id, profile.routeRevision, connection.routeRevision)
}

fun AcpPersistedState.effectiveProfileOverrides(route: AcpBookRouteKey): Map<String, AcpBookConfigOverride> =
    profileConfigOverrides[route.profileId]?.takeIf { it.route == route }?.overrides.orEmpty()

fun AcpPersistedState.hasBookOnlyConfig(bookId: Long, route: AcpBookRouteKey): Boolean =
    bookConfigOverrides[bookId]?.route == route

internal fun AcpBookConfigOverride.displayLabel(): String =
    displayValue?.takeIf(String::isNotBlank) ?: value

internal fun Map<String, AcpBookConfigOverride>.activeModelOverride(): AcpBookConfigOverride? =
    values.firstOrNull { it.isModelOverride() }

internal fun Map<String, AcpBookConfigOverride>.withModelOverride(
    override: AcpBookConfigOverride?
): Map<String, AcpBookConfigOverride> =
    if (override == null) this
    else filterValues { !it.isModelOverride() } + (override.optionId to override)

fun AcpPersistedState.effectiveBookOverrides(bookId: Long, route: AcpBookRouteKey): Map<String, AcpBookConfigOverride> =
    bookConfigOverrides[bookId]?.takeIf { it.route == route }?.overrides
        ?: effectiveProfileOverrides(route).let { base ->
            if (bookFollowsGlobal(bookId) && globalBook == route) base.withModelOverride(globalBookModel)
            else base
        }

fun AcpPersistedState.effectiveLibraryOverrides(route: AcpBookRouteKey): Map<String, AcpBookConfigOverride> =
    libraryConfigOverrides?.takeIf { it.route == route }?.overrides
        ?: effectiveProfileOverrides(route).let { base ->
            if (libraryCompanionProfileId == null && globalLibrary == route) base.withModelOverride(globalLibraryModel)
            else base
        }

internal val ACP_EFFORT_IDS = setOf(
    "effort", "thought_level", "reasoning", "reasoning_effort", "reasoning_level", "thinking", "thinking_level"
)

internal fun isAcpModelKey(category: String?, id: String): Boolean =
    category?.equals("model", ignoreCase = true) == true || id.equals("model", ignoreCase = true)

internal fun isAcpEffortKey(category: String?, id: String): Boolean =
    category?.lowercase() in ACP_EFFORT_IDS || id.lowercase() in ACP_EFFORT_IDS

internal fun isAcpModeKey(category: String?, id: String): Boolean =
    category?.equals("mode", ignoreCase = true) == true || id.equals("mode", ignoreCase = true)

internal fun AcpBookConfigOverride.isModelOverride(): Boolean =
    source == AcpConfigOptionSource.LEGACY_MODEL || isAcpModelKey(category, optionId)

internal fun AcpBookConfigOverride.isEffortOverride(): Boolean =
    isAcpEffortKey(category, optionId)

internal fun AcpBookConfigOverride.isPermissionMode(): Boolean =
    source == AcpConfigOptionSource.LEGACY_MODE || isAcpModeKey(category, optionId)

internal fun AcpBookConfigOverride.isCritical(): Boolean = isModelOverride() || isEffortOverride()

internal fun AcpBookConfigOverride.displayPriority(): Int = when {
    isModelOverride() -> 0
    isEffortOverride() -> 1
    isPermissionMode() -> 2
    else -> 3
}

fun Map<String, AcpBookConfigOverride>.savedSummary(onLabel: String, offLabel: String): String =
    values.sortedBy(AcpBookConfigOverride::displayPriority).map { override ->
        if (override.valueType == AcpConfigValueType.BOOLEAN) {
            val label = if (override.value == "true") onLabel else offLabel
            val name = override.optionName?.takeIf(String::isNotBlank) ?: override.optionId
            "$name ($label)"
        } else {
            override.displayValue?.takeIf(String::isNotBlank) ?: override.value
        }
    }.take(3).joinToString(" · ")

// Reader session markers use the book id for single-book turns and zero for library turns.
internal const val ACP_LIBRARY_SESSION_BOOK_ID = 0L
