/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage.repair

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G16 §2.4 / brief-check §2 (H-11): the repair's resume adopts a stored-URI candidate on size + content key against the retained
 * repaired file (size only once it is gone), and a name-family candidate only on size + key. RepairIdempotencyTest stays as it is.
 */
class RepairPublishContentKeyTest {

    private class Saf(private val match: (String) -> RepairPublish.Match) : RepairPublish.Saf {
        val docs = LinkedHashMap<String, Pair<String, Long>>()
        val deleted = ArrayList<String>()
        private var n = 0
        override fun create(name: String, mime: String): Pair<String, String> {
            var nm = name; var k = 1
            while (docs.values.any { it.first == nm }) nm = name.replace(".m4a", " (${k++}).m4a")
            val uri = "content://d/${n++}"; docs[uri] = nm to 0L; return uri to nm
        }
        override fun write(uri: String): Boolean { docs[uri] = docs[uri]!!.first to SIZE; return true }
        override fun size(uri: String): Long? = docs[uri]?.second
        override fun find(name: String): RepairPublish.Found? = docs.entries.firstOrNull { it.value.first == name }?.let { RepairPublish.Found(it.key, it.value.second, 5_000L) }
        override fun delete(uri: String): Boolean { deleted += uri; return docs.remove(uri) != null }
        override fun contentMatches(uri: String): RepairPublish.Match = match(uri)
    }

    private class Notes(val map: HashMap<String, String> = HashMap()) : RepairPublish.Notes {
        override fun get(key: String) = map[key]
        override fun commit(changes: Map<String, String?>): Boolean { changes.forEach { (k, v) -> if (v == null) map.remove(k) else map[k] = v }; return true }
    }

    private fun publishing(extra: Map<String, String> = emptyMap()) = Notes(hashMapOf(
        RepairPublish.KEY_PUBLISHING to "id1", RepairPublish.KEY_PUBLISHING_AT to "2000", RepairPublish.KEY_EXPECTED to SIZE.toString(),
        RepairPublish.KEY_PUBLISH_NAME to NAME,
    ).apply { putAll(extra) })

    private fun run(saf: Saf, notes: Notes) = RepairPublish(saf, notes).publish("id1", NAME, "audio/mp4", SIZE, 2_000L) { com.baba.callvault.system.storage.WaitingPublisher.candidates(it) }

    @Test
    fun `a same-size file at the target name with other content is never adopted`() {
        val saf = Saf { RepairPublish.Match.DIFFERENT }
        saf.docs["content://user/1"] = NAME to SIZE
        val r = run(saf, publishing()) as RepairPublish.Result.Published
        assertEquals("call (1).m4a", r.name)
        assertTrue(saf.docs.containsKey("content://user/1"))
        assertTrue(saf.deleted.isEmpty())
    }

    @Test
    fun `a name-family candidate with the same content key is adopted`() {
        val saf = Saf { RepairPublish.Match.SAME }
        saf.docs["content://ours/1"] = NAME to SIZE
        val r = run(saf, publishing()) as RepairPublish.Result.Published
        assertTrue(r.resumed)
        assertEquals(1, saf.docs.size)
    }

    @Test
    fun `the stored URI with other bytes is deleted by that URI and published again`() {
        val saf = Saf { if (it == "content://ours/p") RepairPublish.Match.DIFFERENT else RepairPublish.Match.SAME }
        saf.docs["content://ours/p"] = NAME to SIZE
        val r = run(saf, publishing(mapOf(RepairPublish.KEY_PUBLISHING_URI to "content://ours/p"))) as RepairPublish.Result.Published
        assertEquals(listOf("content://ours/p"), saf.deleted)
        assertTrue(!r.resumed)
    }

    @Test
    fun `the stored URI is adopted on size alone once the repaired file is gone`() {
        val saf = Saf { RepairPublish.Match.NO_PRIVATE_COPY }
        saf.docs["content://ours/p"] = NAME to SIZE
        val r = run(saf, publishing(mapOf(RepairPublish.KEY_PUBLISHING_URI to "content://ours/p"))) as RepairPublish.Result.Published
        assertTrue(r.resumed)
    }

    @Test
    fun `an unreadable key on the stored URI retries, it never adopts or deletes`() {
        val saf = Saf { RepairPublish.Match.UNKNOWN }
        saf.docs["content://ours/p"] = NAME to SIZE
        val r = run(saf, publishing(mapOf(RepairPublish.KEY_PUBLISHING_URI to "content://ours/p")))
        assertTrue(r is RepairPublish.Result.Retry)
        assertTrue(saf.deleted.isEmpty())
    }

    companion object { const val NAME = "call.m4a"; const val SIZE = 50_000L }
}
