/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.server

/**
 * The recorder-side half of clearing a stuck microphone in place (GitHub #92); the pieces it touches are passed in.
 *
 * Only when nothing is recording: a release must never end a live call's capture. Looks at the audio service's active
 * recordings before and after, so the app can tell a leak of ours from another shell process or from the orphan only a
 * process end clears.
 */
internal object StrayRelease {
    fun run(
        hostUid: Int,
        hostPid: Int,
        busyReason: () -> String?,
        registry: StrayCaptureRegistry,
        killScrcpyChildren: () -> Int,
        readConfigs: () -> List<RecordingConfigFact>?,
        releaseHandoff: () -> String? = { null },
        gate: ((() -> Unit) -> Unit) = { it() },
        handoffGeneration: () -> Long = { 0L },
    ): StrayReleaseReport {
        // The gate (shared with the start paths) is held only for the two checks and the release itself, which are local and
        // fast. The audio-service reads and the scrcpy kill (up to 2 s per child) run outside it, so a call's handoff start
        // never waits behind them.
        var refused: String? = null
        var chosen: List<CaptureHandle> = emptyList()
        var seenHandoff = 0L
        gate {
            refused = busyReason()
            // What may be released is decided here, once: a capture opened later (a call starting) is never in it.
            if (refused == null) { chosen = registry.snapshot(); seenHandoff = handoffGeneration() }
        }
        refused?.let { return StrayReleaseReport(hostUid, hostPid, it, emptySet(), emptyList(), 0, null, null) }
        val own = chosen.map { it.sessionId }.toSet()
        val before = runCatching(readConfigs).getOrNull()

        var released: List<ReleasedCapture> = emptyList()
        var handoff: String? = null
        gate {
            // Asked again right before touching anything: the read above takes a binder round trip.
            refused = busyReason()
            // startHandoff never sets "recording": a handoff delivered since the snapshot is a call's own capture, and the held
            // record below would be IT. Refuse everything, as for a running recording.
            if (refused == null && handoffGeneration() != seenHandoff) refused = "a recording is running (a handoff started after the check)"
            if (refused == null) {
                released = registry.release(chosen)
                // The daemon's held handoff record: with no recording running it is a leak (or an arm-ahead probe), and
                // registry.release does not reach it. Dropping it also drops the IAudioRecord proxy that keeps the native track
                // and the op alive.
                handoff = runCatching(releaseHandoff).getOrElse { "handoff release failed: ${it.javaClass.simpleName}: ${it.message}" }
            }
        }
        refused?.let { return StrayReleaseReport(hostUid, hostPid, it, emptySet(), emptyList(), 0, before, null) }
        val killed = runCatching(killScrcpyChildren).getOrDefault(0)
        val after = runCatching(readConfigs).getOrNull()
        return StrayReleaseReport(hostUid, hostPid, null, own, released, killed, before, after, handoff)
    }
}
