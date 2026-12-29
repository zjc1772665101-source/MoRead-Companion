package com.mozhi.reader.ai.companion

import com.mozhi.reader.core.database.entity.PersonaEntity
import com.mozhi.reader.core.datastore.ProactiveAnnotationLimits
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AnnotationGenerationPolicyTest {
    @Test fun defaultDensityScalesWithChapterLengthAndCustomCountsStayFixed() {
        val recommended = ProactiveAnnotationLimits.READING_DEFAULT
        assertEquals(7 to 10, recommended.chapterTargets(3_000))
        assertEquals(14 to 20, recommended.chapterTargets(6_000))
        assertEquals(1 to 1, recommended.chapterTargets(100))
        assertEquals(4 to 10, recommended.withMinPerChapter(4).chapterTargets(6_000))
    }

    @Test fun recentDensityLowersTheChanceWithoutPreventingAnEmptyViewportDecision() {
        val identities = (0 until 500).map { "revision:0:$it:${it + 20}" }
        val eligible = (0..4).map { count -> identities.count { liveDecisionFitsDensity(count, it) } }
        assertEquals(500, eligible.first())
        assertEquals(0, eligible.last())
        assertTrue(eligible.zipWithNext().all { (fewer, more) -> fewer > more })
        assertFalse(liveDecisionFitsDensity(5, "already dense"))
    }

    @Test fun differentCompanionsRankPassagesByTheirInterests() {
        val persona = PersonaEntity(name = "A", personality = "Looks for promises and motives", isRoleplay = false, createdAt = 0)
        val literary = persona.copy(name = "B", personality = "Watches rhythm and diction")
        val passage = "A promise appears to conceal her motives."
        assertTrue(annotationInterest(persona)(passage) > annotationInterest(literary)(passage))
    }
}
