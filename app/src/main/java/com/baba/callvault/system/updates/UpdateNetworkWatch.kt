/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.baba.callvault.utils.AppLogger

/**
 * Tells the Home banner when the default network changes (#563), so its wording ("waiting for Wi-Fi", "waiting for a network that is not
 * roaming") follows the phone's real network and not only the install job's state changes.
 *
 * One callback, registered by [start] and removed by [stop]; both are called off the main thread by the owner (the view model's IO
 * coroutine), and [onChange] runs on the system's connectivity thread, never the main one. A stop is final: a start that runs after it
 * registers nothing, so a view model cleared while its registration was still queued leaves no callback behind.
 */
class UpdateNetworkWatch(context: Context, private val onChange: () -> Unit) {

    private val connectivity = context.applicationContext.getSystemService(ConnectivityManager::class.java)
    private val lock = Any()
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var stopped = false

    fun start() {
        synchronized(lock) {
            if (stopped || callback != null) return
            val manager = connectivity ?: return
            val next = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) = changed()
                override fun onLost(network: Network) = changed()
                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = changed()
            }
            try {
                manager.registerDefaultNetworkCallback(next)
                callback = next
            } catch (e: RuntimeException) {
                // The banner then reads the network only when the job changes, as before; nothing else depends on this.
                AppLogger.w(TAG, "Could not watch the network for the update banner: ${e.javaClass.simpleName}")
            }
        }
    }

    fun stop() {
        val registered = synchronized(lock) {
            stopped = true
            callback.also { callback = null }
        } ?: return
        try {
            connectivity?.unregisterNetworkCallback(registered)
        } catch (e: RuntimeException) {
            AppLogger.w(TAG, "Could not stop watching the network for the update banner: ${e.javaClass.simpleName}")
        }
    }

    private fun changed() {
        if (synchronized(lock) { stopped }) return
        try { onChange() } catch (e: RuntimeException) { AppLogger.w(TAG, "Network change handler failed: ${e.javaClass.simpleName}") }
    }

    private companion object { const val TAG = "CV:UpdateNetworkWatch" }
}
