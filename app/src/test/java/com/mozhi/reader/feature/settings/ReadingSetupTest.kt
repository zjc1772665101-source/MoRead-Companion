package com.mozhi.reader.feature.settings

import android.app.Application
import android.content.Context
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.mozhi.reader.ai.client.AiTask
import com.mozhi.reader.ai.provider.AiProviderRepository
import com.mozhi.reader.ai.provider.ProviderProtocolPolicy
import com.mozhi.reader.core.database.MoReadDatabase
import com.mozhi.reader.core.database.entity.AiModelEntity
import com.mozhi.reader.core.database.entity.AiModelType
import com.mozhi.reader.core.database.entity.AiProviderAdapter
import com.mozhi.reader.core.database.entity.AiProviderEntity
import com.mozhi.reader.core.database.entity.AiProviderType
import com.mozhi.reader.core.database.entity.ModelAssignmentEntity
import com.mozhi.reader.core.database.entity.ModelRole
import com.mozhi.reader.core.datastore.BookProactiveAnnotationLimits
import com.mozhi.reader.core.datastore.CompanionAutonomySettings
import com.mozhi.reader.core.datastore.ReaderSettingsRepository
import com.mozhi.reader.core.security.ApiKeyStore
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import io.objectbox.BoxStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReadingSetupTest {
    private val context: Context
        get() = ApplicationProvider.getApplicationContext<Application>()

    private val testDispatcher = StandardTestDispatcher()

    private val provider = AiProviderEntity(
        id = 1L,
        name = "TestProvider",
        baseUrl = "https://api.example.invalid/v1",
        apiKeyAlias = "alias-1",
        type = AiProviderType.CHAT,
        adapter = AiProviderAdapter.OPENAI,
        createdAt = 1L
    )

    private val chatModel = AiModelEntity(
        id = 10L,
        providerId = 1L,
        modelName = "test-chat",
        type = AiModelType.CHAT,
        createdAt = 1L
    )

    private val secondChatModel = AiModelEntity(
        id = 11L,
        providerId = 1L,
        modelName = "test-chat-2",
        type = AiModelType.CHAT,
        createdAt = 2L
    )

    private val embeddingModel = AiModelEntity(
        id = 12L,
        providerId = 1L,
        modelName = "test-embed",
        type = AiModelType.EMBEDDING,
        createdAt = 3L
    )

    private fun baseState(): SettingsUiState = SettingsUiState(
        isLoaded = true,
        providers = listOf(provider),
        models = listOf(chatModel),
        assignments = emptyMap(),
        autonomy = CompanionAutonomySettings()
    )

    @Before
    fun setUp() {
        Dispatchers.setMain(testDispatcher)
        context.getSharedPreferences("reading_setup", Context.MODE_PRIVATE).edit().clear().commit()
        context.getSharedPreferences(AiTask.PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    @Test
    fun firstReadingModelMatchesOnlySingleSupportedUnassignedChatModel() {
        val state = baseState()
        assertEquals(chatModel.id, state.firstReadingModel()?.id)

        // 无关模型与无关角色不干扰判断
        assertEquals(
            chatModel.id,
            state.copy(
                models = listOf(chatModel, embeddingModel),
                assignments = mapOf(ModelRole.EMBEDDING to embeddingModel.id, ModelRole.TRANSLATION to null)
            ).firstReadingModel()?.id
        )

        // 单书覆盖为 false 或 null 不视为已开启自动批注
        assertEquals(
            chatModel.id,
            state.copy(
                autonomy = CompanionAutonomySettings(
                    annotationLimitsByBook = mapOf(
                        1L to BookProactiveAnnotationLimits(activation = false),
                        2L to BookProactiveAnnotationLimits(activation = null)
                    )
                )
            ).firstReadingModel()?.id
        )
    }

    @Test fun staleSetupPromptIsNotShownAfterAnotherModelIsChosenAndPartialSaveRemainsRetryable() {
        val s = baseState()
        val partial = s.copy(assignments = mapOf(ModelRole.CHAT to chatModel.id, ModelRole.CHEAP to chatModel.id))
        assertNull(s.copy(models = listOf(chatModel, secondChatModel)).setupDialogModel(chatModel.id, false))
        assertNull(partial.setupDialogModel(chatModel.id, false))
        assertEquals(chatModel, partial.setupDialogModel(chatModel.id, true))
        assertNull(partial.copy(assignments = mapOf(ModelRole.CHAT to secondChatModel.id, ModelRole.CHEAP to chatModel.id))
            .setupDialogModel(chatModel.id, true))
        assertNull(partial.copy(providers = emptyList()).setupDialogModel(chatModel.id, true))
    }

    @Test
    fun firstReadingModelReturnsNullForAllIneligibleConditions() {
        val state = baseState()
        assertNull(state.copy(isLoaded = false).firstReadingModel())
        assertNull(state.copy(models = emptyList()).firstReadingModel())
        assertNull(state.copy(models = listOf(chatModel, secondChatModel)).firstReadingModel())
        assertNull(state.copy(models = listOf(embeddingModel)).firstReadingModel())
        assertNull(state.copy(providers = emptyList()).firstReadingModel())
        assertNull(state.copy(assignments = mapOf(ModelRole.CHAT to chatModel.id)).firstReadingModel())
        assertNull(state.copy(assignments = mapOf(ModelRole.CHAT to null)).firstReadingModel())
        assertNull(state.copy(assignments = mapOf(ModelRole.CHEAP to chatModel.id)).firstReadingModel())
        assertNull(state.copy(assignments = mapOf(ModelRole.PROACTIVE_ANNOTATION to chatModel.id)).firstReadingModel())
        assertNull(
            state.copy(autonomy = CompanionAutonomySettings(proactiveAnnotationsEnabled = true))
                .firstReadingModel()
        )
        assertNull(
            state.copy(
                autonomy = CompanionAutonomySettings(
                    annotationLimitsByBook = mapOf(99L to BookProactiveAnnotationLimits(activation = true))
                )
            ).firstReadingModel()
        )

        mockkObject(ProviderProtocolPolicy)
        try {
            every { ProviderProtocolPolicy.isSupported(provider, chatModel) } returns false
            assertNull(state.firstReadingModel())
        } finally {
            unmockkObject(ProviderProtocolPolicy)
        }
    }

    @Test
    fun completeAutomaticBindsModelEnablesDefaultsAndFollowReadingOnce() {
        val providers = mockk<AiProviderRepository>(relaxed = true)
        val settings = mockk<ReaderSettingsRepository>(relaxed = true)
        val vm = ReadingSetupViewModel(context, providers, settings)
        val store = ViewModelStore().apply { put("setup", vm) }
        try {
            vm.complete(chatModel.id, automatic = true)
            testDispatcher.scheduler.advanceUntilIdle()

            assertTrue(vm.finished)
            assertFalse(vm.busy)
            assertFalse(vm.failed)
            assertTrue(vm.follow)
            assertTrue(AiTask.followReading(context))
            assertTrue(
                context.getSharedPreferences("reading_setup", Context.MODE_PRIVATE)
                    .getBoolean("answered", false)
            )
            coVerify(exactly = 1) { providers.assignFirstReadingModel(chatModel.id) }
            coVerify(exactly = 1) { settings.enableReadingDefaults() }

            // 完成后再次调用不再重复执行
            vm.complete(chatModel.id, automatic = true)
            testDispatcher.scheduler.advanceUntilIdle()
            coVerify(exactly = 1) { providers.assignFirstReadingModel(chatModel.id) }
            coVerify(exactly = 1) { settings.enableReadingDefaults() }
        } finally {
            store.clear()
        }
    }

    @Test
    fun completeManualAssignsModelWithoutEnablingPaidAutomation() {
        val providers = mockk<AiProviderRepository>(relaxed = true)
        val settings = mockk<ReaderSettingsRepository>(relaxed = true)
        val vm = ReadingSetupViewModel(context, providers, settings)
        val store = ViewModelStore().apply { put("setup", vm) }
        try {
            vm.complete(chatModel.id, automatic = false)
            testDispatcher.scheduler.advanceUntilIdle()

            assertTrue(vm.finished)
            assertFalse(vm.busy)
            assertFalse(vm.failed)
            assertFalse(vm.follow)
            assertFalse(AiTask.followReading(context))
            assertTrue(
                context.getSharedPreferences("reading_setup", Context.MODE_PRIVATE)
                    .getBoolean("answered", false)
            )
            coVerify(exactly = 1) { providers.assignFirstReadingModel(chatModel.id) }
            coVerify(exactly = 0) { settings.enableReadingDefaults() }
        } finally {
            store.clear()
        }
    }

    @Test
    fun completeFailureAllowsIdempotentRetryAfterPartialSuccess() {
        val providers = mockk<AiProviderRepository>(relaxed = true)
        val settings = mockk<ReaderSettingsRepository>(relaxed = true)
        var attempts = 0
        coEvery { settings.enableReadingDefaults() } answers {
            attempts++
            if (attempts == 1) throw IllegalStateException("temporary failure")
        }

        val vm = ReadingSetupViewModel(context, providers, settings)
        val store = ViewModelStore().apply { put("setup", vm) }
        try {
            vm.complete(chatModel.id, automatic = true)
            testDispatcher.scheduler.advanceUntilIdle()

            assertTrue(vm.failed)
            assertFalse(vm.finished)
            assertFalse(vm.busy)
            assertFalse(vm.follow)
            assertFalse(AiTask.followReading(context))
            assertFalse(
                context.getSharedPreferences("reading_setup", Context.MODE_PRIVATE)
                    .getBoolean("answered", false)
            )

            // 重试保持幂等并成功收尾
            vm.complete(chatModel.id, automatic = true)
            testDispatcher.scheduler.advanceUntilIdle()

            assertFalse(vm.failed)
            assertTrue(vm.finished)
            assertFalse(vm.busy)
            assertTrue(vm.follow)
            assertTrue(AiTask.followReading(context))
            coVerify(exactly = 2) { providers.assignFirstReadingModel(chatModel.id) }
            coVerify(exactly = 2) { settings.enableReadingDefaults() }
        } finally {
            store.clear()
        }
    }

    @Test
    fun completeCancellationDoesNotMarkFailureOrFinished() {
        val providers = mockk<AiProviderRepository>(relaxed = true)
        val settings = mockk<ReaderSettingsRepository>(relaxed = true)
        coEvery { providers.assignFirstReadingModel(any()) } throws CancellationException("cancelled")

        val vm = ReadingSetupViewModel(context, providers, settings)
        val store = ViewModelStore().apply { put("setup", vm) }
        try {
            vm.complete(chatModel.id, automatic = true)
            testDispatcher.scheduler.advanceUntilIdle()

            assertFalse(vm.failed)
            assertFalse(vm.finished)
            assertFalse(vm.busy)
            assertFalse(AiTask.followReading(context))
        } finally {
            store.clear()
        }
    }

    @Test
    fun followTracksExternalSharedPreferencesChangesAndUnregistersOnClear() {
        val providers = mockk<AiProviderRepository>(relaxed = true)
        val settings = mockk<ReaderSettingsRepository>(relaxed = true)
        val vm = ReadingSetupViewModel(context, providers, settings)
        val store = ViewModelStore().apply { put("setup", vm) }
        val prefs = context.getSharedPreferences(AiTask.PREFS_NAME, Context.MODE_PRIVATE)

        assertFalse(vm.follow)
        prefs.edit().putBoolean(AiTask.KEY_FOLLOW_READING, true).commit()
        assertTrue(vm.follow)

        prefs.edit().putBoolean(AiTask.KEY_FOLLOW_READING, false).commit()
        assertFalse(vm.follow)

        AiTask.setFollowReading(context, true)
        assertTrue(vm.follow)

        // clear() 会触发 key == null 的监听回调
        prefs.edit().clear().commit()
        assertFalse(vm.follow)

        // 注销后不再跟随外部变更
        store.clear()
        prefs.edit().putBoolean(AiTask.KEY_FOLLOW_READING, true).commit()
        assertFalse(vm.follow)
    }

    @Test
    fun assignFirstReadingModelBindsAtomicallyAndNeverOverwritesExistingRoles() = runBlocking {
        val db = Room.inMemoryDatabaseBuilder(context, MoReadDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        try {
            val dao = db.aiProviderDao()
            val providerId = dao.insertProvider(provider.copy(id = 0L))
            val m1 = dao.insertModel(chatModel.copy(id = 0L, providerId = providerId))
            val m2 = dao.insertModel(secondChatModel.copy(id = 0L, providerId = providerId))
            val repo = AiProviderRepository(
                database = db,
                providerDao = dao,
                apiKeyStore = mockk<ApiKeyStore>(relaxed = true),
                vectorStore = dagger.Lazy<BoxStore> { mockk(relaxed = true) }
            )

            // 1. 初始空分配 -> 同时绑定 CHAT 与 CHEAP，再次调用幂等
            repo.assignFirstReadingModel(m1)
            assertEquals(m1, dao.getAssignment(ModelRole.CHAT)?.modelId)
            assertEquals(m1, dao.getAssignment(ModelRole.CHEAP)?.modelId)
            repo.assignFirstReadingModel(m1)
            assertEquals(m1, dao.getAssignment(ModelRole.CHAT)?.modelId)
            assertEquals(m1, dao.getAssignment(ModelRole.CHEAP)?.modelId)

            // 2. 已有不同 CHAT 分配 -> 抛异常且不覆盖现有角色
            try {
                repo.assignFirstReadingModel(m2)
                fail("Expected IllegalStateException when CHAT is already assigned to another model")
            } catch (_: IllegalStateException) {
                // expected
            }
            assertEquals(m1, dao.getAssignment(ModelRole.CHAT)?.modelId)
            assertEquals(m1, dao.getAssignment(ModelRole.CHEAP)?.modelId)

            // 3. CHAT 为空但 CHEAP 已分配为其他模型 -> 事务回滚，CHAT 保持未分配
            dao.upsertAssignment(ModelAssignmentEntity(ModelRole.CHAT, null))
            dao.upsertAssignment(ModelAssignmentEntity(ModelRole.CHEAP, m2))
            dao.upsertAssignment(ModelAssignmentEntity(ModelRole.PROACTIVE_ANNOTATION, m2))
            try {
                repo.assignFirstReadingModel(m1)
                fail("Expected IllegalStateException when CHEAP is already assigned to another model")
            } catch (_: IllegalStateException) {
                // expected
            }
            assertNull(dao.getAssignment(ModelRole.CHAT)?.modelId)
            assertEquals(m2, dao.getAssignment(ModelRole.CHEAP)?.modelId)
            assertEquals(m2, dao.getAssignment(ModelRole.PROACTIVE_ANNOTATION)?.modelId)
        } finally {
            db.close()
        }
    }

    @Test
    fun aiTaskMapPresetAndFollowReadingRespectDefaultsLegacyKeysAndRestore() {
        val prefs = context.getSharedPreferences(AiTask.PREFS_NAME, Context.MODE_PRIVATE)
        assertEquals("balanced", AiTask.mapPreset(context))
        assertEquals(AiTask.MAP_MAX, AiTask.mapLimit(context))
        assertFalse(AiTask.followReading(context))

        // 旧显式键兼容为 custom
        for (legacyKey in listOf("mapChapters", "mapLimit", "mapChars")) {
            prefs.edit().clear().putInt(legacyKey, 4).commit()
            assertEquals("legacy key $legacyKey", "custom", AiTask.mapPreset(context))
        }

        // 显式预设读写与非法值校验
        prefs.edit().clear().commit()
        for (preset in listOf("fine", "balanced", "fast", "custom")) {
            AiTask.setMapPreset(context, preset)
            assertEquals(preset, AiTask.mapPreset(context))
        }
        try {
            AiTask.setMapPreset(context, "unknown")
            fail("Expected IllegalArgumentException for unknown preset")
        } catch (_: IllegalArgumentException) {
            // expected
        }

        // followReading 读写
        AiTask.setFollowReading(context, true)
        assertTrue(AiTask.followReading(context))
        AiTask.setFollowReading(context, false)
        assertFalse(AiTask.followReading(context))

        // restoreSettings(null) 不污染默认 balanced，且强制关闭 followReading
        prefs.edit().clear().commit()
        AiTask.setFollowReading(context, true)
        AiTask.restoreSettings(context, null)
        assertEquals("balanced", AiTask.mapPreset(context))
        assertEquals(AiTask.MAP_MAX, AiTask.mapLimit(context))
        assertFalse(AiTask.followReading(context))

        // restoreSettings({}) 保持 balanced
        AiTask.restoreSettings(context, buildJsonObject {})
        assertEquals("balanced", AiTask.mapPreset(context))
        assertFalse(AiTask.followReading(context))

        // restoreSettings 含 JsonNull 字段不崩溃，旧显式键推断为 custom
        AiTask.restoreSettings(
            context,
            buildJsonObject {
                put("mapPreset", JsonNull)
                put("mapLimit", JsonPrimitive(3))
                put("MAP.model", JsonNull)
                put("MAP.effort", JsonNull)
            }
        )
        assertEquals("custom", AiTask.mapPreset(context))
        assertEquals(3, AiTask.mapLimit(context))
        assertFalse(AiTask.followReading(context))

        // restoreSettings 含有效预设时保留，并强制关闭 followReading
        AiTask.setFollowReading(context, true)
        AiTask.restoreSettings(
            context,
            buildJsonObject {
                put("mapPreset", JsonPrimitive("fast"))
                put("mapLimit", JsonPrimitive(6))
                put("followReading", JsonPrimitive(true))
            }
        )
        assertEquals("fast", AiTask.mapPreset(context))
        assertEquals(6, AiTask.mapLimit(context))
        assertFalse(AiTask.followReading(context))

        // MAP_CHAPTERS 允许单章（1..4096），写入与备份恢复均不被夹紧到 2
        AiTask.setMapBatch(context, 1, 1000)
        assertEquals(1, AiTask.mapBatch(context).chapters)
        assertEquals(1000, AiTask.mapBatch(context).chars)
        val backup = AiTask.backupSettings(context)
        assertEquals(1, backup["mapChapters"]?.jsonPrimitive?.int)
        AiTask.setMapBatch(context, 8, 20_000)
        AiTask.restoreSettings(
            context,
            buildJsonObject {
                put("mapPreset", JsonPrimitive("custom"))
                put("mapChapters", JsonPrimitive(1))
                put("mapChars", JsonPrimitive(1000))
            }
        )
        assertEquals("custom", AiTask.mapPreset(context))
        assertEquals(1, AiTask.mapBatch(context).chapters)
        assertEquals(1000, AiTask.mapBatch(context).chars)
    }

    @Test
    fun readingSetupFollowChangesSyncWithSharedAiTaskKeys() {
        val providers = mockk<AiProviderRepository>(relaxed = true)
        val settings = mockk<ReaderSettingsRepository>(relaxed = true)
        val vm = ReadingSetupViewModel(context, providers, settings)
        val store = ViewModelStore().apply { put("setup", vm) }
        try {
            AiTask.setMapPreset(context, "fast")
            vm.changeFollow(true)
            assertTrue(vm.follow)
            assertTrue(AiTask.followReading(context))
            assertEquals("fast", AiTask.mapPreset(context))

            // 备份恢复关闭 followReading 后 ViewModel 同步回 false 且保留预设
            AiTask.restoreSettings(
                context,
                buildJsonObject {
                    put("mapPreset", JsonPrimitive("fine"))
                    put("followReading", JsonPrimitive(true))
                }
            )
            assertFalse(vm.follow)
            assertFalse(AiTask.followReading(context))
            assertEquals("fine", AiTask.mapPreset(context))
        } finally {
            store.clear()
        }
    }
}
