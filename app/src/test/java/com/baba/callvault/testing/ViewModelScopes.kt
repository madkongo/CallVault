/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.testing

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Ends a test's view models before `Dispatchers.resetMain()`. A bare `viewModelScope.cancel()` returns while a `withContext(Dispatchers.IO)`
 * block of that scope is still running; when it returns, its IO thread resumes the caller on Dispatchers.Main. If that lands while the
 * next test's `Dispatchers.setMain` runs, kotlinx-coroutines-test throws "Dispatchers.Main is used concurrently with setting it"
 * (HomeViewModelTrashTest on GitHub's runner, 2026-12-11). Joining waits until no coroutine of the scope can touch Main again.
 */
object ViewModelScopes {
    /** A scope that has not ended by then is a hung block in the view model: a test failure that names it, never a silent wait. */
    private const val END_TIMEOUT_MS = 30_000L

    fun end(vararg viewModels: ViewModel?) = end(viewModels.filterNotNull())

    fun end(viewModels: Collection<ViewModel>) = runBlocking {
        withTimeout(END_TIMEOUT_MS) { viewModels.forEach { it.viewModelScope.coroutineContext.job.cancelAndJoin() } }
    }
}
