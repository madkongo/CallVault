/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G16 §2.4 T12 (#346, M10, r3 N2): every publish row against a provider that hides dot-files, with stable and with path ids.
 */
class PublishViaHiddenStagingTest {

    private val bytes = ByteArray(5_000) { (it * 7).toByte() }
    private val lines = ArrayList<String>()
    private val created = ArrayList<PublishToken>()
    private val renamed = ArrayList<PublishToken>()

    private var keyUnknowns = 0

    private fun request(
        token: PublishToken? = null, name: String = "call.ogg", privateBytes: ByteArray = bytes,
        caller: StagingRegister.Caller = StagingRegister.Caller.WAITING, keyFailures: Int = 0, publishId: String? = null,
    ) =
        StagedPublish.Request(
            folder = "content://tree", fileName = name, mime = "audio/ogg", expectedSize = privateBytes.size.toLong(),
            privatePath = "/data/waiting/rec_wait_1.tmp", privateKey = { FakeFolderProvider.keyOf(privateBytes) },
            caller = caller, token = token, nowMs = 1_000L, onCreated = { created += it }, onRenamed = { renamed += it },
            keyFailures = keyFailures, onKeyUnknown = { keyUnknowns++ }, publishId = publishId,
        )

    private fun row(uri: String?, state: StagingRegister.State = StagingRegister.State.STAGED, id: String = "p0", path: String = "/data/waiting/rec_wait_1.tmp") =
        StagingRegister.Row(id, state, uri, ".call.cvpart.ogg", "content://tree", 1L, StagingRegister.Caller.WAITING, "call.ogg", bytes.size.toLong(), path)

    private fun publisher(saf: FakeFolderProvider, reg: FakeRegister = FakeRegister(), crash: Boolean = false) =
        StagedPublish(saf, reg, { lines += it.render() }, crashAfterRename = { crash })

    @Test
    fun `a fresh publish creates the hidden staging name with the real mime, then renames it`() {
        val saf = FakeFolderProvider(bytes)
        val reg = FakeRegister()
        val r = publisher(saf, reg).publish(request())!!
        assertEquals("call.ogg", r.name)
        assertEquals("audio/ogg", r.mime)
        assertEquals(listOf("call.ogg"), saf.docs.values.map { it.name })
        assertEquals("the staging document had the real mime", "audio/ogg", saf.docs.values.single().mime)
        assertEquals(".call.cvpart.ogg", RecordingNames.hiddenStagingName("call.ogg"))
        assertEquals("registered at create", 1, created.size)
        assertNotNull(created.single().stagingUri)
        assertEquals(r.uri, renamed.single().finalUri)
        assertTrue("the row goes after the rename", reg.rows.isEmpty())
        assertFalse(r.adopted)
    }

    @Test
    fun `the register row is written BEFORE the create, and holds the URI before a byte is written`() {
        val reg = FakeRegister()
        var rowAtCreate: StagingRegister.Row? = null
        var rowAtWrite: StagingRegister.Row? = null
        val inner = FakeFolderProvider(bytes)
        val spy = object : StagedPublish.Saf by inner {
            override fun create(name: String, mime: String): String? { rowAtCreate = reg.rows.values.singleOrNull(); return inner.create(name, mime) }
            override fun write(uri: String): StagedPublish.Write { rowAtWrite = reg.rows.values.singleOrNull(); return inner.write(uri) }
        }
        StagedPublish(spy, reg, { lines += it.render() }).publish(request(caller = StagingRegister.Caller.MERGE))
        assertEquals(StagingRegister.State.CREATING, rowAtCreate!!.state)
        assertEquals(StagingRegister.Caller.MERGE, rowAtCreate!!.caller)
        assertEquals(StagingRegister.State.STAGED, rowAtWrite!!.state)
        assertNotNull(rowAtWrite!!.uri)
    }

    @Test
    fun `a register write that fails creates nothing (UNKNOWN), the private copy is kept`() {
        val saf = FakeFolderProvider(bytes)
        assertNull(publisher(saf, FakeRegister().apply { failPut = true }).publish(request()))
        assertTrue(saf.docs.isEmpty())
        assertEquals(0, saf.calls)
    }

    @Test
    fun `an unreadable register creates nothing`() {
        val saf = FakeFolderProvider(bytes)
        assertNull(publisher(saf, FakeRegister().apply { unreadable = true }).publish(request()))
        assertTrue(saf.docs.isEmpty())
    }

    @Test
    fun `H1 - a first save on a provider whose ids are not paths makes four provider calls, never a per-child name search`() {
        val saf = FakeFolderProvider(bytes, pathIds = false)
        repeat(1_000) { saf.put("other_$it.ogg", ByteArray(1)) }
        saf.calls = 0; saf.log.clear()
        assertNotNull(publisher(saf).publish(request()))
        assertEquals(listOf("create", "write", "rename", "query"), saf.log)
    }

    @Test
    fun `a create that times out returns null, keeps the CREATING row and never takes the direct path`() {
        val saf = FakeFolderProvider(bytes).apply { timeoutOn = setOf("create") }
        val reg = FakeRegister()
        assertNull(publisher(saf, reg).publish(request()))
        assertEquals(StagingRegister.State.CREATING, reg.rows.values.single().state)
        assertEquals(listOf("create"), saf.log)
    }

    @Test
    fun `a write that times out keeps the hidden part and its row, never deletes it`() {
        val saf = FakeFolderProvider(bytes).apply { timeoutOn = setOf("write") }
        val reg = FakeRegister()
        assertNull(publisher(saf, reg).publish(request()))
        assertTrue(saf.deleted.isEmpty())
        assertEquals(1, saf.docs.size)
        assertEquals(StagingRegister.State.STAGED, reg.rows.values.single().state)
    }

    @Test
    fun `a copy stopped for a call keeps the hidden part and its row`() {
        val saf = FakeFolderProvider(bytes).apply { stopWrite = true }
        val reg = FakeRegister()
        assertNull(publisher(saf, reg).publish(request()))
        assertTrue(saf.deleted.isEmpty())
        assertEquals(1, reg.rows.size)
    }

    @Test
    fun `a rename that times out returns null and never takes the direct path`() {
        val saf = FakeFolderProvider(bytes).apply { timeoutOn = setOf("rename") }
        assertNull(publisher(saf).publish(request()))
        assertEquals(1, saf.docs.size)
        assertTrue(saf.docs.values.single().name.startsWith("."))
    }

    @Test
    fun `an earlier write of this file still running keeps everything`() {
        val saf = FakeFolderProvider(bytes)
        val reg = FakeRegister()
        val part = saf.put(".call.cvpart.ogg", bytes.copyOf(10))
        reg.rows["p0"] = row(part)
        saf.runningWrites += "p0"
        assertNull(publisher(saf, reg).publish(request()))
        assertTrue(saf.deleted.isEmpty())
    }

    @Test
    fun `a register write that fails stops the publish, and says so`() {
        val saf = FakeFolderProvider(bytes)
        assertNull(publisher(saf, FakeRegister().apply { failPut = true }).publish(request()))
        assertTrue(lines.any { it.startsWith("publish: staging register write failed") })
    }

    @Test
    fun `no token never adopts - two different equal-size files under one name are two documents, nothing deleted`() {
        val other = ByteArray(bytes.size) { 1 }
        val saf = FakeFolderProvider(bytes).apply { put("call.ogg", other) }
        val r = publisher(saf).publish(request())!!
        assertEquals("call (1).ogg", r.name)
        assertEquals(2, saf.docs.size)
        assertTrue(saf.deleted.isEmpty())
        assertFalse(r.adopted)
    }

    @Test
    fun `no token never adopts even an identical file - the provider's next name`() {
        val saf = FakeFolderProvider(bytes).apply { put("call.ogg", bytes.copyOf()) }
        val r = publisher(saf).publish(request())!!
        assertFalse(r.adopted)
        assertEquals(2, saf.docs.size)
    }

    @Test
    fun `a resume adopts the token's final URI only on size and content key`() {
        val saf = FakeFolderProvider(bytes)
        val final = saf.put("call.ogg", bytes.copyOf())
        val r = publisher(saf).publish(request(PublishToken("p1", null, final, bytes.size.toLong())))!!
        assertTrue(r.adopted)
        assertEquals(final, r.uri)
        assertEquals(1, saf.docs.size)
        assertTrue(lines.contains("publish: adopted an earlier save"))
    }

    @Test
    fun `a resume whose candidate differs keeps the private copy and publishes under the next free name`() {
        val saf = FakeFolderProvider(bytes)
        val final = saf.put("call.ogg", ByteArray(bytes.size) { 3 }) // same size, other content (the user's)
        val r = publisher(saf).publish(request(PublishToken("p1", null, final, bytes.size.toLong())))!!
        assertFalse(r.adopted)
        assertEquals("call (1).ogg", r.name)
        assertTrue(saf.deleted.isEmpty())
        assertTrue(lines.contains("publish: resume found no matching earlier save"))
    }

    @Test
    fun `a resume with an unreadable content key retries, never publishes a duplicate`() {
        val saf = FakeFolderProvider(bytes).apply { keyUnreadable = true }
        val final = saf.put("call.ogg", bytes.copyOf())
        assertNull(publisher(saf).publish(request(PublishToken("p1", null, final, bytes.size.toLong()))))
        assertEquals(1, saf.docs.size)
        assertEquals(1, keyUnknowns)
    }

    @Test
    fun `after three unreadable keys the resume reads nothing and keeps the private copy`() {
        val saf = FakeFolderProvider(bytes)
        val final = saf.put("call.ogg", bytes.copyOf())
        saf.calls = 0
        assertNull(publisher(saf).publish(request(PublishToken("p1", null, final, bytes.size.toLong()), keyFailures = 3)))
        assertEquals(0, saf.calls)
        assertEquals(1, saf.docs.size)
    }

    @Test
    fun `a resume whose staging URI no longer resolves adopts a numbered name-family candidate on size and key`() {
        val saf = FakeFolderProvider(bytes)
        saf.put("call.ogg", ByteArray(10)) // someone else's
        saf.put("call.ogg", bytes.copyOf()) // ours, numbered "call (1).ogg"
        val r = publisher(saf).publish(request(PublishToken("p1", "content://tree/gone", null, bytes.size.toLong())))!!
        assertTrue(r.adopted)
        assertEquals("call (1).ogg", r.name)
    }

    @Test
    fun `a resume finds its own complete staging document and finishes the rename, never uploading again`() {
        val saf = FakeFolderProvider(bytes)
        val staged = saf.put(".call.cvpart.ogg", bytes.copyOf())
        val r = publisher(saf).publish(request(PublishToken("p1", staged, null, bytes.size.toLong())))!!
        assertTrue(r.adopted)
        assertEquals(listOf("call.ogg"), saf.docs.values.map { it.name })
    }

    @Test
    fun `a resume whose staging document is incomplete deletes that exact URI and publishes again`() {
        val saf = FakeFolderProvider(bytes)
        val staged = saf.put(".call.cvpart.ogg", bytes.copyOf(100))
        val r = publisher(saf).publish(request(PublishToken("p1", staged, null, bytes.size.toLong())))!!
        assertEquals(listOf(staged), saf.deleted)
        assertEquals(listOf("call.ogg"), saf.docs.values.map { it.name })
        assertFalse(r.adopted)
    }

    @Test
    fun `a resume that cannot read the provider keeps everything`() {
        val saf = FakeFolderProvider(bytes)
        val staged = saf.put(".call.cvpart.ogg", bytes.copyOf())
        saf.queryThrows = true
        assertNull(publisher(saf).publish(request(PublishToken("p1", staged, null, bytes.size.toLong()))))
        assertTrue(saf.deleted.isEmpty())
    }

    @Test
    fun `a refused hidden create takes today's direct path, with its line`() {
        val saf = FakeFolderProvider(bytes).apply { refuseHiddenCreate = true }
        val r = publisher(saf).publish(request())!!
        assertEquals("call.ogg", r.name)
        assertTrue(lines.contains("publish: direct (provider refused a staging name)"))
    }

    @Test
    fun `a failed write deletes that one staging URI and returns null - the private copy is kept`() {
        val saf = FakeFolderProvider(bytes).apply { failWrite = true }
        val reg = FakeRegister()
        assertNull(publisher(saf, reg).publish(request()))
        assertTrue(saf.docs.isEmpty())
        assertEquals(1, saf.deleted.size)
        assertTrue(reg.rows.isEmpty())
    }

    @Test
    fun `a refused rename deletes the staging URI and takes the direct path`() {
        val saf = FakeFolderProvider(bytes).apply { refuseRename = true }
        val r = publisher(saf).publish(request())!!
        assertEquals(listOf("call.ogg"), saf.docs.values.map { it.name })
        assertEquals(r.uri, saf.docs.keys.single())
    }

    @Test
    fun `a rename that happened but threw on a stable-id provider keeps the one document`() {
        val saf = FakeFolderProvider(bytes, pathIds = false).apply { renameThenThrow = true }
        val r = publisher(saf).publish(request())!!
        assertEquals(listOf("call.ogg"), saf.docs.values.map { it.name })
        assertEquals(r.uri, saf.docs.keys.single())
        assertTrue("nothing lost, nothing deleted", saf.deleted.isEmpty())
    }

    @Test
    fun `a rename that happened but threw on a path-id provider adopts its own final document`() {
        val saf = FakeFolderProvider(bytes, pathIds = true).apply { renameThenThrow = true }
        val reg = FakeRegister()
        val r = publisher(saf, reg).publish(request())!!
        assertEquals(listOf("call.ogg"), saf.docs.values.map { it.name })
        assertEquals(r.uri, saf.docs.keys.single())
        assertTrue(reg.rows.isEmpty())
    }

    @Test
    fun `a crash after the rename, then a resume with the token, is adopted - no duplicate`() {
        val saf = FakeFolderProvider(bytes)
        val reg = FakeRegister()
        assertTrue(runCatching { publisher(saf, reg, crash = true).publish(request()) }.isFailure)
        val token = created.single()
        val r = publisher(saf, reg).publish(request(token))!!
        assertTrue(r.adopted)
        assertEquals(listOf("call.ogg"), saf.docs.values.map { it.name })
    }

    @Test
    fun `a killed write leaves our hidden leftover - the next attempt finds it from the register and deletes it by URI`() {
        val saf = FakeFolderProvider(bytes)
        val reg = FakeRegister()
        val leftover = saf.put(".call.cvpart.ogg", bytes.copyOf(100))
        reg.rows["p0"] = row(leftover)
        assertFalse("a listing never shows it", saf.listing().any { it.startsWith(".") })
        val r = publisher(saf, reg).publish(request())!!
        assertTrue(saf.deleted.contains(leftover))
        assertEquals(listOf("call.ogg"), saf.docs.values.map { it.name })
        assertEquals("call.ogg", r.name)
    }

    @Test
    fun `our own complete leftover of this file is finished by rename, never uploaded again`() {
        val saf = FakeFolderProvider(bytes)
        val reg = FakeRegister()
        reg.rows["p0"] = row(saf.put(".call.cvpart.ogg", bytes.copyOf()))
        val r = publisher(saf, reg).publish(request())!!
        assertTrue(r.adopted)
        assertEquals(listOf("call.ogg"), saf.docs.values.map { it.name })
        assertFalse(saf.log.contains("write"))
    }

    @Test
    fun `a leftover registered for ANOTHER private file is never touched`() {
        val saf = FakeFolderProvider(bytes)
        val reg = FakeRegister()
        val other = saf.put(".call.cvpart.ogg", bytes.copyOf(10))
        reg.rows["p9"] = row(other, id = "p9", path = "/data/waiting/rec_wait_OTHER.tmp")
        publisher(saf, reg).publish(request())!!
        assertTrue(saf.docs.containsKey(other))
        assertTrue(saf.deleted.isEmpty())
    }

    @Test
    fun `a CREATING row on a path-id provider is looked up by its hidden name, so a late create is found`() {
        val saf = FakeFolderProvider(bytes)
        val reg = FakeRegister()
        saf.put(".call.cvpart.ogg", bytes.copyOf()) // the create answered late
        reg.rows["p0"] = row(null, StagingRegister.State.CREATING)
        val r = publisher(saf, reg).publish(request())!!
        assertTrue(r.adopted)
        assertEquals(1, saf.docs.size)
    }

    @Test
    fun `a hidden name the register does not know is never deleted`() {
        val saf = FakeFolderProvider(bytes)
        val foreign = saf.put(".call.cvpart.ogg", bytes.copyOf(100))
        publisher(saf).publish(request())!!
        assertTrue(saf.docs.containsKey(foreign))
        assertTrue(saf.deleted.isEmpty())
    }

    @Test
    fun `a non-audio type read back after the rename is replaced by the known mime`() {
        val saf = FakeFolderProvider(bytes).apply { mimeAfterRename = "application/octet-stream" }
        val r = publisher(saf).publish(request())!!
        assertEquals("audio/ogg", r.mime)
        assertTrue(lines.contains("publish: provider reports application/octet-stream after rename"))
    }

    // ---- round 3 ----------------------------------------------------------------------------------------------------

    @Test
    fun `M1 - a retry never overwrites an earlier attempt's row, and once it finishes the earlier part is superseded by URI`() {
        val saf = FakeFolderProvider(bytes)
        val reg = FakeRegister()
        val old = saf.put(".call.cvpart.ogg", ByteArray(bytes.size) { 7 })
        reg.rows["p0"] = row(old)
        val events = ArrayList<String>()
        val spy = object : StagedPublish.Reg by reg {
            override fun put(row: StagingRegister.Row): Boolean { events += "put:" + row.publishId; return reg.put(row) }
        }
        val r = StagedPublish(saf, spy, { lines += it.render() }).publish(request(publishId = "p0"))!!
        assertEquals("call.ogg", r.name)
        assertTrue("the new attempt never reused the earlier row's key", events.none { it == "put:p0" })
        assertTrue("superseded: removed by its URI, never finished", saf.deleted.contains(old))
        assertTrue(reg.rows.isEmpty())
    }

    @Test
    fun `R3-L1 - an earlier part whose write may still land is marked SUPERSEDED, never deleted under it`() {
        val saf = FakeFolderProvider(bytes)
        val reg = FakeRegister()
        val old = saf.put(".call.cvpart.ogg", ByteArray(bytes.size) { 7 })
        reg.rows["e1"] = row(old, id = "e1", path = "/data/waiting/rec_wait_OLD.tmp").copy(ownerKey = "own")
        saf.runningWrites += "e1"
        publisher(saf, reg).publish(request(publishId = "own"))!!
        assertEquals(StagingRegister.State.SUPERSEDED, reg.rows["e1"]!!.state)
        assertTrue(saf.docs.containsKey(old))
    }

    @Test
    fun `a create refused by the thread cap removes its CREATING row at once`() {
        val inner = FakeFolderProvider(bytes)
        val reg = FakeRegister()
        val capped = object : StagedPublish.Saf by inner {
            override fun create(name: String, mime: String): String? = throw StagedPublish.CapReached("cap")
        }
        assertNull(StagedPublish(capped, reg, { lines += it.render() }).publish(request()))
        assertTrue(reg.rows.isEmpty())
    }

    @Test
    fun `M1 - the repair removes its own obsolete part of regenerated bytes by its URI`() {
        val saf = FakeFolderProvider(bytes)
        val reg = FakeRegister()
        val old = saf.put(".call.cvpart.ogg", ByteArray(bytes.size) { 7 })
        reg.rows["p0"] = row(old)
        publisher(saf, reg).publish(request(caller = StagingRegister.Caller.REPAIR, publishId = "r1"))!!
        assertTrue(saf.deleted.contains(old))
        assertTrue(reg.rows.isEmpty())
        assertEquals(listOf("call.ogg"), saf.docs.values.map { it.name })
    }

    @Test
    fun `a repair's earlier attempt renamed before it could record it is adopted by the key the private copy had then`() {
        val saf = FakeFolderProvider(bytes)
        val reg = FakeRegister()
        val earlier = ByteArray(bytes.size) { 9 }
        saf.put("call.ogg", earlier)
        reg.rows["p0"] = row("content://tree/gone").copy(contentKey = FakeFolderProvider.keyOf(earlier))
        val r = publisher(saf, reg).publish(request(caller = StagingRegister.Caller.REPAIR))!!
        assertTrue(r.adopted)
        assertEquals(1, saf.docs.size)
        assertTrue(reg.rows.isEmpty())
    }

    @Test
    fun `R3-L1 - another caller never adopts an older document by an old key (its newer private bytes would be lost)`() {
        val saf = FakeFolderProvider(bytes)
        val reg = FakeRegister()
        val earlier = ByteArray(bytes.size) { 9 }
        val older = saf.put("call.ogg", earlier)
        reg.rows["p0"] = row("content://tree/gone").copy(contentKey = FakeFolderProvider.keyOf(earlier))
        val r = publisher(saf, reg).publish(request(caller = StagingRegister.Caller.WAITING))!!
        assertFalse(r.adopted)
        assertEquals("call (1).ogg", r.name)
        assertTrue(saf.docs.containsKey(older))
    }

    @Test
    fun `general L1 - a CREATING row whose create is still hung is kept, never dropped`() {
        val saf = FakeFolderProvider(bytes)
        val reg = FakeRegister()
        reg.rows["p0"] = row(null, StagingRegister.State.CREATING)
        saf.runningCreates += "p0"
        assertNull(publisher(saf, reg).publish(request()))
        assertTrue(reg.rows.containsKey("p0"))
    }

    @Test
    fun `general L2 - a direct copy that timed out is tracked under the final name, and the next attempt removes the partial`() {
        val saf = FakeFolderProvider(bytes).apply { refuseHiddenCreate = true; timeoutOn = setOf("write") }
        val reg = FakeRegister()
        assertNull(publisher(saf, reg).publish(request()))
        val tracked = reg.rows.values.single()
        assertEquals(StagingRegister.State.DIRECT, tracked.state)
        saf.docs[tracked.uri!!]!!.bytes = bytes.copyOf(100) // the late write landed half
        saf.timeoutOn = emptySet()
        val r = publisher(saf, reg).publish(request())!!
        assertTrue(saf.deleted.contains(tracked.uri!!))
        assertEquals(listOf("call.ogg"), saf.docs.values.map { it.name })
        assertEquals(r.uri, saf.docs.keys.single())
        assertTrue(reg.rows.isEmpty())
    }
    @Test
    fun mergeNeverFallsBackToDirect() {
        val saf = FakeFolderProvider(bytes).apply { refuseHiddenCreate = true }
        assertNull(publisher(saf).publish(request(caller = StagingRegister.Caller.MERGE)))
        assertTrue(saf.docs.isEmpty() && saf.deleted.isEmpty())
        assertEquals(listOf("create"), saf.log)
    }

    @Test
    fun mergeKeepsPartialWrite() {
        val saf = FakeFolderProvider(bytes).apply { failWrite = true }
        val reg = FakeRegister()
        assertNull(publisher(saf, reg).publish(request(caller = StagingRegister.Caller.MERGE)))
        assertTrue(saf.deleted.isEmpty())
        assertTrue(bytes.copyOf(bytes.size / 2).contentEquals(saf.docs.getValue(reg.rows.values.single().uri!!).bytes))
    }

    @Test
    fun mergeKeepsStableIdAfterUncertainRename() {
        val saf = FakeFolderProvider(bytes, pathIds = false).apply { renameThenThrow = true }
        val reg = FakeRegister()
        assertNull(publisher(saf, reg).publish(request(caller = StagingRegister.Caller.MERGE)))
        val uri = created.single().stagingUri!!
        assertTrue(saf.deleted.isEmpty())
        assertEquals("call.ogg", saf.docs.getValue(uri).name)
        assertTrue(bytes.contentEquals(saf.docs.getValue(uri).bytes))
        assertEquals(uri, reg.rows.values.single().uri)
    }

    @Test
    fun refusedMergeRenameLeavesOnlyHiddenCopy() {
        val saf = FakeFolderProvider(bytes).apply { refuseRename = true }
        assertNull(publisher(saf).publish(request(caller = StagingRegister.Caller.MERGE)))
        assertTrue(saf.deleted.isEmpty())
        assertTrue(bytes.contentEquals(saf.docs.getValue(created.single().stagingUri!!).bytes))
        assertTrue(saf.listing().isEmpty())
    }

    @Test
    fun mergeRefusesEarlierScratch() {
        val saf = FakeFolderProvider(bytes)
        val uri = saf.put(".call.cvpart.ogg", bytes.copyOf())
        val reg = FakeRegister().apply { put(row(uri).copy(caller = StagingRegister.Caller.MERGE)) }
        assertNull(publisher(saf, reg).publish(request(caller = StagingRegister.Caller.MERGE)))
        assertEquals(0, saf.calls)
        assertTrue(bytes.contentEquals(saf.docs.getValue(uri).bytes))
    }

    @Test
    fun mergeDoesNotWriteWithoutRegisteredUri() {
        val saf = FakeFolderProvider(bytes)
        val register = object : StagedPublish.Reg by FakeRegister() {
            override fun stage(publishId: String, uri: String) = false
        }
        val result = StagedPublish(saf, register, { lines += it.render() }).publish(request(caller = StagingRegister.Caller.MERGE))
        assertNull(result)
        assertEquals(listOf("create"), saf.log)
        assertTrue(saf.deleted.isEmpty())
    }

    @Test
    fun mergeRejectsOldTokenBeforeProviderAccess() {
        val saf = FakeFolderProvider(bytes)
        val old = saf.put("call.ogg", bytes.copyOf())
        val token = PublishToken("old", null, old, bytes.size.toLong())
        assertNull(publisher(saf).publish(request(token = token, caller = StagingRegister.Caller.MERGE)))
        assertEquals(0, saf.calls)
        assertTrue(bytes.contentEquals(saf.docs.getValue(old).bytes))
    }

    @Test
    fun otherPublishNeverSupersedesMerge() {
        val saf = FakeFolderProvider(bytes)
        val old = saf.put(".earlier.cvpart.ogg", bytes.copyOf(7))
        val reg = FakeRegister()
        reg.put(row(old, path = "/other").copy(caller = StagingRegister.Caller.MERGE, ownerKey = "owner"))
        assertNotNull(publisher(saf, reg).publish(request(publishId = "owner")))
        assertTrue(saf.deleted.isEmpty())
        assertTrue(bytes.copyOf(7).contentEquals(saf.docs.getValue(old).bytes))
        assertEquals(old, reg.rows.getValue("p0").uri)
    }

}
