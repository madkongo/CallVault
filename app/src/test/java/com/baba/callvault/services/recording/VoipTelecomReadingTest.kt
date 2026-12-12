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

    private fun source(name: String): String {
        val root = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }
        return File(root, "com/baba/callvault/services/recording/$name").readText()
    }

    /** BabApps #325: the only caller of the owners lookup is the judge's confirm; a sample that must trip the scan is checked too. */
    private fun lookupCallers(src: String): List<String> = src.lines().map { it.trim() }
        .filter { it.contains("lookUpOwners(") && !it.startsWith("private fun") && !it.startsWith("*") && !it.startsWith("//") }

    @Test fun `the owners lookup has exactly one caller, the confirm runnable, and no descriptive lookup on a key change`() {
        assertEquals(1, lookupCallers("if (x) lookUpOwners(snap, judge = false)").size)   // the scan trips on a second caller
        val detector = source("VoipCallDetector.kt")
        assertEquals(detector, listOf("lookUpOwners(snap)"), lookupCallers(detector))
        val confirm = detector.substringAfter("private val normalConfirmRunnable").substringBefore("private fun lookUpOwners")
        assertTrue(confirm.contains("lookUpOwners(snap)"))
        assertTrue("one debug line per change of the counts, no host call", detector.contains("AppLogger.d(TAG, \"normal-mode voice audio: "))
        assertTrue("the lookup thread reads the evidence (BabApps #579 moved it out of the detector)", source("VoipJudgeLookup.kt").contains("VoipNormalModeEvidence.read("))
    }
}
