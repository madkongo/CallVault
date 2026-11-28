/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.diagnostics

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G12-B (design W3-G12 §3.6, N2-111): every row of the attribution table, in both microphone sections. A root
 * recorder's open capture used to read "none belonging to CallVault … Another app is holding the microphone".
 */
class MicSectionsUidTest {

    private fun audio(uid: String) =
        "RecordActivityMonitor:\n  rec start riid:7 uid:$uid session:41 src:VOICE_CALL not silenced pack:com.example.x\n"

    private fun appops(uid: String) = "Uid $uid:\n  Package com.example.x:\n    RECORD_AUDIO (allow):\n      Running start at: +1m2s\n"

    private val table = listOf(
        Triple(RecorderUid.SHELL, "2000", "CallVault's privileged capture"),
        Triple(RecorderUid.SHELL, "0", "root: not CallVault's recorder (it runs as shell)"),
        Triple(RecorderUid.SHELL, "10123", "Another app is holding the microphone"),
        Triple(RecorderUid.ROOT, "2000", "shell: not CallVault's recorder here (it runs as root); adbd or another adb tool"),
        Triple(RecorderUid.ROOT, "0", "root: CallVault's recorder or a root daemon"),
        Triple(RecorderUid.ROOT, "10123", "Another app is holding the microphone"),
        Triple(RecorderUid.UNKNOWN, "2000", "may be CallVault's (recorder uid unknown)"),
        Triple(RecorderUid.UNKNOWN, "0", "may be CallVault's (recorder uid unknown)"),
        Triple(RecorderUid.UNKNOWN, "10123", "Another app is holding the microphone"),
    )

    @Test
    fun theRecordActivitySectionFollowsTheTable() {
        for ((recorder, uid, words) in table) {
            val out = RecordActivityReport.render(audio(uid), recorder)
            assertTrue("$recorder/$uid: $out", out.contains(words))
            if (uid == "0" || uid == "2000") assertFalse("$recorder/$uid said another app: $out", out.contains("Another app"))
        }
    }

    @Test
    fun theMicOpSectionFollowsTheTable() {
        for ((recorder, uid, words) in table) {
            val expected = if (recorder == RecorderUid.SHELL && uid == "2000") MicOpReport.SHELL_HOLDER else words
            val out = MicOpReport.render(appops(uid), recorder)
            assertTrue("$recorder/$uid: $out", out.contains(expected))
            if (uid == "0" || uid == "2000") assertFalse("$recorder/$uid said another app: $out", out.contains("Another app"))
        }
    }
}
