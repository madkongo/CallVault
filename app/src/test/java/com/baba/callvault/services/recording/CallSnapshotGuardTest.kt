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
    fun the_late_capable_steps_read_the_unified_call_snapshot_not_the_live_fields() {
        for (fn in listOf("notifyEmptyCapture", "warnIfCutShortByFullStorage", "reportCarrierLevels", "reportMixOutcome", "reportNoFile", "routeFinished", "routeNormally")) {
            val live = body(fn)
                .replace("mix.lost(daemonLossNotified)", "")      // the snapshot's own fallback for a path that cannot run late
                .replace("mix.neverStarted(captureNeverStartedNotified)", "")
                .replace("= daemonLossNotified", "")               // a parameter default, overridden by every late caller
            assertTrue("$fn reads a live per-call field", "daemonLossNotified" !in live && "captureNeverStartedNotified" !in live)
        }
    }

    @Test
    fun the_snapshot_and_the_capture_levels_are_taken_at_release_time_before_the_late_lambda() {
        val mix = source.indexOf("val mix = MixResult(")
        val levels = source.indexOf("CapturedCaptureLevels.take()")
        val lambda = source.indexOf("val afterRelease: () -> Unit")
        assertTrue(mix > 0 && levels > 0 && lambda > 0)
        assertTrue("MixResult (snapshot) must be built before the late lambda", mix < lambda)
        assertTrue("the levels must be taken before the late lambda, or a call started while saving could have them taken", levels < lambda)
        assertTrue("one snapshot only", !source.contains("CallSnapshot("))
    }
}
