package com.baba.callvault.testing

import com.baba.callvault.integrations.adb.AdbPairingService
import com.baba.callvault.integrations.adb.BoundedCall
import com.baba.callvault.integrations.adb.BoundedName
import com.baba.callvault.integrations.adb.ConnectPortFinder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicBoolean

/** G04-C: every process-wide static the pairing / connect-port work added is cleared by [SharedStateReset.resetAll]. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedStateResetTest {
    @Test
    fun `resetAll clears a hung BoundedCall slot, the pairing flag and the port finder's counters`() {
        val release = AtomicBoolean(false)
        val started = CountDownLatch(1)
        try {
            // A worker that ignores the interrupt keeps its slot after the caller gave up, as a hung socket read does.
            BoundedCall.run(BoundedName.RECORDER_SETTING_READ, 50L) {
                started.countDown()
                while (!release.get()) { try { Thread.sleep(5) } catch (_: InterruptedException) { } }
                1
            }
            started.await()
            AdbPairingService.active = true
            ConnectPortFinder.onWirelessDebuggingChanged()
            assertTrue("the slot is held before the reset", BoundedCall.isRunning(BoundedName.RECORDER_SETTING_READ))

            SharedStateReset.resetAll()

            assertFalse("the hung worker's slot is freed", BoundedCall.isRunning(BoundedName.RECORDER_SETTING_READ))
            assertFalse("the pairing service is not left alive", AdbPairingService.active)
            assertEquals("the port finder's reset count starts again", 0, ConnectPortFinder.gateResets.get())
        } finally {
            release.set(true)
        }
    }
}
