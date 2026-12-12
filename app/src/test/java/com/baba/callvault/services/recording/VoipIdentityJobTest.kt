/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.services.recording.CallAppIdentity.Kind
import com.baba.callvault.services.recording.VoipIdentityJob.Action
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** G03-A §2.3 / §8 (the changed VoipLateCallerTest rows): what the identity job's reads may do. */
class VoipIdentityJobTest {

    private fun v(kind: Kind, pkg: String?, skip: String? = null, nonExcluded: Boolean = false) = CallAppIdentity.Verdict(
        CallAppIdentity.Identity(kind, pkg?.let { CallAppIdentity.App(10000 + it.length, it) }, null), skip, nonExcluded, false, kind.name,
    )

    private val teams = "com.microsoft.teams"
    private val excludedTeams = v(Kind.CONFIRMED, teams, skip = teams)

    @Test fun `two consecutive CONFIRMED-excluded reads with nothing else seen discard`() {
        val job = VoipIdentityJob(v(Kind.PENDING, null), manual = false)
        assertEquals(Action.ConfirmRead, job.onRead(excludedTeams))
        assertEquals(Action.Discard(teams), job.onRead(excludedTeams))
    }

    @Test fun `a manual start is never discarded, only labelled`() {
        val job = VoipIdentityJob(v(Kind.PENDING, null), manual = true)
        repeat(4) { val a = job.onRead(excludedTeams); assertTrue(a.toString(), a !is Action.Discard) }
        assertEquals(teams, job.labelPkg)
    }

    @Test fun `any read in the call with a non-excluded app blocks the discard, the start's included`() {
        val startSawDevyce = VoipIdentityJob(v(Kind.DISAGREE, "io.devyce.client", nonExcluded = true), manual = false)
        repeat(4) { assertTrue(startSawDevyce.onRead(excludedTeams) !is Action.Discard) }

        val laterSawDevyce = VoipIdentityJob(v(Kind.PENDING, null), manual = false)
        laterSawDevyce.onRead(v(Kind.DISAGREE, "io.devyce.client", nonExcluded = true))
        repeat(4) { assertTrue(laterSawDevyce.onRead(excludedTeams) !is Action.Discard) }
    }

    @Test fun `a broken pair does not discard`() {
        val job = VoipIdentityJob(v(Kind.PENDING, null), manual = false)
        job.onRead(excludedTeams)
        job.onReadMissed()
        assertEquals(Action.ConfirmRead, job.onRead(excludedTeams))
    }

    @Test fun `two different excluded apps are not a pair`() {
        val job = VoipIdentityJob(v(Kind.PENDING, null), manual = false)
        job.onRead(excludedTeams)
        assertEquals(Action.ConfirmRead, job.onRead(v(Kind.CONFIRMED, "com.other", skip = "com.other")))
    }

    @Test fun `a start CONFIRMED on a recorded app is relabelled only by two CONFIRMED reads of another app, never discarded`() {
        val job = VoipIdentityJob(v(Kind.CONFIRMED, "com.whatsapp", nonExcluded = true), manual = false)
        assertEquals("com.whatsapp", job.labelPkg)
        assertEquals(Action.ConfirmRead, job.onRead(v(Kind.CONFIRMED, "org.telegram", nonExcluded = true)))
        assertEquals("com.whatsapp", job.labelPkg)
        assertEquals(Action.Relabel("org.telegram"), job.onRead(v(Kind.CONFIRMED, "org.telegram", nonExcluded = true)))
        assertEquals("org.telegram", job.labelPkg)
    }

    @Test fun `a capture-owner label is replaced by the first CONFIRMED read (M5)`() {
        val job = VoipIdentityJob(v(Kind.DISAGREE, "io.devyce.client", nonExcluded = true), manual = false)
        assertEquals("io.devyce.client", job.labelPkg)
        assertEquals(Action.Relabel("org.telegram"), job.onRead(v(Kind.CONFIRMED, "org.telegram", nonExcluded = true)))
    }

    @Test fun `PLAYBACK_ONLY and PENDING never name the file`() {
        val job = VoipIdentityJob(v(Kind.PLAYBACK_ONLY, "com.whatsapp"), manual = false)
        assertNull(job.labelPkg)
        assertEquals(Action.None, job.onRead(v(Kind.PLAYBACK_ONLY, "com.whatsapp")))
        assertNull(job.labelPkg)
        assertEquals(Action.None, job.onRead(v(Kind.PENDING, null)))
    }

    @Test fun `CAPTURE_ONLY and DISAGREE at start label after the capture owner`() {
        assertEquals("com.x", VoipIdentityJob(v(Kind.CAPTURE_ONLY, "com.x"), false).labelPkg)
        assertEquals("com.x", VoipIdentityJob(v(Kind.DISAGREE, "com.x", nonExcluded = true), false).labelPkg)
    }

    @Test fun `a call the recorder answered nothing about gets the generic label, never an app's`() {
        val unknown = CallAppIdentity.UNKNOWN_VERDICT
        val job = VoipIdentityJob(unknown, manual = false)
        job.onRead(unknown)
        assertEquals(VoipIdentityJob.GENERIC_LABEL, job.fallbackLabel)
        job.onRead(v(Kind.PENDING, null))
        assertNull("the recorder answered: no generic label", job.fallbackLabel)
        assertNull(VoipIdentityJob(v(Kind.PENDING, null), false).fallbackLabel)
    }
}
