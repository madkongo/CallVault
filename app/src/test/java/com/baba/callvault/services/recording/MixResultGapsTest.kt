package com.baba.callvault.services.recording

import com.baba.callvault.data.health.CapturedGap
import com.baba.callvault.data.health.CapturedGaps
import com.baba.callvault.guards.GuardKit
import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G02-D2 round 2, H3: the takeover's gaps travel from the encoder to the details file keyed by the capture session, and a late encoder's list
 * reaches its own call and no other.
 */
class MixResultGapsTest {
    private val session = 9_001L
    private val gaps = listOf(CapturedGap(61_500L, 2_400L))

    @After fun clear() { CapturedGaps.clear(session); CapturedGaps.clear(session + 1) }

    @Test(timeout = 20_000)
    fun `gaps taken at the stop are the call's, and the holder is empty after`() {
        CapturedGaps.publish(session, gaps)
        val mix = MixResult(appCallMix = false, farHeard = null, gaps = CapturedGaps.take(session), captureSessionId = session)
        assertEquals(gaps, mix.gapsNow())
        assertTrue("taken once", CapturedGaps.take(session).isEmpty())
    }

    @Test(timeout = 20_000)
    fun `a late encoder's gaps, published after the stop, reach their own call and never another one`() {
        val mix = MixResult(appCallMix = false, farHeard = null, captureSessionId = session)
        val other = MixResult(appCallMix = false, farHeard = null, captureSessionId = session + 1)
        CapturedGaps.publish(session, gaps) // the encoder finished after the stop
        assertEquals(emptyList<CapturedGap>(), other.gapsNow())
        assertEquals(gaps, mix.gapsNow())
        assertEquals(emptyList<CapturedGap>(), mix.gapsNow())
    }

    @Test(timeout = 20_000)
    fun `a recording without a gap publishes nothing`() {
        assertEquals(emptyList<CapturedGap>(), MixResult(appCallMix = false, farHeard = null, captureSessionId = session).gapsNow())
    }

    @Test(timeout = 20_000)
    fun `the wiring - the encoder publishes the gaps, the service takes them at the stop and hands them to the details file`() {
        val encoder = GuardKit.clean(File(GuardKit.mainRoot, "services/recording/handoff/HandoffEncoder.kt").readText()).masked
        assertTrue(encoder.contains("CapturedGaps.publish("))
        val service = GuardKit.clean(File(GuardKit.mainRoot, "services/recording/RecordingForegroundService.kt").readText()).masked
        assertTrue("taken into the call's snapshot", service.contains("CapturedGaps.take(activeSession.captureSessionId)"))
        assertTrue("a discarded capture's gaps are cleared with its levels", service.contains("CapturedGaps.clear(old.captureSessionId)"))
        assertTrue("handed to the details file", service.contains("mix.gapsNow()"))
        val sidecar = GuardKit.clean(File(GuardKit.mainRoot, "system/interop/MetadataSidecar.kt").readText()).masked
        assertTrue(sidecar.contains("gaps = gaps"))
    }
}
