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
    val valueType: AcpConfigValueType = AcpConfigValueType.SELECT
)

@Serializable
data class AcpBookRouteConfig(
    val route: AcpBookRouteKey,
    val overrides: Map<String, AcpBookConfigOverride> = emptyMap()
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
    val bookConfigOverrides: Map<Long, AcpBookRouteConfig> = emptyMap(),
    val libraryCompanionProfileId: String? = null,
    val libraryConfigOverrides: AcpBookRouteConfig? = null
)

fun AcpPersistedState.bookRouteKey(book: Long): AcpBookRouteKey? = routeKey(bookCompanionProfiles[book])
fun AcpPersistedState.libraryRouteKey(): AcpBookRouteKey? = routeKey(libraryCompanionProfileId)

private fun AcpPersistedState.routeKey(profileId: String?): AcpBookRouteKey? {
    val profile = profiles.find { it.id == profileId } ?: return null
    val connection = connections.find { it.id == profile.connectionId } ?: return null
    return AcpBookRouteKey(profile.id, connection.id, profile.routeRevision, connection.routeRevision)
}

// Reader session markers use the book id for single-book turns and zero for library turns.
internal const val ACP_LIBRARY_SESSION_BOOK_ID = 0L
