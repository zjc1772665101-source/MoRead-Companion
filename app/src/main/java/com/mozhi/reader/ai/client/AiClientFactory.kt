package com.mozhi.reader.ai.client

import com.mozhi.reader.ai.acp.AcpTaskClient
import com.mozhi.reader.core.acp.*
import com.mozhi.reader.R
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import com.mozhi.reader.ai.provider.AiProviderRepository
import com.mozhi.reader.ai.provider.ModelProtocolRoute
import com.mozhi.reader.ai.provider.ProviderProtocolPolicy
import com.mozhi.reader.core.database.dao.AiProviderDao
import com.mozhi.reader.core.database.entity.AiProviderEntity
import com.mozhi.reader.core.database.entity.AiProviderType
import com.mozhi.reader.core.database.entity.AiModelEntity
import com.mozhi.reader.core.database.entity.AiModelType
import com.mozhi.reader.core.database.entity.AiProviderAdapter
import com.mozhi.reader.core.database.entity.ModelRole
import com.mozhi.reader.core.datastore.GlobalPromptPresetStore
import com.mozhi.reader.core.media.ImageApiProvider
import com.mozhi.reader.core.media.ImageApiSettingsStore
import com.mozhi.reader.core.security.ApiKeyStore
import com.mozhi.reader.core.speech.TtsSettingsStore
import com.mozhi.reader.core.speech.TtsSettings
import com.mozhi.reader.core.speech.TtsApiProvider
import javax.inject.Inject
import javax.inject.Singleton
import okhttp3.OkHttpClient
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject

/** A resolved client plus the provider's default request options. */
data class ResolvedChatClient(
    val client: ChatApiClient,
    val options: ChatOptions,
    val provider: AiProviderEntity?,
    val modelName: String,
    private val acpIdentity: String? = null
) {
    val sourceIdentity: String get() = acpIdentity ?: requireNotNull(provider).let {
        "${it.id}|${it.baseUrl}|$modelName|$options"
    }
}

data class ResolvedMediaClient(
    val client: OpenAiMediaClient,
    val provider: AiProviderEntity,
    val model: AiModelEntity
)

/** 生图统一出口：独立配置（OpenAI 兼容/NovelAI）或模型分配二者其一。 */
data class ResolvedImageGeneration(
    val client: ImageGenerationClient,
    val label: String
)

@Singleton
class AiClientFactory @Inject constructor(
    private val providerDao: AiProviderDao,
    private val providerRepository: AiProviderRepository,
    private val ttsSettingsStore: TtsSettingsStore,
    private val imageApiSettingsStore: ImageApiSettingsStore,
    private val apiKeyStore: ApiKeyStore,
    private val httpClient: OkHttpClient,
    private val globalPromptPresetStore: GlobalPromptPresetStore,
    @dagger.hilt.android.qualifiers.ApplicationContext private val context: android.content.Context,
    private val acpRepository: AcpRepository,
    @com.mozhi.reader.core.di.AcpHttpClient private val acpHttpClient: OkHttpClient
) {
    private suspend fun taskRoute(role: ModelRole, task: AiTask?) = resolve(role, task?.modelId(context)
        ?: if (task == AiTask.BAND) AiTask.MAP.modelId(context) else null)

    private suspend fun acpResolution(role: ModelRole, task: AiTask?): AcpTaskResolution? {
        if (role !in AcpTaskRoutes.textRoles) return null
        val routes = AcpTaskRoutes.bindings(context)
        if (routes.isEmpty()) return null
        val models = AcpTaskRoutes.modelBindings(context)
        val assigned = providerDao.observeAssignments().first().associate { it.role to it.modelId }
        return AcpTaskRoutes.resolve(role, task, routes, models, assigned) { it.modelId(context) }
    }

    private suspend fun acpRoute(role: ModelRole, task: AiTask?): AcpBookRouteKey? =
        acpResolution(role, task)?.route

    internal suspend fun selectedAcp(task: AiTask) = acpRoute(task.role, task)

    private suspend fun routeName(route: AcpBookRouteKey): String {
        val state = acpRepository.load()
        if (state.routeKey(route.profileId) != route) throw AiClientException.Unsupported(context.getString(R.string.acp_task_reselect))
        return state.profiles.first { it.id == route.profileId }.name
    }

    private fun acpIdentity(route: AcpBookRouteKey, modelOverride: AcpBookConfigOverride?, effort: String?) =
        com.mozhi.reader.ai.knowledge.ChapterKnowledgeCodec.hash(
            listOf(
                "ACP",
                route.profileId,
                route.connectionId,
                route.profileRevision,
                route.connectionRevision,
                modelOverride?.optionId,
                modelOverride?.source,
                modelOverride?.value,
                effort
            ).joinToString("|")
        )

    /** No key lookup or client construction while previewing a background job. */
    internal suspend fun mapBudget(): Pair<Int?, Boolean> {
        acpResolution(AiTask.MAP.role, AiTask.MAP)?.let { resolved ->
            if (resolved.modelCorrupt) throw AiClientException.Unsupported(context.getString(R.string.acp_task_reselect))
            routeName(resolved.route)
            return null to (ReasoningEffort.fromWire(AiTask.MAP.effort(context)) != null)
        }
        val (provider, model) = taskRoute(AiTask.MAP.role, AiTask.MAP)
        val options = ChatOptions.fromExtraJson(mergeExtraJson(provider.extraJson, model.extraJson))
        val effort = AiTask.MAP.effort(context) ?: configuredEffort(model.extraJson) ?: configuredEffort(provider.extraJson)
        return options.maxTokens to (ReasoningEffort.fromWire(effort) != null)
    }

    internal suspend fun routeInfo(task: AiTask): Pair<String, String> {
        acpResolution(task.role, task)?.let { resolved ->
            if (resolved.modelCorrupt) throw AiClientException.Unsupported(context.getString(R.string.acp_task_reselect))
            val state = acpRepository.load()
            if (state.routeKey(resolved.route.profileId) != resolved.route) {
                throw AiClientException.Unsupported(context.getString(R.string.acp_task_reselect))
            }
            val name = state.profiles.first { it.id == resolved.route.profileId }.name
            val effectiveModel = resolved.modelOverride ?: state.effectiveProfileOverrides(resolved.route).activeModelOverride()
            val label = effectiveModel?.let { "$name · ${it.displayLabel()}" } ?: name
            return label to acpIdentity(resolved.route, effectiveModel, task.effort(context))
        }
        val (provider, model) = taskRoute(task.role, task)
        return "${provider.name} · ${model.modelName}" to routeKey(provider, model, task.effort(context))
    }

    private fun routeKey(provider: AiProviderEntity, model: AiModelEntity, effort: String?) =
        com.mozhi.reader.ai.knowledge.ChapterKnowledgeCodec.hash(listOf(provider.id, provider.baseUrl,
            provider.apiFormat, provider.extraJson, model.id, model.modelName, model.chatApiFormat,
            model.endpointPath, model.extraJson, effort).joinToString("|"))

    /** A pinned API model never inherits the ACP overlay or a different API assignment. */
    internal suspend fun pinnedBookApiIdentity(modelId: Long): String {
        val (provider, model) = resolve(ModelRole.CHAT, modelId)
        if (!ProviderProtocolPolicy.isSupported(provider, model)) throw AiClientException.NotConfigured(ModelRole.CHAT.label())
        return routeKey(provider, model, null)
    }

    /** Resolves the model assigned to [role] or throws a guided [AiClientException]. */
    suspend fun forRole(role: ModelRole, task: AiTask? = null, expectedAcp: AcpBookRouteKey? = null,
        pinnedBookApi: Long? = null, requireApi: Boolean = false): ResolvedChatClient {
        require(pinnedBookApi == null || (role == ModelRole.CHAT && task == AiTask.CHAT && expectedAcp == null))
        val effort = if (pinnedBookApi != null) null else task?.effort(context)
        val resolution = if (pinnedBookApi == null) acpResolution(role, task) else null
        val bound = resolution?.route
        if (requireApi && bound != null) throw AiClientException.Unsupported(context.getString(R.string.acp_task_reselect))
        if (expectedAcp != null && bound != expectedAcp) throw AiClientException.Unsupported(context.getString(R.string.acp_task_reselect))
        if (resolution?.modelCorrupt == true) throw AiClientException.Unsupported(context.getString(R.string.acp_task_reselect))
        val requestedModel = resolution?.modelOverride
        val (resolved, identity) = if (bound != null) {
            val state = acpRepository.load()
            if (state.routeKey(bound.profileId) != bound) throw AiClientException.Unsupported(context.getString(R.string.acp_task_reselect))
            val name = state.profiles.first { it.id == bound.profileId }.name
            val effectiveModel = requestedModel ?: state.effectiveProfileOverrides(bound).activeModelOverride()
            val label = effectiveModel?.let { "$name · ${it.displayLabel()}" } ?: name
            val changes = combine(AcpTaskRoutes.changes(context), providerDao.observeAssignments()) { _, rows ->
                val current = AcpTaskRoutes.resolve(
                    role,
                    task,
                    AcpTaskRoutes.bindings(context),
                    AcpTaskRoutes.modelBindings(context),
                    rows.associate { it.role to it.modelId }
                ) { it.modelId(context) }
                current?.route == bound && !current.modelCorrupt &&
                    current.modelOverride == requestedModel && task?.effort(context) == effort
            }
            val client = AcpTaskClient(
                context, acpRepository, acpHttpClient, bound, effort, task,
                {
                    val current = acpResolution(role, task)
                    current?.route == bound && !current.modelCorrupt &&
                        current.modelOverride == requestedModel && task?.effort(context) == effort
                },
                changes,
                requestedModel = requestedModel
            )
            val source = acpIdentity(bound, effectiveModel, effort)
            ResolvedChatClient(client, ChatOptions(reasoning = ReasoningEffort.fromWire(effort)),
                null, label, source) to source
        } else {
            val (provider, model) = if (pinnedBookApi != null) resolve(role, pinnedBookApi) else taskRoute(role, task)
            val base = forModel(provider, model, effort)
            val metered = if (task == null) base else base.copy(client =
                MeteredClient(base.client, context, UsageModel(provider.id, model.modelName), task))
            metered to routeKey(provider, model, effort)
        }
        if (task == AiTask.MAP || task == AiTask.BAND) {
            kotlinx.coroutines.currentCoroutineContext()[com.mozhi.reader.ai.knowledge.MapRun]?.verifyRoute(task, identity)
        }
        if (role != ModelRole.CHAT) return resolved
        val presets = globalPromptPresetStore.current().filter { it.enabled }
        return if (presets.isEmpty()) resolved else resolved.copy(
            client = GlobalPresetChatApiClient(resolved.client, presets)
        )
    }

    fun forModel(provider: AiProviderEntity, model: AiModelEntity, effort: String? = null): ResolvedChatClient {
        val apiKey = providerRepository.apiKeyFor(provider)
            ?.takeIf(String::isNotBlank)
            ?: throw AiClientException.MissingKey(provider.name)
        val mergedExtraJson = mergeExtraJson(provider.extraJson, model.extraJson)
        val route = ProviderProtocolPolicy.route(provider, model)
        val dialect = when (route) {
            is ModelProtocolRoute.Chat -> route.dialect
            is ModelProtocolRoute.Embedding -> route.dialect
            is ModelProtocolRoute.Unsupported -> throw AiClientException.Unsupported(route.reason)
            ModelProtocolRoute.Rerank -> throw AiClientException.Unsupported("重排模型请通过专用客户端调用")
            ModelProtocolRoute.Media -> throw AiClientException.Unsupported(
                "媒体模型请通过专用客户端调用"
            )
        }
        val chatEndpoint = model.endpointPath.takeIf { route is ModelProtocolRoute.Chat }.orEmpty()
        val embeddingEndpoint = model.endpointPath
            .takeIf { route is ModelProtocolRoute.Embedding }
            .orEmpty()
        val client = when (dialect) {
            ApiDialect.OPENAI -> OpenAiCompatClient(
                provider.baseUrl,
                apiKey,
                model.modelName,
                httpClient,
                chatEndpointPath = chatEndpoint,
                embeddingEndpointPath = embeddingEndpoint,
                extraJson = mergedExtraJson
            )
            ApiDialect.OPENAI_RESPONSES -> OpenAiResponsesClient(
                provider.baseUrl,
                apiKey,
                model.modelName,
                httpClient,
                responsesEndpointPath = chatEndpoint,
                embeddingEndpointPath = embeddingEndpoint,
                extraJson = mergedExtraJson
            )
            ApiDialect.CLAUDE -> ClaudeClient(
                provider.baseUrl,
                apiKey,
                model.modelName,
                httpClient,
                endpointPath = chatEndpoint
            )
            ApiDialect.GEMINI -> GeminiClient(provider.baseUrl, apiKey, model.modelName, httpClient)
        }
        return ResolvedChatClient(
            client = client,
            options = ChatOptions.fromExtraJson(mergedExtraJson).withEffort(
                effort ?: configuredEffort(model.extraJson) ?: configuredEffort(provider.extraJson)
                    ?.takeIf { it == "default" || it == "none" }, dialect),
            provider = provider,
            modelName = model.modelName
        )
    }

    /** OpenAI-compatible TTS / image client；独立 TTS 配置存在时优先于模型分配。 */
    suspend fun mediaForRole(role: ModelRole): ResolvedMediaClient {
        require(role == ModelRole.TTS || role == ModelRole.IMAGE) { "仅支持 TTS 或 IMAGE 角色" }
        if (role == ModelRole.TTS) {
            standaloneTtsClient(ttsSettingsStore.current())?.let { return it }
        }
        val (provider, model) = resolve(role)
        when (val route = ProviderProtocolPolicy.route(provider, model)) {
            ModelProtocolRoute.Media -> Unit
            is ModelProtocolRoute.Unsupported -> throw AiClientException.Unsupported(route.reason)
            else -> throw AiClientException.Unsupported("模型能力不是媒体类型")
        }
        val apiKey = providerRepository.apiKeyFor(provider)
            ?.takeIf(String::isNotBlank)
            ?: throw AiClientException.MissingKey(provider.name)
        return ResolvedMediaClient(
            client = OpenAiMediaClient(provider, model, apiKey, httpClient),
            provider = provider,
            model = model
        )
    }

    /** No fallback to a chat model: reranking is enabled only by an explicit assignment. */
    suspend fun rerankerOrNull(): RerankApiClient? {
        if (providerDao.getAssignment(ModelRole.RERANK)?.modelId == null) return null
        val (provider, model) = resolve(ModelRole.RERANK)
        when (val route = ProviderProtocolPolicy.route(provider, model)) {
            ModelProtocolRoute.Rerank -> Unit
            is ModelProtocolRoute.Unsupported -> throw AiClientException.Unsupported(route.reason)
            else -> throw AiClientException.Unsupported("模型能力不是重排类型")
        }
        val key = providerRepository.apiKeyFor(provider)?.takeIf(String::isNotBlank)
            ?: throw AiClientException.MissingKey(provider.name)
        return RerankApiClient(provider.baseUrl, key, model.modelName, httpClient,
            model.endpointPath, mergeExtraJson(provider.extraJson, model.extraJson))
    }

    /** 生图出口：独立生图配置优先（含 NovelAI），否则回落到「模型分配」的生图模型。 */
    suspend fun imageGeneration(): ResolvedImageGeneration {
        val config = imageApiSettingsStore.current()
        if (config.configured) {
            val apiKey = apiKeyStore.get(ImageApiSettingsStore.API_KEY_ALIAS)
                ?.takeIf(String::isNotBlank)
                ?: throw AiClientException.MissingKey("生图 API")
            if (config.provider == ImageApiProvider.NOVELAI) {
                return ResolvedImageGeneration(
                    client = NovelAiImageClient(
                        baseUrl = config.baseUrl,
                        apiKey = apiKey,
                        model = config.model,
                        defaultSize = config.effectiveSize,
                        positivePrompt = config.positivePrompt,
                        negativePrompt = config.negativePrompt,
                        sampler = config.sampler,
                        steps = config.steps,
                        scale = config.scale,
                        httpClient = httpClient
                    ),
                    label = "NovelAI ${config.model}"
                )
            }
            val useChat = config.provider == ImageApiProvider.OPENAI_CHAT
            val provider = AiProviderEntity(
                id = STANDALONE_ENTITY_ID,
                name = "生图 API",
                baseUrl = config.baseUrl,
                apiKeyAlias = ImageApiSettingsStore.API_KEY_ALIAS,
                type = AiProviderType.IMAGE,
                apiFormat = "OPENAI",
                adapter = AiProviderAdapter.CUSTOM,
                createdAt = 0
            )
            val model = AiModelEntity(
                id = STANDALONE_ENTITY_ID,
                providerId = STANDALONE_ENTITY_ID,
                modelName = config.model,
                type = AiModelType.IMAGE,
                endpointPath = if (useChat) "/chat/completions" else "/images/generations",
                extraJson = if (useChat) {
                    "{}"
                } else {
                    """{"body":{"size":"${config.effectiveSize}"}}"""
                },
                createdAt = 0
            )
            return ResolvedImageGeneration(
                client = OpenAiMediaClient(provider, model, apiKey, httpClient),
                label = config.model
            )
        }
        val resolved = mediaForRole(ModelRole.IMAGE)
        return ResolvedImageGeneration(
            client = resolved.client,
            label = resolved.model.modelName
        )
    }

    /** 「语音朗读」二级页里的独立 TTS API；Base URL + 模型齐了才算配置生效。 */
    private suspend fun standaloneTtsClient(settings: TtsSettings): ResolvedMediaClient? {
        if (!settings.aiApiConfigured) return null
        val apiKey = apiKeyStore.migrateAlias(TtsSettingsStore.API_KEY_ALIAS, TtsSettingsStore.apiKeyAlias(settings.aiProvider))
            ?.takeIf(String::isNotBlank)
            ?: throw AiClientException.MissingKey("语音朗读 API")
        val isGmiCloud = settings.aiIsGmiCloud
        val isMiniMax = settings.aiIsMiniMax
        val provider = AiProviderEntity(
            id = STANDALONE_ENTITY_ID,
            name = "语音朗读 API",
            baseUrl = settings.aiBaseUrl,
            apiKeyAlias = TtsSettingsStore.apiKeyAlias(settings.aiProvider),
            type = AiProviderType.TTS,
            apiFormat = if (settings.aiIsGemini) "GEMINI" else "OPENAI",
            adapter = when {
                settings.aiIsGemini -> AiProviderAdapter.GEMINI
                isMiniMax -> AiProviderAdapter.MINIMAX
                else -> AiProviderAdapter.CUSTOM
            },
            createdAt = 0
        )
        val model = AiModelEntity(
            id = STANDALONE_ENTITY_ID,
            providerId = STANDALONE_ENTITY_ID,
            modelName = settings.aiModel,
            type = AiModelType.TTS,
            endpointPath = when {
                settings.aiIsGemini -> "/interactions"
                settings.aiIsMimo -> "/chat/completions"
                settings.aiIsFish -> "/tts"
                settings.aiIsElevenLabs -> "/text-to-speech"
                isGmiCloud -> "/api/v1/ie/requestqueue/apikey/requests"
                isMiniMax -> "/t2a_v2"
                else -> "/audio/speech"
            },
            extraJson = if (settings.aiIsElevenLabs) {
                buildJsonObject {
                    put("body", buildJsonObject {
                        if (settings.aiVoiceId.isNotBlank()) put("voice_id", JsonPrimitive(settings.aiVoiceId))
                        if (settings.aiSupportsSpeed) put("voice_settings", buildJsonObject {
                            put("speed", JsonPrimitive(settings.aiSpeed.coerceIn(settings.aiSpeedRange)))
                        })
                    })
                }.toString()
            } else settings.aiGroupId.takeIf { isMiniMax && it.isNotBlank() }
                ?.let { """{"body":{"group_id":"$it"}}""" }
                ?: "{}",
            createdAt = 0
        )
        return ResolvedMediaClient(
            client = OpenAiMediaClient(provider, model, apiKey, httpClient, settings.aiProvider),
            provider = provider,
            model = model
        )
    }

    suspend fun geminiTtsVoices(): List<com.mozhi.reader.core.database.entity.TtsVoiceEntity> {
        return geminiVoiceDesigner().listVoices()
    }

    suspend fun geminiVoiceDesigner(): GeminiTtsClient {
        val current = ttsSettingsStore.current()
        // Claim a legacy key for the active provider before reading a different saved profile.
        apiKeyStore.migrateAlias(TtsSettingsStore.API_KEY_ALIAS, TtsSettingsStore.apiKeyAlias(current.aiProvider))
        val gemini = ttsSettingsStore.forProvider(TtsApiProvider.GEMINI)
        val resolved = if (!apiKeyStore.get(TtsSettingsStore.apiKeyAlias(TtsApiProvider.GEMINI)).isNullOrBlank()) {
            standaloneTtsClient(gemini) ?: throw AiClientException.NotConfigured("Gemini 语音服务")
        } else mediaForRole(ModelRole.TTS)
        require(resolved.provider.adapter == AiProviderAdapter.GEMINI ||
            (resolved.provider.adapter == AiProviderAdapter.CUSTOM && ApiDialect.fromWire(resolved.provider.apiFormat) == ApiDialect.GEMINI)) {
            "请先在语音朗读中配置 Gemini 服务"
        }
        val key = apiKeyStore.get(resolved.provider.apiKeyAlias)
            ?: throw AiClientException.MissingKey("Gemini TTS")
        return GeminiTtsClient(resolved.provider, resolved.model, key, httpClient)
    }

    private suspend fun resolve(role: ModelRole, overrideId: Long? = null): Pair<AiProviderEntity, AiModelEntity> {
        val modelId = overrideId ?: providerDao.getAssignment(role)?.modelId
            ?: (if (role == ModelRole.PROACTIVE_ANNOTATION) providerDao.getAssignment(ModelRole.CHEAP)?.modelId else null)
            ?: (if (role == ModelRole.TRANSLATION) providerDao.getAssignment(ModelRole.CHAT)?.modelId else null)
            ?: throw AiClientException.NotConfigured(role.label())
        val model = providerDao.getModel(modelId)
            ?: throw AiClientException.NotConfigured(role.label())
        if (model.type != role.requiredType()) {
            throw AiClientException.NotConfigured(role.label())
        }
        val provider = providerDao.getProvider(model.providerId)
            ?: throw AiClientException.NotConfigured(role.label())
        return provider to model
    }

    private fun ModelRole.requiredType(): AiModelType = when (this) {
        ModelRole.CHAT, ModelRole.TRANSLATION, ModelRole.CHEAP, ModelRole.SUGGESTION, ModelRole.PROACTIVE_ANNOTATION -> AiModelType.CHAT
        ModelRole.EMBEDDING -> AiModelType.EMBEDDING
        ModelRole.RERANK -> AiModelType.RERANK
        ModelRole.TTS -> AiModelType.TTS
        ModelRole.IMAGE -> AiModelType.IMAGE
    }

    private fun ModelRole.label(): String = when (this) {
        ModelRole.CHAT -> "对话模型"
        ModelRole.TRANSLATION -> "阅读翻译模型（或主对话模型）"
        ModelRole.CHEAP -> context.getString(com.mozhi.reader.R.string.batch_label)
        ModelRole.SUGGESTION -> "建议回复模型"
        ModelRole.PROACTIVE_ANNOTATION -> context.getString(com.mozhi.reader.R.string.annotation_role_label)
        ModelRole.EMBEDDING -> "Embedding 模型"
        ModelRole.RERANK -> "重排模型"
        ModelRole.TTS -> "TTS 模型"
        ModelRole.IMAGE -> "生图模型"
    }

    private companion object {
        /** 独立配置合成的临时实体 ID；不落库，仅用于语音缓存 key 与错误提示。 */
        const val STANDALONE_ENTITY_ID = -1L
    }
}
