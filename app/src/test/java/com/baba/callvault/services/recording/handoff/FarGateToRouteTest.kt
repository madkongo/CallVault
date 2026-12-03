/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */
package com.baba.callvault.services.recording.handoff

import io.mockk.mockk
import java.util.concurrent.CopyOnWriteArrayList
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.RobolectricTestRunner
import org.junit.runner.RunWith
import org.robolectric.annotation.Config

/** G02-D3 round 4 (BabApps #393): the far-only gate verdict of the takeover's real ports reaches the route's hook, and the first check's verdict says it is the first. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class FarGateToRouteTest {
    private fun hooks(told: MutableList<Pair<GateVerdict, Boolean>>) = TakeoverHooks(
        recorder = { RecorderRead.OK }, resilientAvailable = { true }, callRead = { CallRead.UP }, shizukuHost = { false }, appCallRecording = { false },
        ask = { _, _, _, _, _, _ -> null }, stopRecorder = {}, source = "voice-call", token = 5L, countState = { CountState.COUNT },
        shapeReference = { ShapeReference.NONE }, resumed = { _, _ -> }, recorderTrace = { null }, line = {}, onGate = { v, far -> told += v to far },
    )

    private fun ports(h: TakeoverHooks) = HandoffTakeoverPorts(
        h, recordingWriteFd = -1, targetChannels = 2, targetRate = 16_000, encoder = { null }, reference = ShapeReference.NONE, audioEndNs = { 0L }, register = {}, tail = {},
    )

    @Test fun `a far-only gate verdict reaches the route's hook marked far-only, the first check's does not`() {
        val told = CopyOnWriteArrayList<Pair<GateVerdict, Boolean>>()
        val p = ports(hooks(told))
        p.gateVerdict(GateVerdict.Pass(true), CaptureShape.SEPARATED, 0, 1_000)
        p.farGateVerdict(GateVerdict.Fail(GateFail.SIDES_ZERO, 1), 20_000)
        assertEquals(2, told.size)
        assertEquals(false, told[0].second)
        assertTrue(told[0].first is GateVerdict.Pass)
        assertEquals(true, told[1].second)
        assertTrue(told[1].first is GateVerdict.Fail)
    }

    @Test fun `a route hook that throws never reaches the relay thread`() {
        val h = TakeoverHooks(
            recorder = { RecorderRead.OK }, resilientAvailable = { true }, callRead = { CallRead.UP }, shizukuHost = { false }, appCallRecording = { false },
            ask = { _, _, _, _, _, _ -> null }, stopRecorder = {}, source = "voice-call", token = 5L, countState = { CountState.COUNT },
            shapeReference = { ShapeReference.NONE }, resumed = { _, _ -> }, recorderTrace = { null }, line = {}, onGate = { _, _ -> throw IllegalStateException("x") },
        )
        val p = ports(h)
        p.farGateVerdict(GateVerdict.Fail(GateFail.SIDES_ZERO, 1), 1)
        p.gateVerdict(GateVerdict.Pass(false), CaptureShape.MIXED, 0, 1)
    }
}
