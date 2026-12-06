/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

/** What the near re-take needs to know about the accessibility-uid list (BabApps #522). */
internal interface A11yNear {
    /**
     * Whether our uid is ON the list now, for a re-take. [why] is the evidence that made the list worth asking about: [A11yWord.NEAR_SILENCED] and
     * [A11yWord.ZERO_RUN] read it fresh (and put it back when it is gone), [A11yWord.BEFORE_RETAKE] may answer from a confirmation under 2 s old.
     * False when it is not on, or cannot be read: the re-take then follows the no-list gate.
     */
    fun confirmOn(why: A11yWord): Boolean

    /** Whether the call app's uid is known; the plain rule never applies without it. */
    val callUidKnown: Boolean get() = true

    /** The guard gave up: the near side is released for good and nothing is re-taken. */
    val retakesStopped: Boolean

    companion object {
        /** No list (today's gate): never ON, never stopped. */
        val OFF: A11yNear = object : A11yNear {
            override fun confirmOn(why: A11yWord) = false
            override val retakesStopped = false
        }
    }
}
