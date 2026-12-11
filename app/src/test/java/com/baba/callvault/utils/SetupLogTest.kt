/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.AdbLines
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog
import java.io.File
import java.io.IOException

/**
 * BabApps #484 F0c (design W3-G12B2 §4.2): `SetupLog.x(tag, line)` is how a setup line reaches the journal once it has moved
 * off AppLogger. Through the real journal file (Robolectric filesDir): one line per call, in today's line format, kept or
 * left out by the same policy, and never written twice (AppLogger.debugOnly does not feed the journal).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SetupLogTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    /** The repeat gate is process-wide, so each test writes its own line: an identical one from another test would be thinned. */
    private var serial = 0
    private lateinit var refused: SafeLine
    private lateinit var refusedText: String

    @Before fun fresh() {
        serial += 1000 + (System.nanoTime() % 1000).toInt()
        refused = SafeLine.of(AdbLines.EVENT, Arg.count(serial))
        refusedText = "event: $serial"
        ShadowLog.clear()
        File(app.filesDir, "setup-journal.log").delete()
        SetupJournal.init(app)
    }

    @After fun clean() {
        File(app.filesDir, "setup-journal.log").delete()
        SetupJournal.init(app)
    }

    private fun journal(): List<String> = SetupJournal.readForReport().orEmpty().lines().filter { it.isNotBlank() }

    @Test
    fun `a setup line is written once, in the format the AppLogger feed wrote`() {
        SetupLog.i(SetupTag.ADB_SHELL, refused)
        val written = journal().filter { it.contains("CV:AdbShell") }
        assertEquals(journal().toString(), 1, written.size)
        assertTrue(written.single(), Regex("""^\d{4}-\d\d-\d\d \d\d:\d\d:\d\d\.\d{3} \[I] CV:AdbShell: $refusedText$""").matches(written.single()))
    }

    @Test
    fun `each level keeps its letter`() {
        SetupLog.v(SetupTag.ADB_SHELL, SafeLine.of(AdbLines.EVENT, Arg.count(1)))
        SetupLog.d(SetupTag.ADB_SHELL, SafeLine.of(AdbLines.EVENT, Arg.count(2)))
        SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(AdbLines.EVENT, Arg.count(3)))
        SetupLog.e(SetupTag.ADB_SHELL, SafeLine.of(AdbLines.EVENT, Arg.count(4)))
        val levels = journal().filter { it.contains("CV:AdbShell") }.map { Regex("""\[(\w)]""").find(it)!!.groupValues[1] }
        assertEquals(listOf("V", "D", "W", "E"), levels)
    }

    @Test
    fun `the ordinary log gets the same line under the same tag`() {
        SetupLog.w(SetupTag.RECORDER_LAUNCHER, refused)
        val logged = ShadowLog.getLogsForTag("CV:RecorderLauncher")
        assertEquals(refusedText, logged.single().msg)
    }

    @Test
    fun `AppLogger debugOnly writes the ordinary log and never feeds the journal`() {
        AppLogger.debugOnly('I', "CV:AdbShell", "debug only text")
        assertEquals("debug only text", ShadowLog.getLogsForTag("CV:AdbShell").single().msg)
        assertFalse(journal().toString(), journal().any { it.contains("debug only text") })
    }

    @Test
    fun `a sealed journal keeps out a tag the policy ends, and still takes the mode change`() {
        SetupJournal.markSetupSucceeded()
        SetupLog.i(SetupTag.ADB_SHELL, refused)
        SetupLog.i(SetupTag.SETUP_MODE, SafeLine.of(AdbLines.EVENT, Arg.count(7)))
        val text = SetupJournal.readForReport().orEmpty()
        assertFalse(text, text.contains("CV:AdbShell: $refusedText"))
        assertTrue(text, text.contains("[I] CV:SetupMode: event: 7"))
    }

    @Test
    fun `an identical line inside the window is thinned, as the feed thinned it`() {
        repeat(3) { SetupLog.i(SetupTag.ADB_SHELL, refused) }
        assertEquals(1, journal().count { it.contains("CV:AdbShell: $refusedText") })
        repeat(3) { SetupLog.i(SetupTag.ADB_PAIRING, refused) }
        assertEquals("a never-thinned tag keeps every line", 3, journal().count { it.contains("CV:AdbPairing: $refusedText") })
    }

    @Test
    fun `a failure goes in as its class and place, never its message`() {
        val failure = IOException("write failed: ENOSPC at /storage/Dana Cohen/20261110_101010.000+0200_in_Dana Cohen.ogg")
        SetupLog.w(SetupTag.ADB_SHELL, SafeLine.of(AdbLines.EVENT, Arg.failure(failure)))
        val text = SetupJournal.readForReport().orEmpty()
        assertTrue(text, text.contains("errno 28 ENOSPC"))
        assertFalse(text, text.contains("Dana") || text.contains("Cohen"))
    }

    @Test
    fun `the tags the journal keeps are the old list less the one nothing logs under`() {
        val old = setOf(
            "CV:AdbMdns", "CV:AdbShell", "CV:AdbConnectionMgr", "CV:AdbConnectionService", "CV:AdbPairing", "CV:ConnectPort", "CV:SetupReport",
            "CV:SetupScreen", "CV:SetupMode", "CV:RecorderLauncher", "CV:RecorderBackend", "CV:RecorderConn", "CV:ShizukuBackend",
            "CV:ServerExtractor", "CV:Grants", "CV:OfflineRecording", "CV:UsbDefault", "CV:BootReceiver", "CV:UpdateReplacedRecv", "CV:CallVaultApplication",
        )
        assertEquals(old, SetupTag.entries.map { it.tag }.toSet())
        assertFalse(SetupJournalPolicy.shouldRecord("CV:RecorderReadiness", isClosed = false, bytesWritten = 0))
        assertEquals(setOf("CV:SetupMode"), SetupTag.entries.filter { it.writtenWhenSealed }.map { it.tag }.toSet())
        assertEquals(
            setOf("CV:AdbPairing", "CV:AdbMdns", "CV:SetupReport", "CV:ConnectPort", "CV:SetupScreen", "CV:SetupMode"),
            SetupTag.entries.filter { it.neverThinned }.map { it.tag }.toSet(),
        )
    }
}
