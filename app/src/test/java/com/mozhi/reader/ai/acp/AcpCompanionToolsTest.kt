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
}
