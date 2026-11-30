/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * A tap on Share, Transcribe, Summarise or Join while the distribution is frozen opens the card's current row as a dialog (G09-A F2,
 * design 3.5). The tap site only says that it was held; the dialog host on Home listens here. No listener (the app is not showing
 * Home, a share arriving from another app) is told to the caller, which then falls back to a toast.
 */
object FreezeTapRequests {

    private val flow = MutableSharedFlow<FrozenConsumer>(extraBufferCapacity = 1, onBufferOverflow = BufferOverflow.DROP_OLDEST)

    val requests: SharedFlow<FrozenConsumer> = flow.asSharedFlow()

    /** @return true when a dialog host heard the request; false when nobody is listening. */
    fun offer(consumer: FrozenConsumer): Boolean {
        if (flow.subscriptionCount.value == 0) return false
        return flow.tryEmit(consumer)
    }

    /** The dialog host's listening: while [lifecycle] is RESUMED only, so a tap that arrives with the app in the background is not "heard". */
    suspend fun collectWhileResumed(lifecycle: Lifecycle, onTap: suspend (FrozenConsumer) -> Unit) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) { requests.collect { onTap(it) } }
    }
}
