/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.novel

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.work.WorkManager

/**
 * Cancels a background novel download from its foreground notification's
 * "Hủy" action.
 *
 * Cancels ALL work tagged with the job's tag (fetch worker and assembly
 * worker, if it started) — the workers keep their partial data, so the
 * user can resume later by opening the novel and tapping download again.
 * Declared in AndroidManifest.xml (exported=false, explicit intents only).
 */
class NovelDownloadCancelReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_CANCEL) {
            return
        }
        val jobId = intent.getStringExtra(EXTRA_JOB_ID) ?: return
        WorkManager.getInstance(context)
            .cancelAllWorkByTag(NovelDownloadController.jobTag(jobId))
    }

    companion object {
        const val ACTION_CANCEL = "org.mozilla.fenix.novel.CANCEL_DOWNLOAD"
        const val EXTRA_JOB_ID = "jobId"
    }
}
