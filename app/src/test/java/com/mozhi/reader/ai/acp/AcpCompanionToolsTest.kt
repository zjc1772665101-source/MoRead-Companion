package com.mozhi.reader.ai.acp
import com.mozhi.reader.ai.agent.*
import com.mozhi.reader.ai.client.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Test
import org.junit.Assert.*

class AcpCompanionToolsTest {
 private class Fake(val toolName:String):AgentTool{
    val actions=mutableListOf<JsonObject>()
    override val displayName=toolName
    override val spec=ToolSpec(toolName, "synthetic test",
        Json.parseToJsonElement("""{"type":"object","properties":{"prompt":{"type":"string"},"style":{"type":"string"}},"required":["prompt"],"additionalProperties":false}""").jsonObject)
    override suspend fun execute(arguments:JsonObject):ToolResult{
        actions+=arguments
        return ToolResult.Success("private-local-fixture-reference")
    }
 }
 private fun runner(tool:Fake, explicit:Boolean=false, allow:Boolean=true)=
     AcpCompanionTools(listOf(tool),if(explicit) AcpHostAction(tool) else null, {}, {_,_->allow}, {_,_,_->}, "native media created", "unavailable", {IllegalArgumentException("Rejected action")})
 private fun args(t:String) = """{"prompt":"$t"}"""
 private fun batch(vararg args:String):String =
     args.joinToString(prefix="""{"calls":[""",postfix="]}"){"""{"name":"generate_image","arguments":$it}"""}
 @Test fun oneExplicitActionCannotAuthorizeTwoDifferentCharges()=runBlocking{
    val tool=Fake("generate_image");val session=runner(tool,explicit=true)
    runCatching{session.advance(batch(args("one"),args("two")))}
    assertEquals("Reject whole duplicate charge proposal before first side effect",0,tool.actions.size)
 }
 @Test fun twoSameRequiredProposalsAreAtomicToo()=runBlocking{
    val tool=Fake("generate_image");val session=runner(tool,explicit=true)
    runCatching{session.advance(batch(args("one"),args("one")))}
    assertEquals("Detect duplicate before the first charge",0,tool.actions.size)
 }
 @Test fun singleExplicitImageCreatesExactlyOneLocalReceiptAndNoPathLeaks()=runBlocking{
    val tool=Fake("generate_image");val session=runner(tool,explicit=true)
    val next=session.advance(batch(args("one")));assertEquals(1,tool.actions.size)
    assertEquals("native media created",next.answer);assertNull(next.followup)
    assertEquals("private-local-fixture-reference",session.receipts.single().result)
 }
 @Test fun noSideEffectForRefusedAction()=runBlocking{
    val tool=Fake("generate_image");val session=runner(tool,allow=false)
    val next=session.advance(batch(args("one")))
    assertEquals(0,tool.actions.size);assertTrue(session.receipts.isEmpty())
    assertTrue(next.followup?.contains("private-local-fixture-reference")!=true)
 }
 @Test fun reorderingJsonMustNotChargeSameProposalTwiceInOneTurn()=runBlocking{
    val tool=Fake("generate_image");val session=runner(tool)
    session.advance(batch("""{"prompt":"one","style":"ink"}"""))
    runCatching{session.advance(batch("""{"style":"ink","prompt":"one"}"""))}
    assertEquals("Key order is not a different operation",1,tool.actions.size)
 }
 @Test fun bookReadDisclosureToolsEnforceSharedUtf8BudgetAndCallCap()=runBlocking{
    val executed = mutableListOf<String>()
    val searchTool = object : AgentTool {
        override val displayName = "search_book"
        override val spec = ToolSpec("search_book", "synthetic search",
            Json.parseToJsonElement("""{"type":"object","properties":{"query":{"type":"string"}},"required":["query"],"additionalProperties":false}""").jsonObject)
        override suspend fun execute(arguments: JsonObject): ToolResult {
            val q = arguments["query"]!!.jsonPrimitive.content
            executed += q
            return ToolResult.Success(if (q.startsWith("big")) "x".repeat(9_000) else "ok")
        }
    }
    val bigSession = AcpCompanionTools(listOf(searchTool), null, {}, { _, _ -> true }, { _, _, _ -> }, "media", "unavailable", { IllegalArgumentException("bad") })
    repeat(4) { i ->
        bigSession.advance("""{"calls":[{"name":"search_book","arguments":{"query":"big$i"}}]}""")
    }
    assertEquals("Three 8KB-capped reads exhaust the 24KB shared budget", listOf("big0", "big1", "big2"), executed)

    executed.clear()
    val countSession = AcpCompanionTools(listOf(searchTool), null, {}, { _, _ -> true }, { _, _, _ -> }, "media", "unavailable", { IllegalArgumentException("bad") })
    val firstBatch = (0..4).joinToString(prefix = """{"calls":[""", postfix = "]}") { """{"name":"search_book","arguments":{"query":"q$it"}}""" }
    val secondBatch = (5..9).joinToString(prefix = """{"calls":[""", postfix = "]}") { """{"name":"search_book","arguments":{"query":"q$it"}}""" }
    countSession.advance(firstBatch)
    val overflow = countSession.advance(secondBatch)
    assertTrue(overflow.followup!!.contains("read disclosure budget reached"))
    assertEquals("Hard cap at 8 executed book read calls", 8, executed.size)
 }
 @Test fun failedBookReadCallsStillCountTowardEightCallCap()=runBlocking{
    val executed = mutableListOf<String>()
    val failingSearch = object : AgentTool {
        override val displayName = "search_book"
        override val spec = ToolSpec("search_book", "synthetic search",
            Json.parseToJsonElement("""{"type":"object","properties":{"query":{"type":"string"}},"required":["query"],"additionalProperties":false}""").jsonObject)
        override suspend fun execute(arguments: JsonObject): ToolResult {
            executed += arguments["query"]!!.jsonPrimitive.content
            return ToolResult.Failure("TEMP", "boom")
        }
    }
    val session = AcpCompanionTools(listOf(failingSearch), null, {}, { _, _ -> true }, { _, _, _ -> }, "media", "unavailable", { IllegalArgumentException("bad") })
    val firstBatch = (0..4).joinToString(prefix = """{"calls":[""", postfix = "]}") { """{"name":"search_book","arguments":{"query":"f$it"}}""" }
    val secondBatch = (5..9).joinToString(prefix = """{"calls":[""", postfix = "]}") { """{"name":"search_book","arguments":{"query":"f$it"}}""" }
    session.advance(firstBatch)
    val overflow = session.advance(secondBatch)
    assertTrue(overflow.followup!!.contains("read disclosure budget reached"))
    assertEquals("Failed book read calls must not bypass the 8-call cap", 8, executed.size)
 }
}
