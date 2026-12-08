/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

/**
 * The four audio dumps taken a few seconds into every VoIP call (BabApps #545 S1-H5): `audio_latency` (AudioFlinger), `voip_policy` (audio policy),
 * `voip_players` and `voip_tracks`. Each runs under the audio locks in the recorder mid-call and its text goes to the debug log only, so with debug
 * logging off they are not taken at all (before: four dumps in every call, the text thrown away). The lines logged with it on are the same as before.
 * The call-end `voip_audio_log` for a call whose far side was not heard is separate and unchanged ([VoipRecordingCoordinator.logOneSidedDiagnostics]).
 */
internal object RouteDiagnosticDumps {
    const val LATENCY = "audio_latency"
    val ROUTING = listOf("voip_policy", "voip_players", "voip_tracks")

    /** Takes the dumps through [ask] (one call per dump) and says them through [log]; nothing at all when [debugLoggingOn] is false. */
    fun take(debugLoggingOn: Boolean, ask: (String) -> String?, log: (String) -> Unit, linesPerLogLine: Int = 25) {
        if (!debugLoggingOn) return
        val latency = ask(LATENCY)?.lineSequence()?.map { it.trim() }?.filter { it.isNotEmpty() }?.joinToString(" | ")
        log("App-call output threads: ${latency ?: "(unavailable)"}")
        // Where the call's audio is going, for a far party that comes out silent — see DiagnosticDumps. Several lines per dump, each capped, so a report carries them whole.
        ROUTING.forEach { key ->
            val dump = ask(key)?.lineSequence()?.map { it.trim() }?.filter { it.isNotEmpty() }?.toList().orEmpty()
            if (dump.isEmpty()) log("App-call $key: (unavailable)")
            dump.chunked(linesPerLogLine).forEachIndexed { i, part -> log("App-call $key [${i + 1}]: ${part.joinToString(" | ")}") }
        }
    }
}
