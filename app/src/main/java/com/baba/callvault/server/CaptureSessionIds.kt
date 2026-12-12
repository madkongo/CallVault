/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import java.util.concurrent.atomic.AtomicLong

/**
 * The id of one capture, allocated when the call's engine is made (BabApps N2-050). Whatever a capture measures (speaker turns,
 * levels) is stored under this id, so a call that starts while the last one is still saving can neither take nor wipe it.
 */
object CaptureSessionIds {
    /** "No session": what a test or an old caller that has none passes. Never allocated by [next]. */
    const val NONE: Long = 0L

    private val last = AtomicLong(NONE)

    fun next(): Long = last.incrementAndGet()
}
