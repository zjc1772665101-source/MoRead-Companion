package com.mozhi.reader.core.acp

import android.content.Context
import com.mozhi.reader.core.security.ApiKeyStore
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AcpCompanionConfigRepositoryTest {
    @get:Rule val folder = TemporaryFolder()
    private val model = AcpBookConfigOverride("model", "fast", AcpConfigOptionSource.LEGACY_MODEL)
    private val toggle = AcpBookConfigOverride("think", "true", valueType = AcpConfigValueType.BOOLEAN)

    private fun repository(): AcpRepository {
        val context = mockk<Context>()
        every { context.noBackupFilesDir } returns folder.root
        every { context.getSharedPreferences(any(), any()) } returns mockk(relaxed = true)
        return AcpRepository(context, mockk<ApiKeyStore>(relaxed = true))
    }

    @Test fun legacyStateDecodesWithIndependentDefaults() {
        val saved = Json.decodeFromString<AcpPersistedState>("""{"version":1,"bookCompanionProfiles":{"7":"p"}}""")
        assertTrue(saved.bookConfigOverrides.isEmpty())
        assertNull(saved.libraryCompanionProfileId)
        assertNull(saved.libraryConfigOverrides)
    }

    @Test fun directAndBridgeOverridesPersistIndependentlyAndDoNotSurviveRouteChanges() = runTest {
        val repo = repository()
        val direct = repo.saveConnection(AcpConnectionConfig("direct", "Direct", "wss://direct.test/agent", AcpEndpointMode.DIRECT_WEBSOCKET))
        val bridge = repo.saveConnection(AcpConnectionConfig("bridge", "Bridge", "https://bridge.test", AcpEndpointMode.BRIDGE))
        val reader = repo.saveProfile(AcpAgentProfile("reader", direct.id, "Reader", "agent", workingDirectory = "/work"))
        val library = repo.saveProfile(AcpAgentProfile("library", bridge.id, "Library", "agent"))
        repo.setBookCompanionProfile(7, reader.id)
        repo.setBookCompanionProfile(8, library.id)
        repo.setLibraryCompanionProfile(library.id)
        val bookRoute = repo.load().bookRouteKey(7)!!
        val libRoute = repo.load().libraryRouteKey()!!
        repo.setBookConfigOverride(7, bookRoute, model)
        repo.setBookConfigOverride(8, libRoute, toggle)
        repo.setLibraryConfigOverride(libRoute, model)
        repo.setLibraryConfigOverride(libRoute, toggle)
        repo.markReaderSession(AcpReaderSessionMarker(library.id, bridge.id, 0, 0, "owned", 0))

        val restored = repository()
        val initial = restored.load()
        assertEquals(mapOf(model.optionId to model), initial.bookConfigOverrides[7]?.overrides)
        assertEquals(mapOf(toggle.optionId to toggle), initial.bookConfigOverrides[8]?.overrides)
        assertEquals(mapOf(model.optionId to model, toggle.optionId to toggle), initial.libraryConfigOverrides?.overrides)
        assertEquals("owned", initial.readerSessions.single().remoteSessionId)
        restored.saveConnection(direct.copy(name = "Renamed"))
        restored.saveProfile(library.copy(name = "Renamed"))
        assertEquals(initial.bookConfigOverrides, restored.load().bookConfigOverrides)
        assertEquals(initial.libraryConfigOverrides, restored.load().libraryConfigOverrides)

        restored.saveConnection(direct.copy(endpointUrl = "wss://changed.test/agent"))
        assertNull(restored.load().bookConfigOverrides[7])
        assertNotNull(restored.load().bookConfigOverrides[8])
        assertTrue(runCatching { restored.setBookConfigOverride(7, bookRoute, model) }.isFailure)
        restored.saveProfile(library.copy(agentId = "different"))
        assertNull(restored.load().libraryConfigOverrides)
        assertNull(restored.load().bookConfigOverrides[8])
        assertEquals(library.id, restored.load().libraryCompanionProfileId)
        assertTrue(runCatching { restored.setLibraryConfigOverride(libRoute, model) }.isFailure)
        assertEquals("owned", restored.load().readerSessions.single().remoteSessionId)
    }

    @Test fun selectingByBookAndDeletingProfilesOrConnectionsClearsOnlyAffectedOverrides() = runTest {
        val repo = repository()
        val bridge = repo.saveConnection(AcpConnectionConfig("c", "Bridge", "https://bridge.test"))
        val one = repo.saveProfile(AcpAgentProfile("p1", bridge.id, "One", "agent1"))
        val two = repo.saveProfile(AcpAgentProfile("p2", bridge.id, "Two", "agent2"))
        repo.setBookCompanionProfile(1, one.id)
        repo.setBookCompanionProfile(2, two.id)
        repo.setLibraryCompanionProfile(one.id)
        repo.setBookConfigOverride(1, repo.load().bookRouteKey(1)!!, model)
        repo.setBookConfigOverride(2, repo.load().bookRouteKey(2)!!, toggle)
        repo.setLibraryConfigOverride(repo.load().libraryRouteKey()!!, model)

        repo.setBookCompanionProfile(1, two.id)
        assertNull(repo.load().bookConfigOverrides[1])
        assertNotNull(repo.load().bookConfigOverrides[2])
        repo.deleteProfile(one.id)
        assertEquals(one.id, repo.load().libraryCompanionProfileId)
        assertNull(repo.load().libraryRouteKey())
        assertNull(repo.load().libraryConfigOverrides)
        assertNotNull(repo.load().bookConfigOverrides[2])
        repo.setLibraryCompanionProfile(two.id)
        repo.setLibraryConfigOverride(repo.load().libraryRouteKey()!!, toggle)
        repo.deleteConnection(bridge.id)
        assertEquals(two.id, repo.load().libraryCompanionProfileId)
        assertNull(repo.load().libraryRouteKey())
        assertNull(repo.load().libraryConfigOverrides)
        assertTrue(repo.load().bookConfigOverrides.isEmpty())
        assertEquals(two.id, repo.load().bookCompanionProfiles[2])
    }
}
