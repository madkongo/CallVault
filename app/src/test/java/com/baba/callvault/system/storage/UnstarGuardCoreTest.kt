package com.baba.callvault.system.storage

import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.data.recordings.db.RecordingOrigin
import com.baba.callvault.system.storage.UnstarRisk.Kind
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/** BabApps #426: the unstar decision, on the JVM, behind a small environment interface. */
class UnstarGuardCoreTest {

    private val day = 24L * 60L * 60L * 1000L
    private val now = 1_754_300_000_000L
    private val name = NAME
    private val template = AppPreferences.DefaultsValue.FILE_NAME_TEMPLATE

    private class FakeEnv(var rules: () -> UnstarRisk.Rules, var catalogue: List<RecordingEntry>? = listOf(RecordingEntry(NAME, "content://dev/x", null, 100L, null, 0L, origin = RecordingOrigin.RECORDED)), val now: Long) : UnstarGuard.Env {
        val added = mutableListOf<String>()
        val removed = mutableListOf<String>()
        val events = mutableListOf<String>()
        var removeFails = false
        override suspend fun rules() = rules.invoke()
        override suspend fun catalogue() = catalogue
        override suspend fun starred(): Set<String> = emptySet()
        override fun now() = now
        override fun cleanupHour() = 3
        override fun cleanupMinute() = 0
        override suspend fun addStar(displayName: String) { added += displayName }
        override suspend fun removeStar(displayName: String) {
            if (removeFails) throw IllegalStateException("secret 5551234 Dana")
            removed += displayName
            events += "REMOVED"
        }
        override fun record(line: SafeLine) { events += line.render() }
        override fun debug(message: String) {}
    }

    private fun rules(local: Int = 30, drive: Int = 0, cap: Long = 0L, target: StorageTarget = StorageTarget.LOCAL) =
        UnstarRisk.Rules(local, drive, cap, target, template, emptySet())

    private fun subject(ageDays: Int = 90, started: Boolean = true) =
        UnstarGuard.Subject(name, "Dana, 4 Aug", if (started) now - ageDays * day else null, now - ageDays * day)

    private fun core(env: FakeEnv) = UnstarGuard.Core(env)

    private fun assertNoPrivateData(env: FakeEnv) = env.events.forEach { line ->
        assertFalse("always-on line leaks: $line", line.contains(name) || line.contains("Dana") || line.contains("5551234") || line.contains("secret"))
    }

    @Test fun `starring never asks`() = runBlocking {
        val env = FakeEnv({ rules() }, now = now)
        assertNull(core(env).toggle(subject(), currentlyStarred = false))
        assertEquals(listOf(name), env.added)
        assertTrue(env.removed.isEmpty())
    }

    @Test fun `settings off unstars at once without asking`() = runBlocking {
        val env = FakeEnv({ rules(0, 0, 0L) }, now = now)
        assertNull(core(env).toggle(subject(), true))
        assertEquals(listOf(name), env.removed)
        assertTrue(env.events.none { it.contains("asked") })
    }

    @Test fun `a recording inside every period unstars at once`() = runBlocking {
        val env = FakeEnv({ rules() }, now = now)
        assertNull(core(env).toggle(subject(ageDays = 3), true))
        assertEquals(listOf(name), env.removed)
    }

    @Test fun `the ask carries the scheduler's own next clean-up instant (O1, BabApps #441)`() = runBlocking {
        val env = FakeEnv({ rules() }, now = now)
        val ask = core(env).toggle(subject(), true)!!
        assertEquals(RetentionScheduler.nextRunMillis(now, 3, 0), ask.nextSweepAtMillis)
    }

    @Test fun `a recording the clean-up can delete asks and changes nothing`() = runBlocking {
        val env = FakeEnv({ rules() }, now = now)
        val ask = core(env).toggle(subject(), true)
        assertNotNull(ask)
        assertEquals(Kind.ASK, ask!!.verdict.kind)
        assertEquals(30, ask.verdict.devicePeriodDays)
        assertEquals("Dana, 4 Aug", ask.label)
        assertEquals(3, ask.hour)
        assertTrue(env.removed.isEmpty())
        assertEquals(listOf("unstar: asked (verdict=ASK)"), env.events)
        assertNoPrivateData(env)
    }

    @Test fun `a recording with no catalogue row asks by name, because a row made later could be swept (BabApps #157)`() = runBlocking {
        val env = FakeEnv({ rules() }, catalogue = emptyList(), now = now)
        assertEquals(Kind.ASK, core(env).toggle(subject(), true)!!.verdict.kind)
        assertTrue(env.removed.isEmpty())
    }

    @Test fun `a found recording with a CallVault name asks, because the drain may upgrade it before the clean-up (BabApps #157, L1)`() = runBlocking {
        val found = RecordingEntry(name, "content://dev/x", null, 100L, null, 1L, origin = RecordingOrigin.FOUND)
        val env = FakeEnv({ rules() }, catalogue = listOf(found), now = now)
        assertEquals(Kind.ASK, core(env).toggle(subject(), true)!!.verdict.kind)
        assertTrue(env.removed.isEmpty())
    }

    @Test fun `an exception while reading asks as unknown and logs only the class`() = runBlocking {
        val env = FakeEnv({ throw IllegalStateException("secret 5551234 Dana") }, now = now)
        val ask = core(env).toggle(subject(), true)
        assertEquals(Kind.UNKNOWN, ask!!.verdict.kind)
        assertTrue(env.removed.isEmpty())
        assertTrue(env.events.any { it.contains("IllegalStateException") })
        assertNoPrivateData(env)
    }

    @Test fun `an unreadable catalogue with the cap on asks as unknown`() = runBlocking {
        val env = FakeEnv({ rules(local = 0, cap = 100L) }, catalogue = null, now = now)
        assertEquals(Kind.UNKNOWN, core(env).toggle(subject(ageDays = 1), true)!!.verdict.kind)
        assertTrue(env.removed.isEmpty())
    }

    @Test fun `cancellation propagates and nothing is removed`() {
        val env = FakeEnv({ throw CancellationException("cancelled") }, now = now)
        try {
            runBlocking { core(env).toggle(subject(), true) }
            fail("expected cancellation")
        } catch (_: CancellationException) {
        }
        assertTrue(env.removed.isEmpty())
        assertTrue(env.events.isEmpty())
    }

    @Test fun `keeping and confirming are both logged without the name`() = runBlocking {
        val env = FakeEnv({ rules() }, now = now)
        val c = core(env)
        val ask = c.toggle(subject(), true)!!
        c.keepStarred(ask)
        c.confirmUnstar(ask)
        assertEquals(listOf(name), env.removed)
        assertTrue(env.events.contains("unstar: kept starred (verdict=ASK)"))
        assertTrue(env.events.contains("unstar: unstarred despite warning (verdict=ASK)"))
        assertNoPrivateData(env)
    }

    @Test fun `the unstarred line comes after the removal`() = runBlocking {
        val env = FakeEnv({ rules() }, now = now)
        val c = core(env)
        c.confirmUnstar(c.toggle(subject(), true)!!)
        assertTrue(env.events.indexOf("REMOVED") in 0 until env.events.indexOf("unstar: unstarred despite warning (verdict=ASK)"))
    }

    @Test fun `a failed removal is logged as failed, not as unstarred, and does not throw`() = runBlocking {
        val env = FakeEnv({ rules() }, now = now)
        val c = core(env)
        val ask = c.toggle(subject(), true)!!
        env.removeFails = true
        c.confirmUnstar(ask)
        assertTrue(env.events.contains("unstar: failed (IllegalStateException)"))
        assertTrue(env.events.none { it.contains("unstarred despite warning") })
        assertNoPrivateData(env)
    }

    @Test fun `a failed removal on the safe path is logged and does not throw`() = runBlocking {
        val env = FakeEnv({ rules(0, 0, 0L) }, now = now)
        env.removeFails = true
        assertNull(core(env).toggle(subject(), true))
        assertTrue(env.events.contains("unstar: failed (IllegalStateException)"))
    }

    @Test fun `a second tap while the first check runs does nothing`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val env = FakeEnv({ rules(0, 0, 0L) }, now = now)
        val slow = object : UnstarGuard.Env by env {
            override suspend fun rules(): UnstarRisk.Rules { gate.await(); return env.rules.invoke() }
        }
        val c = UnstarGuard.Core(slow)
        val first = async { c.toggle(subject(), true) }
        kotlinx.coroutines.yield()
        assertNull(c.toggle(subject(), true))
        assertTrue(env.removed.isEmpty())
        gate.complete(Unit)
        assertNull(first.await())
        assertEquals(listOf(name), env.removed)
    }
}

private const val NAME = "20260804_101010.123+0300_in_5551234.ogg"
