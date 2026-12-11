package com.baba.callvault.ui.common

import java.io.FileNotFoundException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** The photo read falls back when the thumbnail URI cannot be opened (2.5.2: photos missing on the cards). */
class ContactPhotoBytesTest {

    private class FakeSource(
        val thumb: () -> ByteArray? = { null },
        val contactPhoto: () -> ByteArray? = { null },
        val blob: () -> ByteArray? = { null },
    ) : ContactPhotoBytes.Source {
        val calls = mutableListOf<String>()
        override fun openThumbnail(uri: String): ByteArray? { calls += "thumb"; return thumb() }
        override fun openContactPhoto(contactId: Long): ByteArray? { calls += "contact"; return contactPhoto() }
        override fun photoBlob(contactId: Long): ByteArray? { calls += "blob"; return blob() }
    }

    private val bytes = byteArrayOf(1, 2, 3)

    @Test
    fun `the thumbnail is used when it opens`() {
        val source = FakeSource(thumb = { bytes })
        assertArrayEquals(bytes, ContactPhotoBytes.read(source, "content://x/photo", 7L) {})
        assertEquals(listOf("thumb"), source.calls)
    }

    @Test
    fun `a thumbnail that throws FileNotFoundException falls back to openContactPhotoInputStream`() {
        val logs = mutableListOf<String>()
        val source = FakeSource(thumb = { throw FileNotFoundException("No files supported by provider") }, contactPhoto = { bytes })
        assertArrayEquals(bytes, ContactPhotoBytes.read(source, "content://x/photo", 7L) { logs += it })
        assertEquals(listOf("thumb", "contact"), source.calls)
        assertTrue(logs.single().contains("FileNotFoundException"))
    }

    @Test
    fun `the Photo blob is the last resort`() {
        val source = FakeSource(thumb = { null }, contactPhoto = { throw SecurityException("no") }, blob = { bytes })
        assertArrayEquals(bytes, ContactPhotoBytes.read(source, "content://x/photo", 7L) {})
        assertEquals(listOf("thumb", "contact", "blob"), source.calls)
    }

    @Test
    fun `no thumbnail uri means no photo and no provider reads`() {
        val source = FakeSource(thumb = { bytes })
        assertNull(ContactPhotoBytes.read(source, null, 7L) {})
        assertTrue(source.calls.isEmpty())
    }

    @Test
    fun `every path failing returns null and logs each failure class`() {
        val logs = mutableListOf<String>()
        val source = FakeSource(
            thumb = { throw FileNotFoundException("a") },
            contactPhoto = { throw IllegalStateException("b") },
            blob = { byteArrayOf() },
        )
        assertNull(ContactPhotoBytes.read(source, "content://x/photo", 7L) { logs += it })
        assertEquals(2, logs.size)
        assertTrue(logs[1].contains("IllegalStateException"))
    }

    @Test
    fun `the cache key is the number, else the contact name`() {
        assertEquals("+972500000000", ContactPhotos.keyOf("+972500000000", "Dana"))
        assertEquals("name:Dana", ContactPhotos.keyOf(null, "Dana"))
        assertEquals("name:Dana", ContactPhotos.keyOf(" ", "Dana"))
        assertNull(ContactPhotos.keyOf(null, null))
        assertNull(ContactPhotos.keyOf(null, " "))
    }
}
