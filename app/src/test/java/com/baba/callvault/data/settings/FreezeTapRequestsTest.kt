/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.data.settings

import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** G09-A F2: a tap on Share, Transcribe, Summarise or Join while frozen opens the card's dialog, so the host has to be there to hear it. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FreezeTapRequestsTest {

    @Test
    fun `with no dialog host listening the request is not taken, so the caller falls back to telling the user`() {
        assertFalse(FreezeTapRequests.offer(FrozenConsumer.SHARE))
    }

    @Test
    fun `with a dialog host listening the request reaches it and is taken`() = runTest(UnconfinedTestDispatcher()) {
        val heard = async { FreezeTapRequests.requests.first() }
        assertTrue(FreezeTapRequests.offer(FrozenConsumer.SUMMARY))
        assertEquals(FrozenConsumer.SUMMARY, heard.await())
    }

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry.createUnsafe(this)
        override val lifecycle: Lifecycle get() = registry
    }

    @Test
    fun `a host that is not resumed does not hear a tap, so the caller tells the user instead`() = runTest(UnconfinedTestDispatcher()) {
        val owner = Owner()
        owner.registry.currentState = Lifecycle.State.STARTED
        val heard = ArrayList<FrozenConsumer>()
        val job = launch { FreezeTapRequests.collectWhileResumed(owner.lifecycle) { heard += it } }
        assertFalse("backgrounded or not yet resumed: nobody is showing the dialog", FreezeTapRequests.offer(FrozenConsumer.MERGE))
        owner.registry.currentState = Lifecycle.State.RESUMED
        assertTrue(FreezeTapRequests.offer(FrozenConsumer.MERGE))
        assertEquals(listOf(FrozenConsumer.MERGE), heard)
        owner.registry.currentState = Lifecycle.State.STARTED
        assertFalse("the app went to the background again", FreezeTapRequests.offer(FrozenConsumer.SHARE))
        job.cancel()
    }
}
