/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.ExistingWorkPolicy
import androidx.work.Operation
import androidx.work.PeriodicWorkRequest
import androidx.work.WorkManager
import java.util.UUID

/**
 * The one way the app cancels, or replaces, work that may be in the foreground (BabApps #576 redesign r8, §1 S12 and D4;
 * PromotedWorkGuardTest).
 *
 * A cancel reaches a worker only when WorkManager's serial executor runs the cancel task, and that task may empty Processor's foreground
 * map and send a STOP. Until then the worker still looks unstopped, so a run that joined it would queue its START behind that STOP. Each
 * call here therefore runs under [ForegroundRegistry.joinLock] (WorkManager queues its task before returning, §8 F6) and marks every live
 * entry with its Operation until `op.result` completes, success or failure ([ForegroundRegistry.marking]): a marked run is never joined.
 *
 * Every cancel of a worker that calls `promotion.promote` goes through here, and so does every enqueue with a policy that cancels a
 * running one (REPLACE, CANCEL_AND_REENQUEUE). A cancel of work that never goes foreground is listed in the guard, with its reason.
 */
internal object PromotedWork {

    fun cancelUniqueWork(workManager: WorkManager, name: String): Operation = ForegroundRegistry.marking { workManager.cancelUniqueWork(name) }

    fun cancelWorkById(workManager: WorkManager, id: UUID): Operation = ForegroundRegistry.marking { workManager.cancelWorkById(id) }

    fun cancelAllWorkByTag(workManager: WorkManager, tag: String): Operation = ForegroundRegistry.marking { workManager.cancelAllWorkByTag(tag) }

    /** `enqueueUniqueWork` with [policy]: a REPLACE cancels the running run, so it marks. */
    fun enqueueUnique(workManager: WorkManager, name: String, policy: ExistingWorkPolicy, request: androidx.work.OneTimeWorkRequest): Operation =
        if (policy == ExistingWorkPolicy.REPLACE) {
            ForegroundRegistry.marking { workManager.enqueueUniqueWork(name, policy, request) }
        } else {
            workManager.enqueueUniqueWork(name, policy, request)
        }

    /** `enqueueUniquePeriodicWork` with [policy]: CANCEL_AND_REENQUEUE cancels the running run, so it marks. */
    fun enqueueUniquePeriodic(workManager: WorkManager, name: String, policy: ExistingPeriodicWorkPolicy, request: PeriodicWorkRequest): Operation =
        if (policy == ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE) {
            ForegroundRegistry.marking { workManager.enqueueUniquePeriodicWork(name, policy, request) }
        } else {
            workManager.enqueueUniquePeriodicWork(name, policy, request)
        }
}
