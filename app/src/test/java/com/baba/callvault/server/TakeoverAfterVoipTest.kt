package com.baba.callvault.server

import io.mockk.mockk
import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * G02-D2 round 2, H2: the takeover refuses for an app-call capture that is ACTIVE, not for one that merely finished. `VoipSessionSlot.current`
 * keeps a finished session on purpose (`voipFarPartyHeard` reads it after the stop), so "a session object exists" is true for ever after the
 * first WhatsApp or Telegram recording. This goes through the real [RecorderServiceImpl] wiring, not through a fake [TakeoverDeps].
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class TakeoverAfterVoipTest {
    private val service = RecorderServiceImpl("/nowhere.apk")

    @Suppress("UNCHECKED_CAST")
    private fun <T> field(owner: Any, name: String): T {
        val f = generateSequence(owner.javaClass as Class<*>?) { it.superclass }.mapNotNull { c -> c.declaredFields.firstOrNull { it.name == name } }.first()
        f.isAccessible = true
        return f.get(owner) as T
    }

    private fun deps(): TakeoverDeps = field(field<Any>(service, "takeover"), "deps")
    private fun slot(): VoipSessionSlot<VoipCaptureSession> = field(service, "voipSlot")
    private fun recordingActive(): AtomicBoolean = field(service, "recordingActive")

    @Test(timeout = 20_000)
    fun `a finished app-call recording does not count as an app-call capture`() {
        slot().publishThenStart(mockk<VoipCaptureSession>(relaxed = true)) {} // the session stays published after its stop
        recordingActive().set(false) // the stop cleared the latch
        assertFalse("a finished session is not a running capture", deps().hasVoipSession())
    }

    @Test(timeout = 20_000)
    fun `a running or starting app-call capture still counts`() {
        recordingActive().set(true)
        slot().beginStart() // accepted, the session is being built
        assertTrue("starting", deps().hasVoipSession())
        slot().publishThenStart(mockk<VoipCaptureSession>(relaxed = true)) {}
        assertTrue("running", deps().hasVoipSession())
    }

    @Test(timeout = 20_000)
    fun `no app call at all is no app-call capture`() {
        assertFalse(deps().hasVoipSession())
    }
}
