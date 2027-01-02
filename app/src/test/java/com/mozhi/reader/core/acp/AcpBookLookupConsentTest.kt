package com.mozhi.reader.core.acp

import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.json.Json

class AcpBookLookupConsentTest {
    private val conn=AcpConnectionConfig("cn","Bridge","https://example.invalid",routeRevision=2)
    private val prof=AcpAgentProfile("pf","cn","Agent","safe",routeRevision=3)
    private fun example()=AcpPersistedState(connections=listOf(conn), profiles=listOf(prof),bookCompanionProfiles=mapOf(1L to "pf", 2L to "pf"))
    @Test fun oldAndFreshStateDoNotGrantAccess(){
        assertTrue(Json.decodeFromString(AcpPersistedState.serializer(),"""{"version":1,"bookCompanionProfiles":{"1":"pf"}}""").bookLookupGrants.isEmpty())
        assertTrue(example().bookLookupGrants.isEmpty())
    }
    @Test fun explicitGrantIsPerBookAndCanBeRevoked(){
        val old=example();val route=old.lookupRoute(1)!!;val next=old.withLookupDecision(1,route,true)
        assertEquals(route,next.bookLookupGrants[1L]);assertNull(next.bookLookupGrants[2L])
        assertNull(next.withLookupDecision(1,route,false).bookLookupGrants[1L])
    }
    @Test fun routeRevisionPreventsStaleDialogOrRestoredRecordFromGranting(){
        val old=example();val route=old.lookupRoute(1)!!
        for(changed in listOf(old.copy(connections=listOf(conn.copy(routeRevision=3))),old.copy(profiles=listOf(prof.copy(routeRevision=4))))){
            assertNotEquals(route,changed.lookupRoute(1));assertFails {changed.withLookupDecision(1,route,true)}
        }
    }
    @Test fun directMissingOrCleartextRemoteNeverOfferLookups(){
        fun resolve(c:AcpConnectionConfig)=example().copy(connections=listOf(c)).lookupRoute(1)
        assertNull(resolve(conn.copy(mode=AcpEndpointMode.DIRECT_WEBSOCKET)))
        assertNull(resolve(conn.copy(endpointUrl="http://outside.invalid",allowCleartext=true)))
        assertNotNull(resolve(conn.copy(endpointUrl="http://127.0.0.1:4321",allowCleartext=true)))
        assertNull(example().copy(profiles=emptyList()).lookupRoute(1));assertNull(example().lookupRoute(0))
    }
    @Test fun defaultAllowAppliesOnlyToSecureBridgeRespectsDenialAndClearsOnRestore(){
        val base = example().copy(defaultAllowBookLookup = true, libraryCompanionProfileId = "pf")
        val book1 = base.lookupRoute(1)!!
        val book2 = base.lookupRoute(2)!!
        val lib = base.libraryLookupRoute()!!
        assertTrue(base.isBookLookupAllowed(1, book1))
        assertTrue(base.isBookLookupAllowed(2, book2))
        assertTrue(base.isLibraryLookupAllowed(lib))

        // Per-book denial overrides defaultAllow without touching other books.
        val deniedBook1 = base.withLookupDecision(1, book1, false)
        assertFalse(deniedBook1.isBookLookupAllowed(1, book1))
        assertTrue(deniedBook1.isBookLookupAllowed(2, book2))
        assertTrue(deniedBook1.withLookupDecision(1, book1, true).isBookLookupAllowed(1, book1))

        // Toggling defaultAllow off and back on must preserve explicit per-book/library denials.
        val deniedLib = base.withLibraryLookupDecision(lib, false)
        val toggledOff = deniedBook1.copy(libraryLookupDenial = deniedLib.libraryLookupDenial, defaultAllowBookLookup = false)
        val toggledOn = toggledOff.copy(defaultAllowBookLookup = true)
        assertFalse(toggledOn.isBookLookupAllowed(1, book1))
        assertFalse(toggledOn.isLibraryLookupAllowed(lib))
        assertTrue(toggledOn.isBookLookupAllowed(2, book2))

        // Library denial overrides defaultAllow and can be re-enabled.
        assertFalse(deniedLib.isLibraryLookupAllowed(lib))
        assertTrue(deniedLib.withLibraryLookupDecision(lib, true).isLibraryLookupAllowed(lib))

        // Cleartext remote and direct websocket stay blocked even when defaultAllow is true.
        val insecure = base.copy(connections = listOf(conn.copy(endpointUrl = "http://outside.invalid", allowCleartext = true)))
        assertFalse(insecure.isBookLookupAllowed(1))
        assertFalse(insecure.isLibraryLookupAllowed())
        val direct = base.copy(connections = listOf(conn.copy(mode = AcpEndpointMode.DIRECT_WEBSOCKET)))
        assertFalse(direct.isBookLookupAllowed(1))
        assertFalse(direct.isLibraryLookupAllowed())

        // Restoring another library resets defaultAllow and clears all grants/denials.
        val restored = AcpRepository.sanitizeBookStateForRestore(
            deniedBook1.copy(libraryLookupDenial = lib, bookLookupGrants = mapOf(2L to book2), libraryLookupGrant = lib)
        )
        assertFalse(restored.defaultAllowBookLookup)
        assertTrue(restored.bookLookupGrants.isEmpty())
        assertTrue(restored.bookLookupDenials.isEmpty())
        assertNull(restored.libraryLookupGrant)
        assertNull(restored.libraryLookupDenial)
    }
    private fun assertFails(block:()->Any?){var rejected=false;try{block()}catch(_:IllegalArgumentException){rejected=true};assertTrue(rejected)}
}
