package com.baba.callvault.services.recording

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #410 (G9): the first call after a reboot, which some Pixels record as all zeros. */
class BootCallMarkerTest {

    @Test
    fun `a call in a new boot after one in an earlier boot is the first since boot`() {
        assertTrue(BootCallMarker.isFirstSinceBoot(storedBootCount = 41, currentBootCount = 42))
    }

    @Test
    fun `a second call in the same boot is not`() {
        assertFalse(BootCallMarker.isFirstSinceBoot(storedBootCount = 42, currentBootCount = 42))
    }

    @Test
    fun `nothing stored or an unreadable boot count is not claimed`() {
        assertFalse(BootCallMarker.isFirstSinceBoot(storedBootCount = BootCallMarker.NONE, currentBootCount = 42))
        assertFalse(BootCallMarker.isFirstSinceBoot(storedBootCount = 41, currentBootCount = BootCallMarker.NONE))
    }

    @Test
    fun `the verdict line flags the first call and carries the uptime in minutes`() {
        assertEquals("first_call_since_boot=true uptime_at_start_min=3", BootCallMarker.line(true, 3 * 60_000L + 5_000L).render())
        assertEquals("first_call_since_boot=false uptime_at_start_min=1500", BootCallMarker.line(false, 1500 * 60_000L).render())
        assertEquals("first_call_since_boot=unknown uptime_at_start_min=unknown", BootCallMarker.line(null, -1L).render())
    }
}
