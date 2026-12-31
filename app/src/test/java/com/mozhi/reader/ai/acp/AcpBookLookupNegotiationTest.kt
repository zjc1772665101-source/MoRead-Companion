package com.mozhi.reader.ai.acp

import com.mozhi.reader.ai.acp.transport.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class AcpBookLookupNegotiationTest {
    private class Fake(override val supportsBookLookupV1:Boolean):AcpTransport {
        val sent=mutableListOf<String>();val rx=MutableSharedFlow<String>()
        override val events: Flow<AcpTransportEvent> = emptyFlow()
        override val isOpen=true; override val incomingFrames:Flow<String> = rx
        override suspend fun connect()=Unit
        override suspend fun close(code:Int,reason:String)=Unit
        override suspend fun send(text:String){
            val req=Json.parseToJsonElement(text).jsonObject;sent+=req.getValue("method").jsonPrimitive.content
            rx.emit(buildJsonObject{put("jsonrpc","2.0");put("id",req.getValue("id"))
                put("error",buildJsonObject{put("code",-32601);put("message","unsupported")})}.toString())
        }
    }
    @Test fun oldBridgeNeverReceivesPrivateRpc()=runBlocking {
        val f=Fake(false);val c=AcpClient(f,this,1000)
        try {assertFalse(c.prepareBookTools(setOf("search_book")));assertTrue(f.sent.isEmpty())}finally{c.close()}
    }
    @Test fun advertisedButBrokenBridgeIsNotSilentlyDowngraded()=runBlocking {
        val f=Fake(true);val c=AcpClient(f,this,1000)
        try {val result=runCatching { c.prepareBookTools(setOf("search_book")) }
            assertTrue(result.isFailure);assertEquals(listOf("_mozhi/book-tools/prepare"),f.sent)
        }finally{c.close()}
    }
}
