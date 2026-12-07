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
    private val authority = "probe.test"
    private val uri = Uri.parse("content://$authority/document/doc1")

    @Before
    fun setUp() {
        HangingProvider.reset()
        Robolectric.setupContentProvider(HangingProvider::class.java, authority)
        DocumentProbe.queryTimeoutMs = 300L
    }

    @After
    fun tearDown() {
        HangingProvider.release.countDown()
        DocumentProbe.queryTimeoutMs = DocumentProbe.QUERY_TIMEOUT_MS
    }

    @Test
    fun `a provider that never answers gives UNKNOWN within the bound, cancels the signal and logs it`() {
        HangingProvider.hang = true
        val started = System.nanoTime()

        val state = DocumentProbe.stateOf(context, uri)

        val tookMs = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)
        assertEquals(DocState.UNKNOWN, state)
        assertTrue("returned within the bound plus slack, took $tookMs ms", tookMs < 3_000L)
        assertTrue("the query's signal was cancelled", HangingProvider.cancelled.await(2, TimeUnit.SECONDS))
        val log = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(log, log.contains("did not answer within"))
    }

    @Test
    fun `a fast provider is unchanged`() {
        HangingProvider.rows = 1
        assertEquals(DocState.PRESENT, DocumentProbe.stateOf(context, uri))
        HangingProvider.rows = 0
        assertEquals(DocState.MISSING, DocumentProbe.stateOf(context, uri))
        HangingProvider.notFound = true
        assertEquals(DocState.MISSING, DocumentProbe.stateOf(context, uri))
        HangingProvider.notFound = false
        HangingProvider.fail = true
        assertEquals(DocState.UNKNOWN, DocumentProbe.stateOf(context, uri))
    }

    @Test
    fun `when every probe thread is stuck a new probe is UNKNOWN at once and logged`() {
        HangingProvider.hang = true
        repeat(DocumentProbe.MAX_PROBES) { DocumentProbe.stateOf(context, uri) }

        val started = System.nanoTime()
        val state = DocumentProbe.stateOf(context, uri)

        assertEquals(DocState.UNKNOWN, state)
        assertTrue("no wait for a thread that is not there", TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started) < 250L)
        val log = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(log, log.contains("still running; this one was not started"))
    }

    class HangingProvider : ContentProvider() {
        override fun onCreate() = true

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?, args: Array<out String>?, sort: String?, signal: CancellationSignal?): Cursor {
            if (hang) {
                signal?.setOnCancelListener { cancelled.countDown() }
                // A provider that ignores the signal until the test ends: the caller must still get its answer on time.
                val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(20)
                while (release.count > 0 && System.nanoTime() < end) {
                    try { release.await(100, TimeUnit.MILLISECONDS) } catch (e: InterruptedException) { /* ignored on purpose: a provider that does not stop */ }
                }
            }
            if (fail) throw IllegalStateException("glitch")
            if (notFound) throw java.io.FileNotFoundException("gone")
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
            @Volatile var hang = false
            @Volatile var fail = false
            @Volatile var notFound = false
            @Volatile var rows = 0
            @Volatile var release = CountDownLatch(1)
            @Volatile var cancelled = CountDownLatch(1)
            fun reset() { hang = false; fail = false; notFound = false; rows = 0; release = CountDownLatch(1); cancelled = CountDownLatch(1) }
        }
    }
}
