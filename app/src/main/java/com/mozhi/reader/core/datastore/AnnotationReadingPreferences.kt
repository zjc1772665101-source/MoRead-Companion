package com.mozhi.reader.core.datastore

enum class AnnotationDisplay { SMART, EXPANDED, COLLAPSED }

enum class AnnotationOpenTrigger { DOUBLE_TAP, SINGLE_TAP }

enum class AnnotationGenerationMode {
    CHAPTER_BATCH,
    CACHED_PER_PARAGRAPH,
    PER_PARAGRAPH
}

object InlineNoteBarColors {
    const val SOFT = ""
    const val ACCENT = "accent"
    const val AMBER = "amber"
    const val BAMBOO = "bamboo"
    const val INDIGO = "indigo"
    const val ROSE = "rose"
    val PRESETS = listOf(SOFT, ACCENT, AMBER, BAMBOO, INDIGO, ROSE)
    private val HEX_REGEX = Regex("^#[0-9a-fA-F]{6}$")

    fun normalize(raw: String?): String {
        val value = raw?.trim()?.lowercase().orEmpty()
        return when {
            value in PRESETS -> value
            HEX_REGEX.matches(value) -> value
            else -> SOFT
        }
    }
}

enum class AnnotationPreparation {
    FOLLOW_READING, CURRENT_CHAPTER, CURRENT_AND_NEXT, CUSTOM;

    /** -1 means no unread text; zero includes the rest of the current chapter. */
    internal fun unreadAhead(custom: Int) = when (this) {
        FOLLOW_READING -> -1
        CURRENT_CHAPTER -> 0
        CURRENT_AND_NEXT -> 1
        CUSTOM -> custom.coerceIn(2, ProactiveAnnotationLimits.MAX_AHEAD_CHAPTERS)
    }

    fun applyTo(limits: ProactiveAnnotationLimits, extra: Int = limits.aheadChapters) = when (this) {
        FOLLOW_READING -> limits.copy(timing = ProactiveAnnotationTiming.FOLLOW_READING, aheadChapters = 0)
        CURRENT_CHAPTER -> limits.copy(timing = ProactiveAnnotationTiming.ON_CHAPTER_ENTRY, aheadChapters = 0)
        CURRENT_AND_NEXT -> limits.copy(timing = ProactiveAnnotationTiming.ON_CHAPTER_ENTRY, aheadChapters = 1)
        CUSTOM -> limits.copy(timing = ProactiveAnnotationTiming.ON_CHAPTER_ENTRY,
            aheadChapters = extra.coerceIn(2, ProactiveAnnotationLimits.MAX_AHEAD_CHAPTERS))
    }

    companion object {
        fun from(limits: ProactiveAnnotationLimits): AnnotationPreparation = when {
            limits.timing != ProactiveAnnotationTiming.ON_CHAPTER_ENTRY -> FOLLOW_READING
            limits.aheadChapters == 0 -> CURRENT_CHAPTER
            limits.aheadChapters == 1 -> CURRENT_AND_NEXT
            else -> CUSTOM
        }
    }
}

internal const val DEFAULT_INLINE_NOTE_FONT_SCALE = 0.74f
internal const val MIN_INLINE_NOTE_FONT_SCALE = 0.55f
internal const val MAX_INLINE_NOTE_FONT_SCALE = 1.20f

internal fun normalizeInlineNoteFontScale(raw: Float?): Float {
    val value = raw?.takeIf { it.isFinite() } ?: DEFAULT_INLINE_NOTE_FONT_SCALE
    return value.coerceIn(MIN_INLINE_NOTE_FONT_SCALE, MAX_INLINE_NOTE_FONT_SCALE)
}

internal const val DEFAULT_ANNOTATION_APPEND_COUNT = 5
internal val ANNOTATION_APPEND_COUNTS = 1..20
internal const val MIN_LIVE_DECISION_SECONDS = 5
internal const val MAX_LIVE_DECISION_SECONDS = 86_400
internal const val DEFAULT_LIVE_DECISION_SECONDS = 60
internal const val DEFAULT_LIVE_DECISION_CAP = 150
