package com.mozhi.reader.ai.client

import com.mozhi.reader.core.acp.*
import com.mozhi.reader.core.database.entity.ModelRole
import org.junit.Assert.*
import org.junit.Test

class AcpTaskRoutesTest {
    private val primary = AcpBookRouteKey("p", "c", 1, 1)
    private val other = AcpBookRouteKey("a", "b", 1, 2)
    private fun role(r: ModelRole) = AcpTaskRoutes.key(r)
    private fun task(t: AiTask) = AcpTaskRoutes.key(t.role, t)
    @Test fun everyTextTaskCanBeRoutedWithoutClaimingDedicatedModalities() {
        val bindings = AcpTaskRoutes.textRoles.associate { role(it) to primary }
        for (t in AiTask.entries) assertEquals(t.name, primary, AcpTaskRoutes.effective(t.role, t, bindings, emptyMap()) { null })
        for (r in listOf(ModelRole.IMAGE, ModelRole.EMBEDDING, ModelRole.RERANK, ModelRole.TTS))
            assertNull(AcpTaskRoutes.effective(r, null, bindings + (role(r) to primary), emptyMap()) { null })
    }
    @Test fun lookupFallbackUsesActualRoleDespiteRetainedChatApiAssignment() {
        val bindings = mapOf(role(ModelRole.CHAT) to primary)
        val old = mapOf<ModelRole, Long?>(ModelRole.CHAT to 17L)
        assertNull(AcpTaskRoutes.effective(ModelRole.CHEAP, AiTask.LOOK, bindings, old) { null })
        assertEquals(primary, AcpTaskRoutes.effective(ModelRole.CHAT, AiTask.LOOK, bindings, old) { null })
        assertNull(AcpTaskRoutes.effective(ModelRole.CHAT, AiTask.LOOK, bindings, old) { 23L })
    }
    @Test fun taskAndExplicitParentPrecedenceDoesNotHideAnUnusableBinding() {
        val bad = AcpBookRouteKey("", "", -1, -1)
        val routes = mapOf(role(ModelRole.CHEAP) to primary, task(AiTask.MAP) to other)
        assertEquals(other, AcpTaskRoutes.effective(ModelRole.CHEAP, AiTask.BAND, routes, emptyMap()) { null })
        assertEquals(bad, AcpTaskRoutes.effective(ModelRole.CHEAP, AiTask.BAND, routes + (task(AiTask.BAND) to bad), emptyMap()) { null })
        assertNull(AcpTaskRoutes.effective(ModelRole.CHEAP, AiTask.BAND, routes, emptyMap()) { if (it == AiTask.BAND) 5L else null })
        assertNull(AcpTaskRoutes.effective(ModelRole.PROACTIVE_ANNOTATION, AiTask.ANNOTATE, routes,
            mapOf(ModelRole.PROACTIVE_ANNOTATION to 3L)) { null })
    }
    @Test fun explicitBookApiSelectionNeverInheritsGlobalAcpOrBookLookup() {
        val c = AcpConnectionConfig(id="c", name="Fixture", endpointUrl="https://fixture.invalid", routeRevision=1)
        val p = AcpAgentProfile(id="p", connectionId="c", name="Agent", agentId="fixture", routeRevision=1)
        val start = AcpPersistedState(connections=listOf(c), profiles=listOf(p), globalBook=primary)
        val pinned = start.copy(bookApiModels=mapOf(3L to 42L))
        assertNull(pinned.bookProfile(3)); assertNull(pinned.bookRouteKey(3)); assertNull(pinned.lookupRoute(3))
        assertFalse(pinned.bookFollowsGlobal(3))
        assertEquals(primary, pinned.bookRouteKey(4)); assertTrue(pinned.bookFollowsGlobal(4))
        // Even a locally deserialized conflict cannot send to an external agent accidentally.
        assertNull(pinned.copy(bookCompanionProfiles=mapOf(3L to "p")).bookRouteKey(3))
        assertEquals(primary, pinned.copy(bookApiModels=emptyMap()).bookRouteKey(3))
        val roundTrip = kotlinx.serialization.json.Json.decodeFromString(AcpPersistedState.serializer(),
            kotlinx.serialization.json.Json.encodeToString(AcpPersistedState.serializer(), pinned))
        assertEquals(42L, roundTrip.bookApiModels[3L]); assertNull(roundTrip.globalBook)
    }
    @Test fun derivedWorkRetainsApiOnlyScopeFromTheOriginatingTurn() {
        val pinned = AcpPersistedState(bookApiModels = mapOf(3L to 42L))
        assertTrue(pinned.memoryRequiresApi(3, false))
        assertFalse(pinned.memoryRequiresApi(4, false))
        // A queued summary must not become eligible for a background ACP merely because
        // the user has since returned this book to the global selection.
        val changed = pinned.copy(bookApiModels = emptyMap())
        assertTrue(changed.memoryRequiresApi(3, true))
        assertFalse(changed.memoryRequiresApi(4, false))
    }
    @Test fun inheritedChatNeverGrantsLookupAndReturningToADifferentSelectionInvalidatesConsent() {
        val c = AcpConnectionConfig(id="c", name="Fixture", endpointUrl="https://fixture.invalid", routeRevision=1)
        val p = AcpAgentProfile(id="p", connectionId="c", name="Agent", agentId="fixture", routeRevision=1)
        val s = AcpPersistedState(connections=listOf(c), profiles=listOf(p), globalBook=primary,
            globalLibrary=primary, globalChatSelection="first")
        assertEquals(primary, s.bookRouteKey(3))
        val grant = requireNotNull(s.lookupRoute(3))
        assertNull(s.bookLookupGrants[3L])
        val accepted = s.withLookupDecision(3, grant, true)
        assertNull(accepted.bookLookupGrants[4L])
        assertNotEquals(grant, accepted.copy(globalChatSelection="reselected").lookupRoute(3))
        val stale = accepted.copy(connections=listOf(c.copy(routeRevision=2)))
        assertNull(stale.bookRouteKey(3)); assertNull(stale.lookupRoute(3)); assertNull(stale.libraryRouteKey())
        assertNull(s.copy(libraryCompanionProfileId="removed").libraryRouteKey())
    }
}
