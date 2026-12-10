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
}
