package com.mozhi.reader.core.datastore

enum class LiveCadence(val label: String, val maxDecisions: Int, val pauseMs: Long) {
    QUIET("克制", 10, 300_000L), BALANCED("自然", 30, 120_000L), LIVELY("活跃", 100, 60_000L),
    CUSTOM("自定义", 30, 120_000L)
}

enum class ProactiveAnnotationNotice { OFF, BUILT_IN, FAST_MODEL }

/**
 * agent 主动调用的总闸（2026-08-24 用户定调的硬规则）。
 *
 * BYOK 花的是用户自己的额度，所以**凡是 agent 自己决定发起的付费调用都必须能单独关掉**，
 * 而且默认保守。这里只收「应用替用户掏钱」的那几类：
 *
 * - 自主发语音：模型在回复里打 `[语音]` 标记，应用替它调一次 TTS。
 * - 自主生图：模型自己调 `generate_image`。
 * - 随读段评及其语音/配图：读完一章后应用自动发起的批量调用。
 *
 * 关闭的语义是**彻底不给这个能力**，不是「给了但拦住」：提示词里不写语音标记说明，
 * 工具表里不注册 generate_image。留一个注册了却永远失败的工具只会误导模型
 * （与 MemoryScope.longTermEnabled 关掉即不注册 recall_memory 同一纪律）。
 */
data class CompanionAutonomySettings(
    /** 允许 AI 自己决定哪一句发语音。关＝提示词不提语音，永不自动合成。 */
    val voiceRepliesEnabled: Boolean = false,
    /** 允许 AI 自己决定生成插图。关＝generate_image 不注册。 */
    val imageRepliesEnabled: Boolean = false,
    /** 各书随读段评的默认开关。单书可明确开启或关闭，旧数据继续跟随默认。 */
    val proactiveAnnotationsEnabled: Boolean = false,
    /** 段评附语音；受 [proactiveAnnotationsEnabled] 约束。 */
    val proactiveAnnotationVoiceEnabled: Boolean = false,
    /** 段评附插图；受 [proactiveAnnotationsEnabled] 约束。 */
    val proactiveAnnotationImageEnabled: Boolean = false,
    val annotationNotice: ProactiveAnnotationNotice = ProactiveAnnotationNotice.BUILT_IN,
    /** 段评数量与频控的全局默认值；单本书可在详情页覆盖。 */
    val annotationLimits: ProactiveAnnotationLimits = ProactiveAnnotationLimits(),
    /** 按书覆盖表，键为书 id；`enabled` 为假的条目视为跟随全局。 */
    val annotationLimitsByBook: Map<Long, BookProactiveAnnotationLimits> = emptyMap(),
    /** Empty preserves the previous behavior: follow the current companion. */
    val annotationPersonaIds: Set<Long> = emptySet(),
    val annotationPrompts: List<GlobalPromptPreset> = ProactiveAnnotationPrompts.DEFAULTS,
    /** 多个角色参与段评时互相看得见并偶尔接话；关＝各写各的，沿用旧行为。 */
    val annotationInterplay: Boolean = true,
    val annotationDwell: Boolean = true,
    val annotationLiveDecision: Boolean = false,
    val liveCadence: LiveCadence = LiveCadence.BALANCED,
    val customDecisionCap: Int = 30,
    val customPauseMinutes: Int = 2,
    val dayBoosts: Set<String> = emptySet(),
    val decisionSeconds: Int? = null,
    val dailyDecisionLimit: Int? = null,
    val annotationDisplay: AnnotationDisplay = AnnotationDisplay.SMART,
    val annotationOpenTrigger: AnnotationOpenTrigger = AnnotationOpenTrigger.DOUBLE_TAP,
    val annotationGenerationMode: AnnotationGenerationMode = AnnotationGenerationMode.CHAPTER_BATCH,
    val inlineNoteBarColor: String = InlineNoteBarColors.SOFT,
    val inlineNoteFontScale: Float = DEFAULT_INLINE_NOTE_FONT_SCALE,
    val annotationAppendCount: Int = DEFAULT_ANNOTATION_APPEND_COUNT,
    val annotationContextBoundaries: Map<Long, Int> = emptyMap()
) {
    val decisionCap get() = dailyDecisionLimit?.coerceIn(1, 1440)
        ?: if (liveCadence == LiveCadence.CUSTOM) customDecisionCap.coerceIn(1, 1440) else liveCadence.maxDecisions
    val decisionPause get() = decisionSeconds?.coerceIn(MIN_LIVE_DECISION_SECONDS, MAX_LIVE_DECISION_SECONDS)?.times(1000L)
        ?: if (liveCadence == LiveCadence.CUSTOM) customPauseMinutes.coerceIn(1, 1440) * 60_000L else liveCadence.pauseMs
    fun annotationPersonasFor(activePersonaId: Long?): List<Long> =
        if (annotationPersonaIds.isEmpty()) listOfNotNull(activePersonaId)
        else annotationPersonaIds.filter { it > 0 }.sorted()

    fun annotationEnabledFor(bookId: Long): Boolean =
        annotationLimitsByBook[bookId]?.activation ?: proactiveAnnotationsEnabled

    fun annotationVoiceFor(bookId: Long): Boolean =
        annotationEnabledFor(bookId) && proactiveAnnotationVoiceEnabled

    fun annotationImageFor(bookId: Long): Boolean =
        annotationEnabledFor(bookId) && proactiveAnnotationImageEnabled

    fun noticeActiveFor(bookId: Long): Boolean =
        annotationEnabledFor(bookId) && annotationNotice != ProactiveAnnotationNotice.OFF

    val anyAnnotationEnabled: Boolean
        get() = proactiveAnnotationsEnabled || annotationLimitsByBook.values.any { it.activation == true }

    /** 某本书实际生效的段评额度。 */
    fun annotationLimitsFor(bookId: Long): ProactiveAnnotationLimits =
        resolveProactiveAnnotationLimits(annotationLimits, annotationLimitsByBook[bookId])
    /** 总开关关掉时，两个媒体子项一律视为关——避免「子项开着但看不出没生效」。 */
    val annotationVoiceActive: Boolean
        get() = proactiveAnnotationsEnabled && proactiveAnnotationVoiceEnabled

    val annotationImageActive: Boolean
        get() = proactiveAnnotationsEnabled && proactiveAnnotationImageEnabled

    val noticeActive: Boolean
        get() = proactiveAnnotationsEnabled && annotationNotice != ProactiveAnnotationNotice.OFF

    /** 有没有任何一项主动调用是开着的；设置页据此写摘要。 */
    val anyEnabled: Boolean
        get() = voiceRepliesEnabled || imageRepliesEnabled || anyAnnotationEnabled
}
