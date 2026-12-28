package com.mozhi.reader.ai.client

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.mozhi.reader.ai.knowledge.MapRun
import java.math.BigDecimal
import java.time.LocalDate
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UsageLedgerTest {
    @Test fun cumulativeStreamsAndPlainRequestsAreCountedOnceAndPricedSeparately() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val ledger = UsageLedger.get(context)
        val model = UsageModel(37L, "fixture")
        val client = object : ChatApiClient {
            override fun chatStream(messages: List<ChatMessage>, tools: List<ToolSpec>, options: ChatOptions) =
                flowOf(ChatDelta.Usage(100,1,101), ChatDelta.Usage(100,40,140,25,60), ChatDelta.Usage(100,40,140,25,60))
            override suspend fun chat(messages: List<ChatMessage>, options: ChatOptions): String {
                reportPlainUsage("""{"usage":{"input_tokens":50,"output_tokens":20,"output_tokens_details":{"reasoning_tokens":8}}}""",
                    ApiDialect.OPENAI_RESPONSES)
                return "ok"
            }
            override suspend fun embed(texts: List<String>) = emptyList<FloatArray>()
        }
        val stream = MeteredClient(client,context,model,AiTask.CHAT)
        val plain = MeteredClient(client,context,model,AiTask.MAP)
        stream.chatStream(emptyList()).toList()
        plain.chat(emptyList())
        ledger.record(model,AiTask.MAP,ChatUsageAccumulator())
        ledger.record(model,AiTask.MAP,ChatUsageAccumulator(),LocalDate.now().minusDays(2))
        val price = ModelPrice("USD",BigDecimal("2"),BigDecimal("5"),BigDecimal("0.5"))
        ledger.setPrice(model,price)
        val report = ledger.observe(LocalDate.now()).first()
        assertEquals(price,report.prices[model])
        val chat = report.rows.single { it.task == AiTask.CHAT }.count
        assertEquals(140L,chat.total)
        assertEquals(25L,chat.reasoning)
        assertEquals(60L,chat.cached)
        assertEquals(0,price.estimate(chat)!!.compareTo(BigDecimal("0.00031")))
        val map = report.rows.single { it.task == AiTask.MAP }.count
        assertEquals(70L,map.total)
        assertEquals(8L,map.reasoning)
        assertEquals(1L,map.missing)
        assertEquals(2L,map.calls)
        assertEquals(0,price.estimate(map)!!.compareTo(BigDecimal("0.0002")))
        ledger.setPrice(model,null)
        assertNull(ledger.observe(LocalDate.now()).first().prices[model])
    }

    @Test fun mapUsageRestoresAfterBackoffAndMarksUnknown() {
        val run = MapRun()
        repeat(6) {
            val usage = ChatUsageAccumulator()
            usage.accept(ChatDelta.Usage(50, 10, 60, 5))
            run.record(usage,true)
        }
        assertEquals(3,run.parallelism)
        run.retry(true)
        run.record(ChatUsageAccumulator(), false)
        val saved = MapRun(run.data(6,10,2000))
        assertEquals(1,saved.parallelism)
        val data = saved.data(6,10,2000)
        assertEquals(300L,data.getLong("input",-1))
        assertEquals(60L,data.getLong("output",-1))
        assertEquals(30L,data.getLong("thought",-1))
        assertTrue(data.getBoolean("missing",false))
    }
}
