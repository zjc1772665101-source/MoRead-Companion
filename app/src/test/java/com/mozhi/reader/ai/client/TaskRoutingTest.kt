package com.mozhi.reader.ai.client

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.mozhi.reader.ai.provider.AiProviderRepository
import com.mozhi.reader.core.database.dao.AiProviderDao
import com.mozhi.reader.core.database.entity.*
import com.mozhi.reader.core.datastore.GlobalPromptPresetStore
import io.mockk.*
import kotlinx.coroutines.*
import okhttp3.OkHttpClient
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class TaskRoutingTest {
    @Test fun taskOverridesAreIndependentOfEachOtherAndSurviveRoleFallback() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val dao = mockk<AiProviderDao>()
        val providers = mockk<AiProviderRepository>()
        val presets = mockk<GlobalPromptPresetStore>()
        coEvery { presets.current() } returns emptyList()
        val factory = AiClientFactory(dao,providers,mockk(),mockk(),mockk(),OkHttpClient(),presets,app, mockk(relaxed = true), OkHttpClient())
        val provider = AiProviderEntity(1,"fixture","https://example.invalid","fake",AiProviderType.CHAT,
            createdAt = 0, extraJson = """{"reasoning":"high"}""")
        val model = AiModelEntity(1,1,"shared",createdAt = 0,extraJson = """{"reasoning":"medium"}""")
        coEvery { dao.getProvider(1) } returns provider
        every { providers.apiKeyFor(provider) } returns "fixture"
        coEvery { dao.getModel(1) } returns model
        coEvery { dao.getModel(2) } returns model.copy(id = 2,modelName = "other",extraJson = "{}")
        coEvery { dao.getAssignment(any()) } answers {
            val role = firstArg<ModelRole>()
            if (role == ModelRole.PROACTIVE_ANNOTATION) null else ModelAssignmentEntity(role,1)
        }
        AiTask.ANNOTATE.save(app,null,"low")
        AiTask.CHAT.save(app,null,"high")
        AiTask.MAP.save(app,2,"default")
        val tasks = listOf(AiTask.ANNOTATE,AiTask.CHAT,AiTask.DISCUSS,AiTask.MAP,AiTask.BAND)
        val clients = tasks.map { task -> async { factory.forRole(task.role,task) } }.awaitAll()
        assertEquals(listOf("low","high","medium",null,"high"),clients.map { it.options.reasoning?.wire })
        assertEquals(listOf("shared","shared","shared","other","other"),clients.map { it.modelName })
        AiTask.MAP.save(app,null,null)
        assertEquals(ReasoningEffort.MEDIUM, factory.forRole(ModelRole.CHEAP,AiTask.MAP).options.reasoning)
        assertEquals("""{"reasoning":"medium"}""",model.extraJson)
    }
}
