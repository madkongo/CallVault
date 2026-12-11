/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.IBinder
import java.lang.ref.WeakReference

/**
 * W3-G06 §2.3 (H6, proof (e)): the recorder binder whose "clear other recorder processes" FINISHED. Only such a host may take the
 * call-start fast path: a hand-over binder that was never cleared goes through today's locked path. Keyed by binder identity; it dies
 * with its binder (weak), and a mode switch clears it.
 */
object StaleClearMemo {

    @Volatile
    private var cleared: WeakReference<IBinder>? = null

    /** A clear on [binder] answered (it ran to completion, whatever it found). */
    fun noteCleared(binder: IBinder?) {
        cleared = binder?.let { WeakReference(it) }
    }

    /** Whether [binder] is the host a finished clear ran on. */
    fun isClearedHost(binder: IBinder?): Boolean = binder != null && cleared?.get() === binder

    fun clear() {
        cleared = null
    }
}
