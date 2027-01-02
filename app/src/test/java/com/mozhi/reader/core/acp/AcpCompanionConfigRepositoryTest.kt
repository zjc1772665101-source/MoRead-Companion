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

    @Test fun restoreCleanupRetainsDeviceRoutesAndLibraryOverridesWhileClearingBookStateAndReceipts() = runTest {
        val repo = repository()
        val bridge = repo.saveConnection(AcpConnectionConfig("c", "Bridge", "https://bridge.test"))
        val profile = repo.saveProfile(AcpAgentProfile("p", bridge.id, "Agent", "agent"))
        repo.setBookCompanionProfile(7, profile.id)
        repo.setBookCompanionProfile(8, null, apiModelId = 42L)
        repo.setBookLookup(7, AcpBookLookupGrant(profile.id, bridge.id, 0, 0), allow = true)
        repo.setBookConfigOverride(7, repo.load().bookRouteKey(7)!!, model)
        repo.setLibraryCompanionProfile(profile.id)
        repo.setLibraryConfigOverride(repo.load().libraryRouteKey()!!, toggle)
        repo.markReaderSession(AcpReaderSessionMarker(profile.id, bridge.id, 0, 0, "book-session", 7))
        repo.markReaderSession(AcpReaderSessionMarker(profile.id, bridge.id, 0, 0, "library-session", ACP_LIBRARY_SESSION_BOOK_ID))
        val receiptsDir = java.io.File(folder.root, "acp-action-receipts").apply { mkdirs() }
        java.io.File(receiptsDir, "receipt.json").writeText("""{"ok":true}""")

        val context = mockk<Context>()
        every { context.noBackupFilesDir } returns folder.root
        every { context.getSharedPreferences(any(), any()) } returns mockk(relaxed = true)
        AcpRepository.clearBookScopedStateOnDisk(context)

        val restoredRepo = repository()
        val restored = restoredRepo.load()
        assertEquals(listOf(bridge.id), restored.connections.map { it.id })
        assertEquals(listOf(profile.id), restored.profiles.map { it.id })
        assertEquals(profile.id, restored.libraryCompanionProfileId)
        assertEquals(mapOf(toggle.optionId to toggle), restored.libraryConfigOverrides?.overrides)
        assertEquals(listOf("library-session"), restored.readerSessions.map { it.remoteSessionId })
        assertEquals(setOf("book-session"), restoredRepo.privateTaskIds(listOf("book-session", "library-session")))
        assertTrue(restored.bookCompanionProfiles.isEmpty())
        assertTrue(restored.bookApiModels.isEmpty())
        assertTrue(restored.bookLookupGrants.isEmpty())
        assertTrue(restored.bookConfigOverrides.isEmpty())
        assertFalse(receiptsDir.exists())
    }

    @Test fun restoreCleanupThrowsWhenReceiptDeletionFailsAndSucceedsAfterUnlock() = runTest {
        val receiptsDir = java.io.File(folder.root, "acp-action-receipts").apply { mkdirs() }
        val receiptFile = java.io.File(receiptsDir, "locked.json").apply { writeText("""{"ok":true}""") }
        val context = mockk<Context>()
        every { context.noBackupFilesDir } returns folder.root
        every { context.getSharedPreferences(any(), any()) } returns mockk(relaxed = true)

        java.io.RandomAccessFile(receiptFile, "rw").use { lock ->
            val locked = runCatching { AcpRepository.clearBookScopedStateOnDisk(context) }
            // On Windows, an open handle blocks deletion; on platforms allowing unlink, ensure clean removal.
            if (receiptFile.exists()) {
                assertTrue(locked.exceptionOrNull() is IllegalStateException)
            } else {
                assertTrue(locked.isSuccess)
            }
            lock.channel.force(false)
        }
        AcpRepository.clearBookScopedStateOnDisk(context)
        assertFalse(receiptsDir.exists())
    }

    @Test fun profileOverridesMigrateLegacyLibraryOverridesSupportBookOnlyToggleAndSurviveRestore() = runTest {
        val repo = repository()
        val bridge = repo.saveConnection(AcpConnectionConfig("c", "Bridge", "https://bridge.test"))
        val profile = repo.saveProfile(AcpAgentProfile("p", bridge.id, "Agent", "agent"))
        repo.setBookCompanionProfile(7, profile.id)
        repo.setBookCompanionProfile(8, profile.id)
        repo.setLibraryCompanionProfile(profile.id)
        val route = repo.load().routeKey(profile.id)!!

        // Legacy library override migrates seamlessly into profile default on next global update.
        repo.setLibraryConfigOverride(route, toggle)
        val namedModel = model.copy(displayValue = "Fast Model", optionName = "Model")
        repo.setProfileConfigOverride(route, namedModel)
        val afterMigrate = repo.load()
        assertNull(afterMigrate.libraryConfigOverrides)
        assertEquals(mapOf(toggle.optionId to toggle, namedModel.optionId to namedModel), afterMigrate.effectiveProfileOverrides(route))
        assertEquals(afterMigrate.effectiveProfileOverrides(route), afterMigrate.effectiveBookOverrides(7, route))
        assertEquals(afterMigrate.effectiveProfileOverrides(route), afterMigrate.effectiveLibraryOverrides(route))
        assertTrue(afterMigrate.effectiveProfileOverrides(route).savedSummary("On", "Off").contains("Fast Model"))

        // Per-book scope isolates book 7 without affecting book 8 or global defaults.
        repo.setBookConfigOverrideScope(7, route, bookOnly = true)
        assertTrue(repo.load().hasBookOnlyConfig(7, route))
        val overrideToggle = toggle.copy(value = "false", optionName = "Think")
        repo.setBookConfigOverride(7, route, overrideToggle)
        assertEquals("false", repo.load().effectiveBookOverrides(7, route)["think"]?.value)
        assertEquals("true", repo.load().effectiveBookOverrides(8, route)["think"]?.value)
        repo.setBookConfigOverrideScope(7, route, bookOnly = false)
        assertFalse(repo.load().hasBookOnlyConfig(7, route))
        assertEquals("true", repo.load().effectiveBookOverrides(7, route)["think"]?.value)

        // Restore clears book grants/overrides while retaining device-level profile defaults and free-chat toggles.
        repo.setFreeChatContextOptions(injectPresets = true, injectMask = true)
        val context = mockk<Context>()
        every { context.noBackupFilesDir } returns folder.root
        every { context.getSharedPreferences(any(), any()) } returns mockk(relaxed = true)
        AcpRepository.clearBookScopedStateOnDisk(context)
        val restored = repository().load()
        assertEquals(mapOf(toggle.optionId to toggle, namedModel.optionId to namedModel), restored.effectiveProfileOverrides(route))
        assertTrue(restored.freeChatInjectPresets)
        assertTrue(restored.freeChatInjectMask)
    }
}
