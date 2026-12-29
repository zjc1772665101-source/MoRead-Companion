package com.mozhi.reader.ai.knowledge

import com.mozhi.reader.ai.client.AiJson
import com.mozhi.reader.ai.client.ChatUsageAccumulator
import com.mozhi.reader.core.database.entity.ChapterEntity
import com.mozhi.reader.core.database.entity.ChapterKnowledgeEntity
import com.mozhi.reader.core.retrieval.ReadingScope
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.*
import org.junit.Test

class BookMapUpgradeTest {
    @Test fun selectionRoundTripsSparseChaptersAndCannotBroadenItsEnd() {
        val chapters = (0..999).map { ChapterEntity(bookId = 1, chapterIndex = it, title = "#${it + 1}", href = "", charCount = 3000) }
        val selection = BookMapSelection("edition",false,99,1600,listOf(3,4,5,6,7,19,99))
        val recovered = AiJson.decodeFromString<BookMapSelection>(AiJson.encodeToString(selection))
        assertEquals(selection, recovered)
        assertEquals(selection.indices,recovered.resolve(chapters).map { it.chapterIndex })
        assertThrows(BookMapConsentChanged::class.java) { selection.copy(indices = listOf(3,100)).resolve(chapters) }
        assertThrows(BookMapConsentChanged::class.java) { selection.copy(indices = listOf(3,3)).resolve(chapters) }
    }

    @Test fun truncationCarriesOnlyMissIntoCompatibleUnsentBatchAndIsolatesRepeatedMiss() = runTest {
        val sent = mutableListOf<List<Int>>()
        val committed = mutableListOf<Int>()
        val prefixes = mutableListOf<Int>()
        val outcome = MapSelectionPass.run(6,0,MapBatchPolicy(chapters = 3, chars = 20),
            length = { when (it) { 2,3 -> 8; 5 -> 12; else -> 4 } }, batchCap = { 3 }, window = { 1 }, shouldYield = { false },
            progress = { _, prefix -> prefixes += prefix }) { rows, save ->
            sent += rows
            val pending = if (1 in rows && rows.size > 1) listOf(1) else emptyList()
            for (row in rows - pending.toSet()) { committed += row; save(row) }
            pending
        }
        assertEquals(listOf(listOf(0,1,2),listOf(1,3,4),listOf(1),listOf(5)),sent)
        assertEquals((0..5).toList(),committed.sorted())
        assertEquals(listOf(0,1,1,1,1,5,6),prefixes)
        assertFalse(outcome.yielded)
        assertTrue(outcome.missing.isEmpty())
    }

    @Test fun adaptiveWindowCanRecoverAndAbsentOutputBudgetNeverAddsACap() {
        val normal = MapPreset.FAST.policy(MapBatchPolicy(),8)
        assertNull(normal.outputTokens)
        assertTrue(normal.end(0,128) { 1200 } > 20)
        assertEquals(2,normal.copy(outputTokens = 2300).end(0,128) { 1200 })
        val run = MapRun(limit = normal.maxParallel,initial = normal.parallel)
        assertEquals(4,run.parallelism)
        run.retry(backoff = true)
        assertEquals(1,run.parallelism)
        repeat(60) { run.record(ChatUsageAccumulator(),true) }
        assertEquals(8,run.parallelism)
    }

    @Test fun independentOutlineAndEvidenceHaveSeparateVisibility() {
        val raw = "林舟敲响了木门。"
        val fact = KnowledgeFact("林舟",raw,0,raw.length)
        val separated = ChapterKnowledge(listOf(fact), outline = "林舟来敲门", mentions = listOf(StoryMention("林舟",StoryMentionKind.MENTION,fact)))
        val crossing = ChapterKnowledge(listOf(fact.copy(text = "林舟的后期身份")),outline = "后期身份",
            batchEnd = 14,batchOffset = 100,isolated = separated)
        val row = ChapterKnowledgeEntity(1,9,"rev",raw.length,ChapterKnowledgeCodec.hash(raw),
            "m","m",3,ChapterKnowledgeCodec.encode(crossing),0)
        assertNull(ChapterKnowledgeCodec.visible(row,ReadingScope.upto(9,raw.length-1),"rev"))
        val local = requireNotNull(ChapterKnowledgeCodec.visible(row,ReadingScope.upto(9,raw.length),"rev"))
        assertTrue(local.isolatedRecap)
        assertEquals(separated,local.content)
        assertEquals(crossing,ChapterKnowledgeCodec.visible(row,ReadingScope.upto(14,100),"rev")?.content)
        assertEquals(9,earliestStoryMentions(listOf(local),setOf("林舟")).getValue("林舟").first.chapterIndex)
    }

    @Test fun localInspectionSeparatesLengthProblemsFromRejectedEvidence() {
        val raw = "林舟敲门，随后摇铃。"
        val objectText = """{"outline":"序" , "summary":[{"text":"敲门","quote":"林舟敲门"},{"text":"不存在","quote":"虚构的引文"}]}"""
        val content = ChapterKnowledgeCodec.parseBatch(AiJson.parseToJsonElement(objectText).jsonObject,KnowledgePart(0,raw))
            .copy(brief = "叙".repeat(300))
        val row = ChapterKnowledgeEntity(1,3,"rev",raw.length,ChapterKnowledgeCodec.hash(raw),
            "m","m",3,ChapterKnowledgeCodec.encode(content),0)
        assertEquals(setOf(MapIssueKind.BRIEF_LENGTH,MapIssueKind.EVIDENCE),
            BookMapCheck.inspect(3,raw,row,"rev").map { it.kind }.toSet())
        assertTrue(BookMapCheck.inspect(3,raw,row.copy(contentJson = ChapterKnowledgeCodec.encode(content.copy(
            brief = "敲门",evidenceWarnings = false))),"rev").isEmpty())
    }

    @Test fun parseMapReviewReplyStripsTagFiltersUnreadAndDeduplicates() {
        val raw = """
            **审查意见**：第 2 章末句疑似被截断，建议重生成。
            REPAIR_CHAPTERS: [{"chapter": 2, "reason": "章纲疑似缺尾"}, {"chapter": 2, "reason": "重复项"}, {"chapter": 99, "reason": "越界未读"}]
        """.trimIndent()
        val (clean, suggestions) = parseMapReviewReply(raw, allowedChapters = setOf(0, 1, 2))
        assertFalse(clean.contains("REPAIR_CHAPTERS"))
        assertTrue(clean.contains("第 2 章末句疑似被截断"))
        assertEquals(listOf(MapReviewSuggestion(1, "章纲疑似缺尾")), suggestions)

        val fenced = "说明如下\nREPAIR_CHAPTERS: ```json\n[{\"chapter\": 1, \"reason\": \"漏记转折\"}]\n```"
        val (fencedClean, fencedList) = parseMapReviewReply(fenced, allowedChapters = setOf(0, 1))
        assertEquals("说明如下", fencedClean)
        assertEquals(listOf(MapReviewSuggestion(0, "漏记转折")), fencedList)

        val broken = "没有结构化行的回复\nREPAIR_CHAPTERS: not-json"
        val (brokenClean, brokenList) = parseMapReviewReply(broken, allowedChapters = setOf(0))
        assertEquals(broken, brokenClean)
        assertTrue(brokenList.isEmpty())
    }

    @Test fun pendingBandCandidatesExcludeExistingAndUnreadBlocks() {
        val chapters = (0 until 17).map {
            ChapterEntity(bookId = 1, chapterIndex = it, title = "#${it + 1}", href = "", charCount = 100)
        }
        val existing = listOf(StoryBand(8, 15, "sig", "已有总结"))
        val bound = ReadingScope.upto(16, 40)
        val pending = pendingBandCandidates(chapters, bound, existing)
        assertEquals(listOf(0 to 7), pending.map { it.first to it.last })
    }
}
