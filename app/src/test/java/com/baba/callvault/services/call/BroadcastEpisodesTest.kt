/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.telephony.TelephonyManager.CALL_STATE_IDLE
import android.telephony.TelephonyManager.CALL_STATE_OFFHOOK
import android.telephony.TelephonyManager.CALL_STATE_RINGING
import com.baba.callvault.services.call.BroadcastEpisodes.Verdict
import org.junit.Assert.assertEquals
import org.junit.Test

/** #265 / H3 / L1 (G03 §3.2): a broadcast's number is attached only with proof it is this call's. */
class BroadcastEpisodesTest {

    private val n = "+972500000000"

    /** A process that has seen IDLE on both streams, as after the first call end in the window. */
    private fun synced() = BroadcastEpisodes().apply {
        onListener(CALL_STATE_IDLE, 0)
        onBroadcast(CALL_STATE_IDLE, null, 0)
    }

    @Test fun `same episode and phase within 10 s is attached`() {
        val e = synced()
        e.onListener(CALL_STATE_RINGING, 1_000)
        assertEquals(Verdict.Ignore(null), e.onBroadcast(CALL_STATE_RINGING, null, 1_100)) // the double broadcast's first half
        assertEquals(Verdict.Attach(n), e.onBroadcast(CALL_STATE_RINGING, n, 1_200))
    }

    @Test fun `after 10 s it is ignored (age)`() {
        val e = synced()
        e.onListener(CALL_STATE_RINGING, 1_000)
        assertEquals(Verdict.Ignore(BroadcastEpisodes.FailedCheck.AGE), e.onBroadcast(CALL_STATE_RINGING, n, 1_000 + BroadcastEpisodes.MAX_AGE_MS + 1))
    }

    @Test fun `a late broadcast from the previous call is ignored (episode)`() {
        val e = synced()
        // Call 1 rings and ends on the listener; its broadcasts are stuck in the post-boot queue.
        e.onListener(CALL_STATE_RINGING, 1_000)
        e.onListener(CALL_STATE_IDLE, 5_000)
        // Call 2 rings.
        e.onListener(CALL_STATE_RINGING, 6_000)
        // Call 1's ring broadcast finally arrives, while call 2 rings: the receiver counts it as episode 1, the
        // listener is on episode 2, so call 1's number is never given to call 2.
        assertEquals(Verdict.Ignore(BroadcastEpisodes.FailedCheck.EPISODE), e.onBroadcast(CALL_STATE_RINGING, "+972511111111", 6_100))
    }

    @Test fun `a ringing broadcast during an answered call is ignored (call waiting)`() {
        val e = synced()
        e.onListener(CALL_STATE_OFFHOOK, 1_000)
        e.onBroadcast(CALL_STATE_OFFHOOK, null, 1_050)
        assertEquals(Verdict.Ignore(BroadcastEpisodes.FailedCheck.PHASE), e.onBroadcast(CALL_STATE_RINGING, "+972522222222", 2_000))
    }

    @Test fun `once a second call rang during the call, nothing more is attached in that episode`() {
        val e = synced()
        e.onListener(CALL_STATE_OFFHOOK, 1_000)
        e.onListener(CALL_STATE_RINGING, 2_000)
        e.onListener(CALL_STATE_OFFHOOK, 3_000)
        e.onBroadcast(CALL_STATE_OFFHOOK, null, 3_050)
        assertEquals(Verdict.Ignore(BroadcastEpisodes.FailedCheck.WAITING_CALL), e.onBroadcast(CALL_STATE_OFFHOOK, n, 3_100))
    }

    @Test fun `after a restart nothing is attached until both streams saw IDLE (L1)`() {
        val e = BroadcastEpisodes()
        e.onListener(CALL_STATE_RINGING, 1_000) // registered mid-call: the first state is not IDLE
        assertEquals(Verdict.Ignore(BroadcastEpisodes.FailedCheck.NOT_SYNCED), e.onBroadcast(CALL_STATE_RINGING, n, 1_100))
        e.onListener(CALL_STATE_IDLE, 2_000)
        e.onListener(CALL_STATE_RINGING, 3_000)
        // The listener is synced now, the receiver is not (it never saw IDLE).
        assertEquals(Verdict.Ignore(BroadcastEpisodes.FailedCheck.NOT_SYNCED), e.onBroadcast(CALL_STATE_RINGING, n, 3_100))
    }

    @Test fun `a lost broadcast makes the counts drift and fails safe`() {
        val e = synced()
        e.onListener(CALL_STATE_RINGING, 1_000)
        e.onListener(CALL_STATE_IDLE, 2_000) // call 1: the receiver got none of its broadcasts
        e.onListener(CALL_STATE_RINGING, 3_000)
        assertEquals(Verdict.Ignore(BroadcastEpisodes.FailedCheck.EPISODE), e.onBroadcast(CALL_STATE_RINGING, n, 3_100))
    }

    @Test fun `a withheld or missing number is never attached and needs no line`() {
        val e = synced()
        e.onListener(CALL_STATE_RINGING, 1_000)
        assertEquals(Verdict.Ignore(null), e.onBroadcast(CALL_STATE_RINGING, "", 1_100))
    }

    @Test fun `reset at the window end forgets both counts`() {
        val e = synced()
        e.onListener(CALL_STATE_RINGING, 1_000)
        e.reset()
        e.onListener(CALL_STATE_RINGING, 1_100)
        assertEquals(Verdict.Ignore(BroadcastEpisodes.FailedCheck.NOT_SYNCED), e.onBroadcast(CALL_STATE_RINGING, n, 1_200))
    }

    // --- r2 B1-1: realistic boot states. The listener's FIRST callback is the authority (brief-check item 2). ------

    @Test fun `boot with no IDLE broadcast, listener first reads IDLE, the first call's number is attached`() {
        val e = BroadcastEpisodes()
        e.onListener(CALL_STATE_IDLE, 0)            // registration delivers the current state: IDLE
        e.onListener(CALL_STATE_RINGING, 1_000)     // call 1; no IDLE broadcast ever arrived
        assertEquals(Verdict.Ignore(null), e.onBroadcast(CALL_STATE_RINGING, null, 1_050))
        assertEquals(Verdict.Attach(n), e.onBroadcast(CALL_STATE_RINGING, n, 1_100))
    }

    @Test fun `boot with no IDLE broadcast, the second call is attached too`() {
        val e = BroadcastEpisodes()
        e.onListener(CALL_STATE_IDLE, 0)
        e.onListener(CALL_STATE_RINGING, 1_000)
        e.onBroadcast(CALL_STATE_RINGING, n, 1_100)
        e.onListener(CALL_STATE_IDLE, 5_000)
        e.onBroadcast(CALL_STATE_IDLE, null, 5_100)
        e.onListener(CALL_STATE_RINGING, 9_000)
        assertEquals(Verdict.Attach("+972511111111"), e.onBroadcast(CALL_STATE_RINGING, "+972511111111", 9_100))
    }

    @Test fun `registered mid-call (first state RINGING), nothing attaches until a real IDLE on both streams`() {
        val e = BroadcastEpisodes()
        e.onListener(CALL_STATE_RINGING, 0)
        assertEquals(Verdict.Ignore(BroadcastEpisodes.FailedCheck.NOT_SYNCED), e.onBroadcast(CALL_STATE_RINGING, n, 100))
        e.onListener(CALL_STATE_IDLE, 5_000)
        e.onBroadcast(CALL_STATE_IDLE, null, 5_100)
        e.onListener(CALL_STATE_RINGING, 9_000)
        assertEquals(Verdict.Attach("+972511111111"), e.onBroadcast(CALL_STATE_RINGING, "+972511111111", 9_100))
    }

    @Test fun `a stale RINGING from before the boot sync, arriving while idle, is not attached`() {
        val e = BroadcastEpisodes()
        e.onListener(CALL_STATE_IDLE, 0)
        // Counted as the broadcast stream's episode 1 while the listener is still idle at 0: the counts differ.
        assertEquals(Verdict.Ignore(BroadcastEpisodes.FailedCheck.EPISODE), e.onBroadcast(CALL_STATE_RINGING, "+972599999999", 2_000))
    }

    @Test fun `a stale RINGING arriving more than 10 s into the next ring is not attached (age)`() {
        val e = BroadcastEpisodes()
        e.onListener(CALL_STATE_IDLE, 0)
        e.onListener(CALL_STATE_RINGING, 1_000)
        assertEquals(Verdict.Ignore(BroadcastEpisodes.FailedCheck.AGE), e.onBroadcast(CALL_STATE_RINGING, "+972599999999", 1_000 + BroadcastEpisodes.MAX_AGE_MS + 1))
    }

    @Test fun `a number arriving after the call ended is never attached (after STOP)`() {
        val e = synced()
        e.onListener(CALL_STATE_OFFHOOK, 1_000)
        e.onBroadcast(CALL_STATE_OFFHOOK, null, 1_050)
        e.onListener(CALL_STATE_IDLE, 9_000)
        assertEquals(Verdict.Ignore(BroadcastEpisodes.FailedCheck.PHASE), e.onBroadcast(CALL_STATE_OFFHOOK, n, 9_500))
    }

    @Test fun `the offhook number of an answered call is attached in the same episode`() {
        val e = synced()
        e.onListener(CALL_STATE_RINGING, 1_000)
        e.onBroadcast(CALL_STATE_RINGING, null, 1_050)
        e.onListener(CALL_STATE_OFFHOOK, 4_000)
        assertEquals(Verdict.Attach(n), e.onBroadcast(CALL_STATE_OFFHOOK, n, 4_200))
    }
}
