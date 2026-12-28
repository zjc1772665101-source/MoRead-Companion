package com.mozhi.reader.core.backup

import org.junit.Assert.*
import org.junit.Test

class WebDavPasswordsTest {
    private val original = BackupSettings("https://a.invalid/dav/", "Reader")
    private val other = original.copy(webDavUrl = "https://b.invalid/dav/")
    private val legacy = "webdav-password"
    private val fakeStore = mutableMapOf<String, String>()
    private var trustedUpgrade = true
    private val vault = WebDavPasswords(fakeStore::get, { k, v -> fakeStore[k] = v },
        { fakeStore.remove(it) }, { old, scoped ->
            fakeStore.remove(old)?.let { fakeStore.putIfAbsent(scoped, it) }
            fakeStore[scoped]
        }, { trustedUpgrade })

    @Test fun upgradeClaimsOnlyForPreviousAccountEvenIfFirstActionChangesServer() {
        fakeStore[legacy] = "dummy"
        vault.save(original, other, null)
        assertNull(vault.password(other))
        assertEquals("dummy", vault.password(original))
        assertFalse(legacy in fakeStore)
    }

    @Test fun editingSubfolderOrEquivalentAddressDoesNotRequireReentry() {
        fakeStore[legacy] = "dummy"
        val equivalent = original.copy(webDavUrl = "https://A.invalid:443/dav", remoteDirectory = "next")
        assertEquals("dummy", vault.password(original))
        assertEquals("dummy", vault.password(equivalent))
    }

    @Test fun portPathAccountAndSchemeAreNotInterchangeable() {
        vault.save(original, original, "dummy")
        for (other in listOf(original.copy(webDavUrl = "https://a.invalid:8443/dav"),
            original.copy(webDavUrl = "https://a.invalid/other"), original.copy(username = "reader"),
            original.copy(webDavUrl = "http://a.invalid/dav"))) assertNull(vault.password(other))
    }

    @Test fun preUpgradeRestoreDoesNotBindLegacyPasswordFromThisDeviceToRestoredSettings() {
        fakeStore[legacy] = "dummy"
        trustedUpgrade = false
        assertNull(vault.password(other))
        assertFalse(legacy in fakeStore)
        vault.save(other, other, "new")
        assertEquals("new", vault.password(other))
    }

    @Test fun clearingTheCurrentAccountPreservesOtherAccounts() {
        vault.save(original, original, "first")
        vault.save(original, other, "second")
        vault.clear(other)
        assertNull(vault.password(other))
        assertEquals("first", vault.password(original))
    }

    @Test fun oldPasswordWithUnknownDestinationIsNotClaimedByTheFirstNewAccount() {
        fakeStore[legacy] = "dummy"
        vault.save(BackupSettings(), other, null)
        assertNull(vault.password(other))
        assertThrows(IllegalArgumentException::class.java) { vault.save(other, BackupSettings(), "new") }
    }
}
