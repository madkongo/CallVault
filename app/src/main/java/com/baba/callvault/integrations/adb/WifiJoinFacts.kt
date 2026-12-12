/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.net.Inet4Address
import java.net.NetworkInterface

/**
 * One line of facts about the Wi-Fi the phone has just joined, for the journal (BabApps item 143).
 *
 * The Pixel 8 report could not say whether the network was usable (validated, captive), or whether the phone was
 * itself the hotspot — its first pairing showed the phone's own address as 192.168.33.1 — and Wireless debugging
 * is not served on a phone's own hotspot. Nothing here needs a permission beyond ACCESS_NETWORK_STATE. What
 * Android will not tell an app (whether the network is one the user already trusted for Wireless debugging, and
 * whether its "Allow on this network?" prompt is waiting) is written as "unreadable", never guessed.
 */
object WifiJoinFacts {

    /** Interface names phones use for their own access point (hotspot, Wi-Fi Direct, tethering). */
    private val AP_INTERFACE = Regex("^(ap\\d*|swlan\\d*|wlan[1-9]\\d*|softap\\d*|p2p-.*|wigig\\d*)$")

    @Suppress("DEPRECATION") // allNetworks: a synchronous "right now" answer, like WifiState.of.
    fun describe(context: Context): String = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return "connectivity service unavailable"
        val wifi = cm.allNetworks.filter { cm.getNetworkCapabilities(it)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true }
        val nets = if (wifi.isEmpty()) "no Wi-Fi network" else wifi.joinToString("; ") { network ->
            val caps = cm.getNetworkCapabilities(network)
            val link = cm.getLinkProperties(network)
            val own = link?.linkAddresses?.mapNotNull { it.address?.hostAddress }.orEmpty()
            val gateways = link?.routes?.filter { it.isDefaultRoute }?.mapNotNull { it.gateway?.hostAddress }.orEmpty()
            // The phone is the gateway (its own address is the default route's next hop), or it has an address
            // ending .1 and no gateway at all: both are what an access point looks like from the inside.
            val ownIsGateway = own.any { it in gateways } ||
                (gateways.isEmpty() && own.any { it.endsWith(".1") && !it.contains(':') })
            "iface=${link?.interfaceName ?: "?"} validated=${caps?.has(NetworkCapabilities.NET_CAPABILITY_VALIDATED)} " +
                "internet=${caps?.has(NetworkCapabilities.NET_CAPABILITY_INTERNET)} " +
                "captive=${caps?.has(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)} " +
                "own=$own gateway=$gateways phoneIsGateway=$ownIsGateway"
        }
        "$nets; apLikeInterfacesUp=${accessPointInterfaces()}; known-or-new=unreadable (Android does not tell apps)"
    }.getOrElse { "could not read the network (${it.javaClass.simpleName})" }

    private fun NetworkCapabilities.has(capability: Int): Boolean = hasCapability(capability)

    /** Our own access-point style interfaces that are up with an IPv4 address: the phone is serving a hotspot. */
    private fun accessPointInterfaces(): String = runCatching {
        val up = NetworkInterface.getNetworkInterfaces().toList()
            .filter { runCatching { it.isUp }.getOrDefault(false) && AP_INTERFACE.matches(it.name) }
            .mapNotNull { nif ->
                val v4 = nif.inetAddresses.toList().filterIsInstance<Inet4Address>().firstOrNull()?.hostAddress
                if (v4 == null) null else "${nif.name} $v4"
            }
        if (up.isEmpty()) "none up" else up.joinToString(", ")
    }.getOrDefault("unreadable")
}
