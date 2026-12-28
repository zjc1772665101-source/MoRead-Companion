package com.mozhi.reader.ai.client

import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AiTaskTest {
    @Test fun independentChoicesKeepNativeResponsesShapeAndOtherExtras() {
        val base = ChatOptions.fromExtraJson("""{"reasoning":"high","body":{"reasoning":{"effort":"high","summary":"auto"},"reasoning_effort":"medium","other":7}}""")
        val map = base.withEffort("low", ApiDialect.OPENAI_RESPONSES)
        assertEquals(ReasoningEffort.HIGH, base.reasoning)
        assertEquals(ReasoningEffort.LOW, map.reasoning)
        val body = map.extraBody!!
        assertFalse("reasoning_effort" in body)
        assertEquals("auto", body["reasoning"]!!.jsonObject["summary"]!!.jsonPrimitive.content)
        assertEquals("low", body["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertEquals(7, body["other"]!!.jsonPrimitive.int)
        val reset = base.withEffort("default", ApiDialect.OPENAI_RESPONSES)
        assertNull(reset.reasoning)
        assertFalse("effort" in reset.extraBody!!["reasoning"]!!.jsonObject)
        assertSame(base, base.withEffort(null, ApiDialect.OPENAI_RESPONSES))
    }

    @Test fun cannotSilentlyUpgradeExplicitOffToPaidReasoning() {
        val body = ChatOptions().withEffort("none", ApiDialect.OPENAI_RESPONSES).extraBody!!
        assertEquals("none", body["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        assertNull(removeRejectedResponsesParameter(body, """{"error":{"param":"reasoning.effort","code":"unsupported_value"}}"""))
    }
}
