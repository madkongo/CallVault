/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.server.IRecorderService
import com.baba.callvault.server.RecorderConnection
import io.mockk.every
import io.mockk.mockk
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #432, N2-101: the real read through the recorder binder, and what it reports of the raw text it saw. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class CallHoldProbeReadTest {

    @Before
    fun setUp() {
        RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)
        BoundedCall.forgetForTest()
    }

    @After
    fun tearDown() = RecorderConnection.forceClear(com.baba.callvault.server.TestDropReason.R)

    private fun recorderSaying(text: String?) {
        val recorder = mockk<IRecorderService>(relaxed = true)
        every { recorder.asBinder().isBinderAlive } returns true
        every { recorder.diagnosticDump("call_state", any()) } returns text
        RecorderConnection.onBinderReceived(recorder)
    }

    @Test
    fun `the OP9 held call read over the binder is held, and the raw text reaches the listener once`() {
        recorderSaying("  mRingingCallState=0\n  mForegroundCallState=0\n  mBackgroundCallState=2\n")
        val raw = mutableListOf<String?>()

        assertEquals(true, CallHoldProbe.isHeld { raw += it })

        assertEquals(listOf<String?>("  mRingingCallState=0\n  mForegroundCallState=0\n  mBackgroundCallState=2\n"), raw)
    }

    @Test
    fun `an unreadable answer is unknown and still reaches the listener as nothing`() {
        recorderSaying(null)
        val raw = mutableListOf<String?>()

        assertNull(CallHoldProbe.isHeld { raw += it })

        assertEquals(listOf<String?>(null), raw)
    }

    @Test
    fun `no recorder is unknown and there is nothing to report`() {
        val raw = mutableListOf<String?>()
        assertNull(CallHoldProbe.isHeld { raw += it })
        assertEquals(emptyList<String?>(), raw)
    }
}
