package com.mozhi.reader.core.datastore

import androidx.datastore.core.okio.OkioStorage
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.PreferencesSerializer
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringSetPreferencesKey
import java.io.File
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import okio.FileSystem
import okio.Path.Companion.toPath
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class AnnotationSettingsPersistenceTest {
    @get:Rule val temporary = TemporaryFolder()

    // Android FileStorage uses File.renameTo, which cannot replace an existing file on
    // Windows. Keep real protobuf persistence while using Okio's portable atomic move.
    private fun createStore(name: String, scope: CoroutineScope) = PreferenceDataStoreFactory.create(
        storage = OkioStorage(
            fileSystem = FileSystem.SYSTEM,
            serializer = PreferencesSerializer,
            producePath = { File(temporary.root, name).absolutePath.toPath() }
        ),
        scope = scope
    )

    @Test fun displayAndAppendCountAreIndependentAndPersist() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = createStore("dwell.preferences_pb", scope)
            val repo = ReaderSettingsRepository(store)
            val defaults = repo.companionAutonomySettings.first()
            assertEquals(AnnotationDisplay.SMART, defaults.annotationDisplay)
            assertEquals(5, defaults.annotationAppendCount)
            repo.setAnnotationDisplay(AnnotationDisplay.COLLAPSED)
            repo.setAnnotationAppendCount(3)
            val restored = ReaderSettingsRepository(store).companionAutonomySettings.first()
            assertEquals(AnnotationDisplay.COLLAPSED, restored.annotationDisplay)
            assertEquals(3, restored.annotationAppendCount)
            assertEquals(defaults.annotationLimits, restored.annotationLimits)
            assertFalse(restored.proactiveAnnotationsEnabled)
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun recommendedSettingsApplyOnlyAfterConfirmationAndIndependentDecisionQuotaUsesSeconds() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = createStore("reading-defaults.preferences_pb", scope)
            val repo = ReaderSettingsRepository(store)
            val initial = repo.companionAutonomySettings.first()
            assertFalse(initial.proactiveAnnotationsEnabled)
            assertFalse(initial.annotationLiveDecision)
            assertEquals(60_000L, initial.decisionPause)
            repo.enableReadingDefaults()
            val enabled = repo.companionAutonomySettings.first()
            assertTrue(enabled.proactiveAnnotationsEnabled)
            assertTrue(enabled.annotationLiveDecision)
            assertEquals(AnnotationPreparation.CURRENT_AND_NEXT, AnnotationPreparation.from(enabled.annotationLimits))
            assertEquals(300, enabled.annotationLimits.dailyMax)
            assertEquals(150, enabled.decisionCap)

            repo.setCompanionAnnotationLimits(enabled.annotationLimits.copy(dailyMax = 1))
            repo.setLiveDecisionLimits(cap = 2, seconds = 5)
            val custom = ReaderSettingsRepository(store).companionAutonomySettings.first()
            assertEquals(5_000L, custom.decisionPause)
            assertEquals(2, custom.todayCap(1, true))
            assertEquals(1, custom.todayCap(1, false))
            val day = java.time.LocalDate.of(2026, 12, 1)
            val now = day.atTime(12, 0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            assertTrue(repo.claimLiveDecision(1, "a", 2, now, custom.decisionPause))
            assertEquals(1L, repo.liveDecisionWaitMillis(custom.decisionPause, now + 4_999))
            assertFalse(repo.claimLiveDecision(2, "b", 2, now + 4_999, custom.decisionPause))
            assertTrue(repo.claimLiveDecision(2, "b", 2, now + 5_000, custom.decisionPause))
            assertFalse(repo.claimLiveDecision(1, "a", 3, now + 10_000, custom.decisionPause))
            assertFalse(repo.claimLiveDecision(3, "c", 2, now + 10_000, custom.decisionPause))
            assertEquals(0 to 2, repo.dailyCounts(day.toEpochDay()).first())
            assertEquals(0 to 0, repo.dailyCounts(day.plusDays(1).toEpochDay()).first())
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun clockRollbackDoesNotReopenPaidBudgetsOrHideUsage() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = createStore("rollback.preferences_pb", scope)
            val settings = ReaderSettingsRepository(store)
            val quota = ProactiveAnnotationQuota(store)
            val day = java.time.LocalDate.of(2026, 12, 1)
            fun noon(offset: Long) = day.plusDays(offset).atTime(12, 0)
                .atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            val d = day.toEpochDay()
            quota.recordCreated(1, 1, 1, d)
            assertTrue(settings.claimLiveDecision(1, "first", 1, noon(0)))
            assertFalse(quota.reserve(ProactiveAnnotationLimits(dailyMax = 1), true, true, d - 1).accepted)
            assertFalse(settings.claimLiveDecision(2, "rollback", 1, noon(-1)))
            quota.recordCreated(0, 1, 1, d - 1)
            quota.recordImageFailure(d - 1)
            val kept = quota.snapshot(d)
            assertEquals(2, kept.voiceCount)
            assertEquals(2, kept.imageCount)
            assertEquals(1, kept.imageFailureCount)
            assertEquals(1 to 1, settings.dailyCounts(d - 1).first())
            assertEquals(0 to 0, settings.dailyCounts(d + 1).first())
            assertTrue(quota.reserve(ProactiveAnnotationLimits(dailyMax = 1), true, true, d + 1).accepted)
            assertTrue(settings.claimLiveDecision(2, "next", 1, noon(1)))
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun openUsageScreenResetsMediaCountersAtMidnightWithoutAnotherWrite() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val quota = ProactiveAnnotationQuota(createStore("midnight.preferences_pb", scope))
            val day = java.time.LocalDate.of(2026, 12, 1)
            quota.recordCreated(1, 2, 3, day.toEpochDay())
            val days = kotlinx.coroutines.flow.MutableStateFlow(day)
            val started = kotlinx.coroutines.CompletableDeferred<Unit>()
            val observed = async { quota.observe(days).onEach { started.complete(Unit) }.take(2).toList() }
            started.await()
            days.value = day.plusDays(1)
            assertEquals(listOf(ProactiveAnnotationQuotaState(day.toEpochDay(), 1, 2, 3),
                ProactiveAnnotationQuotaState(day.plusDays(1).toEpochDay())), observed.await())
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun backwardsClockStillHonorsTheMinimumPaidDecisionInterval() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val r = ReaderSettingsRepository(createStore("interval.preferences_pb", scope))
            val t = 1_700_000_000_000L
            assertTrue(r.claimLiveDecision(1, "a", 10, t, 5_000))
            assertEquals(5_000L, r.liveDecisionWaitMillis(5_000, t - 30_000))
            assertFalse(r.claimLiveDecision(2, "b", 10, t - 25_001, 5_000))
            assertTrue(r.claimLiveDecision(2, "b", 10, t - 25_000, 5_000))
            assertFalse(r.claimLiveDecision(3, "c", 10, t - 60_000, 5_000))
            assertTrue(r.claimLiveDecision(3, "c", 10, t - 55_000, 5_000))
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun skippingChaptersRestrictsContextUntilTheGapIsRead() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = createStore("annotation-boundary.preferences_pb", scope)
            val repo = ReaderSettingsRepository(store)
            repo.restrictAnnotationContext(1, 2)
            repo.restrictAnnotationContext(1, 100)
            repo.extendAnnotationContext(1, 99)
            assertEquals(mapOf(1L to 2), ReaderSettingsRepository(store).companionAutonomySettings.first().annotationContextBoundaries)
            repo.extendAnnotationContext(1, 3)
            assertEquals(mapOf(1L to 3), repo.companionAutonomySettings.first().annotationContextBoundaries)
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun liveDecisionsCanBeQuietBalancedOrLivelyAndReserveBeforeTheModelSpeaks() = runTest {
        val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
        try {
            val store=createStore("live.preferences_pb",scope)
            val r=ReaderSettingsRepository(store)
            assertFalse(r.companionAutonomySettings.first().annotationLiveDecision)
            r.setCompanionLiveDecision(true);r.setCompanionLiveCadence(LiveCadence.LIVELY)
            assertEquals(LiveCadence.LIVELY,ReaderSettingsRepository(store).companionAutonomySettings.first().liveCadence)
            r.setCompanionLiveCadence(LiveCadence.CUSTOM)
            r.setDecisionLimits(173, 7)
            val custom = ReaderSettingsRepository(store).companionAutonomySettings.first()
            assertEquals(173, custom.decisionCap)
            assertEquals(420_000L, custom.decisionPause)
            r.setCompanionLiveCadence(LiveCadence.QUIET)
            assertEquals(10, r.companionAutonomySettings.first().decisionCap)
            r.setCompanionLiveCadence(LiveCadence.CUSTOM)
            assertEquals(173, r.companionAutonomySettings.first().decisionCap)
            val t=java.time.LocalDate.of(2026,12,1).atTime(12,0).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
            assertTrue(r.claimLiveDecision(1,"a",3,t))
            assertFalse(r.claimLiveDecision(1,"b",3,t+1000))
            assertFalse(ReaderSettingsRepository(store).claimLiveDecision(1,"a",3,t+120000))
            assertTrue(r.claimLiveDecision(2,"b",3,t+120000))
            assertTrue(r.claimLiveDecision(1,"c",3,t+240000))
            assertFalse(r.claimLiveDecision(1,"d",3,t+360000))
            assertTrue(r.claimLiveDecision(1,"d",3,t+86_400_000))
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }
    @Test fun failedPicturesAreCountedForTheDayAndObservedLive() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val quota = ProactiveAnnotationQuota(createStore("quota-failures.preferences_pb", scope))
            quota.recordCreated(1, 0, 2, today = 10)
            quota.recordImageFailure(today = 10)
            quota.recordImageFailure(today = 10)
            assertEquals(ProactiveAnnotationQuotaState(10, annotationCount = 1, imageCount = 2, imageFailureCount = 2),
                quota.snapshot(today = 10))
            // 额度不退：失败的两次仍然占着当天的插图额度。
            assertEquals(1, quota.reserve(ProactiveAnnotationLimits(dailyImageMax = 3), false, true, today = 10).maxImages)
            // 跨天后旧的失败数不带过去，迟到的失败回执也不会记到新的一天头上。
            quota.recordImageFailure(today = 11)
            assertEquals(ProactiveAnnotationQuotaState(11), quota.snapshot(today = 11))
            quota.recordCreated(0, 0, 1, today = 11)
            assertEquals(ProactiveAnnotationQuotaState(11, imageCount = 1), quota.snapshot(today = 11))
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun quotaIgnoresObsoleteChapterKeyAndPreservesDailyAccounting() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = createStore("quota.preferences_pb", scope)
            val obsoleteKey = stringSetPreferencesKey("proactive_annotation_attempted_chapters")
            val oldAttempts = setOf("7:3")
            store.edit { it[obsoleteKey] = oldAttempts }
            val quota = ProactiveAnnotationQuota(store)
            val limits = ProactiveAnnotationLimits(dailyMax = 2)
            assertTrue(quota.reserve(limits, true, true, today = 10).accepted)
            quota.recordCreated(2, 1, 1, today = 10)
            assertEquals(ProactiveAnnotationQuotaState(10, annotationCount = 2, voiceCount = 1, imageCount = 1),
                quota.snapshot(today = 10))
            assertFalse(quota.reserve(limits, true, true, today = 10).accepted)
            assertEquals(oldAttempts, store.data.first()[obsoleteKey])

            assertEquals(ProactiveAnnotationQuotaState(11), quota.snapshot(today = 11))
            assertTrue(quota.reserve(limits, true, true, today = 11).accepted)
            quota.recordCreated(1, 2, 3, today = 11)
            assertEquals(ProactiveAnnotationQuotaState(11, annotationCount = 1, voiceCount = 2, imageCount = 3),
                quota.snapshot(today = 11))
            quota.recordCreated(1, 0, 0, today = 12)
            assertEquals(ProactiveAnnotationQuotaState(12, annotationCount = 1), quota.snapshot(today = 12))
            // Old installations keep the unknown preference untouched; no migration/reset is necessary.
            assertEquals(oldAttempts, store.data.first()[obsoleteKey])
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun newKeysDefaultConservativelyAndRoundTrip() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = createStore("reader.preferences_pb", scope)
            val repo = ReaderSettingsRepository(store)
            assertFalse(repo.companionAutonomySettings.first().proactiveAnnotationsEnabled)
            assertEquals(ProactiveAnnotationNotice.BUILT_IN, repo.companionAutonomySettings.first().annotationNotice)
            assertEquals(ProactiveAnnotationTiming.FOLLOW_READING, repo.companionAutonomySettings.first().annotationLimits.timing)
            assertEquals(WidePageLayout.SINGLE, repo.settings.first().widePageLayout)
            assertFalse(repo.settings.first().companionSidePaneEnabled)
            repo.setWidePageLayout(WidePageLayout.DUAL)
            repo.setCompanionSidePaneEnabled(true)
            repo.setCompanionAnnotationNotice(ProactiveAnnotationNotice.FAST_MODEL)
            val limits = ProactiveAnnotationLimits(timing = ProactiveAnnotationTiming.ON_CHAPTER_ENTRY, aheadChapters = 3,
                context = ProactiveAnnotationContextSettings(AnnotationContextMode.CUSTOM, 45_000))
            repo.setCompanionAnnotationLimits(limits)
            repo.setCompanionAnnotationLimitsForBook(7, BookProactiveAnnotationLimits(true, limits.copy(aheadChapters = 5,
                context = ProactiveAnnotationContextSettings(AnnotationContextMode.ECONOMY))))
            assertEquals(WidePageLayout.DUAL, repo.settings.first().widePageLayout)
            assertTrue(repo.settings.first().companionSidePaneEnabled)
            assertEquals(ProactiveAnnotationNotice.FAST_MODEL, repo.companionAutonomySettings.first().annotationNotice)
            assertEquals(limits, repo.companionAutonomySettings.first().annotationLimits)
            assertEquals(5, repo.companionAutonomySettings.first().annotationLimitsFor(7).aheadChapters)
            val restored = ReaderSettingsRepository(store).companionAutonomySettings.first()
            assertEquals(45_000, restored.annotationLimits.context.budgetChars)
            assertEquals(8_000, restored.annotationLimitsFor(7).context.budgetChars)
            repo.setCompanionAnnotationLimitsForBook(7, BookProactiveAnnotationLimits(false, limits))
            assertEquals(45_000, repo.companionAutonomySettings.first().annotationLimitsFor(7).context.budgetChars)
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun bookActivationMigratesIndependentlyFromLimitsAndKeepsOtherBooksUnchanged() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = createStore("book-companion-activation.preferences_pb", scope)
            val repo = ReaderSettingsRepository(store)
            val old = BookProactiveAnnotationLimits(true, ProactiveAnnotationLimits(dailyMax = 200, aheadChapters = 1))
            repo.setCompanionAnnotationLimitsForBook(7, old)
            assertFalse(repo.companionAutonomySettings.first().annotationEnabledFor(7))
            repo.setCompanionAnnotationActivationForBook(7, true)
            var restored = ReaderSettingsRepository(store).companionAutonomySettings.first()
            assertTrue(restored.annotationEnabledFor(7))
            assertFalse(restored.annotationEnabledFor(8))
            assertEquals(old.limits, restored.annotationLimitsFor(7))
            repo.setCompanionAnnotationLimitsForBook(7, null)
            restored = ReaderSettingsRepository(store).companionAutonomySettings.first()
            assertTrue(restored.annotationEnabledFor(7))
            assertEquals(restored.annotationLimits, restored.annotationLimitsFor(7))
            repo.setCompanionProactiveAnnotations(true)
            repo.setCompanionAnnotationActivationForBook(7, false)
            restored = ReaderSettingsRepository(store).companionAutonomySettings.first()
            assertFalse(restored.annotationEnabledFor(7))
            assertTrue(restored.annotationEnabledFor(8))
            repo.setCompanionAnnotationActivationForBook(7, null)
            assertTrue(repo.companionAutonomySettings.first().annotationEnabledFor(7))
            assertNull(repo.companionAutonomySettings.first().annotationLimitsByBook[7])
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun multipleCompanionsAndEditablePromptPositionsPersistIndependently() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = createStore("annotation-custom.preferences_pb", scope)
            val repo = ReaderSettingsRepository(store)
            assertEquals(listOf(9L), repo.companionAutonomySettings.first().annotationPersonasFor(9))
            repo.toggleAnnotationPersona(3)
            repo.toggleAnnotationPersona(5)
            repo.toggleAnnotationPersona(3)
            repo.toggleAnnotationPersona(7)
            repo.saveAnnotationPrompt(GlobalPromptPreset("custom", "文学联想", "用两句话说说联想。", true, GlobalPromptInjectionPosition.AFTER_LAST_USER))
            repo.setAnnotationPromptEnabled("annotation-voice", false)
            val restored = ReaderSettingsRepository(store).companionAutonomySettings.first()
            assertEquals(listOf(5L, 7L), restored.annotationPersonasFor(9))
            assertFalse(restored.annotationPrompts.first { it.id == "annotation-voice" }.enabled)
            assertEquals(GlobalPromptInjectionPosition.AFTER_LAST_USER, restored.annotationPrompts.last().position)
            assertEquals("用两句话说说联想。", restored.annotationPrompts.last().prompt)
            repo.deleteAnnotationPrompt("custom")
            assertFalse(repo.companionAutonomySettings.first().annotationPrompts.any { it.id == "custom" })
            repo.setAnnotationPersonaIds(emptySet())
            assertEquals(listOf(9L), repo.companionAutonomySettings.first().annotationPersonasFor(9))
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun annotationInterplayDefaultsOnAndRoundTrips() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = createStore("annotation-interplay.preferences_pb", scope)
            val repo = ReaderSettingsRepository(store)
            assertTrue(repo.companionAutonomySettings.first().annotationInterplay)
            repo.setCompanionAnnotationInterplay(false)
            assertFalse(ReaderSettingsRepository(store).companionAutonomySettings.first().annotationInterplay)
            repo.setCompanionAnnotationInterplay(true)
            assertTrue(ReaderSettingsRepository(store).companionAutonomySettings.first().annotationInterplay)
            assertEquals(true, store.data.first()[androidx.datastore.preferences.core.booleanPreferencesKey("companion_annotation_interplay")])
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun inlineNoteBarColorAndFontScalePersistAndClamp() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = createStore("inline-note-style.preferences_pb", scope)
            val repo = ReaderSettingsRepository(store)
            val defaults = repo.companionAutonomySettings.first()
            assertEquals(InlineNoteBarColors.SOFT, defaults.inlineNoteBarColor)
            assertEquals(0.74f, defaults.inlineNoteFontScale, 0.001f)

            repo.setInlineNoteBarColor("AMBER")
            repo.setInlineNoteFontScale(0.58f)
            var restored = ReaderSettingsRepository(store).companionAutonomySettings.first()
            assertEquals(InlineNoteBarColors.AMBER, restored.inlineNoteBarColor)
            assertEquals(0.58f, restored.inlineNoteFontScale, 0.001f)

            repo.setInlineNoteFontScale(1.80f)
            assertEquals(1.20f, ReaderSettingsRepository(store).companionAutonomySettings.first().inlineNoteFontScale, 0.001f)
            repo.setInlineNoteFontScale(0.20f)
            assertEquals(0.55f, ReaderSettingsRepository(store).companionAutonomySettings.first().inlineNoteFontScale, 0.001f)
            repo.setInlineNoteFontScale(Float.NaN)
            restored = ReaderSettingsRepository(store).companionAutonomySettings.first()
            assertEquals(0.74f, restored.inlineNoteFontScale, 0.001f)
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun annotationOpenTriggerDefaultsToDoubleTapAndPersists() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = createStore("annotation-open-trigger.preferences_pb", scope)
            val repo = ReaderSettingsRepository(store)
            assertEquals(AnnotationOpenTrigger.DOUBLE_TAP, repo.companionAutonomySettings.first().annotationOpenTrigger)
            repo.setAnnotationOpenTrigger(AnnotationOpenTrigger.SINGLE_TAP)
            assertEquals(AnnotationOpenTrigger.SINGLE_TAP, ReaderSettingsRepository(store).companionAutonomySettings.first().annotationOpenTrigger)
            repo.setAnnotationOpenTrigger(AnnotationOpenTrigger.DOUBLE_TAP)
            assertEquals(AnnotationOpenTrigger.DOUBLE_TAP, ReaderSettingsRepository(store).companionAutonomySettings.first().annotationOpenTrigger)
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }

    @Test fun annotationGenerationModeDefaultsToChapterBatchAndPersists() = runTest {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val store = createStore("annotation-generation-mode.preferences_pb", scope)
            val repo = ReaderSettingsRepository(store)
            assertEquals(AnnotationGenerationMode.CHAPTER_BATCH, repo.companionAutonomySettings.first().annotationGenerationMode)
            repo.setAnnotationGenerationMode(AnnotationGenerationMode.CACHED_PER_PARAGRAPH)
            assertEquals(AnnotationGenerationMode.CACHED_PER_PARAGRAPH, ReaderSettingsRepository(store).companionAutonomySettings.first().annotationGenerationMode)
            repo.setAnnotationGenerationMode(AnnotationGenerationMode.PER_PARAGRAPH)
            assertEquals(AnnotationGenerationMode.PER_PARAGRAPH, ReaderSettingsRepository(store).companionAutonomySettings.first().annotationGenerationMode)
            repo.setAnnotationGenerationMode(AnnotationGenerationMode.CHAPTER_BATCH)
            assertEquals(AnnotationGenerationMode.CHAPTER_BATCH, ReaderSettingsRepository(store).companionAutonomySettings.first().annotationGenerationMode)
        } finally { scope.coroutineContext.job.cancelAndJoin() }
    }
}
