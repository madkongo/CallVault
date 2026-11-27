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

    private fun request(token: PublishToken? = null, name: String = "call.ogg", privateBytes: ByteArray = bytes, caller: StagingRegister.Caller = StagingRegister.Caller.WAITING) =
        StagedPublish.Request(
            folder = "content://tree", fileName = name, mime = "audio/ogg", expectedSize = privateBytes.size.toLong(),
            privatePath = "/data/waiting/rec_wait_1.tmp", privateKey = { FakeFolderProvider.keyOf(privateBytes) },
            caller = caller, token = token, nowMs = 1_000L, onCreated = { created += it }, onRenamed = { renamed += it },
        )

    private fun publisher(saf: FakeFolderProvider, reg: FakeRegister = FakeRegister(), crash: Boolean = false) =
        StagedPublish(saf, reg, { lines += it }, crashAfterRename = { crash })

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
    fun `the register row is written in onCreated, before a byte is written`() {
        val reg = FakeRegister()
        var rowAtWrite: StagingRegister.Row? = null
        val inner = FakeFolderProvider(bytes)
        val spy = object : StagedPublish.Saf by inner {
            override fun write(uri: String): Boolean { rowAtWrite = reg.find(uri); return inner.write(uri) }
        }
        StagedPublish(spy, reg, { lines += it }).publish(request(caller = StagingRegister.Caller.MERGE))
        assertEquals(StagingRegister.Caller.MERGE, rowAtWrite!!.caller)
        assertEquals(bytes.size.toLong(), rowAtWrite!!.expectedSize)
    }

    @Test
    fun `a register write that fails does not stop the publish, and says so`() {
        val saf = FakeFolderProvider(bytes)
        assertNotNull(publisher(saf, FakeRegister().apply { failAdd = true }).publish(request()))
        assertTrue(lines.contains("publish: staging register write failed"))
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
    fun `a resume with an unreadable content key is a mismatch, never an adoption`() {
        val saf = FakeFolderProvider(bytes).apply { keyUnreadable = true }
        val final = saf.put("call.ogg", bytes.copyOf())
        val r = publisher(saf).publish(request(PublishToken("p1", null, final, bytes.size.toLong())))!!
        assertFalse(r.adopted)
        assertEquals(2, saf.docs.size)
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
    fun `a killed write leaves our hidden leftover - the next attempt finds it by document id and deletes it by URI`() {
        val saf = FakeFolderProvider(bytes)
        val reg = FakeRegister()
        val leftover = saf.put(".call.cvpart.ogg", bytes.copyOf(100))
        reg.add(StagingRegister.Row(leftover, "content://tree", 1L, StagingRegister.Caller.WAITING, "p0", "call.ogg", bytes.size.toLong(), "/data/waiting/rec_wait_1.tmp"))
        assertFalse("a listing never shows it", saf.listing().any { it.startsWith(".") })
        val r = publisher(saf, reg).publish(request())!!
        assertTrue(saf.deleted.contains(leftover))
        assertEquals(listOf("call.ogg"), saf.docs.values.map { it.name })
        assertEquals("call.ogg", r.name)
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
}
