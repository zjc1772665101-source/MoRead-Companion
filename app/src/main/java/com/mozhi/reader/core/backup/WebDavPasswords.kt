package com.mozhi.reader.core.backup

import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest

/** Bind a DAV password to the account and service root, not to the editable backup subfolder. */
internal fun BackupSettings.passwordAlias(): String? {
    val url = webDavUrl.trim().toHttpUrlOrNull()?.takeIf { it.isHttps } ?: return null
    val user = username.trim().takeIf(String::isNotEmpty) ?: return null
    val base = url.newBuilder().fragment(null).apply {
        if (url.pathSegments.lastOrNull() != "") addPathSegment("")
    }.build()
    val digest = MessageDigest.getInstance("SHA-256").digest(("$base\u0000$user").toByteArray(Charsets.UTF_8))
    return "webdav-account-" + digest.joinToString("") { "%02x".format(it) }
}

/** Before changing settings, claim the old unscoped secret for the *previous* account only. */
internal class WebDavPasswords(
    private val read: (String) -> String?,
    private val write: (String, String) -> Unit,
    private val remove: (String) -> Unit,
    private val migrate: (String, String) -> String?,
    private val mayClaimLegacy: () -> Boolean
) {
    private fun bindLegacy(settings: BackupSettings) {
        if (read(LEGACY) == null) return
        val alias = settings.passwordAlias()
        if (alias != null && mayClaimLegacy()) migrate(LEGACY, alias) else remove(LEGACY)
    }

    fun password(settings: BackupSettings): String? {
        bindLegacy(settings)
        return settings.passwordAlias()?.let(read)?.takeIf(String::isNotBlank)
    }

    fun save(previous: BackupSettings, next: BackupSettings, password: String?) {
        val alias = next.passwordAlias()
        require(password.isNullOrBlank() || alias != null) { "保存密码前，请先填写 HTTPS WebDAV 地址和用户名" }
        bindLegacy(previous)
        if (alias != null && !password.isNullOrBlank()) write(alias, password)
    }

    fun clear(settings: BackupSettings) {
        bindLegacy(settings)
        settings.passwordAlias()?.let(remove)
    }

    private companion object { const val LEGACY = "webdav-password" }
}
