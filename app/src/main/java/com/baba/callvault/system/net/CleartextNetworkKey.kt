/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.net

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TelephonyNetworkSpecifier
import android.net.wifi.WifiInfo
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.server.BssidPrivacy

/**
 * Which network an http OK belongs to (W3-G13 §17.6; carry line r4 LOW-4). Null means "cannot tell": ask, keep nothing.
 *
 * - Wi-Fi: the salted BSSID key ([BssidPrivacy.key], never the BSSID itself) when the BSSID is readable, else
 *   `wifi-h:<networkHandle>`, which lasts one connection (an unreadable Wi-Fi asks again after a reconnect: PIN-10). Mesh
 *   Wi-Fi has one BSSID per access point, so roaming between them asks again too. Accepted limit (security r1 LOW-1): a
 *   cloned BSSID (an "evil twin" access point) gives the same key, so an OK given at home holds there too. That adds no
 *   exposure beyond plain http itself, which anyone on the path can already read; https is the protection, and the dialog
 *   says so.
 * - Cellular: `cell:` + a salted one-way key of the carrier's MCC+MNC (security r1 LOW-2: a CGNAT or private address on one
 *   carrier is another device on the next one, or on the other SIM). The MCC+MNC is that network's subscription's
 *   (`TelephonyNetworkSpecifier`), else the default data SIM's, read with no permission; it is never logged or stored, only
 *   its key. Unreadable → null (ask, keep nothing).
 * - A VPN: never one shared key (LOW-4: one `vpn` key would carry an OK for `192.168.1.5` from the home Wi-Fi to a stranger's,
 *   with LAN bypass). Keyed `vpn/` + the key of the network under the VPN, so the same Wi-Fi with the VPN on and off are two
 *   networks (security r1 LOW-2: `192.168.x.y` can be the office through the VPN and a home device without it).
 *   `NetworkCapabilities.getUnderlyingNetworks()` is a system API, not in the public SDK (javap of android-35/36/37
 *   android.jar), so the network under the VPN is chosen among the non-VPN Wi-Fi and cellular networks with internet
 *   (general r1 H2: "Mobile data always active", on by default on Pixel/AOSP, keeps a background cellular network up beside
 *   the Wi-Fi):
 *   1. those with `NET_CAPABILITY_FOREGROUND` (a background network, kept up only for a fast switch-over, has none);
 *   2. of those, the `NET_CAPABILITY_VALIDATED` ones, when there are any;
 *   3. still more than one: the one Android makes the default, which is the Wi-Fi when exactly one of them is Wi-Fi
 *      (📐 from the platform's network ranking, which puts a validated Wi-Fi above cellular; not measured on a phone);
 *   4. otherwise none or several: null (ask). When NO candidate has the foreground flag (a device may drop it under a VPN),
 *      the one candidate gives the key when it is VALIDATED and no other physical network exists; else null. The same on every API level (no SDK_INT gate).
 * - Anything else, or a failed read: null.
 */
object CleartextNetworkKey {

    /** One network, as much as the key needs of it. */
    data class Net(
        val isVpn: Boolean,
        val isWifi: Boolean,
        val isCellular: Boolean,
        val bssid: String?,
        val handle: Long,
        /** `NET_CAPABILITY_FOREGROUND`: false for a network kept up in the background (mobile data always active). */
        val isForeground: Boolean = true,
        /** `NET_CAPABILITY_VALIDATED`: Android reached the internet through it. */
        val isValidated: Boolean = true,
        /** A cellular network's carrier, MCC+MNC (5 or 6 digits), or null when unread. In memory only, never logged. */
        val carrier: String? = null,
    )

    /** The BSSID Android hands out when the app may not see the real one. */
    private const val REDACTED_BSSID = "02:00:00:00:00:00"

    /** The key for [active] (the default network); [others] are every network with internet, for the VPN case. */
    fun keyOf(active: Net?, others: List<Net>, salt: String): String? {
        active ?: return null
        if (!active.isVpn) return physicalKey(active, salt)
        return underTheVpn(others)?.let { physicalKey(it, salt) }?.let { VPN_PREFIX + it }
    }

    /** The one network a VPN runs over (steps 1-4 above), or null when that cannot be told. */
    internal fun underTheVpn(others: List<Net>): Net? {
        val physical = others.filter { !it.isVpn && (it.isWifi || it.isCellular) }
        val foreground = physical.filter { it.isForeground }
        // No network says it is in the foreground (a device may drop the flag under a VPN): only a single validated one is clear.
        // Exactly one physical network, and validated: another one that is not validated could be a LAN-only Wi-Fi (security r3 LOW-F).
        if (foreground.isEmpty()) return physical.singleOrNull()?.takeIf { it.isValidated }
        val candidates = foreground.filter { it.isValidated }.ifEmpty { foreground }
        candidates.singleOrNull()?.let { return it }
        return candidates.filter { it.isWifi }.singleOrNull()
    }

    /** MCC (3 digits) + MNC (2 or 3), digits only. */
    private fun isCarrier(s: String): Boolean = s.length in CARRIER_DIGITS && s.all { it in '0'..'9' }

    private val CARRIER_DIGITS = 5..6

    /** A VPN's key starts with this, so a network with the VPN on is never the same network with it off. */
    private const val VPN_PREFIX = "vpn/"

    private fun physicalKey(net: Net, salt: String): String? = when {
        net.isWifi -> {
            val bssid = net.bssid?.takeIf { it.isNotBlank() && !it.equals(REDACTED_BSSID, ignoreCase = true) }
            if (bssid != null && salt.isNotBlank()) "wifi:" + BssidPrivacy.key(bssid, salt) else "wifi-h:${net.handle}"
        }
        net.isCellular -> net.carrier?.takeIf { isCarrier(it) && salt.isNotBlank() }?.let { "cell:" + BssidPrivacy.key("cell:$it", salt) }
        else -> null
    }

    /** The MCC+MNC of the cellular network [caps] describes: its own subscription, else the default data SIM. Null when unread. */
    private fun carrierFor(context: Context, caps: NetworkCapabilities): String? = runCatching {
        val subId = (caps.networkSpecifier as? TelephonyNetworkSpecifier)?.subscriptionId
            ?.takeIf { it != SubscriptionManager.INVALID_SUBSCRIPTION_ID }
            ?: SubscriptionManager.getDefaultDataSubscriptionId()
        if (subId == SubscriptionManager.INVALID_SUBSCRIPTION_ID) return@runCatching null
        context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(subId)?.networkOperator?.takeIf { it.isNotBlank() }
    }.getOrNull()

    /** The key for the network this phone sends on now. Any failed read gives null (ask). */
    fun current(context: Context): String? = runCatching {
        val cm = context.getSystemService(ConnectivityManager::class.java) ?: return@runCatching null
        val active = cm.activeNetwork?.let { n -> cm.getNetworkCapabilities(n)?.let { netOf(context, n.networkHandle, it) } }
        @Suppress("DEPRECATION")
        val all = cm.allNetworks.mapNotNull { n ->
            cm.getNetworkCapabilities(n)?.takeIf { it.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) }?.let { netOf(context, n.networkHandle, it) }
        }
        keyOf(active, all, AppPreferences(context).getAccessPointKeySalt())
    }.getOrNull()

    private fun netOf(context: Context, handle: Long, caps: NetworkCapabilities) = Net(
        isVpn = caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN),
        isWifi = caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI),
        isCellular = caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR),
        bssid = (caps.transportInfo as? WifiInfo)?.bssid,
        handle = handle,
        isForeground = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_FOREGROUND),
        isValidated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED),
        carrier = if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) carrierFor(context, caps) else null,
    )
}
