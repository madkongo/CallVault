/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.services.recording.VoipLiveOwners.Why
import com.baba.callvault.system.diagnostics.AlwaysOnWriter
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipLines
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * BabApps #579: the two always-on lines of the judge's pacing, written out in full so a template that drifts fails. Each carries
 * only closed words and counts (no package, no uid, no error text), and passes the real sink unchanged.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipJudgeLinesGoldenTest {

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val shared get() = File(app.filesDir, "usb_debugging_events.txt")

    @Before fun setUp() { AlwaysOnWriter.resetForTest(); shared.delete() }
    @After fun tearDown() { AlwaysOnWriter.resetForTest(); shared.delete() }

    @Test
    fun `the pulled line says why the judge ran early and how long it had waited`() {
        assertEquals("normal-mode app call check pulled forward (new_audio) after waiting 25000 ms", VoipOwnersReader.pulledLine(VoipNormalModePolicy.PullReason.NEW_AUDIO, 25_000L).render())
        assertEquals("normal-mode app call check pulled forward (host_back) after waiting 300000 ms", VoipOwnersReader.pulledLine(VoipNormalModePolicy.PullReason.HOST_BACK, 300_000L).render())
    }

    @Test
    fun `the source line says which source answered, and why the dump was used`() {
        assertEquals("normal-mode app call check 6: owners read from live", VoipOwnersReader.sourceLine(6, VoipOwnersReader.Source.Live).render())
        val expected = mapOf(
            Why.UNKNOWN_ANSWER to "unknown_answer", Why.PLAYERS_UNREAD to "players_unread", Why.RECORDING_UNREAD to "recording_unread",
            Why.BOTH_UNREAD to "both_unread", Why.NOT_ANSWERED to "not_answered",
        )
        assertEquals(Why.entries.toSet(), expected.keys)
        for (why in Why.entries) {
            assertEquals(why.name, "normal-mode app call check 1: owners read from dump (${expected.getValue(why)})",
                VoipOwnersReader.sourceLine(1, VoipOwnersReader.Source.Dump(why)).render())
        }
    }

    @Test
    fun `both lines pass the real sink unchanged`() {
        CallEndLog.record(app, VoipOwnersReader.pulledLine(VoipNormalModePolicy.PullReason.HOST_BACK, 1_234_567L))
        CallEndLog.record(app, VoipOwnersReader.sourceLine(2, VoipOwnersReader.Source.Dump(Why.BOTH_UNREAD)))
        AlwaysOnWriter.drainForTest()
        val text = shared.readText()
        assertTrue(text, text.contains("pulled forward (host_back) after waiting 1234567 ms"))
        assertTrue(text, text.contains("normal-mode app call check 2: owners read from dump (both_unread)"))
    }
}
