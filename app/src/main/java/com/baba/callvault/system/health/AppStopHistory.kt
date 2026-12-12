/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.health

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.ApplicationStartInfo
import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.SystemLines
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Android's own record of when CallVault stopped and started, and why (#71).
 *
 * A force-stopped app gets no call broadcasts until the user opens it again, so every call in between is lost
 * without a trace on our side — the log just starts again at the next launch. On Android 15+ that launch arrives
 * with BOOT_COMPLETED and [ApplicationStartInfo.wasForceStopped]; on every version the exit before it is in
 * [ApplicationExitInfo]. Read on demand: the system keeps the history, so nothing is stored here.
 */
object AppStopHistory {

    /** One start of the app's main process, in wall-clock time. */
    data class AppStart(val atWallMillis: Long, val afterForceStop: Boolean)

    private const val HISTORY = 16
    private const val DESCRIPTION_MAX = 120

    /**
     * Whether a call at [callAtMillis] fell in a force-stopped stretch: the first start after it left a force-stop.
     * A later start says nothing — the app may have been running at the call and stopped afterwards.
     */
    fun wasForceStoppedDuring(starts: List<AppStart>, callAtMillis: Long): Boolean =
        starts.filter { it.atWallMillis > callAtMillis }.minByOrNull { it.atWallMillis }?.afterForceStop == true

    /**
     * [wasForceStoppedDuring] from the system's history, plus the user's own Stop. The start flag alone missed it:
     * Active apps -> Stop leaves no force-stop flag on the next start (measured on the emulator), only an exit of
     * reason USER_REQUESTED. Exits exist from Android 11, so this works below Android 15 too.
     */
    fun wasForceStoppedDuring(context: Context, callAtMillis: Long): Boolean = runCatching {
        wasForceStoppedDuring(starts(context), callAtMillis) ||
            wasStoppedByUserDuring(exits(context), starts(context), callAtMillis)
    }.getOrDefault(false)

    /** One recorded end of the app's process. */
    data class ExitRecord(
        val atMillis: Long,
        val reason: Int,
        val description: String?,
        val pid: Int = 0,
        /** The process that ended (`ApplicationExitInfo.getProcessName`): the package for the main process, `pkg:drive` for the copier. null = not read. */
        val processName: String? = null,
        /** `ApplicationExitInfo.getImportance` at death (100 on top, 125 a foreground service, 400 cached). null = not read. */
        val importance: Int? = null,
    )

    /**
     * What a USER_REQUESTED exit was, read from the reason Android wrote into its description (BabApps #447,
     * design W3-G17 §4.2). G07-D maps exits by these names; keep them.
     */
    enum class ExitClass {
        /** No description at all. Not a user stop. */
        NO_TEXT,

        /** No "stop" in the text: a swipe out of Recents ("remove task"). Not a user stop. */
        CLOSED,

        /** Active apps -> Stop ("fully stop <pkg>/0 by user request") or Force stop / `am force-stop` ("... due to from pid N"). */
        USER_STOP,

        /** Android 11-13: the package manager's kill during an update ("stop <pkg> due to installPackageLI"). Not a user stop. */
        APP_UPDATE,

        /** The package manager's other kills (enable/disable, move, profile clear, hide ...). Not a user stop. */
        PACKAGE_CHANGE,

        /** "stop" with a reason we do not know (an OEM text, a future AOSP one). Counted as a user stop, as before. */
        UNKNOWN_STOP,

        /**
         * The phone's own cleaner force-stopped the app (Honor's PowerGenie: "from pid N (system) iAwareR[PowerGenie ...]"; vivo's
         * "single-cleaner"; Xiaomi's "LockScreenClean"), BabApps #533. Not a user stop: nobody is told "You stopped CallVault".
         */
        OEM_STOP,
    }

    private const val UPDATE_REASON = "installPackageLI"
    private const val HIDING_REASON = "hiding pkg"
    private val PACKAGE_CHANGE_REASONS = setOf(
        "setEnabledSetting", "movePackageInternal", "clearApplicationProfileData", "loadPrivatePackagesInner", "deletePackageX",
    )
    private const val SKELETON_MAX = 60

    /**
     * The class of a USER_REQUESTED exit, or null for any other exit reason. Whether the text says "stop" is read on
     * the whole description, as before; the forms are matched after a leading "[...] " tag (Android 16 writes
     * "[STOP APP] ..." and "[FORCE STOP] ..."). Anything with "stop" that is not a known form stays a user stop
     * ([ExitClass.UNKNOWN_STOP]): hiding the user's own stop would lose calls without a word (item 115).
     */
    fun classify(exit: ExitRecord): ExitClass? {
        if (exit.reason != ApplicationExitInfo.REASON_USER_REQUESTED) return null
        val description = exit.description ?: return ExitClass.NO_TEXT
        // The caller named in the text decides (OemKillText): a Settings stop stays the user's even when a phone tag follows it.
        if (OemKillText.isPhoneCause(OemKillText.classify(exit.reason, description, exit.importance))) return ExitClass.OEM_STOP
        if (!description.contains("stop", ignoreCase = true)) return ExitClass.CLOSED
        val text = withoutTag(description)
        // Case-blind where Android's or an OEM's wording may vary; the package-manager reasons are code names, exact.
        return when (kindOfText(text)) {
            StopNoticeKind.USER_REQUEST, StopNoticeKind.FROM_PID -> ExitClass.USER_STOP
            StopNoticeKind.INSTALL_UPDATE -> ExitClass.APP_UPDATE
            StopNoticeKind.PACKAGE_CHANGE, StopNoticeKind.HIDING_PKG -> ExitClass.PACKAGE_CHANGE
            StopNoticeKind.UNKNOWN -> ExitClass.UNKNOWN_STOP
        }
    }

    /**
     * The known forms of a stop text, as closed words for the always-on log (BabApps #484 D2 round 2): the AOSP and OEM forms the
     * classification above already names, and [UNKNOWN] for everything else. A word, never the text.
     */
    enum class StopNoticeKind { USER_REQUEST, FROM_PID, INSTALL_UPDATE, PACKAGE_CHANGE, HIDING_PKG, UNKNOWN }

    /** The kind of a stop description (a leading "[...]" tag is read past). */
    fun stopNoticeKind(description: String): StopNoticeKind = kindOfText(withoutTag(description))

    private fun kindOfText(text: String): StopNoticeKind {
        if (text.startsWith("fully stop ", ignoreCase = true) && text.endsWith(" by user request", ignoreCase = true)) return StopNoticeKind.USER_REQUEST
        val reason = stopReason(text)
        return when {
            reason.startsWith("from pid ", ignoreCase = true) -> StopNoticeKind.FROM_PID
            reason == UPDATE_REASON -> StopNoticeKind.INSTALL_UPDATE
            reason in PACKAGE_CHANGE_REASONS -> StopNoticeKind.PACKAGE_CHANGE
            reason == HIDING_REASON || reason.startsWith("$HIDING_REASON ") -> StopNoticeKind.HIDING_PKG
            else -> StopNoticeKind.UNKNOWN
        }
    }

    /**
     * The always-on line for a stop text: a known form is a closed word; an unknown one is NEVER printed, only a salted key of its
     * shape ([stopReasonSkeleton]: names and digits masked, so the same OEM text groups across lines and installs' keys stay private)
     * and its length, so the next fix can tell texts apart and count them (BabApps #447, Q27).
     */
    fun stopNoticeLine(description: String): SafeLine {
        val kind = stopNoticeKind(description)
        if (kind != StopNoticeKind.UNKNOWN) return SafeLine.of(SystemLines.STOP_NOTICE_KIND, Arg.code(kind))
        return SafeLine.of(SystemLines.STOP_NOTICE_UNRECOGNISED, stopShapeKey(description), stopLength(description))
    }

    /** The salted key of an unknown stop text's shape ([stopReasonSkeleton]); the text itself is never printed. */
    fun stopShapeKey(description: String): Arg = Arg.key(stopReasonSkeleton(description))

    /** The length of an unknown stop text's reason. */
    fun stopLength(description: String): Arg = Arg.count(stopReasonText(description).length)

    /**
     * Whether an exit is the user stopping the app: Active apps -> Stop, or Settings -> Force stop, plus any stop
     * text we do not recognise. An update's or another package-manager kill is not (BabApps #447). Swiping the app
     * out of Recents never says "stop", and does not end the recorder's host, so it is not counted.
     */
    fun isUserStop(exit: ExitRecord): Boolean = when (classify(exit)) {
        ExitClass.USER_STOP, ExitClass.UNKNOWN_STOP -> true
        else -> false
    }

    /**
     * The shape of an unrecognised stop text, safe for the always-on log (DESIGN-CHECKLIST Q27): the reason after
     * " due to " (or the whole text, tag removed, when there is none), with every dotted name (a package, ours or
     * another app's, a host) and every token with an '@' as `<pkg>`, every run of digits as `<n>`, cut at 60
     * characters between pieces (never inside a placeholder), then through the always-on redactor (rv-g17b-r1 M1).
     */
    /** The stop's reason text before any shaping, for [com.baba.callvault.utils.safelog.Arg.skeleton] (foreign text, never logged raw). */
    fun stopReasonText(description: String): String = withoutTag(description).let { stopReason(it).ifEmpty { it } }

    fun stopReasonSkeleton(description: String): String {
        val text = withoutTag(description)
        val pieces = skeletonPieces(stopReason(text).ifEmpty { text })
        val cut = StringBuilder()
        for (piece in pieces) {
            if (cut.length + piece.length > SKELETON_MAX) break
            cut.append(piece)
        }
        return com.baba.callvault.system.diagnostics.AlwaysOnRedactor.clean(cut.toString().trimEnd())
    }

    /** [text] as pieces: single literal characters and the placeholders `<pkg>` and `<n>`. A char walk, no regex (Q33). */
    private fun skeletonPieces(text: String): List<String> {
        val pieces = mutableListOf<String>()
        var i = 0
        while (i < text.length) {
            if (!isWordChar(text[i])) {
                pieces += text[i].toString()
                i++
                continue
            }
            var end = i
            while (end < text.length && isWordChar(text[end])) end++
            var word = text.substring(i, end)
            val trailingDots = word.length - word.trimEnd('.').length
            word = word.trimEnd('.')
            pieces += when {
                isPlainDecimal(word) -> listOf(DIGITS_MARK)
                word.contains('@') || isDottedName(word) -> listOf(PKG_MARK)
                else -> digitsMasked(word)
            }
            repeat(trailingDots) { pieces += "." }
            i = end
        }
        return pieces
    }

    private fun isWordChar(c: Char): Boolean = c.isLetterOrDigit() || c == '_' || c == '.' || c == '@' || c == '-'

    /**
     * Two or more non-empty dot-separated parts, any of which may start with a digit: `com.other.app`,
     * `cdn.example.org`, `3g.example.com`, `1.2.3.4` (rv-g17b-r1 L3). A plain decimal is checked first.
     */
    private fun isDottedName(word: String): Boolean {
        val parts = word.split('.')
        return parts.size >= 2 && parts.all { it.isNotEmpty() }
    }

    /** Exactly two digit-only parts, such as `1.5`: a number, shown as `<n>`. */
    private fun isPlainDecimal(word: String): Boolean {
        val parts = word.split('.')
        return parts.size == 2 && parts.all { part -> part.isNotEmpty() && part.all { it.isDigit() } }
    }

    private fun digitsMasked(word: String): List<String> {
        val out = mutableListOf<String>()
        word.forEachIndexed { index, c ->
            when {
                !c.isDigit() -> out += c.toString()
                index == 0 || !word[index - 1].isDigit() -> out += DIGITS_MARK
            }
        }
        return out
    }

    private const val PKG_MARK = "<pkg>"
    private const val DIGITS_MARK = "<n>"

    /** [description] without a leading "[...]" tag (with or without a space after it). */
    private fun withoutTag(description: String): String {
        val text = description.trim()
        if (!text.startsWith("[")) return text
        val end = text.indexOf(']')
        return if (end < 0) text else text.substring(end + 1).trim()
    }

    /** The text after " due to " (any case), trimmed, or "" when there is none. */
    private fun stopReason(text: String): String {
        val at = text.indexOf(DUE_TO, ignoreCase = true)
        return if (at < 0) "" else text.substring(at + DUE_TO.length).trim()
    }

    private const val DUE_TO = " due to "

    /** The phone kill that left the app down when a call at [callAtMillis] came, or null (BabApps #533); unknown start history is null. */
    fun oemKillCovering(context: Context, callAtMillis: Long): OemKillNotice.Kill? = runCatching {
        OemKillCovering.coveringKill(exits(context), starts(context), callAtMillis, context.packageName)
    }.getOrNull()

    /** The newest user stop, or null. */
    fun latestUserStop(exits: List<ExitRecord>): ExitRecord? = exits.filter(::isUserStop).maxByOrNull { it.atMillis }

    /** How far back a stop still counts as "a call may have been lost in it" when starts are not known. */
    private const val STOP_REACH_MILLIS = 24L * 60 * 60 * 1000

    /** The wake for a call starts the app's process shortly before the call is logged; a start this close is that wake. */
    private const val WAKE_SLACK_MILLIS = 10L * 60 * 1000

    /**
     * Whether a call at [callAtMillis] fell in a stretch the user had stopped the app: the newest user stop before
     * it, with nothing in between that brought the app back. Where Android lists starts (15+), a start after the
     * stop that is not the call's own wake means the app was running again, so the stop did not cause the miss.
     * Without starts, any other exit after the stop, or a stop more than a day old, rules it out.
     */
    fun wasStoppedByUserDuring(exits: List<ExitRecord>, starts: List<AppStart>, callAtMillis: Long): Boolean {
        val stop = latestUserStop(exits.filter { it.atMillis <= callAtMillis }) ?: return false
        if (exits.any { it.atMillis > stop.atMillis && it.atMillis <= callAtMillis }) return false
        if (starts.isNotEmpty()) {
            return starts.none { it.atWallMillis > stop.atMillis && it.atWallMillis < callAtMillis - WAKE_SLACK_MILLIS }
        }
        return callAtMillis - stop.atMillis <= STOP_REACH_MILLIS
    }

    /**
     * How close to the install a USER_REQUESTED exit must be to be the installer's kill. Android 11-13 records the
     * package manager's kill during an update as "stop <pkg> due to installPackageLI" with this very reason
     * (review C142), which looks exactly like the user's own Stop.
     */
    private const val INSTALL_KILL_WINDOW_MILLIS = 2L * 60 * 1000

    /** [exits] without the kills an app update caused. [lastUpdateMillis] 0 (unknown) keeps everything. */
    fun withoutInstallKills(exits: List<ExitRecord>, lastUpdateMillis: Long): List<ExitRecord> {
        if (lastUpdateMillis <= 0L) return exits
        return exits.filterNot {
            it.reason == ApplicationExitInfo.REASON_USER_REQUESTED &&
                kotlin.math.abs(it.atMillis - lastUpdateMillis) <= INSTALL_KILL_WINDOW_MILLIS
        }
    }

    /**
     * The recorded exits of this app, newest first. Android 11+; empty before it. Update kills are left out. [maxNum] 0 asks for
     * everything the system keeps (G07-D: [ExitEvents] reads them all, so a few `:drive` records cannot hide a main-process one
     * inside a 16-record page); the system's own bound per package still applies.
     */
    fun exits(context: Context, maxNum: Int = HISTORY): List<ExitRecord> {
        val am = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
        val all = am.getHistoricalProcessExitReasons(context.packageName, 0, maxNum)
            .map { ExitRecord(it.timestamp, it.reason, it.description, it.pid, it.processName, it.importance) }
        val updatedAt = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).lastUpdateTime }
            .onFailure { com.baba.callvault.utils.AppLogger.w("CV:AppStopHistory", "Could not read the install time: ${it.javaClass.simpleName}") }
            .getOrDefault(0L)
        // Debug builds only (DebugFaults.NONE in release): the proof seam rewrites the newest exit as the phone's kill HERE, so every card that reads
        // the exit records sees the same record, as on a real phone (round 4: the seam had been applied to the phone-kill notice alone).
        val seen = com.baba.callvault.server.ExitInfoRead.withFake(
            withoutInstallKills(all, updatedAt), context.packageName,
            com.baba.callvault.server.DebugFaults.current().text(com.baba.callvault.server.DebugFaults.Fault.OEM_EXIT_TEXT),
        )
        return seen
    }

    /** A start as Android stamps it: time since the boot it happened in — which boot, it does not say. */
    data class RawStart(val sinceBootMillis: Long, val afterForceStop: Boolean)

    /** How far a start may sit after a newer one and still belong to the same boot (seen: 40 s on the emulator). */
    private const val SAME_BOOT_REORDER_MILLIS = 60_000L

    /**
     * The starts of the current boot, in wall-clock time. Android lists starts newest first and stamps them
     * since boot, so an earlier boot's starts map onto made-up times today (the emulator showed October starts as
     * "13:30 today"). They show up as a start in the future or a jump forward; the run stops at the first one.
     */
    fun currentBootStarts(raw: List<RawStart>, nowSinceBootMillis: Long, nowWallMillis: Long): List<AppStart> {
        val kept = mutableListOf<RawStart>()
        for (start in raw) {
            if (start.sinceBootMillis > nowSinceBootMillis) break
            val newestKept = kept.maxOfOrNull { it.sinceBootMillis }
            if (newestKept != null && start.sinceBootMillis > newestKept + SAME_BOOT_REORDER_MILLIS) break
            kept += start
        }
        return kept.map { AppStart(nowWallMillis - (nowSinceBootMillis - it.sinceBootMillis), it.afterForceStop) }
    }

    private fun starts(context: Context): List<AppStart> {
        // Below Android 15 the system keeps no starts; the app's own ring does (empty = unknown, today's behaviour).
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return AppStartRing.starts(context)
        val am = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
        val raw = am.getHistoricalProcessStartReasons(HISTORY)
            .filter { it.processName == context.packageName }
            .mapNotNull { info -> sinceBootMillis(info)?.let { RawStart(it, info.wasForceStopped()) } }
        return currentBootStarts(raw, SystemClock.elapsedRealtime(), System.currentTimeMillis())
    }

    /** The earliest startup timestamp, in milliseconds since the boot it happened in. */
    private fun sinceBootMillis(info: ApplicationStartInfo): Long? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.VANILLA_ICE_CREAM) return null
        return info.startupTimestamps.values.minOrNull()?.let { it / 1_000_000 }
    }

    /** Recent exits reduced to time and "was it a crash", for [com.baba.callvault.system.storage.CutOffRescuePolicy.causeFor]. */
    fun exitRecords(context: Context): List<com.baba.callvault.system.storage.CutOffRescuePolicy.ExitRecord> = runCatching {
        val am = context.getSystemService(ActivityManager::class.java) ?: return emptyList()
        am.getHistoricalProcessExitReasons(context.packageName, 0, HISTORY).map {
            com.baba.callvault.system.storage.CutOffRescuePolicy.ExitRecord(
                it.timestamp,
                it.reason == ApplicationExitInfo.REASON_CRASH || it.reason == ApplicationExitInfo.REASON_CRASH_NATIVE,
            )
        }
    }.getOrDefault(emptyList())

    /** The report section: recent exits (Android 11+) and starts (Android 15+), newest first. */
    fun reportLines(context: Context): List<String> = runCatching {
        val am = context.getSystemService(ActivityManager::class.java) ?: return listOf("unavailable")
        val time = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
        val crashes = com.baba.callvault.system.diagnostics.CrashJournal.readForReport(context).orEmpty()
        var traced = 0
        val exits = am.getHistoricalProcessExitReasons(context.packageName, 0, HISTORY).flatMap {
            // The description is Android's free text (an ANR names what it waited on): through the export redactor like every
            // other free text in the report (G12-B, design W3-G12 §3.3 and §3.9). The rest of the line is typed fields.
            val line = exitLine(
                time.format(Date(it.timestamp)), it.processName, it.reason, it.importance, it.pid, it.status,
                it.description?.let(com.baba.callvault.utils.AppLogger::redactForReport),
            )
            // What the crash or ANR said, for the newest few: "crash" alone sent the vivo report (2026-11-20) to the code.
            val detail = if (traced < MAX_TRACED_EXITS) exitDetail(it, crashes).also { d -> if (d.isNotEmpty()) traced++ } else emptyList()
            // Redacted: a trace is text the app did not write. The exit line itself is not, so its time stays readable.
            listOf(line) + detail.map { d -> "      " + com.baba.callvault.utils.AppLogger.redactForReport(d) }
        }
        val starts = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.VANILLA_ICE_CREAM) {
            val infos = am.getHistoricalProcessStartReasons(HISTORY)
            val raw = infos.map { RawStart(sinceBootMillis(it) ?: Long.MAX_VALUE, it.wasForceStopped()) }
            val current = currentBootStarts(raw, SystemClock.elapsedRealtime(), System.currentTimeMillis())
            infos.mapIndexed { i, info ->
                val at = current.getOrNull(i)?.let { time.format(Date(it.atWallMillis)) } ?: "earlier boot"
                "start $at ${info.processName} ${startReasonName(info.reason)}" +
                    (if (info.wasForceStopped()) " AFTER FORCE-STOP" else "")
            }
        } else {
            listOf("starts: needs Android 15")
        }
        (exits.ifEmpty { listOf("no exits recorded") }) + starts + OemKillNoticeRunner.reportLines(context)
    }.getOrElse { listOf("unavailable: ${it.javaClass.simpleName}") }

    /** One exit as the report prints it. [status] is shown only where it means something: the signal or exit code. */
    fun exitLine(
        time: String, process: String, reason: Int, importance: Int, pid: Int, status: Int, description: String?,
    ): String {
        val quoted = description?.take(DESCRIPTION_MAX)?.let { " \"$it\"" } ?: ""
        val withStatus = reason in STATUS_REASONS && status != 0
        return "exit  $time $process ${exitReasonName(reason)} pid=$pid" +
            (if (withStatus) " status=$status" else "") + " importance=$importance$quoted"
    }

    /**
     * The part of a trace worth printing: from the main thread's header in an ANR dump (the thread that did not
     * answer), else the first lines. Blank lines end the main thread's block, so the next thread is not printed.
     */
    fun traceExcerpt(trace: String, maxLines: Int): List<String> {
        val lines = trace.lines()
        val main = lines.indexOfFirst { it.startsWith("\"main\"") }
        if (main < 0) return lines.filter { it.isNotBlank() }.take(maxLines)
        return lines.drop(main).takeWhile { it.isNotBlank() }.take(maxLines)
    }

    /**
     * For a Java crash, the exception from the crash journal (Android keeps no trace of one); for an ANR, the trace
     * Android kept; for a native crash, whether it left a tombstone (a protobuf, not text).
     */
    private fun exitDetail(exit: ApplicationExitInfo, crashJournal: String): List<String> = runCatching {
        when (exit.reason) {
            ApplicationExitInfo.REASON_CRASH -> listOf(
                com.baba.callvault.system.diagnostics.CrashJournal.summaryFor(crashJournal, exit.pid, exit.timestamp)
                    ?.let { "crash: $it (whole note under Crashes)" }
                    ?: "crash: no note in the crash journal (a version without it, or it could not write)",
            )
            ApplicationExitInfo.REASON_ANR -> exit.traceInputStream?.use { stream ->
                val head = ByteArray(TRACE_READ_BYTES)
                val read = stream.read(head).coerceAtLeast(0)
                traceExcerpt(String(head, 0, read), TRACE_LINES).map { "anr: $it" }
            } ?: listOf("anr: no trace kept")
            ApplicationExitInfo.REASON_CRASH_NATIVE -> listOf(
                if (exit.traceInputStream?.use { true } == true) "native crash: tombstone kept by Android (binary)"
                else "native crash: no tombstone kept",
            )
            else -> emptyList()
        }
    }.getOrElse { listOf("trace unreadable: ${it.javaClass.simpleName}") }

    private const val MAX_TRACED_EXITS = 3
    private const val TRACE_LINES = 15
    private const val TRACE_READ_BYTES = 64 * 1024
    private val STATUS_REASONS = setOf(
        ApplicationExitInfo.REASON_SIGNALED, ApplicationExitInfo.REASON_CRASH_NATIVE, ApplicationExitInfo.REASON_EXIT_SELF,
    )

    fun exitReasonName(reason: Int): String = when (reason) {
        ApplicationExitInfo.REASON_UNKNOWN -> "UNKNOWN"
        ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
        ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
        ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
        ApplicationExitInfo.REASON_CRASH -> "CRASH"
        ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
        ApplicationExitInfo.REASON_ANR -> "ANR"
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> "INITIALIZATION_FAILURE"
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> "PERMISSION_CHANGE"
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> "EXCESSIVE_RESOURCE_USAGE"
        ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
        ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> "DEPENDENCY_DIED"
        ApplicationExitInfo.REASON_OTHER -> "OTHER"
        ApplicationExitInfo.REASON_FREEZER -> "FREEZER"
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> "PACKAGE_STATE_CHANGE"
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> "PACKAGE_UPDATED"
        else -> "reason $reason"
    }

    fun startReasonName(reason: Int): String = when (reason) {
        ApplicationStartInfo.START_REASON_ALARM -> "ALARM"
        ApplicationStartInfo.START_REASON_BACKUP -> "BACKUP"
        ApplicationStartInfo.START_REASON_BOOT_COMPLETE -> "BOOT_COMPLETE"
        ApplicationStartInfo.START_REASON_BROADCAST -> "BROADCAST"
        ApplicationStartInfo.START_REASON_CONTENT_PROVIDER -> "CONTENT_PROVIDER"
        ApplicationStartInfo.START_REASON_JOB -> "JOB"
        ApplicationStartInfo.START_REASON_LAUNCHER -> "LAUNCHER"
        ApplicationStartInfo.START_REASON_LAUNCHER_RECENTS -> "LAUNCHER_RECENTS"
        ApplicationStartInfo.START_REASON_OTHER -> "OTHER"
        ApplicationStartInfo.START_REASON_PUSH -> "PUSH"
        ApplicationStartInfo.START_REASON_SERVICE -> "SERVICE"
        ApplicationStartInfo.START_REASON_START_ACTIVITY -> "START_ACTIVITY"
        else -> "reason $reason"
    }
}
