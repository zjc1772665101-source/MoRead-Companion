package com.mozhi.reader.core.acp

import org.junit.Assert.*
import org.junit.Test

class AcpEndpointSecurityTest {
    @Test fun routeChangesIsolateRemoteSessionPointers() = kotlinx.coroutines.test.runTest {
        val directory = java.nio.file.Files.createTempDirectory("acp-route-test").toFile()
        val context = io.mockk.mockk<android.content.Context>()
        io.mockk.every { context.noBackupFilesDir } returns directory
        io.mockk.every { context.getSharedPreferences(any(), any()) } returns io.mockk.mockk(relaxed = true)
        val repo = AcpRepository(context, io.mockk.mockk(relaxed = true))
        val connection = AcpConnectionConfig("c", "First", "https://example.com/old")
        val a = AcpAgentProfile("p", "c", "Reader", "reader")
        val c2 = connection.copy(id = "other")
        repo.saveConnection(connection); repo.saveConnection(c2); repo.saveProfile(a); repo.saveProfile(a.copy(id = "p2", connectionId = "other"))
        suspend fun remember() = repo.recordRecentSession(AcpRecentSessionRecord("p", "c", "remote-old"))
        remember(); repo.recordRecentSession(AcpRecentSessionRecord("p2", "other", "unrelated"))
        repo.saveConnection(connection.copy(name = "Renamed")); repo.saveProfile(a.copy(name = "Other label"))
        assertEquals(2, repo.state.value.recentSessions.size)
        repo.saveProfile(a.copy(agentId = "another")); assertEquals(listOf("unrelated"), repo.state.value.recentSessions.map { it.remoteSessionId })
        remember(); repo.saveConnection(connection.copy(endpointUrl = "https://example.com/new"))
        assertEquals(listOf("unrelated"), repo.state.value.recentSessions.map { it.remoteSessionId })
        remember(); repo.saveConnection(connection, newToken = "test-only")
        assertEquals(listOf("unrelated"), repo.state.value.recentSessions.map { it.remoteSessionId })
    }
    @Test fun securityAndOrigins() {
        assertTrue(validateAndNormalizeEndpoint("http://example.com", AcpEndpointMode.BRIDGE, false).isFailure)
        assertTrue(validateAndNormalizeEndpoint("http://example.com", AcpEndpointMode.BRIDGE, true).isSuccess)
        assertTrue(validateAndNormalizeEndpoint("https://u:p@example.com", AcpEndpointMode.BRIDGE, false).isFailure)
        assertTrue(validateAndNormalizeEndpoint("https://example.com?a=1&token=x", AcpEndpointMode.BRIDGE, false).isFailure)
        assertTrue(validateAndNormalizeEndpoint("https://example.com/#x", AcpEndpointMode.BRIDGE, false).isFailure)
        assertEquals("https://example.com:443", endpointOrigin("wss://EXAMPLE.com/path"))
        assertEquals(endpointOrigin("wss://example.com"), endpointOrigin("https://example.com"))
        assertNotEquals(endpointOrigin("http://example.com"), endpointOrigin("https://example.com"))
    }
    @Test fun bridgeQueryRejectedWhileDirectPreservesNonSecretQuery() {
        val url = "https://example.com/channel?route=one"
        assertTrue(validateAndNormalizeEndpoint(url, AcpEndpointMode.BRIDGE, false).isFailure)
        assertEquals(url, validateAndNormalizeEndpoint(url, AcpEndpointMode.DIRECT_WEBSOCKET, false).getOrThrow())
    }
    @Test fun urls() {
        assertEquals("https://example.com/base/v1/agents", buildBridgeAgentsUrl("wss://example.com/base/v1/acp/", false).getOrThrow())
        val config = AcpConnectionConfig("c", "name", "https://example.com/base", AcpEndpointMode.BRIDGE)
        assertTrue(buildWebSocketUrl(config, "a b").isFailure)
        assertEquals("wss://example.com/base/v1/acp?agent=a-b", buildWebSocketUrl(config, "a-b").getOrThrow())
        assertEquals("wss://example.com/path", buildWebSocketUrl(config.copy(endpointUrl = "https://example.com/path", mode = AcpEndpointMode.DIRECT_WEBSOCKET), "").getOrThrow())
    }
}
