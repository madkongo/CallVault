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
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val TAG = "CV:UpdateBannerWaitFeed"

/**
 * What the Home banner says it waits for (#563), refreshed from the two things it depends on: the install job's state and the phone's
 * network. [onWait] is called with every new wording, whichever of the two changed it.
 *
 * The network is watched only while an install job is unfinished: [onJobs] registers one [UpdateNetworkWatch] when a job is queued or
 * running and removes it when the job has finished, so a phone with no update in progress holds no callback at all. The callbacks'
 * own capabilities feed the reading (no binder call per change). Registration and removal run on the IO dispatcher, and the scope's
 * end removes a callback still registered, in the coroutine's own `finally`. A callback never runs on the main thread.
 */
class UpdateBannerWaitFeed(
    private val context: Context,
    scope: CoroutineScope,
    private val readNetwork: () -> UpdateNetworkRead = { UpdateNetworkChoice.read(context) },
    private val onWait: (UpdateWait) -> Unit,
) {
    private val infos = MutableStateFlow<List<WorkInfo>>(emptyList())
    private val network = MutableStateFlow(UpdateNetworkRead.UNKNOWN)
    private val lock = Any()
    private var watch: UpdateNetworkWatch? = null
    private var closed = false

    /** True once the registered watch has delivered a reading: from then on it stands in for the binder read of [readNetwork]. */
    @Volatile private var watchFed = false

    init {
        // ATOMIC: a scope cancelled before this coroutine is dispatched still runs it up to its first suspension, so the watch is closed
        // (and a later onJobs registers nothing) whichever way the race between the scope's end and the dispatch goes.
        scope.launch(Dispatchers.IO, start = CoroutineStart.ATOMIC) {
            try {
                awaitCancellation()
            } finally {
                setWatching(false, final = true)
            }
        }
        scope.launch {
            combine(infos, network) { jobs, net -> UpdateBannerState.wait(jobs, net) }
                .distinctUntilChanged()
                .collect { onWait(it) }
        }
    }

    /**
     * Registers the watch when [busy] and none is registered; removes it when not [busy] (or [final]). A watch removed is gone for good,
     * and the next busy period builds a new one. A phone whose network cannot be watched keeps the wording of the job's last change.
     */
    private fun setWatching(busy: Boolean, final: Boolean = false) {
        var toStart: UpdateNetworkWatch? = null
        var toStop: UpdateNetworkWatch? = null
        synchronized(lock) {
            if (closed) return
            if (final) closed = true
            if (busy && !final) {
                if (watch == null) {
                    watch = try {
                        UpdateNetworkWatch(context) { read -> network.value = read; watchFed = true }
                    } catch (e: RuntimeException) {
                        AppLogger.w(TAG, "Could not build the network watch for the update banner: ${e.javaClass.simpleName}")
                        null
                    }
                    toStart = watch
                }
            } else {
                toStop = watch
                watch = null
                watchFed = false
            }
        }
        toStart?.start()
        toStop?.stop()
    }

    /**
     * The install job's state changed: watches the network while a job is unfinished, reads it afresh (off the main thread) and returns
     * the wording for these [jobs].
     */
    suspend fun onJobs(jobs: List<WorkInfo>): UpdateWait = withContext(Dispatchers.IO) {
        setWatching(busy = jobs.any { !it.state.isFinished })
        // A registered watch that has already reported knows the network: no binder call per change of the job.
        val net = if (watchFed && synchronized(lock) { watch != null }) network.value else readNetwork()
        network.value = net
        infos.value = jobs
        UpdateBannerState.wait(jobs, net)
    }
}
