/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.ParcelFileDescriptor
import com.baba.callvault.server.echo.OpeningHold
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.unmockkAll
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * BabApps #698: the session the real [RecorderServiceImpl] builds for an app call hands its opening to the very hold that
 * `readOpening` answers from, and tells it when the call was stopped. Without either the app is told "gone".
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipOpeningHoldWiringTest {

    private val service = RecorderServiceImpl("/nowhere.apk")

    @After fun tearDown() = unmockkAll()

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(owner: Any, name: String): T {
        val f = generateSequence(owner.javaClass as Class<*>?) { it.superclass }.mapNotNull { c -> c.declaredFields.firstOrNull { it.name == name } }.first()
        f.isAccessible = true
        return f.get(owner) as T
    }

    @Test(timeout = 30_000)
    fun `an app call's session has the service's own hold, and its stop starts the hold's time`() {
        val slot = field<VoipSessionSlot<VoipCaptureSession>>(service, "voipSlot")
        var session: VoipCaptureSession? = null
        val built = CountDownLatch(1)
        mockkObject(VoipAudioPolicy)
        every { VoipAudioPolicy.isArmed } returns true
        every { VoipAudioPolicy.armSnapshot } returns emptySet()
        // The session is published before it starts; the start itself ends here, for want of a phone.
        every { VoipAudioPolicy.createSink() } answers { session = slot.current; built.countDown(); null }

        assertTrue("accepted", service.startVoipRecording("opus", 24_000, mockk<ParcelFileDescriptor>(relaxed = true)))
        assertTrue("the session was built", built.await(20, TimeUnit.SECONDS))

        val hold = field<OpeningHold>(service, "openingHold")
        assertSame(hold, field(session!!, "openingHold"))
        assertEquals(0L, field<Long>(hold, "endedUpTo"))
        session!!.stop()
        assertEquals(1L, field<Long>(hold, "endedUpTo"))
    }
}
