/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils.safelog

import com.baba.callvault.utils.ConditionNeed
import com.baba.callvault.utils.ConditionSource
import com.baba.callvault.utils.ConditionWorker
import com.baba.callvault.utils.safelog.templates.ConditionLines
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** BabApps #597 commit 3a: every run-condition line, rendered with typed arguments (design r2 §3.2-§3.5, §5 "Line"). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ConditionLinesGoldenTest {

    private val sync = Arg.code(ConditionWorker.SYNC)
    private val transcription = Arg.code(ConditionWorker.TRANSCRIPTION)

    /** No frame of ours, so the failure renders as its class alone (the guard's lines carry [Arg.failure]). */
    private fun bare(t: Throwable): Throwable = t.apply { stackTrace = emptyArray() }

    @Test
    fun `every run-condition line renders as written, with no free text`() {
        val rendered = listOf(
            SafeLine.of(ConditionLines.RUN_CONDITION_LOST, sync, Arg.code(ConditionNeed.UNMETERED), Arg.seconds(42)),
            SafeLine.of(ConditionLines.RUN_CONDITION_UNMET_AT_START, transcription, Arg.code(ConditionNeed.CHARGING)),
            SafeLine.of(ConditionLines.RUN_CONDITION_UNREAD, transcription, Arg.code(ConditionNeed.BATTERY_NOT_LOW), Arg.flag(false)),
            SafeLine.of(ConditionLines.RUN_CONDITION_POLLING, sync, Arg.code(ConditionSource.NETWORK), Arg.failure(bare(SecurityException()))),
            SafeLine.of(ConditionLines.RUN_CONDITION_REHOLD_TIMED_OUT, sync, Arg.code(ConditionNeed.CONNECTED), Arg.seconds(10)),
            SafeLine.of(ConditionLines.RUN_CONDITION_REHOLD_FAILED, transcription, Arg.code(ConditionNeed.STORAGE_NOT_LOW), Arg.failure(bare(IllegalStateException()))),
            SafeLine.of(ConditionLines.RUN_CONDITION_REHOLD_UNFINISHED, sync, Arg.code(ConditionNeed.NOT_ROAMING), Arg.failure(bare(java.util.concurrent.TimeoutException()))),
            SafeLine.of(ConditionLines.RUN_CONDITION_UNREGISTER_FAILED, sync, Arg.code(ConditionSource.BROADCASTS), Arg.failure(bare(SecurityException()))),
            SafeLine.of(ConditionLines.RUN_CONDITION_UNREGISTER_NOT_REGISTERED, sync, Arg.code(ConditionSource.NETWORK), Arg.failure(bare(IllegalArgumentException()))),
        ).map { it.render() }
        assertEquals(
            listOf(
                "SYNC: run condition UNMETERED lost after 42s; the run stops",
                "TRANSCRIPTION: run condition CHARGING not met at the start; nothing was started",
                "TRANSCRIPTION: run condition BATTERY_NOT_LOW could not be read at the start (taken as met: false); its events still decide",
                "SYNC: the NETWORK events could not be watched (SecurityException); the run reads its conditions every 10 s instead",
                "SYNC: the hold after run condition CONNECTED could not finish within 10s; the run retries on its back-off",
                "TRANSCRIPTION: the hold after run condition STORAGE_NOT_LOW failed (IllegalStateException); the run retries on its back-off",
                "SYNC: the hold after run condition NOT_ROAMING was queued, then a later step did not finish (TimeoutException); the hold stands",
                "SYNC: the BROADCASTS watch could not be removed (SecurityException); it may stay until the app's process ends",
                "SYNC: the NETWORK watch was already removed when the run ended (IllegalArgumentException); nothing stays",
            ),
            rendered,
        )
        assertEquals("one golden row per line", ConditionLines.entries.size, rendered.size)
    }
}
