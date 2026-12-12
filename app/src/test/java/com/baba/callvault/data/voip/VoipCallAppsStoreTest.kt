/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */


package com.baba.callvault.data.voip

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G03-C (design W2-G03 §4.1, §4.4, M11.6): the per-app sets, the once-a-day line, the seed, the answer proof and the pruning. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipCallAppsStoreTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val day = 24L * 60 * 60 * 1000

    @Before fun clear() {
        VoipCallApps.clearForTest(app)
        VoipAnswerSignal.clearForTest(app)
    }

    @Test fun `a seen app is protected but is no proven calling app`() {
        assertTrue(VoipCallApps.noteSeen(app, "com.openai.chatgpt"))
        assertEquals(setOf("com.openai.chatgpt"), VoipCallApps.seen(app))
        val standing = VoipCallApps.standing("com.openai.chatgpt", declaresTelecom = false, userMarked = emptySet())
        assertEquals(VoipCallApps.Standing.NONE, standing)
        assertTrue(VoipCallApps.isProtected(standing, "com.openai.chatgpt", VoipCallApps.seen(app), emptySet()))
    }

    @Test fun `the not-a-calling-app line is due once per package per day, the counter counts every time`() {
        assertTrue(VoipCallApps.notePairNotCalling(app, "com.x", 10 * day))
        assertFalse(VoipCallApps.notePairNotCalling(app, "com.x", 10 * day + 5_000))
        assertTrue("another package has its own day", VoipCallApps.notePairNotCalling(app, "com.y", 10 * day + 5_000))
        assertTrue("the next day it is due again", VoipCallApps.notePairNotCalling(app, "com.x", 11 * day + 1))
        val x = VoipCallApps.pairsSeen(app).single { it.pkg == "com.x" }
        assertEquals(3, x.count)
        assertEquals(11 * day + 1, x.lastMs)
    }

    @Test fun `marking an app clears its quiet row`() {
        VoipCallApps.notePairNotCalling(app, "com.x", day)
        assertTrue(VoipCallApps.clearPairSeen(app, "com.x"))
        assertTrue(VoipCallApps.pairsSeen(app).isEmpty())
    }

    @Test fun `pruning drops every set for a package that is gone and keeps the rest`() {
        VoipCallApps.noteSeen(app, "com.gone"); VoipCallApps.noteSeen(app, "com.here")
        VoipCallApps.saveSeed(app, setOf("com.gone", "com.here"))
        VoipCallApps.notePairNotCalling(app, "com.gone", day); VoipCallApps.notePairNotCalling(app, "com.here", day)
        VoipAnswerSignal.learn(app, "com.gone"); VoipAnswerSignal.learn(app, "com.here")
        VoipCallApps.pruneGone(app) { it == "com.here" }
        assertEquals(setOf("com.here"), VoipCallApps.seen(app))
        assertEquals(setOf("com.here"), VoipCallApps.seeds(app))
        assertEquals(listOf("com.here"), VoipCallApps.pairsSeen(app).map { it.pkg })
        assertEquals(setOf("com.here"), VoipAnswerSignal.provenSet(app))
        // a reinstall of the pruned package starts unseen and unproven
        assertFalse(VoipAnswerSignal.proven(app, "com.gone"))
        // the once-a-day dedupe of the gone package went too: its line is due again
        assertTrue(VoipCallApps.notePairNotCalling(app, "com.gone", day + 1))
    }

    @Test fun `the answer proof is per package and survives`() {
        assertFalse(VoipAnswerSignal.proven(app, "jp.naver.line.android"))
        assertTrue(VoipAnswerSignal.learn(app, "jp.naver.line.android"))
        assertTrue(VoipAnswerSignal.proven(app, "jp.naver.line.android"))
        assertFalse(VoipAnswerSignal.proven(app, "com.whatsapp"))
    }

    @Test fun `the seed maps a recording label to a package only when exactly one installed package has that label`() {
        val installed = mapOf(
            "WhatsApp" to listOf("com.whatsapp"),
            "Meet" to listOf("com.google.android.apps.tachyon", "com.example.meet"),
            "Signal" to listOf("org.thoughtcrime.securesms"),
        )
        val names = listOf(
            "2026-11-01_10-00-00_voip-WhatsApp_Dana.ogg", "2026-11-02_voip-Meet.ogg", "2026-11-03_voip-signal_Lee.ogg",
            "2026-11-04_voip-Gone.ogg", "2026-11-05_in_Someone.ogg",
        )
        assertEquals(setOf("com.whatsapp", "org.thoughtcrime.securesms"), VoipCallApps.seedPackages(names, installed))
    }

    @Test fun `the label of a recording name`() {
        assertEquals("WhatsApp", VoipCallApps.labelOfName("2026-11-01_voip-WhatsApp_Dana.ogg"))
        assertEquals("Signal", VoipCallApps.labelOfName("2026-11-01_voip-Signal.ogg"))
        assertNull(VoipCallApps.labelOfName("2026-11-01_in_Dana.ogg"))
        assertNull(VoipCallApps.labelOfName("2026-11-01_voip-.ogg"))
    }

    @Test fun `the seed is saved once with its flag`() {
        assertFalse(VoipCallApps.seeded(app))
        assertTrue(VoipCallApps.saveSeed(app, setOf("com.whatsapp")))
        assertTrue(VoipCallApps.seeded(app))
        assertEquals(setOf("com.whatsapp"), VoipCallApps.seeds(app))
    }
}
