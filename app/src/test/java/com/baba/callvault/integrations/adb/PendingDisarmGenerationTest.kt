/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.utils.safelog.SafeLine
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G04-D (§5, CH09 generation): a pending close asked for in one recorder mode is dropped, never run, after a mode switch. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class PendingDisarmGenerationTest {
    private val app: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun `a request from an older generation is dropped even when no call is up and the screen is off`() {
        val action = PendingDisarmPolicy.decide(
            pending = true, callUp = false, optInOn = false, listenerOpen = true, screenOff = true, msSinceCallEnded = 10_000_000L, generationChanged = true,
        )
        assertEquals(PendingDisarmPolicy.Action.DROP, action)
    }

    @Test
    fun `the same generation changes nothing`() {
        assertEquals(PendingDisarmPolicy.Action.DISARM, PendingDisarmPolicy.decide(true, false, false, true, generationChanged = false))
        assertEquals(PendingDisarmPolicy.Action.NONE, PendingDisarmPolicy.decide(true, true, false, true, generationChanged = false))
    }

    @Test
    fun `the generation is persisted and a bump survives a new instance`() {
        val before = TransportGenerationStore(app).current()
        val after = TransportGenerationStore(app).bump()
        assertEquals(before + 1, after)
        assertEquals(after, TransportGenerationStore(app).current())
    }

    @Test
    fun `a request remembers the generation it was asked under and is old after one switch`() {
        val store = PendingDisarmStore(app)
        store.set()
        val asked = TransportGenerationStore(app).current()
        assertEquals(asked, store.generationAtSet)
        assertFalse(store.isFromOlderGeneration(asked))
        assertTrue(store.isFromOlderGeneration(TransportGenerationStore(app).bump()))
        store.clear()
        assertNull(store.generationAtSet)
    }

    @Test
    fun `a request written before generations existed is never judged old`() {
        app.getSharedPreferences("cv_pending_disarm", 0).edit().putBoolean("pending", true).commit()
        val store = PendingDisarmStore(app)
        assertNull(store.generationAtSet)
        assertFalse(store.isFromOlderGeneration(99L))
        store.clear()
    }

    @Test
    fun `running the pending close after a mode switch drops it, closes nothing, and says why`() {
        val store = PendingDisarmStore(app).also { it.set() }
        TransportGenerationStore(app).bump()
        val lines = mutableListOf<String>()
        var disarms = 0
        val done = OfflineRecording.runPendingDisarm(
            store, callUp = false, optInOn = false, listenerOpen = true, screenOff = true, msSinceCallEnded = null,
            disarm = { disarms++; true }, veto = { null }, afterClose = { }, log = { lines += it.render() },
            generationChanged = store.isFromOlderGeneration(TransportGenerationStore(app).current()),
        )
        assertEquals(PendingDisarmPolicy.Action.DROP, done)
        assertEquals(0, disarms)
        assertFalse(store.isPending)
        assertTrue(lines.single(), lines.single().contains("mode was switched"))
    }

    @Test
    fun `the mode write bumps the generation, and the close re-checks mode and generation inside the lease`() {
        val backend = listOf("src/main/java/com/baba/callvault/server/RecorderBackend.kt", "app/src/main/java/com/baba/callvault/server/RecorderBackend.kt")
            .map(::File).first { it.exists() }.readText()
        val write = backend.substring(backend.indexOf("private fun writeMode("))
        assertTrue(write.indexOf("TransportGenerationStore(context).bump()") in 0 until write.indexOf("ShizukuCounters.resetForModeChange()"))
        val offline = listOf("src/main/java/com/baba/callvault/integrations/adb/OfflineRecording.kt", "app/src/main/java/com/baba/callvault/integrations/adb/OfflineRecording.kt")
            .map(::File).first { it.exists() }.readText()
        assertTrue(offline.contains("veto = { modeBlock(context, store) ?: CallBlockReason.nowInLock(context) }"))
    }

    @Test
    fun `the dropped line is a closed template`() {
        assertTrue(SafeLine.of(com.baba.callvault.utils.safelog.templates.AdbLines.OFFLINE_PD_GENERATION).render().startsWith("pending close"))
    }
}
