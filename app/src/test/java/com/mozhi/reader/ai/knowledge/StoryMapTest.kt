package com.mozhi.reader.ai.knowledge

import com.mozhi.reader.core.text.QuoteMatcher
import com.mozhi.reader.ai.companion.ProactiveAnnotationParagraphs
import com.mozhi.reader.ai.companion.ProactiveAnnotationParser
import org.junit.Assert.*
import org.junit.Test

class StoryMapTest {
    private fun leaf(i: Int) = StoryLeaf(i, ("第" + (i+1) + "章。") + "院子的钟声依次响起。".repeat(17),
        listOf(if (i==2) "蓝绳" else "窗户"), signature = "source-" + i)
    @Test fun allEarlierShortChaptersAppearEvenWhenQueryIsUnrelated() {
        val rows=(0..4).map(::leaf)
        val story=StoryMap.spine(rows, 3, 3000)
        for (i in 1..4) assertTrue(story.contains("〔" + i+"〕"))
        assertFalse(story.contains("〔5〕"))
        assertTrue(StoryMap.route(rows,"蓝绳",2).contains(2))
    }
    @Test fun nonLandmarkSurvivesRealIntervalAndUndoRewindInvalidatesIt() {
        val rows=(0..7).map(::leaf)
        val all = rows.toMutableList()
        val entry = com.mozhi.reader.core.database.entity.ChapterKnowledgeEntity(
            1, 2, "revision", 4, ChapterKnowledgeCodec.hash("蓝绳打结"), "model", "model", 3, "{}", 1)
        val original = ChapterKnowledge(emptyList(), outline = all[2].outline, indexTerms = listOf("蓝绳"))
        all[2] = StoryMap.from(VisibleChapterKnowledge(entry, original))
        val band=StoryBand(0,7,StoryMap.fingerprint(all),"〔3〕旧蓝绳被系成双结；七盏灯都已点亮。")
        all[7]=all[7].copy(bands=listOf(band))
        assertTrue(StoryMap.spine(all,7,160).contains("旧蓝绳"))
        assertFalse(StoryMap.spine(all,3,160).contains("七盏灯"))
        val edited = original.copy(outline = "铜铃仍在门边。", userEdited = true)
        all[2] = StoryMap.from(VisibleChapterKnowledge(entry, edited))
        assertTrue(StoryMap.spine(all, 7, 400).contains(edited.outline))
        assertTrue(StoryMap.route(all, "铜铃", 1).contains(2))
        assertFalse(StoryMap.validBand(band,all.associateBy { it.chapter }))
        assertFalse(StoryMap.spine(all,7,160).contains("七盏灯"))
    }
    @Test fun missingRowsUnreadyBandAndTinyBudgetAreHonest() {
        val rows=(0..8).map(::leaf).filter { it.chapter!=3 }
        val text=StoryMap.spine(rows,8,120)
        assertTrue(text.length<=120)
        assertTrue(text.contains("尚无梗概"))
        assertTrue(text.contains("第 4 章尚无梗概"))
        assertEquals("",StoryMap.spine(rows,-1,800))
        assertEquals("甲",StoryMap.clip("甲😀乙",2))
    }
    @Test fun overviewSeparatesCompleteBriefsFromEvenlySampledLargeBook() {
        val rows = (0 until 1000).map(::leaf)
        assertEquals(StoryOverviewMode.SELECTION,StoryMap.overview(rows,999,9600).mode)
        val shortRange = StoryMap.overview(rows,19,9600,8)
        assertEquals(StoryOverviewMode.BRIEFS,shortRange.mode)
        assertTrue(shortRange.text.contains("〔9〕"))
        assertFalse(shortRange.text.contains("〔8〕"))
        assertTrue(shortRange.text.contains("〔20〕"))
    }

    @Test fun uniqueAnchoringDoesNotGuessWhichOccurrenceOrDriftThroughParaphrase() {
        val q="她把蓝绳打成双结。"
        val text="灯灭了。"+q+"门锁了。"
        val span=QuoteMatcher.uniqueInTarget(text,q)!!
        assertEquals(q,text.substring(span.start,span.end))
        assertNull(QuoteMatcher.uniqueInTarget(q+q,q))
        assertNull(QuoteMatcher.uniqueInTarget(text,"她把蓝绳用银针穿过木棍。"))
        assertEquals(1,ProactiveAnnotationParagraphs.split(q).size)
        assertTrue(ProactiveAnnotationParagraphs.split("第二章 旧院").isEmpty())
        assertTrue(ProactiveAnnotationParser.deliberateSilence("""{"speak":false}"""))
        assertFalse(ProactiveAnnotationParser.deliberateSilence("""{"speak":"false"}"""))
        assertFalse(ProactiveAnnotationParser.deliberateSilence("""{"speak":false,"note":"冲突"}"""))
        assertFalse(ProactiveAnnotationParser.deliberateSilence("not JSON"))
    }
    @Test fun dwellRequiresFullyVisibleRealSentenceEvenAcrossPageBoundaries() {
        val a="红灯在旧院子里挂了一整晚。"
        val b="她把双结拆开又重新系好。"
        val s=a+b+"只露出这半句"
        val hit=ProactiveAnnotationParagraphs.liveTarget(s,4,emptySet())!!
        assertEquals(b,s.substring(hit.start,hit.end))
        assertNull(ProactiveAnnotationParagraphs.liveTarget(s,4,setOf(hit.end)))
    }
    @Test fun longChapterSearchDoesNotSilentlyStopAtFirstTwentyFourThousandChars() {
        val raw="前院仍然没人。".repeat(5300)+"这里有人用紫铜钥匙开门。"
        val hits=StoryMap.sourceCandidates(1,4,raw,"紫铜钥匙")
        val found=hits.single { it.text.contains("紫铜钥匙") }
        assertTrue(found.startCharOffset>24_000)
        assertEquals(found.text,raw.substring(found.startCharOffset,found.endCharOffset))
    }

    @Test fun veryLongImportedChapterUsesBoundedOrderedMergeGroups() {
        assertEquals(0,KnowledgeGenerationPlan.mergeCalls(1))
        assertEquals(1,KnowledgeGenerationPlan.mergeCalls(8))
        assertEquals(2,KnowledgeGenerationPlan.mergeCalls(9))
        assertEquals(9,KnowledgeGenerationPlan.mergeCalls(64))
        val text="鸟穿过窗。".repeat(18000)
        assertEquals(text,ChapterKnowledgeCodec.parts(text,false).joinToString("") { it.text })
    }
}
