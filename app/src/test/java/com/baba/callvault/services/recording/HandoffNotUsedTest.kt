/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.data.PrivilegedMode
import com.baba.callvault.integrations.scrcpy.AudioSettingResolver
import com.baba.callvault.integrations.scrcpy.ScrcpyAudioSource
import com.baba.callvault.services.recording.handoff.HandoffSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** N2-080 (G09-C, design 5.3): the "Resilient recording" row says when the switch is on but the engine will not use it. */
class HandoffNotUsedTest {

    private val sdk = 35

    private fun reason(enabled: Boolean, key: String?, paused: Boolean) =
        HandoffPolicy.notUsedBecause(enabled = enabled, storedSourceKey = key, sdk = sdk, appGetsPaused = paused)

    private val handoffKey = ScrcpyAudioSource.entries.first { HandoffSource.supportsHandoff(it.cliKey) && !it.isDebugOnly }.cliKey

    private val noHandoffKey: String? =
        ScrcpyAudioSource.entries.firstOrNull { !HandoffSource.supportsHandoff(it.cliKey) && !it.isDebugOnly && it.minApi <= sdk }?.cliKey

    @Test
    fun `switch off gives no hint whatever else is true`() {
        assertNull(reason(false, handoffKey, true))
        assertNull(reason(false, noHandoffKey, false))
    }

    @Test
    fun `switch on, a source it supports, an app that is not paused gives no hint`() {
        assertNull(reason(true, handoffKey, false))
    }

    @Test
    fun `switch on while the phone has paused the app says APP_PAUSED`() {
        assertEquals(HandoffNotUsed.APP_PAUSED, reason(true, handoffKey, true))
    }

    @Test
    fun `switch on with a source the handoff cannot capture says SOURCE`() {
        val key = noHandoffKey ?: return // every offered source supports handoff on this API: nothing to assert
        assertEquals(HandoffNotUsed.SOURCE, reason(true, key, false))
    }

    @Test
    fun `an unknown stored source resolves to the default, as the engine does`() {
        val resolved = AudioSettingResolver.source("no_such_source", sdk).value.cliKey
        val engineWouldUse = HandoffPolicy.isUsable(
            enabled = true, sourceSupported = HandoffSource.supportsHandoff(resolved),
            mode = PrivilegedMode.STANDALONE, appGetsPaused = false,
        )
        assertEquals(engineWouldUse, reason(true, "no_such_source", false) == null)
    }

    @Test
    fun `the row and the engine agree for every stored source and pause state`() {
        val keys = ScrcpyAudioSource.entries.map { it.cliKey } + listOf("no_such_source", null)
        for (key in keys) for (paused in listOf(false, true)) for (enabled in listOf(false, true)) {
            val resolved = AudioSettingResolver.source(key, sdk).value.cliKey
            val engine = HandoffPolicy.isUsable(
                enabled = enabled, sourceSupported = HandoffSource.supportsHandoff(resolved),
                mode = PrivilegedMode.STANDALONE, appGetsPaused = paused,
            )
            val hinted = reason(enabled, key, paused) != null
            assertEquals("enabled=$enabled key=$key paused=$paused", enabled && !engine, hinted)
        }
    }
}
