/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import com.baba.callvault.BuildConfig
import com.baba.callvault.utils.AppLogger

/**
 * DEBUG BUILDS ONLY: makes this phone look like it has Samsung Auto Blocker on, off, or unreadable, so the whole path
 * (stand-down, notice, Home card) can be run on a phone that has none (BabApps #418). A release build never reads it. Set it
 * with the debug receiver. It replaces only the two READS ([AutoBlocker.readKey], [AutoBlocker.rampartInstalled]); every
 * decision downstream is the real one.
 */
object AutoBlockerFault {
    const val ON = "on"
    const val OFF = "off"

    /** The key cannot be read and the package is there: the verdict then rests on our own symptom. */
    const val UNREADABLE = "unreadable"
    private const val KEY = "fault"

    fun mode(context: Context): String? =
        if (BuildConfig.DEBUG) AutoBlockerStore.prefs(context).getString(KEY, null) else null

    fun set(context: Context, mode: String?) {
        if (!BuildConfig.DEBUG) return
        AutoBlockerStore.prefs(context).edit().apply { if (mode == null) remove(KEY) else putString(KEY, mode) }.commit()
    }
}

/** Own small preference file: nothing here is a setting. */
internal object AutoBlockerStore {
    const val FILE = "cv_auto_blocker"
    fun prefs(context: Context) = context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
}

/**
 * Samsung Auto Blocker (BabApps #418): while `rampart_blocked_adb_cmd` is 1, Samsung's AdbService turns USB AND Wireless
 * debugging off whenever either changes, and greys both switches. adbd stops and every recorder dies with it, in every
 * CallVault mode. There is no bypass and no per-app exclusion; the only fix is the user turning Auto Blocker off, and One UI 8.5+
 * turns it back on 30 minutes later unless "Turn on automatically" is off too (docs: field-kb 2026-11-24-samsung-auto-blocker).
 *
 * Detected by probe, not by brand:
 *  1. the key itself, read by the app (hidden keys throw SecurityException for an app: then it is UNREADABLE);
 *  2. the package `com.samsung.android.rampart` (a probe of Samsung's Auto Blocker, not a brand lookup);
 *  3. our own symptom: a debugging switch we turned on and adbd stayed stopped ([noteSymptom]).
 * The symptom alone never claims it ([AutoBlockerPolicy]). The shell can read the key only while a recorder is alive, which
 * a block ends, so those reads ([recordShellRead]) feed the report, not the verdict.
 *
 * Every verdict change and every unknown goes to the always-on timeline, never only to AppLogger.
 */
object AutoBlocker {

    private const val TAG = "CV:AutoBlocker"
    const val KEY_BLOCKED_ADB = "rampart_blocked_adb_cmd"
    const val PACKAGE = "com.samsung.android.rampart"
    private const val PREF_SYMPTOM_AT = "symptom_at_ms"
    private const val PREF_SHELL_AT = "shell_read_at_ms"
    private const val PREF_SHELL_TEXT = "shell_read_text"

    /** The shell is asked at most this often while a recorder is alive: a report line, not a watch. */
    private const val SHELL_READ_EVERY_MS = 30 * 60_000L

    @Volatile private var lastLogged: String? = null

    /** The key as an app sees it. */
    fun readKey(context: Context): AutoBlockerKeyRead {
        when (AutoBlockerFault.mode(context)) {
            AutoBlockerFault.ON -> return AutoBlockerKeyRead.ON
            AutoBlockerFault.OFF -> return AutoBlockerKeyRead.OFF
            AutoBlockerFault.UNREADABLE -> return AutoBlockerKeyRead.UNREADABLE
        }
        return try {
            if (Settings.Secure.getInt(context.contentResolver, KEY_BLOCKED_ADB) == 1) AutoBlockerKeyRead.ON else AutoBlockerKeyRead.OFF
        } catch (_: Settings.SettingNotFoundException) {
            AutoBlockerKeyRead.ABSENT
        } catch (_: SecurityException) {
            AutoBlockerKeyRead.UNREADABLE
        } catch (e: RuntimeException) {
            noteUnknownOnce(context, "reading $KEY_BLOCKED_ADB threw ${e.javaClass.simpleName}: ${e.message}")
            AutoBlockerKeyRead.UNREADABLE
        }
    }

    /** Whether Samsung's Auto Blocker package is on the phone. Needs the manifest's `<queries>` entry on Android 11+. */
    fun rampartInstalled(context: Context): Boolean {
        if (AutoBlockerFault.mode(context) != null) return true
        return try {
            context.packageManager.getPackageInfo(PACKAGE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (e: RuntimeException) {
            noteUnknownOnce(context, "looking for $PACKAGE threw ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    /** The conclusion now. Cheap: one settings read and one package lookup; any thread. Says so in the always-on timeline when it changes. */
    fun verdict(context: Context, nowMs: Long = System.currentTimeMillis()): AutoBlockerVerdict {
        val app = context.applicationContext
        val key = readKey(app)
        val installed = rampartInstalled(app)
        val at = AutoBlockerStore.prefs(app).getLong(PREF_SYMPTOM_AT, 0L)
        val age = if (at > 0L) nowMs - at else null
        val verdict = AutoBlockerPolicy.decide(key, installed, age)
        logChange(app, verdict, key, installed, age)
        return verdict
    }

    fun isBlocking(context: Context): Boolean = verdict(context).blocking

    /**
     * A debugging switch we turned on (written, answered ok) did not hold: adbd still reads stopped after the wait. Blocking call
     * path only (a revival thread), never the main thread.
     */
    fun noteSymptom(context: Context, why: String, nowMs: Long = System.currentTimeMillis()) {
        val app = context.applicationContext
        AutoBlockerStore.prefs(app).edit().putLong(PREF_SYMPTOM_AT, nowMs).commit()
        runCatching { TransportTimeline.event(app, "Auto Blocker symptom: $why; ${describe(app, nowMs)}") }
    }

    /** A recorder answers, so adbd is up and nothing is blocking: the symptom is over. Cheap when none is held; safe on the main thread. */
    fun noteRecorderAlive(context: Context) {
        val prefs = AutoBlockerStore.prefs(context.applicationContext)
        if (prefs.getLong(PREF_SYMPTOM_AT, 0L) == 0L) return
        prefs.edit().remove(PREF_SYMPTOM_AT).apply()
        runCatching { TransportTimeline.event(context, "Auto Blocker symptom cleared: a recorder answers, so adbd is up") }
    }

    /** The Auto Blocker key (or a debugging switch) changed: whatever we inferred is stale, so the next relaunch may try again. */
    fun noteKeyChanged(context: Context) {
        val app = context.applicationContext
        val prefs = AutoBlockerStore.prefs(app)
        if (prefs.getLong(PREF_SYMPTOM_AT, 0L) != 0L) prefs.edit().remove(PREF_SYMPTOM_AT).apply()
        runCatching { TransportTimeline.event(app, "Auto Blocker key changed; now ${describe(app, System.currentTimeMillis())}") }
    }

    /**
     * While a recorder is alive (so adbd is up and Auto Blocker is not blocking it), ask the shell for the keys an app cannot
     * read: whether it is armed, and whether it turns itself back on. Blocking (a binder call): off the main thread. At most
     * every [SHELL_READ_EVERY_MS], and only where Samsung's package exists.
     */
    fun recordShellRead(context: Context, nowMs: Long = System.currentTimeMillis(), force: Boolean = false) {
        val app = context.applicationContext
        if (!rampartInstalled(app)) return
        val prefs = AutoBlockerStore.prefs(app)
        if (!force && nowMs - prefs.getLong(PREF_SHELL_AT, 0L) < SHELL_READ_EVERY_MS) return
        fun read(dump: String): String = when (val r = AdbSettingsWriter.readShell(dump)) {
            is ShellRead.Value -> r.value.toString()
            ShellRead.Unreadable -> "unreadable"
            ShellRead.NoRecorder -> "no recorder"
            ShellRead.NoInfo -> "no answer"
        }
        val blocked = read("setting_rampart_blocked_adb_cmd")
        if (blocked == "no recorder" || blocked == "no answer") return // nothing learnt: ask again at the next tick
        val text = "blocked_adb_cmd=$blocked main_switch=${read("setting_rampart_main_switch")} turn_on_automatically=${read("setting_rampart_auto_enabled")}"
        prefs.edit().putLong(PREF_SHELL_AT, nowMs).putString(PREF_SHELL_TEXT, text).commit()
        runCatching { TransportTimeline.event(app, "Auto Blocker as the shell reads it (recorder alive): $text") }
    }

    /** One line for the debug report. */
    fun reportLine(context: Context, nowMs: Long = System.currentTimeMillis()): String {
        val app = context.applicationContext
        val prefs = AutoBlockerStore.prefs(app)
        val shell = prefs.getString(PREF_SHELL_TEXT, null)?.let {
            "; last shell read ${(nowMs - prefs.getLong(PREF_SHELL_AT, 0L)) / 60_000} min ago: $it"
        }.orEmpty()
        val fault = AutoBlockerFault.mode(app)?.let { "; DEBUG FAKE '$it' is set" }.orEmpty()
        return describe(app, nowMs) + shell + fault
    }

    private fun describe(context: Context, nowMs: Long): String {
        val key = readKey(context)
        val installed = rampartInstalled(context)
        val at = AutoBlockerStore.prefs(context).getLong(PREF_SYMPTOM_AT, 0L)
        val age = if (at > 0L) nowMs - at else null
        val verdict = AutoBlockerPolicy.decide(key, installed, age)
        return "${verdict.text} [key=$key, package $PACKAGE ${if (installed) "present" else "absent"}, " +
            "own symptom ${age?.let { "${it / 1000}s ago" } ?: "none"}]"
    }

    private fun logChange(context: Context, verdict: AutoBlockerVerdict, key: AutoBlockerKeyRead, installed: Boolean, age: Long?) {
        val now = "$verdict/$key/$installed"
        if (now == lastLogged) return
        val first = lastLogged == null
        lastLogged = now
        // The first look on a phone with no sign of it is the ordinary case: not a line.
        if (first && verdict == AutoBlockerVerdict.NO_SIGNAL && !installed) return
        val line = "Auto Blocker: ${verdict.text} [key=$key, package ${if (installed) "present" else "absent"}, own symptom ${age?.let { "${it / 1000}s ago" } ?: "none"}]"
        AppLogger.i(TAG, line)
        runCatching { TransportTimeline.event(context, line) }
    }

    private val unknownSaid = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** An unknown is said once per kind: a read that failed must not pass for a clean answer. */
    private fun noteUnknownOnce(context: Context, what: String) {
        if (!unknownSaid.add(what)) return
        AppLogger.w(TAG, what)
        runCatching { TransportTimeline.event(context, "Auto Blocker: $what") }
    }

    /** Debug receiver only: forgets the symptom, the shell memory and the told-once state, so a run starts from nothing. */
    internal fun forgetForDebug(context: Context) {
        if (!BuildConfig.DEBUG) return
        val keep = AutoBlockerFault.mode(context)
        AutoBlockerStore.prefs(context).edit().clear().apply { if (keep != null) putString("fault", keep) }.commit()
        lastLogged = null
        unknownSaid.clear()
    }

    internal fun forgetLogStateForTest() { lastLogged = null; unknownSaid.clear() }
}
