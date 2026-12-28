/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import com.baba.callvault.data.voip.VoipAnswerSignal
import io.mockk.every
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipJudgeProofTest : VoipJudgeRigBase() {
    private val pkg = "com.example.reinstalled"

    @Test fun acceptedAbsenceForgetsAnswerProof() {
        assertTrue(VoipAnswerSignal.learn(context, pkg))
        assertTrue(VoipAnswerSignal.learn(context, context.packageName))
        host(live = { otherLive })
        val watcher = startDetector()
        pair()
        run(3000)
        val worker = org.robolectric.util.ReflectionHelpers.getField<VoipStartWorker>(watcher, "startWorker")
        org.robolectric.Shadows.shadowOf(checkNotNull(worker.looperForTest())).idle()
        org.robolectric.Shadows.shadowOf(context.packageManager).installPackage(
            android.content.pm.PackageInfo().apply { packageName = pkg })
        assertEquals(VoipAnswerHold.Plan.LEARN, VoipAnswerHold.plan(context, true, pkg, true))
        assertTrue(VoipAnswerSignal.proven(context, context.packageName))
    }

    @Test fun matchedFallbackCannotProposeLearning() {
        assertTrue(VoipAnswerSignal.learn(context, pkg))
        val service = modern({ "$oldRecorderLive;rec=unread;aepoch=aa:0" },
            { lineDump.substringBefore("  riid") }) {
            lineLive.replace("tel=not-read", "tel=$lineApp") +
                ";tgate=in;tongoing=$lineApp;tself=$lineApp;tmanaged=0;aepoch=aa:0"
        }
        val answer = VoipJudgeLookup.lookup(context, service, null, true, false,
            options = VoipJudgeLookup.Options(null, false, true))
        assertNotNull(answer.owners)
        assertFalse(answer.complete)
        assertEquals(setOf(lineApp), answer.recorders)
        val evidence = checkNotNull(answer.evidence)
        assertNull(evidence.acceptedEffect)
        val state = VoipJudgeHistory.state
        VoipJudgeHistory.state = state.copy(sigSeq = state.sigSeq + 1)
        checkNotNull(evidence.fallbackCleanup).invoke()
        assertTrue(VoipAnswerSignal.proven(context, pkg))
    }

    @Test fun uncertainOrChangedInstallationRetainsProof() {
        val pm = io.mockk.mockk<android.content.pm.PackageManager>()
        val missing = android.content.pm.PackageManager.NameNotFoundException()
        val service = host()
        assertTrue(VoipAnswerSignal.learn(context, pkg))
        every { pm.getPackageInfo(pkg, 0) } throws SecurityException()
        fun observe() = VoipNormalModeEvidence.read(context, pm, emptySet(), emptySet(), true, service,
            false, deferEffects = true)
        observe().acceptedEffect?.invoke()
        assertTrue(VoipAnswerSignal.proven(context, pkg))
        every { pm.getPackageInfo(pkg, 0) } throws missing
        val pending = observe()
        assertTrue(VoipAnswerSignal.proven(context, pkg))
        every { pm.getPackageInfo(pkg, 0) } returns android.content.pm.PackageInfo()
        checkNotNull(pending.acceptedEffect).invoke()
        assertTrue(VoipAnswerSignal.proven(context, pkg))
        every { pm.getPackageInfo(pkg, 0) } throws missing
        val stale = observe()
        host()
        checkNotNull(stale.acceptedEffect).invoke()
        assertTrue(VoipAnswerSignal.proven(context, pkg))
    }
}
