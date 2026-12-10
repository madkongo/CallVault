/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.server

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.baba.callvault.media.journal.AacJournal
import com.baba.callvault.media.journal.JournalFiles
import org.junit.After
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File

/**
 * BabApps #561 emulator smoke, on the real recorder over a real binder (uid 2000), the way [RecorderDaemonRoundTripTest] starts it:
 * a VoIP start through [RecorderStart.voip] with the journal still records, and a journal fd whose O_APPEND was cleared (the ladder's
 * second rung) crosses the binder and is written by the recorder after its preamble, so the cut-off repair still has its journal.
 *
 * ⚠️ Emulator only: it pkills the recorder daemon by class name.
 */
@RunWith(AndroidJUnit4::class)
class RecorderJournalRungDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var service: IRecorderService? = null
    private var launchPipe: ParcelFileDescriptor? = null

    @After
    fun tearDown() {
        runCatching { service?.stopRecording() }
        runCatching { service?.disarmVoipCapture() }
        runCatching { shell("pkill -f $DAEMON_CLASS") }
        runCatching { launchPipe?.close() }
        JournalRefused.clearForTest()
    }

    @Test
    fun a_voip_start_with_the_plain_journal_still_records() = recordVoip(clearAppend = false)

    @Test
    fun a_journal_fd_without_append_crosses_the_binder_and_is_written_after_its_preamble() = recordVoip(clearAppend = true)

    private fun recordVoip(clearAppend: Boolean) {
        val binder = startDaemonAndAwaitBinder()
        assertNotNull("The daemon never delivered its binder to the app", binder)
        service = binder
        assumeTrue("the VoIP capture policy could not be armed on this emulator", binder!!.armVoipCapture())

        val out = File(context.filesDir, "rung-smoke-$clearAppend.m4a").apply { delete() }
        val journalFile = AacJournal.fileFor(out).apply { delete() }
        val outPfd = ParcelFileDescriptor.open(out, ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE)
        val journal = requireNotNull(JournalFiles.open(context, out, "audio/mp4a-latm")) { "the journal could not be made" }
        val preamble = journalFile.length()
        if (clearAppend) assertTrue("the append flag could not be cleared", JournalAppend.drop(journal))

        val lines = ArrayList<String>()
        val started = outPfd.use { RecorderStart.voip(binder, "aac", 64_000, it, journal) { l -> lines += l.render() } }
        assertTrue("the VoIP start was refused: $lines", started)
        assertTrue("the ladder ran on a healthy recorder: $lines", lines.none { it.contains("did not reach") })
        assertTrue("the capture never began", waitUntil(5_000) { binder.isRecording })
        Thread.sleep(RECORD_MS)
        binder.stopRecording()
        waitUntil(5_000) { !binder.isRecording }

        assertTrue("the recorder wrote no audio", out.length() > 0)
        assertTrue("the recorder wrote nothing after the journal's preamble ($preamble bytes)", journalFile.length() > preamble)
        val read = AacJournal.read(journalFile.readBytes(), Long.MAX_VALUE)
        assertNotNull("the journal's format block is unreadable: the recorder's bytes did not land after the preamble", read.header)
        out.delete(); journalFile.delete()
    }

    private fun startDaemonAndAwaitBinder(): IRecorderService? {
        val apk = context.applicationInfo.sourceDir
        shell("pkill -f $DAEMON_CLASS")
        Thread.sleep(500)
        val secret = requireNotNull(RecorderTrustStore.secretOrCreate(context)) { "the install secret is unreadable" }
        val cert = SigningCert.ownHash(context)
        val certEnv = if (cert != null) " CV_CERT=$cert" else ""
        launchPipe = instrumentation.uiAutomation.executeShellCommand("setsid env CLASSPATH=$apk CV_IS=$secret$certEnv app_process / $DAEMON_CLASS $apk")
        waitUntil(BINDER_TIMEOUT_MS) { RecorderConnection.service != null }
        return RecorderConnection.service
    }

    private fun waitUntil(timeoutMs: Long, condition: () -> Boolean): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (runCatching(condition).getOrDefault(false)) return true
            Thread.sleep(POLL_MS)
        }
        return false
    }

    private fun shell(cmd: String) {
        instrumentation.uiAutomation.executeShellCommand(cmd).use { pfd ->
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { it.readBytes() }
        }
    }

    private companion object {
        const val DAEMON_CLASS = "com.baba.callvault.server.RecorderServer"
        const val BINDER_TIMEOUT_MS = 15_000L
        const val POLL_MS = 100L
        const val RECORD_MS = 3_000L
    }
}
