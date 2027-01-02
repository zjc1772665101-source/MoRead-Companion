package com.mozhi.reader.core.acp

import kotlinx.serialization.Serializable
import java.net.URI

/** Metadata only; never contains text, endpoints, or endpoint credentials. */
@Serializable
data class AcpBookLookupGrant(
    val profileId: String, val connectionId: String,
    val profileRevision: Long, val connectionRevision: Long, val inheritedSelection: String? = null
)

internal fun AcpConnectionConfig.canDiscloseExtraContent(): Boolean {
    val uri = runCatching { URI(endpointUrl) }.getOrNull() ?: return false
    return uri.scheme?.lowercase() in setOf("wss", "https") || (allowCleartext && uri.scheme?.lowercase() in setOf("ws", "http") &&
        uri.host?.lowercase() in setOf("127.0.0.1", "[::1]", "::1", "localhost"))
}

internal fun AcpPersistedState.lookupRoute(book: Long): AcpBookLookupGrant? {
    if (book <= 0) return null
    val id = bookRouteKey(book)?.profileId ?: return null
    val profile = profiles.singleOrNull { it.id == id } ?: return null
    val connection = connections.singleOrNull { it.id == profile.connectionId } ?: return null
    if (connection.mode != AcpEndpointMode.BRIDGE) return null
    // A grant may convey more content than the initial prompt. Cleartext only on loopback.
    if (!connection.canDiscloseExtraContent()) return null
    return AcpBookLookupGrant(profile.id, connection.id, profile.routeRevision, connection.routeRevision,
        globalChatSelection.takeIf { book !in bookCompanionProfiles })
}

internal fun AcpPersistedState.libraryLookupRoute(): AcpBookLookupGrant? {
    val key = libraryRouteKey() ?: return null
    val profile = profiles.singleOrNull { it.id == key.profileId } ?: return null
    val connection = connections.singleOrNull { it.id == profile.connectionId } ?: return null
    if (connection.mode != AcpEndpointMode.BRIDGE) return null
    if (!connection.canDiscloseExtraContent()) return null
    return AcpBookLookupGrant(profile.id, connection.id, profile.routeRevision, connection.routeRevision,
        globalLibrary?.profileId.takeIf { libraryCompanionProfileId == null })
}

internal fun AcpPersistedState.isBookLookupAllowed(
    book: Long,
    expected: AcpBookLookupGrant? = lookupRoute(book)
): Boolean = expected != null && (
    bookLookupGrants[book] == expected ||
        (defaultAllowBookLookup && bookLookupDenials[book] != expected)
)

internal fun AcpPersistedState.isLibraryLookupAllowed(
    expected: AcpBookLookupGrant? = libraryLookupRoute()
): Boolean = expected != null && (
    libraryLookupGrant == expected ||
        (defaultAllowBookLookup && libraryLookupDenial != expected)
)

internal fun AcpPersistedState.withLookupDecision(book: Long, expected: AcpBookLookupGrant, allow: Boolean): AcpPersistedState {
    require(lookupRoute(book) == expected) { "Book route changed" }
    return if (allow) {
        copy(
            bookLookupGrants = bookLookupGrants + (book to expected),
            bookLookupDenials = bookLookupDenials - book
        )
    } else {
        copy(
            bookLookupGrants = bookLookupGrants - book,
            bookLookupDenials = if (defaultAllowBookLookup) bookLookupDenials + (book to expected) else bookLookupDenials - book
        )
    }
}

internal fun AcpPersistedState.withLibraryLookupDecision(expected: AcpBookLookupGrant, allow: Boolean): AcpPersistedState {
    require(libraryLookupRoute() == expected) { "Library route changed" }
    return if (allow) {
        copy(libraryLookupGrant = expected, libraryLookupDenial = null)
    } else {
        copy(
            libraryLookupGrant = null,
            libraryLookupDenial = if (defaultAllowBookLookup) expected else null
        )
    }
}
