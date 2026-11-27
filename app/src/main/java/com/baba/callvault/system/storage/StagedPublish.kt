/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap

/**
 * A publish's resume token (G16 §2.4 step 1, r3 N2): written into the private file's note through [StagedPublish.Request.onCreated]
 * and [StagedPublish.Request.onRenamed], so a later attempt (the rescue, the waiting publisher) can tell its own earlier save from
 * someone else's file. Its own keys, apart from G02-E's repair publish keys, so the two never overwrite each other.
 */
data class PublishToken(val publishId: String, val stagingUri: String?, val finalUri: String?, val expectedSize: Long) {

    fun fields(): Map<String, String?> =
        mapOf(KEY_ID to publishId, KEY_STAGING to stagingUri, KEY_FINAL to finalUri, KEY_SIZE to expectedSize.toString())

    companion object {
        const val KEY_ID = "stagePublish"
        const val KEY_STAGING = "stagePublishUri"
        const val KEY_FINAL = "stagePublishFinal"
        const val KEY_SIZE = "stagePublishSize"

        /** How many times a resume found the earlier save's content key unreadable (round 2: at most [MAX_KEY_FAILURES]). */
        const val KEY_KEY_FAILURES = "stagePublishKeyFails"

        /** The token in a note's fields, or null when the note holds none (a first attempt). */
        fun from(fields: Map<String, String>?): PublishToken? {
            val f = fields ?: return null
            val id = f[KEY_ID]?.takeIf { it.isNotBlank() } ?: return null
            val size = f[KEY_SIZE]?.toLongOrNull() ?: return null
            return PublishToken(id, f[KEY_STAGING]?.takeIf { it.isNotBlank() }, f[KEY_FINAL]?.takeIf { it.isNotBlank() }, size)
        }

        /** After this many unreadable content keys a resume stops reading: the private copy stays and is never published twice. */
        const val MAX_KEY_FAILURES = 3
    }
}

/**
 * Publish through a hidden staging name, then rename (G16 §2.4, #346, M10; T12; round 2). Pure over [Saf] and [Reg], so every row
 * runs on the JVM against a fake provider.
 *
 * - The bytes go into `.<base>.cvpart.<ext>` with the real mime (hidden: MediaProvider skips it; the marker before the extension),
 *   then one rename to the final name.
 * - The register row is written BEFORE the create ([StagingRegister.State.CREATING]), so even a late or killed create is tracked;
 *   a register that cannot be written means UNKNOWN and nothing is created.
 * - Every provider call is bounded by the [Saf] (round 2, M1). A timeout ([Unknown]) keeps the private copy and the registered
 *   hidden part and returns null. It never falls back to the direct path and never deletes after a write that may still be running.
 * - Our own earlier staging document is found from the register by this private file (round 2, H1): a handle, never a name search.
 * - A first attempt never adopts. A resume adopts only its own earlier save: the token's final or staging URI, or (when the staging
 *   URI no longer resolves) a name-family candidate, AND the expected size, AND the private copy's content key. An unreadable key is
 *   UNKNOWN (retry), never a mismatch that would publish a duplicate.
 */
class StagedPublish(
    private val saf: Saf,
    private val register: Reg,
    private val log: (String) -> Unit,
    /** Debug hook `g16_crash_after_rename`: a crash right after the rename, before the caller has the URI. */
    private val crashAfterRename: () -> Boolean = { false },
) {

    /** A provider call that timed out, was busy or could not run: UNKNOWN, never "absent" or "refused". */
    class Unknown(why: String) : Exception(why)

    enum class Write { OK, FAILED, STOPPED }

    /** The folder's documents. Every call is bounded; a timeout throws [Unknown]. */
    interface Saf {
        /** Whether a child's document id is its parent's plus `/name` (ExternalStorageProvider), so a name is one direct query. */
        val pathIds: Boolean
        /** Creates [name] with [mime]; null when the provider refuses it. */
        fun create(name: String, mime: String): String?
        /** Writes the private file into [uri]; [Write.STOPPED] when the caller's stop (a call starting) ended it. */
        fun write(uri: String): Write
        /** Whether a timed-out write of [publishId] still holds its slot (its late bytes may still be landing). */
        fun writeRunning(publishId: String): Boolean
        /** Renames [uri]; the new URI, or null when refused. A provider exception (not a timeout) may come after the rename happened. */
        fun rename(uri: String, name: String): String?
        /** The document at [uri], or null when it no longer resolves. Throws when the provider cannot say. */
        fun query(uri: String): Doc?
        /** The content key (G01 `contentKey`) of [uri] at [size]; null when it cannot be read. */
        fun contentKey(uri: String, size: Long): String?
        /** The document called [name], or null when there is none. Throws when the provider cannot say (never "not found"). */
        fun findByName(name: String): String?
        fun delete(uri: String): Boolean
    }

    data class Doc(val name: String, val mime: String?, val size: Long)

    interface Reg {
        /** Writes [row]; false when it is not on disk (UNKNOWN). */
        fun put(row: StagingRegister.Row): Boolean
        fun stage(publishId: String, uri: String): Boolean
        fun remove(publishId: String): Boolean
        /** Every row, or null when the register cannot be read (UNKNOWN). */
        fun all(): List<StagingRegister.Row>?
    }

    data class Request(
        val folder: String,
        val fileName: String,
        val mime: String,
        val expectedSize: Long,
        val privatePath: String,
        /** The private copy's content key, read only when an earlier save must be recognised; null when it cannot be read. */
        val privateKey: () -> String?,
        val caller: StagingRegister.Caller,
        val token: PublishToken?,
        val nowMs: Long,
        val mergeInputs: List<String> = emptyList(),
        /** The publish id to use (G02-E's repair passes its repair id); a token's or a new one otherwise. */
        val publishId: String? = null,
        /** How many times a resume already found the content key unreadable. */
        val keyFailures: Int = 0,
        val onKeyUnknown: () -> Unit = {},
        val onCreated: (PublishToken) -> Unit = {},
        val onRenamed: (PublishToken) -> Unit = {},
    )

    /** The document holding the call: its URI, the name the provider gave, the mime to use downstream, and whether it was adopted. */
    data class Result(val uri: String, val name: String, val mime: String, val adopted: Boolean)

    /** A step's outcome: a result, keep everything and retry later ([Keep]), or go on. */
    private sealed interface Step {
        data class Done(val result: Result) : Step
        data class Keep(val why: String) : Step
        data object Next : Step
    }

    fun publish(r: Request): Result? {
        val publishId = r.publishId ?: r.token?.publishId ?: UUID.randomUUID().toString()
        LIVE.add(publishId)
        try {
            return when (val s = steps(r, publishId)) {
                is Step.Done -> s.result
                is Step.Keep -> { log("publish: ${s.why}; the private copy is kept for a later try"); null }
                Step.Next -> null
            }
        } finally {
            LIVE.remove(publishId)
        }
    }

    private fun steps(r: Request, publishId: String): Step {
        val key = lazy { runCatching { r.privateKey() }.getOrNull() }
        if (r.token != null) {
            if (r.keyFailures >= PublishToken.MAX_KEY_FAILURES) return Step.Keep("an earlier save cannot be read back to compare it")
            when (val s = resume(r, r.token, publishId, key)) {
                Step.Next -> log("publish: resume found no matching earlier save")
                else -> return s
            }
        }
        val all = register.all() ?: return Step.Keep("the staging register cannot be read")
        // Only earlier publishes of THIS private file: another file's leftover is the sweep's to judge, never touched here.
        for (row in all.filter { it.privatePath == r.privatePath }) {
            when (val s = ownRow(r, row, publishId, key)) {
                Step.Next -> Unit
                else -> return s
            }
        }
        return fresh(r, publishId)
    }

    private fun fresh(r: Request, publishId: String): Step {
        val stagingName = RecordingNames.hiddenStagingName(r.fileName)
        val row = StagingRegister.Row(
            publishId, StagingRegister.State.CREATING, null, stagingName, r.folder, r.nowMs, r.caller, r.fileName, r.expectedSize,
            r.privatePath, r.mergeInputs,
        )
        if (!runCatching { register.put(row) }.getOrDefault(false)) return Step.Keep("staging register write failed")
        val staged = try {
            saf.create(stagingName, r.mime)
        } catch (e: Unknown) {
            return Step.Keep("the staging create did not answer in time") // the CREATING row stays: a late create is still found
        } catch (e: Exception) {
            null
        }
        if (staged == null) {
            runCatching { register.remove(publishId) }
            log("publish: direct (provider refused a staging name)")
            return direct(r)
        }
        if (!runCatching { register.stage(publishId, staged) }.getOrDefault(false)) log("publish: staging register update failed")
        val token = PublishToken(publishId, staged, null, r.expectedSize)
        runCatching { r.onCreated(token) }.onFailure { log("publish: the token could not be written (${it.javaClass.simpleName})") }
        when (writeOf(staged)) {
            null -> return Step.Keep("the copy did not finish in time") // no delete: the late write may still be running
            Write.STOPPED -> return Step.Keep("the copy stopped for a call")
            Write.FAILED -> { deleteOwn(publishId, staged); return Step.Keep("the copy failed") }
            Write.OK -> Unit
        }
        val renamed = try {
            saf.rename(staged, r.fileName)
        } catch (e: Unknown) {
            return Step.Keep("the rename did not answer in time") // the token and the row let a resume adopt a late rename
        } catch (e: Exception) {
            return afterRenameThrew(r, token, lazy { runCatching { r.privateKey() }.getOrNull() })
        }
        if (renamed == null) {
            deleteOwn(publishId, staged)
            log("publish: direct (provider refused the rename)")
            return direct(r)
        }
        return Step.Done(finish(r, token, renamed, adopted = false))
    }

    private fun writeOf(uri: String): Write? = try {
        saf.write(uri)
    } catch (e: Unknown) {
        null
    } catch (e: Exception) {
        Write.FAILED
    }

    /** The resume rules of step 1. */
    private fun resume(r: Request, t: PublishToken, publishId: String, key: Lazy<String?>): Step {
        try {
            if (saf.writeRunning(publishId)) return Step.Keep("an earlier copy of this call is still being written")
            t.finalUri?.let { uri ->
                val doc = saf.query(uri)
                if (doc != null) when (matches(uri, doc, r, key)) {
                    true -> return Step.Done(adopt(r, t, uri, doc))
                    null -> return keyUnknown(r)
                    false -> Unit
                }
            }
            t.stagingUri?.let { uri ->
                val doc = saf.query(uri)
                when {
                    doc == null -> Unit // renamed on a path-id provider, or gone: look at the name family below
                    RecordingNames.isHiddenStaging(doc.name) -> return finishOwnStaging(r, t, uri, doc, key)
                    else -> return when (matches(uri, doc, r, key)) {
                        true -> Step.Done(adopt(r, t, uri, doc))
                        null -> keyUnknown(r)
                        false -> Step.Next
                    }
                }
            }
            return familyMatch(r, t, key)
        } catch (e: Exception) {
            return Step.Keep("the earlier save could not be read")
        }
    }

    /** Our own complete staging document is renamed (never uploaded again); an incomplete one is deleted by its exact URI. */
    private fun finishOwnStaging(r: Request, t: PublishToken, uri: String, doc: Doc, key: Lazy<String?>): Step {
        if (doc.size < r.expectedSize) {
            deleteOwn(t.publishId, uri)
            return Step.Next
        }
        return when (matches(uri, doc, r, key)) {
            null -> keyUnknown(r)
            false -> Step.Next // ours by URI, other bytes: left for the sweep, a new copy is made under the next name
            true -> {
                val renamed = try {
                    saf.rename(uri, r.fileName)
                } catch (e: Unknown) {
                    return Step.Keep("the rename did not answer in time")
                } catch (e: Exception) {
                    return afterRenameThrew(r, t.copy(stagingUri = uri), key)
                } ?: return Step.Keep("the provider refused to rename an earlier save")
                Step.Done(finish(r, t.copy(stagingUri = uri), renamed, adopted = true))
            }
        }
    }

    /** Round 2, H1: an earlier publish of this same private file, found from its register row, never by a name search. */
    private fun ownRow(r: Request, row: StagingRegister.Row, publishId: String, key: Lazy<String?>): Step {
        if (row.publishId != publishId && row.publishId in LIVE) return Step.Keep("another save of this call is running")
        if (saf.writeRunning(row.publishId)) return Step.Keep("an earlier copy of this call is still being written")
        return try {
            val uri = row.uri ?: if (saf.pathIds) saf.findByName(row.hiddenName) else return Step.Next // the sweep looks for it
            if (uri == null) {
                runCatching { register.remove(row.publishId) } // a create that never happened (a direct, definite answer)
                return Step.Next
            }
            val doc = saf.query(uri)
            if (doc == null) {
                runCatching { register.remove(row.publishId) }
                return Step.Next
            }
            if (!RecordingNames.isHiddenStaging(doc.name)) return Step.Next
            finishOwnStaging(r, PublishToken(row.publishId, uri, null, row.expectedSize), uri, doc, key)
        } catch (e: Exception) {
            Step.Keep("an earlier copy of this call could not be read")
        }
    }

    /** The target name and its numbered variants: a document of the expected size whose content key is the private copy's. */
    private fun familyMatch(r: Request, t: PublishToken, key: Lazy<String?>): Step {
        for (candidate in WaitingPublisher.candidates(r.fileName)) {
            val uri = saf.findByName(candidate) ?: return Step.Next
            val doc = saf.query(uri) ?: continue
            when (matches(uri, doc, r, key)) {
                true -> return Step.Done(adopt(r, t, uri, doc))
                null -> return keyUnknown(r)
                false -> Unit
            }
        }
        return Step.Next
    }

    /** Size and content key; null when the key of either side cannot be read (UNKNOWN). */
    private fun matches(uri: String, doc: Doc, r: Request, key: Lazy<String?>): Boolean? {
        if (doc.size != r.expectedSize || r.expectedSize <= 0L) return false
        val ours = key.value ?: return null
        val theirs = try { saf.contentKey(uri, doc.size) } catch (e: Exception) { null } ?: return null
        return theirs == ours
    }

    private fun keyUnknown(r: Request): Step {
        runCatching { r.onKeyUnknown() }
        return Step.Keep("an earlier save's content key could not be read")
    }

    private fun adopt(r: Request, t: PublishToken, uri: String, doc: Doc): Result {
        log("publish: adopted an earlier save")
        runCatching { r.onRenamed(t.copy(finalUri = uri)) }
        runCatching { register.remove(t.publishId) }
        return Result(uri, doc.name, knownMime(doc, r), adopted = true)
    }

    /** T12 "rename happened but threw" and "rename refused", told apart by reading the staging URI again. */
    private fun afterRenameThrew(r: Request, token: PublishToken, key: Lazy<String?>): Step {
        val staged = token.stagingUri ?: return Step.Keep("the rename threw")
        val doc = try {
            saf.query(staged)
        } catch (e: Exception) {
            return Step.Keep("the rename outcome is unknown")
        }
        return when {
            // A path-id provider renamed it (the old URI no longer resolves): this attempt's own name family, size + key.
            doc == null -> try { familyMatch(r, token, key) } catch (e: Exception) { Step.Keep("the renamed save could not be found") }
                .let { if (it == Step.Next) Step.Keep("the renamed save could not be found") else it }
            RecordingNames.isHiddenStaging(doc.name) -> {
                deleteOwn(token.publishId, staged)
                log("publish: direct (provider refused the rename)")
                direct(r)
            }
            else -> when (matches(staged, doc, r, key)) {
                true -> Step.Done(finish(r, token, staged, adopted = false))
                null -> keyUnknown(r)
                false -> Step.Keep("the renamed save does not match")
            }
        }
    }

    private fun finish(r: Request, token: PublishToken, renamed: String, adopted: Boolean): Result {
        check(!crashAfterRename()) { "debug fault g16_crash_after_rename" }
        val doc = try { saf.query(renamed) } catch (e: Exception) { null }
        val mime = doc?.let { knownMime(it, r) } ?: r.mime
        runCatching { r.onRenamed(token.copy(finalUri = renamed)) }
        runCatching { register.remove(token.publishId) }
        return Result(renamed, doc?.name?.takeIf { it.isNotBlank() } ?: r.fileName, mime, adopted)
    }

    /** The provider's type after the rename, or the known one when it does not say audio (H-13). */
    private fun knownMime(doc: Doc, r: Request): String {
        val reported = doc.mime
        if (reported != null && reported.startsWith("audio/")) return reported
        log("publish: provider reports ${reported ?: "no type"} after rename")
        return r.mime
    }

    /** Today's path, only for a provider that refused the staging name or the rename: create the final name and write it. */
    private fun direct(r: Request): Step {
        val uri = try {
            saf.create(r.fileName, r.mime)
        } catch (e: Unknown) {
            return Step.Keep("the direct create did not answer in time")
        } catch (e: Exception) {
            null
        } ?: return Step.Keep("the provider refused the file")
        when (writeOf(uri)) {
            null -> return Step.Keep("the direct copy did not finish in time")
            Write.OK -> Unit
            Write.STOPPED, Write.FAILED -> {
                runCatching { saf.delete(uri) } // our own just-created document, its write over: never a partial under the final name
                return Step.Keep("the direct copy did not finish")
            }
        }
        val doc = try { saf.query(uri) } catch (e: Exception) { null }
        return Step.Done(Result(uri, doc?.name?.takeIf { it.isNotBlank() } ?: r.fileName, doc?.let { knownMime(it, r) } ?: r.mime, adopted = false))
    }

    /** Deletes our own staging document by its exact URI; its row goes only once it is gone. */
    private fun deleteOwn(publishId: String, uri: String) {
        if (try { saf.delete(uri) } catch (e: Exception) { false }) runCatching { register.remove(publishId) }
    }

    companion object {
        /** The publishes running in this process: the app-start check never treats their rows as left behind (round 2, M3). */
        val LIVE: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }
}
