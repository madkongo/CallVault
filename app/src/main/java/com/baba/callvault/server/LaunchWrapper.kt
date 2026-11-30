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

    fun opened() { opened = true }

    fun drainEnded(sawPid: Boolean, sawNoSecret: Boolean) {
        this.sawPid = sawPid
        this.sawNoSecret = sawNoSecret
        ended = true
    }

    /**
     * The start key did not reach the launch: the stream opened and ended, and it either said so (`cv:nosecret`) or never printed the daemon's pid
     * line (which the wrapper prints the moment it has read the key). A stream that never opened, or is still draining, says nothing about the key.
     */
    fun keyNotPassed(): Boolean = opened && ended && (sawNoSecret || !sawPid)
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
