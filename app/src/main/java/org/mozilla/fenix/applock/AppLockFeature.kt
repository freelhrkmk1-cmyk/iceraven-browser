/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.applock

import android.app.Activity
import android.app.KeyguardManager
import android.content.SharedPreferences
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators.BIOMETRIC_WEAK
import androidx.biometric.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.core.content.getSystemService
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import mozilla.components.support.base.log.logger.Logger
import org.mozilla.fenix.R
import org.mozilla.fenix.components.AppStore
import org.mozilla.fenix.components.appstate.AppAction.AppLockAction
import org.mozilla.fenix.settings.biometric.ext.isAuthenticatorAvailable

/** An interface to access and observe the enabled/disabled state of the app lock feature. */
interface AppLockStorage {
    /** Returns the current enabled state of the app lock feature. */
    val isFeatureEnabled: Boolean

    /**
     * Registers a listener that is invoked whenever the enabled state changes.
     *
     * @param listener A lambda that receives the new boolean value when it changes.
     */
    fun addFeatureStateListener(listener: (Boolean) -> Unit)

    /**
     * Starts observing shared preferences for changes in the feature flag.
     *
     * NB: some devices may garbage collect preference listeners very aggressively, so this method should be invoked
     * each time the feature becomes active.
     */
    fun startObservingSharedPrefs()
}

/**
 * A default implementation of [AppLockStorage]. Mirrors [org.mozilla.fenix.pbmlock.DefaultPrivateBrowsingLockStorage].
 *
 * @param preferences The [SharedPreferences] instance from which to read the preference value.
 * @param appLockPrefKey The key in [SharedPreferences] representing the feature flag.
 */
class DefaultAppLockStorage(
    private val preferences: SharedPreferences,
    private val appLockPrefKey: String,
) : AppLockStorage {
    private var listener: ((Boolean) -> Unit)? = null
    private val onFeatureStateChanged = SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
        if (key == appLockPrefKey) {
            listener?.invoke(prefs.getBoolean(appLockPrefKey, false))
        }
    }

    override val isFeatureEnabled: Boolean
        get() = preferences.getBoolean(appLockPrefKey, false)

    override fun addFeatureStateListener(listener: (Boolean) -> Unit) {
        this.listener = listener
    }

    override fun startObservingSharedPrefs() {
        preferences.registerOnSharedPreferenceChangeListener(onFeatureStateChanged)
    }
}

/**
 * A lifecycle-aware feature that locks the whole app behind device authentication
 * (face / fingerprint / device PIN, pattern or password) whenever the app is
 * launched or returns from the background.
 *
 * This mirrors [org.mozilla.fenix.pbmlock.PrivateBrowsingLockFeature]: the lock
 * state lives in the [AppStore] ([AppAction.AppLockAction]), the feature locks
 * on [onStop] and prompts on [onResume]. Unlike the private-browsing lock it
 * needs no navigation destination (nav_graph.xml is untouched): the prompt is
 * shown with [BiometricPrompt] directly from the [FragmentActivity] — the same
 * constructor [org.mozilla.fenix.settings.biometric.AutomotiveSensitiveDataAuthenticator]
 * uses — and a full-screen opaque overlay ([R.layout.app_lock_overlay]) covers
 * the content until authentication succeeds.
 *
 * Authenticators are [BIOMETRIC_WEAK] or [DEVICE_CREDENTIAL]: BIOMETRIC_STRONG
 * would exclude 2D face unlock, which the user explicitly wants. The device
 * credential (PIN / pattern / password) is the fallback inside the same prompt,
 * so no separate Keyguard intent is needed.
 *
 * Fail-open: if no authenticator is enrolled or the hardware is unavailable the
 * app is never locked, so the normal launch flow cannot be bricked. Cancel:
 * dismissing the prompt finishes the activity instead of entering the app.
 */
class AppLockFeature(
    private val activity: FragmentActivity,
    private val appStore: AppStore,
    private val storage: AppLockStorage,
) : DefaultLifecycleObserver {
    private val logger = Logger("AppLockFeature")
    private val biometricManager = BiometricManager.from(activity)

    private var isFeatureEnabled = false
    private var isResumed = false
    private var authInProgress = false
    private var overlayView: View? = null

    /**
     * Whether an authenticator the prompt can use is enrolled right now:
     * a biometric (weak, so 2D face counts) or a device credential.
     * Checked live on every lock/prompt decision, so removing the last
     * biometric / device lock while the app runs unlocks the app instead
     * of trapping the user behind a prompt that can never succeed.
     */
    private val isAuthenticatorAvailable: Boolean
        get() = biometricManager.isAuthenticatorAvailable()

    init {
        isFeatureEnabled = storage.isFeatureEnabled

        // Lock on a cold start when the feature is on and usable; never lock
        // when no authenticator is available.
        val shouldLock = isFeatureEnabled && isAuthenticatorAvailable
        if (appStore.state.isAppLocked != shouldLock) {
            appStore.dispatch(AppLockAction.UpdateAppLock(isLocked = shouldLock))
        }
        if (shouldLock) {
            showOverlay()
        }

        storage.addFeatureStateListener { isEnabled ->
            isFeatureEnabled = isEnabled
            if (isEnabled && isAuthenticatorAvailable) {
                // Mark locked, but do not overlay or prompt while the user is
                // still using the app (e.g. they just enabled the lock in
                // Settings): like the private-browsing lock, the lock engages
                // when the app is next backgrounded.
                markLocked()
            } else {
                // Turned off (or authenticator removed): let the user straight in.
                unlock()
            }
        }
    }

    override fun onResume(owner: LifecycleOwner) {
        super.onResume(owner)
        isResumed = true
        storage.startObservingSharedPrefs()

        if (!isFeatureEnabled) return
        if (!isAuthenticatorAvailable) {
            // Authenticator was removed while the app was away: fail open.
            unlock()
            return
        }
        if (appStore.state.isAppLocked) {
            showOverlay()
            requestAuthentication()
        }
    }

    override fun onPause(owner: LifecycleOwner) {
        isResumed = false
        // Cover the content before the recents screenshot is taken, so the
        // last screen is never visible in the task switcher while locked.
        // Skipped on config change (rotation) and while a prompt is already up.
        if (
            isFeatureEnabled && isAuthenticatorAvailable && !authInProgress &&
            owner is Activity && !owner.isChangingConfigurations
        ) {
            markLocked()
            showOverlay()
        }
        super.onPause(owner)
    }

    override fun onStop(owner: LifecycleOwner) {
        super.onStop(owner)

        if (!isFeatureEnabled) return

        // Lock when the activity hits onStop unless it's a config-change restart.
        // The prompt itself is a system dialog, so it does not trigger onStop.
        if (owner is Activity && !owner.isChangingConfigurations) {
            markLocked()
            showOverlay()
        }
    }

    override fun onDestroy(owner: LifecycleOwner) {
        hideOverlay()
        super.onDestroy(owner)
    }

    /** Records the locked state in the [AppStore] without showing UI. */
    private fun markLocked() {
        if (!appStore.state.isAppLocked) {
            appStore.dispatch(AppLockAction.UpdateAppLock(isLocked = true))
        }
    }

    private fun unlock() {
        authInProgress = false
        hideOverlay()
        if (appStore.state.isAppLocked) {
            appStore.dispatch(AppLockAction.UpdateAppLock(isLocked = false))
        }
    }

    /** Shows the [BiometricPrompt], or fails open when it cannot be used. */
    fun requestAuthentication() {
        if (!isFeatureEnabled || !isAuthenticatorAvailable) {
            unlock()
            return
        }
        if (authInProgress || activity.isFinishing) return

        // Same screensaver edge case as UnlockPrivateTabsFragment: when a screen
        // saver is used with a screen lock, cancelling the saver can briefly
        // resume the app while the device is still locked, which would let the
        // prompt draw above the lock screen. Wait for the next resume instead.
        val keyguardManager = activity.getSystemService<KeyguardManager>()
        if (keyguardManager?.isDeviceLocked == true) return

        authInProgress = true
        val promptInfo =
            BiometricPrompt.PromptInfo.Builder()
                // BIOMETRIC_WEAK (not STRONG) so 2D face unlock works.
                // DEVICE_CREDENTIAL adds PIN / pattern / password fallback in
                // the same prompt. No negative button: it is forbidden together
                // with DEVICE_CREDENTIAL and would throw.
                .setAllowedAuthenticators(BIOMETRIC_WEAK or DEVICE_CREDENTIAL)
                .setTitle(activity.getString(R.string.app_lock_title))
                .setSubtitle(activity.getString(R.string.app_lock_subtitle))
                .build()

        BiometricPrompt(
            activity,
            ContextCompat.getMainExecutor(activity),
            AppLockAuthCallback(),
        ).authenticate(promptInfo)
    }

    private fun showOverlay() {
        if (overlayView != null) return
        val decorView = activity.window.decorView as ViewGroup
        val overlay =
            LayoutInflater.from(activity).inflate(R.layout.app_lock_overlay, decorView, false)
        overlay.findViewById<Button>(R.id.app_lock_unlock_button).setOnClickListener {
            requestAuthentication()
        }
        decorView.addView(overlay)
        overlayView = overlay
    }

    private fun hideOverlay() {
        val overlay = overlayView ?: return
        overlayView = null
        (overlay.parent as? ViewGroup)?.removeView(overlay)
    }

    private inner class AppLockAuthCallback : BiometricPrompt.AuthenticationCallback() {
        override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
            logger.debug("App lock authentication succeeded")
            authInProgress = false
            unlock()
        }

        override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
            logger.error("App lock authentication error $errorCode: $errString")
            authInProgress = false
            when (errorCode) {
                // The user backed out: do not enter the app.
                BiometricPrompt.ERROR_USER_CANCELED,
                BiometricPrompt.ERROR_NEGATIVE_BUTTON,
                BiometricPrompt.ERROR_CANCELED,
                -> activity.finish()

                // Too many failed attempts: stay locked; the overlay's Unlock
                // button lets the user retry (device credential still works).
                BiometricPrompt.ERROR_LOCKOUT,
                BiometricPrompt.ERROR_LOCKOUT_PERMANENT,
                -> Unit

                // No usable authenticator any more (hardware gone, nothing
                // enrolled, ...): fail open so launch is never bricked.
                BiometricPrompt.ERROR_HW_UNAVAILABLE,
                BiometricPrompt.ERROR_HW_NOT_PRESENT,
                BiometricPrompt.ERROR_NO_BIOMETRICS,
                BiometricPrompt.ERROR_NO_DEVICE_CREDENTIAL,
                BiometricPrompt.ERROR_UNABLE_TO_PROCESS,
                BiometricPrompt.ERROR_TIMEOUT,
                BiometricPrompt.ERROR_VENDOR,
                -> unlock()

                else -> Unit
            }
        }

        // Not final: the prompt stays open and the user can try again.
        override fun onAuthenticationFailed() {
            logger.debug("App lock authentication failed (retryable)")
        }
    }
}

/**
 * Use cases pertaining to [AppLockFeature]. Mirrors [org.mozilla.fenix.pbmlock.PrivateBrowsingLockUseCases].
 *
 * @param appStore the application's [AppStore].
 */
class AppLockUseCases(appStore: AppStore) {

    /** Use case to be called at the end of a successful authentication. */
    class AuthenticatedUseCase internal constructor(private val appStore: AppStore) {
        /** Unlocks the app after a successful authentication. */
        operator fun invoke() {
            appStore.dispatch(AppLockAction.UpdateAppLock(isLocked = false))
        }
    }

    val authenticatedUseCase by lazy { AuthenticatedUseCase(appStore) }
}
