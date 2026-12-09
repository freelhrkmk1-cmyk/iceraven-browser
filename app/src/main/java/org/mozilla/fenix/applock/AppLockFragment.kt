/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.applock

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.result.ActivityResultLauncher
import androidx.biometric.BiometricManager
import androidx.core.content.edit
import androidx.preference.Preference
import androidx.preference.PreferenceFragmentCompat
import androidx.preference.SwitchPreferenceCompat
import org.mozilla.fenix.R
import org.mozilla.fenix.e2e.SystemInsetsPaddedFragment
import org.mozilla.fenix.ext.components
import org.mozilla.fenix.ext.registerForActivityResult
import org.mozilla.fenix.ext.requireComponents
import org.mozilla.fenix.ext.showToolbar
import org.mozilla.fenix.settings.biometric.DefaultBiometricUtils
import org.mozilla.fenix.settings.biometric.ext.isAuthenticatorAvailable
import org.mozilla.fenix.settings.biometric.ext.isDeviceLockCapable
import org.mozilla.fenix.settings.requirePreference

/**
 * Lets the user turn the YX app lock on/off. Mirrors
 * [org.mozilla.fenix.settings.PrivateBrowsingFragment]'s lock toggle: changing
 * the switch first asks for biometric / device-credential authentication, and
 * the stored value only flips after authentication succeeds.
 *
 * The value is stored under [R.string.pref_key_app_lock_enabled] in the same
 * SharedPreferences [org.mozilla.fenix.utils.Settings] uses, so once the
 * `Settings.appLockEnabled` property (see the wiring snippet in the Batch A
 * report) is added it reads the same key. This fragment deliberately does not
 * depend on that property yet.
 */
class AppLockFragment : PreferenceFragmentCompat(), SystemInsetsPaddedFragment {
    private lateinit var startForResult: ActivityResultLauncher<Intent>

    override fun onResume() {
        super.onResume()
        showToolbar(getString(R.string.preferences_app_lock_title))

        // If the user changes their device lock status (adds or removes a
        // device lock), re-check whether the toggle should be shown/enabled.
        updatePreferences()
    }

    override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
        setPreferencesFromResource(R.xml.app_lock_preferences, rootKey)
        startForResult =
            registerForActivityResult(
                onFailure = {},
                onSuccess = { onSuccessfulAuthenticationUsingFallbackPrompt() },
            )
        updatePreferences()
    }

    private fun updatePreferences() {
        val biometricManager = BiometricManager.from(requireContext())
        val deviceCapable = biometricManager.isDeviceLockCapable()
        val userHasEnabledCapability = biometricManager.isAuthenticatorAvailable()

        requirePreference<SwitchPreferenceCompat>(R.string.pref_key_app_lock_enabled).apply {
            isChecked = isAppLockEnabled() && biometricManager.isAuthenticatorAvailable()
            isVisible = deviceCapable
            isEnabled = userHasEnabledCapability

            setOnPreferenceChangeListener { preference, newValue ->
                val appLockEnabled = newValue as? Boolean ?: return@setOnPreferenceChangeListener false

                val titleRes =
                    if (appLockEnabled) {
                        R.string.app_lock_enable
                    } else {
                        R.string.app_lock_disable
                    }

                DefaultBiometricUtils.bindBiometricsCredentialsPromptOrShowWarning(
                    titleRes = titleRes,
                    view = requireView(),
                    onShowPinVerification = { intent -> startForResult.launch(intent) },
                    onAuthSuccess = {
                        onSuccessfulAuthenticationUsingPrimaryPrompt(
                            appLockEnabled = appLockEnabled,
                            preference = preference,
                        )
                    },
                    onAuthFailure = {},
                )

                // Cancel toggle change until biometric is successful.
                false
            }
        }

        requirePreference<Preference>(R.string.pref_key_app_lock_device_feature_enabled).apply {
            isVisible = deviceCapable && !userHasEnabledCapability

            setOnPreferenceClickListener {
                context.startActivity(Intent(Settings.ACTION_SECURITY_SETTINGS))
                true
            }
        }
    }

    private fun onSuccessfulAuthenticationUsingFallbackPrompt() {
        val newValue = !isAppLockEnabled()
        setAppLockEnabled(newValue)
        // Update switch state manually.
        requirePreference<SwitchPreferenceCompat>(R.string.pref_key_app_lock_enabled).apply {
            isChecked = !isChecked
        }
    }

    private fun onSuccessfulAuthenticationUsingPrimaryPrompt(
        appLockEnabled: Boolean,
        preference: Preference,
    ) {
        setAppLockEnabled(appLockEnabled)
        // Update switch state manually.
        (preference as? SwitchPreferenceCompat)?.isChecked = appLockEnabled
    }

    private fun isAppLockEnabled(): Boolean =
        requireComponents.settings.preferences.getBoolean(
            getString(R.string.pref_key_app_lock_enabled),
            false,
        )

    private fun setAppLockEnabled(enabled: Boolean) {
        requireContext().components.settings.preferences.edit {
            putBoolean(getString(R.string.pref_key_app_lock_enabled), enabled)
        }
    }
}
