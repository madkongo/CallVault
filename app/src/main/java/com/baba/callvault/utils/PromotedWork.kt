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
 * The one way the app cancels, or replaces, work that may be in the foreground (BabApps #576 M3, PromotedWorkGuardTest).
 *
 * A cancel reaches a worker only when WorkManager's serial executor runs the cancel task. Until then the worker still looks unstopped to
 * [ForegroundPromotion], so a run that promotes in that gap joins it and queues its `startForegroundService` behind the STOP that the
 * cancel is about to send: ForegroundServiceDidNotStartInTimeException on Android 12+. Each call here first tells [ForegroundPromotion]
 * ([ForegroundPromotion.stopIssued]), so the next promoter waits for the stop, and only then issues the cancel or the replace.
 *
 * Every cancel of a worker that calls `promotion.promote` goes through here, and so does every enqueue with a policy that cancels a
 * running one (REPLACE, CANCEL_AND_REENQUEUE). A cancel of work that never goes foreground is listed in the guard, with its reason.
 */
internal object PromotedWork {

    fun cancelUniqueWork(workManager: WorkManager, name: String): Operation {
        ForegroundPromotion.stopIssued()
        return workManager.cancelUniqueWork(name)
    }

    fun cancelWorkById(workManager: WorkManager, id: UUID): Operation {
        ForegroundPromotion.stopIssued()
        return workManager.cancelWorkById(id)
    }

    fun cancelAllWorkByTag(workManager: WorkManager, tag: String): Operation {
        ForegroundPromotion.stopIssued()
        return workManager.cancelAllWorkByTag(tag)
    }

    /** `enqueueUniqueWork` with [policy]: a REPLACE cancels the running run, so it is marked first. */
    fun enqueueUnique(workManager: WorkManager, name: String, policy: ExistingWorkPolicy, request: androidx.work.OneTimeWorkRequest): Operation {
        if (policy == ExistingWorkPolicy.REPLACE) ForegroundPromotion.stopIssued()
        return workManager.enqueueUniqueWork(name, policy, request)
    }

    /** `enqueueUniquePeriodicWork` with [policy]: CANCEL_AND_REENQUEUE cancels the running run, so it is marked first. */
    fun enqueueUniquePeriodic(workManager: WorkManager, name: String, policy: ExistingPeriodicWorkPolicy, request: PeriodicWorkRequest): Operation {
        if (policy == ExistingPeriodicWorkPolicy.CANCEL_AND_REENQUEUE) ForegroundPromotion.stopIssued()
        return workManager.enqueueUniquePeriodicWork(name, policy, request)
    }

}
