/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.ai

import android.os.Bundle
import android.text.InputType
import android.widget.Toast
import androidx.preference.EditTextPreference
import androidx.preference.PreferenceFragmentCompat
import org.mozilla.fenix.R
import org.mozilla.fenix.e2e.SystemInsetsPaddedFragment

/**
 * Settings screen where the user enters their own Muse and Gemini API keys.
 *
 * Keys are read from and written to [AiApiKeys] ([EncryptedSharedPreferences]) directly — the
 * preferences here are NOT persisted by the Preference framework (android:persistent="false" in
 * ai_preferences.xml), so the keys never land in a plaintext SharedPreferences file.
 *
 * The key fields mask input (password variation) and never show the stored key as a summary.
 *
 * NOTE (central wiring): this fragment needs a nav_graph.xml destination (aiSettingsFragment,
 * label @string/ai_settings_title) plus the action from aiDialogFragment before it can be
 * reached. Optionally it can also be listed in the main Settings screen — see the wiring snippet
 * in the Batch A report.
 */
class AiSettingsFragment : PreferenceFragmentCompat(), SystemInsetsPaddedFragment {

    private lateinit var apiKeys: AiApiKeys

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        apiKeys = AiApiKeys(requireContext().applicationContext)
        setPreferencesFromResource(R.xml.ai_preferences, rootKey)

        bindApiKeyPreference(
            keyResId = R.string.pref_key_ai_claude_api_key,
            getKey = { apiKeys.claudeApiKey },
            setKey = { apiKeys.claudeApiKey = it },
        )
        bindApiKeyPreference(
            keyResId = R.string.pref_key_ai_gemini_api_key,
            getKey = { apiKeys.geminiApiKey },
            setKey = { apiKeys.geminiApiKey = it },
        )

        if (!apiKeys.isStorageAvailable) {
            findPreference<EditTextPreference>(getString(R.string.pref_key_ai_claude_api_key))
                ?.isEnabled = false
            findPreference<EditTextPreference>(getString(R.string.pref_key_ai_gemini_api_key))
                ?.isEnabled = false
            Toast.makeText(
                requireContext(),
                R.string.ai_settings_storage_unavailable,
                Toast.LENGTH_LONG,
            ).show()
        }
    }

    /**
     * Binds one key field to [AiApiKeys]: shows the stored key as masked text, saves edits
     * encrypted, and clears the stored key when the user empties the field.
     */
    private fun bindApiKeyPreference(
        keyResId: Int,
        getKey: () -> String?,
        setKey: (String?) -> Unit,
    ) {
        val preference = findPreference<EditTextPreference>(getString(keyResId)) ?: return
        preference.text = getKey()
        preference.setOnBindEditTextListener { editText ->
            editText.inputType =
                InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        }
        preference.setOnPreferenceChangeListener { _, newValue ->
            val newKey = (newValue as? String)?.trim().orEmpty()
            setKey(newKey.ifEmpty { null })
            // Return false: we already updated the value through AiApiKeys, and the framework
            // must not persist it (persistent="false" is also set in XML as a second guard).
            preference.text = newKey.ifEmpty { null }
            false
        }
    }
}
