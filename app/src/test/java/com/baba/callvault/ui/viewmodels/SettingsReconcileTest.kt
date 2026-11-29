/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.viewmodels

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

/** C96: an imported settings file does what the same toggles would have done, not just write preferences. */
class SettingsReconcileTest {

    private class Recorder {
        val calls = mutableListOf<String>()
        var voipNow = false
        fun effects() = SettingsReconcile.Effects(
            reconcileModes = { calls += "modes" },
            isVoipOn = { voipNow },
            applyVoip = { calls += "voip:$it" },
            applyTranscription = { calls += "transcription" },
            applySync = { calls += "sync" },
            applyRetention = { calls += "retention" },
            applyUpdates = { calls += "updates" },
        )
    }

    private fun run(rec: Recorder, voipBefore: Boolean) = runBlocking {
        SettingsReconcile.afterImport(voipBefore, rec.effects(), Dispatchers.Unconfined).join()
    }

    @Test
    fun `an import that turns app calls on arms them without a restart`() {
        val rec = Recorder().apply { voipNow = true }
        run(rec, voipBefore = false)
        assertEquals(1, rec.calls.count { it == "voip:true" })
    }

    @Test
    fun `an import that turns app calls off disarms them`() {
        val rec = Recorder().apply { voipNow = false }
        run(rec, voipBefore = true)
        assertEquals(1, rec.calls.count { it == "voip:false" })
    }

    @Test
    fun `an import that leaves app calls as they were does not touch detection`() {
        val rec = Recorder().apply { voipNow = true }
        run(rec, voipBefore = true)
        assertEquals(0, rec.calls.count { it.startsWith("voip") })
    }

    @Test
    fun `the mode check runs before the app-call state is read, so an impossible switch is not armed`() {
        var voipNow = true
        val calls = mutableListOf<String>()
        val effects = SettingsReconcile.Effects(
            reconcileModes = { voipNow = false; calls += "modes" }, // this phone/mode cannot do app calls
            isVoipOn = { voipNow },
            applyVoip = { calls += "voip:$it" },
            applyTranscription = {}, applySync = {}, applyRetention = {}, applyUpdates = {},
        )
        runBlocking { SettingsReconcile.afterImport(false, effects, Dispatchers.Unconfined).join() }
        assertEquals(listOf("modes"), calls)
    }

    @Test
    fun `all four schedulers are re-applied`() {
        val rec = Recorder()
        run(rec, voipBefore = false)
        assertEquals(setOf("transcription", "sync", "retention", "updates"), rec.calls.toSet() - "modes")
    }

    @Test
    fun `one failing scheduler does not stop the others`() {
        val calls = mutableListOf<String>()
        val effects = SettingsReconcile.Effects(
            reconcileModes = {}, isVoipOn = { false }, applyVoip = {},
            applyTranscription = { error("boom") },
            applySync = { calls += "sync" }, applyRetention = { calls += "retention" }, applyUpdates = { calls += "updates" },
        )
        runBlocking { SettingsReconcile.afterImport(false, effects, Dispatchers.Unconfined).join() }
        assertEquals(listOf("sync", "retention", "updates"), calls)
    }

    // ---- #243 (G09-A): every effect an import can need, not only app calls and the four schedulers.

    private class Replay {
        val calls = mutableListOf<String>()
        fun effects(hide: Boolean = false, sidecar: Boolean = false, update: Boolean = true) = SettingsReconcile.Effects(
            reconcileModes = {}, isVoipOn = { false }, applyVoip = {},
            applyTranscription = {}, applySync = {}, applyRetention = {}, applyUpdates = {},
            isHideRecordingsOn = { hide }, applyHideRecordings = { calls += "hide" },
            isTranscriptSidecarOn = { sidecar }, backfillTranscriptSidecar = { calls += "backfill" },
            isUpdateCheckOn = { update }, clearUpdateTag = { calls += "clearTag" },
        )
    }

    private fun replay(before: SettingsReconcile.ImportBefore, effects: SettingsReconcile.Effects) =
        runBlocking { SettingsReconcile.afterImport(before, effects, Dispatchers.Unconfined).join() }

    private fun before(hide: Boolean = false, sidecar: Boolean = false, update: Boolean = true) =
        SettingsReconcile.ImportBefore(voip = false, hideRecordings = hide, transcriptSidecar = sidecar, updateCheck = update)

    @Test
    fun `an import that changes hide recordings applies it to the folder now`() {
        val r = Replay()
        replay(before(hide = false), r.effects(hide = true))
        assertEquals(listOf("hide"), r.calls)
        val r2 = Replay()
        replay(before(hide = true), r2.effects(hide = false))
        assertEquals(listOf("hide"), r2.calls)
    }

    @Test
    fun `an import that leaves hide recordings as it was does not touch the folder`() {
        val r = Replay()
        replay(before(hide = true), r.effects(hide = true))
        assertEquals(emptyList<String>(), r.calls)
    }

    @Test
    fun `an import that turns the transcript sidecar on backs up what already exists, turning it off does not`() {
        val on = Replay()
        replay(before(sidecar = false), on.effects(sidecar = true))
        assertEquals(listOf("backfill"), on.calls)
        val off = Replay()
        replay(before(sidecar = true), off.effects(sidecar = false))
        assertEquals(emptyList<String>(), off.calls)
    }

    @Test
    fun `an import that turns the update check off clears the available-update tag, turning it on does not`() {
        val off = Replay()
        replay(before(update = true), off.effects(update = false))
        assertEquals(listOf("clearTag"), off.calls)
        val on = Replay()
        replay(before(update = false), on.effects(update = true))
        assertEquals(emptyList<String>(), on.calls)
    }
}
