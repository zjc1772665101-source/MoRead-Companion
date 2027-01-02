package com.mozhi.reader.ai.acp
import com.mozhi.reader.ai.agent.*
import com.mozhi.reader.ai.client.ToolSpec
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

class AcpActionReceiptsTest {
 @get:Rule val temp=TemporaryFolder()
 private fun journal(dir:File,turn:String="tap-1")=AcpActionReceipts(dir,101,turn,"indeterminate")
 private val a=buildJsonObject {put("prompt","synthetic-secret-A");put("style","ink")}
 private val b=buildJsonObject {put("prompt","different words for same scene");put("style","ink")}
 private fun tool(f:suspend ()->ToolResult)=object:AgentTool {
   override val spec=ToolSpec("generate_image","fixture",JsonObject(emptyMap()))
   override val displayName="test media";override suspend fun execute(arguments:JsonObject):ToolResult=f()
 }
 @Test fun sameTapRestartAndRephrasedInputYieldsOldReceiptWithoutRepaying()= runBlocking{
  val dir=temp.newFolder("restored");var n=0;val t=tool {n++;ToolResult.Success("local-media-"+n)}
  val initial=journal(dir);val id=initial.id("generate_image",a,true)
  assertEquals("local-media-1",initial.execute(t,a,true).content)
  val restored=journal(dir);assertEquals(id,restored.id("generate_image",b,true))
  assertEquals("local-media-1",restored.execute(t,b,true).content);assertEquals(1,n)
  assertEquals("local-media-2",journal(dir,"tap-2").execute(t,b,true).content);assertEquals(2,n)
  assertFalse(dir.walk().filter(File::isFile).any {it.readText().contains("synthetic-secret-A")})
 }
 @Test fun processDeathWithUnknownResultIsNotSilentlyRebilled()= runBlocking{
  val dir=temp.newFolder("ambiguous");var calls=0
  try {journal(dir).execute(tool {calls++;throw java.io.IOException("provider result not delivered")},a,true);fail("Expected IO failure")} catch(_:java.io.IOException){}
  try {journal(dir).execute(tool {calls++;ToolResult.Success("would-be-new-charge")},b,true);fail("Ambiguous receipt must fail closed")}
  catch(e:IllegalStateException){assertEquals("indeterminate",e.message)}
  assertEquals(1,calls)
 }
 @Test fun activeRequestHasExclusiveReservationAcrossInstances()= runBlocking{
  val dir=temp.newFolder("pending");val counted=AtomicInteger();val entered=CompletableDeferred<Unit>();val proceed=CompletableDeferred<Unit>()
  val t=tool {counted.incrementAndGet();entered.complete(Unit);proceed.await();ToolResult.Success("media")}
  val first=async {journal(dir).execute(t,a,true)};withTimeout(2000){entered.await()}
  try{withTimeout(2000){journal(dir).execute(t,b,true)};fail("Expected pending failure")}catch(e:IllegalStateException){assertEquals("indeterminate",e.message)}
  proceed.complete(Unit);assertEquals("media",first.await().content);assertEquals(1,counted.get())
 }
 @Test fun separatelyApprovedArgumentsUseStructuralNotStringOrder()=runBlocking{
  val dir=temp.newFolder("separate");var n=0;val t=tool {n++;ToolResult.Success("media-"+n)}
  val rev=buildJsonObject {put("style","ink");put("prompt","synthetic-secret-A")}
  journal(dir).execute(t,a,false);journal(dir).execute(t,rev,false);assertEquals(1,n)
  journal(dir).execute(t,b,false);assertEquals(2,n)
 }
}
