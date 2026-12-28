package com.mozhi.reader.core.library

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class AnnotationMedia(
    val audioPath: String? = null,
    val illustrationId: Long? = null,
    // Optional metadata on discussion replies. Older versions still decode the media fields,
    // and old replies remain visible locally without becoming unverified model context.
    val replyScopeChapter: Int? = null,
    val replyScopeOffset: Int? = null
) {
    val isEmpty: Boolean get() = audioPath.isNullOrBlank() && illustrationId == null

    /** 带语音时，文字收进语音条里，不再另起一段重复显示。 */
    val hasVoice: Boolean get() = !audioPath.isNullOrBlank()

    fun encode(): String = if (isEmpty && replyScopeChapter == null && replyScopeOffset == null) "{}"
        else codec.encodeToString(serializer(), this)

    companion object {
        private val codec = Json { ignoreUnknownKeys = true }

        fun decode(raw: String?): AnnotationMedia = raw
            ?.takeIf(String::isNotBlank)
            ?.let { runCatching { codec.decodeFromString(serializer(), it) }.getOrNull() }
            ?: AnnotationMedia()
    }
}
