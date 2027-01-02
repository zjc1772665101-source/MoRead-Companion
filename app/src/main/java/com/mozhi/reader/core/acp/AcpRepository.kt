package com.mozhi.reader.core.acp

import android.content.Context
import android.content.SharedPreferences
import com.mozhi.reader.ai.client.AcpTaskRoutes
import com.mozhi.reader.ai.client.AiTask
import com.mozhi.reader.core.database.entity.ModelRole
import kotlinx.coroutines.flow.update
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
class AcpRepository @Inject constructor(
    @ApplicationContext private val context: Context,
    private val apiKeyStore: ApiKeyStore,
    private val transcriptStore: AcpTranscriptStore
) : SharedPreferences.OnSharedPreferenceChangeListener {
    internal constructor(context: Context, apiKeyStore: ApiKeyStore) : this(
        context, apiKeyStore, AcpTranscriptStore.forDir(File(context.noBackupFilesDir, "acp"))
    )
    private val file = File(context.noBackupFilesDir, "acp/acp_state.json")
    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Mutex()
    private var loaded = false
    private val mutableState = MutableStateFlow(AcpPersistedState())
    val state: StateFlow<AcpPersistedState> = mutableState

    private fun AcpPersistedState.withDefaults(): AcpPersistedState {
        val bindings = AcpTaskRoutes.bindings(context)
        val modelBindings = AcpTaskRoutes.modelBindings(context)
        fun selected(task: AiTask) = AcpTaskRoutes.resolve(ModelRole.CHAT, task, bindings, modelBindings, emptyMap()) { it.modelId(context) }
        val book = selected(AiTask.CHAT)
        val library = selected(AiTask.LIBRARY)
        return copy(
            globalBook = book?.route,
            globalLibrary = library?.route,
            globalChatSelection = AcpTaskRoutes.prefs(context).getString(AcpTaskRoutes.CHAT_SELECTION, null),
            globalBookModel = book?.modelOverride,
            globalBookModelCorrupt = book?.modelCorrupt == true,
            globalLibraryModel = library?.modelOverride,
            globalLibraryModelCorrupt = library?.modelCorrupt == true
        )
    }
    // Implement the listener on this @Singleton so R8 full mode cannot drop the strong reference.
    override fun onSharedPreferenceChanged(sharedPreferences: SharedPreferences?, key: String?) {
        if (key == null || key == AcpTaskRoutes.CHAT_SELECTION || key == AcpTaskRoutes.key(ModelRole.CHAT) ||
            key == AcpTaskRoutes.key(ModelRole.CHAT, AiTask.LIBRARY) ||
            key == AcpTaskRoutes.modelKey(ModelRole.CHAT) ||
            key == AcpTaskRoutes.modelKey(ModelRole.CHAT, AiTask.LIBRARY) ||
            key == "LIBRARY.model" || key == "CHAT.model") {
            mutableState.update { it.withDefaults() }
        }
    }
    init { AcpTaskRoutes.prefs(context).registerOnSharedPreferenceChangeListener(this) }

    private fun readLocked() {
        if (!loaded) {
            mutableState.value = (if (file.exists()) json.decodeFromString<AcpPersistedState>(file.readText()) else AcpPersistedState()).withDefaults()
            loaded = true
        } else {
            mutableState.update { it.withDefaults() }
        }
    }
    suspend fun load() = withContext(Dispatchers.IO) { lock.withLock { readLocked(); mutableState.value } }
    private fun persist(state: AcpPersistedState) {
        writeStateAtomically(file, "acp_state.json.tmp", json, state)
        mutableState.value = state.withDefaults()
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
            bookLookupGrants = if (changed) s.bookLookupGrants.filterValues { it.connectionId != config.id } else s.bookLookupGrants,
            libraryLookupGrant = if (changed && s.libraryLookupGrant?.connectionId == config.id) null else s.libraryLookupGrant,
            bookLookupDenials = if (changed) s.bookLookupDenials.filterValues { it.connectionId != config.id } else s.bookLookupDenials,
            libraryLookupDenial = if (changed && s.libraryLookupDenial?.connectionId == config.id) null else s.libraryLookupDenial).pruneConfigOverrides())
        if (!newToken.isNullOrBlank()) apiKeyStore.put(alias, newToken.trim())
        if (changed) transcriptStore.deleteByConnection(config.id)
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
            libraryLookupGrant = s.libraryLookupGrant?.takeUnless { it.connectionId == connectionId },
            bookLookupDenials = s.bookLookupDenials.filterValues { it.connectionId != connectionId },
            libraryLookupDenial = s.libraryLookupDenial?.takeUnless { it.connectionId == connectionId }).pruneConfigOverrides())
        apiKeyStore.removeDurably(credentialAlias(connectionId))
        transcriptStore.deleteByConnection(connectionId)
    } } }
    suspend fun saveProfile(profile: AcpAgentProfile): AcpAgentProfile {
        var changed = false
        val routed = mutate { s ->
            val connection = requireNotNull(s.connections.find { it.id == profile.connectionId })
            require(connection.mode != AcpEndpointMode.BRIDGE || validBridgeAgentId(profile.agentId))
            val old = s.profiles.find { it.id == profile.id }; changed = old?.sameRoute(profile) == false
            val next = profile.copy(routeRevision = (old?.routeRevision ?: 0L) + if (changed) 1L else 0L)
            s.copy(profiles = s.profiles.filterNot { it.id == profile.id } + next,
                recentSessions = if (changed) s.recentSessions.filterNot { it.profileId == profile.id } else s.recentSessions,
                bookLookupGrants = if (changed) s.bookLookupGrants.filterValues { it.profileId != profile.id } else s.bookLookupGrants,
                libraryLookupGrant = if (changed && s.libraryLookupGrant?.profileId == profile.id) null else s.libraryLookupGrant,
                bookLookupDenials = if (changed) s.bookLookupDenials.filterValues { it.profileId != profile.id } else s.bookLookupDenials,
                libraryLookupDenial = if (changed && s.libraryLookupDenial?.profileId == profile.id) null else s.libraryLookupDenial).pruneConfigOverrides() to next
        }
        if (changed) transcriptStore.deleteByProfile(profile.id)
        return routed
    }
    suspend fun deleteProfile(profileId: String) {
        mutate { s -> s.copy(profiles = s.profiles.filterNot { it.id == profileId }, recentSessions = s.recentSessions.filterNot { it.profileId == profileId }, lastActiveProfileId = s.lastActiveProfileId?.takeUnless { it == profileId },
            bookLookupGrants = s.bookLookupGrants.filterValues { it.profileId != profileId },
            libraryLookupGrant = s.libraryLookupGrant?.takeUnless { it.profileId == profileId },
            bookLookupDenials = s.bookLookupDenials.filterValues { it.profileId != profileId },
            libraryLookupDenial = s.libraryLookupDenial?.takeUnless { it.profileId == profileId }).pruneConfigOverrides() to Unit }
        transcriptStore.deleteByProfile(profileId)
    }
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
    suspend fun removeRecentSession(connectionId: String, profileId: String, remoteSessionId: String) {
        mutate { s -> s.copy(recentSessions = s.recentSessions.filterNot { it.connectionId == connectionId && it.profileId == profileId && it.remoteSessionId == remoteSessionId }) to Unit }
        transcriptStore.deleteSession(connectionId, profileId, remoteSessionId)
    }
    /** Record only opaque ownership metadata, never book text. Save before any book prompt leaves the app. */
    suspend fun markReaderSession(marker: AcpReaderSessionMarker) = mutate { s ->
        val route = if (marker.bookId == ACP_LIBRARY_SESSION_BOOK_ID) s.libraryRouteKey() else s.bookRouteKey(marker.bookId)
        require(route == AcpBookRouteKey(marker.profileId, marker.connectionId, marker.profileRevision, marker.connectionRevision))
        s.copy(readerSessions = (s.readerSessions + marker).distinct()) to Unit
    }
    private fun taskMarker(id: String): File = taskMarkerFile(context, id)
    internal suspend fun markTaskSession(route: AcpBookRouteKey, sessionId: String) = withContext(Dispatchers.IO) {
        require(load().routeKey(route.profileId) == route && sessionId.isNotBlank())
        val f = taskMarker(sessionId)
        check(f.parentFile?.mkdirs() == true || f.parentFile?.isDirectory == true)
        check(f.createNewFile() || f.isFile)
    }
    internal suspend fun privateTaskIds(ids: List<String>): Set<String> = withContext(Dispatchers.IO) {
        ids.filterTo(mutableSetOf()) { taskMarker(it).isFile }
    }
    /** An explicit per-book conversation engine. Missing profiles stay selected until the user chooses another engine. */
    suspend fun setBookCompanionProfile(bookId: Long, profileId: String?, apiModelId: Long? = null) = mutate { s ->
        require(bookId > 0 && (profileId == null || s.profiles.any { it.id == profileId }))
        require(apiModelId == null || (profileId == null && apiModelId > 0))
        val changed = s.bookCompanionProfiles[bookId] != profileId || s.bookApiModels[bookId] != apiModelId
        s.copy(bookCompanionProfiles = if (profileId == null) s.bookCompanionProfiles - bookId
            else s.bookCompanionProfiles + (bookId to profileId),
            bookApiModels = if (apiModelId == null) s.bookApiModels - bookId else s.bookApiModels + (bookId to apiModelId),
            bookLookupGrants = if (!changed) s.bookLookupGrants else s.bookLookupGrants - bookId,
            bookLookupDenials = if (!changed) s.bookLookupDenials else s.bookLookupDenials - bookId).pruneConfigOverrides() to Unit
    }

    suspend fun clearBookConfigOverrides(bookId: Long, expectedRoute: AcpBookRouteKey) = mutate { s ->
        require(s.bookRouteKey(bookId) == expectedRoute)
        s.copy(bookConfigOverrides = s.bookConfigOverrides - bookId) to Unit
    }

    suspend fun clearLibraryConfigOverrides(expectedRoute: AcpBookRouteKey) = mutate { s ->
        require(s.libraryRouteKey() == expectedRoute)
        s.copy(libraryConfigOverrides = null) to Unit
    }
    suspend fun setBookConfigOverride(bookId: Long, expectedRoute: AcpBookRouteKey, override: AcpBookConfigOverride) =
        mutate { s ->
            require(s.bookRouteKey(bookId) == expectedRoute)
            val config = s.bookConfigOverrides[bookId].withOverride(expectedRoute, override)
            s.copy(bookConfigOverrides = s.bookConfigOverrides + (bookId to config)) to Unit
        }

    suspend fun setLibraryCompanionProfile(profileId: String?) = mutate { s ->
        require(profileId == null || s.profiles.any { it.id == profileId })
        val changed = s.libraryCompanionProfileId != profileId
        s.copy(libraryCompanionProfileId = profileId,
            libraryLookupGrant = if (changed) null else s.libraryLookupGrant,
            libraryLookupDenial = if (changed) null else s.libraryLookupDenial).pruneConfigOverrides() to Unit
    }

    suspend fun setLibraryConfigOverride(expectedRoute: AcpBookRouteKey, override: AcpBookConfigOverride) =
        mutate { s ->
            require(s.libraryRouteKey() == expectedRoute)
            s.copy(libraryConfigOverrides = s.libraryConfigOverrides.withOverride(expectedRoute, override)) to Unit
        }

    suspend fun setProfileConfigOverride(expectedRoute: AcpBookRouteKey, override: AcpBookConfigOverride) =
        mutate { s ->
            require(s.routeKey(expectedRoute.profileId) == expectedRoute)
            val baseConfig = s.profileConfigOverrides[expectedRoute.profileId]?.takeIf { it.route == expectedRoute }
                ?: s.libraryConfigOverrides?.takeIf { it.route == expectedRoute }
            val updated = baseConfig.withOverride(expectedRoute, override)
            val clearedLibrary = s.libraryConfigOverrides?.takeUnless { it.route == expectedRoute }
            s.copy(
                profileConfigOverrides = s.profileConfigOverrides + (expectedRoute.profileId to updated),
                libraryConfigOverrides = clearedLibrary
            ) to Unit
        }

    suspend fun clearProfileConfigOverrides(expectedRoute: AcpBookRouteKey) = mutate { s ->
        require(s.routeKey(expectedRoute.profileId) == expectedRoute)
        val clearedLibrary = s.libraryConfigOverrides?.takeUnless { it.route == expectedRoute }
        s.copy(
            profileConfigOverrides = s.profileConfigOverrides - expectedRoute.profileId,
            libraryConfigOverrides = clearedLibrary
        ) to Unit
    }

    suspend fun pruneProfileConfigOverrides(
        expectedRoute: AcpBookRouteKey,
        expectedModel: AcpBookConfigOverride,
        staleOverrides: Map<String, AcpBookConfigOverride>
    ) {
        if (staleOverrides.isEmpty()) return
        mutate { s ->
            require(s.routeKey(expectedRoute.profileId) == expectedRoute)
            val current = s.profileConfigOverrides[expectedRoute.profileId]?.takeIf { it.route == expectedRoute }
                ?: return@mutate s to Unit
            if (current.overrides.activeModelOverride() != expectedModel) return@mutate s to Unit
            val filtered = current.overrides.filterNot { (id, value) -> staleOverrides[id] == value }
            if (filtered.size == current.overrides.size) return@mutate s to Unit
            val updated = if (filtered.isEmpty()) s.profileConfigOverrides - expectedRoute.profileId
            else s.profileConfigOverrides + (expectedRoute.profileId to current.copy(overrides = filtered))
            s.copy(profileConfigOverrides = updated) to Unit
        }
    }

    suspend fun pruneBookConfigOverrides(
        bookId: Long,
        expectedRoute: AcpBookRouteKey,
        expectedModel: AcpBookConfigOverride,
        staleOverrides: Map<String, AcpBookConfigOverride>
    ) {
        if (staleOverrides.isEmpty()) return
        mutate { s ->
            require(s.bookRouteKey(bookId) == expectedRoute)
            val current = s.bookConfigOverrides[bookId]?.takeIf { it.route == expectedRoute }
                ?: return@mutate s to Unit
            if (current.overrides.activeModelOverride() != expectedModel) return@mutate s to Unit
            val filtered = current.overrides.filterNot { (id, value) -> staleOverrides[id] == value }
            if (filtered.size == current.overrides.size) return@mutate s to Unit
            val updated = if (filtered.isEmpty()) s.bookConfigOverrides - bookId
            else s.bookConfigOverrides + (bookId to current.copy(overrides = filtered))
            s.copy(bookConfigOverrides = updated) to Unit
        }
    }

    suspend fun setBookConfigOverrideScope(bookId: Long, expectedRoute: AcpBookRouteKey, bookOnly: Boolean) =
        mutate { s ->
            require(s.bookRouteKey(bookId) == expectedRoute)
            val next = if (bookOnly) {
                val base = s.bookConfigOverrides[bookId]?.takeIf { it.route == expectedRoute }?.overrides
                    ?: s.effectiveBookOverrides(bookId, expectedRoute)
                s.bookConfigOverrides + (bookId to AcpBookRouteConfig(expectedRoute, base))
            } else {
                s.bookConfigOverrides - bookId
            }
            s.copy(bookConfigOverrides = next) to Unit
        }

    suspend fun updateFreeChatContextOptions(injectPresets: Boolean? = null, injectMask: Boolean? = null) = mutate { s ->
        s.copy(
            freeChatInjectPresets = injectPresets ?: s.freeChatInjectPresets,
            freeChatInjectMask = injectMask ?: s.freeChatInjectMask
        ) to Unit
    }

    suspend fun setFreeChatContextOptions(injectPresets: Boolean, injectMask: Boolean) =
        updateFreeChatContextOptions(injectPresets, injectMask)
    internal suspend fun setDefaultAllowBookLookup(enabled: Boolean) = mutate { s ->
        // Preserve per-book/library denials across global toggle flips so explicit opt-outs stay sticky.
        s.copy(defaultAllowBookLookup = enabled) to Unit
    }
    internal suspend fun setBookLookup(book: Long, expected: AcpBookLookupGrant, allow: Boolean) = mutate { s ->
        s.withLookupDecision(book, expected, allow) to Unit
    }
    internal suspend fun setLibraryLookup(expected: AcpBookLookupGrant, allow: Boolean) = mutate { s ->
        s.withLibraryLookupDecision(expected, allow) to Unit
    }
    suspend fun setLastActiveProfileId(profileId: String?) { mutate { s -> s.copy(lastActiveProfileId = profileId) to Unit } }

    companion object {
        /** Retain device-level connections, agents and library settings while clearing book-ID-scoped grants. */
        internal fun sanitizeBookStateForRestore(state: AcpPersistedState): AcpPersistedState = state.copy(
            bookCompanionProfiles = emptyMap(),
            bookApiModels = emptyMap(),
            bookLookupGrants = emptyMap(),
            libraryLookupGrant = null,
            defaultAllowBookLookup = false,
            bookLookupDenials = emptyMap(),
            libraryLookupDenial = null,
            bookConfigOverrides = emptyMap(),
            readerSessions = state.readerSessions.filter { it.bookId == ACP_LIBRARY_SESSION_BOOK_ID }
        )

        // Directory entries are keyed by a digest, so each task adds O(1) metadata instead of
        // rewriting every historic session or publishing a state change for every chapter.
        private fun taskMarkerFile(context: Context, id: String): File {
            val hash = java.security.MessageDigest.getInstance("SHA-256").digest(id.toByteArray())
                .joinToString("") { "%02x".format(it) }
            return File(File(File(context.noBackupFilesDir, "acp/private-tasks"), hash.take(2)), hash.drop(2))
        }

        private fun writeStateAtomically(file: File, tmpName: String, json: Json, state: AcpPersistedState) {
            check(file.parentFile?.mkdirs() == true || file.parentFile?.isDirectory == true)
            val tmp = File(file.parentFile, tmpName)
            tmp.outputStream().bufferedWriter().use { it.write(json.encodeToString(AcpPersistedState.serializer(), state)) }
            try {
                java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.ATOMIC_MOVE, java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
                java.nio.file.Files.move(tmp.toPath(), file.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING)
            }
        }

        internal fun clearBookScopedStateOnDisk(context: Context) {
            val file = File(context.noBackupFilesDir, "acp/acp_state.json")
            if (file.isFile) {
                val json = Json { ignoreUnknownKeys = true }
                val current = json.decodeFromString<AcpPersistedState>(file.readText())
                current.readerSessions
                    .filter { it.bookId != ACP_LIBRARY_SESSION_BOOK_ID && it.remoteSessionId.isNotBlank() }
                    .forEach { marker ->
                        val f = taskMarkerFile(context, marker.remoteSessionId)
                        check(f.parentFile?.mkdirs() == true || f.parentFile?.isDirectory == true)
                        check(f.createNewFile() || f.isFile)
                    }
                writeStateAtomically(file, "acp_state.json.restore.tmp", json, sanitizeBookStateForRestore(current))
            }
            val receipts = File(context.noBackupFilesDir, "acp-action-receipts")
            if (receipts.exists()) {
                check(receipts.deleteRecursively() && !receipts.exists()) {
                    "Failed to clear book-scoped ACP action receipts"
                }
            }
        }
    }
}

private fun AcpPersistedState.pruneConfigOverrides() = copy(
    bookConfigOverrides = bookConfigOverrides.filter { (book, config) -> bookRouteKey(book) == config.route },
    libraryConfigOverrides = libraryConfigOverrides?.takeIf { libraryRouteKey() == it.route },
    profileConfigOverrides = profileConfigOverrides.filter { (id, config) -> routeKey(id) == config.route }
)

private fun AcpBookRouteConfig?.withOverride(route: AcpBookRouteKey, override: AcpBookConfigOverride): AcpBookRouteConfig {
    val options = this?.takeIf { it.route == route }?.overrides.orEmpty()
    return AcpBookRouteConfig(route, options + (override.optionId to override))
}
