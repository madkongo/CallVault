/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Fixer checklist item 6: the steps that can run after the call ended (a late handoff finish) read the daemon-loss fact from the
 * call's snapshot, never from the service's live field that a back-to-back call resets. Guards the source of the functions that
 * can run late; the service itself cannot be driven in a unit test.
 */
class CallSnapshotGuardTest {

    private val source: String = listOf(
        File("src/main/java/com/baba/callvault/services/recording/RecordingForegroundService.kt"),
        File("app/src/main/java/com/baba/callvault/services/recording/RecordingForegroundService.kt"),
    ).first { it.isFile }.readText()

    private fun body(name: String): String {
        val start = source.indexOf("private fun $name(")
        assertTrue("$name exists", start > 0)
        return source.substring(start, source.indexOf("\n    }\n", start))
    }

    @Test
    fun the_late_capable_steps_do_not_read_the_live_daemon_loss_field() {
        for (fn in listOf("notifyEmptyCapture", "warnIfCutShortByFullStorage", "reportCarrierLevels", "reportMixOutcome", "reportNoFile")) {
            assertTrue("$fn reads the live daemonLossNotified", "daemonLossNotified" !in body(fn))
        }
    }
}
