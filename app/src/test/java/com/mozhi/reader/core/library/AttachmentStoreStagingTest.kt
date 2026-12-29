package com.mozhi.reader.core.library

import android.app.Application
import android.content.ContextWrapper
import android.net.Uri
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class AttachmentStoreStagingTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun limitRejectsAnExtraByteWithoutPartialFilesAndRollbackOnlyRemovesThisPostsOwnFiles() = runBlocking {
        val root = temporary.newFolder("files")
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getFilesDir() = root
        }
        val store = AttachmentStore(context)
        val source = temporary.newFile("selection.txt")
        // Pin the documented 200 KiB boundary independently of the implementation.
        val bytes = ByteArray(200 * 1024) { (it % 251).toByte() }
        source.writeBytes(bytes)
        val previous = requireNotNull(store.saveTextFile(7, Uri.fromFile(source), "previous.txt"))
        val otherChat = requireNotNull(store.saveTextFile(8, Uri.fromFile(source), "other.txt"))
        val staged = requireNotNull(store.saveTextFile(7, Uri.fromFile(source), "staged.txt"))
        assertArrayEquals(bytes, store.resolve(staged).readBytes())
        val before = store.resolve(previous).parentFile!!.list()!!.toSet()
        source.appendBytes(byteArrayOf(1))
        assertNull(store.saveTextFile(7, Uri.fromFile(source), "too-long.txt"))
        assertEquals(before, store.resolve(previous).parentFile!!.list()!!.toSet())
        store.discardPrepared(7, listOf(staged, otherChat))
        assertFalse(store.resolve(staged).exists())
        assertTrue(store.resolve(previous).exists())
        assertTrue(store.resolve(otherChat).exists())
    }
}
