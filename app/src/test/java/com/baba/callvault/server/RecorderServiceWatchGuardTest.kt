/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import android.media.AudioRecord
import com.baba.callvault.server.callwatch.CallWatchPort
import com.baba.callvault.services.recording.handoff.HandoffSource
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** rv-callwatch-build-gp H2 and M1, through the real [RecorderServiceImpl]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RecorderServiceWatchGuardTest {
    @After fun tearDown() = HandoffSource.setHeldRecordForTest(null)

    private class ThrowingWatch : RecorderServiceImpl("/nowhere.apk") {
        override val callWatch: CallWatchPort get() = error("lazy init failed")
    }

    /** Fix round 2 M1: an Error from the lazy build (a missing class, a failed static init), not an Exception. */
    private class ErrorWatch : RecorderServiceImpl("/nowhere.apk") {
        override val callWatch: CallWatchPort get() = throw ExceptionInInitializerError("static init failed")
    }

    @Test fun `H2 - a held handoff capture makes the recorder busy for the watch, so no second VOICE_CALL capture opens`() {
        val svc = RecorderServiceImpl("/nowhere.apk")
        assertFalse(svc.watchBusy())
        HandoffSource.setHeldRecordForTest(mockk<AudioRecord>(relaxed = true))
        assertTrue(svc.watchBusy())
    }

    @Test fun `M1 - a call watch that cannot be built never breaks the legacy stop, the handoff start or the dump`() {
        val svc = ThrowingWatch()
        svc.stopRecording()
        assertFalse(svc.startHandoff("voice_call", 48_000, 1))
        assertNotNull(svc.diagnosticDump(RecorderBusy.DUMP_KEY, null))
    }

    @Test fun `M1 - an Error from the call watch's build never breaks the legacy stop, the handoff start or the dump`() {
        val svc = ErrorWatch()
        svc.stopRecording()
        assertFalse(svc.startHandoff("voice_call", 48_000, 1))
        assertNotNull(svc.diagnosticDump(RecorderBusy.DUMP_KEY, null))
    }

    /**
     * Fix round 2 N3: the handoff delivery re-checks the watch's claim INSIDE the capture gate, from a flag the watch start sets inside the
     * same gate (never the watch core's lock, which would deadlock). The delivery itself needs the native library, so this reads the source:
     * the real wiring is covered by the cv-a16 journey.
     */
    @Test fun `N3 - the handoff delivery and the watch start see each other under the capture gate`() {
        val src = java.io.File("src/main/java/com/baba/callvault/server/RecorderServiceImpl.kt").readText()
        val handoff = src.substringAfter("override fun startHandoff(").substringBefore("override fun armVoipCapture")
        val gated = handoff.substringAfter("synchronized(captureGate) {")
        assertTrue("the claim is checked inside the gate", gated.substringBefore("HandoffSource.deliverToApp").contains("watchClaimed && recordingActive.get()"))
        val watchStart = src.substringAfter("override fun startForWatch(").substringBefore("override fun allowBatteryUse")
        assertTrue("the claim is set inside the gate", watchStart.substringAfter("synchronized(captureGate) {").contains("watchClaimed = onResult != null"))
        assertFalse("never the core's lock under the gate", gated.substringBefore("HandoffSource.deliverToApp").contains("callWatch."))
    }
}
