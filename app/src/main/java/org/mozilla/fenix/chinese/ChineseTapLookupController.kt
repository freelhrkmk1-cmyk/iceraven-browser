/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.chinese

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
 * Chinese learning Phase 2 — tap-a-character.
 *
 * A tap on a single Chinese character on any web page shows the same lookup
 * bottom sheet as Phase 1's long-press lookup (pinyin, Hán Việt, Vietnamese
 * meaning, pronunciation). The tap itself is detected in the page by the
 * YX Bridge content script (see `yx-bridge-content.js`): the listener is
 * passive — it never prevents or hijacks the click — and only fires for taps
 * that land on CJK text outside links/buttons/inputs.
 *
 * Wiring (see `YX_BRIDGE_PROTOCOL.md`):
 * 1. [start] installs the bridge (idempotent) and observes every tab /
 *    custom-tab session in the store. For each session it registers the
 *    shared [YxBridgeRouter] and, when the port is already connected, sends
 *    `yx.charTapEnable` so the page installs its tap listener.
 * 2. Pages loaded afterwards announce themselves with `yx.ready` (sent by
 *    the content script on connect); the controller answers on that port
 *    with `yx.charTapEnable`. This covers the race where a page loads before
 *    the router was registered for its session.
 * 3. On `yx.charAtPoint` (content → native event: `{char, word, context}`),
 *    the word is looked up in [OpenCidianDictionary]. Only when it matches
 *    does [onLookupRequested] fire — a tap on a character the dictionary
 *    does not know shows nothing instead of an empty sheet.
 *
 * Lifetime: owned by `HomeActivity` (its `lifecycleScope`). When the scope
 * ends (activity destroyed, e.g. on locale change) the router listener is
 * removed, so a tap can never call back into a destroyed activity. The
 * bridge install itself is app-wide and idempotent; a new activity simply
 * re-registers.
 *
 * Limitations (honest): tabs whose pages loaded before the bridge was first
 * installed may not have the content script at all — those need a reload or
 * a navigation before tap lookup works there. Tap lookup never reloads a
 * tab on its own. See the protocol doc.
 *
 * @param engine Engine runtime the bridge extension is installed in.
 * @param store Browser store, used to find every tab / custom-tab session.
 * @param dictionary Offline OpenCidian dictionary (lazy — loads on first tap).
 * @param scope Coroutine scope tied to the owning activity's lifetime.
 * @param onLookupRequested Called with the matched dictionary word when a tap resolves.
 */
class ChineseTapLookupController(
    engine: WebExtensionRuntime,
    private val store: BrowserStore,
    private val dictionary: OpenCidianDictionary,
    private val scope: CoroutineScope,
    private val onLookupRequested: (String) -> Unit,
) {
    private val logger = Logger("yx-chinese-tap")

    private val bridge = YxBridgeController(engine)

    /** Monotonic tap counter: only the latest tap may open the sheet. */
    private var lookupSeq = 0

    private val routerListener: YxBridgeListener = { type, payload, port ->
        when (type) {
            "yx.ready" -> onPageReady(port)
            "yx.charAtPoint" -> onCharAtPoint(payload)
            "yx.charTapEnabled", "yx.charTapDisabled" -> {
                val what = if (type == "yx.charTapEnabled") "enabled" else "disabled"
                logger.debug("Tap-a-character $what")
            }
        }
    }

    init {
        // The router holds listeners statically: drop ours when the owning
        // activity's scope ends, or taps would call back into a dead activity.
        scope.coroutineContext[Job]?.invokeOnCompletion {
            TAP_TYPES.forEach { YxBridgeRouter.removeListener(it, routerListener) }
        }
    }

    /** Installs the bridge and starts watching tab sessions. Safe to call once. */
    fun start() {
        bridge.install(
            onReady = {
                scope.launch {
                    runCatching { registerAllSessions() }
                        .onFailure { logger.error("Tap lookup register failed", it) }
                }
            },
            onError = { logger.error("Failed to install YX Bridge for tap lookup", it) },
        )
        scope.launch {
            store.flow()
                .map { state ->
                    (state.tabs + state.customTabs)
                        .mapNotNull { it.engineState.engineSession }
                }
                .distinctUntilChanged()
                .collect { sessions ->
                    runCatching { registerAllSessions(sessions) }
                        .onFailure { logger.error("Tap lookup session update failed", it) }
                }
        }
    }

    private fun registerAllSessions(sessions: List<EngineSession>? = null) {
        val current = sessions ?: (store.state.tabs + store.state.customTabs)
            .mapNotNull { it.engineState.engineSession }
        // Re-register EVERY time, never skip a session seen before — same
        // reason as VideoDownloadButtonController: BuiltInWebExtensionController
        // keeps only the LAST pre-install registration, so a session marked
        // "registered" during the install window could silently have no
        // message delegate (tap lookup dead on that tab). Re-registering the
        // same router is harmless, and re-sending charTapEnable to an
        // already-connected port is idempotent.
        current.forEach { session ->
            runCatching {
                bridge.registerRoutedHandler(session, TAP_TYPES, routerListener)
                // Port already connected (page loaded before we registered):
                // enable now. Otherwise the page's `yx.ready` hello enables it
                // when the port connects.
                if (bridge.isPortConnected(session)) {
                    sendEnable(session)
                }
            }.onFailure { logger.error("Failed to register tap lookup handler", it) }
        }
    }

    /** A page just connected its bridge port: enable tap lookup on that port. */
    private fun onPageReady(port: Port) {
        try {
            port.postMessage(
                JSONObject()
                    .put("type", "yx.charTapEnable")
                    .put("requestId", bridge.newRequestId()),
            )
        } catch (e: Exception) {
            logger.debug("Could not enable tap lookup on a fresh port", e)
        }
    }

    private fun sendEnable(session: EngineSession) {
        val sent = bridge.sendContentMessage(
            JSONObject()
                .put("type", "yx.charTapEnable")
                .put("requestId", bridge.newRequestId()),
            session,
        )
        if (!sent) {
            logger.debug("YX Bridge port not connected; tap lookup will enable on yx.ready")
        }
    }

    /** A tap on a CJK character: look the word up, show the sheet only on a hit. */
    private fun onCharAtPoint(payload: JSONObject) {
        val word = payload.optString("word", "").trim()
        val char = payload.optString("char", "")
        val text = word.ifEmpty { char }.trim()
        if (text.isEmpty() || !dictionary.containsChinese(text)) {
            return
        }
        val seq = ++lookupSeq
        scope.launch {
            val result = runCatching { dictionary.lookup(text) }.getOrNull() ?: return@launch
            if (seq != lookupSeq) {
                return@launch // a newer tap superseded this one.
            }
            onLookupRequested(result.matchedText)
        }
    }

    companion object {
        /** Bridge message types this controller listens for (via the shared router). */
        val TAP_TYPES: Set<String> = setOf(
            "yx.ready",
            "yx.charAtPoint",
            "yx.charTapEnabled",
            "yx.charTapDisabled",
        )
    }
}
