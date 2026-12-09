/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.ai

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import mozilla.components.support.base.log.logger.Logger

/**
 * Stores the user's own AI provider API keys in [EncryptedSharedPreferences].
 *
 * Keys are entered by the user in [AiSettingsFragment] and never leave the device except as
 * credentials on direct HTTPS calls to Anthropic (Muse) or Google (Gemini) made by [AiChatClient].
 * No key is ever hardcoded or shipped with the app.
 *
 * EncryptedSharedPreferences is deprecated in security-crypto 1.1.0 (Google now points at direct
 * Android Keystore use), but it is still functional and is the storage this feature was specified
 * to use. If encrypted storage cannot be created on a device (e.g. a broken Keystore),
 * [isStorageAvailable] is false and keys are neither read nor written instead of silently
 * falling back to plaintext.
 */
@Suppress("DEPRECATION")
class AiApiKeys(context: Context) {

    private val logger = Logger("AiApiKeys")

    private val encryptedPrefs: SharedPreferences? = try {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            PREFS_FILE_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    } catch (e: Exception) {
        // GeneralSecurityException / IOException when the Keystore is unavailable.
        // Never fall back to plaintext storage.
        logger.error("EncryptedSharedPreferences could not be created, API keys will not be stored", e)
        null
    }

    /** Whether encrypted storage is available on this device. */
    val isStorageAvailable: Boolean
        get() = encryptedPrefs != null

    /** The user's Anthropic API key for Muse, or null if none was entered. */
    var claudeApiKey: String?
        get() = encryptedPrefs?.getString(KEY_CLAUDE_API_KEY, null)?.ifBlank { null }
        set(value) = putOrRemove(KEY_CLAUDE_API_KEY, value)

    /** The user's Google AI Studio API key for Gemini, or null if none was entered. */
    var geminiApiKey: String?
        get() = encryptedPrefs?.getString(KEY_GEMINI_API_KEY, null)?.ifBlank { null }
        set(value) = putOrRemove(KEY_GEMINI_API_KEY, value)

    /** Whether at least one provider key is stored. */
    val hasAnyKey: Boolean
        get() = claudeApiKey != null || geminiApiKey != null

    /** Removes both stored keys. */
    fun clear() {
        encryptedPrefs?.edit()?.remove(KEY_CLAUDE_API_KEY)?.remove(KEY_GEMINI_API_KEY)?.apply()
    }

    private fun putOrRemove(key: String, value: String?) {
        val prefs = encryptedPrefs ?: return
        prefs.edit().apply {
            if (value.isNullOrBlank()) {
                remove(key)
            } else {
                putString(key, value.trim())
            }
        }.apply()
    }

    companion object {
        /** Name of the encrypted preferences file (under the app's shared_prefs directory). */
        const val PREFS_FILE_NAME = "yx_ai_api_keys"

        private const val KEY_CLAUDE_API_KEY = "claude_api_key"
        private const val KEY_GEMINI_API_KEY = "gemini_api_key"
    }
}
