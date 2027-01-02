package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.agent.AgentTool
import com.mozhi.reader.ai.agent.ToolResult
import com.mozhi.reader.ai.client.ToolSpec
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.Assert.*
import java.util.UUID

/** Synthetic data only. Exercises production dispatcher, not a copy of its guard. */
class AcpBookReadbackTurnTest {
    private val sid="test-session"
    private val tid="synthetic-turn-0001"
    private fun id()=JsonPrimitive("mozhi-book:"+UUID.randomUUID())
    private val query=buildJsonObject { put("query","blue cup") }
    private fun params(n:String,a:JsonObject,s:String=sid)=buildJsonObject {
        put("sessionId",s);put("turnId",tid);put("name",n);put("arguments",a)
    }
    private fun tool(n:String,body:suspend(JsonObject)->ToolResult)=object:AgentTool{
        override val spec=ToolSpec(n,"",JsonObject(emptyMap()))
        override val displayName=n
        override suspend fun execute(arguments:JsonObject)=body(arguments)
    }
    private suspend fun withTurn(scope:CoroutineScope, tools:Map<String,AgentTool>, guard:suspend()->Unit={},
        check:suspend(AcpBookToolTurn,Channel<JsonObject>,suspend(JsonPrimitive,JsonObject)->Unit)->Unit) {
        val turn=AcpBookToolTurn(scope,sid,tid,tools,checkOwnerAndProgress=guard);val results=Channel<JsonObject>(10)
        try { withTimeout(4000) {check(turn,results){_,v->results.send(v)}} } finally { turn.close();results.close() }
    }
    private fun JsonObject.value()=getValue("value").jsonObject
    private fun JsonObject.ok()=value().getValue("ok").jsonPrimitive.boolean

    @Test fun utf8ClipNeverSplitsSurrogateOrByteSequence(){
        assertEquals("a" to 1,clipUtf8("a😀甲",4)); assertEquals("a😀" to 5,clipUtf8("a😀甲",5));assertEquals("中文" to 6,clipUtf8("中文abc",6))
    }
    @Test fun wrongOwnerDoesNotRead()=runBlocking {
        val t=tool("search_book"){error("not callable")};withTurn(this,mapOf("search_book" to t)){a,q,send->
            a.receive(id(),params("search_book",query,"other"),send);assertFalse(q.receive().ok())
        }
    }
    @Test fun unrelatedToolIsNotExposedEvenIfReaderToolsetReturnsIt()=runBlocking {
        val t=tool("list_notes"){error("not callable")};withTurn(this,mapOf("list_notes" to t)){a,q,send->
            a.receive(id(),params("list_notes",JsonObject(emptyMap())),send);assertEquals("invalid",q.receive().value()["code"]?.jsonPrimitive?.content)
        }
    }
    @Test fun inputCannotSelectABook()=runBlocking {
        val t=tool("search_book"){error("not callable")};withTurn(this,mapOf("search_book" to t)){a,q,send->
            a.receive(id(),params("search_book",buildJsonObject {put("query","cup");put("bookId",99)}),send);assertFalse(q.receive().ok())
        }
    }
    @Test fun duplicateRequestExecutesOnce()=runBlocking {
        val started=CompletableDeferred<Unit>();val finish=CompletableDeferred<Unit>();var n=0
        val t=tool("search_book"){a->assertEquals(3,a.getValue("top_k").jsonPrimitive.int);n++;started.complete(Unit);finish.await();ToolResult.Success("cup")}
        withTurn(this,mapOf("search_book" to t)){a,q,send->val req=id()
            a.receive(req,params("search_book",query),send);started.await();a.receive(req,params("search_book",query),send)
            assertFalse(q.receive().ok());finish.complete(Unit);assertTrue(q.receive().ok());assertEquals(1,n)
        }
    }
    @Test fun revokeDuringLookupDiscardsResult()=runBlocking {
        val start=CompletableDeferred<Unit>();val finish=CompletableDeferred<Unit>();val owner=java.util.concurrent.atomic.AtomicBoolean(true)
        val t=tool("search_book"){start.complete(Unit);finish.await();ToolResult.Success("never release this passage")}
        withTurn(this,mapOf("search_book" to t),{check(owner.get())}){a,q,send->
            a.receive(id(),params("search_book",query),send);start.await();owner.set(false);finish.complete(Unit)
            val reply=q.receive();assertFalse(reply.ok());assertFalse(reply.toString().contains("never release"))
        }
    }
    @Test fun outputIsExplicitlyPartialWhenByteBounded()=runBlocking {
        val t=tool("read_book_section"){a->assertEquals(1000,a.getValue("max_chars").jsonPrimitive.int);ToolResult.Success("甲😀".repeat(1800))}
        withTurn(this,mapOf("read_book_section" to t)){a,q,send->
            a.receive(id(),params("read_book_section",buildJsonObject {put("from_chapter",1)}),send)
            val v=q.receive().value();val text=v.getValue("text").jsonPrimitive.content;assertTrue(v.getValue("partial").jsonPrimitive.boolean)
            assertTrue(text.toByteArray().size<=8192);assertFalse(Character.isHighSurrogate(text.last()))
        }
    }
    @Test fun cancelledRequestCannotSendLateEvidence()=runBlocking {
        val start=CompletableDeferred<Unit>();val cancelled=CompletableDeferred<Unit>();val gate=CompletableDeferred<Unit>()
        val t=tool("search_book"){start.complete(Unit);try{gate.await();ToolResult.Success("old content")}finally{cancelled.complete(Unit)}}
        withTurn(this,mapOf("search_book" to t)){a,q,send->
            val req=id();a.receive(req,params("search_book",query),send);start.await()
            a.cancel(buildJsonObject{put("sessionId",sid);put("turnId",tid);put("requestId",req)})
            cancelled.await();assertTrue(q.tryReceive().isFailure)
        }
    }

    @Test fun libraryScopeAllowsAllElevenToolsAndRecordsChartAndSingleOrgPreview() = runBlocking {
        val events = mutableListOf<com.mozhi.reader.ai.agent.AgentEvent>()
        val tools = mapOf(
            "find_books" to tool("find_books") { ToolResult.Success("""{"books":[{"book_id":11}]}""") },
            "create_chart" to tool("create_chart") { ToolResult.Success("图表「测试」已生成") },
            "propose_library_organization" to tool("propose_library_organization") { ToolResult.Success("MO_READ_LIBRARY_PLAN\n{}") }
        )
        val turn = AcpBookToolTurn(
            parent = this,
            sessionId = sid,
            turnId = tid,
            grantedTools = tools,
            scopeMode = AcpBookToolScope.LIBRARY,
            onToolEvent = { events += it },
            organizationFocusFilter = setOf(11L)
        ) {}
        val replies = Channel<JsonObject>(10)
        try {
            turn.receive(id(), params("find_books", buildJsonObject { put("query", "dune") })) { _, v -> replies.send(v) }
            assertTrue(replies.receive().ok())

            turn.receive(id(), params("create_chart", buildJsonObject {
                put("type", "bar")
                putJsonArray("labels") { add("c1") }
                putJsonArray("series") { addJsonObject { putJsonArray("values") { add(2) } } }
            })) { _, v -> replies.send(v) }
            val chartReply = replies.receive().value()
            assertTrue(chartReply.getValue("ok").jsonPrimitive.boolean)
            assertEquals("The app created the requested chart.", chartReply.getValue("text").jsonPrimitive.content)

            // Reject book outside organization focus filter.
            turn.receive(id(), params("propose_library_organization", buildJsonObject {
                putJsonArray("changes") { addJsonObject { put("book_id", 99); putJsonArray("add_tags") { add("tag") } } }
            })) { _, v -> replies.send(v) }
            assertEquals("out_of_scope", replies.receive().value()["code"]?.jsonPrimitive?.content)

            // Accept focused book once, then refuse second proposal in same turn.
            val orgArgs = buildJsonObject {
                putJsonArray("changes") { addJsonObject { put("book_id", 11); putJsonArray("add_tags") { add("tag") } } }
            }
            turn.receive(id(), params("propose_library_organization", orgArgs)) { _, v -> replies.send(v) }
            assertTrue(replies.receive().ok())
            turn.receive(id(), params("propose_library_organization", orgArgs)) { _, v -> replies.send(v) }
            assertEquals("limit", replies.receive().value()["code"]?.jsonPrimitive?.content)

            assertEquals(listOf("create_chart", "propose_library_organization"), turn.receiptsSnapshot().map { it.call.name })
            assertTrue(events.any { it is com.mozhi.reader.ai.agent.AgentEvent.ToolRun })
            assertTrue(events.any { it is com.mozhi.reader.ai.agent.AgentEvent.ToolFinished && it.succeeded })
        } finally {
            turn.close(); replies.close()
        }
    }
}
