/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.health

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.CancellationSignal
import android.provider.CallLog
import androidx.test.core.app.ApplicationProvider
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

/** N2-019 (design W3-G07 §4.3): the call-log read after the unlock is a bounded window; every failure is UNKNOWN, never "no calls". */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallLogWindowReadTest {
    private val context: Context = ApplicationProvider.getApplicationContext()

    private fun grant() = shadowOf(ApplicationProvider.getApplicationContext<Application>()).grantPermissions(android.Manifest.permission.READ_CALL_LOG)

    private fun register(provider: ContentProvider) =
        ShadowContentResolver.registerProviderInternal(CallLog.AUTHORITY, provider.apply { attachInfo(context, null) })

    private fun rows(vararg dates: Long) = dates.map { Triple(it, 30L, CallLog.Calls.INCOMING_TYPE) }

    @Test fun `only rows strictly inside the window are returned, newest first`() {
        grant()
        register(WindowProvider(rows(1_000, 2_000, 3_000, 4_000)))
        val read = CallLogReader.entriesBetween(context, afterMs = 1_000, beforeMs = 4_000, maxRows = 200, timeoutMs = 5_000)
        read as CallLogReader.WindowRead.Rows
        assertEquals(listOf(3_000L, 2_000L), read.entries.map { it.startedAt })
        assertEquals(false, read.capped)
    }

    @Test fun `a window with no calls is an empty list, not unknown`() {
        grant()
        register(WindowProvider(rows(10_000)))
        assertEquals(CallLogReader.WindowRead.Rows(emptyList(), capped = false), CallLogReader.entriesBetween(context, 0, 5_000, 200, 5_000))
    }

    @Test fun `more rows than the cap are cut and said so`() {
        grant()
        register(WindowProvider(rows(*(1L..250L).map { it * 10 }.toLongArray())))
        val read = CallLogReader.entriesBetween(context, afterMs = 0, beforeMs = 100_000, maxRows = 200, timeoutMs = 5_000) as CallLogReader.WindowRead.Rows
        assertEquals(200, read.entries.size)
        assertTrue(read.capped)
    }

    @Test fun `exactly the cap is not capped`() {
        grant()
        register(WindowProvider(rows(*(1L..200L).map { it * 10 }.toLongArray())))
        val read = CallLogReader.entriesBetween(context, 0, 100_000, maxRows = 200, timeoutMs = 5_000) as CallLogReader.WindowRead.Rows
        assertEquals(200, read.entries.size)
        assertEquals(false, read.capped)
    }

    @Test fun `no permission is unknown`() {
        shadowOf(ApplicationProvider.getApplicationContext<Application>()).denyPermissions(android.Manifest.permission.READ_CALL_LOG)
        assertEquals(CallLogReader.WindowUnknown.NO_PERMISSION, (CallLogReader.entriesBetween(context, 0, 5_000, 200, 5_000) as CallLogReader.WindowRead.Unknown).why)
    }

    @Test fun `a provider that throws, or answers null, is unknown`() {
        grant()
        register(object : WindowProvider(emptyList()) { override fun answer(projection: Array<out String>?, selectionArgs: Array<out String>?): Cursor? = throw IllegalStateException("provider died") })
        val threw = CallLogReader.entriesBetween(context, 0, 5_000, 200, 5_000) as CallLogReader.WindowRead.Unknown
        assertEquals(CallLogReader.WindowUnknown.FAILED, threw.why)
        assertTrue("the failure is kept: ${threw.cause}", threw.cause is IllegalStateException)
        register(object : WindowProvider(emptyList()) { override fun answer(projection: Array<out String>?, selectionArgs: Array<out String>?): Cursor? = null })
        val nullCursor = CallLogReader.entriesBetween(context, 0, 5_000, 200, 5_000) as CallLogReader.WindowRead.Unknown
        assertEquals(CallLogReader.WindowUnknown.FAILED, nullCursor.why)
    }

    /** A provider that never answers: the read gives up at its own deadline and says TIMED_OUT, with the query cancelled (not left running). */
    @Test fun `a provider that hangs is cut at the deadline and the query is cancelled`() {
        grant()
        val cancelled = CountDownLatch(1)
        register(object : WindowProvider(emptyList()) {
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?, selectionArgs: Array<out String>?, sortOrder: String?, cancellationSignal: CancellationSignal?): Cursor? {
                cancellationSignal?.setOnCancelListener { cancelled.countDown() }
                // Bounded wait, so a broken deadline fails the test instead of hanging it.
                if (!cancelled.await(30, TimeUnit.SECONDS)) return MatrixCursor(arrayOf(CallLog.Calls.DATE))
                throw android.os.OperationCanceledException()
            }
        })
        assertEquals(CallLogReader.WindowUnknown.TIMED_OUT, (CallLogReader.entriesBetween(context, 0, 5_000, 200, timeoutMs = 50) as CallLogReader.WindowRead.Unknown).why)
        assertEquals("the hung query was cancelled", 0L, cancelled.count)
    }

    @Test fun `a refused read is no permission with its failure, and a failure after no timeout is not a timeout`() {
        grant()
        register(object : WindowProvider(emptyList()) { override fun answer(projection: Array<out String>?, selectionArgs: Array<out String>?): Cursor? = throw SecurityException("revoked") })
        val refused = CallLogReader.entriesBetween(context, 0, 5_000, 200, 5_000) as CallLogReader.WindowRead.Unknown
        assertEquals(CallLogReader.WindowUnknown.NO_PERMISSION, refused.why)
        assertTrue(refused.cause is SecurityException)
    }

    @Test fun `the number and its presentation are read, and the query keeps to answered calls so other rows do not use the row cap`() {
        grant()
        var selection: String? = null
        register(object : WindowProvider(rows(2_000), mapOf(2_000L to ("+14155550101" to CallLog.Calls.PRESENTATION_ALLOWED))) {
            override fun query(uri: Uri, projection: Array<out String>?, selection0: String?, selectionArgs: Array<out String>?, sortOrder: String?): Cursor? {
                selection = selection0
                return super.query(uri, projection, selection0, selectionArgs, sortOrder)
            }
        })
        val read = CallLogReader.entriesBetween(context, 0, 5_000, 200, 5_000) as CallLogReader.WindowRead.Rows
        assertEquals("+14155550101", read.entries.single().number)
        assertEquals(CallLog.Calls.PRESENTATION_ALLOWED, read.entries.single().presentation)
        assertTrue("selection was: $selection", selection!!.contains("${CallLog.Calls.TYPE} IN (${CallLog.Calls.INCOMING_TYPE}, ${CallLog.Calls.OUTGOING_TYPE})"))
    }
}
