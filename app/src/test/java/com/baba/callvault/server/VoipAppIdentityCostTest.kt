/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #545 S1-H4: the identity retry used to run the full `dumpsys audio` on every 150 ms pass (about 8 per attempt). The binder is the retried read; the dump
 * runs once per attempt (plus one last look at the end of the budget whenever the binder found nothing).
 */
class VoipAppIdentityCostTest {
    private val ownerDump = "  mAudioModeOwner: AudioModeInfo: mMode=MODE_IN_COMMUNICATION, mPid=1, mUid=10304"
    private val trackDump = "  AudioPlaybackConfiguration piid:1 u/pid:10417/9 state:started attr:AudioAttributes: usage=USAGE_VOICE_COMMUNICATION content=0"

    /** A fake clock and the sources of one attempt: [binder] answers per pass number (1-based), [dump] per dump number. */
    private class Env(val binder: (Int) -> Int?, val dump: (Int) -> String?) {
        var now = 0L; var passes = 0; var dumps = 0
        fun run(skip: Set<Int> = emptySet()): Int = VoipAppIdentity.resolve(
            skip,
            binder = { passes++; binder(passes) ?: throw IllegalStateException("binder unavailable") },
            dump = { dumps++; dump(dumps) },
            nowMs = { now },
            sleepMs = { now += it },
        )
    }

    /** The code as it was before S1-H4, kept as the reference the same event sequences are compared against: a dump on every pass. */
    private fun oldDecision(binder: (Int) -> Int?, dump: (Int) -> String?): Pair<Int, Int> {
        var now = 0L; var pass = 0; var dumps = 0
        while (true) {
            pass++
            val b = binder(pass)
            if (b != null && b != VoipAppIdentity.UID_UNKNOWN) return b to dumps
            dumps++
            val d = dump(dumps).orEmpty()
            if (d.isNotEmpty()) {
                val o = VoipAppIdentity.parseModeOwnerUid(d)
                if (o != VoipAppIdentity.UID_UNKNOWN) return o to dumps
                val t = VoipAppIdentity.parseVoiceCommUid(d)
                if (t != VoipAppIdentity.UID_UNKNOWN) return t to dumps
            }
            if (now >= 1_200L) return VoipAppIdentity.UID_UNKNOWN to dumps
            now += 150L
        }
    }

    @Test fun `binder answers on the first pass, no dump at all`() {
        val e = Env({ 10304 }, { null })
        assertEquals(10304, e.run()); assertEquals(0, e.dumps)
    }

    @Test fun `mode owner in the first dump answers at once, same uid as before, one dump`() {
        val e = Env({ -1 }, { ownerDump })
        val (oldUid, oldDumps) = oldDecision({ -1 }, { ownerDump })
        assertEquals(oldUid, e.run()); assertEquals(1, oldDumps + 0); assertEquals(1, e.dumps); assertEquals(0L, e.now)
    }

    @Test fun `track that reaches the binder on pass 4 gives the same uid with one dump instead of four`() {
        val b: (Int) -> Int? = { if (it >= 4) 10417 else -1 }
        val d: (Int) -> String? = { "nothing here" }
        val (oldUid, oldDumps) = oldDecision(b, d)
        val e = Env(b, d)
        assertEquals(oldUid, e.run()); assertEquals(3, oldDumps); assertEquals(1, e.dumps)
    }

    @Test fun `nothing ever found is unknown with two dumps (first pass and the last look) instead of nine`() {
        val b: (Int) -> Int? = { -1 }
        val d: (Int) -> String? = { "" }
        val (oldUid, oldDumps) = oldDecision(b, d)
        val e = Env(b, d)
        assertEquals(oldUid, e.run()); assertEquals(VoipAppIdentity.UID_UNKNOWN, oldUid)
        assertTrue("old $oldDumps", oldDumps >= 8); assertEquals(2, e.dumps)
    }

    @Test fun `binder unavailable for the whole attempt keeps the dump as the only source, at most twice`() {
        // The playback track shows in the dump only from the 3rd look on (as it would after a few 150 ms); the old loop found it, the new one still does at the end of the budget.
        val d: (Int) -> String? = { n -> if (n >= 3) trackDump else "idle" }
        val (oldUid, _) = oldDecision({ null }, d)
        val e = Env({ null }, { n -> if (n >= 2) trackDump else "idle" })
        assertEquals(10417, oldUid)
        assertEquals(10417, e.run()); assertTrue(e.dumps <= 2)
    }

    @Test fun `a binder that answers but finds nothing still gets the last dump look, so a late owner is found as before`() {
        val d: (Int) -> String? = { n -> if (n >= 2) ownerDump else "idle" }
        val (oldUid, _) = oldDecision({ -1 }, { n -> if (n >= 4) ownerDump else "idle" })
        val e = Env({ -1 }, d)
        assertEquals(oldUid, e.run()); assertEquals(2, e.dumps)
    }

    @Test fun `a skipped mode owner does not hide the playback track behind it`() {
        val both = ownerDump + "\n" + trackDump
        val e = Env({ -1 }, { both })
        assertEquals(10417, e.run(skip = setOf(10304))); assertEquals(1, e.dumps)
    }
}
