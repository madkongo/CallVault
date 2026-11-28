/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

/**
 * BabApps #463: when the phone reverts our boot-time Wireless debugging at the first unlock ([WirelessDebuggingOffCause.OEM_UNLOCK_REVERT]),
 * CallVault puts it back after [SETTLE_MS], within the revival rules: only a switch WE set (the off is Android's undoing of OUR on), never
 * against the user's wish, a standing refusal, Auto Blocker, a call or a missing Wi-Fi. At most [MAX_REAPPLIES] per boot; a third revert stops,
 * asks the user and says so. Pure: every input is read by the caller right before the write.
 */
object UnlockReapplyPolicy {
    /** After the revert, so the unlock that caused it has settled (OP9: the revert came AT the unlock). */
    const val SETTLE_MS = 5_000L

    /** Re-applies per boot. A phone that reverts a third time is not fought; the user is asked. */
    const val MAX_REAPPLIES = 2

    enum class Block(val text: String) {
        NOT_BUILT_IN("not in built-in mode (the switches are not ours there)"),
        WISH_OFF("the user wants Wireless debugging off"),
        ASKING("the user is being asked who switched it off"),
        REFUSAL("Android's refusal of Wireless debugging stands on this network"),
        AUTO_BLOCKER("Samsung Auto Blocker is blocking"),
        CALL("a call is in progress, or the call state could not be read"),
        NO_WIFI("there is no Wi-Fi"),
        NOT_OFF("Wireless debugging no longer reads off (or cannot be read)"),
        NEWER_CHANGE("the switch changed again since the revert"),
    }

    data class Inputs(
        val usesAdb: Boolean,
        val wish: UserWdWish,
        val refusalStands: Boolean,
        val autoBlocked: Boolean,
        /** null = the call state could not be read: counted as a call. */
        val callInProgress: Boolean?,
        val wifi: WifiState,
        val wdNow: WdState,
        /** The ledger's last change is still that revert (an off by ANDROID with the unlock-revert cause). */
        val lastIsTheRevert: Boolean,
    )

    /** Why the re-apply must not run now, or null when it may (first match wins). G04-E: DURING_CALLS mode must stand down here too. */
    fun blockOf(i: Inputs): Block? = when {
        !i.usesAdb -> Block.NOT_BUILT_IN
        i.wish == UserWdWish.WANTS_OFF -> Block.WISH_OFF
        i.wish == UserWdWish.ASKING -> Block.ASKING
        i.refusalStands -> Block.REFUSAL
        i.autoBlocked -> Block.AUTO_BLOCKER
        i.callInProgress != false -> Block.CALL
        i.wifi != WifiState.CONNECTED -> Block.NO_WIFI
        !i.lastIsTheRevert -> Block.NEWER_CHANGE
        i.wdNow != WdState.OFF -> Block.NOT_OFF
        else -> null
    }

    /** After a revert: put it back (true) while fewer than [MAX_REAPPLIES] were made this boot, else stop and ask (false). */
    fun mayReapplyAfter(reappliedThisBoot: Int): Boolean = reappliedThisBoot < MAX_REAPPLIES

    /** The evidence word the ledger keeps with the revert's change, so the re-apply can tell nothing newer came. */
    const val LEDGER_EVIDENCE = "off, OEM_UNLOCK_REVERT"
}
