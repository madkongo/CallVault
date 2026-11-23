/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.os.Build
import android.provider.Settings
import com.baba.callvault.BuildConfig
import com.baba.callvault.server.DebuggingSettingWrite
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.system.updates.CallInProgressGate
import com.baba.callvault.utils.AppLogger
import java.util.concurrent.atomic.AtomicReference

/**
 * DEBUG BUILDS ONLY: makes the app's own writes to the `adb_*` settings throw what Android 17 QPR3 Beta 3+ throws, so the
 * whole block-handling path can be run on a phone or emulator that does not refuse them (BabApps #407). A release build
 * never reads the flag. Set it with the debug receiver (`A17WriteBlockDebugReceiver`).
 */
object AdbSettingsFault {

    const val MESSAGE = "Permission denial, must have one of: [android.permission.MANAGE_DEBUGGING]"
    private const val KEY = "debug_inject"

    fun isInjected(context: Context): Boolean =
        BuildConfig.DEBUG && AdbWriteBlockStore.prefs(context).getBoolean(KEY, false)

    fun set(context: Context, on: Boolean) {
        if (!BuildConfig.DEBUG) return
        AdbWriteBlockStore.prefs(context).edit().putBoolean(KEY, on).commit()
    }

    /** Throws the platform's own refusal when the debug switch is on. */
    fun throwIfInjected(context: Context) {
        if (isInjected(context)) throw SecurityException(MESSAGE)
    }
}

/** The small preference file behind the write-block memory, the "told once" flag and the shutdown record. Its own file: no setting lives here. */
internal object AdbWriteBlockStore {
    const val FILE = "cv_adb_write_block"
    fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}

/** Debug receiver only: forgets what was learnt about this build, so a run can start again from "unknown". */
object AdbWriteBlockStoreForDebug {
    fun forget(context: Context) {
        if (!BuildConfig.DEBUG) return
        AdbWriteBlockStore.prefs(context).edit().remove("fingerprint").remove("state").remove("cause").remove("told_fingerprint").commit()
    }
}

/**
 * Whether the app may write on this build, remembered per `Build.FINGERPRINT` so a new build gets another try (the
 * hilight-plus pattern). Written with `commit()`: a kill right after the refusal must not forget it, or the next switch-off
 * would be made on a build that cannot switch it back on.
 */
class PrefsAppWriteLatch(
    context: Context,
    private val fingerprint: String = Build.FINGERPRINT,
    private val sdk: Int = Build.VERSION.SDK_INT,
    private val firstBlockableSdk: Int = AdbSettingsWriter.firstBlockableSdk,
) : AppWriteLatch {

    private val prefs = AdbWriteBlockStore.prefs(context)

    private fun stored(): String? =
        if (prefs.getString(KEY_FINGERPRINT, null) == fingerprint) prefs.getString(KEY_STATE, null) else null

    override fun state(): AppWriteState = when (stored()) {
        STATE_BLOCKED -> AppWriteState.BLOCKED
        STATE_WORKS -> AppWriteState.WORKS
        else -> if (sdk >= firstBlockableSdk) AppWriteState.UNKNOWN else AppWriteState.WORKS
    }

    override fun markWorks() {
        if (stored() == STATE_WORKS) return
        prefs.edit().putString(KEY_FINGERPRINT, fingerprint).putString(KEY_STATE, STATE_WORKS).remove(KEY_CAUSE).commit()
    }

    override fun markBlocked(cause: String): Boolean {
        val first = stored() != STATE_BLOCKED
        prefs.edit().putString(KEY_FINGERPRINT, fingerprint).putString(KEY_STATE, STATE_BLOCKED).putString(KEY_CAUSE, cause).commit()
        return first
    }

    private companion object {
        const val KEY_FINGERPRINT = "fingerprint"
        const val KEY_STATE = "state"
        const val KEY_CAUSE = "cause"
        const val STATE_BLOCKED = "blocked"
        const val STATE_WORKS = "works"
    }
}

/**
 * The one place that writes an `adb_*` global setting (BabApps #407): Wireless debugging, USB debugging, the pairing
 * time limit and Honor's charge-only switch.
 *
 * Android 17 QPR3 Beta 3+ makes the app's own `Settings.Global.putInt` for those keys throw (MANAGE_DEBUGGING); the shell
 * can still write them. So the order is the live recorder (either host), then the app's own ADB shell connection, then the
 * app's own write ([AdbSettingsWriteRouter]). The callers' rules are untouched and stay in front; a write during a call is
 * refused here as well, asked again right before acting.
 */
object AdbSettingsWriter {

    private const val TAG = "CV:AdbWrite"
    const val WD = "adb_wifi_enabled"
    const val USB = "adb_enabled"
    private const val CONNECTION_TIME = "adb_allowed_connection_time"
    private const val SHELL_CAP_MS = 4_000L

    /** A little over the recorder's own 10 s cap on a `settings` command. */
    private const val RECORDER_CAP_MS = 12_000L
    private const val SHELL_DONE = "cv-setting-done"

    /** The first Android API level whose QPR3 betas refuse the app's own write (Android 17 is API 37). Tests lower it. */
    @Volatile internal var firstBlockableSdk = 37

    /** The app's own ADB shell connection as a way to write; replaced in unit tests, where no connection can exist. */
    @Volatile internal var appShellRoute: (Context, String, String) -> Boolean = ::viaOwnAdbShell

    fun appWriteState(context: Context): AppWriteState = PrefsAppWriteLatch(context).state()

    /**
     * Writes [key] = [value] as the plan says and logs the outcome in the always-on timeline. Blocking (a binder call and
     * possibly a shell round trip): never on the main thread.
     */
    fun write(context: Context, key: String, value: String, plan: WritePlan = WritePlan.SHELL_FIRST): SettingWriteResult {
        val app = context.applicationContext
        val latch = PrefsAppWriteLatch(app)
        var firstRefusal = false
        val seen = object : AppWriteLatch by latch {
            override fun markBlocked(cause: String): Boolean = latch.markBlocked(cause).also { if (it) firstRefusal = true }
        }
        val routes = RealRoutes(app)
        val result = AdbSettingsWriteRouter.write(
            key = key,
            value = value,
            plan = plan,
            routes = routes,
            latch = seen,
            callInProgress = { callInProgress(app) },
            mayBeBlocked = Build.VERSION.SDK_INT >= firstBlockableSdk,
        )
        if (firstRefusal) {
            say(app, "this build of Android refuses the app's own write of $key (MANAGE_DEBUGGING is required, the shell has it); " +
                "remembered for build ${Build.FINGERPRINT}; from now on adb_* settings are written through the recorder or the app's ADB shell only")
        }
        say(app, "setting write $key=$value plan=$plan: ${result.outcome}${result.route?.let { " via ${it.label}" }.orEmpty()} (${result.trail}${routes.recorderSaid?.let { "; the recorder said: $it" }.orEmpty()})")
        return result
    }

    /** The Settings row's USB-debugging switch. True when it was written. */
    fun writeUsbDebugging(context: Context, turnOn: Boolean): Boolean =
        write(context, USB, if (turnOn) "1" else "0").written

    /**
     * Whether switching Wireless debugging off now would leave nothing able to switch it on later: this build refuses the
     * app's own write, and there is no second way into the phone ([WriteRestorePolicy]).
     */
    fun cannotRestoreLater(context: Context): Boolean = WriteRestorePolicy.cannotRestoreLater(
        state = appWriteState(context),
        secondWayBack = AdbShell.isLoopbackArmed(context) && AdbShell.isUsbDebuggingEnabled(context),
    )

    /** A wrongly-held guess about the state of a call is worse than a refused write: any doubt reads as "a call". */
    private fun callInProgress(context: Context): Boolean =
        runCatching { CallInProgressGate.isCallInProgress(context) }.getOrDefault(true)

    private fun say(context: Context, line: String) {
        AppLogger.i(TAG, line)
        runCatching { TransportTimeline.event(context, line) }
    }

    private class RealRoutes(private val context: Context) : SettingWriteRoutes {

        /** What the recorder last said, for the log: its own words are the only record of why a shell write failed. */
        var recorderSaid: String? = null

        override fun viaRecorder(key: String, value: String): RecorderWriteAnswer {
            val recorder = RecorderConnection.service?.takeIf { it.asBinder().isBinderAlive } ?: return RecorderWriteAnswer.UNAVAILABLE
            // Bounded: a hung recorder must not hold the caller (the binder call itself cannot be cancelled).
            val answer = BoundedCall.run("cv-recorder-setting-write", RECORDER_CAP_MS) {
                try {
                    recorder.setDebuggingSetting(key, value)
                } catch (e: Exception) {
                    // A recorder from an older APK throws for a call it does not know; a dead one throws too. Same answer.
                    AppLogger.d(TAG, "The recorder could not write $key: ${e.javaClass.simpleName}: ${e.message}")
                    null
                }
            }
            recorderSaid = answer ?: "no answer (dead, too old or did not finish in $RECORDER_CAP_MS ms)"
            return RecorderWriteAnswer.parse(answer)
        }

        override fun viaAppShell(key: String, value: String): Boolean = appShellRoute(context, key, value)

        override fun viaAppPut(key: String, value: String) {
            AdbSettingsFault.throwIfInjected(context)
            val cr = context.contentResolver
            val saved = if (key == CONNECTION_TIME) Settings.Global.putLong(cr, key, value.toLong()) else Settings.Global.putInt(cr, key, value.toInt())
            check(saved) { "Settings.Global.put returned false for $key" }
        }
    }

    /**
     * The app's own ADB connection, if one is open right now: `settings put global`, as the shell. Never opens a connection
     * (that is what switches Wireless debugging on). Bounded: the check and the stream run on their own thread and are
     * closed when the cap passes, as the shell probe does.
     */
    private fun viaOwnAdbShell(context: Context, key: String, value: String): Boolean {
        if (DebuggingSettingWrite.refusal(key, value) != null) return false
        val stream = AtomicReference<io.github.muntashirakon.adb.AdbStream?>(null)
        return BoundedCall.run("cv-adb-setting-write", SHELL_CAP_MS, onTimeout = { stream.get()?.close() }) {
            if (!AdbConnectionManager.getInstance(context).isConnected) return@run false
            val s = AdbShell.openShell(context, "settings put global $key $value && echo $SHELL_DONE")
            stream.set(s)
            s.use { ShellOutputRead.readInto(it.openInputStream(), StringBuffer()) { text -> text.contains(SHELL_DONE) } }
        } == true
    }
}
