/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording

import android.service.quicksettings.Tile
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.RecordingState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/** W3-G13 §2.2 through the real [RecordingTileService]: OFF while locked or unreadable asks for the unlock, ON is one tap. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30])
class RecordingTileLockTest {

    private val app = ApplicationProvider.getApplicationContext<android.app.Application>()
    private val prefs get() = AppPreferences(app)

    @Before
    fun setUp() {
        ShadowLog.clear()
    }

    private fun service(locked: Boolean): RecordingTileService {
        val s = Robolectric.buildService(RecordingTileService::class.java).create().get()
        shadowOf(s).setLocked(locked)
        return s
    }

    private fun lines() = ShadowLog.getLogs().filter { it.tag == "CV:RecordingTile" }.map { it.msg }

    /** The switch is applied on its own thread; a bounded join, never a poll. */
    private fun awaitApply() {
        Thread.getAllStackTraces().keys.filter { it.name == "cv-tile-apply" }.forEach { it.join(10_000) }
    }

    @Test
    fun `turning recording off while locked asks for the unlock and applies after it`() {
        prefs.setRecordingState(RecordingState.ACTIVE)
        val s = service(locked = true)
        s.onClick()
        awaitApply()
        assertTrue(lines().toString(), lines().any { it.contains("asks for the unlock") })
        assertEquals(RecordingState.STOPPED, prefs.getRecordingState())
    }

    @Test
    fun `turning recording on while locked is one tap with no unlock`() {
        prefs.setRecordingState(RecordingState.STOPPED)
        val s = service(locked = true)
        s.onClick()
        awaitApply()
        assertFalse(lines().toString(), lines().any { it.contains("asks for the unlock") })
        assertEquals(RecordingState.ACTIVE, prefs.getRecordingState())
        assertEquals(Tile.STATE_ACTIVE, s.qsTile.state)
    }

    @Test
    fun `turning recording off on an unlocked phone is one tap with no unlock`() {
        prefs.setRecordingState(RecordingState.ACTIVE)
        val s = service(locked = false)
        s.onClick()
        awaitApply()
        assertFalse(lines().toString(), lines().any { it.contains("asks for the unlock") })
        assertEquals(RecordingState.STOPPED, prefs.getRecordingState())
    }

    @Test
    fun `a switch that changed while the unlock was up is not applied again`() {
        prefs.setRecordingState(RecordingState.STOPPED) // something else already turned it off
        val s = service(locked = true)
        s.applyIfUnchanged(RecordingState.STOPPED)
        awaitApply()
        assertTrue(lines().toString(), lines().any { it.contains("switch changed while unlocking") })
        assertEquals(RecordingState.STOPPED, prefs.getRecordingState())
    }

    @Test
    fun `a switch still on after the unlock is turned off`() {
        prefs.setRecordingState(RecordingState.ACTIVE)
        val s = service(locked = true)
        s.applyIfUnchanged(RecordingState.STOPPED)
        awaitApply()
        assertFalse(lines().toString(), lines().any { it.contains("switch changed while unlocking") })
        assertEquals(RecordingState.STOPPED, prefs.getRecordingState())
    }
}
