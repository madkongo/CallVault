/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.updates

import android.content.Context
import androidx.work.WorkInfo
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * What the Home banner says it waits for (#563), refreshed from the two things it depends on: the install job's state and the phone's
 * network. [onWait] is called with every new wording, whichever of the two changed it.
 *
 * The network is watched for as long as [scope] lives (the view model's): [UpdateNetworkWatch] is registered and removed on the IO
 * dispatcher, the removal in the coroutine's own `finally`, which runs when the scope is cancelled. The callback never runs on the main thread.
 */
class UpdateBannerWaitFeed(
    private val context: Context,
    scope: CoroutineScope,
    private val onWait: (UpdateWait) -> Unit,
) {
    private val infos = MutableStateFlow<List<WorkInfo>>(emptyList())
    private val network = MutableStateFlow(UpdateNetworkRead.NONE)

    init {
        scope.launch(Dispatchers.IO) {
            // A phone whose network cannot be watched or read keeps the wording of the job's last change: never a crash of the screen.
            val watch = runCatching { UpdateNetworkWatch(context) { readNetwork() } }.getOrNull()
            try {
                watch?.start()
                readNetwork() // after the callback is in: no change slips between the read and the register
                awaitCancellation()
            } finally {
                watch?.stop()
            }
        }
        scope.launch {
            combine(infos, network) { jobs, net -> UpdateBannerState.wait(jobs, net) }
                .distinctUntilChanged()
                .collect { onWait(it) }
        }
    }

    private fun readNetwork() {
        runCatching { UpdateNetworkChoice.read(context) }.onSuccess { network.value = it }
    }

    /** The install job's state changed: reads the network afresh (off the main thread) and returns the wording for these [jobs]. */
    suspend fun onJobs(jobs: List<WorkInfo>): UpdateWait {
        val net = withContext(Dispatchers.IO) { UpdateNetworkChoice.read(context) }
        network.value = net
        infos.value = jobs
        return UpdateBannerState.wait(jobs, net)
    }
}
