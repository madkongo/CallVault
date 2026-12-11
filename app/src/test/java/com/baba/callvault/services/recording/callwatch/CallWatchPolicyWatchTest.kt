/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.callwatch

import android.content.Context
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.util.concurrent.Executor

/** rv-callwatch-build-gp C1 (design §5.6): every write of a setting the armed policy reads re-arms the recorder (or disarms it). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallWatchPolicyWatchTest {
    private val ctx = ApplicationProvider.getApplicationContext<Context>()
    private val prefs = AppPreferences(ctx)
    private var rearms = 0

    @After fun tearDown() = CallWatchPolicyWatch.uninstallForTest()

    private fun install() = CallWatchPolicyWatch.install(ctx, Executor { it.run() }) { rearms++ }
    private fun settle() = shadowOf(Looper.getMainLooper()).idle()

    @Test fun `C1 - switching phone-call recording off re-arms the recorder at once`() {
        prefs.setCallWatchEnabled(true)
        install()
        prefs.setCarrierRecordingEnabled(false)
        settle()
        assertEquals(1, rearms)
    }

    @Test fun `C1 - a write the policy does not read re-arms nothing`() {
        prefs.setCallWatchEnabled(true)
        install()
        prefs.setCallWatchEnabled(true)
        settle()
        assertEquals(0, rearms)
    }

    @Test fun `C1 - with the switch off a policy write reaches no recorder`() {
        prefs.setCallWatchEnabled(false)
        install()
        prefs.setAutoRecordIncomingEnabled(false)
        settle()
        assertEquals(0, rearms)
    }

    @Test fun `C1 - every setting the policy reads is watched, the master switch included`() {
        val read = listOf(
            "recording_state", "carrier_recording_enabled", "auto_record_incoming", "auto_record_outgoing", "record_from_answer",
            "ignore_anonymous_incoming", "ignore_cross_country_incoming", "ignore_cross_country_outgoing", "ignore_contacts_mode_incoming",
            "ignore_contacts_mode_outgoing", "audio_source", "audio_codec", "audio_bitrate", "record_stereo",
        )
        assertTrue(CallWatchPolicyWatch.KEYS.containsAll(read))
    }
}
