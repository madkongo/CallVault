/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.io.ByteArrayOutputStream

/**
 * The recorder's launch command (W3-G13 §17.1) and what is read back from its stream.
 *
 * The command is opened with `exec:` (raw, no PTY: nothing can echo the line) and the app writes `<secret> <cert>\n` to the stream the moment
 * it is open. The secret is never part of the command text. The inner `sh` prints `cv:pid:<pid>:<start ticks>` itself and then `exec`s
 * `app_process`, so the pid is the daemon's whether or not `setsid` forks; fd 3 is closed before the exec, so the daemon holds no handle on the stream.
 */
internal object LaunchWrapper {
    private const val FQCN = "com.baba.callvault.server.RecorderServer"
    private const val KEEPALIVE_SEC = 3

    /** The line the daemon is told its secret on: `<secret> <cert>`; a missing certificate is [NO_CERT]. */
    const val NO_CERT = "-"

    private const val PID_PRINT = "echo cv:pid:\$\$:\$(cut -d\" \" -f22 /proc/\$\$/stat) >&3; exec 3>&-; "

    /** Normal launch: reads the line first; a failed or empty read prints `cv:nosecret` and exits (the attempt then counts as failed). */
    fun primary(apk: String): String =
        "read -r t c && [ -n \"\$t\" ] || { echo ${LaunchMarkers.NO_SECRET}; exit 3; }; " +
            "CV_IS=\"\$t\" CV_CERT=\"\$c\" setsid sh -c '$PID_PRINT" + "CLASSPATH=$apk exec app_process / $FQCN $apk' " +
            "3>&1 >/dev/null 2>&1 </dev/null & unset t c; sleep $KEEPALIVE_SEC"

    /** The fallback (ADB passed no key): the same command without `read`, marked unproven. The app accepts it only by its pid record. */
    fun fallback(apk: String): String =
        "CV_IS_UNPROVEN=1 setsid sh -c '$PID_PRINT" + "CLASSPATH=$apk exec app_process / $FQCN $apk' " +
            "3>&1 >/dev/null 2>&1 </dev/null & sleep $KEEPALIVE_SEC"

    fun stdinLine(secret: String, certHash: String?): String = "$secret ${certHash ?: NO_CERT}\n"
}

/**
 * Filters the launch stream before the typed reader sees it (W3-G13 §16.3, §17.1): marker lines are read here, a line that holds the
 * secret is dropped and counted, anything else passes on unchanged. A stream line is capped, so a flood cannot grow memory.
 */
internal class LaunchStreamFilter(private val secret: String?) {
    private val pending = ByteArrayOutputStream()
    var pid: LaunchMarkers.Pid? = null
        private set
    var noSecret: Boolean = false
        private set
    var dropped: Int = 0
        private set

    /** The bytes of [chunk] (first [n]) that may go on to the reader. */
    fun feed(chunk: ByteArray, n: Int): ByteArray {
        val out = ByteArrayOutputStream()
        for (i in 0 until n) {
            val b = chunk[i]
            if (b == NL) {
                flushLine(out)
            } else if (pending.size() < MAX_LINE) {
                pending.write(b.toInt())
            }
        }
        return out.toByteArray()
    }

    /** The unfinished last line, when the stream ends. */
    fun finish(): ByteArray {
        val out = ByteArrayOutputStream()
        if (pending.size() > 0) flushLine(out)
        return out.toByteArray()
    }

    private fun flushLine(out: ByteArrayOutputStream) {
        val line = pending.toString(Charsets.UTF_8.name())
        pending.reset()
        when (val reading = LaunchMarkers.read(line, secret)) {
            is LaunchMarkers.Reading.Marker -> {
                if (reading.pid != null) pid = reading.pid
                if (reading.noSecret) noSecret = true
            }
            LaunchMarkers.Reading.HoldsSecret -> dropped++
            LaunchMarkers.Reading.Other -> {
                out.write(line.toByteArray(Charsets.UTF_8))
                out.write(NL.toInt())
            }
        }
    }

    private companion object {
        const val NL = '\n'.code.toByte()
        const val MAX_LINE = 4096
    }
}

/** What one launch attempt's stream showed, read by the attempt loop once the binder did not arrive (M1: "an attempt that never connected"). */
internal class LaunchKeyState {
    @Volatile private var opened = false
    @Volatile private var ended = false
    @Volatile private var sawPid = false
    @Volatile private var sawNoSecret = false
    @Volatile private var pid: LaunchMarkers.Pid? = null

    fun opened() { opened = true }

    /** The pid and start time the daemon printed, or null before its line was read. */
    fun pid(): LaunchMarkers.Pid? = pid

    /** What the stream showed so far (called while it drains): lets a poll that gave up say whether a recorder process was started. */
    fun observe(sawPid: Boolean, sawNoSecret: Boolean, pid: LaunchMarkers.Pid? = null) {
        if (pid != null) this.pid = pid
        this.sawPid = sawPid
        this.sawNoSecret = sawNoSecret
    }

    /** True once the daemon's `cv:pid` line was read: a recorder process started, whatever happened to its binder. */
    fun pidLinePrinted(): Boolean = sawPid

    fun drainEnded(sawPid: Boolean, sawNoSecret: Boolean, pid: LaunchMarkers.Pid? = null) {
        if (pid != null) this.pid = pid
        this.sawPid = sawPid
        this.sawNoSecret = sawNoSecret
        ended = true
    }

    /**
     * The start key did not reach the launch: the stream opened and ended AND said so with the explicit `cv:nosecret` marker (the wrapper prints it when
     * its `read` got nothing). A stream that ended with no marker at all (a dropped command, adbd restarting when the screen goes off) is a transient
     * failure, not a key failure: it retries the normal launch and never counts toward the keyless fallback (carry M1, round 1 finding 6).
     */
    fun keyNotPassed(): Boolean = opened && ended && sawNoSecret
}

/**
 * M1: "the start key did not pass on this phone", kept as (app version, boot) so a later launch goes straight to the fallback instead of paying
 * the failed attempts again. A new boot or an update retries the normal way.
 */
internal object KeyChannelMemory {
    private const val KEY = "key_channel_failed_for"

    fun failedHere(context: android.content.Context): Boolean = runCatching {
        context.applicationContext.getSharedPreferences(RecorderTrustStore.PREFS, android.content.Context.MODE_PRIVATE).getString(KEY, null) == stamp(context)
    }.getOrDefault(false)

    fun markFailedHere(context: android.content.Context) {
        runCatching {
            context.applicationContext.getSharedPreferences(RecorderTrustStore.PREFS, android.content.Context.MODE_PRIVATE)
                .edit().putString(KEY, stamp(context)).commit()
        }
    }

    private fun stamp(context: android.content.Context): String = "${com.baba.callvault.BuildConfig.VERSION_CODE}:${RecorderTrustStore.bootCount(context)}"
}

/** The pure choices of the attempt loop (M1): when the next attempt is the keyless fallback, what an attempt adds, and when the phone is remembered. */
internal object KeyAttempts {
    fun initial(failedHere: Boolean, max: Int): Int = if (failedHere) max - 1 else 0

    fun useFallback(keyFailures: Int, max: Int): Boolean = keyFailures >= max - 1

    fun afterAttempt(keyFailures: Int, wasFallback: Boolean, state: LaunchKeyState): Int =
        if (!wasFallback && state.keyNotPassed()) keyFailures + 1 else keyFailures

    fun remember(keyFailures: Int, max: Int): Boolean = keyFailures >= max - 1
}

/**
 * M1: the moment the fallback daemon's pid line is read, its record (pid, start time, boot, now) is committed, and only then is the window closed
 * that holds back a keyless delivery. True when saved.
 */
internal object FallbackRecord {
    fun save(context: android.content.Context, filter: LaunchStreamFilter): Boolean {
        val pid = filter.pid ?: return false
        if (!FallbackLaunchWindow.isOpen()) return false
        val saved = RecorderTrustStore.writeChannelFailed(context, ChannelFailedRecord(pid.pid, pid.startTicks, RecorderTrustStore.bootCount(context), System.currentTimeMillis()))
        com.baba.callvault.system.diagnostics.TrustLog.event(context, com.baba.callvault.utils.safelog.SafeLine.of(if (saved) com.baba.callvault.utils.safelog.templates.SetupLines.TR_FALLBACK_RECORDED else com.baba.callvault.utils.safelog.templates.SetupLines.TR_FALLBACK_NOT_SAVED))
        FallbackLaunchWindow.close()
        return saved
    }
}
