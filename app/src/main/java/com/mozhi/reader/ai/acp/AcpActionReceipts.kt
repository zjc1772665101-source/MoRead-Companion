package com.mozhi.reader.ai.acp

import android.content.Context
import com.mozhi.reader.ai.agent.AgentTool
import com.mozhi.reader.ai.agent.ToolResult
import java.io.File
import java.security.MessageDigest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*

/** Idempotency only for irreversible book writes/media. No prompts, arguments, tokens or book text
 * are stored in the key or the value. The result is an ordinary local media reference or a short
 * app-produced write acknowledgement. App backups never copy this device-private journal. */
internal class AcpActionReceipts(private val root: File, private val conversation: Long, private val turn: String,
    private val interrupted: String) {
    constructor(context:Context,conversation:Long,turn:String,interrupted:String):
        this(File(context.noBackupFilesDir,"acp-action-receipts"),conversation,turn,interrupted)
    private fun digest(s:String) = MessageDigest.getInstance("SHA-256").digest(s.toByteArray())
        .joinToString("") { "%02x".format(it) }
    private val directory get() = File(root,digest("conversation:$conversation"))
    private fun canonical(a: JsonElement): JsonElement = when(a) {
        is JsonObject -> JsonObject(a.toSortedMap().mapValues { canonical(it.value) })
        is JsonArray -> JsonArray(a.map(::canonical))
        else -> a
    }
    fun id(name:String,args:JsonObject,once:Boolean) =
        digest(turn + "|" + name + if (once) "|explicit" else "|" + canonical(args))

    suspend fun execute(tool:AgentTool,args:JsonObject,once:Boolean = false): ToolResult {
        if (tool.spec.name !in writes) return tool.execute(args)
        val marker = File(directory,id(tool.spec.name,args,once))
        val existing = withContext(Dispatchers.IO) {
            if (!directory.isDirectory && !directory.mkdirs() && !directory.isDirectory)
                throw IllegalStateException(interrupted)
            if (marker.createNewFile()) null else {
                val bytes = runCatching { if (marker.length() in 1..65_536) marker.readBytes() else null }.getOrNull()
                val result = bytes?.takeIf { it.size in 1..65_536 }?.toString(Charsets.UTF_8)
                if (result == null) throw IllegalStateException(interrupted)
                ToolResult.Success(result)
            }
        }
        if (existing != null) return existing
        val output = tool.execute(args)
        if (output is ToolResult.Success) {
            // A sudden cancellation after the provider accepted a paid request must never repeat it.
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                val bytes = output.content.toByteArray()
                if (bytes.size !in 1..65_536) throw IllegalStateException(interrupted)
                val tmp = File.createTempFile("receipt-",".tmp",directory)
                try {
                    java.io.FileOutputStream(tmp).use { it.write(bytes); it.fd.sync() }
                    java.nio.file.Files.move(tmp.toPath(),marker.toPath(),java.nio.file.StandardCopyOption.ATOMIC_MOVE,
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING)
                } finally { tmp.delete() }
            }
        }
        if (output is ToolResult.Failure && output.code == "PREVIOUS_SCOPE_AHEAD" && tool.spec.name == "save_plot_summary")
            withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) { marker.delete() }
        // Keep an ambiguous reservation on failure (the remote service might have accepted it).
        // A deliberate new message has a separate user-intent ID and can explicitly start afresh.
        return output
    }
    companion object {
        val writes = setOf("generate_image","synthesize_speech","add_annotation","write_note","save_plot_summary")
        fun clear(context:Context,conversation:Long) {
            val store=AcpActionReceipts(context,conversation,"","")
            store.directory.listFiles()?.forEach { if (it.isFile) it.delete() }
            store.directory.delete()
        }
    }
}
