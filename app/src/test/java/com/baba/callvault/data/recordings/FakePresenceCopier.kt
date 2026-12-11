/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.recordings

import android.net.Uri
import android.os.Bundle
import com.baba.callvault.system.storage.DriveCopier
import com.baba.callvault.system.storage.DriveCopyClient
import com.baba.callvault.system.storage.DriveCopyProtocol

/**
 * The `:drive` copier as the presence pass sees it (G16-B tests): MSG_LIST answers [listing] (null = a failed listing, [loading] = the
 * provider still loading), and MSG_PRESENCE answers per document URI from [answers] (default [defaultAnswer]). Every message is
 * recorded in [calls], every copier opened in [opened].
 */
class FakePresenceCopier {
    sealed interface Answer {
        data class Of(val presence: DriveCopyProtocol.Presence) : Answer
        data object TimedOut : Answer
        data object Died : Answer
    }

    var listing: List<String>? = emptyList()
    var loading = false
    var listDies = false
    val answers = HashMap<String, Answer>()
    var defaultAnswer: Answer = Answer.Of(DriveCopyProtocol.Presence.UNKNOWN)
    val calls = ArrayList<Pair<Int, String>>()
    var opened = 0
    var closed = 0

    fun factory(): () -> DriveCopier = {
        opened++
        object : DriveCopier {
            override val where = "fake copier"
            override suspend fun call(what: Int, data: Bundle, timeoutMs: Long): DriveCopyClient.Outcome {
                @Suppress("DEPRECATION")
                when (what) {
                    DriveCopyProtocol.MSG_LIST -> {
                        calls += what to data.getParcelable<Uri>(DriveCopyProtocol.K_FOLDER).toString()
                        if (listDies) return DriveCopyClient.Outcome.Died
                        val names = listing
                        return DriveCopyClient.Outcome.Reply(
                            when {
                                loading -> DriveCopyProtocol.listFailureReply("still loading", loading = true)
                                names == null -> DriveCopyProtocol.failureReply("listing failed")
                                else -> DriveCopyProtocol.listReply(
                                    DriveCopyProtocol.Listing(names, names.map { Uri.parse("content://drive.test/tree/root/document/$it") }, names.map { 1L }),
                                )
                            },
                        )
                    }
                    DriveCopyProtocol.MSG_PRESENCE -> {
                        val uri = data.getParcelable<Uri>(DriveCopyProtocol.K_URI).toString()
                        calls += what to uri
                        return when (val a = answers[uri] ?: defaultAnswer) {
                            is Answer.Of -> DriveCopyClient.Outcome.Reply(DriveCopyProtocol.presenceReply(a.presence))
                            Answer.TimedOut -> DriveCopyClient.Outcome.TimedOut
                            Answer.Died -> DriveCopyClient.Outcome.Died
                        }
                    }
                    else -> error("unexpected message $what")
                }
            }
            override fun close() { closed++ }
        }
    }

    fun presenceCalls(): List<String> = calls.filter { it.first == DriveCopyProtocol.MSG_PRESENCE }.map { it.second }
}
