/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.ContentResolver
import android.content.ContentUris
import android.net.Uri
import android.provider.ContactsContract

/**
 * Reads a contact's photo bytes, falling back when one way fails: the thumbnail URI first, then
 * openContactPhotoInputStream, then the Photo.PHOTO blob. Each failure is reported to [log] with its exception
 * class, never the number. Null when the contact has no photo or every way failed.
 */
internal object ContactPhotoBytes {

    interface Source {
        fun openThumbnail(uri: String): ByteArray?
        fun openContactPhoto(contactId: Long): ByteArray?
        fun photoBlob(contactId: Long): ByteArray?
    }

    fun read(source: Source, thumbnailUri: String?, contactId: Long, log: (String) -> Unit): ByteArray? {
        // The provider sets the thumbnail URI exactly when the contact has a photo; without it there is nothing to read.
        if (thumbnailUri == null) return null
        val steps = listOf<Pair<String, () -> ByteArray?>>(
            "thumbnail" to { source.openThumbnail(thumbnailUri) },
            "openContactPhotoInputStream" to { source.openContactPhoto(contactId) },
            "Photo.PHOTO" to { source.photoBlob(contactId) },
        )
        for ((name, step) in steps) {
            val bytes = try {
                step()
            } catch (e: Exception) {
                log("Contact photo via $name failed: ${e.javaClass.name}")
                null
            }
            if (bytes != null && bytes.isNotEmpty()) return bytes
        }
        return null
    }

    /** The real [Source] over a [ContentResolver]. */
    class ResolverSource(private val resolver: ContentResolver) : Source {
        override fun openThumbnail(uri: String): ByteArray? =
            resolver.openInputStream(Uri.parse(uri))?.use { it.readBytes() }

        override fun openContactPhoto(contactId: Long): ByteArray? =
            ContactsContract.Contacts.openContactPhotoInputStream(resolver, contactUri(contactId), false)
                ?.use { it.readBytes() }

        override fun photoBlob(contactId: Long): ByteArray? {
            val uri = Uri.withAppendedPath(contactUri(contactId), ContactsContract.Contacts.Photo.CONTENT_DIRECTORY)
            return resolver.query(uri, arrayOf(ContactsContract.Contacts.Photo.PHOTO), null, null, null)?.use { c ->
                if (c.moveToFirst()) c.getBlob(0) else null
            }
        }

        private fun contactUri(contactId: Long) = ContentUris.withAppendedId(ContactsContract.Contacts.CONTENT_URI, contactId)
    }
}
