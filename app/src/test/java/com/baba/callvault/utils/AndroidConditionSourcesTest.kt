/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.os.BatteryManager
import android.os.Looper
import androidx.test.core.app.ApplicationProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowNetwork
import org.robolectric.shadows.ShadowNetworkCapabilities

/** BabApps #597 commit 3a: the Android event sources the guard registers (design r2 §3.1, §3.3). */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AndroidConditionSourcesTest {

    private val app: Context = ApplicationProvider.getApplicationContext()
    private val connectivity get() = app.getSystemService(ConnectivityManager::class.java)
    private val events = mutableListOf<ConditionEvent>()

    /** The app context, except that removing a receiver throws (a ROM that lost it). */
    private class ReceiverStuck(base: Context) : ContextWrapper(base) {
        override fun getApplicationContext(): Context = this
        override fun unregisterReceiver(receiver: BroadcastReceiver?) = throw IllegalArgumentException("Receiver not registered")
    }

    @Test
    fun `a power broadcast reaches the sink as its need, and DISCHARGING sends nothing`() {
        val reg = AndroidConditionSources(app).register(RunNeeds(setOf(ConditionNeed.CHARGING)), events::add)
        app.sendBroadcast(Intent(BatteryManager.ACTION_DISCHARGING))
        app.sendBroadcast(Intent(Intent.ACTION_POWER_DISCONNECTED))
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(listOf<ConditionEvent>(ConditionEvent.Broadcast(ConditionNeed.CHARGING, false)), events)
        assertTrue(reg.failed.isEmpty())
        assertTrue(reg.close().isEmpty())
    }

    @Test
    fun `the default network callback sends capabilities, losses and blocked status by network`() {
        val reg = AndroidConditionSources(app).register(RunNeeds(setOf(ConditionNeed.UNMETERED)), events::add)
        val callback = shadowOf(connectivity).networkCallbacks.single()
        val network: Network = ShadowNetwork.newInstance(5)
        val caps = ShadowNetworkCapabilities.newInstance()
        callback.onCapabilitiesChanged(network, caps)
        callback.onBlockedStatusChanged(network, true)
        callback.onLost(network)
        assertEquals(
            listOf(
                ConditionEvent.NetCapsChanged(network.networkHandle, ConditionReads.netCaps(caps)),
                ConditionEvent.NetBlocked(network.networkHandle, true),
                ConditionEvent.NetLost(network.networkHandle),
            ),
            events,
        )
        reg.close()
    }

    @Test
    fun `each source is removed on its own, so a receiver that cannot be removed leaves no network callback behind`() {
        val needs = RunNeeds(setOf(ConditionNeed.CHARGING, ConditionNeed.CONNECTED))
        val reg = AndroidConditionSources(ReceiverStuck(app)).register(needs, events::add)
        assertEquals(1, shadowOf(connectivity).networkCallbacks.size)
        val failed = reg.close()
        assertEquals(setOf(ConditionSource.BROADCASTS), failed.keys)
        assertTrue("the callback was still unregistered", shadowOf(connectivity).networkCallbacks.isEmpty())
    }
}
