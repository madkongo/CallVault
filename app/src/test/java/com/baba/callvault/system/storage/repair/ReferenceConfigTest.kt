/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.storage.repair.RepairOutcome.Result
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** The reference-file config (§3c.2): the user's newest finished CallVault `.m4a` with the same channel count, used only at the decided rate. */
class ReferenceConfigTest {
    @get:Rule val tmp = TemporaryFolder()
    private val local = "content://com.android.externalstorage.documents/document/"
    private fun row(name: String, at: Long, duration: Long? = 30L, uri: String? = local + name) =
        RecordingEntry(name, localUri = uri, lastModified = at, durationSeconds = duration, origin = RecordingOrigin.RECORDED)
    private val csd = byteArrayOf(0x11, 0x90.toByte())

    @Test
    fun `the candidates are played device-local m4a files, newest first, never a repaired copy or a saved raw`() {
        val rows = listOf(
            row("old.m4a", 1L), row("new.m4a", 9L), row("broken.m4a", 10L, duration = null), row("x.ogg", 11L),
            row("c (repaired).m4a", 12L), row("c (not playable).m4a", 13L), row("drive.m4a", 14L, uri = null),
            row("cloud.m4a", 15L, uri = "content://com.google.android.apps.docs.storage/document/c"),
        )
        assertEquals(listOf("new.m4a", "old.m4a"), ReferenceConfig.candidates(rows).map { it.displayName })
    }

    @Test
    fun `the first config with the wanted channels wins, a failed read is skipped, and at most five files are read`() {
        val rows = (1..9).map { row("r$it.m4a", it.toLong()) }
        val read = ArrayList<String>()
        val got = ReferenceConfig.pick(rows, 2) { r ->
            read += r.displayName
            when (r.displayName) { "r9.m4a" -> null; "r8.m4a" -> CutOffRepair.Config(48_000, 1, csd); else -> CutOffRepair.Config(48_000, 2, csd) }
        }
        assertEquals(listOf("r9.m4a", "r8.m4a", "r7.m4a"), read)
        assertEquals(2, got?.channels)
        val none = ArrayList<String>()
        assertNull(ReferenceConfig.pick(rows, 2) { none += it.displayName; CutOffRepair.Config(48_000, 1, csd) })
        assertEquals(ReferenceConfig.MAX_READS, none.size)
    }

    @Test
    fun `a reference at the decided rate gives its csd, one at another rate is rejected`() {
        val f48 = RepairFixtures.aac("aac_48k_stereo_ff.adts").repeat(4)
        val raw = tmp.newFile("raw.m4a").apply { writeBytes(Mp4Fixtures.cutOff(f48.payload)) }
        val seconds = f48.sizes.size * 1024L * 1000L / 48_000
        val inputs = { _: Int?, _: Long? ->
            RateFromReading.Inputs(null, null, 0L, null, null, seconds, wallNowMs = 0L, elapsedNowMs = 0L, bootNow = null, clockChangedDuringCall = false)
        }
        fun repair(ref: CutOffRepair.Config?) = FakeRepairMedia.forFixture(f48).let { m ->
            CutOffRepair(m).repair(CutOffRepair.Input(raw, null, File(tmp.root, "out${ref?.rate}.tmp"), inputs, reference = { ch -> ref?.takeIf { it.channels == ch } }))
        }
        val used = repair(CutOffRepair.Config(48_000, 2, csd))
        assertEquals(Result.REPAIRED_UNVERIFIED, used.result)
        assertEquals("reference", used.cfg)
        val rejected = repair(CutOffRepair.Config(44_100, 2, csd))
        assertEquals("candidate", rejected.cfg)
    }
}
