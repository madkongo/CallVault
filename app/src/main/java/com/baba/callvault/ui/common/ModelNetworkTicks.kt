/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UiLines
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.onStart

/**
 * Row 125 (BabApps #528): the model row's "Waiting for Wi-Fi" note reads whether the phone is on an unmetered network, and used to read
 * it only when WorkManager reported something, so a Wi-Fi drop showed on the next resume. [withNetworkTicks] re-emits the latest
 * [source] value on every network event, so the reader that sits after it runs again at once.
 */
internal fun <T> withNetworkTicks(source: Flow<T>, ticks: Flow<Unit>): Flow<T> =
    combine(source, ticks.onStart { emit(Unit) }) { value, _ -> value }

/** The phone's default network changing (up, down, or a change of what it can do), while collected. Never throws; a failure is logged. */
internal fun networkChanges(context: Context): Flow<Unit> = unmeteredTicks(unmeteredStates(context))

/** One tick per CHANGE of the unmetered answer. */
internal fun unmeteredTicks(states: Flow<Boolean>): Flow<Unit> = states.distinctUntilChanged().map { }

/**
 * Whether the default network is unmetered with internet; each capability change says it again, so the caller drops repeats
 * (a signal-strength change is not news to the Wi-Fi note).
 */
private fun unmeteredStates(context: Context): Flow<Boolean> = callbackFlow {
    val cm = context.getSystemService(ConnectivityManager::class.java)
    if (cm == null) {
        AppLogger.w(TAG, SafeLine.of(UiLines.MODEL_NET_WATCH_NONE).render())
        close()
        return@callbackFlow
    }
    val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onLost(network: Network) { trySend(false) }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
            trySend(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED))
        }
    }
    if (!register(cm, callback)) {
        close()
        return@callbackFlow
    }
    awaitClose {
        unregister(cm, callback)
    }
}

private fun register(cm: ConnectivityManager, callback: ConnectivityManager.NetworkCallback): Boolean = try {
    cm.registerDefaultNetworkCallback(callback)
    true
} catch (e: RuntimeException) {
    AppLogger.w(TAG, SafeLine.of(UiLines.MODEL_NET_WATCH_FAILED, Arg.cls(e)).render())
    false
}

private fun unregister(cm: ConnectivityManager, callback: ConnectivityManager.NetworkCallback) {
    try {
        cm.unregisterNetworkCallback(callback)
    } catch (e: RuntimeException) {
        AppLogger.w(TAG, SafeLine.of(UiLines.MODEL_NET_UNWATCH_FAILED, Arg.cls(e)).render())
    }
}

private const val TAG = "CV:ModelNet"
