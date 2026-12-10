/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.downloads2

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import mozilla.components.browser.state.store.BrowserStore
import mozilla.components.concept.engine.EngineSession
import mozilla.components.concept.engine.webextension.Port
import mozilla.components.concept.engine.webextension.WebExtensionRuntime
import mozilla.components.lib.state.ext.flow
import mozilla.components.support.base.log.logger.Logger
import org.json.JSONObject
import org.mozilla.fenix.yxbridge.YxBridgeController
import org.mozilla.fenix.yxbridge.YxBridgeListener
import org.mozilla.fenix.yxbridge.YxBridgeRouter

/**
 * Native side of the floating video download button (YX "Tải video", IDM-style).
 *
 * The button itself lives in the page: the YX Bridge content script shows a small
 * "↓ Tải video" pill on the biggest visible `<video>` (see `yx-bridge-content.js`).
 * A tap on it sends `yx.videoDownloadTap` `{url, title}` over the bridge port;
 * this controller resolves the tab from the port's engine session and opens the
 * same [MediaDownloadDialogFragment] as the menu / long-press entries, with the
 * video URL already known (no page scan needed).
 *
 * Lifetime: owned by `HomeActivity` (its `lifecycleScope`), mirroring
 * [org.mozilla.fenix.chinese.ChineseTapLookupController]. When the scope ends the
 * router listener is removed, so a tap can never call back into a destroyed
 * activity. The bridge install itself is app-wide and idempotent.
 *
 * @param engine Engine runtime the bridge extension is installed in.
 * @param store Browser store, used to map a port's engine session back to its tab.
 * @param scope Coroutine scope tied to the owning activity's lifetime.
 * @param onVideoDownloadTap Called with (tabId, videoUrl, title) when the user taps
 *   the floating button. The activity opens the download dialog from it.
 */
class VideoDownloadButtonController(
    engine: WebExtensionRuntime,
    private val store: BrowserStore,
    private val scope: CoroutineScope,
    private val onVideoDownloadTap: (tabId: String, url: String, title: String) -> Unit,
) {
    private val logger = Logger("yx-media-floatbtn")

    private val bridge = YxBridgeController(engine)

    private val routerListener: YxBridgeListener = { type, payload, port ->
        if (type == "yx.videoDownloadTap") {
            onVideoDownloadTap(payload, port)
        }
    }

    init {
        // The router holds listeners statically: drop ours when the owning
        // activity's scope ends, or taps would call back into a dead activity.
        scope.coroutineContext[Job]?.invokeOnCompletion {
            TAP_TYPES.forEach { YxBridgeRouter.removeListener(it, routerListener) }
        }
    }

    /** Whether the bridge install has been started (once, lazily — see [start]). */
    private var started = false

    /**
     * Starts watching tab sessions. LAZY: the bridge is only installed once a
     * real web page is open — never at app startup. (Installing it in
     * HomeActivity.onCreate, next to the tap-lookup controller's install,
     * asked the engine twice to install the same extension id, and the app
     * crashed on launch.) Sessions are registered as tabs appear; registering
     * before install only stores the handler, so nothing is lost by waiting.
     * A failure here is logged, never thrown — this runs at startup.
     */
    fun start() {
        scope.launch {
            store.flow()
                .map { state ->
                    (state.tabs + state.customTabs)
                        .mapNotNull { it.engineState.engineSession }
                }
                .distinctUntilChanged()
                .collect { sessions ->
                    runCatching {
                        val hasWebPage = (store.state.tabs + store.state.customTabs)
                            .any { it.content.url.startsWith("http") }
                        if (hasWebPage) {
                            ensureStarted()
                        }
                        registerAllSessions(sessions)
                    }.onFailure { logger.error("Video download button session update failed", it) }
                }
        }
    }

    /** Installs the bridge once (single-flight via [YxBridgeController]). */
    private fun ensureStarted() {
        if (started) {
            return
        }
        started = true
        bridge.install(
            onReady = {
                scope.launch {
                    runCatching { registerAllSessions() }
                        .onFailure { logger.error("Video download button register failed", it) }
                }
            },
            onError = {
                // Let a later navigation retry the install.
                started = false
                logger.error("Failed to install YX Bridge for video download button", it)
            },
        )
    }

    private fun registerAllSessions(sessions: List<EngineSession>? = null) {
        val current = sessions ?: (store.state.tabs + store.state.customTabs)
            .mapNotNull { it.engineState.engineSession }
        // Re-register EVERY time, never skip a session seen before:
        // BuiltInWebExtensionController keeps only the LAST registration made
        // before the bridge install completes (one stored lambda), so a
        // session registered during the install window can silently end up
        // with no message delegate at all — its pill taps then go nowhere
        // while the button still shows (2026-12-10: pill visible on
        // hoathinh3d.si, tap did nothing). Setting the same delegate again
        // is harmless (same router object; the router listener set is
        // idempotent), and the install-ready callback below re-registers
        // every current session, which is exactly the retry the old
        // "already registered" gate defeated.
        current.forEach { session ->
            runCatching {
                bridge.registerRoutedHandler(session, TAP_TYPES, routerListener)
            }.onFailure { logger.error("Failed to register video download button handler", it) }
        }
    }

    private fun onVideoDownloadTap(payload: JSONObject, port: Port) {
        val url = payload.optString("url", "")
        if (url.isEmpty()) {
            return
        }
        // The tap comes from a content-script port — usually the player
        // iframe's port, whose engine session is the tab's session. But a
        // port from a subframe (or a session recreated after a crash /
        // restore) may not resolve to any tab: silently dropping the tap is
        // the "nút tải ở ngoài bấm không được" failure (yanhh3d.you,
        // 2026-12-10). Fall back to the selected tab — the pill is only ever
        // visible on the tab the user is looking at.
        val tabId = port.engineSession?.let { session ->
            (store.state.tabs + store.state.customTabs)
                .find { it.engineState.engineSession == session }?.id
        } ?: store.state.selectedTabId
        if (tabId == null) {
            return
        }
        onVideoDownloadTap(tabId, url, payload.optString("title", ""))
    }

    companion object {
        /** Bridge message types this controller listens for (via the shared router). */
        val TAP_TYPES: Set<String> = setOf("yx.videoDownloadTap")
    }
}
