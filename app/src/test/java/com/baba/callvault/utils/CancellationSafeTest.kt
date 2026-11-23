/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** runCatching around a suspend call swallows the cancellation that is meant to stop it; this does not. */
class CancellationSafeTest {

    @Test
    fun `a failure is returned as a failure`() {
        val result = runCatchingSuspend { error("boom") }
        assertTrue(result.isFailure)
        assertEquals("boom", result.exceptionOrNull()?.message)
    }

    @Test
    fun `a result is returned as a success`() {
        assertEquals(3, runCatchingSuspend { 3 }.getOrNull())
    }

    @Test
    fun `a cancellation is rethrown, not swallowed`() {
        try {
            runCatchingSuspend { throw CancellationException("stop") }
            fail("the cancellation was swallowed")
        } catch (e: CancellationException) {
            assertEquals("stop", e.message)
        }
    }
}
