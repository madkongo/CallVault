/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import java.time.LocalDateTime
import java.time.ZoneId

/**
 * Which OTHER apps were recording while a call was recorded, read from the audio service's `RecordActivityMonitor`
 * (`dumpsys audio`, through the recorder's shell: the app can name only its own recording configurations) (BabApps #410, G8).
 *
 * Google Phone's call screening and call transcription and Samsung's call AI can take the call-record stream, and a second
 * capturer then gets zeros, one side, or an error. Android has no API that says so; this is the evidence, and a call is only
 * ever said to have MAYBE been affected.
 *
 * A client is named only when it is a real app (uid 10000 or more, so never the shell recorder host, the system or the media
 * servers, and never CallVault itself) and either it STARTED recording inside the call window or it holds a call source
 * (VOICE_CALL, VOICE_UPLINK, VOICE_DOWNLINK) right now. Hotword listeners ("Hey Google") are always running and are never
 * named; a voice-recognition capture only counts when it started inside the call. At most [MAX_NAMES] names, sorted.
 * Timestamps carry no year; the window's own year is used.
 */
object RecordingClients {

    private const val FIRST_APPLICATION_UID = 10_000
    const val MAX_NAMES = 5

    private const val SRC_HOTWORD = "HOTWORD"
    private val CALL_SOURCES = setOf("VOICE_CALL", "VOICE_UPLINK", "VOICE_DOWNLINK")

    private val EVENT = Regex(
        """(?:(\d\d)-(\d\d) (\d\d):(\d\d):(\d\d):(\d{3}) )?rec (start|update|stop) riid:(\d+) uid:(\d+) session:\d+ src:(\w+)\s+(?:not silenced|silenced)\s+pack:(\S+)"""
    )

    private data class Client(val pack: String, val src: String, val live: Boolean, val startedInWindow: Boolean)

    fun concurrentPackages(
        dump: String?,
        ownPackage: String,
        windowStartMs: Long,
        windowEndMs: Long,
        zone: ZoneId = ZoneId.systemDefault(),
    ): List<String> {
        if (dump.isNullOrBlank()) return emptyList()
        val year = java.time.Instant.ofEpochMilli(windowStartMs).atZone(zone).year
        val byRiid = LinkedHashMap<String, Client>()
        for (m in EVENT.findAll(dump)) {
            val g = m.groupValues
            val uid = g[9].toIntOrNull() ?: continue
            val pack = g[11]
            if (uid < FIRST_APPLICATION_UID || pack == ownPackage) continue
            val at = timestamp(year, g, zone)
            val startInWindow = g[7] == "start" && at != null && at in windowStartMs..windowEndMs
            val before = byRiid[g[8]]
            byRiid[g[8]] = Client(pack, g[10], live = g[7] != "stop", startedInWindow = startInWindow || before?.startedInWindow == true)
        }
        return byRiid.values
            .filter { it.src != SRC_HOTWORD }
                        .filter { it.startedInWindow || (it.live && it.src in CALL_SOURCES) }
            .map { it.pack }.distinct().sorted().take(MAX_NAMES)
    }

    private fun timestamp(year: Int, g: List<String>, zone: ZoneId): Long? {
        if (g[1].isEmpty()) return null
        return runCatching {
            LocalDateTime.of(year, g[1].toInt(), g[2].toInt(), g[3].toInt(), g[4].toInt(), g[5].toInt(), g[6].toInt() * 1_000_000)
                .atZone(zone).toInstant().toEpochMilli()
        }.getOrNull()
    }
}
