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
        val now: Long,
    ) : UnstarGuard.Env {
        val added = mutableListOf<String>()
        val removed = mutableListOf<String>()
        val events = mutableListOf<String>()
        var starred: Set<String> = emptySet()
        override suspend fun rules() = rules.invoke()
        override suspend fun catalogue() = catalogue
        override suspend fun starred() = starred
        val lookups = mutableMapOf<UnstarGuard.Folder, Long?>()
        val lookupCalls = mutableListOf<UnstarGuard.Folder>()
        var lookupFails = false
        var removeFails = false
        val checking = mutableListOf<Boolean>()
        override suspend fun lookup(folder: UnstarGuard.Folder, displayName: String): Long? {
            lookupCalls += folder
            if (lookupFails) throw java.io.IOException("secret 5551234 Dana")
            return lookups[folder]
        }
        override fun now() = now
        override fun cleanupHour() = 3
        override fun cleanupMinute() = 0
        override suspend fun addStar(displayName: String) { added += displayName }
        override suspend fun removeStar(displayName: String) {
            if (removeFails) throw IllegalStateException("secret 5551234 Dana")
            removed += displayName
            events += "REMOVED"
        }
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

    private fun core(env: FakeEnv) = UnstarGuard.Core(env, onChecking = { env.checking += it })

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

    private val old = now - 90 * day

    @Test fun `a Drive-only row with the file also in the device folder is a device-copy removal`() = runBlocking {
        val env = FakeEnv({ rules() }, catalogue = listOf(row(local = false, drive = true)), now = now)
        env.lookups[UnstarGuard.Folder.DEVICE] = old
        assertEquals(Verdict.WOULD_REMOVE_DEVICE_COPY, core(env).toggle(subject(), true)!!.verdict)
    }

    @Test fun `a device-only row with the file also in the Drive folder is a Drive-copy removal`() = runBlocking {
        val env = FakeEnv({ rules(local = 0, drive = 30) }, catalogue = listOf(row(local = true, drive = false)), now = now)
        env.lookups[UnstarGuard.Folder.DRIVE] = old
        assertEquals(Verdict.WOULD_REMOVE_DRIVE_COPY, core(env).toggle(subject(), true)!!.verdict)
    }

    @Test fun `the other folder copy is judged by its own date, not the row's`() = runBlocking {
        val env = FakeEnv({ rules() }, catalogue = listOf(row(modifiedDaysAgo = 3, local = false, drive = true)), now = now)
        env.lookups[UnstarGuard.Folder.DEVICE] = old
        assertEquals(Verdict.WOULD_REMOVE_DEVICE_COPY, core(env).toggle(subject(), true)!!.verdict)
        val env2 = FakeEnv({ rules() }, catalogue = listOf(row(modifiedDaysAgo = 90, local = false, drive = true)), now = now)
        env2.lookups[UnstarGuard.Folder.DEVICE] = now - day
        assertNull(core(env2).toggle(subject(), true))
    }

    @Test fun `a folder that cannot be read asks as unknown and logs only the class`() = runBlocking {
        val env = FakeEnv({ rules(local = 30) }, catalogue = listOf(row(modifiedDaysAgo = 3, local = false, drive = true)), now = now)
        env.lookupFails = true
        assertEquals(Verdict.UNKNOWN, core(env).toggle(subject(), true)!!.verdict)
        assertTrue(env.events.any { it.contains("IOException") })
        assertNoPrivateData(env)
        assertTrue(env.events.none { it.contains("secret") })
    }

    @Test fun `an unreadable folder together with a cap pick is still the delete`() = runBlocking {
        val other = "20260805_101010.123+0300_in_5559999.ogg"
        val env = FakeEnv({ rules(local = 0, drive = 30, cap = 700L) },
            catalogue = listOf(row(modifiedDaysAgo = 2, size = 600L), row(modifiedDaysAgo = 1, size = 600L, n = other)), now = now)
        env.lookupFails = true
        assertEquals(Verdict.WOULD_DELETE_LAST_COPY, core(env).toggle(subject(), true)!!.verdict)
    }

    @Test fun `only a folder that can matter is looked at`() = runBlocking {
        // Device-only mode, both periods on, a row with a device copy only: just the Drive folder can hide a copy.
        val env = FakeEnv({ rules(local = 30, drive = 30) }, catalogue = listOf(row(modifiedDaysAgo = 3, local = true, drive = false)), now = now)
        core(env).toggle(subject(), true)
        assertEquals(listOf(UnstarGuard.Folder.DRIVE), env.lookupCalls)
    }

    @Test fun `Both mode never looks in the device folder, and a zero period skips its folder`() = runBlocking {
        val env = FakeEnv({ rules(local = 30, drive = 0, target = StorageTarget.BOTH) },
            catalogue = listOf(row(modifiedDaysAgo = 3, local = false, drive = true)), now = now)
        core(env).toggle(subject(), true)
        assertTrue(env.lookupCalls.isEmpty())
    }

    @Test fun `a row holding both copies needs no folder lookup`() = runBlocking {
        val env = FakeEnv({ rules(local = 30, drive = 30) }, catalogue = listOf(row(modifiedDaysAgo = 3, local = true, drive = true)), now = now)
        assertNull(core(env).toggle(subject(), true))
        assertTrue(env.lookupCalls.isEmpty())
        assertEquals(listOf(name), env.removed)
    }

    @Test fun `a name the sweep never touches needs no folder lookup`() = runBlocking {
        val imp = "20260804_101010.123+0300_import_Standup.m4a"
        val env = FakeEnv({ rules(local = 30, drive = 30) }, catalogue = listOf(row(local = true, drive = false, n = imp)), now = now)
        core(env).toggle(subject(n = imp), true)
        assertTrue(env.lookupCalls.isEmpty())
    }

    @Test fun `Both mode with Drive disconnected is never told permanently delete`() = runBlocking {
        val env = FakeEnv({ rules(local = 30, target = StorageTarget.BOTH) }, catalogue = listOf(row(local = true, drive = false)), now = now)
        assertNull(core(env).toggle(subject(), true))
        assertEquals(listOf(name), env.removed)
    }

    @Test fun `the unstarred line comes after the removal`() = runBlocking {
        val env = FakeEnv({ rules() }, catalogue = listOf(row()), now = now)
        val c = core(env)
        c.confirmUnstar(c.toggle(subject(), true)!!)
        assertTrue(env.events.indexOf("REMOVED") in 0 until env.events.indexOf("unstar: unstarred despite warning (verdict=WOULD_DELETE_LAST_COPY)"))
    }

    @Test fun `a failed removal is logged as failed, not as unstarred, and does not throw`() = runBlocking {
        val env = FakeEnv({ rules() }, catalogue = listOf(row()), now = now)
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

    @Test fun `the busy callback brackets the check and ends on failure too`() = runBlocking {
        val env = FakeEnv({ rules() }, catalogue = listOf(row()), now = now)
        core(env).toggle(subject(), true)
        assertEquals(listOf(true, false), env.checking)
        val bad = FakeEnv({ throw IllegalStateException("x") }, now = now)
        core(bad).toggle(subject(), true)
        assertEquals(listOf(true, false), bad.checking)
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
