/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.integrations.adb.TransportTimeline
import com.baba.callvault.server.WifiJoinEvent
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.KeepAliveLines
import com.baba.callvault.utils.safelog.templates.RecorderLines
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Writes the recorder's Wi-Fi watch lines ([WifiJoinEvent]) into the always-on log (review N15), the same timeline as
 * the app's own "Wi-Fi approval (Shizuku)" lines, and remembers each access point Android now trusts.
 */
object WifiJoinEvents {

    private const val TAG = "CV:WifiApproveShizuku"
    const val PREFIX = "Wi-Fi approval (Shizuku): "
    private val NEWLINES = Regex("[\\r\\n]+")
    private const val MAX_KEY_CHARS = 64

    /** A line that reaches the app later than this says when the recorder saw it. */
    private const val LATE_MS = 10_000L

    /** Input from another process is capped: this many lines per hand-over, this many characters per line. */
    const val MAX_LINES = 64
    const val MAX_CHARS = 512

    /** The parser reads the whole sentence up to this bound (its own words can sit after a long tail); only the tail is cut. */
    private const val MAX_PARSE_CHARS = 8_192

    fun record(context: Context, encoded: Array<String>?, nowMs: Long = System.currentTimeMillis()) {
        val events = encoded.orEmpty().take(MAX_LINES).mapNotNull { WifiJoinEvent.decode(it) }
        if (events.isEmpty()) return
        val prefs = AppPreferences(context)
        events.forEach { event ->
            val line: SafeLine = lineFor(event, nowMs)
            if (event.warn) AppLogger.w(TAG, line.render()) else AppLogger.i(TAG, line.render())
            runCatching { TransportTimeline.event(context, line) }
                .onFailure { AppLogger.w(TAG, "Could not write the transport timeline: ${it.message}") }
            val key = event.trustedKey
            if (key.isNotBlank() && key.length <= MAX_KEY_CHARS && key.all { it.isLetterOrDigit() }) {
                prefs.addApprovedAccessPointKey(key, event.atMs)
            }
        }
    }

    fun lineFor(event: WifiJoinEvent, nowMs: Long): SafeLine {
        val late = nowMs - event.atMs > LATE_MS
        val text = event.text.replace(NEWLINES, " ").take(MAX_PARSE_CHARS)
        // The recorder's text is ours: parsed whole into its typed line (only an exception tail is cut); a text that fits no shape is a skeleton, never dropped.
        val inner = Arg.line(KeptSwitchLines.parse(text) ?: SafeLine.of(RecorderLines.UNTRUSTED_TEXT, Arg.skeleton(text.take(MAX_CHARS))))
        if (!late) return SafeLine.of(KeepAliveLines.WJE_LINE, inner)
        val clock = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date(event.atMs)).split(":").map { it.toIntOrNull() ?: 0 }
        return SafeLine.of(KeepAliveLines.WJE_LINE_LATE, inner, KeepAliveArgs.twoDigits(clock[0]), KeepAliveArgs.twoDigits(clock[1]), KeepAliveArgs.twoDigits(clock[2]))
    }
}
