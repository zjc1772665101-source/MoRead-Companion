package com.mozhi.reader.core.acp

import kotlinx.serialization.Serializable
import java.net.URI

/** Metadata only; never contains text, endpoints, or endpoint credentials. */
@Serializable
data class AcpBookLookupGrant(
    val profileId: String, val connectionId: String,
    val profileRevision: Long, val connectionRevision: Long
)

internal fun AcpPersistedState.lookupRoute(book: Long): AcpBookLookupGrant? {
    if (book <= 0) return null
    val id = bookCompanionProfiles[book] ?: return null
    val profile = profiles.singleOrNull { it.id == id } ?: return null
    val connection = connections.singleOrNull { it.id == profile.connectionId } ?: return null
    if (connection.mode != AcpEndpointMode.BRIDGE) return null
    // A grant may convey more content than the initial prompt. Cleartext only on loopback.
    val uri = runCatching { URI(connection.endpointUrl) }.getOrNull() ?: return null
    if (uri.scheme?.lowercase() !in setOf("wss","https") &&
        !(connection.allowCleartext && uri.scheme?.lowercase() in setOf("ws","http") &&
          uri.host?.lowercase() in setOf("127.0.0.1", "[::1]", "::1", "localhost"))) return null
    return AcpBookLookupGrant(profile.id, connection.id, profile.routeRevision, connection.routeRevision)
}

internal fun AcpPersistedState.withLookupDecision(book: Long,expected: AcpBookLookupGrant, allow: Boolean): AcpPersistedState {
    require(lookupRoute(book) == expected) { "Book route changed" }
    return copy(bookLookupGrants = if (allow) bookLookupGrants + (book to expected) else bookLookupGrants - book)
}
