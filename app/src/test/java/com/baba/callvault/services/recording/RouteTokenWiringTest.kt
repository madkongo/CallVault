/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.server.FarSrc
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.NearSrc
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.server.SwitchCode
import com.baba.callvault.server.SwitchReply
import com.baba.callvault.services.recording.callswitch.FarChoice
import com.baba.callvault.services.recording.callswitch.SwitchResult
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G02-D3 r3 (BabApps #393): the route's switch asks carry THE CALL'S token, through the real RecordingForegroundService (its real ports, its real
 * preferences), the real [RecorderConnection] seam and a recorder that refuses what it should. Token 0 or an old token is never presented as the call's.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class RouteTokenWiringTest {
    private val asked = ArrayList<Long>()

    @org.junit.Before fun setUp() { com.baba.callvault.services.recording.callswitch.CallSwitchEnable.overrideForTest(true) }

    private fun recorder(liveToken: () -> Long): IRecorderService {
        val svc = mockk<IRecorderService>(relaxed = true)
        every { svc.recorderApiLevel() } returns 9
        every { svc.switchCallSource(any(), any(), any(), any()) } answers {
            val token = secondArg<Long>()
            asked += token
            val code = if (token == liveToken() && token != 0L) SwitchCode.OK else if (token == 0L) SwitchCode.REFUSED_NO_TOKEN else SwitchCode.REFUSED_STALE_CALL
            SwitchReply(code, FarSrc.SINK, NearSrc.VC, 1).encode()
        }
        return svc
    }

    private fun serviceWith(engineToken: () -> Long): com.baba.callvault.services.recording.callswitch.CarrierRoutePorts {
        val service = Robolectric.buildService(RecordingForegroundService::class.java).create().get()
        AppPreferences(service).setPrivilegedMode(PrivilegedMode.STANDALONE)
        // The phone has learned which VOICE_CALL channel is the user's: without it no switch is asked (R1-3).
        com.baba.callvault.services.recording.verdict.ChannelMapCache.write(service, com.baba.callvault.data.ChannelMap.A_IS_FAR)
        val engine = mockk<AudioRecordingEngine>(relaxed = true)
        every { engine.isLocalFallback } returns false
        every { engine.routeCallToken } answers { engineToken() }
        val active = RecordingServiceState.Active(engine, false, mockk(relaxed = true))
        return service.carrierPorts(active)
    }

    @After fun tearDown() { unmockkObject(RecorderConnection) }

    @Test fun `a switch carries the token of the call's open handoff, not 0`() {
        var token = 0x5A5A5L
        mockkObject(RecorderConnection)
        every { RecorderConnection.service } returns recorder { token }
        val ports = serviceWith { token }
        assertEquals(SwitchResult.OK, ports.switchTo(FarChoice.SINK))
        assertEquals("the open and the selection both carry it", listOf(0x5A5A5L, 0x5A5A5L), asked)
    }

    @Test fun `once the call's handoff is released its token is no longer sent and a new call's token is`() {
        var token = 0x111L
        mockkObject(RecorderConnection)
        every { RecorderConnection.service } returns recorder { token }
        val ports = serviceWith { token }
        token = 0L
        assertEquals(SwitchResult.REFUSED, ports.switchTo(FarChoice.SINK))
        token = 0x222L
        assertEquals(SwitchResult.OK, ports.switchTo(FarChoice.SINK))
        assertEquals(listOf(0L, 0x222L, 0x222L), asked)
        assertNotEquals("the released call's token is never presented again", 0x111L, asked.last())
    }

    @Test fun `a token the recorder calls stale is a refused switch, never a done one`() {
        var token = 0x333L
        mockkObject(RecorderConnection)
        // The recorder's open call is a newer one: our token (0x333) is stale for it.
        every { RecorderConnection.service } returns recorder { 0x444L }
        val ports = serviceWith { token }
        assertEquals(SwitchResult.REFUSED, ports.switchTo(FarChoice.SINK))
    }
}
