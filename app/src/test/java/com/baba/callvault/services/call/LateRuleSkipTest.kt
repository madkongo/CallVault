/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.call

import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.services.recording.RecordingForegroundService
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * #265 / H4 (G03 §3.2, brief correction 2): a number proven after the start goes to its own field, and the rule it
 * trips rides in the STOP intent. Nothing reads it until G03-B2, so the recording is published meanwhile.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class LateRuleSkipTest {

    private class CapturingContext(base: Context) : ContextWrapper(base) {
        val started = mutableListOf<Intent>()
        override fun getApplicationContext(): Context = this
        override fun startService(service: Intent): ComponentName? { started += service; return null }
    }

    @Test fun `a rule that would skip an auto-recorded call becomes the late rule skip`() {
        assertEquals("record-only-selected", LateRuleSkip.ruleSkip(true, AutoRecord(false, AutoRecord.RULE_RECORD_ONLY)))
    }

    @Test fun `a call that was only offered gets no late rule skip (nothing to discard, a Record tap is never undone)`() {
        assertNull(LateRuleSkip.ruleSkip(false, AutoRecord(false, AutoRecord.RULE_RECORD_ONLY)))
    }

    @Test fun `a late number that the rules record, or auto-record off, gives no skip`() {
        assertNull(LateRuleSkip.ruleSkip(true, AutoRecord(true)))
        assertNull(LateRuleSkip.ruleSkip(true, AutoRecord(false, ruleSkip = null)))
    }

    @Test fun `the STOP intent sent at IDLE carries the late number and the rule skip`() {
        val ctx = CapturingContext(ApplicationProvider.getApplicationContext())
        RecordingServiceCommander(ctx).send(RecordingForegroundService.ACTION_STOP_RECORDING) {
            LateRuleSkip.putStopExtras(it, "+972500000000", "record-only-selected")
        }
        val stop = ctx.started.single()
        assertEquals(RecordingForegroundService.ACTION_STOP_RECORDING, stop.action)
        assertEquals("record-only-selected", stop.getStringExtra(LateRuleSkip.EXTRA_LATE_RULE_SKIP))
        assertEquals("+972500000000", stop.getStringExtra(LateRuleSkip.EXTRA_LATE_NUMBER))
    }

    @Test fun `a STOP without a late number carries neither extra`() {
        val ctx = CapturingContext(ApplicationProvider.getApplicationContext())
        RecordingServiceCommander(ctx).send(RecordingForegroundService.ACTION_STOP_RECORDING) { LateRuleSkip.putStopExtras(it, null, null) }
        val stop = ctx.started.single()
        assertFalse(stop.hasExtra(LateRuleSkip.EXTRA_LATE_RULE_SKIP))
        assertFalse(stop.hasExtra(LateRuleSkip.EXTRA_LATE_NUMBER))
    }

    /**
     * Brief correction 2: until G03-B2 there is no reader, so the recording service's stop path publishes as it always
     * did. Pinned at the source: no production file other than the writer reads the extras, the recording service does
     * not mention them, and no stand-in discard was wired to the late rule.
     */
    @Test fun `with no reader the recording is still published, nothing outside the writer touches the extras`() {
        val main = File(listOf("src/main/java", "app/src/main/java").first { File(it).isDirectory })
        val readers = main.walkTopDown().filter { it.isFile && it.extension == "kt" }
            .filter { f -> f.readText().let { it.contains("EXTRA_LATE_RULE_SKIP") || it.contains("lateRuleSkip") } }
            .map { it.name }.toSet()
        assertEquals(setOf("LateRuleSkip.kt", "CallSessionManager.kt"), readers)
        val rfs = main.walkTopDown().single { it.name == "RecordingForegroundService.kt" }.readText()
        assertFalse(rfs.contains("LateRuleSkip"))
        val csm = main.walkTopDown().single { it.name == "CallSessionManager.kt" }.readText()
        assertFalse("no stand-in discard", csm.contains("discardSilentSelfManaged") || csm.contains("release(discard"))
        assertTrue(csm.contains("LateRuleSkip.waitingLine("))
    }
}
