/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording.callwatch

import com.baba.callvault.services.recording.callwatch.CallWatchAdoptPolicy.Decision
import com.baba.callvault.services.recording.callwatch.CallWatchAdoptPolicy.Judged
import com.baba.callvault.services.recording.callwatch.CallWatchAdoptPolicy.Result
import com.baba.callvault.services.recording.callwatch.CallWatchAdoptPolicy.Why
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Design §5.7 steps 3–5 (r2 C1: judged before publish; r2 M5: held, never published, when it cannot be judged under a number rule). */
class CallWatchAdoptPolicyTest {
    private val base = mapOf("id" to "a1", "dir" to "in", "decision" to "none", "flags" to "none")

    @Test fun `facts parse only v1 lines with an id`() {
        assertEquals("a1", CallWatchAdoptPolicy.parseFacts("v=1;id=a1;dir=in;end_cause=idle\n")?.get("id"))
        assertNull(CallWatchAdoptPolicy.parseFacts("v=2;id=a1"))
        assertNull(CallWatchAdoptPolicy.parseFacts("v=1;dir=in"))
        assertNull(CallWatchAdoptPolicy.parseFacts(null))
    }

    @Test fun `an app SKIP or a discard mark deletes, whatever the judge says`() {
        assertEquals(Decision(Result.DELETE, Why.APP_SKIP), CallWatchAdoptPolicy.decide(base + ("discard" to "1"), Judged.Kept, on))
        assertEquals(Decision(Result.DELETE, Why.APP_SKIP), CallWatchAdoptPolicy.decide(base + ("decision" to "SKIP"), Judged.Kept, on))
    }

    @Test fun `C1 - an excluded call is deleted, never published, a kept one is published`() {
        assertEquals(Decision(Result.DELETE, Why.RULE), CallWatchAdoptPolicy.decide(base, Judged.Excluded, on))
        assertEquals(Decision(Result.PUBLISH, Why.KEPT), CallWatchAdoptPolicy.decide(base, Judged.Kept, on))
    }

    @Test fun `M5 - cannot judge with a number rule on is held, with none it is published`() {
        val ruled = base + ("flags" to "ask,rules_pending")
        assertEquals(Decision(Result.HOLD, Why.NO_PERMISSION), CallWatchAdoptPolicy.decide(ruled, Judged.Cannot(Why.NO_PERMISSION), on))
        assertEquals(Decision(Result.HOLD, Why.NO_ROW), CallWatchAdoptPolicy.decide(ruled, Judged.Cannot(Why.NO_ROW), on))
        assertEquals(Decision(Result.PUBLISH, Why.NO_RULE), CallWatchAdoptPolicy.decide(base, Judged.Cannot(Why.NO_ROW), on))
    }

    private val on = CallWatchAdoptPolicy.Now(recordingOn = true, numberRuleIncoming = false, numberRuleOutgoing = false)

    @Test fun `C1 - recording or phone calls switched off now, never published, held (not deleted), whatever the judge says`() {
        val off = on.copy(recordingOn = false)
        assertEquals(Decision(Result.HOLD, Why.RECORDING_OFF), CallWatchAdoptPolicy.decide(base, Judged.Kept, off))
        assertEquals(Decision(Result.HOLD, Why.RECORDING_OFF), CallWatchAdoptPolicy.decide(base, Judged.Cannot(Why.NO_ROW), off))
    }

    @Test fun `C1 - a number rule added after the arm still holds a call that cannot be judged`() {
        val ruleIn = on.copy(numberRuleIncoming = true)
        assertEquals(Decision(Result.HOLD, Why.NO_PERMISSION), CallWatchAdoptPolicy.decide(base, Judged.Cannot(Why.NO_PERMISSION), ruleIn))
        val outCall = base + ("dir" to "out")
        assertEquals(Decision(Result.PUBLISH, Why.NO_RULE), CallWatchAdoptPolicy.decide(outCall, Judged.Cannot(Why.NO_ROW), ruleIn))
        val unknownDir = base + ("dir" to "unknown")
        assertEquals(Decision(Result.HOLD, Why.NO_ROW), CallWatchAdoptPolicy.decide(unknownDir, Judged.Cannot(Why.NO_ROW), ruleIn))
    }

    @Test fun `C1 - the user's skip still deletes when recording is off`() {
        assertEquals(Decision(Result.DELETE, Why.APP_SKIP), CallWatchAdoptPolicy.decide(base + ("discard" to "1"), Judged.Kept, on.copy(recordingOn = false)))
    }
}
