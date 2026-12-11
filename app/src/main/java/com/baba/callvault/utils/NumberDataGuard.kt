/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.utils

import com.google.i18n.phonenumbers.MetadataLoader
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

/**
 * Keeps libphonenumber from reading its data files on a thread that must not do I/O (G03-B r2, Kotlin M1).
 *
 * libphonenumber loads each region's data lazily, from the app's assets, the first time a number touches that region.
 * The app-call start check runs on the main thread, so a cold region there meant a disk read and a proto parse on the
 * call path. Code on such a thread runs the matcher inside [withoutLoading]: a load attempted there throws
 * [ColdNumberData] instead of reading, [NumberMatch] answers UNSURE (record) for it, and the file is queued for the IO
 * warm-up ([NumberDataWarmup]). Only this thread-local flag decides; other callers (which may load on any thread today)
 * are not affected.
 *
 * libphonenumber does not remember a failed load (its bootstrapping guard records a file only after reading it), so
 * the same file loads normally later, where loading is allowed.
 */
object NumberDataGuard {

    /** Thrown by the loader on a no-load thread. Not an IllegalStateException, so the library passes it through as is. */
    class ColdNumberData(file: String) : RuntimeException("number data not loaded: $file")

    private val noLoad = ThreadLocal<Boolean>()
    private val coldFiles: MutableSet<String> = ConcurrentHashMap.newKeySet()

    /** The asset loader for [com.google.i18n.phonenumbers.PhoneNumberUtil.createInstance]; [open] gets the file name. */
    fun loader(open: (String) -> InputStream): MetadataLoader = MetadataLoader { path ->
        val file = path.substringAfterLast('/')
        if (noLoad.get() == true) {
            coldFiles += file
            throw ColdNumberData(file)
        }
        open(file)
    }

    /** Runs [block] with loading forbidden on this thread; restores the previous setting afterwards. */
    fun <T> withoutLoading(block: () -> T): T {
        val previous = noLoad.get()
        noLoad.set(true)
        try {
            return block()
        } finally {
            if (previous == null) noLoad.remove() else noLoad.set(previous)
        }
    }

    /** Whether [t] (or a cause) is a refused load. */
    fun isCold(t: Throwable): Boolean = generateSequence(t) { it.cause }.take(MAX_CAUSES).any { it is ColdNumberData }

    /** The files a refused load asked for since the last call, for the warm-up to read. */
    fun drainCold(): Set<String> {
        val out = coldFiles.toSet()
        coldFiles.removeAll(out)
        return out
    }

    /** Whether any refused load is waiting for the warm-up. */
    fun hasCold(): Boolean = coldFiles.isNotEmpty()

    private const val MAX_CAUSES = 8
}
