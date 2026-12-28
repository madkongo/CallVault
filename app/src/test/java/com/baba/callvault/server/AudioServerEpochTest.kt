/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.IBinder
import io.mockk.every
import io.mockk.just
import io.mockk.mockk
import io.mockk.runs
import io.mockk.slot
import org.junit.Assert.assertEquals
import org.junit.Test

/** BabApps #579 design D21 and addendum r7a L3: the recorder's audioserver epoch, with audioserver's binder faked. */
class AudioServerEpochTest {

    private val nonce = 0x5eedL
    private var lookups = 0
    private val recipient = slot<IBinder.DeathRecipient>()

    private fun audioserver(): IBinder = mockk {
        every { linkToDeath(capture(recipient), any()) } just runs
    }

    /** The re-link runs inline and never sleeps for real. */
    private fun epoch(lookup: () -> IBinder?) = AudioServerEpoch(lookup = { lookups++; lookup() }, nonce = nonce, sleep = {}, start = { it.run() })

    @Test
    fun `the first read links to audioserver and answers deaths 0, and later reads do not look it up again`() {
        val e = epoch { audioserver() }
        assertEquals(";aepoch=5eed:0", e.field())
        assertEquals(";aepoch=5eed:0", e.field())
        assertEquals(1, lookups)
    }

    @Test
    fun `an audioserver death steps the count and the recorder links to the new audioserver`() {
        val e = epoch { audioserver() }
        e.field()
        recipient.captured.binderDied()
        assertEquals(";aepoch=5eed:1", e.field())
        recipient.captured.binderDied()
        assertEquals(";aepoch=5eed:2", e.field())
    }

    @Test
    fun `while no audioserver can be linked the answer says unlinked, and the next read tries again`() {
        var up = false
        val e = epoch { if (up) audioserver() else null }
        assertEquals(";aepoch=5eed:unlinked", e.field())
        up = true
        assertEquals(";aepoch=5eed:0", e.field())
    }

    @Test
    fun `a re-link that keeps failing gives up after 30 tries, says unlinked, and the next read tries again`() {
        var up = true
        val e = epoch { if (up) audioserver() else null }
        e.field()
        up = false
        lookups = 0
        recipient.captured.binderDied()
        assertEquals(AudioServerEpoch.RELINK_TRIES, lookups)
        assertEquals(";aepoch=5eed:unlinked", e.field())
        up = true
        assertEquals(";aepoch=5eed:1", e.field())
    }

    @Test
    fun `the epoch is stamped after the read, so an answer read across a restart carries the new epoch`() {
        val e = epoch { audioserver() }
        e.field()
        val reads = object : VoipCallCandidates.Reads {
            override fun reflect(capMs: Long): VoipCallCandidates.Reflected { recipient.captured.binderDied(); return VoipCallCandidates.Reflected(emptyList(), emptyList(), null) }
            override fun audioDump(capMs: Long): String? = null
            override fun telecomDump(capMs: Long): String? = null
            override fun nowMs(): Long = 0L
        }
        val answer = VoipJudgeRead.compose(0, 2_000, reads, epoch = e)
        assertEquals("5eed:1", answer.substringAfter(";aepoch="))
    }
    @Test fun ownersStamp() {
        val e = epoch { audioserver() }
        assertEquals("audio;aepoch=5eed:0", e.owners { "audio" })
        assertEquals(";aepoch=5eed:1", e.owners { recipient.captured.binderDied(); "stale" })
    }
}
