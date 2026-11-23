/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.boot

import com.baba.callvault.integrations.adb.WifiState
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** Audit #13 (C48c): no "cannot record" alert at boot while Wi-Fi is still associating; the alert comes after the grace. */
class BootAlertPolicyTest {

    @Test
    fun `no Wi-Fi is typed as NO_WIFI, an unreadable or connected Wi-Fi is not`() {
        assertEquals(BootDownReason.NO_WIFI, BootDownReason.of(WifiState.NOT_CONNECTED))
        assertEquals(BootDownReason.OTHER, BootDownReason.of(WifiState.CONNECTED))
        assertEquals(BootDownReason.OTHER, BootDownReason.of(WifiState.UNKNOWN))
    }

    @Test
    fun `NO_WIFI inside the boot grace is held back`() {
        assertEquals(BootAlertPolicy.Action.DEFER, BootAlertPolicy.decide(BootDownReason.NO_WIFI, 5_000L))
        assertEquals(BootAlertPolicy.Action.DEFER, BootAlertPolicy.decide(BootDownReason.NO_WIFI, BootAlertPolicy.BOOT_GRACE_MS - 1))
    }

    @Test
    fun `NO_WIFI after the boot grace alerts as before`() {
        assertEquals(BootAlertPolicy.Action.POST, BootAlertPolicy.decide(BootDownReason.NO_WIFI, BootAlertPolicy.BOOT_GRACE_MS))
    }

    @Test
    fun `any other reason alerts at once, grace or not`() {
        assertEquals(BootAlertPolicy.Action.POST, BootAlertPolicy.decide(BootDownReason.OTHER, 0L))
    }

    @Test
    fun `a held-back alert is due once the grace has passed and the recorder is still down`() {
        val d = DeferredBootAlert().apply { defer(1_000L) }
        assertFalse(d.dueOnTick(recorderAlive = false, nowMs = 1_000L + BootAlertPolicy.BOOT_GRACE_MS - 1))
        assertTrue(d.dueOnTick(recorderAlive = false, nowMs = 1_000L + BootAlertPolicy.BOOT_GRACE_MS))
    }

    @Test
    fun `a held-back alert is posted once, not on every tick`() {
        val d = DeferredBootAlert().apply { defer(0L) }
        assertTrue(d.dueOnTick(false, BootAlertPolicy.BOOT_GRACE_MS))
        assertFalse(d.dueOnTick(false, BootAlertPolicy.BOOT_GRACE_MS + 60_000L))
    }

    @Test
    fun `the recorder coming up in the grace cancels the held-back alert`() {
        val d = DeferredBootAlert().apply { defer(0L) }
        assertFalse(d.dueOnTick(recorderAlive = true, nowMs = 30_000L))
        assertFalse(d.isDeferred)
        assertFalse(d.dueOnTick(recorderAlive = false, nowMs = BootAlertPolicy.BOOT_GRACE_MS + 1))
    }

    @Test
    fun `nothing held back means nothing due`() {
        assertFalse(DeferredBootAlert().dueOnTick(false, 10_000_000L))
    }

    private fun src(rel: String) = listOf("src/main/java/com/baba/callvault/$rel", "app/src/main/java/com/baba/callvault/$rel")
        .map(::File).first { it.exists() }.readText()

    @Test
    fun `the boot service asks the policy before it warns, and the tick posts what was held back`() {
        val boot = src("services/boot/AdbConnectionService.kt")
        assertTrue(boot.contains("BootAlertPolicy.decide("))
        assertTrue(boot.contains("DeferredBootAlert.shared.defer("))
        val keepAlive = src("services/recording/DaemonKeepAliveService.kt")
        assertTrue(keepAlive.contains("DeferredBootAlert.shared.dueOnTick("))
    }
}
