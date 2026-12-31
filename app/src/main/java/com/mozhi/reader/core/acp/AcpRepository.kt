package com.mozhi.reader.core.acp

import android.content.Context
import com.mozhi.reader.core.security.ApiKeyStore
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

@Singleton
class AcpRepository @Inject constructor(@ApplicationContext context: Context, private val apiKeyStore: ApiKeyStore) {
    private val file = File(context.noBackupFilesDir, "acp/acp_state.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Mutex()
    private var loaded = false
    private val mutableState = MutableStateFlow(AcpPersistedState())
    val state: StateFlow<AcpPersistedState> = mutableState

    private fun readLocked() {
        if (!loaded) {
            if (file.exists()) mutableState.value = json.decodeFromString<AcpPersistedState>(file.readText())
            loaded = true
        }
    }
    suspend fun load() = withContext(Dispatchers.IO) { lock.withLock { readLocked(); mutableState.value } }
    private fun persist(state: AcpPersistedState) {
        check(file.parentFile?.mkdirs() == true || file.parentFile?.isDirectory == true)
        val tmp = File(file.parentFile, "acp_state.json.tmp")
        tmp.outputStream().bufferedWriter().use { it.write(json.encodeToString(AcpPersistedState.serializer(), state)) }
        try {
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
        }
        mutableState.value = state
    }
    private suspend fun <T> mutate(block: (AcpPersistedState) -> Pair<AcpPersistedState, T>): T = withContext(Dispatchers.IO) {
        lock.withLock { readLocked(); val (next, result) = block(mutableState.value); persist(next); result }
    }
    suspend fun saveConnection(config: AcpConnectionConfig, newToken: String? = null, clearToken: Boolean = false): AcpConnectionConfig = withContext(Dispatchers.IO) { lock.withLock {
        readLocked()
        val normalized = config.copy(endpointUrl = validateAndNormalizeEndpoint(config.endpointUrl, config.mode, config.allowCleartext).getOrThrow())
        val old = mutableState.value.connections.find { it.id == config.id }
        val alias = credentialAlias(config.id)
        if (clearToken || (old != null && endpointOrigin(old.endpointUrl) != endpointOrigin(normalized.endpointUrl))) apiKeyStore.removeDurably(alias)
        val s = mutableState.value
        val changed = old != null && (!old.sameRoute(normalized) || clearToken || !newToken.isNullOrBlank())
        val routed = normalized.copy(routeRevision = (old?.routeRevision ?: 0L) + if (changed) 1L else 0L)
        persist(s.copy(connections = s.connections.filterNot { it.id == config.id } + routed,
            recentSessions = if (changed) s.recentSessions.filterNot { it.connectionId == config.id } else s.recentSessions,
            bookLookupGrants = if (changed) s.bookLookupGrants.filterValues { it.connectionId != config.id } else s.bookLookupGrants).pruneConfigOverrides())
        if (!newToken.isNullOrBlank()) apiKeyStore.put(alias, newToken.trim())
        routed
    } }
    // The credential and its destination are captured under the same lock as every route edit.
    // Not a data class: the credential is never included in generated toString/equality/state.
    internal class RouteSnapshot(val profile: AcpAgentProfile, val connection: AcpConnectionConfig, val token: String?)
    internal suspend fun snapshotRoute(profileId: String): RouteSnapshot = withContext(Dispatchers.IO) {
        lock.withLock {
            readLocked()
            val profile = requireNotNull(mutableState.value.profiles.find { it.id == profileId })
            val connection = requireNotNull(mutableState.value.connections.find { it.id == profile.connectionId })
            RouteSnapshot(profile, connection, apiKeyStore.get(credentialAlias(connection.id)))
        }
    }
    fun hasToken(connectionId: String) = !getToken(connectionId).isNullOrBlank()
    fun getToken(connectionId: String): String? = apiKeyStore.get(credentialAlias(connectionId))
    suspend fun deleteConnection(connectionId: String) { withContext(Dispatchers.IO) { lock.withLock {
        readLocked(); val s = mutableState.value; val removedIds = s.profiles.filter { it.connectionId == connectionId }.map { it.id }.toSet()
        persist(s.copy(connections = s.connections.filterNot { it.id == connectionId }, profiles = s.profiles.filterNot { it.connectionId == connectionId }, recentSessions = s.recentSessions.filterNot { it.connectionId == connectionId }, lastActiveProfileId = s.lastActiveProfileId?.takeUnless { it in removedIds },
            bookLookupGrants = s.bookLookupGrants.filterValues { it.connectionId != connectionId },
            libraryCompanionProfileId = s.libraryCompanionProfileId?.takeUnless { it in removedIds }).pruneConfigOverrides())
        apiKeyStore.removeDurably(credentialAlias(connectionId))
    } } }
    suspend fun saveProfile(profile: AcpAgentProfile): AcpAgentProfile = mutate { s ->
        val connection = requireNotNull(s.connections.find { it.id == profile.connectionId })
        require(connection.mode != AcpEndpointMode.BRIDGE || validBridgeAgentId(profile.agentId))
        val old = s.profiles.find { it.id == profile.id }; val changed = old?.sameRoute(profile) == false
        val routed = profile.copy(routeRevision = (old?.routeRevision ?: 0L) + if (changed) 1L else 0L)
        s.copy(profiles = s.profiles.filterNot { it.id == profile.id } + routed,
            recentSessions = if (changed) s.recentSessions.filterNot { it.profileId == profile.id } else s.recentSessions,
            bookLookupGrants = if (changed) s.bookLookupGrants.filterValues { it.profileId != profile.id } else s.bookLookupGrants).pruneConfigOverrides() to routed
    }
    suspend fun deleteProfile(profileId: String) { mutate { s -> s.copy(profiles = s.profiles.filterNot { it.id == profileId }, recentSessions = s.recentSessions.filterNot { it.profileId == profileId }, lastActiveProfileId = s.lastActiveProfileId?.takeUnless { it == profileId },
        bookLookupGrants = s.bookLookupGrants.filterValues { it.profileId != profileId },
        libraryCompanionProfileId = s.libraryCompanionProfileId?.takeUnless { it == profileId }).pruneConfigOverrides() to Unit } }
    suspend fun upsertDiscoveredProfiles(connectionId: String, discovered: List<AcpDiscoveredAgent>): List<AcpAgentProfile> = mutate { s ->
        require(s.connections.any { it.id == connectionId })
        val now = System.currentTimeMillis()
        val profiles = discovered.distinctBy { it.id }.map { agent ->
            val old = s.profiles.find { it.connectionId == connectionId && it.agentId == agent.id }
            old?.copy(description = agent.description, tags = agent.tags, updatedAt = now) ?: AcpAgentProfile(UUID.randomUUID().toString(), connectionId, agent.name, agent.id, agent.description, agent.tags, now, now)
        }
        val ids = profiles.map { it.id }.toSet()
        s.copy(profiles = s.profiles.filterNot { it.id in ids } + profiles) to profiles
    }
    suspend fun recordRecentSession(record: AcpRecentSessionRecord) { mutate { s -> s.copy(recentSessions = (s.recentSessions.filterNot { it.connectionId == record.connectionId && it.profileId == record.profileId && it.remoteSessionId == record.remoteSessionId } + record).sortedByDescending { it.updatedAt }.take(50)) to Unit } }
    suspend fun removeRecentSession(connectionId: String, profileId: String, remoteSessionId: String) { mutate { s -> s.copy(recentSessions = s.recentSessions.filterNot { it.connectionId == connectionId && it.profileId == profileId && it.remoteSessionId == remoteSessionId }) to Unit } }
    /** Record only opaque ownership metadata, never book text. Save before any book prompt leaves the app. */
    suspend fun markReaderSession(marker: AcpReaderSessionMarker) = mutate { s ->
        val route = if (marker.bookId == ACP_LIBRARY_SESSION_BOOK_ID) s.libraryRouteKey() else s.bookRouteKey(marker.bookId)
        require(route == AcpBookRouteKey(marker.profileId, marker.connectionId, marker.profileRevision, marker.connectionRevision))
        s.copy(readerSessions = (s.readerSessions + marker).distinct()) to Unit
    }
    /** An explicit per-book conversation engine. Missing profiles stay selected until the user chooses another engine. */
    suspend fun setBookCompanionProfile(bookId: Long, profileId: String?) = mutate { s ->
        require(bookId > 0 && (profileId == null || s.profiles.any { it.id == profileId }))
        s.copy(bookCompanionProfiles = if (profileId == null) s.bookCompanionProfiles - bookId
            else s.bookCompanionProfiles + (bookId to profileId),
            bookLookupGrants = if (s.bookCompanionProfiles[bookId] == profileId) s.bookLookupGrants else s.bookLookupGrants - bookId).pruneConfigOverrides() to Unit
    }
    suspend fun setBookConfigOverride(bookId: Long, expectedRoute: AcpBookRouteKey, override: AcpBookConfigOverride) =
        mutate { s ->
            require(s.bookRouteKey(bookId) == expectedRoute)
            val config = s.bookConfigOverrides[bookId].withOverride(expectedRoute, override)
            s.copy(bookConfigOverrides = s.bookConfigOverrides + (bookId to config)) to Unit
        }

    suspend fun setLibraryCompanionProfile(profileId: String?) = mutate { s ->
        require(profileId == null || s.profiles.any { it.id == profileId })
        s.copy(libraryCompanionProfileId = profileId).pruneConfigOverrides() to Unit
    }

    suspend fun setLibraryConfigOverride(expectedRoute: AcpBookRouteKey, override: AcpBookConfigOverride) =
        mutate { s ->
            require(s.libraryRouteKey() == expectedRoute)
            s.copy(libraryConfigOverrides = s.libraryConfigOverrides.withOverride(expectedRoute, override)) to Unit
        }
    internal suspend fun setBookLookup(book: Long, expected: AcpBookLookupGrant, allow: Boolean) = mutate { s ->
        s.withLookupDecision(book, expected, allow) to Unit
    }
    suspend fun setLastActiveProfileId(profileId: String?) { mutate { s -> s.copy(lastActiveProfileId = profileId) to Unit } }
}

private fun AcpPersistedState.pruneConfigOverrides() = copy(
    bookConfigOverrides = bookConfigOverrides.filter { (book, config) -> bookRouteKey(book) == config.route },
    libraryConfigOverrides = libraryConfigOverrides?.takeIf { libraryRouteKey() == it.route }
)

private fun AcpBookRouteConfig?.withOverride(route: AcpBookRouteKey, override: AcpBookConfigOverride): AcpBookRouteConfig {
    val options = this?.takeIf { it.route == route }?.overrides.orEmpty()
    return AcpBookRouteConfig(route, options + (override.optionId to override))
}
