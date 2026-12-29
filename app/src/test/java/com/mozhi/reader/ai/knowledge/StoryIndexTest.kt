package com.mozhi.reader.ai.knowledge

import com.mozhi.reader.core.database.entity.ChapterKnowledgeEntity
import com.mozhi.reader.core.retrieval.ReadingScope
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class StoryIndexTest {
    private fun entry(chapter: Int, content: ChapterKnowledge, end: Int = 1000): IndexedStoryChapter {
        val entity = ChapterKnowledgeEntity(1,chapter,"r",end,"h","m","m",3,ChapterKnowledgeCodec.encode(content),1)
        return IndexedStoryChapter.from(requireNotNull(ChapterKnowledgeCodec.visible(entity,ReadingScope.WholeBook,"r")))
    }

    @Test fun denseLongChapterKeepsItsStructuredTailEvidenceAndVerifiedAlias() = runBlocking {
        val needle = KnowledgeFact("回收最初的不起眼铜铃", "她拾起了墙角的小铜铃。", 888, 888+"她拾起了墙角的小铜铃。".length)
        val aliasQuote = KnowledgeFact("别称", "林舟在村里常被叫小舟。", 100,100+"林舟在村里常被叫小舟。".length)
        val alias = KnowledgeCharacter("林舟",listOf(aliasQuote),
            listOf(KnowledgeCharacterAttribute(CharacterAttributeKind.ALIAS,"小舟",aliasQuote)))
        val filler = (0 until 30).map { KnowledgeFact("普通事情$it","一场普通的雨。",it*10,it*10+"一场普通的雨。".length) }
        val long = ChapterKnowledge(filler+needle, listOf(alias), outline="很长的原始叙事。".repeat(180)+"长稿尾部独有信息。",
            indexTerms=listOf("铜铃","极少出现的古钟"), brief="早期遭遇，其中留下一件不起眼的东西。")
        val snapshot = StoryIndexSnapshot("r",0,listOf(entry(0,long),entry(1,ChapterKnowledge(
            listOf(KnowledgeFact("日常晚饭","他们做了一顿饭。",0,"他们做了一顿饭。".length)),outline="日常晚饭"))))
        val scope = ReadingScope.upto(1,1000)
        val leaf = snapshot.leaves(scope).first()
        assertEquals(long.brief,leaf.outline)
        assertFalse(leaf.outline.contains("长稿尾部独有信息"))
        assertEquals(31,leaf.facts.count { it != aliasQuote })
        assertTrue(snapshot.route(scope,"铜铃").any { it.chapter == 0 })
        assertTrue(snapshot.route(scope,"古钟").any { it.chapter == 0 })
        assertTrue(snapshot.route(scope,"小舟").any { it.chapter == 0 })
    }

    @Test fun batchedBriefAndTermsCannotSearchFutureInterpretation() = runBlocking {
        val quote = "门外有风。"
        val value = ChapterKnowledge(listOf(KnowledgeFact("凶手是乙",quote,0,quote.length)),
            outline="凶手是乙", indexTerms=listOf("凶手"), brief="秘密身份", batchEnd=2,batchOffset=10)
        val snapshot = StoryIndexSnapshot("r",0,listOf(entry(0,value,quote.length)))
        val rewound = ReadingScope.upto(0,quote.length)
        assertFalse(snapshot.leaves(rewound).single().outline.contains("秘密"))
        assertTrue(snapshot.route(rewound,"秘密身份").isEmpty())
        assertTrue(snapshot.route(rewound,"门外有风").isNotEmpty())
        assertTrue(snapshot.coveredEnds(rewound).isEmpty())
        val unlocked = ReadingScope.upto(2,10)
        assertEquals("秘密身份", snapshot.leaves(unlocked).single().outline)
        assertTrue(snapshot.route(unlocked,"秘密身份").isNotEmpty())
    }

    @Test fun laterChapterWritesDontInvalidateEarlierReadingContext() = runBlocking {
        val version = com.mozhi.reader.core.database.dao.StoryIndexRevision
        val book = 991L
        val early = version.current(book,3)
        version.writing(book,6) { Unit }
        assertEquals(early,version.current(book,3))
        version.writing(book,2) { Unit }
        assertNotEquals(early,version.current(book,3))
    }

    @Test fun oldRowsAndSameRequestBriefRemainCompatible() {
        val raw = """{"outline":"小舟拾起铜铃。","summary":[{"text":"拾铃","quote":"小舟拾起铜铃。"}]}"""
        val part = KnowledgePart(0,"小舟拾起铜铃。")
        val old = ChapterKnowledgeCodec.parse(raw,part)
        assertEquals("",old.brief)
        val modern = ChapterKnowledgeCodec.parse(raw.replace("\"outline\"","\"brief\":\"找到铜铃。\",\"outline\""),part)
        assertEquals(old.outline,modern.outline)
        assertEquals("找到铜铃。",modern.brief)
        assertEquals(modern.summary,old.summary)
    }
}
