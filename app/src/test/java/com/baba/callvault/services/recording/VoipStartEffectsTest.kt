/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.services.recording

import android.app.Application
import android.app.NotificationManager
import androidx.test.core.app.ApplicationProvider
import com.baba.callvault.data.voip.SkippedAppCalls
import com.baba.callvault.services.recording.CallAppIdentity.Kind
import com.baba.callvault.services.recording.CallAppIdentity.UidApp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * G03-A §2.3 / §2.4 / §8 (VoipAskMeWiringTest, VoipIdentityWiringTest): an episode run through the real [VoipStartRun],
 * [StartSkipFlow] and [VoipStartEffects], with the identity reads and the coordinator's start replaced at the host edge.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class VoipStartEffectsTest {

    private val app: Application get() = ApplicationProvider.getApplicationContext()
    private val devyce = 10412
    private val teams = 10395
    private val apps = mapOf(devyce to UidApp.Pkg("io.devyce.client"), teams to UidApp.Pkg("com.microsoft.teams"))
    private fun v(answer: String) = CallAppIdentity.decide(CallCandidatesAnswer.parse(answer), { apps[it] ?: UidApp.Unknown }, setOf("com.microsoft.teams"))
    private val teamsCall = v("v1;cap=$teams:VC:false;play=$teams;mode=empty;tel=empty;filtered=0;ms=1")
    private val devyceCall = v("v1;cap=$devyce:VC:false;play=$devyce;mode=$teams;tel=not-read;filtered=0;ms=1")
    private val pending = v("v1;cap=empty;play=empty;mode=empty;tel=not-read;filtered=0;ms=1")

    private class Queue : VoipStartRun.Scheduler {
        val now = ArrayDeque<Runnable>(); val delayed = LinkedHashMap<Runnable, Long>()
        override fun post(work: Runnable): Boolean { now.addLast(work); return true }
        override fun postDelayed(work: Runnable, delayMs: Long): Boolean { delayed[work] = delayMs; return true }
        override fun remove(work: Runnable) { now.remove(work); delayed.remove(work) }
        fun drain() { while (now.isNotEmpty()) now.removeFirst().run() }
        fun fire() { val d = delayed.keys.toList(); delayed.clear(); d.forEach { it.run() }; drain() }
    }

    private class Host(val reads: ArrayDeque<CallAppIdentity.Verdict>) : VoipStartEffects.Host {
        val started = mutableListOf<StartRequest>()
        var live = true
        override fun isLive(episode: Int) = live
        override fun onMain(work: Runnable) = work.run()
        override fun afterAct() = Unit
        override fun read(gate: DeepReadGate?): CallAppIdentity.Verdict = reads.removeFirst()
        override fun start(request: StartRequest): VoipRecordingCoordinator.StartResult { started += request; return VoipRecordingCoordinator.StartResult.STARTED }
        override fun onTooLate(episode: Int) = Unit
        override fun callerFor(pkg: String): String? = null
    }

    private fun prompts() = shadowOf(app.getSystemService(NotificationManager::class.java)).allNotifications
        .count { it.extras?.getCharSequence(android.app.Notification.EXTRA_TITLE) != null }

    @Before fun setUp() {
        app.getSharedPreferences(SkippedAppCalls.PREFS, 0).edit().clear().commit()
        app.getSystemService(NotificationManager::class.java).cancelAll()
    }

    private fun episode(ask: Boolean, host: Host): Queue {
        val q = Queue()
        val fx = VoipStartEffects(app, VoipStartEffects.CallInfo(ask, viaNormalMode = false, callDetectedAt = 0L, endsAtPost = 0),
            CallIdentityCache({ 0L }), host)
        VoipStartRun(7, q, fx) { 0L }.begin()
        q.drain()
        return q
    }

    @Test fun `auto-start - the #450 shape starts at once, attributed to Devyce`() {
        val host = Host(ArrayDeque(listOf(devyceCall)))
        episode(ask = false, host)
        assertEquals(1, host.started.size)
        assertEquals(Kind.DISAGREE, host.started.single().verdict.identity.kind)
        assertEquals("io.devyce.client", host.started.single().verdict.identity.label?.pkg)
        assertEquals(7, host.started.single().episode)
    }

    @Test fun `auto-start - two confirmed Teams reads start nothing, and leave a Home row`() {
        val host = Host(ArrayDeque(listOf(teamsCall, teamsCall)))
        episode(ask = false, host).fire()
        assertTrue(host.started.isEmpty())
        assertEquals(listOf("com.microsoft.teams"), SkippedAppCalls.rows(app, System.currentTimeMillis()).map { it.pkg })
    }

    @Test fun `auto-start - one confirmed Teams read then anything else records`() {
        val host = Host(ArrayDeque(listOf(teamsCall, pending)))
        episode(ask = false, host).fire()
        assertEquals(1, host.started.size)
        assertEquals(Kind.PENDING, host.started.single().verdict.identity.kind)
    }

    @Test fun `ask me - two confirmed Teams reads post no prompt (N2-008)`() {
        val host = Host(ArrayDeque(listOf(teamsCall, teamsCall)))
        episode(ask = true, host).fire()
        assertEquals(0, prompts())
        assertTrue(host.started.isEmpty())
        assertEquals(1, SkippedAppCalls.rows(app, System.currentTimeMillis()).size)
    }

    @Test fun `ask me - an app that is not excluded gets the prompt, and nothing starts until Record`() {
        val host = Host(ArrayDeque(listOf(devyceCall)))
        episode(ask = true, host)
        assertEquals(1, prompts())
        assertTrue(host.started.isEmpty())
    }

    @Test fun `a skip that reverses retracts its Home row and records`() {
        val host = Host(ArrayDeque(listOf(teamsCall, teamsCall, devyceCall)))
        val q = Queue()
        val fx = VoipStartEffects(app, VoipStartEffects.CallInfo(false, false, 0L, 0), CallIdentityCache({ 0L }), host)
        val run = VoipStartRun(7, q, fx) { 0L }
        run.begin(); q.drain(); q.fire()
        run.onAudioChange(); q.drain()
        assertEquals(1, host.started.size)
        assertTrue(SkippedAppCalls.rows(app, System.currentTimeMillis()).isEmpty())
    }

    @Test fun `an episode that ended before the prompt is posted gets no prompt`() {
        val host = Host(ArrayDeque(listOf(devyceCall))).apply { live = false }
        episode(ask = true, host)
        assertEquals(0, prompts())
    }
}
