/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.ui.common

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.provider.ContactsContract
import com.baba.callvault.data.recordings.ContactsChanges
import com.baba.callvault.system.permissions.PermissionChecks
import com.baba.callvault.utils.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * Contact photo and contact link for one phone number, for the recording card (BabApps item 137).
 *
 * The list can hold thousands of rows, so this never touches the contacts provider on the main
 * thread, asks it at most two questions at a time, and remembers every answer — including "no
 * contact" and "no photo" — in a memory cache bounded by bytes. A row scrolled off screen cancels its
 * lookup before it starts (the caller is a cancellable produceState), so fast scrolling through a long
 * library queues nothing.
 *
 * An answer given while READ_CONTACTS was missing is NOT cached: granting the permission afterwards
 * must show photos without restarting the app.
 */
object ContactPhotos {

    /** What the contacts app knows about a number. */
    class Info(
        /** The contact's thumbnail, or null when the contact has no photo. */
        val photo: Bitmap?,
        /** The contact's lookup URI, to open it; null when the number is in nobody's contacts. */
        val contactUri: Uri?,
        /** False for an answer that must not be remembered (the photo could not be decoded): the next look asks again. */
        internal val keep: Boolean = true,
    )

    private const val TAG = "CV:ContactPhotos"

    private val NO_CONTACT = Info(null, null)

    /** About 6 MB of thumbnails: roughly 150 photos at the usual 96 px, dropped oldest-first. */
    private val cache = ByteLruCache<Info>(6 * 1024 * 1024) { (it.photo?.allocationByteCount ?: 0) + 256 }

    /**
     * A small byte-bounded LRU. Not android.util.LruCache, whose stub does nothing in a unit test, so the
     * C149 behaviour could not be tested.
     */
    private class ByteLruCache<V : Any>(private val maxBytes: Int, private val sizeOf: (V) -> Int) {
        private val map = LinkedHashMap<String, V>(16, 0.75f, true)
        private var bytes = 0

        @Synchronized fun get(key: String): V? = map[key]

        @Synchronized fun put(key: String, value: V) {
            map.put(key, value)?.let { bytes -= sizeOf(it) }
            bytes += sizeOf(value)
            val it = map.entries.iterator()
            while (bytes > maxBytes && it.hasNext()) {
                val eldest = it.next()
                bytes -= sizeOf(eldest.value)
                it.remove()
            }
        }

        @Synchronized fun evictAll() {
            map.clear()
            bytes = 0
        }
    }

    private val gate = Semaphore(2)

    /** The contacts version the cache was filled under; a change drops everything in it (C149). */
    private var cacheVersion = ContactsChanges.version.value

    /**
     * The number found for a recording named without one, by recording name ([ContactNumberSources]); "" when none was
     * found. Dropped with the photo cache when the address book changes.
     */
    private val numbers = object : LinkedHashMap<String, String>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, String>?) = size > MAX_NUMBERS
    }
    private const val MAX_NUMBERS = 2000
    private const val NO_NUMBER = ""

    /** One card's question: its file name, the number in it (if any), its contact name, and its call facts. */
    class Request(
        val recordingName: String,
        val number: String?,
        val contactName: String?,
        val recording: ContactNumberSources.Recording,
    )

    private fun dropIfContactsChanged() {
        val now = ContactsChanges.version.value
        synchronized(cache) {
            if (now != cacheVersion) {
                cache.evictAll()
                synchronized(numbers) { numbers.clear() }
                cacheVersion = now
            }
        }
    }

    private const val NAME_KEY_PREFIX = "name:"

    /**
     * The cache key for a recording: its number, else its contact name. A saved contact's recording is often named
     * by the contact alone ("{date}_in_{name}"), with no number in it, so looking photos up only by number showed
     * the initial on every such card (2.5.2, proven on the OP12: almost every recording name had no number).
     */
    fun keyOf(number: String?, contactName: String?): String? = when {
        !number.isNullOrBlank() -> number
        !contactName.isNullOrBlank() -> NAME_KEY_PREFIX + contactName
        else -> null
    }

    /** The key for [request] from what is already known, or null when its number has not been resolved yet. */
    private fun knownKey(request: Request): String? {
        if (!request.number.isNullOrBlank()) return request.number
        val found = synchronized(numbers) { numbers[request.recordingName] } ?: return null
        return keyOf(found.ifEmpty { null }, request.contactName)
    }

    /** The cached answer for a card, or null when it has not been looked up yet. Cheap; any thread. */
    fun peek(request: Request): Info? = knownKey(request)?.let { peek(it) }

    /**
     * Looks a card's contact up (off the main thread): by number, finding the number first when the file name has
     * none (details file, then call log; [ContactNumberSources]), and by contact name only when no number exists.
     */
    suspend fun load(context: Context, request: Request): Info {
        dropIfContactsChanged()
        knownKey(request)?.let { key -> return load(context, key) }
        val app = context.applicationContext
        val found = gate.withPermit {
            withContext(Dispatchers.IO) { ContactNumberSources.resolve(app, request.number, request.recording) }
        }
        synchronized(numbers) { numbers[request.recordingName] = found ?: NO_NUMBER }
        val key = keyOf(found, request.contactName) ?: return NO_CONTACT
        return load(context, key)
    }

    /** The cached answer, or null when this key ([keyOf]) has not been looked up yet. Cheap; any thread. */
    fun peek(key: String): Info? {
        dropIfContactsChanged()
        return cache.get(key)
    }

    /** Looks the key ([keyOf]) up (off the main thread) unless it is cached. Never throws. */
    suspend fun load(context: Context, key: String): Info {
        dropIfContactsChanged()
        cache.get(key)?.let { return it }
        val app = context.applicationContext
        if (!PermissionChecks.hasContactsPermission(app)) return NO_CONTACT
        ContactsChanges.ensureRegistered(app)
        return gate.withPermit {
            withContext(Dispatchers.IO) { resolve(key) { query(app, key) } }
        }
    }

    /**
     * The answer for [number], remembered unless [lookup] failed (returned null): a lookup that threw must
     * not be remembered as "no contact", or the photo would never appear for the life of the process (C149).
     */
    internal fun resolve(number: String, lookup: () -> Info?): Info {
        cache.get(number)?.let { return it }
        val version = ContactsChanges.version.value
        val found = lookup() ?: return NO_CONTACT
        // A contact change while the query ran makes this answer possibly stale: use it, do not keep it.
        if (found.keep && version == ContactsChanges.version.value) cache.put(number, found)
        return found
    }

    internal fun clearForTest() {
        cache.evictAll()
        synchronized(numbers) { numbers.clear() }
    }

    private fun query(context: Context, key: String): Info? = try {
        val row = if (key.startsWith(NAME_KEY_PREFIX)) {
            byName(context, key.removePrefix(NAME_KEY_PREFIX))
        } else {
            byNumber(context, key)
        }
        row?.let { toInfo(context, it) } ?: NO_CONTACT
    } catch (e: Exception) {
        // Not remembered (see [resolve]); the next look at this row asks again.
        AppLogger.w(TAG, "Contact photo lookup failed; not remembered: ${e.javaClass.name}")
        null
    }

    private class Row(val id: Long, val lookupKey: String?, val thumbnailUri: String?)

    private fun byNumber(context: Context, number: String): Row? {
        val uri = Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(number))
        val projection = arrayOf(
            ContactsContract.PhoneLookup._ID,
            ContactsContract.PhoneLookup.LOOKUP_KEY,
            ContactsContract.PhoneLookup.PHOTO_THUMBNAIL_URI,
        )
        return context.contentResolver.query(uri, projection, null, null, null)?.use { c ->
            if (c.moveToFirst()) Row(c.getLong(0), c.getString(1), c.getString(2)) else null
        }
    }

    /**
     * The one contact whose display name is exactly [name]; none when no contact or several share it. Reached only when
     * no number exists for the recording (none in its name, details file or call log), so a shared name shows the initial.
     */
    private fun byName(context: Context, name: String): Row? {
        val projection = arrayOf(
            ContactsContract.Contacts._ID,
            ContactsContract.Contacts.LOOKUP_KEY,
            ContactsContract.Contacts.PHOTO_THUMBNAIL_URI,
        )
        return context.contentResolver.query(
            ContactsContract.Contacts.CONTENT_URI, projection,
            "${ContactsContract.Contacts.DISPLAY_NAME} = ?", arrayOf(name), null
        )?.use { c ->
            if (c.count != 1 || !c.moveToFirst()) null else Row(c.getLong(0), c.getString(1), c.getString(2))
        }
    }

    private fun toInfo(context: Context, row: Row): Info {
        val contactUri = row.lookupKey?.let { ContactsContract.Contacts.getLookupUri(row.id, it) }
        val source = ContactPhotoBytes.ResolverSource(context.contentResolver)
        val bytes = ContactPhotoBytes.read(source, row.thumbnailUri, row.id) { AppLogger.w(TAG, it) }
            ?: return Info(null, contactUri, keep = row.thumbnailUri == null)
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        if (bitmap == null) AppLogger.w(TAG, "Contact photo could not be decoded (${bytes.size} bytes); not remembered")
        // A photo that is there but could not be read or decoded is not remembered as "no photo".
        return Info(bitmap, contactUri, keep = bitmap != null)
    }
}
