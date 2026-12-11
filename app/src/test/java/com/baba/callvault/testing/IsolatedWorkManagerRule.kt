/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.testing

import android.content.Context
import android.util.Log
import androidx.test.core.app.ApplicationProvider
import androidx.work.Configuration
import androidx.work.WorkManager
import androidx.work.impl.WorkManagerImpl
import androidx.work.testing.SynchronousExecutor
import androidx.work.testing.TestDriver
import androidx.work.testing.WorkManagerTestInitHelper
import org.junit.rules.ExternalResource

/**
 * A test WorkManager owned by ONE test (BabApps #470). The only place in the test sources that starts or closes one
 * (TestIsolationGuardTest enforces that, and forbids closeWorkDatabase()).
 *
 * WorkManager's instance is a JVM static that Robolectric does not reset. A test that leaves one behind, with waiting
 * (network-constrained or delayed) work in it, breaks the next class in the same fork: its `enqueueUniqueWork` records nothing
 * (G11-A SidecarMarksTest -> DurationBudgetTest, 2026-11-27).
 *
 * - Before each test: whatever an earlier test left is cancelled and dropped, so the test starts with NO WorkManager,
 *   exactly as in a fresh JVM.
 * - [start] (in `@Before` or in the test itself) starts a fresh test WorkManager with the test's own configuration.
 * - After each test: everything is cancelled and the instance dropped again (see [reset] for why its database stays open).
 *
 * Use: `@get:Rule val workManager = IsolatedWorkManagerRule()`, then `workManager.start(config)` where the test used to call
 * `WorkManagerTestInitHelper.initializeTestWorkManager(context, config)`.
 */
class IsolatedWorkManagerRule : ExternalResource() {

    private val context: Context get() = ApplicationProvider.getApplicationContext()

    override fun before() = reset()

    override fun after() = reset()

    /** WorkManagerTestInitHelper's own default configuration (`initializeTestWorkManager(context)`), after dropping any leftover. */
    fun start(): WorkManager {
        reset()
        WorkManagerTestInitHelper.initializeTestWorkManager(context)
        return WorkManager.getInstance(context)
    }

    /** A fresh test WorkManager with [configuration], after dropping any leftover. */
    fun start(configuration: Configuration): WorkManager {
        reset()
        WorkManagerTestInitHelper.initializeTestWorkManager(context, configuration)
        return WorkManager.getInstance(context)
    }

    /** The driver of the WorkManager this test started; fails loudly when none was started. */
    val testDriver: TestDriver
        get() = WorkManagerTestInitHelper.getTestDriver(context) ?: error("IsolatedWorkManagerRule: start() was not called")

    companion object {

        /** Debug logging and a synchronous executor: the configuration most tests here use. */
        fun synchronousConfiguration(): Configuration =
            Configuration.Builder().setMinimumLoggingLevel(Log.DEBUG).setExecutor(SynchronousExecutor()).build()

        /**
         * Cancels all work of the current WorkManager and drops the instance, so the next test starts with none. Nothing to do when
         * none is initialised. A failing cancel is NOT swallowed (the test fails), but the instance is still dropped.
         *
         * Its work database is deliberately NOT closed. A CoroutineWorker of the test can still be finishing on its own thread
         * (cancelled work completes asynchronously) and writes its result to that database; closing it under the worker threw
         * "no current transaction" into the coroutine machinery, which kotlinx-coroutines-test then reported as a failure of the
         * NEXT runTest test (HomeFolderLiveTest, single-JVM run, 2026-11-27). The dropped database is in memory and unreachable
         * once its stragglers finish; forkEvery bounds what they hold.
         */
        fun reset() {
            val current = WorkManagerImpl.getInstance() ?: return
            try {
                current.cancelAllWork().result.get()
            } finally {
                WorkManagerImpl.setDelegate(null)
            }
        }
    }
}
