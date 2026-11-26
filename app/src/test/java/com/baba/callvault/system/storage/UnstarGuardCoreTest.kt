package com.baba.callvault.system.storage

import com.baba.callvault.data.AppPreferences
import com.baba.callvault.data.StorageTarget
import com.baba.callvault.data.recordings.db.RecordingEntry
import com.baba.callvault.system.storage.UnstarRisk.Verdict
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
    private val name = "20260804_101010.123+0300_in_5551234.ogg"
    private val template = AppPreferences.DefaultsValue.FILE_NAME_TEMPLATE

    private class FakeEnv(
        var rules: () -> UnstarRisk.Rules,
        var catalogue: List<RecordingEntry>? = emptyList(),
        var untracked: UnstarGuard.UntrackedNames = UnstarGuard.UntrackedNames(emptySet(), emptySet(), true),
        val now: Long,
    ) : UnstarGuard.Env {
        val added = mutableListOf<String>()
        val removed = mutableListOf<String>()
        val events = mutableListOf<String>()
        var starred: Set<String> = emptySet()
        override suspend fun rules() = rules.invoke()
        override suspend fun catalogue() = catalogue
        override suspend fun starred() = starred
        override suspend fun untracked() = untracked
        override fun now() = now
        override fun cleanupHour() = 3
        override fun cleanupMinute() = 0
        override suspend fun addStar(displayName: String) { added += displayName }
        override suspend fun removeStar(displayName: String) { removed += displayName }
        override fun record(line: String) { events += line }
        override fun debug(message: String) {}
    }

    private fun rules(local: Int = 30, drive: Int = 0, cap: Long = 0L, target: StorageTarget = StorageTarget.LOCAL) =
        UnstarRisk.Rules(local, drive, cap, target, template, emptySet())

    private fun row(modifiedDaysAgo: Int = 90, local: Boolean = true, drive: Boolean = false, size: Long = 100L, n: String = name) =
        RecordingEntry(n, if (local) "content://d/$n" else null, if (drive) "content://r/$n" else null,
            if (local) size else null, if (drive) 100L else null, now - modifiedDaysAgo * day)

    private fun subject(onDevice: Boolean = true, onDrive: Boolean = false, n: String = name) =
        UnstarGuard.Subject(n, "Dana, 4 Aug", now - 90 * day, now - 90 * day, onDevice, onDrive)

    private fun core(env: FakeEnv) = UnstarGuard.Core(env)

    private fun assertNoPrivateData(env: FakeEnv) {
        env.events.forEach { line ->
            assertFalse("always-on line leaks the name: $line", line.contains(name) || line.contains("Dana") || line.contains("5551234"))
        }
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
        val env = FakeEnv({ rules() }, catalogue = listOf(row(modifiedDaysAgo = 3)), now = now)
        assertNull(core(env).toggle(subject(), true))
        assertEquals(listOf(name), env.removed)
    }

    @Test fun `a recording the clean-up would delete asks and changes nothing`() = runBlocking {
        val env = FakeEnv({ rules() }, catalogue = listOf(row()), now = now)
        val ask = core(env).toggle(subject(), true)
        assertNotNull(ask)
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY, ask!!.verdict)
        assertEquals("Dana, 4 Aug", ask.label)
        assertEquals(3, ask.hour)
        assertTrue(env.removed.isEmpty())
        assertEquals(listOf("unstar: asked (verdict=WOULD_DELETE_LAST_COPY)"), env.events)
        assertNoPrivateData(env)
    }

    @Test fun `an exception while reading asks as unknown and logs only the class`() = runBlocking {
        val env = FakeEnv({ throw IllegalStateException("secret 5551234 Dana") }, now = now)
        val ask = core(env).toggle(subject(), true)
        assertEquals(Verdict.UNKNOWN, ask!!.verdict)
        assertTrue(env.removed.isEmpty())
        assertTrue(env.events.any { it.contains("IllegalStateException") })
        assertTrue(env.events.none { it.contains("secret") })
        assertNoPrivateData(env)
    }

    @Test fun `an unreadable catalogue asks as unknown`() = runBlocking {
        val env = FakeEnv({ rules() }, catalogue = null, now = now)
        assertEquals(Verdict.UNKNOWN, core(env).toggle(subject(), true)!!.verdict)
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
        val env = FakeEnv({ rules() }, catalogue = listOf(row()), now = now)
        val c = core(env)
        val ask = c.toggle(subject(), true)!!
        c.keepStarred(ask)
        c.confirmUnstar(ask)
        assertEquals(listOf(name), env.removed)
        assertTrue(env.events.contains("unstar: kept starred (verdict=WOULD_DELETE_LAST_COPY)"))
        assertTrue(env.events.contains("unstar: unstarred despite warning (verdict=WOULD_DELETE_LAST_COPY)"))
        assertNoPrivateData(env)
    }

    @Test fun `a Drive-only row with the file also in the device folder is a device-copy removal`() = runBlocking {
        val env = FakeEnv({ rules() }, catalogue = listOf(row(local = false, drive = true)),
            untracked = UnstarGuard.UntrackedNames(device = setOf(name), drive = emptySet(), complete = true), now = now)
        assertEquals(Verdict.WOULD_REMOVE_DEVICE_COPY, core(env).toggle(subject(), true)!!.verdict)
    }

    @Test fun `a device-only row with the file also in the Drive folder is a Drive-copy removal`() = runBlocking {
        val env = FakeEnv({ rules(local = 0, drive = 30) }, catalogue = listOf(row(local = true, drive = false)),
            untracked = UnstarGuard.UntrackedNames(device = emptySet(), drive = setOf(name), complete = true), now = now)
        assertEquals(Verdict.WOULD_REMOVE_DRIVE_COPY, core(env).toggle(subject(), true)!!.verdict)
    }

    @Test fun `a folder that cannot be listed asks as unknown when a copy could hide there`() = runBlocking {
        val env = FakeEnv({ rules(local = 30) }, catalogue = listOf(row(modifiedDaysAgo = 3, local = true, drive = false)),
            untracked = UnstarGuard.UntrackedNames(emptySet(), emptySet(), complete = false), now = now)
        assertEquals(Verdict.UNKNOWN, core(env).toggle(subject(), true)!!.verdict)
    }

    @Test fun `a row holding both copies needs no folder listing`() = runBlocking {
        val env = FakeEnv({ rules(local = 30) }, catalogue = listOf(row(modifiedDaysAgo = 3, local = true, drive = true)),
            untracked = UnstarGuard.UntrackedNames(emptySet(), emptySet(), complete = false), now = now)
        assertNull(core(env).toggle(subject(), true))
        assertEquals(listOf(name), env.removed)
    }

    @Test fun `an unreadable folder together with a cap pick is still the delete`() = runBlocking {
        val other = "20260805_101010.123+0300_in_5559999.ogg"
        val env = FakeEnv({ rules(local = 0, cap = 700L) },
            catalogue = listOf(row(modifiedDaysAgo = 2, size = 600L), row(modifiedDaysAgo = 1, size = 600L, n = other)),
            untracked = UnstarGuard.UntrackedNames(emptySet(), emptySet(), complete = false), now = now)
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY, core(env).toggle(subject(), true)!!.verdict)
    }

    @Test fun `a recording with no catalogue row is judged as an untracked file`() = runBlocking {
        val env = FakeEnv({ rules() }, catalogue = emptyList(), now = now)
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY, core(env).toggle(subject(onDevice = true), true)!!.verdict)
    }

    @Test fun `a second tap while the first check runs does nothing`() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val env = FakeEnv({ rules(0, 0, 0L) }, now = now)
        val slow = object : UnstarGuard.Env by env {
            override suspend fun rules(): UnstarRisk.Rules { gate.await(); return env.rules.invoke() }
        }
        val c = UnstarGuard.Core(slow)
        val first = async { c.toggle(subject(), true) }
        // Let the first reach the gate.
        kotlinx.coroutines.yield()
        assertNull(c.toggle(subject(), true))
        assertTrue(env.removed.isEmpty())
        gate.complete(Unit)
        assertNull(first.await())
        assertEquals(listOf(name), env.removed)
    }
}
