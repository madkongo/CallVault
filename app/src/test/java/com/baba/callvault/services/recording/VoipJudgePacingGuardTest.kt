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
    private val clock = File(GuardKit.mainRoot, "services/recording/VoipJudgeClock.kt").readText()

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

    /** Any direct post of the confirm: it would bypass the clock (and so the pacer and the pull's bookkeeping). */
    private fun directConfirmPosts(source: String): List<String> =
        Regex("""\b(postDelayed|post|postAtTime)\(\s*normalConfirmRunnable""").findAll(source).map { it.value }.toList()

    @Test
    fun noSlowJudgeIsPostedAtTheFlatWaitAndEveryConfirmPostGoesThroughTheClock() {
        assertEquals(emptyList<String>(), flatSlowPosts(detector))
        assertEquals("the detector posts the confirm only through its judge clock", emptyList<String>(), directConfirmPosts(detector))
        assertEquals("the clock is the one place that posts it with a delay", 1, Regex("""postDelayed\(""").findAll(clock).count())
        assertEquals(emptyList<String>(), Regex("""\.post\(|postAtTime""").findAll(clock).map { it.value }.toList())
        assertTrue(flatSlowPosts("handler.postDelayed(normalConfirmRunnable, VoipNormalModePolicy.JUDGE_SLOW_RETRY_MS)").isNotEmpty())
        assertTrue(directConfirmPosts("handler.post(normalConfirmRunnable)").isNotEmpty())
        assertTrue(directConfirmPosts("handler.postDelayed(normalConfirmRunnable, 5)").isNotEmpty())
        assertTrue("every slow wait is the pacer's", File(GuardKit.mainRoot, "services/recording/VoipJudgeDriver.kt").readText().contains("Policy.afterSlowJudge("))
    }

    @Test
    fun theReconnectHookIsCalledRightAfterTheStartRecoveryHandOver() {
        assertTrue(hookAfterRecovery(application))
        assertFalse(hookAfterRecovery("VoipJudgePull.hostConnected()\nVoipStartRecovery.recorderConnected()\nBatteryAllowList.requestPass"))
        assertFalse(hookAfterRecovery("VoipStartRecovery.recorderConnected()\nBatteryAllowList.requestPass\nVoipJudgePull.hostConnected()"))
    }

    @Test
    fun theDetectorSetsAndClearsTheHookWithItsOwnLifetime() {
        assertTrue(Regex("""VoipJudgePull\.onHostConnected\s*=\s*hostBackHook""").containsMatchIn(detector))
        assertTrue("the hook is a stored lambda, cleared only when still this detector's", Regex("""hostBackHook:\s*\(\)\s*->\s*Unit\s*=\s*\{""").containsMatchIn(detector))
        assertTrue(Regex("""VoipJudgePull\.clearIfMine\(hostBackHook\)""").containsMatchIn(detector))
        assertTrue("never cleared unconditionally", !Regex("""VoipJudgePull\.onHostConnected\s*=\s*null""").containsMatchIn(detector))
    }

    @Test
    fun theDetectorCountsTheUnprovenPairOncePerCandidate() {
        assertTrue(detector.contains("judgeMemo.mayNotePair()"))
        assertTrue(detector.contains("judgeMemo.pairWasNoted("))
        assertTrue("every candidate starts a fresh memo", File(GuardKit.mainRoot, "services/recording/VoipJudgeCandidate.kt").readText().contains("val judgeMemo = VoipJudgeLookup.CandidateMemo()"))
    }

    @Test
    fun theLiveReadHasItsOwnBoundedNameAndTheDetectorNeverCallsTheRecorderForItDirectly() {
        assertTrue(reader.contains("BoundedName.JUDGE_LIVE_READ"))
        assertTrue("the dump fallback is bounded under its own name", reader.contains("BoundedName.JUDGE_DUMP"))
        val dumpUse = reader.indexOf("BoundedName.JUDGE_DUMP")
        assertEquals("one dump call, inside the bounded call", 1, Regex("""diagnosticDump\(""").findAll(reader).count())
        assertTrue(dumpUse in 0 until reader.indexOf("diagnosticDump(") && reader.indexOf("diagnosticDump(") - dumpUse < 300)
        assertFalse("the judge must not share the identity read's slot", reader.contains("CAND_REFLECT"))
        assertFalse(detector.contains("voipCallCandidates"))
        assertFalse(detector.contains("diagnosticDump(\"voip_owners\""))
    }
}
