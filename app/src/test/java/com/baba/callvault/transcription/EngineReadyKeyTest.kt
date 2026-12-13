/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.transcription.cloud.CloudKeyStore
import com.baba.callvault.transcription.cloud.TranscriptionService
import com.baba.callvault.transcription.model.TranscriptionModel
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * BabApps #576 L1: a cloud engine is READY only when its saved key decrypts. A key that is saved but cannot be decrypted (the Keystore
 * key is gone after a lock-screen change) used to count as ready, so a held run was released into the same failure. The decrypt is
 * bounded, never on the main thread, and an answer that cannot be had means "not ready", told once.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class EngineReadyKeyTest {

    @get:Rule val isolatedDb = IsolatedDbRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val prefs get() = AppPreferences(context)
    private val service = TranscriptionService.GROQ
    private val pool = Executors.newSingleThreadExecutor()

    @Before
    fun setUp() {
        QueueTestKit.reset(context)
        prefs.setTranscriptionService(service)
        prefs.recordCloudConsent(service)
        context.getSharedPreferences(CloudKeyStore.FILE_NAME, Context.MODE_PRIVATE).edit().putString("key_groq", "sealed").commit()
    }

    @After
    fun tearDown() {
        pool.shutdownNow()
        context.getSharedPreferences(CloudKeyStore.FILE_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        TranscriptionEngineChoice.resetKeyCheckForTest()
        QueueTestKit.reset(context)
    }

    /** What a hold or release thread does: the check runs off the main thread. */
    private fun readyOffMain(): Boolean =
        pool.submit<Boolean> { TranscriptionEngineChoice.isReady(context, prefs, TranscriptionModel.DEFAULT) }.get()

    @Test
    fun `a saved key that cannot be decrypted is not ready, and it is said once`() {
        // The real decrypt: the sealed text above was never made by this phone's Keystore key.
        assertFalse(readyOffMain())
        assertFalse(readyOffMain())

        val log = QueueTestKit.timeline(context)
        assertEquals(log, 1, Regex("saved cloud key is not usable now, reason=UNDECRYPTABLE").findAll(log).count())
    }

    @Test
    fun `a saved key that decrypts makes the engine ready`() {
        TranscriptionEngineChoice.keyDecrypt = { _, _ -> "gsk-test" }

        assertTrue(readyOffMain())
    }

    @Test
    fun `no saved key is not ready`() {
        context.getSharedPreferences(CloudKeyStore.FILE_NAME, Context.MODE_PRIVATE).edit().clear().commit()

        assertFalse(readyOffMain())
    }

    @Test
    fun `a decrypt that hangs ends in not ready after the bound, never blocks the caller for ever, and is told`() {
        val hang = CountDownLatch(1)
        TranscriptionEngineChoice.keyDecrypt = { _, _ -> hang.await(); "late" }
        TranscriptionEngineChoice.keyCheckTimeoutMs = 150

        val started = System.nanoTime()
        val ready = readyOffMain()
        val tookMs = (System.nanoTime() - started) / 1_000_000
        hang.countDown()

        assertFalse(ready)
        assertTrue("waited $tookMs ms", tookMs < 2_000)
        assertTrue(QueueTestKit.timeline(context).contains("saved cloud key is not usable now, reason=TIMED_OUT"))
    }

    @Test
    fun `asked on the main thread the decrypt is not made and the answer is not ready`() {
        var decrypted = false
        TranscriptionEngineChoice.keyDecrypt = { _, _ -> decrypted = true; "k" }

        // A JVM test runs on the main looper.
        assertFalse(TranscriptionEngineChoice.isReady(context, prefs, TranscriptionModel.DEFAULT))

        assertFalse("the Keystore was asked on the main thread", decrypted)
        assertTrue(QueueTestKit.timeline(context).contains("reason=MAIN_THREAD"))
    }

    @Test
    fun `an on-device engine needs no key check`() {
        prefs.setTranscriptionService(TranscriptionService.ON_DEVICE)
        var decrypted = false
        TranscriptionEngineChoice.keyDecrypt = { _, _ -> decrypted = true; "k" }

        readyOffMain()

        assertFalse(decrypted)
    }
}
