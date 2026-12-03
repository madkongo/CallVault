package com.baba.callvault.services.recording.handoff

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G02-D2 round 3, HIGH: a restore may be a ROUTE change (built-in, Bluetooth, wired). The ports re-derive the gate's reference for the NEW route from
 * the phone's stored shape (route plus build fingerprint), else none, and say so in the always-on log; the same route keeps part 1's reference.
 */
class TakeoverRerouteTest {
    private class Rig(startRoute: RouteClass?, var route: RouteClass?, part1Route: RouteClass? = startRoute, val stored: (RouteClass?) -> ShapeReference = { ShapeReference.NONE }) {
        val lines = ArrayList<String>()
        var routeReads = startRoute
        private val hooks = TakeoverHooks(
            resilientAvailable = { true }, recorder = { RecorderRead.OK }, callRead = { CallRead.UP }, shizukuHost = { false }, appCallRecording = { false },
            ask = { _, _, _, _, _, _ -> null }, stopRecorder = {}, source = "voice_call", token = 1L, countState = { CountState.COUNT },
            shapeReference = { ShapeReference.NONE }, routeNow = { routeReads.also { routeReads = route } }, referenceForRoute = stored,
            resumed = { _, _ -> }, recorderTrace = { null }, line = { lines += it.render() },
        )
        val ports = HandoffTakeoverPorts(hooks, -1, 1, 48_000, { null }, ShapeReference.NONE, { 0L }, {}, {}, part1Route = part1Route, runAsync = { it.run() })
    }

    @Test
    fun `the same route keeps the reference, so a shape change on it still counts`() {
        val r = Rig(RouteClass.BUILTIN, RouteClass.BUILTIN)
        assertNull(r.ports.referenceAfterRoute())
        assertTrue(r.lines.isEmpty())
    }

    @Test
    fun `a route change takes the stored shape for the NEW route, and says where it came from`() {
        val r = Rig(RouteClass.BUILTIN, RouteClass.BLUETOOTH, stored = { route -> if (route == RouteClass.BLUETOOTH) ShapeReference(CaptureShape.MIXED, ShapeSource.STORED) else ShapeReference.NONE })
        assertEquals(CaptureShape.MIXED, r.ports.referenceAfterRoute())
        assertEquals(1, r.lines.size)
        assertTrue(r.lines[0], r.lines[0].contains("MIXED") && r.lines[0].contains("STORED"))
        assertNull("the new route is now the one last looked at", r.ports.referenceAfterRoute())
    }

    @Test
    fun `a route change with nothing stored for the new route is judged by the whole-call rule alone`() {
        val r = Rig(RouteClass.BUILTIN, RouteClass.WIRED)
        assertEquals(CaptureShape.UNKNOWN, r.ports.referenceAfterRoute())
        assertTrue(r.lines[0], r.lines[0].contains("NONE"))
    }

    @Test
    fun `a route that cannot be read is not unchanged - it is judged leniently, never by part 1's shape`() {
        val r = Rig(RouteClass.BUILTIN, null)
        assertEquals(CaptureShape.UNKNOWN, r.ports.referenceAfterRoute())
    }

    @Test
    fun `a hook that throws is the lenient answer, never an exception into the relay thread`() {
        val hooks = TakeoverHooks(
            resilientAvailable = { true }, recorder = { RecorderRead.OK }, callRead = { CallRead.UP }, shizukuHost = { false }, appCallRecording = { false },
            ask = { _, _, _, _, _, _ -> null }, stopRecorder = {}, source = "voice_call", token = 1L, countState = { CountState.COUNT },
            shapeReference = { ShapeReference.NONE }, routeNow = { error("audio service down") }, referenceForRoute = { error("prefs down") },
            resumed = { _, _ -> }, recorderTrace = { null }, line = {},
        )
        val ports = HandoffTakeoverPorts(hooks, -1, 1, 48_000, { null }, ShapeReference.NONE, { 0L }, {}, {}, runAsync = { it.run() })
        assertEquals(CaptureShape.UNKNOWN, ports.referenceAfterRoute())
    }

    @Test
    fun `r4 M - the baseline is PART 1's route, so a switch that already happened when the takeover opened (Bluetooth, #104's own trigger) takes the new route's reference`() {
        val r = Rig(startRoute = RouteClass.BLUETOOTH, route = RouteClass.BLUETOOTH, part1Route = RouteClass.BUILTIN, stored = { route ->
            if (route == RouteClass.BLUETOOTH) ShapeReference(CaptureShape.MIXED, ShapeSource.STORED) else ShapeReference.NONE
        })
        assertEquals(CaptureShape.MIXED, r.ports.referenceAfterRoute())
        assertNull("judged once; the baseline moved to the route now", r.ports.referenceAfterRoute())
    }

    @Test
    fun `r4 M - part 1's route unknown falls back to the route at the takeover's start, as before`() {
        val r = Rig(startRoute = RouteClass.BUILTIN, route = RouteClass.BUILTIN, part1Route = null)
        assertNull(r.ports.referenceAfterRoute())
    }

    @Test(timeout = 10_000)
    fun `r4 Kotlin LOW - the relay thread never waits for the route lookup, a stalled audio service cannot hold the pipe reads`() {
        val release = java.util.concurrent.CountDownLatch(1)
        val reads = java.util.concurrent.atomic.AtomicInteger()
        val hooks = TakeoverHooks(
            resilientAvailable = { true }, recorder = { RecorderRead.OK }, callRead = { CallRead.UP }, shizukuHost = { false }, appCallRecording = { false },
            ask = { _, _, _, _, _, _ -> null }, stopRecorder = {}, source = "voice_call", token = 1L, countState = { CountState.COUNT },
            shapeReference = { ShapeReference.NONE },
            routeNow = { if (reads.getAndIncrement() == 0) RouteClass.BUILTIN else { release.await(); RouteClass.BLUETOOTH } },
            referenceForRoute = { ShapeReference.NONE }, resumed = { _, _ -> }, recorderTrace = { null }, line = {},
        )
        val ports = HandoffTakeoverPorts(hooks, -1, 1, 48_000, { null }, ShapeReference.NONE, { 0L }, {}, {}, part1Route = RouteClass.BUILTIN)
        try {
            assertNull("the cached route (unchanged) answers at once while the refresh is stalled", ports.referenceAfterRoute())
            assertNull(ports.referenceAfterRoute())
            assertTrue("one refresh in flight, never a pile", reads.get() <= 2)
        } finally { release.countDown() }
    }
}
