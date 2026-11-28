/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

@file:OptIn(com.baba.callvault.utils.safelog.LegacyAlwaysOnLine::class)

package com.baba.callvault.integrations.adb

import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import com.baba.callvault.BuildConfig
import com.baba.callvault.server.RecorderConnection
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.LegacyAlwaysOnLine

/**
 * DEBUG BUILDS ONLY: makes this phone look like it has Samsung Auto Blocker on, off, or unreadable, so the whole path
 * (stand-down, notice, Home card) can be run on a phone that has none (BabApps #418). A release build never reads it. Set it
 * with the debug receiver. It replaces only the READS ([AutoBlocker.readKey], [AutoBlocker.rampartInstalled] and, design W1-G04 §2.3, the
 * shell's read of the three keys in [AutoBlocker.recordShellRead]); every decision downstream is the real one.
 */
object AutoBlockerFault {
    const val ON = "on"
    const val OFF = "off"

    /** The key cannot be read; whether the package is there is the REAL probe unless [setFakePackage] was asked for. */
    const val UNREADABLE = "unreadable"
    private const val KEY = "fault"
    private const val KEY_FAKE_PACKAGE = "fault_package"
    private const val KEY_SHELL = "fault_shell"

    fun mode(context: Context): String? =
        if (BuildConfig.DEBUG) AutoBlockerStore.prefs(context).getString(KEY, null) else null

    /** Debug only, and only when asked: the package probe answers "installed" without Samsung's package being on the phone. */
    fun fakePackage(context: Context): Boolean =
        BuildConfig.DEBUG && AutoBlockerStore.prefs(context).getBoolean(KEY_FAKE_PACKAGE, false)

    fun set(context: Context, mode: String?) {
        if (!BuildConfig.DEBUG) return
        AutoBlockerStore.prefs(context).edit().apply { if (mode == null) remove(KEY) else putString(KEY, mode) }.commit()
    }

    fun setFakePackage(context: Context, on: Boolean) {
        if (!BuildConfig.DEBUG) return
        AutoBlockerStore.prefs(context).edit().putBoolean(KEY_FAKE_PACKAGE, on).commit()
    }

    /**
     * Debug only: what the SHELL reads for `rampart_blocked_adb_cmd`, `..._auto_enabled` and `..._main_switch` (each 1, 0, or null for
     * "unreadable"), in place of the recorder's read. Null for [blocked] removes the fake. Without it the OP9 run proves nothing about #418.
     */
    fun setShell(context: Context, blocked: Int?, auto: Int?, main: Int?) {
        if (!BuildConfig.DEBUG) return
        AutoBlockerStore.prefs(context).edit().apply {
            if (blocked == null) remove(KEY_SHELL) else putString(KEY_SHELL, "${blocked}|${auto ?: -1}|${main ?: -1}")
        }.commit()
    }

    /** The faked shell read (blocked, auto, main), or null when none is set (always null in a release build). */
    fun shell(context: Context): Triple<Int?, Int?, Int?>? {
        if (!BuildConfig.DEBUG) return null
        val parts = AutoBlockerStore.prefs(context).getString(KEY_SHELL, null)?.split('|') ?: return null
        fun v(i: Int) = parts.getOrNull(i)?.toIntOrNull()?.takeIf { it >= 0 }
        return Triple(v(0), v(1), v(2))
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
 *  3. our own symptom: a switch we turned on and adbd stayed stopped ([noteSymptom]): message only;
 *  4. the paired off: both debugging switches forced off together right after our switch-on ([noteSwitchEvent]): stands down.
 * Only the key and the paired off stand CallVault down ([AutoBlockerVerdict.blocking]); everything else changes the message.
 *
 * Threads: [verdict] reads settings and packages and writes the timeline, so it runs off the main thread. Main-thread callers
 * use [cachedVerdict] (no I/O; refreshed by every [verdict]) and the cheap `note*Event` calls. Every verdict change and every
 * unknown goes to the always-on timeline, never only to AppLogger.
 */
object AutoBlocker {

    private const val TAG = "CV:AutoBlocker"
    const val KEY_BLOCKED_ADB = "rampart_blocked_adb_cmd"
    const val PACKAGE = "com.samsung.android.rampart"
    private const val PREF_SYMPTOM_AT = "symptom_at_ms"
    private const val PREF_PAIRED_AT = "paired_off_at_ms"
    private const val PREF_SHELL_AT = "shell_read_at_ms"
    private const val PREF_SHELL_TEXT = "shell_read_text"
    private const val PREF_SHELL_BLOCKED = "shell_blocked"
    private const val PREF_SHELL_AUTO = "shell_auto"
    private const val PREF_SHELL_MAIN = "shell_main"
    private const val PREF_SHELL_BOOT = "shell_boot"

    /** The shell is asked at most this often while a recorder is alive (kept from before G04-B: one read per 30 min, not a watch). */
    internal const val SHELL_READ_EVERY_MS = 30 * 60_000L

    /** An off this soon after a key change or a paired off is Auto Blocker's, not the user's. */
    private const val OFF_EXPLAINED_MS = 10_000L

    @Volatile private var lastLogged: String? = null
    @Volatile private var cached: AutoBlockerVerdict = AutoBlockerVerdict.NO_SIGNAL
    @Volatile private var keyEventAtMs = 0L
    @Volatile private var pairedAtMs = 0L
    private val pairs = PairedOffDetector()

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
            noteUnknownOnce(context, "reading $KEY_BLOCKED_ADB threw ${com.baba.callvault.system.diagnostics.CallEndLog.describe(e)}")
            AutoBlockerKeyRead.UNREADABLE
        }
    }

    /** Whether Samsung's Auto Blocker package is on the phone. Needs the manifest's `<queries>` entry on Android 11+. */
    fun rampartInstalled(context: Context): Boolean {
        if (AutoBlockerFault.fakePackage(context)) return true
        return try {
            context.packageManager.getPackageInfo(PACKAGE, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        } catch (e: RuntimeException) {
            noteUnknownOnce(context, "looking for $PACKAGE threw ${com.baba.callvault.system.diagnostics.CallEndLog.describe(e)}")
            false
        }
    }

    /** The conclusion now, freshly read. Off the main thread (settings, packages, the timeline). Refreshes [cachedVerdict]. */
    fun verdict(context: Context, nowMs: Long = System.currentTimeMillis()): AutoBlockerVerdict {
        val app = context.applicationContext
        val key = readKey(app)
        val installed = rampartInstalled(app)
        val prefs = AutoBlockerStore.prefs(app)
        val at = prefs.getLong(PREF_SYMPTOM_AT, 0L)
        val symptomAge = if (at > 0L) nowMs - at else null
        val pairedAt = maxOf(pairedAtMs, prefs.getLong(PREF_PAIRED_AT, 0L))
        val pairedAge = if (pairedAt > 0L) nowMs - pairedAt else null
        val verdict = decideNow(app, key, installed, symptomAge, pairedAge, nowMs)
        // The paired off must outlive the process like the symptom does (a commit, here: off the main thread).
        if (pairedAtMs > prefs.getLong(PREF_PAIRED_AT, 0L)) prefs.edit().putLong(PREF_PAIRED_AT, pairedAtMs).commit()
        cached = verdict
        logChange(app, verdict, key, installed, symptomAge, pairedAge)
        return verdict
    }

    /** The policy with every input, the shell read and the boot it must come from included (design §2.3). */
    private fun decideNow(app: Context, key: AutoBlockerKeyRead, installed: Boolean, symptomAge: Long?, pairedAge: Long?, nowMs: Long): AutoBlockerVerdict =
        AutoBlockerPolicy.decide(
            key, installed, symptomAge, pairedAge,
            shell = lastShellRead(app), currentBoot = bootCount(app), recorderAlive = RecorderConnection.isConnected, nowWallMs = nowMs,
        )

    /** The last parsed shell read, or null when there is none (or it was stored by an older build as text only). */
    internal fun lastShellRead(context: Context): AutoBlockerShellRead? {
        val prefs = AutoBlockerStore.prefs(context)
        if (!prefs.contains(PREF_SHELL_BLOCKED)) return null
        fun v(k: String) = prefs.getInt(k, -1).takeIf { it >= 0 }
        return AutoBlockerShellRead(v(PREF_SHELL_BLOCKED), v(PREF_SHELL_AUTO), v(PREF_SHELL_MAIN), prefs.getLong(PREF_SHELL_AT, 0L), prefs.getInt(PREF_SHELL_BOOT, -1))
    }

    /** Android's boot count, -1 when unreadable (a read with no boot count is never used, see [AutoBlockerShellRead.isFromBoot]). */
    private fun bootCount(context: Context): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, "boot_count", -1) }.getOrDefault(-1)

    /** True when CallVault must stop writing the switches (key on, or the paired off). Fresh read: off the main thread. */
    fun isBlocking(context: Context): Boolean = verdict(context).blocking

    /** The last [verdict], with no I/O: safe on the main thread. NO_SIGNAL until the first check has run. */
    fun cachedVerdict(): AutoBlockerVerdict = cached

    /**
     * A debugging switch we turned on (written, answered ok) did not hold: adbd still reads stopped after the wait. Message
     * only (the evidence is shared with a network prompt, a slow adbd, a Wi-Fi drop). A revival thread, never the main thread.
     */
    @LegacyAlwaysOnLine
    fun noteSymptom(context: Context, why: String, nowMs: Long = System.currentTimeMillis()) {
        val app = context.applicationContext
        AutoBlockerStore.prefs(app).edit().putLong(PREF_SYMPTOM_AT, nowMs).commit()
        runCatching { TransportTimeline.event(app, "Auto Blocker symptom: $why; ${describe(app, nowMs)}") }
    }

    /** A recorder answers, so adbd is up and nothing is blocking: every inference is over. Worker thread (it commits). */
    fun noteRecorderAlive(context: Context) {
        val app = context.applicationContext
        val prefs = AutoBlockerStore.prefs(app)
        if (prefs.getLong(PREF_SYMPTOM_AT, 0L) == 0L && prefs.getLong(PREF_PAIRED_AT, 0L) == 0L && pairedAtMs == 0L) return
        pairedAtMs = 0L
        pairs.reset()
        prefs.edit().remove(PREF_SYMPTOM_AT).remove(PREF_PAIRED_AT).commit()
        runCatching { TransportTimeline.event(app, "Auto Blocker evidence cleared: a recorder answers, so adbd is up") }
    }

    /** The key observer fired. In memory only: safe on the main thread. The worker then calls [applyKeyChange]. */
    fun noteKeyEvent(nowMs: Long = System.currentTimeMillis()) { keyEventAtMs = nowMs }

    /**
     * A debugging switch changed ([isUsb]); [ownOnWriteRecent] says whether a switch-on of ours was written moments ago, and the
     * two reads say whether each switch reads off right now (our own write's event reads on and is ignored). The reads are the
     * caller's; this call does no I/O. Returns true when this completes the paired off.
     */
    fun noteSwitchEvent(
        isUsb: Boolean, ownOnWriteRecent: Boolean, thisReadsOff: Boolean, otherReadsOff: Boolean, nowMs: Long = System.currentTimeMillis(),
    ): Boolean {
        val paired = pairs.onSwitchChanged(isUsb, nowMs, ownOnWriteRecent, thisReadsOff, otherReadsOff)
        if (paired) pairedAtMs = nowMs
        return paired
    }

    /** The key changed: whatever was inferred is stale, so the next relaunch may try again. Worker thread (it commits). */
    fun applyKeyChange(context: Context) {
        val app = context.applicationContext
        val prefs = AutoBlockerStore.prefs(app)
        if (prefs.getLong(PREF_SYMPTOM_AT, 0L) != 0L || prefs.getLong(PREF_PAIRED_AT, 0L) != 0L || pairedAtMs != 0L || prefs.contains(PREF_SHELL_BLOCKED)) {
            pairedAtMs = 0L
            // The shell's read described the old key too: it no longer stands for now (the next live recorder reads it again).
            prefs.edit().remove(PREF_SYMPTOM_AT).remove(PREF_PAIRED_AT).remove(PREF_SHELL_BLOCKED).commit()
        }
        runCatching { TransportTimeline.event(app, "Auto Blocker key changed; now ${describe(app, System.currentTimeMillis())}") }
    }

    /**
     * Whether a Wireless-debugging off that just arrived is Auto Blocker's rather than the user's. Only firm evidence counts:
     * the key reads on, or its observer fired, or a real paired off was seen, within [OFF_EXPLAINED_MS]. No USB gate: the USB read
     * can be stale or redacted at the very moment Auto Blocker strikes, and a pair already needed both off. A guess (INFERRED)
     * never counts: a user's own off during one must stay theirs, and CallVault must not switch it on against them. A watch thread.
     */
    fun explainsOff(context: Context, nowMs: Long = System.currentTimeMillis()): Boolean {
        return verdict(context, nowMs) == AutoBlockerVerdict.CONFIRMED ||
            nowMs - keyEventAtMs in 0 until OFF_EXPLAINED_MS ||
            nowMs - pairedAtMs in 0 until OFF_EXPLAINED_MS
    }

    /**
     * Shizuku mode has no adbd switch of ours to watch, so the signal is "the Shizuku server is gone, both debugging switches
     * read off, and this phone has Samsung's Auto Blocker": message only, refreshed while it holds. Worker thread.
     */
    fun observeShizukuSignal(context: Context, shizukuServerAnswers: Boolean, wirelessDebuggingOff: Boolean, usbDebuggingOff: Boolean, nowMs: Long = System.currentTimeMillis()) {
        val app = context.applicationContext
        if (shizukuServerAnswers || !wirelessDebuggingOff || !usbDebuggingOff) return
        if (readKey(app) != AutoBlockerKeyRead.UNREADABLE || !rampartInstalled(app)) return
        val at = AutoBlockerStore.prefs(app).getLong(PREF_SYMPTOM_AT, 0L)
        if (at > 0L && nowMs - at < AutoBlockerPolicy.INFER_HOLD_MS / 2) return
        noteSymptom(app, "Shizuku mode: the Shizuku server is gone and both debugging switches read off", nowMs)
    }

    /**
     * While a recorder is alive (so adbd is up and Auto Blocker is not blocking it), ask the shell for the keys an app cannot
     * read: whether it is armed, and whether it turns itself back on. Blocking (a binder call): off the main thread. At most
     * every [SHELL_READ_EVERY_MS], only where Samsung's package exists, and never during a call.
     */
    fun recordShellRead(context: Context, nowMs: Long = System.currentTimeMillis(), force: Boolean = false) {
        val app = context.applicationContext
        if (!rampartInstalled(app)) return
        if (runCatching { com.baba.callvault.system.updates.CallInProgressGate.isCallInProgress(app) }.getOrDefault(true)) return
        val prefs = AutoBlockerStore.prefs(app)
        if (!force && nowMs - prefs.getLong(PREF_SHELL_AT, 0L) < SHELL_READ_EVERY_MS) return
        val fake = AutoBlockerFault.shell(app)
        // Parsed, not stored as text only (design §2.3): a value, or null for an unreadable answer; "no recorder" / "no answer" learn nothing.
        fun read(dump: String): Int? = when (val r = AdbSettingsWriter.readShell(dump)) {
            is ShellRead.Value -> r.value
            ShellRead.Unreadable -> null
            ShellRead.NoRecorder, ShellRead.NoInfo -> throw NothingLearntException()
        }
        val parsed = try {
            if (fake != null) AutoBlockerShellRead(fake.first, fake.second, fake.third, nowMs, bootCount(app))
            else AutoBlockerShellRead(
                blockedAdbCmd = read("setting_rampart_blocked_adb_cmd"),
                autoEnable = read("setting_rampart_auto_enabled"),
                mainSwitch = read("setting_rampart_main_switch"),
                atWall = nowMs, bootCount = bootCount(app),
            )
        } catch (_: NothingLearntException) {
            return // nothing learnt: ask again at the next tick
        }
        val text = shellText(parsed)
        fun put(e: android.content.SharedPreferences.Editor, k: String, v: Int?) = e.putInt(k, v ?: -1)
        val edit = prefs.edit().putLong(PREF_SHELL_AT, nowMs).putString(PREF_SHELL_TEXT, text).putInt(PREF_SHELL_BOOT, parsed.bootCount)
        put(edit, PREF_SHELL_BLOCKED, parsed.blockedAdbCmd); put(edit, PREF_SHELL_AUTO, parsed.autoEnable); put(edit, PREF_SHELL_MAIN, parsed.mainSwitch)
        edit.commit()
        // The three read values are numbers (or unreadable), spelled out here so the always-on line is provably free of text (G12-B).
        val blockedRead: Int? = parsed.blockedAdbCmd
        val mainRead: Int? = parsed.mainSwitch
        val autoRead: Int? = parsed.autoEnable
        val fakeNote: String = if (fake != null) ", DEBUG FAKE" else ""
        runCatching {
            TransportTimeline.event(app, "Auto Blocker as the shell reads it (recorder alive$fakeNote): blocked_adb_cmd=${blockedRead ?: "unreadable"} main_switch=${mainRead ?: "unreadable"} turn_on_automatically=${autoRead ?: "unreadable"}")
        }
    }

    /** The words of one shell read for the timeline and the report (the keys stay the ones the report has always shown). */
    internal fun shellText(r: AutoBlockerShellRead): String =
        "blocked_adb_cmd=${r.blockedAdbCmd ?: "unreadable"} main_switch=${r.mainSwitch ?: "unreadable"} turn_on_automatically=${r.autoEnable ?: "unreadable"}"

    /** The shell had no recorder to ask, or no answer: nothing learnt, so nothing is stored. */
    private class NothingLearntException : RuntimeException()

    /** One line for the debug report. */
    fun reportLine(context: Context, nowMs: Long = System.currentTimeMillis()): String {
        val app = context.applicationContext
        val prefs = AutoBlockerStore.prefs(app)
        val shell = prefs.getString(PREF_SHELL_TEXT, null)?.let {
            "; last shell read ${(nowMs - prefs.getLong(PREF_SHELL_AT, 0L)) / 60_000} min ago: $it"
        }.orEmpty()
        val fault = AutoBlockerFault.mode(app)?.let { "; DEBUG FAKE '$it' is set" }.orEmpty() +
            (if (AutoBlockerFault.fakePackage(app)) "; DEBUG FAKE package is set" else "") +
            (if (AutoBlockerFault.shell(app) != null) "; DEBUG FAKE shell read is set" else "")
        return describe(app, nowMs) + shell + fault
    }

    private fun describe(context: Context, nowMs: Long): String {
        val key = readKey(context)
        val installed = rampartInstalled(context)
        val prefs = AutoBlockerStore.prefs(context)
        val at = prefs.getLong(PREF_SYMPTOM_AT, 0L)
        val age = if (at > 0L) nowMs - at else null
        val pairedAt = maxOf(pairedAtMs, prefs.getLong(PREF_PAIRED_AT, 0L))
        val pairedAge = if (pairedAt > 0L) nowMs - pairedAt else null
        val verdict = decideNow(context, key, installed, age, pairedAge, nowMs)
        return "${verdict.text} [key=$key, package $PACKAGE ${if (installed) "present" else "absent"}, " +
            "own symptom ${age?.let { "${it / 1000}s ago" } ?: "none"}, paired off ${pairedAge?.let { "${it / 1000}s ago" } ?: "none"}]"
    }

    private fun logChange(context: Context, verdict: AutoBlockerVerdict, key: AutoBlockerKeyRead, installed: Boolean, age: Long?, pairedAge: Long?) {
        val now = "$verdict/$key/$installed"
        if (now == lastLogged) return
        val first = lastLogged == null
        lastLogged = now
        // The first look on a phone with no sign of it is the ordinary case: not a line.
        if (first && verdict == AutoBlockerVerdict.NO_SIGNAL && !installed) return
        val line = "Auto Blocker: ${verdict.text} [key=$key, package ${if (installed) "present" else "absent"}, own symptom ${age?.let { "${it / 1000}s ago" } ?: "none"}, paired off ${pairedAge?.let { "${it / 1000}s ago" } ?: "none"}]"
        AppLogger.i(TAG, line)
        runCatching { TransportTimeline.event(context, line) }
    }

    private val unknownSaid = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    /** An unknown is said once per kind: a read that failed must not pass for a clean answer. */
    @LegacyAlwaysOnLine
    private fun noteUnknownOnce(context: Context, what: String) {
        if (!unknownSaid.add(what)) return
        AppLogger.w(TAG, what)
        runCatching { TransportTimeline.event(context, "Auto Blocker: $what") }
    }

    /** Debug receiver only: forgets the symptom, the paired off, the shell memory and the told-once state, so a run starts from nothing. */
    internal fun forgetForDebug(context: Context) {
        if (!BuildConfig.DEBUG) return
        val keep = AutoBlockerFault.mode(context)
        val keepPackage = AutoBlockerFault.fakePackage(context)
        val keepShell = AutoBlockerFault.shell(context)
        AutoBlockerStore.prefs(context).edit().clear().apply {
            if (keep != null) putString("fault", keep)
            if (keepPackage) putBoolean("fault_package", true)
        }.commit()
        if (keepShell != null) AutoBlockerFault.setShell(context, keepShell.first, keepShell.second, keepShell.third)
        forgetLogStateForTest()
    }

    internal fun forgetLogStateForTest() {
        lastLogged = null; unknownSaid.clear(); cached = AutoBlockerVerdict.NO_SIGNAL
        keyEventAtMs = 0L; pairedAtMs = 0L; pairs.reset()
    }
}
