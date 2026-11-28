/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.transcription

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.baba.callvault.BuildConfig
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.utils.AppLogger
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.LibraryLines
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

/**
 * Finished passes are kept (G10 §4.4, #315, H4, M8, L1, L4), so a run that yielded, was stopped by the system or died
 * resumes at the next pass instead of paying for the finished ones again.
 *
 * Where: `cacheDir/transcribe-passes/<sha256(displayName)>/<sha256(key)>.json`. The per-recording directory is the cascade's
 * index; app-private like the database; the names are hashes, and no name is in the content except inside the key string,
 * stored only to be compared. Written atomically after each finished pass: a unique temp `<sha>.<token.id>.tmp`, then
 * rename (L1: two writers never share a temp). Content: `{schema:1, key, passes:[{index, plannedFromMs, actualFromMs,
 * segments:[{startMs, endMs, text, parts:[…]}]}]}`; each segment is the full stitched [TranscriptSegment], `parts` included.
 *
 * Validation on read: any doubt discards the file and the run starts at pass 0; nothing is ever stitched on a doubt.
 *
 * | Check | Rule |
 * |---|---|
 * | file absent | start at 0 |
 * | read throws (UNREAD) | start at 0 (never "covered"), the file left as it is |
 * | parse error, schema or key unequal | discard |
 * | indices not exactly 0..k−1, or (seekable plan only) any index ≥ plan size | discard |
 * | plannedFromMs ≠ the plan's start for that index (seekable: `plan[i].decodeFromMs`; sequential: [ChunkPlan.plannedFromMs], no plan-size check) | discard |
 * | on-device seekable: actualFromMs ≠ the slice start the resumed run decodes for that pass | discard ([Resume]) |
 * | cloud: actualFromMs ∉ [plannedFromMs − [SEEK_SLOP_MS], plannedFromMs] | discard |
 * | a segment outside [actualFromMs, passEnd] (passEnd: the next pass's planned start + overlap; for the last pass the audio length (seekable) or plannedFromMs + passMs + overlap (sequential)) | discard |
 *
 * Kept on Yield, SystemStop, a passing cloud failure, process death and a cloud refusal; deleted on DONE, an on-device
 * FAILED, UserStop, Delete, verify undo, the cascade and a rename ([deleteFor]). Pruned at app start ([prune]): files
 * older than 7 days and stale temps. 📐 One small write per finished pass, at most one per 5 minutes of audio.
 */
internal object PassCheckpoint {

    private const val TAG = "CV:PassCheckpoint"
    const val DIR = "transcribe-passes"
    const val SCHEMA = 1

    /**
     * 📐 A remuxed cloud pass starts at the packet or page at or before its planned time. Our MediaMuxer Opus pages and AAC
     * frames hold far less than 1 s (an Opus packet is 20 ms, a 1024-sample AAC frame at 16 kHz is 64 ms), so 2 s is a wide
     * margin; a larger skew means the cut was not where we think.
     */
    const val SEEK_SLOP_MS = 2_000L

    /** The app-start prune bound. */
    const val MAX_AGE_MS = 7L * 24 * 60 * 60 * 1000

    /** A temp older than this is a writer that died (a write takes milliseconds). */
    private const val STALE_TEMP_MS = 60L * 60 * 1000


    /**
     * How far a segment may end past its pass end (G10-C r2): whisper and the services can stamp the last word of any slice
     * a little past it. Within it the end is clamped to the pass end; past it the checkpoint is a doubt.
     */
    const val END_TOLERANCE_MS = 250L

    /**
     * Per recording directory, how many deletes this process has done: a session opened before a delete never writes after
     * it, so a delete always wins over a run still writing (r1 Kotlin LOW: no orphan directory under a deleted name).
     */
    private val deletions = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** One finished pass. [segments] are on the call's timeline (stitched). */
    data class Pass(val index: Int, val plannedFromMs: Long, val actualFromMs: Long, val segments: List<TranscriptSegment>)

    /** How the run cuts the call: the planned start of each pass and where each may end. */
    sealed interface Plan {
        fun plannedFromMs(index: Int): Long
        fun passEndMs(index: Int, isLast: Boolean): Long

        /** A seekable plan ([ChunkPlan.plan] of the declared length): its own chunks. */
        data class Seekable(val chunks: List<ChunkPlan.Chunk>) : Plan {
            override fun plannedFromMs(index: Int): Long = chunks[index].decodeFromMs

            /** The next pass's planned start + its overlap is where this one's own audio ends ([ChunkPlan.Chunk.endMs]). */
            override fun passEndMs(index: Int, isLast: Boolean): Long = chunks[index].endMs
        }

        /** A sequential plan (unknown length): [ChunkPlan.plannedFromMs], no plan size (the estimate can grow, r2 M4). */
        data class Sequential(val passMs: Long, val overlapMs: Long) : Plan {
            override fun plannedFromMs(index: Int): Long = ChunkPlan.plannedFromMs(index, overlapMs, passMs)

            /**
             * [isLast]: the last STORED pass, which may be the final window of the walk: it can hold up to a minimum tail
             * past its pass ([ChunkPlan.MIN_TAIL_MS], the "no short tail" rule), so that much more is allowed.
             */
            override fun passEndMs(index: Int, isLast: Boolean): Long =
                if (isLast) plannedFromMs(index) + passMs + overlapMs + ChunkPlan.MIN_TAIL_MS else plannedFromMs(index + 1) + overlapMs
        }
    }

    fun root(context: Context): File = File(context.applicationContext.cacheDir, DIR)

    private fun dirFor(context: Context, displayName: String): File = File(root(context), sha256(displayName))

    /**
     * The checkpoint of [displayName] under [key], or null when no checkpoint may be read or written for this run (a key
     * field could not be read, H4.5). [tokenId] names this writer's temp (L1).
     */
    fun open(context: Context, displayName: String, key: String?, tokenId: Long): Session? {
        if (key == null) return null
        val dir = dirFor(context, displayName)
        val generation = deletions[dir.name] ?: 0L
        return Session(File(dir, sha256(key) + ".json"), key, tokenId, { (deletions[dir.name] ?: 0L) != generation }) { line ->
            tell(context, line)
        }
    }

    private fun tell(context: Context, line: SafeLine) {
        CallEndLog.record(context, line)
    }

    /** Deletes the checkpoints of [names] (their whole directories). Never throws; returns how many directories went. */
    fun deleteFor(context: Context, names: Collection<String>): Int = names.count { name ->
        // Counted first: a session still running for this name writes nothing more (delete wins).
        deletions.merge(sha256(name), 1L, Long::plus)
        // App-private cache files (never a DocumentFile): a directory that lists is there.
        runCatching { dirFor(context, name).let { it.listFiles() != null && it.deleteRecursively() } }
            .onFailure { AppLogger.w(TAG, "A checkpoint could not be deleted: ${it.javaClass.simpleName}") }
            .getOrDefault(false)
    }

    /** The app-start prune: checkpoint files older than [MAX_AGE_MS], stale temps, then empty directories. */
    fun prune(context: Context, nowMs: Long = System.currentTimeMillis()): Int {
        val dirs = root(context).listFiles() ?: return 0
        var removed = 0
        for (dir in dirs) {
            for (file in dir.listFiles().orEmpty()) {
                val age = nowMs - file.lastModified()
                val stale = if (file.name.endsWith(".tmp")) age > STALE_TEMP_MS else age > MAX_AGE_MS
                if (stale && file.delete()) removed++
            }
            if (dir.listFiles().isNullOrEmpty()) dir.delete()
        }
        if (removed > 0) AppLogger.i(TAG, "Pruned $removed old pass checkpoint file(s)")
        return removed
    }

    /** One run's checkpoint file. Not thread-safe: one run writes it, pass after pass. */
    class Session internal constructor(
        private val file: File,
        val key: String,
        private val tokenId: Long,
        /** True once its recording's checkpoints were deleted after this session opened: it then never writes again. */
        private val deletedSinceOpen: () -> Boolean,
        private val alwaysOn: (SafeLine) -> Unit,
    ) {
        private val written = mutableListOf<Pass>()

        /**
         * The passes a valid checkpoint holds, 0..k−1, checked against [plan]; empty when there is none or any doubt (then
         * the file is discarded, except on an unreadable read, which only starts at 0). [cloud]: the cloud's start rule.
         */
        fun load(plan: Plan, cloud: Boolean): List<Pass> {
            val text = runCatching { file.readText() }.getOrElse {
                // Absent: start at pass 0, nothing to say.
                if (it is java.io.FileNotFoundException) return emptyList()
                AppLogger.w(TAG, "A checkpoint could not be read (${it.javaClass.simpleName}); starting at pass 1")
                return emptyList()
            }
            val passes = runCatching { parse(text) }.getOrElse { return discard(LibraryLines.PASS_DISCARDED_UNREADABLE) }
                ?: return discard(LibraryLines.PASS_DISCARDED_SCHEMA_OR_KEY)
            val reason = invalid(passes, plan, cloud)
            if (reason != null) return discard(reason)
            // Within the tolerance a segment end is clamped to its pass end (never below its own start).
            val clamped = passes.map { pass ->
                val end = plan.passEndMs(pass.index, isLast(plan, pass.index, passes.lastIndex))
                pass.copy(segments = pass.segments.map { clamp(it, end) })
            }
            written.clear()
            written += clamped
            return clamped
        }

        private fun isLast(plan: Plan, index: Int, lastStored: Int): Boolean = when (plan) {
            is Plan.Seekable -> index == plan.chunks.lastIndex
            is Plan.Sequential -> index == lastStored
        }

        private fun clamp(s: TranscriptSegment, end: Long): TranscriptSegment =
            if (s.endMs <= end && s.parts.all { it.endMs <= end }) s
            else s.copy(endMs = minOf(s.endMs, end).coerceAtLeast(s.startMs), parts = s.parts.map { clamp(it, end) })

        private fun parse(text: String): List<Pass>? {
            val json = JSONObject(text)
            if (json.getInt("schema") != SCHEMA || json.getString("key") != key) return null
            val array = json.getJSONArray("passes")
            return (0 until array.length()).map { i ->
                val p = array.getJSONObject(i)
                Pass(p.getInt("index"), p.getLong("plannedFromMs"), p.getLong("actualFromMs"), segmentsOf(p.getJSONArray("segments")))
            }
        }

        /** Why [passes] cannot be trusted against [plan], or null. */
        private fun invalid(passes: List<Pass>, plan: Plan, cloud: Boolean): LibraryLines? {
            if (passes.map { it.index } != passes.indices.toList()) return LibraryLines.PASS_DISCARDED_INDICES
            if (plan is Plan.Seekable && passes.size > plan.chunks.size) return LibraryLines.PASS_DISCARDED_PLAN_SIZE
            for (pass in passes) {
                if (pass.plannedFromMs != plan.plannedFromMs(pass.index)) return LibraryLines.PASS_DISCARDED_PLANNED_START
                if (cloud && pass.actualFromMs !in (pass.plannedFromMs - SEEK_SLOP_MS)..pass.plannedFromMs) return LibraryLines.PASS_DISCARDED_ACTUAL_START
                val end = plan.passEndMs(pass.index, isLast(plan, pass.index, passes.lastIndex)) + END_TOLERANCE_MS
                if (pass.segments.any { it.startMs < pass.actualFromMs || it.endMs > end }) return LibraryLines.PASS_DISCARDED_SEGMENT_RANGE
            }
            return null
        }

        /** Drops the file (any doubt): the run starts at pass 0. Returns the empty list it now resumes from. */
        fun discard(reason: LibraryLines): List<Pass> {
            written.clear()
            runCatching { file.delete() }
            alwaysOn(SafeLine.of(reason))
            return emptyList()
        }

        /**
         * Adds [pass] (the next index) and writes the whole file atomically. A write that fails is logged and leaves the
         * file as it was: a checkpoint is a saving, never needed for correctness.
         */
        fun write(pass: Pass) {
            if (pass.index != written.size) {
                AppLogger.w(TAG, "Checkpoint pass ${pass.index + 1} not written: ${written.size} pass(es) before it")
                return
            }
            if (deletedSinceOpen()) {
                AppLogger.i(TAG, "Checkpoint pass ${pass.index + 1} not written: the recording's checkpoints were deleted meanwhile")
                return
            }
            written += pass
            val temp = File(file.parentFile, file.nameWithoutExtension + ".$tokenId.tmp")
            runCatching {
                file.parentFile?.mkdirs()
                temp.writeText(render())
                if (!temp.renameTo(file)) error("rename refused")
            }.onFailure {
                // No half-written temp is left for the prune to find.
                runCatching { temp.delete() }
                AppLogger.w(TAG, "Checkpoint pass ${pass.index + 1} not written: ${it.javaClass.simpleName}")
            }
        }

        /** The passes written so far (loaded or new). */
        val passes: List<Pass> get() = written.toList()

        private fun render(): String = JSONObject()
            .put("schema", SCHEMA)
            .put("key", key)
            .put("passes", JSONArray().apply {
                written.forEach { p ->
                    put(JSONObject().put("index", p.index).put("plannedFromMs", p.plannedFromMs).put("actualFromMs", p.actualFromMs)
                        .put("segments", segmentsJson(p.segments)))
                }
            })
            .toString()
    }

    private fun segmentsJson(segments: List<TranscriptSegment>): JSONArray = JSONArray().apply {
        segments.forEach { s ->
            put(JSONObject().put("startMs", s.startMs).put("endMs", s.endMs).put("text", s.text).put("parts", segmentsJson(s.parts)))
        }
    }

    private fun segmentsOf(array: JSONArray): List<TranscriptSegment> = (0 until array.length()).map { i ->
        val s = array.getJSONObject(i)
        TranscriptSegment(s.getLong("startMs"), s.getLong("endMs"), s.getString("text"), segmentsOf(s.getJSONArray("parts")))
    }

    fun sha256(text: String): String =
        MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

    // ── Keys (§4.4): any field that cannot be read → null, and no checkpoint is read or written for this run ──

    /** Test seam: the app's version code, part of every key (the native library ships in the APK). */
    @androidx.annotation.VisibleForTesting
    internal var versionCode: () -> Int = { BuildConfig.VERSION_CODE }

    /** Test seam: the recording's size and mtime ("size:mtime"), or null when either cannot be read. */
    @androidx.annotation.VisibleForTesting
    internal var audioStamp: (Context, Uri) -> String? = ::readAudioStamp

    private fun readAudioStamp(context: Context, uri: Uri): String? = runCatching {
        if (uri.scheme == "file") {
            val f = File(requireNotNull(uri.path))
            return@runCatching if (f.isFile) "${f.length()}:${f.lastModified()}" else null
        }
        context.contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (!c.moveToFirst()) return@use null
            val size = c.getColumnIndex(OpenableColumns.SIZE).takeIf { it >= 0 && !c.isNull(it) }?.let(c::getLong)
            val mtime = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED).takeIf { it >= 0 && !c.isNull(it) }?.let(c::getLong)
                ?: c.getColumnIndex("date_modified").takeIf { it >= 0 && !c.isNull(it) }?.let(c::getLong)
            if (size == null || size <= 0L || mtime == null) null else "$size:$mtime"
        }
    }.getOrNull()

    /** The on-device key (§4.4 table). Null when a field cannot be read. */
    fun onDeviceKey(
        context: Context, displayName: String, uri: Uri, modelPath: String, vadModelPath: String?, language: String?,
        prompt: String?, settings: DecodeSettings, plan: String,
    ): String? {
        val stamp = audioStamp(context, uri) ?: return null
        val model = File(modelPath).takeIf { it.isFile }?.let { "${it.name}:${it.length()}" } ?: return null
        val vad = if (vadModelPath == null) "vad:off" else File(vadModelPath).takeIf { it.isFile }?.let { "vad:${it.name}:${it.length()}" } ?: return null
        return listOf(
            "engine:device", "name:$displayName", "model:$model", vad, "lang:${language ?: "auto"}",
            "prompt:${sha256(prompt.orEmpty())}", "settings:$settings", "audio:$stamp",
            "plan:$plan:${ChunkPlan.TARGET_CHUNK_MS}:${ChunkPlan.OVERLAP_MS}:${ChunkPlan.MIN_TAIL_MS}:${ChunkPlan.MAX_CHUNK_MS}",
            "version:${versionCode()}",
        ).joinToString("|")
    }

    /** The on-device plan part of the key: `seekable:<ms>` for a declared length, `sequential` for a walk (§4.4). */
    fun seekablePlan(seekableMs: Long): String = "seekable:$seekableMs"
    const val SEQUENTIAL_PLAN = "sequential"

    /** The cloud key (§4.4 table) without its upload mode; [cloudKey] adds it once the mode is fixed (K2). */
    fun cloudBase(context: Context, displayName: String, uri: Uri, url: String, model: String, language: String?, plan: String): String? {
        val stamp = audioStamp(context, uri) ?: return null
        return listOf(
            "engine:cloud", "name:$displayName", "url:$url", "model:$model", "lang:${language ?: "auto"}",
            "audio:$stamp", "plan:$plan", "version:${versionCode()}",
        ).joinToString("|")
    }

    fun cloudKey(base: String, mode: String): String = "$base|mode:$mode"
}
