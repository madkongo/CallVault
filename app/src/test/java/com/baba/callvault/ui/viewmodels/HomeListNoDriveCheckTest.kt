/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * G16 §3.1 (N2-127, #373, BabApps #446), `HomeListNoDriveCheckTest`: Home's list pass no longer runs the Drive presence check inline
 * (it opened Drive documents in the app's own process on the list path); it only enqueues [com.baba.callvault.data.recordings
 * .DrivePresenceWorker]. Pull-to-refresh enqueues the pass now and no longer waits for it. The retention sweep enqueues too.
 *
 * A source check of the two function bodies: HomeViewModel needs the whole app graph and no JVM test constructs it.
 */
class HomeListNoDriveCheckTest {

    private val home = File("src/main/java/com/baba/callvault/ui/viewmodels/HomeViewModel.kt").readText()
    private val retention = File("src/main/java/com/baba/callvault/system/storage/RetentionSweepWorker.kt").readText()

    /** The body of `fun <name>(` up to its matching closing brace. */
    private fun body(src: String, name: String): String {
        val start = Regex("""fun $name\(""").find(src)!!.range.first
        val open = src.indexOf('{', start)
        var depth = 0
        for (i in open until src.length) {
            if (src[i] == '{') depth++ else if (src[i] == '}') { depth--; if (depth == 0) return src.substring(open, i + 1) }
        }
        error("unbalanced $name")
    }

    private val inlineCheck = Regex("""DriveCatalogRepair\.(forgetDeleted|presence)|DrivePresencePass\(""")

    @Test
    fun `startListPass does not run the Drive check, it only enqueues the worker when due`() {
        val b = body(home, "startListPass")
        assertFalse(b, inlineCheck.containsMatchIn(b))
        assertTrue(b.contains("DrivePresenceWorker.enqueueIfDue("))
    }

    @Test
    fun `pull-to-refresh enqueues the pass now and does not wait for it`() {
        val b = body(home, "pullToRefresh")
        assertFalse(inlineCheck.containsMatchIn(b))
        assertTrue(b.contains("DrivePresenceWorker.enqueueNow("))
        assertFalse("no wait on a Drive check", b.contains("driveCheck"))
    }

    @Test
    fun `the retention sweep enqueues the pass instead of running it`() {
        assertFalse(inlineCheck.containsMatchIn(retention))
        assertTrue(retention.contains("DrivePresenceWorker.enqueueIfDue("))
    }
}
