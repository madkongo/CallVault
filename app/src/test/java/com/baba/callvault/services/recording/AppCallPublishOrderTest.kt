/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.recordings.AppCallNames
import com.baba.callvault.data.recordings.db.RecordingDatabase
import com.baba.callvault.services.recording.aftercall.AfterCallDecision
import com.baba.callvault.services.recording.verdict.FinishState
import com.baba.callvault.system.interop.MetadataSidecar
import com.baba.callvault.system.storage.FinishedCallLength
import com.baba.callvault.system.storage.SafHelper
import com.baba.callvault.testing.IsolatedDbRule
import com.baba.callvault.transcription.TranscriptionScheduler
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockkObject
import io.mockk.unmockkAll
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * BabApps #560 through the coordinator's real finish path (T9, T14, T15a, D12): an app call that ends is published under the
 * template name resolved ONCE; its mark is in memory before the file is published and committed to disk (commit, not apply) in the
 * background finish; the catalog, the hold and the mark all use the published name even when the template changes mid-publish;
 * its details file says it is an app call. Only the world is faked: the folder publish, the file size, the hold, the details file
 * the waveform and the transcription queue. The finish itself is the private finishCallEnd, entered by reflection with a real EndCapture.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class AppCallPublishOrderTest {

    @get:Rule
    val isolatedDb = IsolatedDbRule()

    private val app: Application = ApplicationProvider.getApplicationContext()
    private val stamp = "20261126_194804.850+0200"
    private val template = "{date}_{direction}_{source}_{contact_name}"
    private val published = CopyOnWriteArrayList<String>()
    private val markAtPublish = CopyOnWriteArrayList<String?>()
    private val held = CopyOnWriteArrayList<String>()
    private val appCallMix = CopyOnWriteArrayList<Boolean?>()
    private val commits = CopyOnWriteArrayList<String>()
    private val onDiskAtPublish = CopyOnWriteArrayList<Boolean>()
    private val finished = CountDownLatch(1)
    private var duringPublish: () -> Unit = {}

    @Before
    fun setUp() {
        app.getSharedPreferences("cv_app_call_names", Context.MODE_PRIVATE).edit().clear().commit()
        AppCallNames.resetForTest(app)
        // The editor seam (review L7): which keys each commit() carried.
        AppCallNames.commitEditor = { key, editor -> commits += key; editor.commit() }
        AppPreferences(app).setFileNameTemplate(template)
        AppPreferences(app).setMinDurationSeconds(0)
        PlayableFile.checkForTest = { true }
        mockkObject(SafHelper, AfterCallDecision, MetadataSidecar, FinishedCallLength, TranscriptionScheduler)
        every {
            SafHelper.publishStagedRecording(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers {
            val name = thirdArg<String>()
            markAtPublish += AppCallNames.markOf(name)?.label
            onDiskAtPublish += name in commits
            published += name
            duringPublish()
            Uri.parse("content://x/document/$name")
        }
        every { SafHelper.fileSize(any(), any()) } returns 1_000L
        every { AfterCallDecision.tryHold(any(), any(), any(), any(), any()) } answers { held += secondArg<String>(); false }
        coEvery {
            MetadataSidecar.writeIfEnabled(any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any(), any())
        } answers { appCallMix += arg<Boolean?>(11) }
        coEvery { FinishedCallLength.waveformAndLength(any(), any(), any()) } returns Unit
        every { TranscriptionScheduler.transcribeAfterCallIfEnabled(any(), any()) } returns Unit
        // The last step of the background finish that matters here: the catalog row, the hold and the details file are behind it.
        every { AfterCallDecision.routeAtCallEnd(any(), any(), any(), any(), any()) } answers { finished.countDown(); true }
    }

    @After
    fun tearDown() {
        unmockkAll()
        PlayableFile.checkForTest = null
        AppCallNames.resetForTest(null)
        AppPreferences(app).setFileNameTemplate(AppPreferences.DefaultsValue.FILE_NAME_TEMPLATE)
    }

    /** Ends one app call whose start name is [startName], published into a folder, through the coordinator's real finish. */
    private fun endCall(startName: String, lateApp: String? = null, caller: String? = null, direction: String? = null) {
        val staging = File(app.filesDir, "staging_${startName.hashCode()}.ogg").apply { writeBytes(ByteArray(4_000) { 7 }) }
        val saf = SafHelper.SafResult(
            uri = null, descriptor = ParcelFileDescriptor.open(staging, ParcelFileDescriptor.MODE_READ_ONLY), displayName = startName,
            stagingFile = staging, folderUri = Uri.parse("content://tree/recordings"), fileName = startName, mimeType = "audio/ogg",
        )
        // Built where the real end builds it (endRecording, exactly as on main: the late lookups only, no template).
        val finalName: (String) -> String = { n -> VoipLateCaller.finalName(n, lateApp, caller, direction) }
        val captureClass = Class.forName("com.baba.callvault.services.recording.VoipRecordingCoordinator\$EndCapture")
        val ctor = captureClass.declaredConstructors.single { it.parameterCount == 22 }.apply { isAccessible = true }
        val now = System.currentTimeMillis()
        val capture = ctor.newInstance(
            saf, false, 60_000L, "com.whatsapp", finalName, null, false, null, null, false, false, true, "audio/ogg",
            null, now - 60_000L, now, true, null, false, true, emptyList<Long>(), "",
        )
        val finish = VoipRecordingCoordinator::class.java.getDeclaredMethod(
            "finishCallEnd", Context::class.java, captureClass, String::class.java, FinishState::class.java, java.lang.Long::class.java,
        ).apply { isAccessible = true }
        finish.invoke(VoipRecordingCoordinator, app, capture, null, FinishState.FINALISED, null)
        assertTrue("the background finish ran", finished.await(20, TimeUnit.SECONDS))
    }

    @Test
    fun `T9 T15a the mark is set before the publish, and committed to disk with commit()`() {
        endCall("${stamp}_voip-WhatsApp.ogg", caller = "Dana", direction = "out")
        val name = "${stamp}_out_WhatsApp_Dana.ogg"
        assertEquals(listOf(name), published)
        assertEquals(listOf<String?>("WhatsApp"), markAtPublish)
        assertTrue("commit() carried the mark: $commits", name in commits)
        AppCallNames.resetForTest(app)
        assertEquals(AppCallNames.Mark("WhatsApp", template), AppCallNames.markOf(name))
        assertEquals("D12: the details file says app call", listOf<Boolean?>(true), appCallMix)
    }

    @Test
    fun `T14 a template changed mid-publish splits nothing - catalog, hold and mark use the published name`() = runBlocking {
        duringPublish = { AppPreferences(app).setFileNameTemplate("{source}_{date}_{contact_name}") }
        endCall("${stamp}_voip-Signal_Bob.ogg")
        val name = published.single()
        assertEquals("${stamp}_Signal_Bob.ogg", name)
        assertEquals(listOf(name), held)
        assertTrue("catalogued as $name", RecordingDatabase.get(app).recordingDao().findByName(name) != null)
        assertEquals(template, AppCallNames.markOf(name)?.template)
    }

    @Test
    fun `M2 the mark is on disk before the file is published, so a death during the publish leaves no markless app call`() {
        endCall("${stamp}_voip-WhatsApp.ogg", caller = "Dana", direction = "out")
        assertEquals(listOf(true), onDiskAtPublish)
    }

    @Test
    fun `L2 the template is read after the stop, just before the publish - the stop path is as on main`() {
        val src = listOf(File("src/main/java/com/baba/callvault/services/recording/VoipRecordingCoordinator.kt"), File("app/src/main/java/com/baba/callvault/services/recording/VoipRecordingCoordinator.kt")).first { it.isFile }.readText()
        val end = src.substringAfter("private fun endRecording(").substringBefore("private fun finishCallEnd(")
        assertTrue(end.contains("val finalName: (String) -> String = { n -> VoipLateCaller.finalName(n, lateApp, caller, VoipDirection.nameToken(callDirection)) }"))
        assertTrue("no template read before the stop", "getFileNameTemplate" !in end && "AppCallPublishName" !in end)
        // L1: the coordinator never writes a mark itself; the one commit is in AppCallPublishName.atCallEnd, before the publish.
        assertTrue("AppCallNames.commitMark" !in src)
    }
}
