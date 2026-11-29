/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.transcripts

import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test

/**
 * The hand-off point between the app-side encoder and the post-call collection.
 *
 * Its whole job is to be single-call scoped. A value that outlived its recording would attach one
 * call's speaker turns to the next one's transcript — labelling the wrong conversation, and doing it
 * silently, which is worse than not labelling at all.
 */
class CapturedSpeakerTurnsTest {

    private val callA = 101L
    private val callB = 102L

    @Before
    fun reset() {
        CapturedSpeakerTurns.clear(callA)
        CapturedSpeakerTurns.clear(callB)
    }

    @Test
    fun `hands over what the capture published`() {
        CapturedSpeakerTurns.publish(callA, "0:A;1200:B")

        assertEquals("0:A;1200:B", CapturedSpeakerTurns.take(callA))
    }

    @Test
    fun `forgets the turns once they are taken`() {
        // The next recording must not inherit them.
        CapturedSpeakerTurns.publish(callA, "0:A")
        CapturedSpeakerTurns.take(callA)

        assertEquals("", CapturedSpeakerTurns.take(callA))
    }

    @Test
    fun `reports nothing when no capture published anything`() {
        assertEquals("", CapturedSpeakerTurns.take(callA))
    }

    @Test
    fun `a thrown-away capture's turns are cleared`() {
        // The path that matters: a call whose encoder never reached its publish — a crash, a mono
        // capture, a daemon death — must not be given the previous call's turns.
        CapturedSpeakerTurns.publish(callA, "0:A;900:B")
        CapturedSpeakerTurns.clear(callA)

        assertEquals("", CapturedSpeakerTurns.take(callA))
    }
}
