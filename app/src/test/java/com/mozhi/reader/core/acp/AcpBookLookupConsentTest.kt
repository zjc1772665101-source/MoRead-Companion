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
    private fun assertFails(block:()->Any?){var rejected=false;try{block()}catch(_:IllegalArgumentException){rejected=true};assertTrue(rejected)}
}
