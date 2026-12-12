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
import android.net.NetworkCapabilities
import androidx.work.NetworkType

/** What the phone's network is right now, for the update tap (W3-G17 14.7 L2). Offline and unreadable are the same: [NONE]. */
enum class UpdateNetworkRead { NONE, UNMETERED, METERED }

/** Which networks the update download may use. Chosen at each tap and never remembered. */
enum class UpdateDownloadNetwork(val networkType: NetworkType) {
    /** Starts by itself once an unmetered network is there. */
    WIFI_ONLY(NetworkType.UNMETERED),

    /** The user said yes to mobile data for this download. Never while roaming (R25). */
    ANY(NetworkType.NOT_ROAMING);

    /**
     * Whether a download chosen as this may use a network that reads as [read] right now (#563). Wi-Fi only: offline and unreadable never
     * do. Any network: always, because the user said yes to mobile data and a reading of "none" is often only the gap of a handover
     * between Wi-Fi and mobile data; a socket that really has no network fails by itself and the attempt loop retries it.
     */
    fun allows(read: UpdateNetworkRead): Boolean = when (this) {
        WIFI_ONLY -> read == UpdateNetworkRead.UNMETERED
        ANY -> true
    }

    companion object {
        /** The choice a queued job carries in its input data; a job without one (an older queue entry, a changed one) is [ANY]. */
        fun fromWork(name: String?): UpdateDownloadNetwork = entries.firstOrNull { it.name == name } ?: ANY
    }
}

/** What a tap on Update does (W3-G17 3.2). */
sealed interface UpdateTapPlan {
    /** Enqueue a job on [network]; the consent is recorded with it. */
    data class Start(val network: UpdateDownloadNetwork) : UpdateTapPlan

    /** Ask first: the download is big and the network is metered. */
    data object Ask : UpdateTapPlan
}

/** Closed text for the always-on line. */
enum class UpdateTapKind { START_CACHED, START_UNMETERED, START_WAITING, ASK }

object UpdateNetworkChoice {

    /**
     * The table of W3-G17 3.2 as a pure function. [remaining] is the bytes still to fetch, null when unknown.
     * Nothing left to fetch: start at once, only the release JSON is read. Otherwise unmetered starts, metered asks, offline waits.
     */
    fun plan(remaining: Long?, read: UpdateNetworkRead): Pair<UpdateTapKind, UpdateTapPlan> = when {
        remaining == 0L -> UpdateTapKind.START_CACHED to UpdateTapPlan.Start(UpdateDownloadNetwork.ANY)
        read == UpdateNetworkRead.UNMETERED -> UpdateTapKind.START_UNMETERED to UpdateTapPlan.Start(UpdateDownloadNetwork.WIFI_ONLY)
        read == UpdateNetworkRead.METERED -> UpdateTapKind.ASK to UpdateTapPlan.Ask
        else -> UpdateTapKind.START_WAITING to UpdateTapPlan.Start(UpdateDownloadNetwork.WIFI_ONLY)
    }

    /** Reads [UpdateNetworkRead] from the active network; a service that cannot be asked reads as [UpdateNetworkRead.NONE]. */
    fun read(context: Context): UpdateNetworkRead {
        val connectivity = context.getSystemService(ConnectivityManager::class.java) ?: return UpdateNetworkRead.NONE
        val caps = runCatching { connectivity.activeNetwork?.let(connectivity::getNetworkCapabilities) }.getOrNull()
            ?: return UpdateNetworkRead.NONE
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return UpdateNetworkRead.NONE
        return if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)) UpdateNetworkRead.UNMETERED else UpdateNetworkRead.METERED
    }
}
