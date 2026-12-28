/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.core.net.toUri
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.AppCallNames
import com.baba.callvault.utils.safelog.SafeLine
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * BabApps #560 S8 / D14 (T15 b, c): a waiting app call saved under a template name has its mark on disk before the file is
 * visible, rebuilt from the note's voip=true when it was lost; an older `_voip` name gets none, with one line.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class WaitingAppCallMarkTest {

    @get:Rule val tmp = TemporaryFolder()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val now = 1_800_000_000_000L
    private val stamp = "20261126_194804.850+0200"

    @Before
    fun setUp() {
        app.getSharedPreferences("cv_app_call_names", Context.MODE_PRIVATE).edit().clear().commit()
        AppCallNames.resetForTest(app)
        AppPreferences(app).setFileNameTemplate("{date}_{source}_{contact_name}")
        LiveStagingFiles.clearForTest()
        com.baba.callvault.services.recording.PlayableFile.checkForTest = { true }
    }

    @After
    fun tearDown() {
        AppCallNames.resetForTest(null)
        AppPreferences(app).setFileNameTemplate(AppPreferences.DefaultsValue.FILE_NAME_TEMPLATE)
        LiveStagingFiles.clearForTest()
        com.baba.callvault.services.recording.PlayableFile.checkForTest = null
    }

    private fun waitingAppCall(name: String): File {
        val f = File(tmp.newFolder(), "rec_wait_${name.hashCode()}.tmp")
        f.writeBytes(ByteArray(500))
        f.setLastModified(now)
        WaitingNote.write(
            f,
            WaitingNote(StagingNote("none", name, "audio/ogg", now - 60_000L), now, WaitingNote.Extras(isVoip = true, appCallMix = false, direction = null)),
            durable = false,
        )
        return f
    }

    private class Env(override val files: List<File>, override val now: Long) : WaitingPublisher.Env {
        val lines = mutableListOf<String>()
        val markAtPublish = mutableListOf<String?>()
        override fun folderProblem(): String? = null
        override fun callActive(): Boolean = false
        override fun publish(file: File, name: String, mimeType: String): Pair<Uri, String> {
            markAtPublish += AppCallNames.markOf(name)?.label
            return "content://x/document/$name".toUri() to name
        }
        override suspend fun beforeCatalog(name: String, uri: Uri, mimeType: String, note: WaitingNote): Boolean = false
        override suspend fun catalog(name: String, uri: Uri, bytes: Long, startedAt: Long): Throwable? = null
        override suspend fun afterSaved(saved: SavedCallSteps.Saved) = Unit
        override fun record(line: SafeLine) { lines += line.render() }
    }

    @Test
    fun `T15b a waiting app call whose mark was lost gets it back, on disk, before the file is visible`() = runBlocking {
        val name = "${stamp}_WhatsApp_Dana.ogg"
        val env = Env(listOf(waitingAppCall(name)), now)
        assertEquals(1, WaitingPublisher.run(env).saved)
        assertEquals(listOf<String?>("WhatsApp"), env.markAtPublish)
        assertTrue(env.lines.toString(), env.lines.any { it.contains("mark rebuilt") })
        AppCallNames.resetForTest(app)
        assertEquals("WhatsApp", AppCallNames.markOf(name)?.label)
    }

    @Test
    fun `T15c an older _voip waiting call gets no mark, with one line`() = runBlocking {
        val name = "${stamp}_voip-WhatsApp_Dana.ogg"
        val env = Env(listOf(waitingAppCall(name)), now)
        assertEquals(1, WaitingPublisher.run(env).saved)
        assertNull(AppCallNames.markOf(name))
        assertEquals(env.lines.toString(), 1, env.lines.count { it.contains("none rebuilt") })
    }

    @Test
    fun `L4 the none-rebuilt line is written once per process, not for every waiting _voip call`() = runBlocking {
        val first = Env(listOf(waitingAppCall("${stamp}_voip-WhatsApp_Dana.ogg")), now)
        val second = Env(listOf(waitingAppCall("20261126_200000.000+0200_voip-Signal_Bob.ogg")), now)
        assertEquals(1, WaitingPublisher.run(first).saved)
        assertEquals(1, WaitingPublisher.run(second).saved)
        assertEquals((first.lines + second.lines).toString(), 1, (first.lines + second.lines).count { it.contains("none rebuilt") })
    }
}
