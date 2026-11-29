package com.baba.callvault.integrations.adb

import android.content.Context
import android.widget.Toast
import com.baba.callvault.R

/**
 * The shared start of "Pair again" on Home and in Settings (BabApps N2-070). Pairing needs the phone on a Wi-Fi
 * network, so with Wi-Fi proven off we say so at the tap instead of opening the system page and a service that
 * would only end with the same message minutes later. An unreadable state never blocks: the service decides.
 */
object PairAgain {
    fun mayStart(wifi: WifiState): Boolean = wifi != WifiState.NOT_CONNECTED

    /** Returns true when pairing was started (the caller then opens Wireless debugging's page). */
    fun begin(context: Context): Boolean {
        if (!mayStart(WifiState.of(context))) {
            Toast.makeText(context, R.string.notif_pairing_fail_no_wifi, Toast.LENGTH_LONG).show()
            return false
        }
        AdbPairingService.start(context)
        return true
    }
}
