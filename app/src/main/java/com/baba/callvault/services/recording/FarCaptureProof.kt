/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.content.Context

/**
 * Whether a call app's far side has ever been captured on this phone in the normal mode (audit #8). "The far side was
 * never heard" cannot be told from a far capture that silently failed, or that the app opted out of, unless this package
 * has been heard on an earlier normal-mode call: only then does silence on a later one mean nobody answered.
 */
object FarCaptureProof {
    interface Store {
        fun has(pkg: String): Boolean
        fun add(pkg: String)
        fun remove(pkg: String)
    }

    fun isProven(store: Store, pkg: String): Boolean = store.has(pkg)

    /** At the end of a call: a normal-mode call whose far side the start host measured, and heard, proves its package. */
    enum class Change { NONE, PROVEN, CLEARED }

    fun noteCallEnded(
        store: Store, pkg: String?, wasNormalMode: Boolean, farMeasured: Boolean, farHeard: Boolean, nearSpoke: Boolean = false,
    ): Change {
        if (pkg == null || !wasNormalMode || !farMeasured) return Change.NONE
        if (!farHeard) {
            // The user talked (so the call was answered) and the far side was never heard: the app may have opted out of
            // capture since (an update). The proof no longer holds; the LINE discard falls back to keep-with-warning.
            if (!nearSpoke || !store.has(pkg)) return Change.NONE
            store.remove(pkg)
            return Change.CLEARED
        }
        if (store.has(pkg)) return Change.NONE
        store.add(pkg)
        return Change.PROVEN
    }

    fun prefsStore(context: Context): Store = object : Store {
        private val prefs = context.getSharedPreferences("far_capture_proof", Context.MODE_PRIVATE)
        override fun has(pkg: String) = prefs.getBoolean(pkg, false)
        override fun add(pkg: String) { prefs.edit().putBoolean(pkg, true).apply() }
        override fun remove(pkg: String) { prefs.edit().remove(pkg).apply() }
    }
}
