package com.mozhi.reader.core.acp

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class AcpCachedToolCall(
    val toolCallId: String,
    val title: String = "",
    val name: String? = null,
    val kind: String? = null,
    val status: String = "UNKNOWN",
    val rawStatus: String? = null,
    val rawInputSummary: String? = null,
    val contentSummary: String? = null
)

@Serializable
data class AcpCachedPlanEntry(
    val content: String,
    val status: String = "",
    val priority: String? = null
)

@Serializable
data class AcpCachedMessage(
    val id: String,
    val role: String,
    val text: String = "",
    val thought: String = "",
    val toolCalls: List<AcpCachedToolCall> = emptyList(),
    val planEntries: List<AcpCachedPlanEntry> = emptyList(),
    val stopReason: String? = null,
    val isInterrupted: Boolean = false,
    val createdAt: Long = 0L
)

@Serializable
data class AcpCachedTranscript(
    val connectionId: String,
    val profileId: String,
    val remoteSessionId: String,
    val title: String = "",
    val updatedAt: Long = 0L,
    val messages: List<AcpCachedMessage> = emptyList()
)

@Serializable
private data class AcpDraftMap(
    val entries: Map<String, AcpDraftEntry> = emptyMap()
)

@Serializable
private data class AcpDraftEntry(
    val key: String,
    val connectionId: String = "",
    val profileId: String = "",
    val text: String,
    val updatedAt: Long
)

/**
 * Free-chat-only offline transcript and draft cache stored outside Room v35.
 * Never stores credentials, bearer tokens, raw tool payloads, or reader/library sessions.
 */
@Singleton
class AcpTranscriptStore private constructor(
    private val baseDir: File?
) {
    @Inject
    constructor(@ApplicationContext context: Context) : this(File(context.noBackupFilesDir, "acp"))

    companion object {
        const val MAX_MESSAGES_PER_SESSION = 200
        const val MAX_TRANSCRIPT_BYTES = 512 * 1024
        const val MAX_SESSIONS = 50
        const val MAX_DRAFTS = 30
        const val MAX_DRAFT_CHARS = 8_000

        internal fun forDir(dir: File?): AcpTranscriptStore = AcpTranscriptStore(dir)
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val lock = Mutex()
    private val transcriptsDir: File? get() = baseDir?.let { File(it, "transcripts") }
    private val draftsFile: File? get() = baseDir?.let { File(it, "drafts.json") }

    private fun hashKey(connectionId: String, profileId: String, sessionId: String): String {
        val raw = "${connectionId.length}:$connectionId|${profileId.length}:$profileId|${sessionId.length}:$sessionId"
        return MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
    }

    private fun sessionFile(connectionId: String, profileId: String, sessionId: String): File? =
        transcriptsDir?.let { File(it, "${hashKey(connectionId, profileId, sessionId)}.json") }

    private fun sanitizeCachedMessage(message: AcpCachedMessage): AcpCachedMessage =
        sanitizeAcpCachedMessage(message)

    private fun sanitizeCachedTranscript(transcript: AcpCachedTranscript): AcpCachedTranscript = transcript.copy(
        title = sanitizeAcpSecretText(transcript.title),
        messages = transcript.messages.map(::sanitizeCachedMessage)
    )

    private fun writeAtomically(target: File, content: String) {
        val parent = target.parentFile ?: return
        check(parent.mkdirs() || parent.isDirectory)
        val tmp = File(parent, "${target.name}.tmp")
        tmp.outputStream().bufferedWriter(Charsets.UTF_8).use { it.write(content) }
        try {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
        }
    }

    private fun readTranscriptLocked(file: File): AcpCachedTranscript? {
        if (!file.isFile) return null
        return runCatching { json.decodeFromString(AcpCachedTranscript.serializer(), file.readText(Charsets.UTF_8)) }
            .getOrNull()
            ?.let(::sanitizeCachedTranscript)
    }

    suspend fun saveTranscript(
        connectionId: String,
        profileId: String,
        remoteSessionId: String,
        title: String,
        messages: List<AcpCachedMessage>,
        updatedAt: Long = System.currentTimeMillis()
    ) = withContext(Dispatchers.IO) {
        val file = sessionFile(connectionId, profileId, remoteSessionId) ?: return@withContext
        if (connectionId.isBlank() || profileId.isBlank() || remoteSessionId.isBlank()) return@withContext
        lock.withLock {
            val safeTitle = sanitizeAcpSecretText(title)
            var trimmed = messages.takeLast(MAX_MESSAGES_PER_SESSION).map(::sanitizeCachedMessage)
            var payload = AcpCachedTranscript(connectionId, profileId, remoteSessionId, safeTitle, updatedAt, trimmed)
            var encoded = json.encodeToString(AcpCachedTranscript.serializer(), payload)
            while (trimmed.isNotEmpty() && encoded.toByteArray(Charsets.UTF_8).size > MAX_TRANSCRIPT_BYTES) {
                trimmed = if (trimmed.size > 1) {
                    val drop = (trimmed.size / 4).coerceAtLeast(1)
                    trimmed.drop(drop)
                } else {
                    val single = trimmed.single()
                    val clipped = single.copy(
                        text = single.text.takeLast((single.text.length / 2).coerceAtLeast(0)),
                        thought = ""
                    )
                    if (clipped.text == single.text && single.thought.isEmpty()) emptyList() else listOf(clipped)
                }
                payload = payload.copy(messages = trimmed)
                encoded = json.encodeToString(AcpCachedTranscript.serializer(), payload)
            }
            if (payload.messages.isEmpty() && payload.title.isBlank()) {
                file.delete()
                return@withLock
            }
            writeAtomically(file, encoded)
            pruneLocked()
        }
    }

    private fun pruneLocked() {
        val dir = transcriptsDir ?: return
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return
        if (files.size <= MAX_SESSIONS) return
        val ranked = files.map { file ->
            file to (readTranscriptLocked(file)?.updatedAt ?: file.lastModified())
        }.sortedByDescending { it.second }
        ranked.drop(MAX_SESSIONS).forEach { (oldFile, _) -> oldFile.delete() }
    }

    suspend fun loadTranscript(
        connectionId: String,
        profileId: String,
        remoteSessionId: String
    ): AcpCachedTranscript? = withContext(Dispatchers.IO) {
        val file = sessionFile(connectionId, profileId, remoteSessionId) ?: return@withContext null
        lock.withLock {
            readTranscriptLocked(file)?.takeIf {
                it.connectionId == connectionId && it.profileId == profileId && it.remoteSessionId == remoteSessionId
            }
        }
    }

    suspend fun cachedSessionIds(connectionId: String, profileId: String): Set<String> = withContext(Dispatchers.IO) {
        val dir = transcriptsDir ?: return@withContext emptySet()
        lock.withLock {
            val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return@withLock emptySet()
            files.mapNotNullTo(linkedSetOf()) { file ->
                readTranscriptLocked(file)
                    ?.takeIf { it.connectionId == connectionId && it.profileId == profileId }
                    ?.remoteSessionId
            }
        }
    }

    suspend fun deleteSession(connectionId: String, profileId: String, remoteSessionId: String) = withContext(Dispatchers.IO) {
        val file = sessionFile(connectionId, profileId, remoteSessionId) ?: return@withContext
        lock.withLock { file.delete() }
    }

    suspend fun deleteByProfile(profileId: String) = withContext(Dispatchers.IO) {
        if (baseDir == null) return@withContext
        lock.withLock {
            deleteMatchingLocked { it.profileId == profileId }
            val drafts = readDraftsLocked()
            val filtered = drafts.entries.filterValues { it.profileId != profileId }
            if (filtered.size != drafts.entries.size) writeDraftsLocked(AcpDraftMap(filtered))
        }
    }

    suspend fun deleteByConnection(connectionId: String) = withContext(Dispatchers.IO) {
        if (baseDir == null) return@withContext
        lock.withLock {
            deleteMatchingLocked { it.connectionId == connectionId }
            val drafts = readDraftsLocked()
            val filtered = drafts.entries.filterValues { it.connectionId != connectionId }
            if (filtered.size != drafts.entries.size) writeDraftsLocked(AcpDraftMap(filtered))
        }
    }

    private fun deleteMatchingLocked(predicate: (AcpCachedTranscript) -> Boolean) {
        val dir = transcriptsDir ?: return
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: return
        files.forEach { file ->
            val cached = readTranscriptLocked(file)
            if (cached == null || predicate(cached)) file.delete()
        }
    }

    private fun readDraftsLocked(): AcpDraftMap {
        val file = draftsFile ?: return AcpDraftMap()
        if (!file.isFile) return AcpDraftMap()
        return runCatching { json.decodeFromString(AcpDraftMap.serializer(), file.readText(Charsets.UTF_8)) }
            .getOrDefault(AcpDraftMap())
    }

    private fun writeDraftsLocked(map: AcpDraftMap) {
        val file = draftsFile ?: return
        writeAtomically(file, json.encodeToString(AcpDraftMap.serializer(), map))
    }

    suspend fun loadAllDrafts(): Map<String, String> = withContext(Dispatchers.IO) {
        if (baseDir == null) return@withContext emptyMap()
        lock.withLock { readDraftsLocked().entries.mapValues { it.value.text } }
    }

    suspend fun saveDraft(key: String, text: String, connectionId: String = "", profileId: String = "") = withContext(Dispatchers.IO) {
        if (baseDir == null || key.isBlank()) return@withContext
        lock.withLock {
            val current = readDraftsLocked().entries.toMutableMap()
            if (text.isEmpty()) {
                if (current.remove(key) != null) writeDraftsLocked(AcpDraftMap(current))
                return@withLock
            }
            val resolvedProfile = profileId.ifBlank { key.substringBefore(':', "") }
            current[key] = AcpDraftEntry(
                key = key,
                connectionId = connectionId,
                profileId = resolvedProfile,
                text = text.take(MAX_DRAFT_CHARS),
                updatedAt = System.currentTimeMillis()
            )
            val pruned = current.entries.sortedByDescending { it.value.updatedAt }.take(MAX_DRAFTS)
                .associate { it.key to it.value }
            writeDraftsLocked(AcpDraftMap(pruned))
        }
    }
}

private val acpPrivateKeyRegex = Regex(
    "-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----[\\s\\S]*?-----END [A-Z0-9 ]*PRIVATE KEY-----"
)
private val acpAuthSchemeRegex = Regex(
    "(?i)\\b(Authorization\\s*:\\s*)(Bearer|Basic)\\s+([^\\r\\n\\s,;}\\]\"']+)"
)
private val acpBearerRegex = Regex(
    "(?i)\\b(Bearer)\\s+(?!\\[REDACTED\\])([^\\r\\n\\s,;}\\]\"']+)"
)
private val acpUrlUserInfoRegex = Regex("(://)([^/\\s:@]+:[^/\\s@]+)(@)")
private val acpUrlQuerySecretRegex = Regex(
    "(?i)([?&#](?:token|access_token|refresh_token|id_token|api_?key|client_?secret|secret|password|passwd|auth|signature|sig)=)([^&#\\r\\n\\s]+)"
)
private val acpJsonSecretKvRegex = Regex(
    "(?i)(\"(?:token|access_?token|refresh_?token|id_?token|api_?key|client_?secret|secret|password|passwd|authorization|cookie|set-cookie|private_?key|credential|x-api-key)\"\\s*:\\s*)\"(?:\\\\.|[^\"\\\\])*\""
)
private val acpSecretKvRegex = Regex(
    "(?i)\\b((?:token|access_?token|refresh_?token|id_?token|api_?key|client_?secret|secret|password|passwd|authorization|cookie|set-cookie|private_?key|credential|x-api-key)\"?\\s*[:=]\\s*)(?!\\[REDACTED\\]|\"\\[REDACTED\\]\")(?:\"(?:\\\\.|[^\"\\\\])*\"|'(?:\\\\.|[^'\\\\])*'|[^\\r\\n\\s,;}\\]]+)"
)
private val acpTokenPrefixRegex = Regex(
    "\\b(?:sk-[A-Za-z0-9_\\-]{12,}|AIza[0-9A-Za-z_\\-]{20,}|gh[pousr]_[A-Za-z0-9]{16,}|github_pat_[A-Za-z0-9_]{20,}|xox[baprs]-[A-Za-z0-9\\-]{10,}|ya29\\.[A-Za-z0-9_\\-]{16,}|AKIA[0-9A-Z]{16}|eyJ[A-Za-z0-9_\\-]{10,}\\.[A-Za-z0-9_\\-]{10,}\\.[A-Za-z0-9_\\-]{10,})\\b"
)

private val acpAllowedRoles = setOf("user", "assistant", "system")
private val acpAllowedToolKinds = setOf("read", "edit", "delete", "move", "search", "execute", "think", "fetch", "switch_mode", "other")
private val acpAllowedToolStatusNames = setOf("PENDING", "IN_PROGRESS", "COMPLETED", "FAILED", "CANCELLED", "UNKNOWN")
private val acpAllowedLowerStatuses = setOf("pending", "in_progress", "completed", "failed", "cancelled")
private val acpAllowedPlanPriorities = setOf("low", "medium", "high")
private val acpAllowedStopReasons = setOf("end_turn", "max_tokens", "max_turn_requests", "refusal", "cancelled")

internal fun normalizeAcpMessageRole(role: String): String =
    role.trim().lowercase().takeIf { it in acpAllowedRoles } ?: "assistant"

internal fun normalizeAcpToolKind(kind: String?): String? {
    val clean = kind?.trim()?.lowercase()?.takeIf(String::isNotEmpty) ?: return null
    return if (clean in acpAllowedToolKinds) clean else "other"
}

internal fun normalizeAcpToolStatusName(status: String): String =
    status.trim().uppercase().takeIf { it in acpAllowedToolStatusNames } ?: "UNKNOWN"

internal fun normalizeAcpToolRawStatus(rawStatus: String?): String? {
    val clean = rawStatus?.trim()?.lowercase()?.takeIf(String::isNotEmpty) ?: return null
    return clean.takeIf { it in acpAllowedLowerStatuses }
}

internal fun normalizeAcpPlanStatus(status: String): String {
    val clean = status.trim().lowercase()
    if (clean.isEmpty()) return ""
    return if (clean in acpAllowedLowerStatuses) clean else "pending"
}

internal fun normalizeAcpPlanPriority(priority: String?): String? {
    val clean = priority?.trim()?.lowercase()?.takeIf(String::isNotEmpty) ?: return null
    return clean.takeIf { it in acpAllowedPlanPriorities }
}

internal fun normalizeAcpStopReason(reason: String?): String? {
    val clean = reason?.trim()?.lowercase()?.takeIf(String::isNotEmpty) ?: return null
    return if (clean in acpAllowedStopReasons) clean else "other"
}

internal fun sanitizeAcpCachedMessage(message: AcpCachedMessage): AcpCachedMessage = message.copy(
    role = normalizeAcpMessageRole(message.role),
    text = sanitizeAcpSecretText(message.text),
    thought = sanitizeAcpSecretText(message.thought),
    toolCalls = message.toolCalls.map { tool ->
        tool.copy(
            title = sanitizeAcpSecretText(tool.title),
            name = tool.name?.let(::sanitizeAcpSecretText),
            kind = normalizeAcpToolKind(tool.kind),
            status = normalizeAcpToolStatusName(tool.status),
            rawStatus = normalizeAcpToolRawStatus(tool.rawStatus),
            rawInputSummary = null,
            contentSummary = null
        )
    },
    planEntries = message.planEntries.map { entry ->
        entry.copy(
            content = sanitizeAcpSecretText(entry.content),
            status = normalizeAcpPlanStatus(entry.status),
            priority = normalizeAcpPlanPriority(entry.priority)
        )
    },
    stopReason = normalizeAcpStopReason(message.stopReason)
)

internal fun sanitizeAcpSecretText(text: String): String {
    if (text.isEmpty()) return text
    return text
        .replace(acpPrivateKeyRegex, "[REDACTED PRIVATE KEY]")
        .replace(acpAuthSchemeRegex) { "${it.groupValues[1]}${it.groupValues[2]} [REDACTED]" }
        .replace(acpBearerRegex) { "${it.groupValues[1]} [REDACTED]" }
        .replace(acpUrlUserInfoRegex) { "${it.groupValues[1]}[REDACTED]${it.groupValues[3]}" }
        .replace(acpUrlQuerySecretRegex) { "${it.groupValues[1]}[REDACTED]" }
        .replace(acpJsonSecretKvRegex) { "${it.groupValues[1]}\"[REDACTED]\"" }
        .replace(acpSecretKvRegex) { "${it.groupValues[1]}[REDACTED]" }
        .replace(acpTokenPrefixRegex, "[REDACTED]")
}
