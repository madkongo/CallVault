/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.provider.DocumentsContract
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 2.5.2 item 7, row 50 (BabApps #528): [DocumentProbe.stateOf] is bounded. A provider that never answers gives UNKNOWN (never MISSING, so
 * nothing is deleted) within the bound, the query's CancellationSignal is cancelled, and the timeout is logged always-on.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class DocumentProbeTest {

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val hungAuthority = "probe.hung"
    private val goodAuthority = "probe.good"
    private val hungUri = Uri.parse("content://$hungAuthority/document/doc1")
    private val goodUri = Uri.parse("content://$goodAuthority/document/doc1")

    private val networkBefore = DocumentProbe.networkValidated

    @Before
    fun setUp() {
        DocumentProbe.networkValidated = { true } // a cloud provider's "not found" is believed only with a network; the sandbox has none
        HangingProvider.reset()
        Robolectric.setupContentProvider(HangingProvider::class.java, hungAuthority)
        Robolectric.setupContentProvider(HangingProvider::class.java, goodAuthority)
        HangingProvider.hungAuthorities += hungAuthority
        DocumentProbe.queryTimeoutMs = 10_000L // generous: a fast provider must never be cut off on a loaded machine
    }

    /** For the tests that hang a provider on purpose: do not wait long for it. */
    private fun shortTimeout() { DocumentProbe.queryTimeoutMs = 200L }

    @After
    fun tearDown() {
        // Let every hung query return and wait until each has given its slot back, so nothing leaks into the next test.
        HangingProvider.release.countDown()
        awaitIdle(hungAuthority)
        awaitIdle(goodAuthority)
        DocumentProbe.queryTimeoutMs = DocumentProbe.QUERY_TIMEOUT_MS
        DocumentProbe.networkValidated = networkBefore
    }

    private fun awaitIdle(authority: String) {
        val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (DocumentProbe.runningFor(authority) > 0 && System.nanoTime() < end) Thread.sleep(10)
        assertEquals("no probe thread left running for $authority", 0, DocumentProbe.runningFor(authority))
    }

    @Test
    fun `a provider that never answers gives UNKNOWN, cancels the signal and logs it`() {
        shortTimeout()
        val state = DocumentProbe.stateOf(context, hungUri) // returns while the provider is still blocked: that is the bound

        assertEquals(DocState.UNKNOWN, state)
        assertTrue("the query's signal was cancelled", HangingProvider.cancelled.await(5, TimeUnit.SECONDS))
        val log = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(log, log.contains("did not answer within"))
    }

    @Test
    fun `a fast provider is unchanged`() {
        HangingProvider.rows = 1
        assertEquals(DocState.PRESENT, DocumentProbe.stateOf(context, goodUri))
        HangingProvider.rows = 0
        assertEquals(DocState.MISSING, DocumentProbe.stateOf(context, goodUri))
        HangingProvider.notFound = true
        assertEquals(DocState.MISSING, DocumentProbe.stateOf(context, goodUri))
        HangingProvider.notFound = false
        HangingProvider.fail = true
        assertEquals(DocState.UNKNOWN, DocumentProbe.stateOf(context, goodUri))
    }

    @Test
    fun `when a provider's slots are all stuck a new probe to it is UNKNOWN and logged once`() {
        shortTimeout()
        repeat(DocumentProbe.MAX_PER_AUTHORITY) { DocumentProbe.stateOf(context, hungUri) }

        repeat(3) { assertEquals(DocState.UNKNOWN, DocumentProbe.stateOf(context, hungUri)) }

        assertEquals("the stuck threads still hold their slots", DocumentProbe.MAX_PER_AUTHORITY, DocumentProbe.runningFor(hungAuthority))
        val log = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertEquals(log, 1, Regex("still running; this one was not started").findAll(log).count())
    }

    @Test
    fun `a hung provider cannot starve another provider's probes`() {
        shortTimeout()
        repeat(DocumentProbe.MAX_PER_AUTHORITY + 1) { DocumentProbe.stateOf(context, hungUri) }
        HangingProvider.rows = 1

        assertEquals(DocState.PRESENT, DocumentProbe.stateOf(context, goodUri))
    }

    @Test
    fun `a caller interrupted before its query starts loses no slot`() {
        HangingProvider.hungAuthorities.clear()
        HangingProvider.rows = 1
        repeat(DocumentProbe.MAX_PER_AUTHORITY * 3) {
            Thread.currentThread().interrupt()
            DocumentProbe.stateOf(context, goodUri)
            Thread.interrupted() // the probe re-asserts the flag; clear it for the next round
        }
        awaitIdle(goodAuthority) // every task ran to its end and gave its slot back

        assertEquals(DocState.PRESENT, DocumentProbe.stateOf(context, goodUri))
    }

    @Test
    fun `Android's own missing-file IllegalArgumentException is flagged as a missing-file report, never MISSING on its own`() {
        // The exact words of ExternalStorageProvider.isChildDocument for a file deleted in a file manager (OP9, Android 14), BabApps #557.
        HangingProvider.iaeMessage = "Failed to determine if primary:Recordings/x.ogg is child of primary:Recordings: " +
            "java.io.FileNotFoundException: Missing file for primary:Recordings/x.ogg at /storage/emulated/0/Recordings/x.ogg"

        val answer = DocumentProbe.probe(context, goodUri)

        assertEquals(DocState.UNKNOWN, answer.state)
        assertTrue("flagged for the two-proof check", answer.missingFileReport)
        assertEquals(IllegalArgumentException::class, answer.failure)
    }

    @Test
    fun `the missing-file report names a folder with spaces in full`() {
        HangingProvider.iaeMessage = "Failed to determine if primary:My Recordings/x.ogg is child of primary:My Recordings: " +
            "java.io.FileNotFoundException: Missing file for primary:My Recordings at /storage/emulated/0/My Recordings"

        assertEquals("primary:My Recordings", DocumentProbe.probe(context, goodUri).missingDocumentId)
    }

    @Test
    fun `an SD card that is not mounted is not a missing-file report`() {
        HangingProvider.iaeMessage = "Failed to determine if 1234-5678:Recordings/x.ogg is child of 1234-5678:Recordings: " +
            "java.io.FileNotFoundException: No root for 1234-5678"

        val answer = DocumentProbe.probe(context, goodUri)

        assertEquals(DocState.UNKNOWN, answer.state)
        assertFalse("No root for is a missing volume, never a missing file", answer.missingFileReport)
    }

    @Test
    fun `a raw FileNotFoundException No root for is unknown, never missing`() {
        HangingProvider.notFound = true
        HangingProvider.fnfMessage = "No root for 1234-5678"

        assertEquals(DocState.UNKNOWN, DocumentProbe.stateOf(context, goodUri))
    }

    @Test
    fun `an unrelated IllegalArgumentException is unknown and not a missing-file report`() {
        HangingProvider.iaeMessage = "Invalid URI"

        val answer = DocumentProbe.probe(context, goodUri)

        assertEquals(DocState.UNKNOWN, answer.state)
        assertFalse(answer.missingFileReport)
    }

    class HangingProvider : ContentProvider() {
        override fun onCreate() = true

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?, signal: CancellationSignal?): Cursor {
            val gate = release // this test's latch, read once: a later reset() cannot swap it under a blocked thread
            if (uri.authority in hungAuthorities) {
                signal?.setOnCancelListener { cancelled.countDown() }
                // A provider that ignores the signal until the test ends: the caller must still get its answer on time.
                while (!gate.await(50, TimeUnit.MILLISECONDS)) { /* wait for the test to end */ }
            }
            if (fail) throw IllegalStateException("glitch")
            iaeMessage?.let { throw IllegalArgumentException(it) }
            if (notFound) throw java.io.FileNotFoundException(fnfMessage)
            val c = MatrixCursor(arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID))
            repeat(rows) { c.addRow(arrayOf("doc1")) }
            return c
        }

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?): Cursor =
            query(uri, projection, selection, args, sort, null)

        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri? = null
        override fun delete(uri: Uri, selection: String?, args: Array<out String>?) = 0
        override fun update(uri: Uri, values: ContentValues?, selection: String?, args: Array<out String>?) = 0

        companion object {
            val hungAuthorities: MutableSet<String> = java.util.concurrent.ConcurrentHashMap.newKeySet()
            @Volatile var fail = false
            @Volatile var notFound = false
            @Volatile var rows = 0
            @Volatile var iaeMessage: String? = null
            @Volatile var fnfMessage = "gone"
            @Volatile var release = CountDownLatch(1)
            @Volatile var cancelled = CountDownLatch(1)
            fun reset() { hungAuthorities.clear(); fail = false; notFound = false; rows = 0; iaeMessage = null; fnfMessage = "gone"; release = CountDownLatch(1); cancelled = CountDownLatch(1) }
        }
    }
}
