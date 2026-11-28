/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Process
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.ListSep
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.DriveLines

/**
 * One-line answers to "what state was the phone in" for the always-on Drive journal ([DriveCopyJournal]).
 *
 * Every function here is total: it never throws and never returns an empty string, because a diagnostic that
 * can itself fail silently is exactly what the drive1 build shipped. A failed read says so in the line.
 */
object DriveDiagnostics {

    /** Name of the copier process's suffix as the system reports it. */
    private const val COPIER = DriveCopyProtocol.PROCESS_SUFFIX

    /**
     * A short stable tag for a tree URI: enough to tell two folders apart, nothing that names one. The authority as a
     * [Arg.uri] class, then the [Arg.key] (this install's log salt, G12-B0; `k:?` in the `:drive` process, which installs
     * none); it never holds the URI.
     */
    fun uriTag(uri: Uri?): SafeLine =
        if (uri == null) SafeLine.of(DriveLines.TAG_NONE) else SafeLine.of(DriveLines.URI_TAG, Arg.uri(uri.toString()), Arg.key(uri.toString()))

    /**
     * Whether this process holds a persisted grant on [tree], and whether the system accepts it for this uid.
     * Asked in the app's main process AND inside `:drive`: a grant that exists in one and not the other is
     * the most likely reason the copier process could not list a folder the app could.
     */
    fun permission(context: Context, tree: Uri?): SafeLine = runCatching {
        if (tree == null) return@runCatching SafeLine.of(DriveLines.PERM_NO_FOLDER)
        val held = context.contentResolver.persistedUriPermissions
        val match = held.firstOrNull { it.uri == tree }
        val check = context.checkUriPermission(
            tree, Process.myPid(), Process.myUid(),
            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
        )
        val checkText = Arg.line(SafeLine.of(if (check == android.content.pm.PackageManager.PERMISSION_GRANTED) DriveLines.W_GRANTED else DriveLines.W_DENIED))
        if (match != null) {
            SafeLine.of(DriveLines.PERM_PERSISTED, Arg.flag(match.isReadPermission), Arg.flag(match.isWritePermission), Arg.count(held.size), checkText)
        } else {
            SafeLine.of(DriveLines.PERM_NONE, Arg.count(held.size), checkText)
        }
    }.getOrElse { SafeLine.of(DriveLines.PERM_UNREADABLE, Arg.failure(it)) }

    /** Free memory and the system's low-memory flag, plus this process's own heap. */
    fun memory(context: Context): SafeLine = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val rt = Runtime.getRuntime()
        SafeLine.of(
            DriveLines.MEMORY,
            Arg.count((info.availMem shr 20).toInt()), Arg.count((info.totalMem shr 20).toInt()), Arg.flag(info.lowMemory),
            Arg.count((info.threshold shr 20).toInt()), Arg.count(((rt.totalMemory() - rt.freeMemory()) shr 20).toInt()),
            Arg.count((rt.maxMemory() shr 20).toInt()),
        )
    }.getOrElse { SafeLine.of(DriveLines.MEMORY_UNREADABLE, Arg.failure(it)) }

    /** The active network's kind and whether the system has validated it. */
    fun network(context: Context): SafeLine = runCatching {
        val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val net = cm.activeNetwork ?: return@runCatching SafeLine.of(DriveLines.NET_NONE)
        val caps = cm.getNetworkCapabilities(net) ?: return@runCatching SafeLine.of(DriveLines.NET_NO_CAPS)
        val kind = when {
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> DriveLines.W_WIFI
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> DriveLines.W_CELLULAR
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> DriveLines.W_ETHERNET
            caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> DriveLines.W_VPN
            else -> DriveLines.W_OTHER
        }
        SafeLine.of(
            DriveLines.NETWORK, Arg.line(SafeLine.of(kind)),
            Arg.flag(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)),
            Arg.flag(caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)),
            Arg.flag(!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)),
        )
    }.getOrElse { SafeLine.of(DriveLines.NETWORK_UNREADABLE, Arg.failure(it)) }

    /** True/false whether the copier process is running right now; "unknown" when the system will not say. */
    fun copierAlive(context: Context): SafeLine = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val procs = am.runningAppProcesses ?: return@runCatching SafeLine.of(DriveLines.ALIVE_NO_LIST)
        SafeLine.of(DriveLines.ARG_ONLY, Arg.flag(procs.any { it.processName?.endsWith(COPIER) == true }))
    }.getOrElse { SafeLine.of(DriveLines.ALIVE_UNKNOWN, Arg.failure(it)) }

    /** What the process list says about the copier process: running (with its id), not running, or unknown. */
    sealed interface CopierProcess {
        data class Running(val pid: Int) : CopierProcess
        data object None : CopierProcess
        /** The process list could not be read; [why] says how. Never to be taken for [None]. */
        data class Unknown(val why: SafeLine) : CopierProcess
    }

    /** The copier process as the system's process list shows it; [CopierProcess.Unknown] when that list cannot be read. */
    fun copierProcess(context: Context): CopierProcess = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val procs = am.runningAppProcesses ?: return@runCatching CopierProcess.Unknown(SafeLine.of(DriveLines.PROCESS_LIST_NONE))
        procs.firstOrNull { it.processName?.endsWith(COPIER) == true }?.let { CopierProcess.Running(it.pid) } ?: CopierProcess.None
    }.getOrElse {
        AppLogger.w("CV:DriveDiagnostics", "Could not read the process list: ${it.javaClass.simpleName}: ${it.message}")
        CopierProcess.Unknown(SafeLine.of(DriveLines.ARG_ONLY, Arg.failure(it)))
    }

    /**
     * The system's own record of how the copier process last ended, newest first (at most [limit]).
     * This is the only place a kill by Android shows: the process cannot write its own death.
     */
    /** One exit record as a line: the time first (after an `At` key the redactor keeps), then why, then the sizes. */
    internal fun exitRow(timestamp: Long, reason: SafeLine, status: Int, importance: Int, rssMb: Int, description: String?): SafeLine = SafeLine.of(
        DriveLines.EXIT_ROW, Arg.epochMs(timestamp), Arg.line(reason), Arg.status(status), Arg.count(importance), Arg.count(rssMb),
        // The system's own description of the death: foreign text, so a skeleton, never raw.
        description?.let { d -> Arg.skeleton(d) } ?: Arg.line(SafeLine.of(DriveLines.W_DASH)),
    )

    fun copierExits(context: Context, limit: Int = 3): SafeLine = runCatching {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val rows = am.getHistoricalProcessExitReasons(context.packageName, 0, 0)
            .filter { it.processName?.endsWith(COPIER) == true }
            .take(limit)
        if (rows.isEmpty()) SafeLine.of(DriveLines.EXITS_NONE)
        else SafeLine.of(
            DriveLines.ARG_ONLY,
            Arg.list(
                rows.map {
                    Arg.line(exitRow(it.timestamp, exitReasonLine(it.reason), it.status, it.importance, (it.rss shr 20).toInt(), it.description))
                },
                ListSep.SEMICOLON,
            ),
        )
    }.getOrElse { SafeLine.of(DriveLines.EXITS_UNREADABLE, Arg.failure(it)) }

    /** [ApplicationExitInfo] reason names, as [com.baba.callvault.system.health.AppStopHistory.exitReasonName] spells them. */
    private fun exitReasonLine(reason: Int): SafeLine =
        exitReasonWord(reason)?.let { SafeLine.of(it) } ?: SafeLine.of(DriveLines.EXIT_REASON_CODE, Arg.status(reason))

    private fun exitReasonWord(reason: Int): DriveLines? = when (reason) {
        ApplicationExitInfo.REASON_UNKNOWN -> DriveLines.EXIT_UNKNOWN
        ApplicationExitInfo.REASON_EXIT_SELF -> DriveLines.EXIT_EXIT_SELF
        ApplicationExitInfo.REASON_SIGNALED -> DriveLines.EXIT_SIGNALED
        ApplicationExitInfo.REASON_LOW_MEMORY -> DriveLines.EXIT_LOW_MEMORY
        ApplicationExitInfo.REASON_CRASH -> DriveLines.EXIT_CRASH
        ApplicationExitInfo.REASON_CRASH_NATIVE -> DriveLines.EXIT_CRASH_NATIVE
        ApplicationExitInfo.REASON_ANR -> DriveLines.EXIT_ANR
        ApplicationExitInfo.REASON_INITIALIZATION_FAILURE -> DriveLines.EXIT_INITIALIZATION_FAILURE
        ApplicationExitInfo.REASON_PERMISSION_CHANGE -> DriveLines.EXIT_PERMISSION_CHANGE
        ApplicationExitInfo.REASON_EXCESSIVE_RESOURCE_USAGE -> DriveLines.EXIT_EXCESSIVE_RESOURCE_USAGE
        ApplicationExitInfo.REASON_USER_REQUESTED -> DriveLines.EXIT_USER_REQUESTED
        ApplicationExitInfo.REASON_USER_STOPPED -> DriveLines.EXIT_USER_STOPPED
        ApplicationExitInfo.REASON_DEPENDENCY_DIED -> DriveLines.EXIT_DEPENDENCY_DIED
        ApplicationExitInfo.REASON_OTHER -> DriveLines.EXIT_OTHER
        ApplicationExitInfo.REASON_FREEZER -> DriveLines.EXIT_FREEZER
        ApplicationExitInfo.REASON_PACKAGE_STATE_CHANGE -> DriveLines.EXIT_PACKAGE_STATE_CHANGE
        ApplicationExitInfo.REASON_PACKAGE_UPDATED -> DriveLines.EXIT_PACKAGE_UPDATED
        else -> null
    }
}
