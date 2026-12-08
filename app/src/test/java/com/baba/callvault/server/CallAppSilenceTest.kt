/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import com.baba.callvault.server.VoipCallCandidates.RawCap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #545 S1-M4: after a mic re-take (and for the stale-mute probe) the call app's silenced flag was read from a full `dumpsys audio`. The binder's
 * recording configurations carry the same flag; the dump is taken only when the binder cannot say, or when the call app IS silenced and the evidence line
 * needs the dump's event order (who started first) and package name. Each scenario runs the old dump-only read and the new read and compares the answers.
 */
class CallAppSilenceTest {
    private val uid = 10417
    private fun dumpOf(silenced: Boolean?, u: Int = uid): String = when (silenced) {
        null -> "RecordingActivityMonitor:\n"
        else -> "RecordingActivityMonitor:\n  rec start riid:7 uid:$u session:5 src:VOICE_COMMUNICATION ${if (silenced) "silenced" else "not silenced"} pack:org.example.app\n"
    }

    private class Counter { var dumps = 0; var binders = 0 }

    /** The code as it was: one dump per ask, nothing else. */
    private fun oldLive(dump: String?): Boolean? = dump?.let { d -> MicYield.callAppState(d, uid)?.let { !it.silenced } ?: false }

    private fun newLive(c: Counter, caps: List<RawCap>?, dump: String?): Boolean? =
        CallAppSilence.liveNotSilenced(uid, { c.binders++; caps }, { c.dumps++; dump })

    @Test fun `stale-mute probe gives the same answer as the dump in every situation, with no dump when the binder answers`() {
        val cases = listOf(
            Triple(listOf(RawCap(uid, 7, false, true)), dumpOf(false), true),
            Triple(listOf(RawCap(uid, 7, true, true)), dumpOf(true), false),
            Triple(listOf(RawCap(10999, 7, false, true)), dumpOf(null), false),
            Triple(emptyList<RawCap>(), dumpOf(null), false),
            Triple(listOf(RawCap(uid, 7, false, false)), dumpOf(null), false), // paused: not live, as a stopped capture is in the dump
        )
        for ((caps, dump, expected) in cases) {
            val c = Counter()
            assertEquals(expected, oldLive(dump))
            assertEquals(expected, newLive(c, caps, dump))
            // a capture found by the binder needs no dump; an empty or short list is not proof of "none", so the dump confirms it
            val found = caps.any { it.uid == uid && it.active != false }
            assertEquals("$caps", if (found) 0 else 1, c.dumps)
        }
    }

    @Test fun `an unreadable or unsure binder falls back to the dump, and gives the dump's answer`() {
        for ((caps, dump) in listOf(null to dumpOf(false), listOf(RawCap(uid, 7, null, true)) to dumpOf(true), null to null)) {
            val c = Counter()
            assertEquals(oldLive(dump), newLive(c, caps, dump)); assertEquals(1, c.dumps)
        }
    }

    @Test fun `the contention look settles on the binder only when the call app is found and not silenced, and keeps its source`() {
        val c = Counter()
        val look = CallAppSilence.look(uid, 3, { c.binders++; listOf(RawCap(uid, 7, false, true)) }, { c.dumps++; dumpOf(false) })
        assertEquals(CallAppSilence.Verdict.NOT_SILENCED, look.settledBy); assertEquals(7, look.source); assertEquals(0, c.dumps)
    }

    @Test fun `an empty, short or other-uid list is not proof of no capture, the dump confirms`() {
        for (caps in listOf(emptyList(), listOf(RawCap(10999, 7, true, true)))) {
            val c = Counter()
            val look = CallAppSilence.look(uid, 3, { c.binders++; caps }, { c.dumps++; dumpOf(true) })
            assertNull(look.settledBy); assertEquals(1, c.dumps); assertEquals(true, look.state?.silenced)
        }
    }

    @Test fun `a silenced call app takes the dump, whose state carries the order the evidence needs`() {
        val c = Counter()
        val look = CallAppSilence.look(uid, 3, { c.binders++; listOf(RawCap(uid, 7, true, true)) }, { c.dumps++; dumpOf(true) })
        assertEquals(1, c.dumps); assertEquals(true, look.state?.silenced); assertEquals("org.example.app", look.state?.pack)
    }

    @Test fun `no uid or no binder behaves as before, the dump decides`() {
        val c = Counter()
        val noUid = CallAppSilence.look(VoipAppIdentity.UID_UNKNOWN, 3, { c.binders++; null }, { c.dumps++; dumpOf(true) })
        assertEquals(0, c.dumps); assertEquals(0, c.binders); assertNull(noUid.state); assertEquals(false, noUid.dumpRead)
        val unread = CallAppSilence.look(uid, 3, { null }, { c.dumps++; dumpOf(true) })
        assertEquals(1, c.dumps); assertEquals(true, unread.dumpRead); assertEquals(true, unread.state?.silenced)
    }
}
