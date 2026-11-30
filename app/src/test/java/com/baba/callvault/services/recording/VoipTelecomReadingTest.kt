/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.VoipNormalModePolicy.TelecomReading
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** G03-C (§4.1 R3-3, §4.3 #325, §4.4): Telecom's word per source state, the lookup count, and the coordinator's wiring. */
class VoipTelecomReadingTest {

    private fun reading(answer: String?) = VoipIdentityReader.telecomReadingOf(CallCandidatesAnswer.parse(answer))

    @Test fun `a live call is read with its owners, no call is empty`() {
        assertEquals(TelecomReading.Live(setOf("com.whatsapp", "com.android.phone")), reading("v1;cap=empty;play=empty;mode=not-read;tel=com.whatsapp,com.android.phone;filtered=0;ms=3"))
        assertEquals(TelecomReading.Empty, reading("v1;cap=empty;play=empty;mode=not-read;tel=empty;filtered=0;ms=3"))
    }

    @Test fun `every unreadable shape is unread, which leads to a recording`() {
        assertEquals(TelecomReading.Unread, reading(null))
        assertEquals(TelecomReading.Unread, reading(""))
        assertEquals(TelecomReading.Unread, reading("v1;cap=empty;play=empty;mode=not-read;tel=unread;filtered=0;ms=3"))
        assertEquals(TelecomReading.Unread, reading("v1;cap=empty;play=empty;mode=not-read;tel=unread:format;filtered=0;ms=3"))
        assertEquals(TelecomReading.Unread, reading("v1;cap=empty;play=empty;mode=not-read;tel=not-read;filtered=0;ms=3"))
    }

    /** #325: the detector's key and rule, run over a pair whose player KINDS flip with every media sound beside it. */
    @Test fun `a live pair costs no descriptive lookup however its player kinds change, and a call in progress costs one per count change`() {
        var lastKey: String? = null
        var lookups = 0
        fun see(players: Int, recorders: Int, callActive: Boolean) {
            val key = VoipNormalModePolicy.voiceKey(players, recorders)
            if (key != lastKey) {
                lastKey = key
                if (VoipNormalModePolicy.lookUpOnKeyChange(callActive, bothLive = players > 0 && recorders > 0)) lookups++
            }
        }
        see(0, 1, callActive = false)            // a recording alone: one lookup (the pair is not live)
        repeat(6) { see(1, 1, callActive = false) } // the pair is live; the kinds flipping are not part of the key
        assertEquals(1, lookups)
        repeat(6) { see(1, 1, callActive = true) }  // same counts, a call now in progress: still no new lookup
        assertEquals(1, lookups)
        see(2, 1, callActive = true)             // a count changed during the call: one lookup, logged to the debug log only
        assertEquals(2, lookups)
    }

    private fun source(name: String): String {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        return File(root, "com/baba/callvault/services/recording/$name").readText()
    }

    @Test fun `the detector keys the lookup on the counts and logs a change during a call to the debug log only`() {
        val detector = source("VoipCallDetector.kt")
        assertTrue(detector.contains("VoipNormalModePolicy.voiceKey(snap.voiceCallPlayers, snap.voiceCommRecorders)"))
        assertFalse("the player kinds are not in the key", detector.contains("snap.voiceCommRecorders}/\${snap.playerKinds}"))
        assertTrue(detector.contains("duringCall = callActive"))
        assertTrue(detector.contains("VoipNormalModeEvidence.read("))
    }

    @Test fun `the coordinator holds a normal-mode call only on a proven signal and watches an unproven one`() {
        val coordinator = source("VoipRecordingCoordinator.kt")
        assertTrue(coordinator.contains("VoipAnswerSignal.proven(context, callPackage)"))
        assertTrue(coordinator.contains("VoipAnswerHold.applies(prefs.isRecordFromAnswerEnabled(), callPackage, viaNormalMode, answerSignalProven)"))
        assertTrue(coordinator.contains("VoipAnswerHold.learnsAnswerSignal("))
        assertTrue(coordinator.contains("VoipAnswerHoldLoop(host, startedViaNormalMode).learn()"))
    }
}
