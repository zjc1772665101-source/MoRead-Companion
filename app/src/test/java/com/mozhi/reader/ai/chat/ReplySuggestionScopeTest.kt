package com.mozhi.reader.ai.chat

import com.mozhi.reader.ai.agent.ReadingTurnGuard
import com.mozhi.reader.ai.agent.ReadingPositionChangedException
import com.mozhi.reader.ai.client.*
import com.mozhi.reader.core.database.entity.*
import com.mozhi.reader.core.retrieval.ReadingScope
import io.mockk.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class ReplySuggestionScopeTest {
    @Test fun suggestionsUseOnlyEligibleTurnsAndDiscardResponseAfterRetreat() = runTest {
        val safe=ReadingScope.upto(3,80)
        val future=ReadingScope.upto(7,99)
        val rows=listOf(
            row(1,"user","safe question",safe), row(2,"assistant","SAFE_REPLY",null),
            row(3,"user","EIGHT_MARKER",future), row(4,"assistant","EIGHT_MARKER answer",null),
            row(5,"user","question again",safe), row(6,"assistant","LOCAL_REPLY",null)
        )
        var live=safe
        val factory=mockk<AiClientFactory>()
        val client=mockk<ChatApiClient>()
        val resolved=ResolvedChatClient(client, ChatOptions.Default, mockk<AiProviderEntity>(), "test")
        coEvery { factory.forRole(ModelRole.SUGGESTION, any()) } returns resolved
        val seen=slot<List<ChatMessage>>()
        coEvery { client.chat(capture(seen),any()) } returns """["接着聊"]"""
        val svc=ReplySuggestionService(factory)
        assertEquals(listOf("接着聊"),svc.suggest("友","书",rows,ReadingTurnGuard(safe,{live})))
        assertTrue(seen.captured.toString().contains("SAFE_REPLY"))
        assertFalse(seen.captured.toString().contains("EIGHT_MARKER"))
        coEvery { client.chat(any(),any()) } coAnswers {
            live=ReadingScope.upto(2,0)
            """["不能交付"]"""
        }
        val result=runCatching { svc.suggest("友","书",rows,ReadingTurnGuard(safe,{live})) }
        assertTrue(result.exceptionOrNull() is ReadingPositionChangedException)
    }

    private fun row(id:Long,role:String,content:String,scope:ReadingScope?) =
        MessageEntity(id=id,conversationId=1,role=role,content=content,createdAt=id,
            sourceScopeChapterIndex=scope?.maxChapterIndex ?: -1,sourceScopeCharOffset=scope?.maxCharOffset ?: -1)
}
