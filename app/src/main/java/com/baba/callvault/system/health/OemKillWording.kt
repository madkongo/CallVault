/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import com.baba.callvault.system.health.OemKillText.ExitCause
import com.baba.callvault.system.phone.Rom
import com.baba.callvault.system.health.OemKillNotice.Variant
import com.baba.callvault.system.phone.RomFamily
import java.util.Calendar
import java.util.TimeZone

/**
 * Which words the user reads for a phone kill (BabApps #533, design 3.3), chosen from the TEXT of the exit and never from the brand. Pure:
 * the resources behind these words are picked in the UI.
 */
object OemKillWording {

    enum class Body { HONOR, MEMORY, LOCK_CLEAN, RECENTS_CLEAN, VIVO, GENERIC }

    /** The path printed under the Honor text, by the ROM version (design 3.3 table). */
    enum class Where { MAGICOS, EMUI, EMUI_OLD, UNKNOWN }

    fun bodyOf(cause: ExitCause): Body = when (cause) {
        is ExitCause.Memory -> Body.MEMORY
        is ExitCause.OemGesture -> Body.RECENTS_CLEAN
        is ExitCause.OemAuto -> when (cause.feature) {
            OemKillText.Feature.SMART_CLEAN, OemKillText.Feature.POWER_GENIE -> Body.HONOR
            OemKillText.Feature.LOCK_CLEAN -> Body.LOCK_CLEAN
            OemKillText.Feature.CLEANER -> Body.VIVO
            else -> Body.GENERIC
        }
        else -> Body.GENERIC
    }

    /**
     * The one text the card shows (BabApps #558). A Recents clean (the user's Clear all or swipe) is told as a Recents clean in every variant but
     * the cap, so it never gets battery advice. Battery advice is left out when [batteryFree] proves the app is exempt and unrestricted; an
     * unreadable state (null) keeps it.
     */
    enum class Text {
        CAPPED, AGAIN, UNCONFIRMED, UNCONFIRMED_EXEMPT, HONOR, MEMORY, LOCK_CLEAN, RECENTS_CLEAR_ALL, RECENTS_SWIPE, RECENTS_OTHER, VIVO, GENERIC, GENERIC_EXEMPT,

        /** No card (only in the decision line). */
        NONE,
    }

    fun textOf(variant: Variant, cause: ExitCause, batteryFree: Boolean?): Text {
        if (variant == Variant.CAPPED) return Text.CAPPED
        if (cause is ExitCause.OemGesture) return recentsText(cause)
        val free = batteryFree == true
        return when (variant) {
            Variant.CLOSED_AGAIN -> Text.AGAIN
            Variant.CLOSED_UNCONFIRMED -> if (free) Text.UNCONFIRMED_EXEMPT else Text.UNCONFIRMED
            else -> when (bodyOf(cause)) {
                Body.HONOR -> Text.HONOR
                Body.MEMORY -> Text.MEMORY
                Body.LOCK_CLEAN -> Text.LOCK_CLEAN
                Body.RECENTS_CLEAN -> recentsText(cause)
                Body.VIVO -> Text.VIVO
                Body.GENERIC -> if (free) Text.GENERIC_EXEMPT else Text.GENERIC
            }
        }
    }

    private fun recentsText(cause: ExitCause): Text = when (OemKillText.featureOf(cause)) {
        OemKillText.Feature.ONE_KEY_CLEAN -> Text.RECENTS_CLEAR_ALL
        OemKillText.Feature.SWIPE_CLEAN -> Text.RECENTS_SWIPE
        else -> Text.RECENTS_OTHER
    }

    /** Battery use is free: exempt from battery optimisation AND not restricted. true only when both reads say so; a known limit is false; else unknown. */
    fun batteryFree(batteryLimited: Boolean?, backgroundRestricted: Boolean?): Boolean? = when {
        batteryLimited == true || backgroundRestricted == true -> false
        batteryLimited == false && backgroundRestricted == false -> true
        else -> null
    }

    /** The kill's time is printed as the clock alone when it was today, else with its date. */
    fun sameDay(atMillis: Long, nowMillis: Long, zone: TimeZone): Boolean {
        val a = Calendar.getInstance(zone).apply { timeInMillis = atMillis }
        val b = Calendar.getInstance(zone).apply { timeInMillis = nowMillis }
        return a.get(Calendar.YEAR) == b.get(Calendar.YEAR) && a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
    }

    /** The product word the Honor text names ("SmartClean", "PowerGenie"); null when the cause names none. */
    fun featureWord(cause: ExitCause): String? = when ((cause as? ExitCause.OemAuto)?.feature) {
        OemKillText.Feature.SMART_CLEAN -> "SmartClean"
        OemKillText.Feature.POWER_GENIE -> "PowerGenie"
        else -> null
    }

    /** " (3×)" when the phone closed it more than once in the window, else empty. A number and a sign, so no plural grammar is needed. */
    fun countSuffix(count: Int): String = if (count > 1) " ($count×)" else ""

    /** Where in Settings the Honor path is, by ROM. An unknown version prints the search hint, never a guessed path. */
    fun whereOf(rom: Rom): Where = when (rom.family) {
        RomFamily.MAGICOS -> Where.MAGICOS
        RomFamily.EMUI -> when (val major = rom.version?.let { Regex("""\d+""").find(it)?.value?.toIntOrNull() }) {
            null -> Where.UNKNOWN
            else -> if (major >= EMUI_APP_LAUNCH_FROM) Where.EMUI else Where.EMUI_OLD
        }
        else -> Where.UNKNOWN
    }

    /** EMUI 9 moved "App launch" under Battery; before it the list was Phone Manager's Protected apps (dontkillmyapp.com/huawei). */
    private const val EMUI_APP_LAUNCH_FROM = 9
}
