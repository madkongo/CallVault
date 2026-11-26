/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * BabApps #431 round 2, M7: transcripts.db has no downgrade (the destructive fallback is forbidden there). A build below schema 13
 * that opens a database a 2.5.2 build upgraded would crash on launch, so the floor is pinned and written down.
 */
class RollbackFloorTest {

    private fun src(path: String) = File(path).readText()

    @Test
    fun `the transcripts database schema is at least 13 and its exported schema exists`() {
        val version = Regex("""version\s*=\s*(\d+)""").find(src("src/main/java/com/baba/callvault/data/transcripts/db/TranscriptDatabase.kt"))!!.groupValues[1].toInt()

        assertTrue("TranscriptDatabase is at version $version; it must never go below 13 (no downgrade path)", version >= 13)
        assertTrue(File("schemas/com.baba.callvault.data.transcripts.db.TranscriptDatabase/$version.json").isFile)
    }

    @Test
    fun `the release notes say there is no downgrade`() {
        val doc = File("../docs/dev-notes/release-version-codes.md").readText()

        assertTrue(doc.contains("transcripts.db v13 has no downgrade; never ship a build below it to a user who ran 2.5.2"))
    }
}
