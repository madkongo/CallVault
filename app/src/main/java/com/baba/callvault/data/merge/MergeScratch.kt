/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.merge

import android.content.Context
import android.net.Uri
import com.baba.callvault.data.settings.FreezeGate
import com.baba.callvault.data.settings.FrozenConsumer
import com.baba.callvault.integrations.adb.*
import com.baba.callvault.system.diagnostics.CallEndLog
import com.baba.callvault.system.storage.*
import com.baba.callvault.utils.safelog.Arg
import com.baba.callvault.utils.safelog.SafeLine
import com.baba.callvault.utils.safelog.templates.UnMergeLines
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.update

internal object MergeScratch {
    data class Item(val uri: Uri, val local: File? = null)
    private val active = ConcurrentHashMap.newKeySet<File>()
    val changes = MutableStateFlow(0L)

    fun begin(c: Context): File {
        val root = File(c.filesDir,"unmerge")
        check(root.isDirectory || root.mkdirs())
        return Files.createTempDirectory(root.toPath(),"run-").toFile().also { active.add(it) }
    }

    fun left(c: Context) = CallEndLog.record(c,SafeLine.of(UnMergeLines.SCRATCH_LEFT,Arg.code(MergeFailure.SAVE_FAILED)))

    fun end(c: Context, dir: File) {
        active.remove(dir)
        if (dir.listFiles()?.isEmpty() != true) left(c)
        changes.update { it + 1 }
    }

    private fun children(dir: File): List<File> =
        if (Files.notExists(dir.toPath())) emptyList() else requireNotNull(dir.listFiles()).toList()

    fun list(c: Context): List<Item> {
        val rows = requireNotNull(StagingRegister.of(c).rowsOrNull()).filter { it.caller == StagingRegister.Caller.MERGE }
        val busy = rows.filter { row ->
            row.publishId in StagedPublish.LIVE || listOf("write","create","rename").any { op ->
                BoundedCall.isRunning(BoundedName.PUBLISH_FOLDER_STEP,SafPublish.slot(row.caller,row.publishId,op))
            }
        }
        val privateFiles = children(File(c.filesDir,"unmerge")).filter { it !in active && it.isDirectory }
            .flatMap(::children) + children(File(c.cacheDir,"merge-temp")) +
            SafHelper.stagingDirOrNull(c)?.let { children(it).filter(SafHelper::isMergeStaging) }.orEmpty() +
            children(c.filesDir).filter { it.name.startsWith("merge_stage_") && it.name.endsWith(".tmp") }
        val files = privateFiles.filter { it.isFile && it.length() > 0 && it.parentFile?.let(active::contains) != true && !Files.isSymbolicLink(it.toPath()) &&
            busy.none { row -> row.privatePath == it.path } }.map { Item(Uri.fromFile(it),it) }
        val hidden = (rows - busy.toSet()).mapNotNull { row ->
            row.uri?.let(Uri::parse)?.takeIf { it.scheme == "content" }?.let { Item(it) }
        }
        if (BoundedCall.isRunning(BoundedName.MERGE_PREPARE)) return hidden.distinctBy { it.uri }
        return (files + hidden).distinctBy { it.uri }
    }

    fun export(c: Context, item: Item, dest: Uri): Boolean {
        val result = BoundedCall.run(BoundedName.MERGE_EXPORT,900_000L,{ CallEndLog.record(c,it) }) {
            check(item.uri != dest && item in list(c))
            check(!FreezeGate.holds(c,FrozenConsumer.MERGE))
            MergeIO.checkCall(c)
            requireNotNull(MergeIO.stream(c,item.uri)).use { input ->
                requireNotNull(c.contentResolver.openOutputStream(dest)).use { out -> MergeIO.copy(c,input,out) }
            }
            MergeIO.checkCall(c)
            requireNotNull(MergeIO.stream(c,item.uri)).use { input ->
                requireNotNull(MergeIO.stream(c,dest)).use { output -> MergeIO.compare(c,input,output) }
            }
            true
        }
        // A late worker never clears the source. Hidden documents may already be finals.
        if (result !is BoundedResult.Done) {
            left(c)
            return false
        }
        val file = item.local ?: return true
        if (FreezeGate.holds(c,FrozenConsumer.MERGE) ||
            !com.baba.callvault.system.updates.UpdateCallGate.callFree(c,"clearing exported audio") || !file.delete()) left(c)
        changes.update { it + 1 }
        return true
    }
}
