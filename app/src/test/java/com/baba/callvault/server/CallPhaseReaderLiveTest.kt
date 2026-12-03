/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.services.recording.VoipArmState
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G04-D2 r2 general M3 through the REAL reader: the detector's held app call is read into the phase. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallPhaseReaderLiveTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @After fun reset() = VoipArmState.resetForTest()

    @Test fun `a call the detector holds is ANSWERED although the audio mode is normal`() {
        VoipArmState.onArmed(callDetectedAtMs = 1_000L)
        assertEquals(CallPhase.Phase.ANSWERED, CallPhaseReader.read(app).phase)
    }

    @Test fun `with no held call the same device reads NONE`() {
        assertEquals(CallPhase.Phase.NONE, CallPhaseReader.read(app).phase)
    }
}
