/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.guards.GuardKit
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * BabApps #579 (with #586's class): the wiring that keeps the normal-mode judge's slow phase paced, scanned in the source because a
 * Robolectric run cannot see a post that bypasses the pacer. Each rule has a sample that must trip it.
 */
class VoipJudgePacingGuardTest {

    private val detector = File(GuardKit.mainRoot, "services/recording/VoipCallDetector.kt").readText()
    private val application = File(GuardKit.mainRoot, "CallVaultApplication.kt").readText()
    private val reader = File(GuardKit.mainRoot, "services/recording/VoipOwnersReader.kt").readText()

    /** A post of the confirm with the flat slow wait: it would bypass the pacer. */
    private fun flatSlowPosts(source: String): List<String> =
        Regex("""postDelayed\(\s*normalConfirmRunnable\s*,\s*VoipNormalModePolicy\.JUDGE_SLOW_RETRY_MS""").findAll(source).map { it.value }.toList()

    /** The reconnect hook must come right after the start recovery's hand-over, before anything slow in the ready step. */
    private fun hookAfterRecovery(source: String): Boolean {
        val recovery = source.indexOf("VoipStartRecovery.recorderConnected()")
        val hook = source.indexOf("VoipJudgePull.hostConnected()")
        val next = source.indexOf("BatteryAllowList.requestPass", recovery)
        return recovery in 0 until hook && hook < next
    }

    @Test
    fun noSlowJudgeIsPostedAtTheFlatWaitAndEveryConfirmPostGoesThroughOneHelper() {
        assertEquals(emptyList<String>(), flatSlowPosts(detector))
        val posts = Regex("""postDelayed\(\s*normalConfirmRunnable""").findAll(detector).count()
        assertEquals("the one scheduling helper is the only place that posts the confirm with a delay", 1, posts)
        assertTrue(flatSlowPosts("handler.postDelayed(normalConfirmRunnable, VoipNormalModePolicy.JUDGE_SLOW_RETRY_MS)").isNotEmpty())
    }

    @Test
    fun theReconnectHookIsCalledRightAfterTheStartRecoveryHandOver() {
        assertTrue(hookAfterRecovery(application))
        assertFalse(hookAfterRecovery("VoipJudgePull.hostConnected()\nVoipStartRecovery.recorderConnected()\nBatteryAllowList.requestPass"))
        assertFalse(hookAfterRecovery("VoipStartRecovery.recorderConnected()\nBatteryAllowList.requestPass\nVoipJudgePull.hostConnected()"))
    }

    @Test
    fun theDetectorSetsAndClearsTheHookWithItsOwnLifetime() {
        assertTrue(Regex("""VoipJudgePull\.onHostConnected\s*=\s*\{""").containsMatchIn(detector))
        assertTrue(Regex("""VoipJudgePull\.onHostConnected\s*=\s*null""").containsMatchIn(detector))
    }

    @Test
    fun theLiveReadHasItsOwnBoundedNameAndTheDetectorNeverCallsTheRecorderForItDirectly() {
        assertTrue(reader.contains("BoundedName.JUDGE_LIVE_READ"))
        assertFalse("the judge must not share the identity read's slot", reader.contains("CAND_REFLECT"))
        assertFalse(detector.contains("voipCallCandidates"))
        assertFalse(detector.contains("diagnosticDump(\"voip_owners\""))
    }
}
