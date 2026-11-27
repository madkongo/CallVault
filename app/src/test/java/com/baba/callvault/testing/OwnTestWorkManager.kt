/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.testing

import android.content.Context
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.WorkManagerTestInitHelper

/**
 * A test WorkManager owned by one test (FIXER-RULES "Test isolation"). WorkManager's instance is a JVM static that Robolectric does
 * not reset, so code under test that queues work (the call-session manager's call-end checks, for example) otherwise queues it into
 * whatever WorkManager an EARLIER class in the same fork left behind, and that leftover waiting work breaks the next class's
 * `enqueueUniqueWork` (DurationBudgetTest, twice). [own] in `@Before`, [release] in `@After`.
 */
object OwnTestWorkManager {

    /** Drops any leftover WorkManager of an earlier class, then starts a fresh one for this test. */
    fun own(context: Context) {
        release(context)
        WorkManagerTestInitHelper.initializeTestWorkManager(context, Configuration.Builder().setExecutor(SynchronousExecutor()).build())
    }

    /** Cancels everything queued and closes the work database. Safe when none was started (nothing to release). */
    fun release(context: Context) {
        runCatching { WorkManager.getInstance(context).cancelAllWork().result.get() }
        runCatching { WorkManagerTestInitHelper.closeWorkDatabase() }
    }
}
