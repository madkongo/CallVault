/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import java.util.UUID

/**
 * A publish's resume token (G16 §2.4 step 1, r3 N2): written into the private file's note through [StagedPublish.Request.onCreated]
 * and [StagedPublish.Request.onRenamed], so a later attempt (the rescue, the waiting publisher, G02-E) can tell its own earlier save
 * from someone else's file. Its own keys, apart from G02-E's repair publish keys, so the two never overwrite each other.
 */
data class PublishToken(val publishId: String, val stagingUri: String?, val finalUri: String?, val expectedSize: Long) {

    fun fields(): Map<String, String?> =
        mapOf(KEY_ID to publishId, KEY_STAGING to stagingUri, KEY_FINAL to finalUri, KEY_SIZE to expectedSize.toString())

    companion object {
        const val KEY_ID = "stagePublish"
        const val KEY_STAGING = "stagePublishUri"
        const val KEY_FINAL = "stagePublishFinal"
        const val KEY_SIZE = "stagePublishSize"

        /** The token in a note's fields, or null when the note holds none (a first attempt). */
        fun from(fields: Map<String, String>?): PublishToken? {
            val f = fields ?: return null
            val id = f[KEY_ID]?.takeIf { it.isNotBlank() } ?: return null
            val size = f[KEY_SIZE]?.toLongOrNull() ?: return null
            return PublishToken(id, f[KEY_STAGING]?.takeIf { it.isNotBlank() }, f[KEY_FINAL]?.takeIf { it.isNotBlank() }, size)
        }
    }
}

/**
 * Publish through a hidden staging name, then rename (G16 §2.4, #346, M10; T12). Pure over [Saf] and [Reg], so every row of T12
 * runs on the JVM against a fake provider.
 *
 * - The bytes go into `.<base>.cvpart.<ext>` with the real mime: hidden (MediaProvider skips it, so nothing scans a growing or empty
 *   file), and the marker sits before the extension, so no provider appends one of its own. Then one rename to the final name.
 * - A first attempt (no token) never adopts anything: a name that is taken gets the provider's next free name, as today.
 * - A resume adopts only its own earlier save: the token's final or staging URI, or (when the staging URI no longer resolves) the
 *   target name or a numbered one, AND the expected size, AND the private copy's content key. Anything else is a mismatch: the
 *   private copy is kept and published under the next free name. Nothing here ever deletes a document that is not ours by URI.
 * - Every staging document is in the [Reg] from `onCreated` (before a byte is written) until the rename gave the final URI or the
 *   document was deleted by that URI: a killed publish leaves a row the leftover sweep (T13) can judge, found by URI, never by a
 *   listing (the external-storage provider hides dot-files from listings).
 */
class StagedPublish(
    private val saf: Saf,
    private val register: Reg,
    private val log: (String) -> Unit,
    /** Debug hook `g16_crash_after_rename`: a crash right after the rename, before the caller has the URI. */
    private val crashAfterRename: () -> Boolean = { false },
) {

    /** The folder's documents. A throw is UNKNOWN, never "absent". */
    interface Saf {
        /** Creates [name] with [mime]; null or a throw when the provider refuses it. */
        fun create(name: String, mime: String): String?
        /** Writes the private file into [uri]; true when every byte was written. */
        fun write(uri: String): Boolean
        /** Renames [uri]; the new URI, or null when refused. May throw after the rename happened. */
        fun rename(uri: String, name: String): String?
        /** The document at [uri], or null when it no longer resolves. Throws when the provider cannot say. */
        fun query(uri: String): Doc?
        /** The content key (G01 `contentKey`) of [uri] at [size]; null when it cannot be read. */
        fun contentKey(uri: String, size: Long): String?
        /** The document called [name] in the folder, by document id first and a listing only as a fallback; null when none. */
        fun findByName(name: String): String?
        fun delete(uri: String): Boolean
    }

    data class Doc(val name: String, val mime: String?, val size: Long)

    interface Reg {
        fun add(row: StagingRegister.Row): Boolean
        fun remove(uri: String): Boolean
        fun find(uri: String): StagingRegister.Row?
    }

    data class Request(
        val folder: String,
        val fileName: String,
        val mime: String,
        val expectedSize: Long,
        val privatePath: String,
        /** The private copy's content key, read only on the resume and error paths; null when it cannot be read. */
        val privateKey: () -> String?,
        val caller: StagingRegister.Caller,
        val token: PublishToken?,
        val nowMs: Long,
        val mergeInputs: List<String> = emptyList(),
        val onCreated: (PublishToken) -> Unit = {},
        val onRenamed: (PublishToken) -> Unit = {},
    )

    /** The document holding the call: its URI, the name the provider gave, the mime to use downstream, and whether it was adopted. */
    data class Result(val uri: String, val name: String, val mime: String, val adopted: Boolean)

    private sealed interface Resume {
        data class Adopted(val result: Result) : Resume
        data object Unknown : Resume
        data object Mismatch : Resume
    }

    fun publish(r: Request): Result? {
        val publishId = r.token?.publishId ?: UUID.randomUUID().toString()
        val privateKey = lazy { runCatching { r.privateKey() }.getOrNull() }
        if (r.token != null) {
            when (val resumed = resume(r, r.token, privateKey)) {
                is Resume.Adopted -> return resumed.result
                Resume.Unknown -> {
                    log("publish: resume could not read the earlier save; kept for later")
                    return null
                }
                Resume.Mismatch -> log("publish: resume found no matching earlier save")
            }
        }
        val stagingName = RecordingNames.hiddenStagingName(r.fileName)
        ownLeftover(r, stagingName, publishId, privateKey)?.let { return it }
        val staged = runCatching { saf.create(stagingName, r.mime) }.getOrNull()
        if (staged == null) {
            log("publish: direct (provider refused a staging name)")
            return direct(r)
        }
        val token = PublishToken(publishId, staged, null, r.expectedSize)
        val row = StagingRegister.Row(staged, r.folder, r.nowMs, r.caller, publishId, r.fileName, r.expectedSize, r.privatePath, r.mergeInputs)
        if (!runCatching { register.add(row) }.getOrDefault(false)) log("publish: staging register write failed")
        runCatching { r.onCreated(token) }.onFailure { log("publish: the token could not be written (${it.javaClass.simpleName})") }
        if (!runCatching { saf.write(staged) }.getOrDefault(false)) {
            deleteOwn(staged)
            return null
        }
        val renamed = try {
            saf.rename(staged, r.fileName)
        } catch (e: Exception) {
            return afterRenameThrew(r, token, privateKey)
        }
        if (renamed == null) {
            deleteOwn(staged)
            log("publish: direct (provider refused the rename)")
            return direct(r)
        }
        return finish(r, token, renamed, adopted = false)
    }

    /** The resume rules of step 1. */
    private fun resume(r: Request, t: PublishToken, key: Lazy<String?>): Resume {
        try {
            t.finalUri?.let { uri ->
                val doc = saf.query(uri)
                if (doc != null && matches(uri, doc, r, key)) return Resume.Adopted(adopt(r, t, uri, doc))
            }
            t.stagingUri?.let { uri ->
                val doc = saf.query(uri)
                when {
                    doc == null -> Unit // renamed on a path-id provider, or gone: look at the name family below
                    RecordingNames.isHiddenStaging(doc.name) -> {
                        if (matches(uri, doc, r, key)) {
                            // Our own complete staging document: finish its rename (M10c), never upload it again.
                            val renamed = try {
                                saf.rename(uri, r.fileName)
                            } catch (e: Exception) {
                                return afterRenameThrew(r, t, key)?.let { Resume.Adopted(it) } ?: Resume.Unknown
                            } ?: return Resume.Mismatch.also { deleteOwn(uri) }
                            return Resume.Adopted(finish(r, t, renamed, adopted = true))
                        }
                        deleteOwn(uri) // ours by the token, incomplete or different: by that exact URI only
                        return Resume.Mismatch
                    }
                    matches(uri, doc, r, key) -> return Resume.Adopted(adopt(r, t, uri, doc))
                    else -> return Resume.Mismatch
                }
            }
            return familyMatch(r, key)?.let { (uri, doc) -> Resume.Adopted(adopt(r, t, uri, doc)) } ?: Resume.Mismatch
        } catch (e: Exception) {
            return Resume.Unknown
        }
    }

    /** The target name and its numbered variants: a document of the expected size whose content key is the private copy's. */
    private fun familyMatch(r: Request, key: Lazy<String?>): Pair<String, Doc>? {
        for (candidate in WaitingPublisher.candidates(r.fileName)) {
            val uri = saf.findByName(candidate) ?: return null
            val doc = saf.query(uri) ?: continue
            if (matches(uri, doc, r, key)) return uri to doc
        }
        return null
    }

    private fun matches(uri: String, doc: Doc, r: Request, key: Lazy<String?>): Boolean {
        if (doc.size != r.expectedSize || r.expectedSize <= 0L) return false
        val ours = key.value ?: return false
        return runCatching { saf.contentKey(uri, doc.size) }.getOrNull() == ours
    }

    private fun adopt(r: Request, t: PublishToken, uri: String, doc: Doc): Result {
        log("publish: adopted an earlier save")
        runCatching { r.onRenamed(t.copy(finalUri = uri)) }
        t.stagingUri?.let { runCatching { register.remove(it) } }
        return Result(uri, doc.name, knownMime(doc, r), adopted = true)
    }

    /**
     * Step 2: our own leftover at this staging name, found by document id. Ours only when the register holds its URI; then, if it is
     * a copy of THIS private file: complete with our content key → finish its rename; incomplete → delete by its URI. Anything else
     * is left for the sweep (T13), and the new create takes the provider's next name.
     */
    private fun ownLeftover(r: Request, stagingName: String, publishId: String, key: Lazy<String?>): Result? {
        val uri = runCatching { saf.findByName(stagingName) }.getOrNull() ?: return null
        val row = runCatching { register.find(uri) }.getOrNull() ?: return null
        if (row.privatePath != r.privatePath) return null
        val doc = runCatching { saf.query(uri) }.getOrElse { return null } ?: return null.also { runCatching { register.remove(uri) } }
        if (matches(uri, doc, r, key)) {
            val token = PublishToken(row.publishId, uri, null, r.expectedSize)
            val renamed = try {
                saf.rename(uri, r.fileName)
            } catch (e: Exception) {
                return afterRenameThrew(r, token, key)
            } ?: return null
            return finish(r, token, renamed, adopted = true)
        }
        if (doc.size < r.expectedSize) deleteOwn(uri)
        return null
    }

    /** T12 "rename happened but threw" and "rename refused", told apart by reading the staging URI again. */
    private fun afterRenameThrew(r: Request, token: PublishToken, key: Lazy<String?>): Result? {
        val staged = token.stagingUri ?: return direct(r)
        val doc = try {
            saf.query(staged)
        } catch (e: Exception) {
            log("publish: rename outcome unknown; the private copy is kept")
            return null
        }
        return when {
            doc == null -> {
                // A path-id provider renamed it (the old URI no longer resolves). This attempt's own name family, size + key.
                runCatching { register.remove(staged) }
                val found = try { familyMatch(r, key) } catch (e: Exception) { return null }
                found?.let { (uri, d) -> adopt(r, token, uri, d) } ?: direct(r)
            }
            RecordingNames.isHiddenStaging(doc.name) -> {
                deleteOwn(staged)
                log("publish: direct (provider refused the rename)")
                direct(r)
            }
            matches(staged, doc, r, key) -> finish(r, token, staged, adopted = false)
            else -> {
                deleteOwn(staged)
                direct(r)
            }
        }
    }

    private fun finish(r: Request, token: PublishToken, renamed: String, adopted: Boolean): Result {
        check(!crashAfterRename()) { "debug fault g16_crash_after_rename" }
        val doc = runCatching { saf.query(renamed) }.getOrNull()
        val mime = doc?.let { knownMime(it, r) } ?: r.mime
        runCatching { r.onRenamed(token.copy(finalUri = renamed)) }
        token.stagingUri?.let { runCatching { register.remove(it) } }
        return Result(renamed, doc?.name?.takeIf { it.isNotBlank() } ?: r.fileName, mime, adopted)
    }

    /** The provider's type after the rename, or the known one when it does not say audio (H-13). */
    private fun knownMime(doc: Doc, r: Request): String {
        val reported = doc.mime
        if (reported != null && reported.startsWith("audio/")) return reported
        log("publish: provider reports ${reported ?: "no type"} after rename")
        return r.mime
    }

    /** Today's path: create the final name and write it. */
    private fun direct(r: Request): Result? {
        val uri = runCatching { saf.create(r.fileName, r.mime) }.getOrNull() ?: return null
        if (!runCatching { saf.write(uri) }.getOrDefault(false)) {
            runCatching { saf.delete(uri) }
            return null
        }
        val doc = runCatching { saf.query(uri) }.getOrNull()
        return Result(uri, doc?.name?.takeIf { it.isNotBlank() } ?: r.fileName, doc?.let { knownMime(it, r) } ?: r.mime, adopted = false)
    }

    /** Deletes our own staging document by its exact URI; its row goes only once it is gone. */
    private fun deleteOwn(uri: String) {
        if (runCatching { saf.delete(uri) }.getOrDefault(false)) runCatching { register.remove(uri) }
    }
}
