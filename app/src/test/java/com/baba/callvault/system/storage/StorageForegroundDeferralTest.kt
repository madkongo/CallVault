/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.utils.ForegroundPromotion
import com.baba.callvault.utils.PromotionDeferred
import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #576 round 5 (A4, A6): the workers that carry on without the foreground when their promotion is deferred (retention, the Drive
 * sweep, the Drive catch-up) say a deferral as one, never as a refusal or a failure to show, and never end or retry because of it.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class StorageForegroundDeferralTest {

    @get:Rule val isolatedDb = IsolatedDbRule()

    @Test
    fun a_deferred_retention_promotion_is_said_as_deferred_with_its_cause_and_never_as_refused() {
        for (cause in ForegroundPromotion.DeferCause.entries) {
            val line = RetentionSweepWorker.foregroundOutcomeLine(Result.failure(PromotionDeferred(cause))).render()

            assertTrue(line, line.contains("deferred"))
            assertTrue("T22: the cause is not said: $line", line.contains("cause=${cause.name}"))
            assertFalse(line, line.contains("refused"))
        }
    }

    @Test
    fun a_refused_retention_promotion_is_still_said_as_refused() {
        val line = RetentionSweepWorker.foregroundOutcomeLine(Result.failure(IllegalStateException("refused by the system"))).render()

        assertTrue(line, line.startsWith("refused ("))
    }

    @Test
    fun a_deferred_sweep_notice_is_said_as_deferred_for_both_notices() {
        for (kind in SyncSweepWorker.Companion.NoticeKind.entries) {
            for (cause in ForegroundPromotion.DeferCause.entries) {
                val line = SyncSweepWorker.notShownLine(PromotionDeferred(cause), kind).render()

                assertTrue(line, line.contains("its foreground start was deferred"))
                assertTrue("T22: the cause is not said: $line", line.contains("cause=${cause.name}"))
                assertTrue(line, line.contains(kind.name))
                assertFalse(line, line.contains("could not be shown"))
            }
        }
    }

    @Test
    fun a_refused_sweep_notice_is_still_said_as_not_shown() {
        val line = SyncSweepWorker.notShownLine(IllegalStateException("refused by the system"), SyncSweepWorker.Companion.NoticeKind.COPY).render()

        assertTrue(line, line.contains("copy notification could not be shown"))
    }

    @Test
    fun the_workers_that_carry_on_never_end_or_retry_on_a_failed_promotion() {
        val root = listOf(File("."), File("app")).first { File(it, "src/main/java/com/baba/callvault").isDirectory }
        val storage = File(root, "src/main/java/com/baba/callvault/system/storage")
        // The catch-up's promotion is its first-proof hook, a Unit lambda: its outcome cannot end the run.
        val catchUp = File(storage, "DriveCatchUpWorker.kt").readText()
        assertTrue(catchUp.contains("onFirstProof = { promotion.promote("))
        assertTrue(catchUp.contains("onFirstProof: suspend () -> Unit"))
        // The sweep and retention only write a line on a failed promotion.
        val sweep = File(storage, "SyncSweepWorker.kt").readText()
        assertFalse(sweep.contains("isDeferredPromotion()) return"))
        val retention = File(storage, "RetentionSweepWorker.kt").readText()
        assertFalse(retention.contains("isDeferredPromotion()) return"))
    }
}
