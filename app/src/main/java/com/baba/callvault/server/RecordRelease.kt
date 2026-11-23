/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/** Stops and releases a record as two independent steps: a stop() that throws must not skip the release (the stuck-mic case). */
internal object RecordRelease {
    /** Runs [stop] (its failure is swallowed) then [release]; returns release's failure, if any, for the audit. */
    fun run(stop: () -> Unit, release: () -> Unit): Throwable? {
        runCatching(stop)
        return runCatching(release).exceptionOrNull()
    }
}
