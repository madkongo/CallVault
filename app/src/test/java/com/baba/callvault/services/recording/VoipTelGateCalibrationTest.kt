/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import android.os.Binder
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.services.recording.CallAppIdentity.Kind
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.VoipJudgeLines
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * BabApps #579 commit 9 (design D25, T-39 unit side, addendum r7a L2): the identity job of a mode-path call calibrates the Telecom gate
 * with one fresh read, only for a Telecom-declaring app on an uncalibrated build and a recorder at level 6 or more, after its own read.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipTelGateCalibrationTest {

    private class MemStore(var trusted: String? = null) : VoipTelGateTrust.Store {
        override fun trusted() = trusted
        override fun distrusted(): String? = null
        override fun writeTrusted(buildKey: String) { trusted = buildKey }
        override fun writeDistrusted(buildKey: String) { trusted = null }
    }

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val lines = mutableListOf<SafeLine>()
    private val store = MemStore()
    private val trust = VoipTelGateTrust(store, "key") { lines += it }
    private val honest = "v1;cap=-;play=-;mode=not-read;tel=com.a;filtered=0;ms=3;tgate=in;tongoing=com.a;tself=com.a;tmanaged=0;aepoch=5eed:0"

    @After fun tearDown() = BoundedCall.forgetForTest()

    private fun service(level: Int, answer: () -> String = { honest }): IRecorderService = mockk(relaxed = true) {
        every { asBinder() } returns Binder()
        every { recorderApiLevel() } returns level
        every { voipJudgeRead(any()) } answers { answer() }
    }

    private fun calibration(declares: Boolean = true) = VoipTelGateCalibration(
        trust = { trust }, record = { _, line -> lines += line }, declares = { _, _ -> declares }, carrierUp = { false },
        nowMs = { 0L }, appUid = { _, pkg -> if (pkg == "com.a") 10_100 else null },
    )

    private fun read(kind: Kind = Kind.CONFIRMED, pkg: String = "com.a") =
        CallAppIdentity.Verdict(CallAppIdentity.Identity(kind, CallAppIdentity.App(10_100, pkg), null), null, false, false, "x")

    @Test
    fun `a mode-path call of a declaring app with the gate in and its own self-managed call trusts the build, with one fresh read per call`() {
        val s = service(6)
        val cal = calibration()
        cal.afterIdentityRead(app, s, read())
        cal.afterIdentityRead(app, s, read())
        verify(exactly = 1) { s.voipJudgeRead(com.baba.callvault.server.VoipJudgeRead.TELECOM or com.baba.callvault.server.VoipJudgeRead.TELECOM_FRESH) }
        assertEquals(VoipTelGateTrust.State.TRUSTED, trust.state())
        assertEquals(1, lines.count { it.template == VoipJudgeLines.DET_TEL_GATE_CAL_READ })
    }

    @Test
    fun `a second identity read skips calibration even when the first left the build uncalibrated`() {
        val s = service(6) {
            "v1;cap=-;play=-;mode=not-read;tel=-;filtered=0;ms=3;tgate=none;tongoing=-;tself=-;tmanaged=-;aepoch=5eed:0"
        }
        val cal = calibration()
        cal.afterIdentityRead(app, s, read())
        assertEquals(VoipTelGateTrust.State.UNCALIBRATED, trust.state())
        verify(exactly = 1) { s.voipJudgeRead(any()) }
        cal.afterIdentityRead(app, s, read())
        verify(exactly = 1) { s.voipJudgeRead(any()) }
        assertEquals(VoipTelGateTrust.State.UNCALIBRATED, trust.state())
    }

    @Test
    fun `a trusted build, an undeclared app or an unconfirmed identity makes no calibration read`() {
        store.trusted = "key"
        val s = service(6)
        calibration().afterIdentityRead(app, s, read())
        store.trusted = null
        calibration(declares = false).afterIdentityRead(app, s, read())
        calibration().afterIdentityRead(app, s, read(kind = Kind.CAPTURE_ONLY))
        verify(exactly = 0) { s.voipJudgeRead(any()) }
        assertEquals(0, lines.size)
    }

    @Test
    fun `an old recorder gets no calibration read and the log says why`() {
        val s = service(5)
        calibration().afterIdentityRead(app, s, read())
        verify(exactly = 0) { s.voipJudgeRead(any()) }
        assertEquals(VoipTelGateTrust.State.UNCALIBRATED, trust.state())
        assertEquals(1, lines.count { it.template == VoipJudgeLines.DET_TEL_GATE_CAL_READ })
    }

    @Test
    fun `a calibration read that times out is no evidence`() {
        val s = service(6) { Thread.sleep(1_500); honest }
        calibration().afterIdentityRead(app, s, read())
        assertEquals(VoipTelGateTrust.State.UNCALIBRATED, trust.state())
        assertEquals(null, store.trusted)
    }

    @Test
    fun `the identity job calibrates after its own read, never ahead of it`() {
        val root = listOf(File("."), File("app")).first { File(it, "src/main/java").isDirectory }
        val src = File(root, "src/main/java/com/baba/callvault/services/recording/VoipRecordingCoordinator.kt").readText()
        val job = src.substringAfter("private fun runIdentityJob(").substringBefore("\n    }\n")
        val readAt = job.indexOf("VoipIdentityReader.read(")
        val calAt = job.indexOf("calibration.afterIdentityRead(")
        assertTrue("the identity job reads", readAt >= 0)
        assertTrue("the identity job calibrates after its read (L2)", calAt > readAt)
    }

    @Test fun excludedPairNeverCalibrates() {
        val s = service(6)
        val cal = calibration()
        val job = VoipIdentityJob(CallAppIdentity.UNKNOWN_VERDICT, manual = false)
        val raw = CallCandidatesAnswer.parse("v1;cap=10100:VC:false;play=10100;mode=10100;tel=not-read;filtered=0;ms=3")
        val excluded = CallAppIdentity.decide(raw, { CallAppIdentity.UidApp.Pkg("com.a") }, setOf("com.a"))
        cal.afterIdentityRead(app, s, excluded)
        assertEquals(VoipIdentityJob.Action.ConfirmRead, job.onRead(excluded))
        cal.afterIdentityRead(app, s, excluded)
        assertEquals(VoipIdentityJob.Action.Discard("com.a"), job.onRead(excluded))
        cal.afterIdentityRead(app, s, excluded.copy(skipCandidate = null, modeBlockedPkg = "com.a"))
        verify(exactly = 0) { s.voipJudgeRead(any()) }
        assertEquals(VoipTelGateTrust.State.UNCALIBRATED, trust.state())
    }

    @Test fun calibrationLeavesIdentitySlotFree() {
        var occupied = true
        val s = service(6) {
            occupied = BoundedCall.isRunning(VoipIdentityReader.JOB_SLOT)
            honest
        }
        calibration().afterIdentityRead(app, s, read())
        assertEquals(VoipTelGateTrust.State.TRUSTED, trust.state())
        assertEquals(false, occupied)
    }
}
