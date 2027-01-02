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

    @Test fun subModelFollowsInheritanceChainStopsAtExplicitRouteAndFlagsCorrupt() {
        val pro = AcpBookConfigOverride("model", "model-pro", category = "model", displayValue = "Model Pro")
        val flash = AcpBookConfigOverride("model", "model-flash", category = "model", displayValue = "Model Flash")
        val mapModel = AcpBookConfigOverride("model", "model-map", category = "model", displayValue = "Model Map")
        val routes = mapOf(role(ModelRole.CHAT) to primary, role(ModelRole.CHEAP) to primary)
        val models = mapOf(
            AcpTaskRoutes.modelKey(ModelRole.CHAT) to AcpTaskModelBinding(primary, pro),
            AcpTaskRoutes.modelKey(ModelRole.CHEAP) to AcpTaskModelBinding(primary, flash)
        )
        // CHAT inherits to TRANSLATION and DISCUSS; CHEAP uses flash independently.
        assertEquals(pro, AcpTaskRoutes.resolve(ModelRole.TRANSLATION, AiTask.TRANSLATE, routes, models, emptyMap()) { null }?.modelOverride)
        assertEquals(pro, AcpTaskRoutes.resolve(ModelRole.CHAT, AiTask.DISCUSS, routes, models, emptyMap()) { null }?.modelOverride)
        assertEquals(flash, AcpTaskRoutes.resolve(ModelRole.CHEAP, AiTask.MAP, routes, models, emptyMap()) { null }?.modelOverride)
        assertEquals(flash, AcpTaskRoutes.resolve(ModelRole.PROACTIVE_ANNOTATION, AiTask.ANNOTATE, routes, models, emptyMap()) { null }?.modelOverride)

        // MAP overrides sub-model and BAND inherits MAP; route mismatch is skipped safely.
        val withMap = models + (AcpTaskRoutes.modelKey(ModelRole.CHEAP, AiTask.MAP) to AcpTaskModelBinding(primary, mapModel))
        assertEquals(mapModel, AcpTaskRoutes.resolve(ModelRole.CHEAP, AiTask.BAND, routes, withMap, emptyMap()) { null }?.modelOverride)
        val staleRoute = models + (AcpTaskRoutes.modelKey(ModelRole.TRANSLATION, AiTask.TRANSLATE) to AcpTaskModelBinding(other, mapModel))
        assertEquals(pro, AcpTaskRoutes.resolve(ModelRole.TRANSLATION, AiTask.TRANSLATE, routes, staleRoute, emptyMap()) { null }?.modelOverride)

        // Explicit route on child stops parent sub-model inheritance even for the same agent.
        val explicitChild = routes + (role(ModelRole.TRANSLATION) to primary)
        assertNull(AcpTaskRoutes.resolve(ModelRole.TRANSLATION, AiTask.TRANSLATE, explicitChild, models, emptyMap()) { null }?.modelOverride)

        // Different route revision ignores old sub-model binding.
        val bumped = AcpBookRouteKey("p", "c", 2, 1)
        val bumpedRoutes = mapOf(role(ModelRole.CHAT) to bumped)
        assertNull(AcpTaskRoutes.resolve(ModelRole.CHAT, AiTask.CHAT, bumpedRoutes, models, emptyMap()) { null }?.modelOverride)

        // Corrupt model binding fails closed without falling back to default model.
        val corruptModels = mapOf(AcpTaskRoutes.modelKey(ModelRole.CHAT) to AcpTaskRoutes.CORRUPT_MODEL_BINDING)
        val corruptResolved = AcpTaskRoutes.resolve(ModelRole.CHAT, AiTask.CHAT, routes, corruptModels, emptyMap()) { null }
        assertNotNull(corruptResolved)
        assertTrue(corruptResolved!!.modelCorrupt)
        assertNull(corruptResolved.modelOverride)

        // effectiveBookOverrides / effectiveLibraryOverrides prefer task sub-model over profile default, and bookOnly wins over global.
        val c = AcpConnectionConfig(id = "c", name = "Fixture", endpointUrl = "https://fixture.invalid", routeRevision = 1)
        val p = AcpAgentProfile(id = "p", connectionId = "c", name = "Agent", agentId = "fixture", routeRevision = 1)
        val profileDefault = AcpBookConfigOverride("legacy_m", "agent-default", category = "model", displayValue = "Default")
        val bookOnlyModel = AcpBookConfigOverride("model", "book-only", category = "model", displayValue = "Book Only")
        val state = AcpPersistedState(
            connections = listOf(c),
            profiles = listOf(p),
            profileConfigOverrides = mapOf("p" to AcpBookRouteConfig(primary, mapOf("legacy_m" to profileDefault))),
            bookConfigOverrides = mapOf(9L to AcpBookRouteConfig(primary, mapOf("model" to bookOnlyModel))),
            globalBook = primary,
            globalBookModel = pro,
            globalLibrary = primary,
            globalLibraryModel = flash
        )
        assertEquals(mapOf("model" to pro), state.effectiveBookOverrides(3L, primary))
        assertEquals(mapOf("model" to bookOnlyModel), state.effectiveBookOverrides(9L, primary))
        assertEquals(mapOf("model" to flash), state.effectiveLibraryOverrides(primary))
    }

    @Test fun restoreSettingsClearsBothRouteAndSubModelKeysAndBindingsIgnoresModelPrefix() {
        val backing = linkedMapOf<String, Any?>(
            AcpTaskRoutes.key(ModelRole.CHAT) to kotlinx.serialization.json.Json.encodeToString(AcpBookRouteKey.serializer(), primary),
            AcpTaskRoutes.modelKey(ModelRole.CHAT) to kotlinx.serialization.json.Json.encodeToString(
                AcpTaskModelBinding.serializer(),
                AcpTaskModelBinding(primary, AcpBookConfigOverride("model", "model-pro", category = "model"))
            ),
            AcpTaskRoutes.modelKey(ModelRole.CHEAP, AiTask.MAP) to "not-json"
        )
        val editor = io.mockk.mockk<android.content.SharedPreferences.Editor>()
        val staged = linkedMapOf<String, Any?>()
        val removed = mutableSetOf<String>()
        io.mockk.every { editor.remove(any()) } answers { removed += firstArg<String>(); editor }
        io.mockk.every { editor.putLong(any(), any()) } answers { staged[firstArg()] = secondArg<Long>(); editor }
        io.mockk.every { editor.putString(any(), any()) } answers { staged[firstArg()] = secondArg<String?>(); editor }
        io.mockk.every { editor.putInt(any(), any()) } answers { staged[firstArg()] = secondArg<Int>(); editor }
        io.mockk.every { editor.putBoolean(any(), any()) } answers { staged[firstArg()] = secondArg<Boolean>(); editor }
        io.mockk.every { editor.commit() } answers {
            removed.forEach { backing.remove(it) }
            backing.putAll(staged)
            true
        }
        val prefs = io.mockk.mockk<android.content.SharedPreferences>()
        io.mockk.every { prefs.all } answers { HashMap(backing) }
        io.mockk.every { prefs.edit() } returns editor
        val context = io.mockk.mockk<android.content.Context>()
        io.mockk.every { context.getSharedPreferences(AiTask.PREFS_NAME, android.content.Context.MODE_PRIVATE) } returns prefs

        // acp.model.* must never pollute AcpTaskRoutes.bindings().
        assertEquals(mapOf(AcpTaskRoutes.key(ModelRole.CHAT) to primary), AcpTaskRoutes.bindings(context))
        val parsedModels = AcpTaskRoutes.modelBindings(context)
        assertEquals("model-pro", parsedModels[AcpTaskRoutes.modelKey(ModelRole.CHAT)]?.override?.value)
        assertTrue(with(AcpTaskRoutes) { requireNotNull(parsedModels[AcpTaskRoutes.modelKey(ModelRole.CHEAP, AiTask.MAP)]).isCorrupt() })

        AiTask.restoreSettings(context, null)
        assertTrue(backing.keys.none { it.startsWith(AcpTaskRoutes.PREFIX) || it.startsWith(AcpTaskRoutes.MODEL_PREFIX) })
    }
}
