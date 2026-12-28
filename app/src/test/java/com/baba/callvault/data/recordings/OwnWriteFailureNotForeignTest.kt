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
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.integrations.adb.UsbDebuggingEvents
import com.baba.callvault.server.DebugFaults
import com.baba.callvault.system.storage.FileOwnership
import com.baba.callvault.system.storage.Ownership
import com.baba.callvault.system.storage.RetentionPolicy
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G16 §4.2 (H1), `OwnWriteFailureNotForeignTest` of §7: `g16_record_local_fail` makes an own write fail -> the ledger holds the file ->
 * the rescan (and the seed) catalogue it as UNKNOWN, not FOUND -> T5 says UNKNOWN (copied, never moved or deleted) and retention keeps
 * it -> the drain retries the write with its publish URI and upgrades the row to the writer's origin, and the entry leaves the ledger.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class OwnWriteFailureNotForeignTest {
    @get:Rule val dbRule = IsolatedDbRule()
    @get:Rule val wm = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val name = "20261128_100000.000+0200_out_123.ogg"
    private val uri = "content://dev/document/$name".toUri()

    @Before
    fun setUp() {
        OwnPublishLedger.file(context).delete()
        RecordingCatalog.resetDebugFaultForTest()
    }

    @After
    fun tearDown() {
        DebugFaults.readForTest = null
        OwnPublishDrain.lookupForTest = null
        OwnPublishLedger.file(context).delete()
    }

    private suspend fun row(n: String = name): RecordingEntry? = RecordingDatabase.get(context).recordingDao().findByName(n)

    @Test
    fun `a failed own write lands in the ledger, the rescan records UNKNOWN, and the drain upgrades it`() = runBlocking<Unit> {
        DebugFaults.readForTest = { "g16_record_local_fail" }
        val failure = RecordingCatalog.recordLocalReporting(context, name, uri, 100L, 1L, RecordingOrigin.RECORDED)
        assertNotNull("the debug fault fails the write", failure)
        assertNull(row())
        val read = OwnPublishLedger.read(context)!!
        assertEquals(listOf(OwnPublishLedger.Entry(OwnPublishLedger.hashOf(name), RecordingOrigin.RECORDED, uri.toString())), read.entries)
        DebugFaults.readForTest = null

        // The rescan meets the file before the drain ran: UNKNOWN, never FOUND.
        DeviceFolderRescan.recordFound(context, name, uri, 100L, 1L)
        assertEquals(RecordingOrigin.UNKNOWN, row()!!.origin)
        // T5 says UNKNOWN (copied, never moved or deleted: ForeignFileSweepTest), and retention keeps it like a foreign row.
        assertEquals(Ownership.UNKNOWN, FileOwnership.load(context)!!.classOf(name))
        assertEquals(Ownership.UNKNOWN, FileOwnership.classOfOne(context, name))
        assertFalse("retention keeps an UNKNOWN row like a foreign one", RetentionPolicy.isOursToSweep(row()!!, emptySet()))
        assertTrue("the name test (never a delete gate) would say yes: it is what makes unstar ask", RetentionPolicy.mayBeSweptByNameOnly(name, "{date}", emptySet()))

        OwnPublishDrain.lookupForTest = { OwnPublishDrain.Doc.Found(name, 100L, 1L) }
        val r = OwnPublishDrain.drain(context)
        assertEquals(1, r.recorded)
        assertEquals(RecordingOrigin.RECORDED, row()!!.origin)
        assertTrue(OwnPublishLedger.read(context)!!.entries.isEmpty())
        assertEquals(Ownership.OWN, FileOwnership.load(context)!!.classOf(name))
    }

    @Test
    fun `the fault is taken once, and a write that works leaves no ledger entry`() = runBlocking<Unit> {
        DebugFaults.readForTest = { "g16_record_local_fail" }
        assertNotNull(RecordingCatalog.recordLocalReporting(context, name, uri, 100L, 1L, RecordingOrigin.RECORDED))
        assertNull("the next write works", RecordingCatalog.recordLocalReporting(context, "b-$name", uri, 100L, 1L, RecordingOrigin.RECORDED))
        assertEquals(1, OwnPublishLedger.read(context)!!.entries.size)
    }

    @Test
    fun `a gone document leaves the ledger, an unreadable one stays and the drain retries`() = runBlocking<Unit> {
        OwnPublishLedger.append(context, name, RecordingOrigin.WAITING, uri.toString())
        OwnPublishLedger.append(context, "x-$name", RecordingOrigin.RESCUED, "content://dev/document/x")
        OwnPublishDrain.lookupForTest = { u -> if (u == uri) OwnPublishDrain.Doc.Gone else OwnPublishDrain.Doc.Unknown }
        val r = OwnPublishDrain.drain(context)
        assertEquals(1, r.gone)
        assertEquals(1, r.kept)
        assertEquals(listOf("content://dev/document/x"), OwnPublishLedger.read(context)!!.entries.map { it.uri })
        assertTrue(UsbDebuggingEvents.readForReport(context).orEmpty().contains("catalog: own-publish drain recorded=0 gone=1 kept=1"))
    }

    @Test
    fun `the seed catalogues a ledger name as UNKNOWN`() = runBlocking<Unit> {
        OwnPublishLedger.append(context, name, RecordingOrigin.RECORDED, uri.toString())
        RecordingCatalog.seedBatch(context, listOf(RecordingEntry(name, localUri = uri.toString(), origin = RecordingOrigin.FOUND)))
        assertEquals(RecordingOrigin.UNKNOWN, row()!!.origin)
    }

    @Test
    fun `a failed ledger append writes the always-on line without the name`() = runBlocking<Unit> {
        OwnPublishLedger.file(context).mkdirs() // a directory where the file should be: the append fails
        DebugFaults.readForTest = { "g16_record_local_fail" }
        RecordingCatalog.recordLocalReporting(context, name, uri, 100L, 1L, RecordingOrigin.RECORDED)
        val log = UsbDebuggingEvents.readForReport(context).orEmpty()
        assertTrue(log, log.contains("catalog: own write failed and not recorded"))
        assertFalse(log.contains(name))
        OwnPublishLedger.file(context).delete()
    }
}
