/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

/**
 * Who closed the app, read from Android's exit reason and the free text it wrote (BabApps #533, design 2.2). No Android in it: the
 * recorder (to decide whether to bring the app back) and the app (to tell the user, and not to blame them) use the same rules.
 *
 * The caller named in a force-stop text decides, not a tag that follows it: a Settings stop on a phone that also writes an
 * `iAware...[` tag is still the user's. A stop whose caller is `system` with an OEM tag is the phone's own cleaner (Honor's
 * PowerGenie writes exactly that). A stop we cannot place stays [ExitCause.Unknown], which every reader treats as the user's.
 */
object OemKillText {

    /** The phone's maker family, as a closed word. */
    enum class Maker { HONOR_HUAWEI, XIAOMI, VIVO, OPLUS }

    /** The phone feature that did it (closed words; they also pick the wording the user reads). */
    enum class Feature { SMART_CLEAN, POWER_GENIE, LOW_MEM, LOCK_CLEAN, ONE_KEY_CLEAN, SWIPE_CLEAN, CLEANER, GAME_MEMORY, MEMORY, IAWARE_UNNAMED, NONE }

    /** The cause family, as a closed word for the always-on lines. */
    enum class CauseKind { USER, OEM_AUTO, OEM_GESTURE, MEMORY, UPDATE, CRASH, CLOSED, BACKGROUND, UNKNOWN }

    sealed class ExitCause(val kind: CauseKind) {
        /** A closed word for logs. */
        fun word(): String = kind.name

        /** The user, through Settings, the launcher, Active apps or adb. [surface] is the caller's role word, or null. */
        data class User(val surface: String?) : ExitCause(CauseKind.USER)

        /** The phone's cleaner or power manager on its own. */
        data class OemAuto(val maker: Maker, val feature: Feature) : ExitCause(CauseKind.OEM_AUTO)

        /** A Recents clean the user made (Clear all, swipe away): the user's hand, but never a stop on stock Android. */
        data class OemGesture(val maker: Maker, val feature: Feature) : ExitCause(CauseKind.OEM_GESTURE)

        /** A memory kill. [maker] is null when no OEM tag named one. */
        data class Memory(val maker: Maker?, val feature: Feature) : ExitCause(CauseKind.MEMORY)

        data object Update : ExitCause(CauseKind.UPDATE)
        data object Crash : ExitCause(CauseKind.CRASH)
        data object Closed : ExitCause(CauseKind.CLOSED)

        /** A background kill no marker names (an idle eviction, an unnamed OEM text). */
        data object Background : ExitCause(CauseKind.BACKGROUND)

        /** A stop we cannot place; [shapeKey] is reserved for the caller's shape line (never the text). */
        data class Unknown(val shapeKey: String?) : ExitCause(CauseKind.UNKNOWN)
    }

    // ApplicationExitInfo.REASON_* (kept as numbers so the classifier loads nothing from Android).
    private const val REASON_SIGNALED = 2
    private const val REASON_LOW_MEMORY = 3
    private const val REASON_CRASH = 4
    private const val REASON_CRASH_NATIVE = 5
    private const val REASON_ANR = 6
    private const val REASON_INITIALIZATION_FAILURE = 7
    private const val REASON_EXCESSIVE_RESOURCE_USAGE = 9
    private const val REASON_USER_REQUESTED = 10
    private const val REASON_OTHER = 13
    private const val REASON_FREEZER = 14
    private const val REASON_PACKAGE_UPDATED = 15
    private const val REASON_PACKAGE_STATE_CHANGE = 16

    /** One marker row: its text pattern, who wrote it and what it is. Provenance (report file and date) in the comment on each. */
    private enum class Marker(val maker: Maker?, val feature: Feature, val gesture: Boolean, val pattern: Regex) {
        // Eugene, Honor BVL-N49 MagicOS 11, 2026-12-06/07 (r1207.txt): "iAwareR[SmartClean] -1ms(fg-service)".
        SMART_CLEAN(Maker.HONOR_HUAWEI, Feature.SMART_CLEAN, false, Regex("""iaware\w?\[smartclean""")),
        // Eugene, 2026-11-06/09 (14 records): "... (system) iAwareR[PowerGenie abnormal cpu load] -1ms".
        POWER_GENIE(Maker.HONOR_HUAWEI, Feature.POWER_GENIE, false, Regex("""iaware\w?\[powergenie""")),
        // Eugene, 2026-12-05/06: "iAwareR[LowMemQuick](fg-service) -1ms", "iAwareR[LowMem](fg-service) -1ms".
        LOW_MEM(Maker.HONOR_HUAWEI, Feature.LOW_MEM, false, Regex("""iaware\w?\[lowmem""")),
        // Any other iAware tag (iAwareK idle kills): an Honor kill whose feature we do not name.
        IAWARE_UNNAMED(Maker.HONOR_HUAWEI, Feature.IAWARE_UNNAMED, false, Regex("""iaware\w?\[""")),
        // Xiaomi 2201117SG: USER_REQUESTED, importance 400, text "LockScreenClean" (no "stop" in it).
        LOCK_CLEAN(Maker.XIAOMI, Feature.LOCK_CLEAN, false, Regex("""lockscreenclean""")),
        // Xiaomi 2201117SG: OTHER 125 "OneKeyClean" (Clear all in Recents).
        ONE_KEY_CLEAN(Maker.XIAOMI, Feature.ONE_KEY_CLEAN, true, Regex("""onekeyclean""")),
        // Xiaomi 2201117SG: OTHER 400 "SwipeUpClean" (swipe away in Recents).
        SWIPE_CLEAN(Maker.XIAOMI, Feature.SWIPE_CLEAN, true, Regex("""swipeupclean""")),
        // vivo V2445A / V2546A: LOW_MEMORY "cleaner" / "single-cleaner"; "[FORCE STOP] stop <pkg> due to single-cleaner".
        CLEANER(Maker.VIVO, Feature.CLEANER, false, Regex("""(^|[^a-z])(single-)?cleaner($|[^a-z])""")),
        // OnePlus CPH2653 (ColorOS): "[UNKNOWN] grp(gameLowFree)[(fg-service){fg-service}]".
        GAME_MEMORY(Maker.OPLUS, Feature.GAME_MEMORY, false, Regex("""grp\(gamelowfree\)""")),
        // Xiaomi 2602BPC18G: OTHER 400 "normal_mem_pressure".
        MEM_PRESSURE(null, Feature.MEMORY, false, Regex("""normal_mem_pressure""")),
    }

    private val FROM_PID = Regex("""from pid \d{1,10}(?: \(([^)]{0,64})\))?""")
    private val IAWARE_TAG = Regex("""iaware\w?\[""")
    private val USER_CALLER_HINTS = listOf("settings", "launcher", "systemui", "miui.home", "android.home")
    private const val SYSTEM_CALLER = "system"
    private val PACKAGE_CHANGE_REASONS = listOf(
        "setenabledsetting", "movepackageinternal", "clearapplicationprofiledata", "loadprivatepackagesinner", "deletepackagex", "hiding pkg",
    )

    fun classify(reason: Int, description: String?, importance: Int?): ExitCause {
        val text = description?.trim()?.lowercase().orEmpty()
        return when (reason) {
            REASON_USER_REQUESTED -> userRequested(text)
            REASON_OTHER, REASON_SIGNALED, REASON_LOW_MEMORY, REASON_FREEZER, REASON_EXCESSIVE_RESOURCE_USAGE -> background(reason, text)
            REASON_CRASH, REASON_CRASH_NATIVE, REASON_ANR, REASON_INITIALIZATION_FAILURE -> ExitCause.Crash
            REASON_PACKAGE_UPDATED, REASON_PACKAGE_STATE_CHANGE -> ExitCause.Update
            else -> ExitCause.Closed
        }
    }

    private fun background(reason: Int, text: String): ExitCause {
        val marker = Marker.entries.firstOrNull { it.pattern.containsMatchIn(text) }
        return when {
            marker != null -> fromMarker(marker)
            reason == REASON_LOW_MEMORY -> ExitCause.Memory(null, Feature.MEMORY)
            else -> ExitCause.Background
        }
    }

    private fun fromMarker(marker: Marker): ExitCause = when {
        marker.feature == Feature.LOW_MEM || marker.feature == Feature.GAME_MEMORY || marker.feature == Feature.MEMORY ->
            ExitCause.Memory(marker.maker, marker.feature)
        marker.gesture -> ExitCause.OemGesture(requireNotNull(marker.maker), marker.feature)
        else -> ExitCause.OemAuto(requireNotNull(marker.maker), marker.feature)
    }

    private fun userRequested(text: String): ExitCause {
        if (text.isEmpty()) return ExitCause.Closed
        val caller = FROM_PID.find(text)
        if (caller != null) return fromCaller(caller.groupValues[1].trim(), text)
        // No caller: the phone's own text first (a lock-screen clean has no "stop" in it), then the AOSP forms.
        val marker = Marker.entries.firstOrNull { it.pattern.containsMatchIn(text) }
        if (marker != null) return fromMarker(marker)
        val tagless = text.substringAfter(']', text).trim()
        return when {
            tagless.startsWith("fully stop ") && tagless.endsWith(" by user request") -> ExitCause.User("active_apps")
            tagless.endsWith("key shortcut") -> ExitCause.User("key_shortcut")
            tagless.contains("installpackageli") || PACKAGE_CHANGE_REASONS.any { tagless.contains(it) } -> ExitCause.Update
            !text.contains("stop") -> ExitCause.Closed
            else -> ExitCause.Unknown(null)
        }
    }

    /** The caller named in "from pid N (name)" decides; an unnamed caller is adb or the shell: the user. */
    private fun fromCaller(name: String, text: String): ExitCause {
        if (name.isEmpty()) return ExitCause.User("shell")
        if (name == SYSTEM_CALLER) {
            val marker = Marker.entries.firstOrNull { it.pattern.containsMatchIn(text) }
            return if (marker != null && IAWARE_TAG.containsMatchIn(text)) fromMarker(marker) else ExitCause.Unknown(null)
        }
        val role = USER_CALLER_HINTS.firstOrNull { name.contains(it) }
        return ExitCause.User(role ?: "app")
    }

    /** The feature a cause names, or [Feature.NONE]. */
    fun featureOf(cause: ExitCause): Feature = when (cause) {
        is ExitCause.OemAuto -> cause.feature
        is ExitCause.OemGesture -> cause.feature
        is ExitCause.Memory -> cause.feature
        else -> Feature.NONE
    }

    /** The phone's own doing, which the user did not choose: an automatic cleaner, a Recents clean, a named memory kill. */
    fun isPhoneCause(cause: ExitCause): Boolean = cause is ExitCause.OemAuto || cause is ExitCause.OemGesture || cause is ExitCause.Memory
}
