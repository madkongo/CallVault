/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.content.Context
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.IOException
import java.io.InputStream

/**
 * G10 §7.5 / §11 `DriveTempCopyTest` (G10-F2, #216, M13): the temporary copy a tap on a Drive-only call downloads. Deleted on
 * every exit, refused before the first byte when the phone is short of space, pruned at app start, deleted with the recording.
 * It only ever touches `cacheDir/transcribe-temp`: nothing here can reach a recording the user keeps.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DriveTempCopyTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val uri = "content://drive/call.ogg".toUri()
    private val bytes = ByteArray(10_000) { (it % 251).toByte() }

    @Before
    fun clean() {
        DriveTempCopy.root(context).deleteRecursively()
        com.baba.callvault.integrations.adb.BoundedCall.forgetForTest()
    }

    @After
    fun cleanAfter() {
        DriveTempCopy.root(context).deleteRecursively()
        com.baba.callvault.integrations.adb.BoundedCall.forgetForTest()
    }

    private fun download(
        name: String = NAME,
        tokenId: Long = 7L,
        size: Long = bytes.size.toLong(),
        free: Long = Long.MAX_VALUE,
        interrupted: () -> Boolean = { false },
        open: () -> InputStream? = { ByteArrayInputStream(bytes) },
    ) = DriveTempCopy.download(
        context, uri, DriveTempCopy.fileFor(context, name, tokenId), size, interrupted, freeBytes = { free }, open = open,
    )

    @Test
    fun `a download lands under transcribe-temp and holds every byte`() {
        val outcome = download()

        val ready = outcome as DriveTempCopy.Outcome.Ready
        assertEquals(bytes.size.toLong(), ready.bytes)
        assertTrue(bytes.contentEquals(ready.file.readBytes()))
        assertTrue("the copy is under cacheDir/transcribe-temp/<hash>/<token id>", ready.file.path.startsWith(DriveTempCopy.root(context).path))
        assertEquals("7", ready.file.name)
        assertFalse("the call's name is not a path segment", ready.file.relativeTo(DriveTempCopy.root(context)).path.contains("ogg"))
    }

    @Test
    fun `a phone with less than twice the size free is refused before any byte is written`() {
        var opened = false

        val outcome = download(free = bytes.size * 2L - 1) { opened = true; ByteArrayInputStream(bytes) }

        assertEquals(DriveTempCopy.Outcome.NotReady(DriveTempCopy.Failure.NO_SPACE), outcome)
        assertFalse("Drive was not even asked", opened)
        assertFalse(DriveTempCopy.fileFor(context, NAME, 7L).exists())
    }

    @Test
    fun `exactly twice the size free is enough`() {
        assertTrue(download(free = bytes.size * 2L) is DriveTempCopy.Outcome.Ready)
    }

    @Test
    fun `an unknown size still needs a floor of free space`() {
        assertEquals(DriveTempCopy.Outcome.NotReady(DriveTempCopy.Failure.NO_SPACE), download(size = 0L, free = 1L))
        assertTrue(download(size = 0L, free = Long.MAX_VALUE) is DriveTempCopy.Outcome.Ready)
    }

    @Test
    fun `a provider that cannot be opened leaves no temp behind`() {
        assertEquals(DriveTempCopy.Outcome.NotReady(DriveTempCopy.Failure.COULD_NOT_READ), download { null })
        assertEquals(DriveTempCopy.Outcome.NotReady(DriveTempCopy.Failure.COULD_NOT_READ), download { throw IOException("offline") })
        assertFalse(DriveTempCopy.fileFor(context, NAME, 7L).exists())
    }

    @Test
    fun `a read that dies half way leaves no temp behind`() {
        val dying = object : InputStream() {
            var sent = 0
            override fun read(): Int = throw UnsupportedOperationException()
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (sent >= 4_000) throw IOException("connection reset")
                val n = minOf(len, 2_000)
                sent += n
                return n
            }
        }

        val outcome = download { dying }

        assertEquals(DriveTempCopy.Outcome.NotReady(DriveTempCopy.Failure.COULD_NOT_READ), outcome)
        assertFalse(DriveTempCopy.fileFor(context, NAME, 7L).exists())
    }

    @Test
    fun `a provider that never answers is given up on, its stream closed and nothing left`() {
        val release = java.util.concurrent.CountDownLatch(1)
        val closed = java.util.concurrent.atomic.AtomicBoolean(false)
        val hung = object : InputStream() {
            override fun read(): Int { release.await(); return -1 }
            override fun read(b: ByteArray, off: Int, len: Int): Int { release.await(); throw IOException("closed") }
            override fun close() { closed.set(true); release.countDown() }
        }

        val outcome = DriveTempCopy.download(
            context, uri, DriveTempCopy.fileFor(context, NAME, 7L), bytes.size.toLong(), { false },
            freeBytes = { Long.MAX_VALUE }, capMs = 200L, open = { hung },
        )

        assertEquals(DriveTempCopy.Outcome.NotReady(DriveTempCopy.Failure.COULD_NOT_READ), outcome)
        assertTrue("the stream was left open", closed.get())
        assertFalse(DriveTempCopy.fileFor(context, NAME, 7L).exists())
    }

    @Test
    fun `a stop while the provider has not answered ends the wait at once, as Interrupted, with nothing left (G10-F2 r1)`() {
        val never = java.util.concurrent.CountDownLatch(1)
        val stop = java.util.concurrent.atomic.AtomicBoolean(false)
        val opening = java.util.concurrent.CountDownLatch(1)
        val outcome = java.util.concurrent.atomic.AtomicReference<DriveTempCopy.Outcome?>(null)
        val caller = Thread {
            outcome.set(
                DriveTempCopy.download(
                    context, uri, DriveTempCopy.fileFor(context, NAME, 8L), bytes.size.toLong(), { stop.get() },
                    freeBytes = { Long.MAX_VALUE }, capMs = 10L * 60 * 1000,
                    open = { opening.countDown(); never.await(); null },
                ),
            )
        }
        caller.start()
        assertTrue(opening.await(10, java.util.concurrent.TimeUnit.SECONDS))

        stop.set(true)
        caller.interrupt()
        caller.join(10_000L)

        assertFalse("the wait did not end after a stop", caller.isAlive)
        assertEquals(DriveTempCopy.Outcome.Interrupted, outcome.get())
        assertFalse(DriveTempCopy.fileFor(context, NAME, 8L).exists())
    }

    @Test
    fun `an empty Drive file is not a copy`() {
        assertEquals(DriveTempCopy.Outcome.NotReady(DriveTempCopy.Failure.EMPTY), download { ByteArrayInputStream(ByteArray(0)) })
        assertFalse(DriveTempCopy.fileFor(context, NAME, 7L).exists())
    }

    @Test
    fun `an interruption stops the copy, closes the stream and deletes the temp`() {
        var closed = false
        var reads = 0
        val stream = object : ByteArrayInputStream(bytes) {
            override fun close() { closed = true; super.close() }
        }

        val outcome = download(interrupted = { ++reads > 1 }) { stream }

        assertEquals(DriveTempCopy.Outcome.Interrupted, outcome)
        assertTrue(closed)
        assertFalse(DriveTempCopy.fileFor(context, NAME, 7L).exists())
    }

    @Test
    fun `delete removes the file and its empty folder, and never anything else`() {
        val kept = download(name = "other.ogg", tokenId = 1L) as DriveTempCopy.Outcome.Ready
        download()

        DriveTempCopy.delete(context, NAME, 7L)

        assertFalse(DriveTempCopy.fileFor(context, NAME, 7L).exists())
        assertFalse("the empty folder goes too", DriveTempCopy.fileFor(context, NAME, 7L).parentFile!!.exists())
        assertTrue("another call's copy is untouched", kept.file.exists())
    }

    @Test
    fun `deleting a recording deletes every temp copy of it`() {
        download(tokenId = 1L)
        download(tokenId = 2L)
        val other = download(name = "other.ogg", tokenId = 3L) as DriveTempCopy.Outcome.Ready

        val gone = DriveTempCopy.deleteAllFor(context, listOf(NAME))

        assertEquals(1, gone)
        assertFalse(DriveTempCopy.fileFor(context, NAME, 1L).parentFile!!.exists())
        assertTrue(other.file.exists())
    }

    @Test
    fun `the app-start prune removes what no live run owns and keeps what one does`() {
        download(tokenId = 1L)
        val live = download(tokenId = 2L) as DriveTempCopy.Outcome.Ready
        download(name = "other.ogg", tokenId = 3L)

        val removed = DriveTempCopy.pruneAll(context, liveTokenIds = setOf(2L))

        assertEquals(2, removed)
        assertTrue(live.file.exists())
        assertFalse(DriveTempCopy.fileFor(context, NAME, 1L).exists())
        assertFalse(DriveTempCopy.fileFor(context, "other.ogg", 3L).exists())
    }

    @Test
    fun `a fresh process prunes everything`() {
        download(tokenId = 1L)
        download(name = "other.ogg", tokenId = 3L)

        assertEquals(2, DriveTempCopy.pruneAll(context, liveTokenIds = emptySet()))
        assertFalse(DriveTempCopy.root(context).listFiles().orEmpty().isNotEmpty())
    }

    @Test
    fun `fetch writes the merge's cache file and reports an empty one as nothing`() {
        val dest = java.io.File(context.cacheDir, "merge-temp-test-${System.nanoTime()}")
        try {
            assertTrue(DriveTempCopy.fetch(context, uri, dest, open = { ByteArrayInputStream(bytes) }))
            assertTrue(bytes.contentEquals(dest.readBytes()))
            assertFalse(DriveTempCopy.fetch(context, uri, dest, open = { ByteArrayInputStream(ByteArray(0)) }))
            assertFalse("an empty copy is removed", dest.exists())
        } finally {
            dest.delete()
        }
    }

    private companion object {
        const val NAME = "20240101_101010.000+0200_in_0501111111.ogg"
    }
}
