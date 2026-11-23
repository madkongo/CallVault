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
    const val REFUSED_RECORDING = "a recording is running; nothing released"

    fun run(
        hostUid: Int,
        hostPid: Int,
        isRecording: () -> Boolean,
        registry: StrayCaptureRegistry,
        killScrcpyChildren: () -> Int,
        readConfigs: () -> List<RecordingConfigFact>?,
    ): StrayReleaseReport {
        if (isRecording()) {
            return StrayReleaseReport(hostUid, hostPid, REFUSED_RECORDING, emptySet(), emptyList(), 0, null, null)
        }
        val own = registry.liveSessionIds()
        val before = runCatching(readConfigs).getOrNull()
        val released = registry.releaseAll()
        val killed = runCatching(killScrcpyChildren).getOrDefault(0)
        val after = runCatching(readConfigs).getOrNull()
        return StrayReleaseReport(hostUid, hostPid, null, own, released, killed, before, after)
    }
}
