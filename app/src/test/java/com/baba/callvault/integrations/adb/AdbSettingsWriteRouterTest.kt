/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.integrations.adb

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** BabApps #407: one write path, the live recorder first, the app's own write last, and the refusal learnt once. */
class AdbSettingsWriteRouterTest {

    private class FakeLatch(var current: AppWriteState) : AppWriteLatch {
        var blockedCause: String? = null
        var worksMarked = 0
        override fun state() = current
        override fun markWorks() { worksMarked++; current = AppWriteState.WORKS }
        override fun markBlocked(cause: String): Boolean { val first = blockedCause == null; blockedCause = cause; current = AppWriteState.BLOCKED; return first }
    }

    private class FakeRoutes(
        var recorder: RecorderWriteAnswer = RecorderWriteAnswer.UNAVAILABLE,
        var appShell: Boolean = false,
        var appPut: () -> Unit = {},
        var current: Int? = null,
    ) : SettingWriteRoutes {
        val calls = mutableListOf<String>()
        override fun trustedCurrentValue(key: String): Int? = current
        override fun viaRecorder(key: String, value: String): RecorderWriteAnswer { calls += "recorder:$key=$value"; return recorder }
        override fun viaAppShell(key: String, value: String): Boolean { calls += "shell:$key=$value"; return appShell }
        override fun viaAppPut(key: String, value: String) { calls += "put:$key=$value"; appPut() }
    }

    private fun write(
        routes: FakeRoutes,
        latch: FakeLatch = FakeLatch(AppWriteState.WORKS),
        plan: WritePlan = WritePlan.SHELL_FIRST,
        call: () -> Boolean = { false },
        key: String = "adb_wifi_enabled",
        value: String = "0",
    ) = AdbSettingsWriteRouter.write(key, value, plan, routes, latch, call)

    private val blocked = { throw SecurityException("Permission denial, must have one of: [android.permission.MANAGE_DEBUGGING]") }

    @Test
    fun `the live recorder is asked first and, when it writes, nothing else is tried`() {
        val routes = FakeRoutes(recorder = RecorderWriteAnswer.OK)
        val r = write(routes)
        assertTrue(r.written)
        assertEquals(WriteRoute.RECORDER, r.route)
        assertEquals(listOf("recorder:adb_wifi_enabled=0"), routes.calls)
    }

    @Test
    fun `without a recorder the app's own shell connection is next, then the app's own write`() {
        val routes = FakeRoutes(appShell = true)
        assertEquals(WriteRoute.APP_SHELL, write(routes).route)
        assertEquals(listOf("recorder:adb_wifi_enabled=0", "shell:adb_wifi_enabled=0"), routes.calls)

        val last = FakeRoutes()
        val r = write(last)
        assertEquals(WriteRoute.APP_PUT, r.route)
        assertEquals(listOf("recorder:adb_wifi_enabled=0", "shell:adb_wifi_enabled=0", "put:adb_wifi_enabled=0"), last.calls)
    }

    @Test
    fun `a write during a call is refused before any route is tried`() {
        val routes = FakeRoutes(recorder = RecorderWriteAnswer.OK)
        val r = write(routes, call = { true })
        assertEquals(WriteOutcome.REFUSED_CALL, r.outcome)
        assertTrue(routes.calls.isEmpty())
    }

    @Test
    fun `a recorder that refuses because a recording runs ends the write, it is not retried by the app`() {
        val routes = FakeRoutes(recorder = RecorderWriteAnswer.REFUSED_CALL, appShell = true)
        val r = write(routes)
        assertEquals(WriteOutcome.REFUSED_CALL, r.outcome)
        assertEquals(listOf("recorder:adb_wifi_enabled=0"), routes.calls)
    }

    @Test
    fun `a recorder that fails or is too old to know the call falls through to the next route`() {
        listOf(RecorderWriteAnswer.FAILED, RecorderWriteAnswer.REFUSED, RecorderWriteAnswer.UNAVAILABLE).forEach { answer ->
            val routes = FakeRoutes(recorder = answer, appShell = true)
            assertEquals("$answer", WriteRoute.APP_SHELL, write(routes).route)
        }
    }

    @Test
    fun `the app's own write that works is remembered`() {
        val latch = FakeLatch(AppWriteState.UNKNOWN)
        write(FakeRoutes(), latch)
        assertEquals(1, latch.worksMarked)
    }

    @Test
    fun `the platform's refusal of the app's own write is remembered and reported as blocked`() {
        val latch = FakeLatch(AppWriteState.UNKNOWN)
        val r = write(FakeRoutes(appPut = blocked), latch)
        assertEquals(WriteOutcome.BLOCKED, r.outcome)
        assertEquals(AppWriteState.BLOCKED, latch.current)
        assertTrue(latch.blockedCause!!.contains("MANAGE_DEBUGGING"))
    }

    @Test
    fun `other failures of the app's own write are not taken for the block`() {
        val latch = FakeLatch(AppWriteState.UNKNOWN)
        val r = write(FakeRoutes(appPut = { error("disk") }), latch)
        assertEquals(WriteOutcome.FAILED, r.outcome)
        assertNull(latch.blockedCause)
        assertEquals(AppWriteState.UNKNOWN, latch.current)
    }

    @Test
    fun `a missing WRITE_SECURE_SETTINGS grant is not the debugging block and is not remembered as one`() {
        val latch = FakeLatch(AppWriteState.UNKNOWN)
        val r = write(
            FakeRoutes(appPut = { throw SecurityException("Permission denial: writing to settings requires: android.permission.WRITE_SECURE_SETTINGS") }),
            latch,
        )
        assertEquals(WriteOutcome.FAILED, r.outcome)
        assertNull(latch.blockedCause)
    }

    @Test
    fun `on a build known to refuse, the app's own write is not even tried`() {
        val routes = FakeRoutes()
        val r = write(routes, FakeLatch(AppWriteState.BLOCKED))
        assertEquals(WriteOutcome.BLOCKED, r.outcome)
        assertFalse(routes.calls.any { it.startsWith("put:") })
    }

    @Test
    fun `on a build known to refuse, the recorder still writes`() {
        val routes = FakeRoutes(recorder = RecorderWriteAnswer.OK)
        assertTrue(write(routes, FakeLatch(AppWriteState.BLOCKED)).written)
    }

    @Test
    fun `learning plan on an unknown Android 17 build tries the app's own write FIRST and a refusal changes nothing`() {
        val routes = FakeRoutes(recorder = RecorderWriteAnswer.OK, appPut = blocked)
        val latch = FakeLatch(AppWriteState.UNKNOWN)
        val r = write(routes, latch, plan = WritePlan.APP_FIRST_TO_LEARN)
        assertEquals(WriteOutcome.BLOCKED, r.outcome)
        assertEquals(listOf("put:adb_wifi_enabled=0"), routes.calls) // the recorder never switched anything off
        assertEquals(AppWriteState.BLOCKED, latch.current)
    }

    @Test
    fun `learning plan whose own write works finishes there`() {
        val routes = FakeRoutes(recorder = RecorderWriteAnswer.OK)
        val r = write(routes, FakeLatch(AppWriteState.UNKNOWN), plan = WritePlan.APP_FIRST_TO_LEARN)
        assertEquals(WriteRoute.APP_PUT, r.route)
        assertEquals(listOf("put:adb_wifi_enabled=0"), routes.calls)
    }

    @Test
    fun `learning plan is plain recorder-first once the build is known`() {
        val known = FakeRoutes(recorder = RecorderWriteAnswer.OK)
        write(known, FakeLatch(AppWriteState.WORKS), plan = WritePlan.APP_FIRST_TO_LEARN)
        assertEquals(listOf("recorder:adb_wifi_enabled=0"), known.calls)
    }

    @Test
    fun `an app write of the pairing limit that works does not teach that Wireless debugging can be written`() {
        val latch = FakeLatch(AppWriteState.UNKNOWN)
        write(FakeRoutes(), latch, key = "adb_allowed_connection_time", value = "0")
        assertEquals(0, latch.worksMarked)
        write(FakeRoutes(), latch, key = "allow_charging_adb", value = "1")
        assertEquals(0, latch.worksMarked)
        write(FakeRoutes(), latch, key = "adb_enabled", value = "1")
        assertEquals(1, latch.worksMarked)
    }

    @Test
    fun `a call that starts between two routes stops the write before the next route`() {
        var asked = 0
        val routes = FakeRoutes(recorder = RecorderWriteAnswer.FAILED, appShell = true)
        val r = write(routes, call = { ++asked > 1 })
        assertEquals(WriteOutcome.REFUSED_CALL, r.outcome)
        assertEquals(listOf("recorder:adb_wifi_enabled=0"), routes.calls)
    }

    @Test
    fun `a call that starts before the app's own write stops it`() {
        var asked = 0
        val routes = FakeRoutes(recorder = RecorderWriteAnswer.UNAVAILABLE, appShell = false)
        val r = write(routes, call = { ++asked > 2 })
        assertEquals(WriteOutcome.REFUSED_CALL, r.outcome)
        assertTrue(routes.calls.none { it.startsWith("put:") })
    }

    @Test
    fun `app-only plan never asks a shell, because a cycle's shell would die with adbd`() {
        val routes = FakeRoutes(recorder = RecorderWriteAnswer.OK, appShell = true)
        val r = write(routes, FakeLatch(AppWriteState.WORKS), plan = WritePlan.APP_ONLY)
        assertEquals(listOf("put:adb_wifi_enabled=0"), routes.calls)
        assertEquals(WriteRoute.APP_PUT, r.route)

        val none = FakeRoutes(recorder = RecorderWriteAnswer.OK, appShell = true)
        val b = write(none, FakeLatch(AppWriteState.BLOCKED), plan = WritePlan.APP_ONLY)
        assertEquals(WriteOutcome.BLOCKED, b.outcome)
        assertTrue(none.calls.isEmpty())
    }

    @Test
    fun `the answer names every route tried`() {
        val r = write(FakeRoutes(appPut = blocked), FakeLatch(AppWriteState.UNKNOWN))
        assertTrue(r.trail, r.trail.contains("recorder") && r.trail.contains("app shell") && r.trail.contains("app write"))
    }

    @Test
    fun `answers from the recorder are read by name`() {
        assertEquals(RecorderWriteAnswer.OK, RecorderWriteAnswer.parse("ok"))
        assertEquals(RecorderWriteAnswer.REFUSED_CALL, RecorderWriteAnswer.parse("refused: call in progress (a recording is running)"))
        assertEquals(RecorderWriteAnswer.REFUSED, RecorderWriteAnswer.parse("refused: key not allowed"))
        assertEquals(RecorderWriteAnswer.FAILED, RecorderWriteAnswer.parse("failed: exit 1: x"))
        assertEquals(RecorderWriteAnswer.UNAVAILABLE, RecorderWriteAnswer.parse(null))
        assertEquals(RecorderWriteAnswer.UNAVAILABLE, RecorderWriteAnswer.parse("what"))
    }

    // ---- RESTORE_OWN_OFF: putting back our own off is not vetoed by a call, and is nothing else ----

    private fun restore(routes: FakeRoutes, latch: FakeLatch = FakeLatch(AppWriteState.WORKS), pending: Boolean = true, call: Boolean = true, inFlight: Boolean = true, key: String = "adb_wifi_enabled", value: String = "1") =
        AdbSettingsWriteRouter.write(key, value, WritePlan.RESTORE_OWN_OFF, routes, latch, { call }, ownOffPending = pending, ownOffInFlight = inFlight)

    @Test
    fun `the restore plan writes the switch on through the app's own write during a call`() {
        val routes = FakeRoutes()
        val r = restore(routes)
        assertTrue(r.written)
        assertEquals(listOf("put:adb_wifi_enabled=1"), routes.calls)
    }

    @Test
    fun `the restore plan never touches the recorder or the shell, and says blocked on a build that refuses the app`() {
        val routes = FakeRoutes(recorder = RecorderWriteAnswer.OK, appShell = true)
        val r = restore(routes, FakeLatch(AppWriteState.BLOCKED))
        assertEquals(WriteOutcome.BLOCKED, r.outcome)
        assertTrue(routes.calls.isEmpty())
    }

    @Test
    fun `the restore plan is refused without a pending marker, for another value, and for another key`() {
        listOf(
            restore(FakeRoutes(), pending = false),
            restore(FakeRoutes(), value = "0"),
            restore(FakeRoutes(), key = "adb_enabled"),
        ).forEach { assertEquals(WriteOutcome.FAILED, it.outcome) }
    }

    @Test
    fun `the restore plan outside the flight waits for a call to end and writes after it`() {
        val during = FakeRoutes()
        assertEquals(WriteOutcome.REFUSED_CALL, restore(during, inFlight = false, call = true).outcome)
        assertTrue(during.calls.isEmpty())
        val after = FakeRoutes()
        assertTrue(restore(after, inFlight = false, call = false).written)
    }

    @Test
    fun `every other plan keeps the call veto`() {
        listOf(WritePlan.SHELL_FIRST, WritePlan.APP_FIRST_TO_LEARN, WritePlan.APP_ONLY).forEach {
            val routes = FakeRoutes(recorder = RecorderWriteAnswer.OK)
            val r = write(routes, plan = it, call = { true }, value = "1")
            assertEquals(WriteOutcome.REFUSED_CALL, r.outcome)
            assertTrue(routes.calls.isEmpty())
        }
    }

    // BabApps #411 (G11): a write of the value a switch already holds restarts adbd on Samsung.

    @Test
    fun `adb_enabled already 1 is not written again by any route`() {
        val routes = FakeRoutes(recorder = RecorderWriteAnswer.OK, current = 1)
        val r = write(routes, key = "adb_enabled", value = "1")
        assertEquals(WriteOutcome.ALREADY_SET, r.outcome)
        assertFalse("not a write we made", r.written)
        assertTrue(r.alreadySet)
        assertTrue(routes.calls.isEmpty())
    }

    @Test
    fun `adb_wifi_enabled already 0 is not written again, also by the app-only and restore plans`() {
        for (plan in listOf(WritePlan.SHELL_FIRST, WritePlan.APP_FIRST_TO_LEARN, WritePlan.APP_ONLY)) {
            val routes = FakeRoutes(current = 0)
            assertEquals(plan.name, WriteOutcome.ALREADY_SET, write(routes, plan = plan, value = "0").outcome)
            assertTrue(plan.name, routes.calls.isEmpty())
        }
        val restore = FakeRoutes(current = 1)
        val r = AdbSettingsWriteRouter.write("adb_wifi_enabled", "1", WritePlan.RESTORE_OWN_OFF, restore, FakeLatch(AppWriteState.WORKS), { false }, ownOffPending = true)
        assertEquals(WriteOutcome.ALREADY_SET, r.outcome)
        assertTrue(restore.calls.isEmpty())
    }

    @Test
    fun `a value that differs, or cannot be read, is written as asked`() {
        val differs = FakeRoutes(recorder = RecorderWriteAnswer.OK, current = 0)
        assertTrue(write(differs, key = "adb_enabled", value = "1").written)
        val unreadable = FakeRoutes(recorder = RecorderWriteAnswer.OK, current = null)
        assertTrue("an unreadable value never suppresses a write the user asked for", write(unreadable, key = "adb_enabled", value = "1").written)
    }

    @Test
    fun `a call still refuses before the value is looked at`() {
        val routes = FakeRoutes(current = 1)
        assertEquals(WriteOutcome.REFUSED_CALL, write(routes, call = { true }, value = "1").outcome)
    }

    @Test
    fun `the recorder's own already answer is not a write`() {
        val routes = FakeRoutes(recorder = RecorderWriteAnswer.ALREADY)
        val r = write(routes, key = "adb_enabled", value = "1")
        assertEquals(WriteOutcome.ALREADY_SET, r.outcome)
        assertEquals(listOf("recorder:adb_enabled=1"), routes.calls)
    }

    @Test
    fun `other keys are never guarded`() {
        val routes = FakeRoutes(recorder = RecorderWriteAnswer.OK, current = 1)
        assertTrue(write(routes, key = "adb_allowed_connection_time", value = "1").written)
    }
}
