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
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import androidx.core.content.ContextCompat

/** The two kinds of event source a run registers (BabApps #597, design r2 §3.1). */
enum class ConditionSource { BROADCASTS, NETWORK }

/** A run's registered sources. [failed]: the sources that could not be registered, with why; the guard reads those every 10 s. */
interface ConditionRegistration {
    val failed: Map<ConditionSource, Throwable>

    /** Unregisters each source on its own (one failing never skips the other) and returns the ones that failed. */
    fun close(): Map<ConditionSource, Throwable>
}

/** The world the guard reads and listens to: Android in the app, a fake in tests. */
interface ConditionSources {
    /** Registers the receiver and the default-network callback [needs] calls for; events go to [sink], on any thread. */
    fun register(needs: RunNeeds, sink: (ConditionEvent) -> Unit): ConditionRegistration

    /** One read of every value [needs] calls for. Never throws: an unreadable value is null. */
    fun read(needs: RunNeeds): SourceRead
}

/**
 * The Android sources (r2 §3.1-§3.3): one receiver for the battery and storage actions, one default-network callback. The sticky
 * intents and `getNetworkCapabilities(activeNetwork)` are the reads. A registration that throws (the per-app callback limit's
 * RuntimeException, a vendor SecurityException) is returned as failed, never thrown.
 */
class AndroidConditionSources(context: Context) : ConditionSources {

    private val app = context.applicationContext

    override fun register(needs: RunNeeds, sink: (ConditionEvent) -> Unit): ConditionRegistration {
        val failed = mutableMapOf<ConditionSource, Throwable>()
        val receiver = if (!needs.hasBroadcastNeed) null else registerReceiver(needs, sink).getOrElse { failed[ConditionSource.BROADCASTS] = it; null }
        val callback = if (needs.network == null) null else registerNetwork(sink).getOrElse { failed[ConditionSource.NETWORK] = it; null }
        return AndroidRegistration(app, receiver, callback, failed.toMap())
    }

    override fun read(needs: RunNeeds): SourceRead {
        val needsBattery = ConditionNeed.CHARGING in needs.needs || ConditionNeed.BATTERY_NOT_LOW in needs.needs
        val sticky = if (needsBattery) stickyBattery() else null
        // The platform state only when the sticky intent was null (r2 §3.2 unreadable battery, step 1).
        val platform = if (needsBattery && sticky == null) runCatching { app.getSystemService(BatteryManager::class.java) }.getOrNull() else null
        return SourceRead(
            battery = sticky?.let(ConditionReads::battery),
            platformCharging = platform?.let { runCatching { it.isCharging }.getOrNull() },
            platformCapacity = platform?.let { runCatching { it.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) }.getOrNull() },
            storageNotLow = if (ConditionNeed.STORAGE_NOT_LOW in needs.needs) stickyStorageNotLow() else null,
            net = if (needs.network != null) readNetwork() else null,
        )
    }

    private fun registerReceiver(needs: RunNeeds, sink: (ConditionEvent) -> Unit): Result<BroadcastReceiver> = runCatching {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                ConditionReads.fromAction(intent.action)?.let(sink)
            }
        }
        val filter = IntentFilter().apply { ConditionReads.actionsFor(needs).forEach(::addAction) }
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        receiver
    }

    private fun registerNetwork(sink: (ConditionEvent) -> Unit): Result<ConnectivityManager.NetworkCallback> = runCatching {
        val manager = checkNotNull(app.getSystemService(ConnectivityManager::class.java)) { "no ConnectivityManager" }
        val callback = object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) =
                sink(ConditionEvent.NetCapsChanged(network.networkHandle, ConditionReads.netCaps(caps)))

            override fun onLost(network: Network) = sink(ConditionEvent.NetLost(network.networkHandle))

            override fun onBlockedStatusChanged(network: Network, blocked: Boolean) =
                sink(ConditionEvent.NetBlocked(network.networkHandle, blocked))
        }
        manager.registerDefaultNetworkCallback(callback)
        callback
    }

    private fun stickyBattery(): Intent? = runCatching { app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()

    @Suppress("DEPRECATION")
    private fun stickyStorageNotLow(): Boolean? = runCatching {
        val filter = IntentFilter().apply {
            addAction(Intent.ACTION_DEVICE_STORAGE_LOW)
            addAction(Intent.ACTION_DEVICE_STORAGE_OK)
        }
        ConditionReads.storageNotLow(app.registerReceiver(null, filter))
    }.getOrNull()

    private fun readNetwork(): NetRead = runCatching {
        val manager = checkNotNull(app.getSystemService(ConnectivityManager::class.java)) { "no ConnectivityManager" }
        val network = manager.activeNetwork
        NetRead.Seen(network?.networkHandle, network?.let { manager.getNetworkCapabilities(it) }?.let(ConditionReads::netCaps))
    }.getOrElse { NetRead.Unreadable }

    private class AndroidRegistration(
        private val app: Context,
        private val receiver: BroadcastReceiver?,
        private val callback: ConnectivityManager.NetworkCallback?,
        override val failed: Map<ConditionSource, Throwable>,
    ) : ConditionRegistration {
        override fun close(): Map<ConditionSource, Throwable> {
            val out = mutableMapOf<ConditionSource, Throwable>()
            receiver?.let { r -> runCatching { app.unregisterReceiver(r) }.onFailure { out[ConditionSource.BROADCASTS] = it } }
            callback?.let { c ->
                runCatching { app.getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(c) }
                    .onFailure { out[ConditionSource.NETWORK] = it }
            }
            return out.toMap()
        }
    }
}
