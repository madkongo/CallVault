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
    ): StrayReleaseReport {
        busyReason()?.let { return StrayReleaseReport(hostUid, hostPid, it, emptySet(), emptyList(), 0, null, null) }
        // What may be released is decided here, once: a capture opened while this runs (a call starting) is never in it.
        val chosen = registry.snapshot()
        val own = chosen.map { it.sessionId }.toSet()
        val before = runCatching(readConfigs).getOrNull()
        // Asked again right before touching anything: the read above takes a binder round trip.
        busyReason()?.let { return StrayReleaseReport(hostUid, hostPid, it, emptySet(), emptyList(), 0, before, null) }
        val released = registry.release(chosen)
        // The daemon's held handoff record: with no recording running it is a leak (or an arm-ahead probe), and registry.release
        // does not reach it. Dropping it also drops the IAudioRecord proxy that keeps the native track and the op alive.
        val handoff = runCatching(releaseHandoff).getOrElse { "handoff release failed: ${it.javaClass.simpleName}: ${it.message}" }
        val killed = runCatching(killScrcpyChildren).getOrDefault(0)
        val after = runCatching(readConfigs).getOrNull()
        return StrayReleaseReport(hostUid, hostPid, null, own, released, killed, before, after, handoff)
    }
}
