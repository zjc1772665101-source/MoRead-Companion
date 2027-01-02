package com.mozhi.reader.core.library

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

/** 一条消息附件的清单项；path 是相对 filesDir 的路径，随消息 attachmentsJson 持久化。 */
@Serializable
data class MessageAttachment(
    /** image | text_file */
    val type: String,
    val path: String,
    val mime: String,
    /** 展示名（文本文件必有；图片可空）。 */
    val name: String? = null
) {
    companion object {
        const val TYPE_IMAGE = "image"
        const val TYPE_TEXT_FILE = "text_file"

        private val json = Json { ignoreUnknownKeys = true }

        fun encode(attachments: List<MessageAttachment>): String? =
            attachments.takeIf { it.isNotEmpty() }
                ?.let { json.encodeToString(ListSerializer(serializer()), it) }

        fun decode(raw: String?): List<MessageAttachment> =
            raw?.let {
                runCatching { json.decodeFromString(ListSerializer(serializer()), it) }.getOrNull()
            }.orEmpty()
    }
}

/**
 * 消息附件落盘：filesDir/attachments/<conversationId>/。图片压到长边 ≤1568、JPEG q85 控 token；
 * 文本文件原样保存（≤200KB）。DB 只存相对路径，删会话时 best-effort 清目录。
 */
@Singleton
class AttachmentStore @Inject constructor(
    @ApplicationContext private val context: Context
) {

    /** Before appendUserMessage succeeds, these are draft files, never historic message assets. */
    internal suspend fun discardPrepared(conversationId: Long, files: List<MessageAttachment>) =
        withContext(Dispatchers.IO) {
            val directory = conversationDir(conversationId).canonicalFile
            files.forEach { item -> runCatching {
                val file = resolve(item).canonicalFile
                if (file.parentFile == directory) file.delete()
            } }
        }

    internal fun unreadable(name: String, image: Boolean) = IllegalArgumentException(context.getString(
        if (image) com.mozhi.reader.R.string.chat_image_not_sent else com.mozhi.reader.R.string.chat_text_not_sent,
        name.take(100)))

    suspend fun saveImage(conversationId: Long, uri: Uri): MessageAttachment? =
        withContext(Dispatchers.IO) {
            try {
                val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                context.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
                val longEdge = maxOf(bounds.outWidth, bounds.outHeight)
                if (longEdge <= 0) return@withContext null
                var sample = 1
                while (longEdge / (sample * 2) >= MAX_LONG_EDGE_PX) sample *= 2
                val decoded = context.contentResolver.openInputStream(uri)?.use {
                    BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
                } ?: return@withContext null
                try {
                    val scaled = decoded.scaleToLongEdge(MAX_LONG_EDGE_PX)
                    try {
                        store(conversationId, "img", "jpg", MessageAttachment.TYPE_IMAGE, "image/jpeg", null) { out ->
                            check(scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_QUALITY, out))
                        }
                    } finally { if (scaled !== decoded) scaled.recycle() }
                } finally { decoded.recycle() }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
        }

    suspend fun saveTextFile(conversationId: Long, uri: Uri, displayName: String): MessageAttachment? =
        withContext(Dispatchers.IO) {
            try {
                context.contentResolver.openInputStream(uri)?.use { input ->
                    store(conversationId, "file", "txt", MessageAttachment.TYPE_TEXT_FILE, "text/plain", displayName) { out ->
                        val buffer = ByteArray(8192)
                        var remaining = MAX_TEXT_FILE_BYTES
                        while (true) {
                            val n = input.read(buffer, 0, minOf(buffer.size, remaining + 1))
                            if (n < 0) break
                            require(n in 1..remaining)
                            out.write(buffer, 0, n)
                            remaining -= n
                        }
                    }
                }
            } catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (_: Exception) { null }
        }

    private fun store(conversationId: Long, prefix: String, ext: String, type: String, mime: String,
        name: String?, write: (java.io.OutputStream) -> Unit): MessageAttachment {
        val file = File.createTempFile("${prefix}_", ".$ext", conversationDir(conversationId).apply { mkdirs() })
        var ready = false
        try {
            file.outputStream().use(write)
            val result = MessageAttachment(type, file.toRelativeString(context.filesDir), mime,
                name?.ifBlank { file.name })
            ready = true
            return result
        } finally { if (!ready) file.delete() }
    }

    suspend fun loadImageBase64(attachment: MessageAttachment): String? =
        withContext(Dispatchers.IO) {
            runCatching {
                Base64.encodeToString(resolve(attachment).readBytes(), Base64.NO_WRAP)
            }.getOrNull()
        }

    suspend fun loadTextContent(attachment: MessageAttachment): String? =
        withContext(Dispatchers.IO) {
            runCatching { resolve(attachment).readText() }.getOrNull()
        }

    /** Read only a user-selected file belonging to this conversation, never an arbitrary path restored from metadata. */
    internal suspend fun acpParts(conversationId: Long, metadata: String): List<com.mozhi.reader.ai.client.ChatPart> =
        withContext(Dispatchers.IO) {
            val directory = conversationDir(conversationId).canonicalFile
            val items = MessageAttachment.decode(metadata)
            require(items.size in 1..8) { context.getString(com.mozhi.reader.R.string.acp_task_attachment) }
            items.map { item ->
                val file = resolve(item).canonicalFile
                require(file.parentFile == directory && file.isFile) { context.getString(com.mozhi.reader.R.string.acp_task_attachment) }
                when (item.type) {
                    MessageAttachment.TYPE_TEXT_FILE -> {
                        require(file.length() <= MAX_TEXT_FILE_BYTES) { context.getString(com.mozhi.reader.R.string.acp_task_attachment) }
                        com.mozhi.reader.ai.client.ChatPart.Text(file.readText())
                    }
                    MessageAttachment.TYPE_IMAGE -> {
                        require(file.length() in 1..(4L * 1024 * 1024) && item.mime == "image/jpeg") { context.getString(com.mozhi.reader.R.string.acp_task_attachment) }
                        com.mozhi.reader.ai.client.ChatPart.Image(Base64.encodeToString(file.readBytes(), Base64.NO_WRAP), item.mime)
                    }
                    else -> throw IllegalArgumentException(context.getString(com.mozhi.reader.R.string.acp_task_attachment))
                }
            }
        }

    fun resolve(attachment: MessageAttachment): File = File(context.filesDir, attachment.path)

    suspend fun deleteFor(conversationId: Long) {
        withContext(Dispatchers.IO) {
            runCatching { conversationDir(conversationId).deleteRecursively() }
            com.mozhi.reader.ai.acp.AcpActionReceipts.clear(context,conversationId)
        }
    }

    private fun conversationDir(conversationId: Long): File =
        File(File(context.filesDir, ROOT_DIR), conversationId.toString())

    private fun Bitmap.scaleToLongEdge(maxEdge: Int): Bitmap {
        val longEdge = maxOf(width, height)
        if (longEdge <= maxEdge) return this
        val ratio = maxEdge.toFloat() / longEdge
        return Bitmap.createScaledBitmap(
            this,
            (width * ratio).toInt().coerceAtLeast(1),
            (height * ratio).toInt().coerceAtLeast(1),
            true
        )
    }

    private companion object {
        const val ROOT_DIR = "attachments"
        const val MAX_LONG_EDGE_PX = 1568
        const val JPEG_QUALITY = 85
        const val MAX_TEXT_FILE_BYTES = 200 * 1024
    }
}
