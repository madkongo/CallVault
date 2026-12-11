package com.baba.callvault.system.storage.repair

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * §5d (E4, r2 N4): crashes injected at every step of the publish. Each next run ends with exactly one repaired document, the partial
 * one deleted by its own URI, and a same-named document of the user's never touched. Matching is by size: the second run's bytes
 * differ (MediaMuxer's mvhd time) and it is still adopted.
 */
class RepairIdempotencyTest {

    private class Crash : RuntimeException()

    private class FakeSaf : RepairPublish.Saf {
        data class Doc(val name: String, var size: Long, val modified: Long)
        val docs = LinkedHashMap<String, Doc>()
        var next = 0
        var now = 1_000L
        var crashAfterCreate = false
        var partialWrite = false
        var crashAfterWrite = false
        val deleted = ArrayList<String>()
        override fun create(name: String, mime: String): Pair<String, String> {
            var n = name
            var k = 1
            while (docs.values.any { it.name == n }) n = name.replace(".m4a", " ($k).m4a").also { k++ }
            val uri = "content://doc/${next++}"
            docs[uri] = Doc(n, 0L, now)
            if (crashAfterCreate) { crashAfterCreate = false; throw Crash() }
            return uri to n
        }
        override fun write(uri: String): Boolean {
            if (partialWrite) { partialWrite = false; docs[uri]!!.size = 1234; throw Crash() }
            docs[uri]!!.size = SIZE
            if (crashAfterWrite) { crashAfterWrite = false; throw Crash() }
            return true
        }
        override fun size(uri: String): Long? = docs[uri]?.size
        override fun find(name: String): RepairPublish.Found? = docs.entries.firstOrNull { it.value.name == name }?.let { RepairPublish.Found(it.key, it.value.size, it.value.modified) }
        override fun delete(uri: String): Boolean { deleted += uri; return docs.remove(uri) != null }
    }

    private class FakeNotes : RepairPublish.Notes {
        val map = HashMap<String, String>()
        var failNext = false
        override fun get(key: String): String? = map[key]
        override fun commit(changes: Map<String, String?>): Boolean {
            if (failNext) { failNext = false; return false }
            changes.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }
            return true
        }
    }

    private val candidates = { name: String -> com.baba.callvault.system.storage.WaitingPublisher.candidates(name) }

    private fun run(saf: FakeSaf, notes: FakeNotes) = runCatching { RepairPublish(saf, notes).publish("id1", NAME, "audio/mp4", SIZE, 2_000L, candidates) }

    private fun assertOneCopy(saf: FakeSaf, r: RepairPublish.Result) {
        assertTrue("$r", r is RepairPublish.Result.Published)
        assertEquals(listOf(SIZE), saf.docs.values.filter { it.name.startsWith("call") }.map { it.size })
    }

    /** The note a crash leaves after the fresh-publish commit (before the document existed or its URI was committed). */
    private fun publishingNote(notes: FakeNotes) = notes.apply {
        map[RepairPublish.KEY_PUBLISHING] = "id1"; map[RepairPublish.KEY_PUBLISHING_AT] = "2000"
        map[RepairPublish.KEY_EXPECTED] = SIZE.toString(); map[RepairPublish.KEY_PUBLISH_NAME] = NAME
    }

    @Test
    fun `crash after createDocument and before the note commit - the 0-byte document is ours and is deleted`() {
        // On disk after that crash: publishing= without publishingUri=, and our empty document at the target name.
        val saf = FakeSaf()
        saf.docs["content://doc/ours"] = FakeSaf.Doc(NAME, 0L, 2_500L)
        val notes = publishingNote(FakeNotes())
        val r = run(saf, notes).getOrThrow()
        assertOneCopy(saf, r)
        assertEquals(listOf("content://doc/ours"), saf.deleted)
    }

    @Test
    fun `the same window, but a 0-byte document older than our publish is the user's and is never touched`() {
        val saf = FakeSaf()
        saf.docs["content://user/empty"] = FakeSaf.Doc(NAME, 0L, 1_000L)
        val r = run(saf, publishingNote(FakeNotes())).getOrThrow() as RepairPublish.Result.Published
        assertTrue(saf.docs.containsKey("content://user/empty"))
        assertEquals("call (1).m4a", r.name)
    }

    @Test
    fun `crash after publishingUri with a partial write - that one URI is deleted, then one publish`() {
        val saf = FakeSaf()
        saf.docs["content://doc/partial"] = FakeSaf.Doc(NAME, 1_234L, 2_100L)
        val notes = publishingNote(FakeNotes()).apply { map[RepairPublish.KEY_PUBLISHING_URI] = "content://doc/partial" }
        val r = run(saf, notes).getOrThrow()
        assertOneCopy(saf, r)
        assertEquals(listOf("content://doc/partial"), saf.deleted)
    }

    @Test
    fun `crash after the full copy and before repaired= - adopted by size, no second copy`() {
        val saf = FakeSaf()
        saf.docs["content://doc/full"] = FakeSaf.Doc(NAME, SIZE, 2_100L)
        val notes = publishingNote(FakeNotes()).apply { map[RepairPublish.KEY_PUBLISHING_URI] = "content://doc/full" }
        val r = run(saf, notes).getOrThrow() as RepairPublish.Result.Published
        assertTrue(r.resumed)
        assertOneCopy(saf, r)
        assertEquals(0, saf.deleted.size)
        assertEquals("content://doc/full", notes.map[RepairPublish.KEY_REPAIRED])
    }

    @Test
    fun `a crash at the URI commit (the note write itself dies) leaves state the next run settles to one copy`() {
        val saf = FakeSaf().apply { now = 2_500L }
        val notes = FakeNotes()
        val dying = object : RepairPublish.Notes by notes {
            var commits = 0
            override fun commit(changes: Map<String, String?>): Boolean { if (++commits == 2) throw Crash(); return notes.commit(changes) }
        }
        assertTrue(runCatching { RepairPublish(saf, dying).publish("id1", NAME, "audio/mp4", SIZE, 2_000L, candidates) }.isFailure)
        val r = run(saf, notes).getOrThrow()
        assertOneCopy(saf, r)
    }

    @Test
    fun `after repaired= a rerun finds the copy and publishes nothing new`() {
        val saf = FakeSaf()
        val notes = FakeNotes()
        run(saf, notes).getOrThrow()
        val r = run(saf, notes).getOrThrow() as RepairPublish.Result.Published
        assertTrue(r.resumed)
        assertEquals(1, saf.docs.size)
    }

    @Test
    fun `a user's file at the target name is never touched, whatever its size`() {
        val saf = FakeSaf()
        saf.docs["content://user/1"] = FakeSaf.Doc(NAME, 0L, 5_000L) // 0 bytes, but not modified after our publishingAt? it is: still not ours
        saf.docs["content://user/2"] = FakeSaf.Doc("other.m4a", 99L, 0L)
        val notes = FakeNotes()
        val r = run(saf, notes).getOrThrow() as RepairPublish.Result.Published
        assertTrue(saf.docs.containsKey("content://user/1"))
        assertEquals("call (1).m4a", r.name)
        assertEquals(0, saf.deleted.size)
    }

    @Test
    fun `a note that cannot be committed after create deletes our empty document by its URI and retries later`() {
        val saf = FakeSaf()
        val notes = FakeNotes()
        notes.commit(mapOf()) // warm
        val publish = RepairPublish(saf, object : RepairPublish.Notes by notes {
            var commits = 0
            override fun commit(changes: Map<String, String?>): Boolean = if (++commits == 2) false else notes.commit(changes)
        })
        val r = publish.publish("id1", NAME, "audio/mp4", SIZE, 2_000L, candidates)
        assertTrue(r is RepairPublish.Result.Retry)
        assertEquals(0, saf.docs.size)
    }

    @Test
    fun `a folder call that times out is UNKNOWN - Retry, nothing deleted, the note keeps its state`() {
        val saf = object : RepairPublish.Saf by FakeSaf() {
            override fun size(uri: String): Long? = throw RepairPublish.Unknown("size: TimedOut")
            override fun find(name: String): RepairPublish.Found? = throw RepairPublish.Unknown("find: TimedOut")
        }
        val notes = publishingNote(FakeNotes()).apply { map[RepairPublish.KEY_PUBLISHING_URI] = "content://doc/maybe" }
        val r = RepairPublish(saf, notes).publish("id1", NAME, "audio/mp4", SIZE, 2_000L, candidates)
        assertEquals(RepairPublish.Result.Retry("size_unknown"), r)
        assertEquals("content://doc/maybe", notes.map[RepairPublish.KEY_PUBLISHING_URI])
        val lookup = RepairPublish(saf, publishingNote(FakeNotes())).publish("id1", NAME, "audio/mp4", SIZE, 2_000L, candidates)
        assertEquals(RepairPublish.Result.Retry("lookup_unknown"), lookup)
    }

    @Test
    fun `E1-1 - a write that times out deletes only the half-created copy by its saved URI, keeps the raw state, retries`() {
        val base = FakeSaf()
        base.docs["content://user/other"] = FakeSaf.Doc("other.m4a", 99L, 0L)
        val saf = object : RepairPublish.Saf by base {
            override fun write(uri: String): Boolean { base.docs[uri]!!.size = 777; throw RepairPublish.Unknown("write: TimedOut") }
        }
        val notes = FakeNotes()
        val r = RepairPublish(saf, notes).publish("id1", NAME, "audio/mp4", SIZE, 2_000L, candidates)
        assertTrue("$r", r is RepairPublish.Result.Retry)
        assertEquals(listOf("content://doc/0"), base.deleted) // the half-created copy, by its URI; nothing else
        assertTrue(base.docs.containsKey("content://user/other"))
        assertEquals(null, notes.map[RepairPublish.KEY_PUBLISHING_URI])
        // The next run publishes once.
        val again = run(base, notes).getOrThrow()
        assertOneCopy(base, again)
    }

    @Test
    fun `E1-3 - a key prefix keeps a second publish of the same raw apart`() {
        val saf = FakeSaf()
        val notes = FakeNotes()
        RepairPublish(saf, notes, "saveRaw.").publish("s1", "x (not playable).m4a", "audio/mp4", SIZE, 2_000L, candidates)
        assertTrue(notes.map.keys.all { it.startsWith("saveRaw.") })
        val second = RepairPublish(saf, notes, "saveRaw.").publish("s1", "x (not playable).m4a", "audio/mp4", SIZE, 2_000L, candidates) as RepairPublish.Result.Published
        assertTrue(second.resumed)
        assertEquals(1, saf.docs.size)
    }

    companion object {
        const val NAME = "call.m4a"
        const val SIZE = 50_000L
    }
}
