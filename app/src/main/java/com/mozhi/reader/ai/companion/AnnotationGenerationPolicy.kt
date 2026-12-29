package com.mozhi.reader.ai.companion

import com.mozhi.reader.core.database.entity.AnnotationEntity
import com.mozhi.reader.core.database.entity.PersonaEntity
import com.mozhi.reader.core.datastore.ProactiveAnnotationLimits
import kotlin.math.roundToInt

internal fun ProactiveAnnotationLimits.chapterTargets(length: Int): Pair<Int, Int> {
    val max = if (chapterUnlimited) Int.MAX_VALUE else maxPerChapter
    if (!adaptiveDensity) return minPerChapter to max
    val scale = length.coerceAtLeast(1) / 3000.0
    val minimum = (minPerChapter * scale).roundToInt().coerceIn(1, ProactiveAnnotationLimits.MAX_PER_CHAPTER)
    val maximum = if (chapterUnlimited) max else (max * scale).roundToInt()
        .coerceIn(minimum, ProactiveAnnotationLimits.MAX_PER_CHAPTER)
    return minimum to maximum
}

internal fun AnnotationEntity.isGroundedCompanionNote(body: String): Boolean =
    personaId != null && note.isNotBlank() && startCharOffset in 0 until endCharOffset && endCharOffset <= body.length &&
        body.regionMatches(startCharOffset, selectedText, 0, endCharOffset - startCharOffset) &&
        selectedText.length == endCharOffset - startCharOffset

internal fun recentAnnotationDensity(notes: List<AnnotationEntity>, start: Int, end: Int): Int =
    notes.count { it.endCharOffset > (start - 1_500).coerceAtLeast(0) && it.endCharOffset <= end &&
        com.mozhi.reader.core.retrieval.AnnotationVisibility.isVisible(it,
            com.mozhi.reader.core.retrieval.ReadingScope.upto(it.chapterIndex, end)) }

internal fun liveDecisionFitsDensity(recent: Int, identity: String): Boolean {
    val chance = when (recent) {
        0 -> 100
        1 -> 60
        2 -> 30
        3 -> 12
        else -> 0
    }
    return Math.floorMod(identity.hashCode(), 100) < chance
}

private val interestTerm = Regex("[\\p{IsHan}]{2}|[a-zA-Z]{4,}")

internal fun annotationInterest(persona: PersonaEntity): (String) -> Int {
    val interests = sequenceOf(persona.subtitle, persona.personality, persona.speakingStyle)
        .flatMap { interestTerm.findAll(it.take(PROACTIVE_PERSONA_MAX_CHARS)).map { term -> term.value.lowercase() } }
        .toSet()
    return { text -> interestTerm.findAll(text.lowercase()).map { it.value }.distinct().count { it in interests } }
}

internal fun nearbyAnnotationCandidates(body: String, offset: Int, occupied: List<IntRange>): List<ProactiveAnnotationParagraph> =
    ProactiveAnnotationParagraphs.split(body)
        .filter { candidate -> occupied.none { it.first < candidate.end && it.last >= candidate.start } }
        .sortedBy { candidate ->
            when {
                offset < candidate.start -> candidate.start - offset
                offset >= candidate.end -> offset - candidate.end + 1
                else -> 0
            }
        }

internal data class ManualAnnotationRequest(
    val chapterIndex: Int,
    val sourceOffset: Int,
    val includeNext: Boolean = false,
    val appendCount: Int? = null
)

internal data class ManualAnnotationApproval(val day: Long, val maxNewNotes: Int, val revisions: Map<Int, String>)

internal enum class ManualAnnotationUnavailableReason {
    NO_PERSONA,
    NO_MODEL,
    BUSY,
    CHAPTER_UNAVAILABLE
}

internal sealed interface ManualAnnotationResult {
    data class Completed(val created: Int, val failed: Boolean) : ManualAnnotationResult
    data class ConfirmOverage(val remaining: Int, val approval: ManualAnnotationApproval) : ManualAnnotationResult
    data class Unavailable(val reason: ManualAnnotationUnavailableReason = ManualAnnotationUnavailableReason.BUSY) : ManualAnnotationResult
}
