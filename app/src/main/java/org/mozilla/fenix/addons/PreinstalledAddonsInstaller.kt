/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.addons

import android.content.Context
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import mozilla.components.concept.engine.webextension.EnableSource
import mozilla.components.concept.engine.webextension.InstallationMethod
import mozilla.components.concept.engine.webextension.WebExtensionInstallException
import mozilla.components.feature.addons.Addon
import mozilla.components.support.base.log.logger.Logger
import mozilla.components.support.webextensions.WebExtensionSupport
import org.mozilla.fenix.components.Components
import java.util.concurrent.TimeoutException
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * YX: installs the browser's preinstalled add-ons on first run and enables them.
 *
 * Runs in the background some time after startup (see [STARTUP_DELAY_MS]) so it never slows down
 * app launch. It is safe to run on every launch: once an add-on is installed, disabled as
 * incompatible, or removed by the user, the installer becomes a no-op for it (a cheap
 * [android.content.SharedPreferences] read).
 *
 * How an add-on is installed: the add-on is resolved through the app's normal AMO provider
 * ([Components.addonsProvider], i.e. the Iceraven AMO collection) via a GUID search, and then
 * installed with [mozilla.components.feature.addons.AddonManager.installAddon] using the same
 * [InstallationMethod.MANAGER] path the add-ons manager UI uses. That call downloads the XPI
 * from addons.mozilla.org and asks Gecko to install it; a freshly installed extension is enabled
 * by default, and the installer additionally calls
 * [mozilla.components.feature.addons.AddonManager.enableAddon] if it ever comes back disabled.
 * Installed add-ons are registered for future updates by the add-on manager itself, so they keep
 * updating from AMO like any user-installed add-on.
 *
 * Offline behaviour: a failed install (no network, AMO unreachable, install timeout) is only a
 * retryable failure. The attempt is recorded and the installer tries again on a later launch
 * with exponential back-off (1h, then 6h, then every 24h). Nothing ever blocks startup and
 * nothing ever throws out of [ensureInstalled].
 *
 * User choice is respected: if the user uninstalls an add-on the installer installed, the
 * installer notices the next time it runs, records it as user-removed, and never reinstalls it.
 * Likewise, an add-on the user installed themselves counts as done and is left exactly as the
 * user configured it (the installer never force-enables an add-on it did not install).
 *
 * Ad blocking beyond the add-on: there is no "core-level blocking" here on purpose. uBlock
 * Origin does the blocking through the normal GeckoView web-extension API; Enhanced Tracking
 * Protection, the shield UI, cookie isolation and Safe Browsing are the platform features that
 * already ship in the browser and are untouched by this installer.
 */
class PreinstalledAddonsInstaller(
    private val context: Context,
    private val components: Components,
) {
    private val logger = Logger("PreinstalledAddonsInstaller")

    private val prefs by lazy {
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    }

    /**
     * Makes sure every preinstalled add-on is installed. Safe to call on every launch; cheap
     * no-op once everything reached a terminal state. Never throws.
     */
    @Suppress("TooGenericExceptionCaught")
    suspend fun ensureInstalled() {
        for (feature in PREINSTALLED_FEATURES) {
            try {
                ensureFeatureInstalled(feature)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // A failed add-on install must never break startup or the app.
                logger.error("Failed to ensure preinstalled add-on ${feature.key} is installed", e)
            }
        }
    }

    @Suppress("TooGenericExceptionCaught")
    private suspend fun ensureFeatureInstalled(feature: PreinstalledFeature) {
        when (getState(feature.key)) {
            InstallState.INSTALLED -> {
                // If the user uninstalled it after we installed it, respect that choice
                // and never reinstall it. A failed or timed-out lookup is NOT an
                // uninstall — leave the state alone and check again next launch.
                val installedGuid = prefs.getString(installedGuidKey(feature.key), null)
                val installedAddon = try {
                    withTimeout(WEB_EXTENSION_INIT_TIMEOUT_MS) {
                        installedGuid?.let { components.addonManager.getAddonByID(it) }
                    }
                } catch (e: TimeoutCancellationException) {
                    logger.warn(
                        "Timed out verifying preinstalled add-on ${feature.key}; " +
                            "will check again later",
                    )
                    return
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    logger.warn(
                        "Could not verify preinstalled add-on ${feature.key}; " +
                            "will check again later",
                        e,
                    )
                    return
                }
                if (installedAddon == null) {
                    setState(feature.key, InstallState.USER_REMOVED)
                    logger.info(
                        "Preinstalled add-on ${feature.key} was removed by the user; " +
                            "not reinstalling",
                    )
                }
                return
            }
            InstallState.INCOMPATIBLE, InstallState.USER_REMOVED -> return
            InstallState.PENDING -> Unit
        }

        if (!isRetryDue(feature.key)) return
        recordAttempt(feature.key)

        // Wait until the extension runtime knows the installed extensions. Guarded with a
        // timeout so a never-initialized runtime degrades to "retry later" instead of hanging.
        val runtimeReady = withTimeoutOrNull(WEB_EXTENSION_INIT_TIMEOUT_MS) {
            WebExtensionSupport.awaitInitialization()
            true
        } ?: false
        if (!runtimeReady) {
            logger.warn("Extension runtime not ready; will retry preinstalled add-ons later")
            return
        }

        var sawPermanentFailure = false
        var sawTransientFailure = false
        for (guid in feature.guids) {
            // Already installed (e.g. the user installed it themselves before first run)?
            // Then there is nothing to do; leave the user's configuration alone.
            if (runCatching { components.addonManager.getAddonByID(guid) }.getOrNull() != null) {
                markInstalled(feature, guid)
                return
            }

            val addon = runCatching { components.addonsProvider.getAddonByID(guid) }.getOrNull()
            if (addon == null || addon.downloadUrl.isBlank()) {
                // AMO lookup failed (offline, or the listing is gone). Retryable, and cheap
                // enough to try the next candidate too.
                logger.warn(
                    "Could not resolve download URL for preinstalled add-on $guid; " +
                        "will retry later",
                )
                sawTransientFailure = true
                continue
            }

            when (val result = installAddon(addon)) {
                is InstallResult.Success -> {
                    markInstalled(feature, guid)
                    return
                }
                is InstallResult.PermanentFailure -> {
                    // E.g. Gecko reports the add-on as incompatible with Android. Try the
                    // next candidate, if the feature has one.
                    sawPermanentFailure = true
                    logger.warn(
                        "Preinstalled add-on $guid cannot be installed on this device",
                        result.error,
                    )
                }
                is InstallResult.TransientFailure -> {
                    // Network down, install timed out, unknown error: stop here (the other
                    // candidates would fail the same way) and retry on a later launch.
                    sawTransientFailure = true
                    logger.warn(
                        "Preinstalled add-on $guid install failed; will retry later",
                        result.error,
                    )
                    break
                }
            }
        }

        // Only give up permanently when every attempted candidate failed for a permanent
        // reason (e.g. incompatible). Anything else stays pending for the back-off retry.
        if (sawPermanentFailure && !sawTransientFailure) {
            setState(feature.key, InstallState.INCOMPATIBLE)
            logger.warn(
                "Preinstalled add-on ${feature.key} cannot be installed on this device; " +
                    "giving up. Page translation (if this was TWP) falls back to the built-in " +
                    "Firefox Translations feature, which ships in the browser and needs no add-on.",
            )
        }
    }

    /**
     * Installs [addon] from AMO and enables it if Gecko left it disabled. The install itself
     * runs on the main thread, matching the add-ons manager UI; the network download happens
     * inside Gecko.
     */
    @Suppress("TooGenericExceptionCaught")
    private suspend fun installAddon(addon: Addon): InstallResult {
        val installedAddon: Addon? = try {
            withTimeoutOrNull(INSTALL_TIMEOUT_MS) {
                withContext(Dispatchers.Main) {
                    suspendCancellableCoroutine { cont ->
                        val operation = components.addonManager.installAddon(
                            url = addon.downloadUrl,
                            installationMethod = InstallationMethod.MANAGER,
                            onSuccess = { installed ->
                                if (cont.isActive) cont.resume(installed)
                            },
                            onError = { error ->
                                if (cont.isActive) cont.resumeWithException(error)
                            },
                        )
                        cont.invokeOnCancellation { operation.cancel() }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return classifyInstallError(e)
        }

        if (installedAddon == null) {
            return InstallResult.TransientFailure(
                // NOTE: kotlinx.coroutines.TimeoutCancellationException's
                // (message) constructor is internal, so a plain
                // TimeoutException carries the timeout instead.
                TimeoutException("Timed out while installing ${addon.id}"),
            )
        }

        if (!installedAddon.isEnabled()) {
            runCatching { enableAddon(installedAddon) }.onFailure {
                // Installed is what matters; the user can still enable it by hand.
                logger.warn("Installed ${addon.id} but could not enable it", it)
            }
        }
        return InstallResult.Success
    }

    private suspend fun enableAddon(addon: Addon) {
        withTimeoutOrNull(ENABLE_TIMEOUT_MS) {
            withContext(Dispatchers.Main) {
                suspendCancellableCoroutine<Unit> { cont ->
                    components.addonManager.enableAddon(
                        addon = addon,
                        // The app enables it because it preinstalls it, not the user.
                        source = EnableSource.APP_SUPPORT,
                        onSuccess = { if (cont.isActive) cont.resume(Unit) },
                        onError = { error -> if (cont.isActive) cont.resumeWithException(error) },
                    )
                }
            }
        } ?: throw TimeoutException("Timed out while enabling ${addon.id}")
    }

    /**
     * Permanent install failures are the ones that can never succeed for this add-on on this
     * device, no matter how often we retry: Gecko's typed [WebExtensionInstallException]
     * subclasses (mapped from GeckoView `InstallException` error codes by
     * `GeckoWebExtensionException`). Everything else (network failure, corrupt download,
     * timeout, unknown error) is transient and worth retrying later.
     */
    private fun classifyInstallError(error: Throwable): InstallResult {
        return when (error) {
            is WebExtensionInstallException.Incompatible,
            is WebExtensionInstallException.Blocklisted,
            is WebExtensionInstallException.UnsupportedAddonType,
            is WebExtensionInstallException.AdminInstallOnly,
            is WebExtensionInstallException.SoftBlocked,
            -> InstallResult.PermanentFailure(error)
            else -> InstallResult.TransientFailure(error)
        }
    }

    private fun markInstalled(feature: PreinstalledFeature, guid: String) {
        prefs.edit()
            .putString(stateKey(feature.key), STATE_INSTALLED)
            .putString(installedGuidKey(feature.key), guid)
            .apply()
        logger.info("Preinstalled add-on ${feature.key} ($guid) is installed")
    }

    private fun getState(key: String): InstallState {
        return when (prefs.getString(stateKey(key), null)) {
            STATE_INSTALLED -> InstallState.INSTALLED
            STATE_INCOMPATIBLE -> InstallState.INCOMPATIBLE
            STATE_USER_REMOVED -> InstallState.USER_REMOVED
            else -> InstallState.PENDING
        }
    }

    private fun setState(key: String, state: InstallState) {
        val value = when (state) {
            InstallState.INSTALLED -> STATE_INSTALLED
            InstallState.INCOMPATIBLE -> STATE_INCOMPATIBLE
            InstallState.USER_REMOVED -> STATE_USER_REMOVED
            InstallState.PENDING -> null
        }
        prefs.edit().putString(stateKey(key), value).apply()
    }

    private fun recordAttempt(key: String) {
        prefs.edit()
            .putInt(attemptsKey(key), prefs.getInt(attemptsKey(key), 0) + 1)
            .putLong(lastAttemptKey(key), System.currentTimeMillis())
            .apply()
    }

    /**
     * Back-off for retryable failures: retry on the next launch after 1h, then after 6h, then
     * at most once a day. The first attempt (no previous attempt recorded) is always due.
     */
    private fun isRetryDue(key: String): Boolean {
        val lastAttempt = prefs.getLong(lastAttemptKey(key), 0L)
        if (lastAttempt == 0L) return true
        val attempts = prefs.getInt(attemptsKey(key), 0)
        val delayMs = when {
            attempts <= 1 -> RETRY_DELAY_AFTER_FIRST_FAILURE_MS
            attempts == 2 -> RETRY_DELAY_AFTER_SECOND_FAILURE_MS
            else -> RETRY_DELAY_MAX_MS
        }
        return System.currentTimeMillis() - lastAttempt >= delayMs
    }

    private fun stateKey(key: String) = "${key}_state"

    private fun installedGuidKey(key: String) = "${key}_installed_guid"

    private fun attemptsKey(key: String) = "${key}_attempts"

    private fun lastAttemptKey(key: String) = "${key}_last_attempt_ms"

    private enum class InstallState {
        PENDING,
        INSTALLED,
        INCOMPATIBLE,
        USER_REMOVED,
    }

    private sealed interface InstallResult {
        data object Success : InstallResult
        data class PermanentFailure(val error: Throwable) : InstallResult
        data class TransientFailure(val error: Throwable) : InstallResult
    }

    /**
     * A preinstalled feature and the AMO GUIDs to try for it, in order. The first GUID that
     * installs wins.
     */
    private data class PreinstalledFeature(
        val key: String,
        val guids: List<String>,
    )

    companion object {
        private const val PREFS_NAME = "yx_preinstalled_addons"

        private const val STATE_INSTALLED = "installed"
        private const val STATE_INCOMPATIBLE = "incompatible"
        private const val STATE_USER_REMOVED = "user_removed"

        /**
         * Delay after app start before the first install attempt. The installer only runs in
         * the background after this delay, so it never slows down startup.
         */
        const val STARTUP_DELAY_MS = 20_000L

        private const val WEB_EXTENSION_INIT_TIMEOUT_MS = 30_000L
        private const val INSTALL_TIMEOUT_MS = 120_000L
        private const val ENABLE_TIMEOUT_MS = 30_000L

        private const val RETRY_DELAY_AFTER_FIRST_FAILURE_MS = 60 * 60 * 1000L // 1 hour
        private const val RETRY_DELAY_AFTER_SECOND_FAILURE_MS = 6 * 60 * 60 * 1000L // 6 hours
        private const val RETRY_DELAY_MAX_MS = 24 * 60 * 60 * 1000L // 1 day

        /**
         * The add-ons YX preinstalls. GUIDs verified against the live AMO API on 2026-12-09.
         */
        private val PREINSTALLED_FEATURES = listOf(
            PreinstalledFeature(
                key = "ublock_origin",
                guids = listOf(
                    // uBlock Origin (slug "ublock-origin"). In the Iceraven AMO collection
                    // (user 18187371, "Iceraven_Addon_Collection"); current version 1.77.4,
                    // compatibility android min 115.0, so it installs on Android.
                    "uBlock0@raymondhill.net",
                ),
            ),
            PreinstalledFeature(
                key = "twp",
                guids = listOf(
                    // TWP - Translate For Mobile (slug "twp-translate-for-mobile"): the
                    // Android build of TWP - Translate Web Pages, by the same author
                    // (FilipePS). Current version 10.1.0.5 (2025-03-16), compatibility
                    // android min 120.0, so it installs on Android. It is NOT a member of
                    // the Iceraven AMO collection, but AddonsProvider.getAddonByID queries
                    // the AMO search endpoint by GUID and works for any AMO add-on, so the
                    // installer resolves it exactly like a collection member. This is the
                    // build the author's own README tells Android users to install.
                    "twp-mobile@addon",
                    // TWP - Translate Web Pages (slug "traduzir-paginas-web", the desktop
                    // listing, a member of the Iceraven collection). Fallback candidate
                    // only: its current version 10.2.1.0 (2026-08-16) declares
                    // compatibility {"firefox": {"min": "64.0", "max": "*"}} with NO
                    // "android" entry at all, so Gecko refuses to install it on Android
                    // (WebExtensionInstallException.Incompatible, GeckoView
                    // ERROR_INCOMPATIBLE). It stays listed so that, if the mobile listing
                    // ever disappears from AMO, the installer still attempts the desktop
                    // build and records the real Gecko error instead of silently skipping
                    // translation. If neither candidate installs, page translation falls
                    // back to the built-in Firefox Translations feature (see
                    // org.mozilla.fenix.translations / TranslationsBinding), which ships
                    // in this tree and needs no add-on.
                    "{036a55b4-5e72-4d05-a06c-cba2dfcc134a}",
                ),
            ),
        )
    }
}
