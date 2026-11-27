/*
 * CallVault: FOSS call recording, self-contained over embedded ADB
 *  Copyright (C) 2026-present The CallVault Authors
 *  This software is licensed under the GNU General Public License v3 or later, with additional terms as permitted under Section 7.
 *  The full license text is available in the LICENSE file at the root of this project.
 *  This software is distributed WITHOUT ANY WARRANTY; without even the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 */

package com.baba.callvault.data.userdata

import android.content.Context
import com.baba.callvault.data.recordings.RecordingCatalog
import com.baba.callvault.data.recordings.db.RecordingEntry

/**
 * The seed's two steps for one batch, as CatalogSeedRun does them (G16-B round 2): insert-ignore with only the newly inserted names
 * queued ([RecordingCatalog.seedBatch]), then ONE sidecar check over the queue (G01's reconcile, with the test's sidecar IO).
 */
internal suspend fun seedAndCheck(context: Context, rows: List<RecordingEntry>) {
    RecordingCatalog.seedBatch(context, rows)
    UserDataReconciler.reconcile(context, emptyList())
}
