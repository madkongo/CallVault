/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderServiceImpl
import com.baba.callvault.server.VoipAudioPolicy
import com.baba.callvault.services.recording.VoipStartRecovery
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.CallEndLines
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #562 round 2, fix 3: a replayed delivery stamps "the recorder came up now" only when the recorder was NOT already armed. A recorder that kept its
 * policy while the app was dead armed long before the call rang; stamping the replay time would judge a two-sided recording a late start.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FreshBinderStampTest {
    private val app: Application = ApplicationProvider.getApplicationContext()
    private val told = mutableListOf<SafeLine>()
    private val stamps = mutableListOf<Long>()

    @Before fun setUp() {
        VoipStartRecovery.resetFreshBinderForTest()
        mockkObject(CallEndLog)
        every { CallEndLog.record(any(), capture(told)) } returns Unit
    }

    @After fun tearDown() {
        unmockkObject(CallEndLog)
        VoipStartRecovery.resetFreshBinderForTest()
    }

    private fun recorderAnswering(answer: () -> String?): IRecorderService = mockk(relaxed = true) {
        every { diagnosticDump(VoipAudioPolicy.ARMED_DUMP_KEY, null) } answers { answer() }
    }

    private fun replay(svc: IRecorderService) = FreshBinderStamp.noteReplay(app, svc, now = 5_000L) { stamps += it }

    private fun unknownTold() = told.count { it.template == CallEndLines.RC_VOIP_ARMED_UNKNOWN }

    @Test fun `a recorder that was already armed is not stamped`() {
        replay(recorderAnswering { "1" })
        assertTrue(stamps.isEmpty())
        assertEquals(0, unknownTold())
    }

    @Test fun `a recorder that was not armed is stamped with the replay time`() {
        replay(recorderAnswering { "0" })
        assertEquals(listOf(5_000L), stamps)
        assertEquals(0, unknownTold())
    }

    @Test fun `an old recorder that answers nothing is stamped as today and told`() {
        replay(recorderAnswering { null })
        assertEquals(listOf(5_000L), stamps)
        assertEquals(1, unknownTold())
    }

    @Test fun `an answer that is neither one nor zero is stamped as today and told`() {
        replay(recorderAnswering { "maybe" })
        assertEquals(listOf(5_000L), stamps)
        assertEquals(1, unknownTold())
    }

    @Test fun `a recorder that throws is stamped as today and told`() {
        replay(recorderAnswering { throw SecurityException("not ours") })
        assertEquals(listOf(5_000L), stamps)
        assertEquals(1, unknownTold())
    }

    @Test fun `a call that rang before a fresh arm is judged late, one that rang before an old arm is not`() {
        val ringAt = 1_000L
        val armed = recorderAnswering { "1" }
        FreshBinderStamp.noteReplay(app, armed, now = 5_000L) { VoipStartRecovery.noteFreshBinder(it) }
        assertFalse("already armed: no late mark", VoipStartRecovery.isLateStart(episode = 1, callDetectedAtMs = ringAt))

        val fresh = recorderAnswering { "0" }
        FreshBinderStamp.noteReplay(app, fresh, now = 5_000L) { VoipStartRecovery.noteFreshBinder(it) }
        assertTrue("armed after the ring: a late mark", VoipStartRecovery.isLateStart(episode = 1, callDetectedAtMs = ringAt))
    }

    @Test fun `the recorder answers one when its policy is registered and zero when not`() {
        val service = RecorderServiceImpl("/nowhere.apk")
        assertEquals("0", service.diagnosticDump(VoipAudioPolicy.ARMED_DUMP_KEY, null))
        val field = VoipAudioPolicy::class.java.getDeclaredField("policy").apply { isAccessible = true }
        field.set(VoipAudioPolicy, Any())
        try {
            assertEquals("1", service.diagnosticDump(VoipAudioPolicy.ARMED_DUMP_KEY, null))
        } finally {
            field.set(VoipAudioPolicy, null)
        }
    }

    @Test fun `an unknown key is still refused as before so an older recorder answers null`() {
        assertNull(RecorderServiceImpl("/nowhere.apk").diagnosticDump("voip_armed_but_older", null))
    }
}
