package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.MicOpHealPolicy.Decision
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** A heal refused for lack of a way back waits for one, instead of being forgotten 8 s after the call. */
class MicOpHealPendingTest {

    @Test
    fun a_pending_check_is_taken_once_by_the_next_trigger() {
        val p = MicOpHealPolicy.Pending()
        assertFalse(p.isPending)
        assertNull(p.take())
        p.set(CheckAfter.CARRIER_RECORDING)
        assertTrue(p.isPending)
        assertEquals(CheckAfter.CARRIER_RECORDING, p.take())
        // Taken: a second trigger finds nothing, so Wi-Fi flapping does not pile up re-runs.
        assertFalse(p.isPending)
        assertNull(p.take())
    }

    @Test
    fun a_rerun_that_fails_again_goes_back_to_pending() {
        val p = MicOpHealPolicy.Pending()
        p.set(CheckAfter.VOIP_RECORDING)
        val what = p.take()!!
        val kind = MicOpHealPolicy.FailureKind.SUCCESSOR_DID_NOT_START
        if (MicOpHealPolicy.staysPending(kind)) p.set(what)
        assertTrue(p.isPending)
        p.take()
        assertFalse(p.isPending)
    }
}
