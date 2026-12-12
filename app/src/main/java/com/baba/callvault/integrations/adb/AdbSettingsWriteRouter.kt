/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import com.baba.callvault.server.DebuggingSettingWrite

/** What the app can do about writing `adb_*` settings on this build (BabApps #407). */
enum class AppWriteState {
    /** The app's own write has worked on this build, or the build is older than any that refuses it. */
    WORKS,

    /** The platform refused the app's own write on this build (MANAGE_DEBUGGING). Only a shell can write. */
    BLOCKED,

    /** Android 17 or later, and no write of ours has told us yet. */
    UNKNOWN,
}

/** How the live recorder answered a write. */
enum class RecorderWriteAnswer {
    OK,

    /** A recording is running: nothing may be written, by any route. */
    REFUSED_CALL,

    /** The key or value is not on the recorder's list. */
    REFUSED,
    FAILED,

    /** The setting already holds the value: the recorder wrote nothing (a rewrite restarts adbd on Samsung, BabApps #411). */
    ALREADY,

    /** No recorder, a dead one, or one from an older APK that does not know the call. */
    UNAVAILABLE;

    companion object {
        fun parse(answer: String?): RecorderWriteAnswer = when {
            answer == null -> UNAVAILABLE
            answer == DebuggingSettingWrite.OK || answer.startsWith("${DebuggingSettingWrite.OK}:") -> OK
            answer.startsWith(DebuggingSettingWrite.ALREADY) -> ALREADY
            answer.startsWith(DebuggingSettingWrite.REFUSED_CALL_PREFIX) -> REFUSED_CALL
            answer.startsWith(DebuggingSettingWrite.REFUSED) -> REFUSED
            answer.startsWith(DebuggingSettingWrite.FAILED) -> FAILED
            else -> UNAVAILABLE
        }
    }
}

enum class WriteRoute(val label: String) {
    RECORDER("recorder"), APP_SHELL("app shell"), APP_PUT("app write")
}

enum class WriteOutcome {
    WRITTEN,

    /** A call is in progress; nothing was written. */
    REFUSED_CALL,

    /** The only way left was the app's own write, and this build refuses it. Nothing was written. */
    BLOCKED,
    FAILED,

    /**
     * The setting already held the value, so nothing was written (BabApps #411: on Samsung, writing `adb_enabled=1` over 1
     * restarts adbd and kills our recorder). The state is as wanted, but it is NOT a switch we turned: no ownership is claimed.
     */
    ALREADY_SET,
}

/**
 * Which way to try first.
 *  - [SHELL_FIRST]: the live recorder, then the app's own ADB shell, then the app's own write (owner decision 2026-11-24).
 *  - [APP_FIRST_TO_LEARN]: for a write that SWITCHES OFF something the app might not be able to switch back on. On an
 *    Android 17 build not yet known, the app's own write goes first: if it is refused nothing has changed and the build is
 *    learnt; a shell write first would switch it off and only then show that nothing could switch it on.
 *  - [APP_ONLY]: the revival cycle's off half. Its shell connections die with adbd, so only a write that does not need one
 *    can be followed by the matching switch-on.
 *  - [RESTORE_OWN_OFF]: puts back a Wireless-debugging switch that CallVault itself turned off (the Wi-Fi-join toggle's
 *    pending marker proves it). Undoing our own change is not a new action, so while the toggle is still finishing it
 *    ([ownOffInFlight]) a call in progress does not veto it: a call must not keep the user's switch off. Later, a recovery
 *    waits for the call to end. App write only, and only for `adb_wifi_enabled` = 1 while [ownOffPending]; anything
 *    else with this plan is refused.
 */
enum class WritePlan { SHELL_FIRST, APP_FIRST_TO_LEARN, APP_ONLY, RESTORE_OWN_OFF }

data class SettingWriteResult(val outcome: WriteOutcome, val route: WriteRoute?, val trail: String, val ambiguous: Boolean = false) {
    val written: Boolean get() = outcome == WriteOutcome.WRITTEN

    /** Nothing was written because the setting already held the value; the switch is as wanted but not ours. */
    val alreadySet: Boolean get() = outcome == WriteOutcome.ALREADY_SET
}

/** What is remembered about whether the app's own write works on this build. */
interface AppWriteLatch {
    fun state(): AppWriteState
    fun markWorks()

    /** Remembers the refusal; true when it is the first one seen on this build. */
    fun markBlocked(cause: String): Boolean
}

/** The ways of writing one setting. Each says what it did; none decides anything. */
interface SettingWriteRoutes {
    fun viaRecorder(key: String, value: String): RecorderWriteAnswer
    fun viaAppShell(key: String, value: String): Boolean

    /** The app's own `Settings.Global.put*`; throws what Android throws. */
    fun viaAppPut(key: String, value: String)

    /**
     * What [key] holds right now, only when that read can be trusted (the shell's read, or an app read of 1, which is never
     * redacted); null when it cannot be known. An unreadable value never suppresses a write.
     */
    fun trustedCurrentValue(key: String): Int? = null
}

/**
 * The one decision for every write of an `adb_*` setting (BabApps #407). Free of Android so the order and the rules are
 * unit-tested; [AdbSettingsWriter] supplies the real routes. The callers' own rules (the enable gate, "only undo
 * switches we set", the user's own off) stay in front of this; only HOW the write is made lives here.
 */
object AdbSettingsWriteRouter {

    /** Android's refusal names the permission it wants; a missing WRITE_SECURE_SETTINGS grant does not, and is no "block". */
    private const val BLOCK_PERMISSION = "MANAGE_DEBUGGING"

    fun isBlockRefusal(e: Throwable): Boolean = e is SecurityException && e.message?.contains(BLOCK_PERMISSION) == true

    fun write(
        key: String,
        value: String,
        plan: WritePlan,
        routes: SettingWriteRoutes,
        latch: AppWriteLatch,
        callInProgress: () -> Boolean,
        ownOffPending: Boolean = false,
        ownOffInFlight: Boolean = false,
    ): SettingWriteResult {
        if (plan == WritePlan.RESTORE_OWN_OFF) {
            if (!(ownOffPending && key == "adb_wifi_enabled" && value == "1")) {
                return SettingWriteResult(WriteOutcome.FAILED, null, "the restore plan is only for putting back our own pending switch-off")
            }
            // The call bypass is for the toggle finishing its own action; a later recovery waits for the call to end.
            if (!ownOffInFlight && callInProgress()) return SettingWriteResult(WriteOutcome.REFUSED_CALL, null, "a call is in progress")
            alreadyAtValue(key, value, routes)?.let { return it }
            return appOnly(key, value, latch.state(), routes, latch, StringBuilder())
        }
        // Re-asked right before acting, never trusted from earlier.
        if (callInProgress()) return SettingWriteResult(WriteOutcome.REFUSED_CALL, null, "a call is in progress")
        alreadyAtValue(key, value, routes)?.let { return it }
        val state = latch.state()
        val trail = StringBuilder()
        if (plan == WritePlan.APP_ONLY) return appOnly(key, value, state, routes, latch, trail)
        // No build is assumed to be fine: until an app write of Wireless or USB debugging has worked, this build is unknown.
        if (plan == WritePlan.APP_FIRST_TO_LEARN && state == AppWriteState.UNKNOWN) {
            return appPut(key, value, routes, latch, trail)
        }
        when (val answer = routes.viaRecorder(key, value)) {
            RecorderWriteAnswer.OK -> return SettingWriteResult(WriteOutcome.WRITTEN, WriteRoute.RECORDER, "recorder wrote it")
            RecorderWriteAnswer.REFUSED_CALL -> return SettingWriteResult(WriteOutcome.REFUSED_CALL, null, "the recorder says a recording is running")
            RecorderWriteAnswer.ALREADY -> return SettingWriteResult(WriteOutcome.ALREADY_SET, WriteRoute.RECORDER, "the recorder found $key already $value; nothing written")
            else -> trail.append("recorder: ").append(answer.name.lowercase()).append("; ")
        }
        // A call may have started while the earlier route ran: asked again before each fallback.
        if (callInProgress()) return SettingWriteResult(WriteOutcome.REFUSED_CALL, null, trail.append("a call started meanwhile").toString())
        if (routes.viaAppShell(key, value)) {
            return SettingWriteResult(WriteOutcome.WRITTEN, WriteRoute.APP_SHELL, trail.append("app shell wrote it").toString())
        }
        trail.append("app shell: no; ")
        if (state == AppWriteState.BLOCKED) {
            return SettingWriteResult(WriteOutcome.BLOCKED, null, trail.append("app write skipped: this build refuses it").toString())
        }
        if (callInProgress()) return SettingWriteResult(WriteOutcome.REFUSED_CALL, null, trail.append("a call started meanwhile").toString())
        return appPut(key, value, routes, latch, trail)
    }

    /** The two keys whose rewrite to the same value restarts adbd on Samsung (BabApps #411): never written over themselves. */
    private val GUARDED_KEYS = setOf("adb_wifi_enabled", "adb_enabled")

    /** Read before write: a result when [key] already holds [value] (by a trustworthy read), null when the write is to be made. */
    private fun alreadyAtValue(key: String, value: String, routes: SettingWriteRoutes): SettingWriteResult? {
        if (key !in GUARDED_KEYS || (value != "0" && value != "1")) return null
        val now = routes.trustedCurrentValue(key) ?: return null
        if (now.toString() != value) return null
        return SettingWriteResult(WriteOutcome.ALREADY_SET, null, "$key already reads $value; nothing written")
    }

    /** Only these two keys say whether the app can switch the debugging transports; another key working proves nothing about them. */
    private val LEARNING_KEYS = setOf("adb_wifi_enabled", "adb_enabled")

    private fun appOnly(
        key: String, value: String, state: AppWriteState, routes: SettingWriteRoutes, latch: AppWriteLatch, trail: StringBuilder,
    ): SettingWriteResult {
        if (state == AppWriteState.BLOCKED) {
            return SettingWriteResult(WriteOutcome.BLOCKED, null, "app write skipped: this build refuses it")
        }
        return appPut(key, value, routes, latch, trail)
    }

    private fun appPut(
        key: String, value: String, routes: SettingWriteRoutes, latch: AppWriteLatch, trail: StringBuilder,
    ): SettingWriteResult = try {
        routes.viaAppPut(key, value)
        if (key in LEARNING_KEYS && latch.state() != AppWriteState.WORKS) latch.markWorks()
        SettingWriteResult(WriteOutcome.WRITTEN, WriteRoute.APP_PUT, trail.append("app write worked").toString())
    } catch (e: SecurityException) {
        if (isBlockRefusal(e)) {
            latch.markBlocked("${e.javaClass.simpleName}: ${e.message}")
            SettingWriteResult(WriteOutcome.BLOCKED, null, trail.append("app write refused: ${e.message}").toString())
        } else {
            SettingWriteResult(WriteOutcome.FAILED, null, trail.append("app write refused (not the debugging block): ${e.message}").toString())
        }
    } catch (e: Exception) {
        SettingWriteResult(WriteOutcome.FAILED, null, trail.append("app write failed: ${e.javaClass.simpleName}: ${e.message}").toString())
    }
}

/** Whether a switch we are about to turn off could be turned on again later (owner decision 3, 2026-11-24). */
object WriteRestorePolicy {
    /**
     * True when this build refuses the app's own write and nothing else brings the switch back: the live recorder is
     * mortal and a shell connection dies with adbd. [secondWayBack] is the off-Wi-Fi listener armed with USB debugging
     * on, a way into the phone that needs no Wireless debugging.
     */
    fun cannotRestoreLater(state: AppWriteState, secondWayBack: Boolean): Boolean =
        state == AppWriteState.BLOCKED && !secondWayBack
}
