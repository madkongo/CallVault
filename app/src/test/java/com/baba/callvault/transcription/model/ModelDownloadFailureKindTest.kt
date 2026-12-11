/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription.model

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import androidx.work.ListenableWorker
import androidx.work.testing.TestListenableWorkerBuilder
import com.baba.callvault.testing.IsolatedWorkManagerRule
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.net.InetAddress
import java.net.ServerSocket
import java.security.MessageDigest
import kotlin.concurrent.thread

/**
 * G10 §7.4 (#310), the worker half of `ModelDownloadStateTest`: the REAL [ModelDownloadWorker] stores why its attempt failed
 * (SERVER for an HTTP error, NETWORK for a broken connection), committed per model, and clears it when the model is installed.
 * Against a loopback server, so nothing leaves the machine.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ModelDownloadFailureKindTest {

    @get:Rule
    val workManagerRule = IsolatedWorkManagerRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val body = "a tiny model".toByteArray()
    private var server: ServerSocket? = null

    @Before
    fun setUp() {
        workManagerRule.start(IsolatedWorkManagerRule.synchronousConfiguration())
        ModelDownloadFailures.clear(context, ID)
    }

    @After
    fun tearDown() {
        server?.close()
        ModelDownloadFailures.clear(context, ID)
        ModelRepository.modelsDir(context).deleteRecursively()
    }

    /** Answers every request on loopback with [status] (and [body] when 200). */
    private fun serve(status: Int): String {
        val socket = ServerSocket(0, 4, InetAddress.getLoopbackAddress()).also { server = it }
        thread(isDaemon = true) {
            while (!socket.isClosed) {
                val client = runCatching { socket.accept() }.getOrNull() ?: break
                client.use { c ->
                    val reader = c.getInputStream().bufferedReader()
                    while (reader.readLine()?.isNotEmpty() == true) Unit
                    val payload = if (status == 200) body else ByteArray(0)
                    val head = "HTTP/1.1 $status X\r\nContent-Length: ${payload.size}\r\nConnection: close\r\n\r\n"
                    c.getOutputStream().apply { write(head.toByteArray()); write(payload); flush() }
                }
            }
        }
        return "http://127.0.0.1:${socket.localPort}/model.bin"
    }

    private fun model(url: String) = object : DownloadableModel {
        override val id = ID
        override val fileName = "g10f-test-model.bin"
        override val url = url
        override val sha256 = MessageDigest.getInstance("SHA-256").digest(body).joinToString("") { "%02x".format(it) }
        override val sizeBytes = body.size.toLong()
    }

    private fun runWorker(url: String): ListenableWorker.Result = runBlocking {
        val request = ModelDownloadWorker.buildRequest(model(url), DownloadNetwork.WIFI_ONLY)
        TestListenableWorkerBuilder<ModelDownloadWorker>(context).setInputData(request.workSpec.input).build().doWork()
    }

    @Test
    fun `an HTTP error retries and is stored as a server failure`() {
        val result = runWorker(serve(503))

        assertTrue("an HTTP error must retry: $result", result is ListenableWorker.Result.Retry)
        assertEquals(ModelDownloadFailures.Kind.SERVER, ModelDownloadFailures.read(context, ID))
    }

    @Test
    fun `a refused connection retries and is stored as a network failure`() {
        val closed = ServerSocket(0, 1, InetAddress.getLoopbackAddress()).run { localPort.also { close() } }

        val result = runWorker("http://127.0.0.1:$closed/model.bin")

        assertTrue("a broken connection must retry: $result", result is ListenableWorker.Result.Retry)
        assertEquals(ModelDownloadFailures.Kind.NETWORK, ModelDownloadFailures.read(context, ID))
    }

    @Test
    fun `an installed model clears the stored failure`() {
        ModelDownloadFailures.record(context, ID, ModelDownloadFailures.Kind.SERVER)

        val result = runWorker(serve(200))

        assertTrue("the download did not succeed: $result", result is ListenableWorker.Result.Success)
        assertNull("a success left the old failure behind", ModelDownloadFailures.read(context, ID))
    }

    @Test
    fun `an unreadable record is absent, never a cause`() {
        context.getSharedPreferences("cv_model_download_failures", Context.MODE_PRIVATE).edit().putInt(ID, 3).commit()
        assertNull(ModelDownloadFailures.read(context, ID))
    }

    private companion object {
        const val ID = "g10f-test-model"
    }
}
