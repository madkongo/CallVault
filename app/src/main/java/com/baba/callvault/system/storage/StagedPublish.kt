/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.system.storage

import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.RescueLines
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
    private val log: (SafeLine) -> Unit,
    /** Debug hook `g16_crash_after_rename`: a crash right after the rename, before the caller has the URI. */
    private val crashAfterRename: () -> Boolean = { false },
) {

    /** A provider call that timed out, was busy or could not run: UNKNOWN, never "absent" or "refused". */
    open class Unknown(why: String) : Exception(why)

    /** The process-wide cap on running provider calls refused this one before it started: nothing can have landed. */
    class CapReached(why: String) : Unknown(why)

    enum class Write { OK, FAILED, STOPPED }

    /** The folder's documents. Every call is bounded; a timeout throws [Unknown]. */
    interface Saf {
        /** Whether a child's document id is its parent's plus `/name` (ExternalStorageProvider), so a name is one direct query. */
        val pathIds: Boolean
        /** Creates [name] with [mime]; null when the provider refuses it. */
        fun create(name: String, mime: String): String?
        /** Writes the private file into [uri]; [Write.STOPPED] when the caller's stop (a call starting) ended it. */
        fun write(uri: String): Write
        /** Whether a timed-out write of attempt [publishId] still holds its slot (its late bytes may still be landing). */
        fun writeRunning(publishId: String): Boolean
        /** Whether a timed-out create of attempt [publishId] still holds its slot (round 3, general L1: it may still land). */
        fun createRunning(publishId: String): Boolean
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
        /** Removes every row whose URI is [uri]. */
        fun removeUri(uri: String): Boolean
        /** Marks an earlier attempt's row SUPERSEDED (its document is only ever removed by URI). */
        fun supersede(publishId: String): Boolean
        /** Round 3 (L2): the direct path's document under the final name, tracked until its copy is complete. */
        fun direct(publishId: String, uri: String): Boolean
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
        /** The LOGICAL publish (G02-E's repair passes its repair id; a token's id; else a new one): the token's and rows' owner key. */
        val publishId: String? = null,
        /** This ATTEMPT's id (round 3, M1: fresh per attempt): the register row's key and the slot names. A new one when null. */
        val attemptId: String? = null,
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
        data class Keep(val why: SafeLine) : Step
        data object Next : Step
    }

    /** This attempt's id while [publish] runs (the slots of its provider calls are named for it). */
    private var attempt: String = ""

    fun publish(r: Request): Result? {
        val owner = r.publishId ?: r.token?.publishId ?: UUID.randomUUID().toString()
        val publishId = r.attemptId ?: UUID.randomUUID().toString()
        attempt = publishId
        LIVE.add(publishId)
        try {
            return when (val s = steps(r, owner, publishId)) {
                is Step.Done -> s.result
                is Step.Keep -> { log(SafeLine.of(RescueLines.PUB_KEPT_PRIVATE, Arg.line(s.why))); null }
                Step.Next -> null
            }
        } finally {
            LIVE.remove(publishId)
        }
    }

    private fun steps(r: Request, owner: String, publishId: String): Step {
        val key = lazy { runCatching { r.privateKey() }.getOrNull() }
        val merge = r.caller == StagingRegister.Caller.MERGE
        if (merge && r.token != null) return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_AN_EARLIER_SAVE_CANNOT_BE_READ))
        if (r.token != null) {
            if (r.keyFailures >= PublishToken.MAX_KEY_FAILURES) return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_AN_EARLIER_SAVE_CANNOT_BE_READ))
            when (val s = resume(r, r.token, key)) {
                Step.Next -> log(SafeLine.of(RescueLines.PUB_LOG_PUBLISH_RESUME_FOUND_NO_MATCHING_EARLIER))
                else -> return s
            }
        }
        val all = register.all() ?: return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_STAGING_REGISTER_CANNOT_BE_READ))
        // Only earlier publishes of THIS private file: another file's leftover is the sweep's to judge, never touched here.
        for (row in all.filter { it.privatePath == r.privatePath }) {
            if (merge || row.caller == StagingRegister.Caller.MERGE) {
                return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_AN_EARLIER_SAVE_CANNOT_BE_READ))
            }
            when (val s = ownRow(r, row, publishId, key)) {
                Step.Next -> Unit
                else -> return s
            }
        }
        return fresh(r, owner, publishId)
    }

    private fun fresh(r: Request, owner: String, publishId: String): Step {
        val merge = r.caller == StagingRegister.Caller.MERGE
        val stagingName = RecordingNames.hiddenStagingName(r.fileName)
        val row = StagingRegister.Row(
            publishId, StagingRegister.State.CREATING, null, stagingName, r.folder, r.nowMs, r.caller, r.fileName, r.expectedSize,
            r.privatePath, r.mergeInputs, ownerKey = owner, contentKey = keyNow(r),
        )
        if (!runCatching { register.put(row) }.getOrDefault(false)) return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_STAGING_REGISTER_WRITE_FAILED))
        val staged = try {
            saf.create(stagingName, r.mime)
        } catch (e: CapReached) {
            runCatching { register.remove(publishId) } // never started: no create can land, so the row goes at once
            return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_TOO_MANY_FOLDER_CALLS_ARE_STILL))
        } catch (e: Unknown) {
            return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_STAGING_CREATE_DID_NOT_ANSWER)) // the CREATING row stays: a late create is still found
        } catch (e: Exception) {
            null
        }
        if (staged == null) {
            if (merge) return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_PROVIDER_REFUSED_THE_FILE))
            runCatching { register.remove(publishId) }
            log(SafeLine.of(RescueLines.PUB_LOG_PUBLISH_DIRECT_PROVIDER_REFUSED_A_STAGING))
            return direct(r, owner)
        }
        if (!runCatching { register.stage(publishId, staged) }.getOrDefault(false)) {
            if (merge) return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_STAGING_REGISTER_WRITE_FAILED))
            log(SafeLine.of(RescueLines.PUB_LOG_PUBLISH_STAGING_REGISTER_UPDATE_FAILED))
        }
        val token = PublishToken(owner, staged, null, r.expectedSize)
        runCatching { r.onCreated(token) }.onFailure { log(SafeLine.of(RescueLines.PUB_TOKEN_NOT_WRITTEN, Arg.cls(it))) }
        when (writeOf(staged)) {
            null -> return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_COPY_DID_NOT_FINISH_IN)) // no delete: the late write may still be running
            Write.STOPPED -> return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_COPY_STOPPED_FOR_A_CALL))
            Write.FAILED -> {
                if (!merge) deleteOwn(staged, publishId)
                return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_COPY_FAILED))
            }
            Write.OK -> Unit
        }
        val renamed = try {
            saf.rename(staged, r.fileName)
        } catch (e: Unknown) {
            return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_RENAME_DID_NOT_ANSWER_IN)) // the token and the row let a resume adopt a late rename
        } catch (e: Exception) {
            if (merge) return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_RENAME_OUTCOME_IS_UNKNOWN))
            return afterRenameThrew(r, token, lazy { runCatching { r.privateKey() }.getOrNull() }, publishId)
        }
        if (renamed == null) {
            if (merge) return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_PROVIDER_REFUSED_THE_FILE))
            deleteOwn(staged, publishId)
            log(SafeLine.of(RescueLines.PUB_LOG_PUBLISH_DIRECT_PROVIDER_REFUSED_THE_RENAME))
            return direct(r, owner)
        }
        return Step.Done(finish(r, token, renamed, adopted = false, rowId = publishId))
    }

    private fun writeOf(uri: String): Write? = try {
        saf.write(uri)
    } catch (e: Unknown) {
        null
    } catch (e: Exception) {
        Write.FAILED
    }

    /** The resume rules of step 1. */
    private fun resume(r: Request, t: PublishToken, key: Lazy<String?>): Step {
        try {
            // The attempt that made the token's staging document: never touched while its timed-out write may still be landing.
            val rows = register.all() ?: return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_STAGING_REGISTER_CANNOT_BE_READ))
            val tokenRow = t.stagingUri?.let { u -> rows.firstOrNull { it.uri == u } }
            if (tokenRow != null && saf.writeRunning(tokenRow.publishId)) return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_AN_EARLIER_COPY_OF_THIS_CALL))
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
                    RecordingNames.isHiddenStaging(doc.name) -> return finishOwnStaging(r, t, uri, doc, key, tokenRow?.publishId)
                    else -> return when (matches(uri, doc, r, key)) {
                        true -> Step.Done(adopt(r, t, uri, doc))
                        null -> keyUnknown(r)
                        false -> Step.Next
                    }
                }
            }
            return familyMatch(r, t, key)
        } catch (e: Exception) {
            return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_EARLIER_SAVE_COULD_NOT_BE))
        }
    }

    /** Our own complete staging document is renamed (never uploaded again); an incomplete one is deleted by its exact URI. */
    private fun finishOwnStaging(r: Request, t: PublishToken, uri: String, doc: Doc, key: Lazy<String?>, rowId: String?): Step {
        if (doc.size < r.expectedSize) {
            deleteOwn(uri, rowId)
            return Step.Next
        }
        return when (matches(uri, doc, r, key)) {
            null -> keyUnknown(r)
            false -> {
                // Round 3 (M2): G02-E regenerates the repaired file (MediaMuxer's mvhd time), so an earlier attempt's complete part
                // of other bytes is obsolete while the new private copy is intact: the repair worker removes it by its URI.
                if (r.caller == StagingRegister.Caller.REPAIR) deleteOwn(uri, rowId)
                Step.Next // otherwise ours by URI with other bytes: its row stays tracked and the sweep resolves it
            }
            true -> {
                val renamed = try {
                    saf.rename(uri, r.fileName)
                } catch (e: Unknown) {
                    return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_RENAME_DID_NOT_ANSWER_IN))
                } catch (e: Exception) {
                    return afterRenameThrew(r, t.copy(stagingUri = uri), key, rowId)
                } ?: return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_PROVIDER_REFUSED_TO_RENAME_AN))
                Step.Done(finish(r, t.copy(stagingUri = uri), renamed, adopted = true, rowId = rowId))
            }
        }
    }

    /** Round 2, H1: an earlier publish of this same private file, found from its register row, never by a name search. */
    private fun ownRow(r: Request, row: StagingRegister.Row, publishId: String, key: Lazy<String?>): Step {
        if (row.publishId != publishId && row.publishId in LIVE) return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_ANOTHER_SAVE_OF_THIS_CALL_IS))
        if (saf.writeRunning(row.publishId)) return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_AN_EARLIER_COPY_OF_THIS_CALL))
        return try {
            val uri = row.uri ?: run {
                // Round 3 (general L1, Kotlin L5): a create of that attempt still hung in this process may yet land: keep.
                if (saf.createRunning(row.publishId)) return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_AN_EARLIER_CREATE_OF_THIS_CALL))
                if (saf.pathIds) saf.findByName(row.hiddenName) else return Step.Next // the sweep looks for it
            }
            if (uri == null) {
                runCatching { register.remove(row.publishId) } // a create that never happened (a direct, definite answer)
                return Step.Next
            }
            val doc = saf.query(uri)
            if (doc == null) {
                // Renamed on a path-id provider (its staging URI is gone) before the attempt could record it: this attempt's own
                // document is recognised in the name family by the key the private copy had THEN (round 3, a regenerated repair).
                // Only for the repair (its private file is regenerated) or when the private copy still has that key: a caller never
                // adopts an older document and then deletes newer private bytes.
                val earlier = row.contentKey
                    ?.takeIf { r.caller == StagingRegister.Caller.REPAIR || it == key.value }
                    ?.let { k -> familyByKey(r, row, k) }
                if (earlier != null) return Step.Done(adopt(r, PublishToken(row.ownerKey, null, null, row.expectedSize), earlier.first, earlier.second, row.publishId))
                runCatching { register.remove(row.publishId) }
                return Step.Next
            }
            val owned = PublishToken(row.ownerKey, uri, null, row.expectedSize)
            if (row.state == StagingRegister.State.DIRECT) return directRow(r, row, owned, uri, doc, key)
            if (!RecordingNames.isHiddenStaging(doc.name)) return Step.Next
            finishOwnStaging(r, owned, uri, doc, key, row.publishId)
        } catch (e: Exception) {
            Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_AN_EARLIER_COPY_OF_THIS_CALL2))
        }
    }

    /**
     * Round 3 (L2): the direct path's document under the final name. Incomplete → deleted by its URI (the private copy is the
     * audio); complete with our content key → it is the save, adopted; anything else stays tracked for the sweep.
     */
    private fun directRow(r: Request, row: StagingRegister.Row, t: PublishToken, uri: String, doc: Doc, key: Lazy<String?>): Step {
        if (doc.size < row.expectedSize) {
            deleteOwn(uri, row.publishId)
            return Step.Next
        }
        return when (matches(uri, doc, r, key)) {
            true -> Step.Done(adopt(r, t, uri, doc, row.publishId))
            null -> keyUnknown(r)
            false -> Step.Next
        }
    }

    /** A name-family document of [row]'s size whose content key is [key] (the key the private copy had when [row] began). */
    private fun familyByKey(r: Request, row: StagingRegister.Row, key: String): Pair<String, Doc>? {
        if (row.state != StagingRegister.State.STAGED) return null
        for (candidate in WaitingPublisher.candidates(row.finalName)) {
            val uri = saf.findByName(candidate) ?: return null
            val doc = saf.query(uri) ?: continue
            if (doc.size == row.expectedSize && saf.contentKey(uri, doc.size) == key) return uri to doc
        }
        return null
    }

    /** The private copy's content key now, for the attempt's register row; null when it cannot be read (private file I/O). */
    private fun keyNow(r: Request): String? = runCatching { r.privateKey() }.getOrNull()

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
        return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_AN_EARLIER_SAVE_S_CONTENT_KEY))
    }

    private fun adopt(r: Request, t: PublishToken, uri: String, doc: Doc, rowId: String? = null): Result {
        log(SafeLine.of(RescueLines.PUB_LOG_PUBLISH_ADOPTED_AN_EARLIER_SAVE))
        runCatching { r.onRenamed(t.copy(finalUri = uri)) }
        forget(rowId, t.stagingUri)
        supersede(t.publishId, uri)
        return Result(uri, doc.name, knownMime(doc, r), adopted = true)
    }

    /** T12 "rename happened but threw" and "rename refused", told apart by reading the staging URI again. */
    private fun afterRenameThrew(r: Request, token: PublishToken, key: Lazy<String?>, rowId: String?): Step {
        val staged = token.stagingUri ?: return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_RENAME_THREW))
        val doc = try {
            saf.query(staged)
        } catch (e: Exception) {
            return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_RENAME_OUTCOME_IS_UNKNOWN))
        }
        return when {
            // A path-id provider renamed it (the old URI no longer resolves): this attempt's own name family, size + key.
            doc == null -> try { familyMatch(r, token, key).also { if (it is Step.Done) forget(rowId, null) } } catch (e: Exception) { Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_RENAMED_SAVE_COULD_NOT_BE)) }
                .let { if (it == Step.Next) Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_RENAMED_SAVE_COULD_NOT_BE)) else it }
            RecordingNames.isHiddenStaging(doc.name) -> {
                deleteOwn(staged, rowId)
                log(SafeLine.of(RescueLines.PUB_LOG_PUBLISH_DIRECT_PROVIDER_REFUSED_THE_RENAME))
                direct(r, token.publishId)
            }
            else -> when (matches(staged, doc, r, key)) {
                true -> Step.Done(finish(r, token, staged, adopted = false, rowId = rowId))
                null -> keyUnknown(r)
                false -> Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_RENAMED_SAVE_DOES_NOT_MATCH))
            }
        }
    }

    private fun finish(r: Request, token: PublishToken, renamed: String, adopted: Boolean, rowId: String?): Result {
        check(!crashAfterRename()) { "debug fault g16_crash_after_rename" }
        val doc = try { saf.query(renamed) } catch (e: Exception) { null }
        val mime = doc?.let { knownMime(it, r) } ?: r.mime
        runCatching { r.onRenamed(token.copy(finalUri = renamed)) }
        if (r.caller == StagingRegister.Caller.MERGE) {
            if (rowId != null && !runCatching { register.remove(rowId) }.getOrDefault(false)) {
                log(SafeLine.of(RescueLines.PUB_LOG_PUBLISH_STAGING_REGISTER_UPDATE_FAILED))
            }
        } else {
            forget(rowId, token.stagingUri)
            supersede(token.publishId, renamed)
        }
        return Result(renamed, doc?.name?.takeIf { it.isNotBlank() } ?: r.fileName, mime, adopted)
    }

    /** The provider's type after the rename, or the known one when it does not say audio (H-13). */
    private fun knownMime(doc: Doc, r: Request): String {
        val reported = doc.mime
        if (reported != null && reported.startsWith("audio/")) return reported
        log(SafeLine.of(RescueLines.PUB_PROVIDER_REPORTS, reported?.let { Arg.mime(it) } ?: Arg.line(SafeLine.of(RescueLines.PUB_NO_TYPE))))
        return r.mime
    }

    /**
     * Today's path, only for a provider that refused the staging name or the rename: create the final name and write it. Round 3
     * (L2): its document is tracked (DIRECT) from the create until its copy is complete, so a timed-out copy never leaves an untracked
     * partial under the final name; a failed or stopped copy is removed by its URI.
     */
    private fun direct(r: Request, owner: String): Step {
        val rowId = attempt // its create and write run on this attempt's slots, so writeRunning(rowId) sees them
        run {
            val row = StagingRegister.Row(
                rowId, StagingRegister.State.CREATING, null, r.fileName, r.folder, r.nowMs, r.caller, r.fileName, r.expectedSize,
                r.privatePath, r.mergeInputs, ownerKey = owner,
            )
            if (!runCatching { register.put(row) }.getOrDefault(false)) return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_STAGING_REGISTER_WRITE_FAILED))
            val uri = try {
                saf.create(r.fileName, r.mime)
            } catch (e: CapReached) {
                runCatching { register.remove(rowId) }
                return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_TOO_MANY_FOLDER_CALLS_ARE_STILL))
            } catch (e: Unknown) {
                return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_DIRECT_CREATE_DID_NOT_ANSWER))
            } catch (e: Exception) {
                null
            } ?: run {
                runCatching { register.remove(rowId) }
                return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_PROVIDER_REFUSED_THE_FILE))
            }
            if (!runCatching { register.direct(rowId, uri) }.getOrDefault(false)) log(SafeLine.of(RescueLines.PUB_LOG_PUBLISH_STAGING_REGISTER_UPDATE_FAILED))
            when (writeOf(uri)) {
                null -> return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_DIRECT_COPY_DID_NOT_FINISH)) // tracked: judged by size and key later
                Write.OK -> Unit
                Write.STOPPED, Write.FAILED -> {
                    deleteOwn(uri, rowId) // our own just-created document, its write over: never a partial under the final name
                    return Step.Keep(SafeLine.of(RescueLines.PUB_KEEP_THE_DIRECT_COPY_DID_NOT_FINISH2))
                }
            }
            runCatching { register.remove(rowId) }
            val doc = try { saf.query(uri) } catch (e: Exception) { null }
            return Step.Done(Result(uri, doc?.name?.takeIf { it.isNotBlank() } ?: r.fileName, doc?.let { knownMime(it, r) } ?: r.mime, adopted = false))
        }
    }

    /**
     * Round 3 follow-up (general R3-L1): once an attempt has finished, every EARLIER attempt of the same owner is superseded. Its
     * hidden part is removed by its URI (never while its write may still land); a part that cannot be removed now is marked
     * SUPERSEDED, which the sweep only ever deletes, never finishes. So an old part can never later be published over newer bytes.
     */
    private fun supersede(owner: String, published: String) {
        val rows = runCatching { register.all() }.getOrNull() ?: return
        for (row in rows) {
            if (row.caller == StagingRegister.Caller.MERGE || row.ownerKey != owner || row.publishId == attempt || row.uri == published) continue
            val uri = row.uri
            val removed = uri != null && !saf.writeRunning(row.publishId) && !saf.createRunning(row.publishId) &&
                (try { saf.query(uri)?.let { RecordingNames.isHiddenStaging(it.name) && saf.delete(uri) } ?: true } catch (e: Exception) { false })
            if (removed) runCatching { register.remove(row.publishId) } else runCatching { register.supersede(row.publishId) }
        }
    }

    /** Forgets the register rows of this attempt ([rowId]) and of [uri]. */
    private fun forget(rowId: String?, uri: String?) {
        rowId?.let { runCatching { register.remove(it) } }
        uri?.let { runCatching { register.removeUri(it) } }
    }

    /** Deletes our own staging document by its exact URI; its row goes only once it is gone. */
    private fun deleteOwn(uri: String, rowId: String?) {
        if (try { saf.delete(uri) } catch (e: Exception) { false }) forget(rowId, uri)
    }

    companion object {
        /** The publishes running in this process: the app-start check never treats their rows as left behind (round 2, M3). */
        val LIVE: MutableSet<String> = ConcurrentHashMap.newKeySet()
    }
}
