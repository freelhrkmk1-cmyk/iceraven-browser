/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.novel

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.fragment.app.Fragment
import androidx.work.Data
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import org.mozilla.fenix.R

/**
 * Invisible one-shot fragment whose only job is the system TXT picker.
 * Keeping ActivityResult here avoids changing HomeActivity or any novel
 * download code; after a choice (or cancellation) it removes itself.
 */
class TxtEpubPickerFragment : Fragment() {

    private var launched = false

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) enqueue(uri)
        parentFragmentManager.beginTransaction().remove(this).commitAllowingStateLoss()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        launched = savedInstanceState?.getBoolean(KEY_LAUNCHED) ?: false
    }

    override fun onStart() {
        super.onStart()
        if (!launched) {
            launched = true
            picker.launch(arrayOf("text/plain", "text/*", "application/octet-stream"))
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(KEY_LAUNCHED, launched)
    }

    private fun enqueue(uri: Uri) {
        val context = requireContext().applicationContext
        runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION,
            )
        }
        val name = runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null }
        }.getOrNull() ?: "truyen.txt"
        val request = OneTimeWorkRequestBuilder<TxtEpubWorker>()
            .setInputData(
                Data.Builder()
                    .putString(TxtEpubWorker.KEY_SOURCE_URI, uri.toString())
                    .putString(TxtEpubWorker.KEY_SOURCE_NAME, name)
                    .build(),
            )
            .build()
        WorkManager.getInstance(context).enqueue(request)
        Toast.makeText(context, R.string.txt_epub_started, Toast.LENGTH_SHORT).show()
    }

    companion object {
        const val TAG = "TxtEpubPickerFragment"
        private const val KEY_LAUNCHED = "launched"
    }
}
