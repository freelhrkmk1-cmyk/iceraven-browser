/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

package org.mozilla.fenix.yxbridge

import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArraySet
import mozilla.components.concept.engine.EngineSession
import mozilla.components.concept.engine.webextension.MessageHandler
import mozilla.components.concept.engine.webextension.Port
import mozilla.components.concept.engine.webextension.WebExtension
import mozilla.components.concept.engine.webextension.WebExtensionRuntime
import mozilla.components.support.base.log.logger.Logger
import mozilla.components.support.webextensions.BuiltInWebExtensionController
import org.json.JSONObject

/**
 * Shared scaffold for YX features that need to talk to web pages.
 *
 * GeckoView has no `evaluateJS`. Every page interaction in YX goes through the single built-in
 * "YX Bridge" WebExtension ([EXTENSION_ID]) installed from
 * `app/src/main/assets/extensions/yx-bridge/`: one content script, one native port
 * ([DEFAULT_PORT]), and JSON messages documented in [YX_BRIDGE_PROTOCOL.md].
 *
 * Features (novel TXT download, later media/link capture, …) do NOT install their own
 * extension. They share this controller and add their own message types to the protocol:
 *
 * 1. Create a [YxContentMessageHandler] subclass handling your `yx.*` message types,
 *    or a [YxBridgeListener] lambda for the shared [YxBridgeRouter] (preferred:
 *    several features can listen on the same tab at once — see [registerRoutedHandler]).
 * 2. Call [install] once (idempotent; lazy — call it only when the user invokes the feature,
 *    never at app startup). Exception: tap-a-character lookup is a browsing feature, so
 *    [org.mozilla.fenix.chinese.ChineseTapLookupController] installs the bridge when the
 *    browser activity starts, so pages the user opens afterwards have the script.
 * 3. Call [registerRoutedHandler] for the tab's [EngineSession], then [sendContentMessage].
 *
 * Message flow: native code sends `{type, requestId, ...}` to the content script over the
 * port; the content script replies with `{type, requestId, ...}` (possibly chunked, see
 * [YX_BRIDGE_PROTOCOL.md]). Replies arrive on [MessageHandler.onPortMessage] as [JSONObject].
 *
 * @param engine The engine runtime the built-in extension is installed in
 *   (usually `components.core.engine`).
 */
class YxBridgeController(
    private val engine: WebExtensionRuntime,
) {
    private val logger = Logger("yx-bridge")

    /**
     * The underlying mozilla-components controller. Kept visible so features can use
     * lower-level operations (e.g. [BuiltInWebExtensionController.disconnectPort]) when needed.
     */
    val extensionController =
        BuiltInWebExtensionController(
            EXTENSION_ID,
            EXTENSION_URL,
            DEFAULT_PORT,
        )

    /**
     * Installs the YX Bridge extension if it is not installed yet.
     *
     * Single-flight, process-wide (see companion): several features share this
     * bridge, and two controllers used to call install() back-to-back at
     * startup, before either install had completed, so the engine was asked
     * twice to install the same extension id — and the app crashed on launch.
     * Only one install ever runs now; later callers either get the installed
     * extension immediately or have their onReady queued until it completes.
     * Any failure (including a synchronous throw) goes to onError, never out.
     *
     * Note: content scripts only run in pages loaded *after* the extension is installed
     * (or in already-open tabs once Gecko injects the script — not guaranteed). Callers that
     * need the port on an already-open tab should check [isPortConnected] after install and,
     * if it is still false, reload the tab once and retry.
     */
    fun install(
        onReady: (WebExtension) -> Unit = {},
        onError: (Throwable) -> Unit = { logger.error("Failed to install YX Bridge extension", it) },
    ) {
        var queued = false
        var already: WebExtension? = null
        synchronized(installLock) {
            already = installedExtension
            if (already == null) {
                if (installInFlight) {
                    pendingReady.add(onReady)
                    queued = true
                } else {
                    installInFlight = true
                }
            }
        }
        if (queued) {
            return
        }
        already?.let {
            runCatching { onReady(it) }
            return
        }
        try {
            extensionController.install(
                engine,
                onSuccess = { ext ->
                    val installedVersion = runCatching { ext.getMetadata()?.version }.getOrNull()
                    logger.debug("YX Bridge installed, manifest version=$installedVersion")
                    val waiting: List<(WebExtension) -> Unit> = synchronized(installLock) {
                        installInFlight = false
                        installedExtension = ext
                        pendingReady.toList().also { pendingReady.clear() }
                    }
                    runCatching { onReady(ext) }
                    waiting.forEach { cb -> runCatching { cb(ext) } }
                },
                onError = { throwable ->
                    synchronized(installLock) {
                        installInFlight = false
                        pendingReady.clear()
                    }
                    runCatching { onError(throwable) }
                },
            )
        } catch (t: Throwable) {
            synchronized(installLock) {
                installInFlight = false
                pendingReady.clear()
            }
            logger.error("YX Bridge install threw synchronously", t)
            runCatching { onError(t) }
        }
    }

    /**
     * Registers [handler] as the content message handler for [session] on [port].
     * Only one handler can be registered per session/port; a new registration replaces the old one.
     * Registering before install completes is fine — the controller applies it once installed.
     *
     * Prefer [registerRoutedHandler]: features share the one engine-level handler slot through
     * [YxBridgeRouter], so registering one feature cannot silently disable another
     * (a dialog opening used to replace the tap-lookup handler for the same tab).
     */
    fun registerContentHandler(
        session: EngineSession,
        handler: MessageHandler,
        port: String = DEFAULT_PORT,
    ) {
        try {
            extensionController.registerContentMessageHandler(session, handler, port)
        } catch (t: Throwable) {
            // Registering touches the Gecko session; a closing/restored session
            // must never take the caller (or the app) down with it.
            logger.error("Failed to register YX Bridge content handler", t)
        }
    }

    /**
     * Registers [listener] for [types] on [session] through the shared [YxBridgeRouter].
     * Several features can listen on the same session at once: the router is the single
     * engine-level handler, and it fans incoming messages out by type. A listener that
     * throws is logged and skipped — it cannot break delivery to the other listeners
     * or crash the port callback.
     *
     * Call [unregisterRoutedHandler] with the same [types] and [listener] instance when
     * the feature's lifetime ends (e.g. when a dialog's scope is cancelled), otherwise
     * the static router keeps the listener — and whatever it captures — alive.
     */
    fun registerRoutedHandler(
        session: EngineSession,
        types: Set<String>,
        listener: YxBridgeListener,
        port: String = DEFAULT_PORT,
    ) {
        types.forEach { YxBridgeRouter.addListener(it, listener) }
        registerContentHandler(session, YxBridgeRouter, port)
    }

    /** Removes a [listener] previously added with [registerRoutedHandler]. */
    fun unregisterRoutedHandler(
        types: Set<String>,
        listener: YxBridgeListener,
    ) {
        types.forEach { YxBridgeRouter.removeListener(it, listener) }
    }

    /**
     * Registers [handler] as the background message handler for this extension on [port].
     * Only needed for messages the extension's background script sends — the novel
     * background fetcher ([org.mozilla.fenix.novel.NovelFetchWorker]) uses it.
     */
    fun registerBackgroundHandler(
        handler: MessageHandler,
        port: String = DEFAULT_PORT,
    ) {
        extensionController.registerBackgroundMessageHandler(handler, port)
    }

    /**
     * Registers [listener] for [types] arriving from the extension's BACKGROUND page
     * through the shared [YxBackgroundRouter]. Several features can listen on the
     * background port at once: the router is the single engine-level handler, and it
     * fans incoming messages out by type — exactly like [YxBridgeRouter] does for
     * content messages. Registering a feature's own handler directly would silently
     * replace the others for the same port.
     *
     * The router also captures the background page's port when it says hello
     * (`yx.bgReady`, see [YxBackgroundPort]): native code can then send requests
     * to the background page with [sendBackgroundMessage] without holding any tab.
     *
     * Call [unregisterBackgroundRoutedHandler] with the same [types] and [listener]
     * instance when the feature's lifetime ends.
     */
    fun registerBackgroundRoutedHandler(
        types: Set<String>,
        listener: YxBridgeListener,
        port: String = DEFAULT_PORT,
    ) {
        types.forEach { YxBackgroundRouter.addListener(it, listener) }
        extensionController.registerBackgroundMessageHandler(YxBackgroundRouter, port)
    }

    /** Removes a [listener] previously added with [registerBackgroundRoutedHandler]. */
    fun unregisterBackgroundRoutedHandler(
        types: Set<String>,
        listener: YxBridgeListener,
    ) {
        types.forEach { YxBackgroundRouter.removeListener(it, listener) }
    }

    /**
     * Sends [message] to the extension's background page over its stored port
     * (captured from its `yx.bgReady` hello), or `false` when no background
     * port is known yet. Unlike [sendContentMessage] this needs NO tab and NO
     * session — that is what lets a novel download run while the user browses
     * normally or the tab is closed.
     */
    fun sendBackgroundMessage(message: JSONObject): Boolean {
        val backgroundPort = YxBackgroundPort.port ?: run {
            logger.debug("YX Bridge: no background port connected, message not sent: ${message.optString("type")}")
            return false
        }
        return try {
            backgroundPort.postMessage(message)
            true
        } catch (t: Throwable) {
            logger.error("Failed to send YX Bridge background message: ${message.optString("type")}", t)
            false
        }
    }

    /** Whether the background page's port is known (it said `yx.bgReady`). */
    fun isBackgroundPortConnected(): Boolean = YxBackgroundPort.port != null

    /** Sends [message] to the content script running in [session], or `false` if no port is connected. */
    fun sendContentMessage(
        message: JSONObject,
        session: EngineSession?,
        port: String = DEFAULT_PORT,
    ): Boolean {
        if (session == null || !isPortConnected(session, port)) {
            logger.debug("YX Bridge: no port connected, message not sent: ${message.optString("type")}")
            return false
        }
        return try {
            extensionController.sendContentMessage(message, session, port)
            true
        } catch (t: Throwable) {
            // A dead port must not crash the sender.
            logger.error("Failed to send YX Bridge message: ${message.optString("type")}", t)
            false
        }
    }

    /** Whether the content script port is connected for [session]. */
    fun isPortConnected(session: EngineSession?, port: String = DEFAULT_PORT): Boolean =
        extensionController.portConnected(session, port)

    /** Disconnects the port for [session] (or the background port when `null`). */
    fun disconnect(session: EngineSession?, port: String = DEFAULT_PORT) {
        extensionController.disconnectPort(session, port)
    }

    /** Generates a fresh correlation id for a request. Echoed back by the content script. */
    fun newRequestId(): String = UUID.randomUUID().toString()

    companion object {
        /**
         * Extension id, matching `browser_specific_settings.gecko.id` in the manifest.
         *
         * History: the original id was `yx-bridge@yx.browser` (manifest 1.0.0/1.0.1),
         * but that manifest lacked the `geckoViewAddons` permission, so content scripts
         * could never connectNative — the bridge NEVER connected on a real phone, in
         * any build. Gecko's ensureBuiltIn only installs if the id is not installed
         * yet, so merely fixing the manifest would leave every existing install on
         * the dead record. The id was therefore changed (manifest 1.0.2) so every
         * install picks up the fixed manifest; the content script self-disables
         * under a stale record (see the stale-record guard in yx-bridge-content.js).
         * The id changed AGAIN to `yx-bridge3@yx.browser` (manifest 1.0.3,
         * 2026-12-10) when the background page was added: the manifest change
         * needs a new id for the same reason. NEVER change this id without also
         * changing the manifest id to match.
         */
        const val EXTENSION_ID = "yx-bridge3@yx.browser"

        /** Manifest version bundled in the APK. Must match `version` in manifest.json. */
        const val BRIDGE_MANIFEST_VERSION = "1.0.3"

        /** Resource URL of the extension inside the APK (see WebExtensionRuntime.installBuiltInWebExtension). */
        const val EXTENSION_URL = "resource://android/assets/extensions/yx-bridge/"

        /** Default (and currently only) native port name. Must match `connectNative(...)` in the content script. */
        const val DEFAULT_PORT = "yxNovel"

        /**
         * Guards the single-flight install state below. Two controllers used to
         * install the bridge back-to-back at startup and the app crashed on
         * launch; only one install may run per process now.
         */
        private val installLock = Any()

        /** True while the one process-wide bridge install is running. */
        private var installInFlight = false

        /** The installed extension once the single install completes. */
        private var installedExtension: WebExtension? = null

        /** onReady callbacks queued while the single install is in flight. */
        private val pendingReady = mutableListOf<(WebExtension) -> Unit>()
    }
}

/**
 * A listener for one YX Bridge message type, delivered by [YxBridgeRouter].
 * [type] is the message's `yx.*` type, [payload] the full message object.
 */
typealias YxBridgeListener = (type: String, payload: JSONObject, port: Port) -> Unit

/**
 * The single shared content-message handler for the YX Bridge port.
 *
 * mozilla-components allows only one content handler per session/port, so
 * features that each registered their own handler silently replaced each
 * other: opening the novel dialog on a tab disabled tap-a-character lookup
 * on that tab (and vice versa), and a reply arriving after a dialog closed
 * could reach a stale handler. The router is the one engine-level handler;
 * features register per-type [YxBridgeListener]s instead, and all listeners
 * for a type are called. A listener that throws is logged and skipped — it
 * cannot break delivery to the others.
 *
 * Listeners are process-wide: features must remove theirs when their
 * lifetime ends ([YxBridgeController.unregisterRoutedHandler]), otherwise
 * the router retains them (and whatever they capture) forever.
 */
object YxBridgeRouter : YxContentMessageHandler() {
    private val logger = Logger("yx-bridge-router")

    private val listeners = ConcurrentHashMap<String, CopyOnWriteArraySet<YxBridgeListener>>()

    fun addListener(type: String, listener: YxBridgeListener) {
        listeners.getOrPut(type) { CopyOnWriteArraySet() }.add(listener)
    }

    fun removeListener(type: String, listener: YxBridgeListener) {
        listeners[type]?.remove(listener)
    }

    override fun onYxMessage(type: String, payload: JSONObject, port: Port) {
        listeners[type]?.forEach { listener ->
            try {
                listener(type, payload, port)
            } catch (e: Exception) {
                logger.error("YX Bridge router listener failed for $type", e)
            }
        }
    }
}

/**
 * Base [MessageHandler] for YX Bridge content messages.
 *
 * Subclasses implement [onYxMessage] and ignore the port plumbing. Incoming messages that are
 * not [JSONObject]s, or that lack a `type` string, are dropped with a log line.
 */
abstract class YxContentMessageHandler : MessageHandler {

    /** Called for every well-formed YX Bridge message. [payload] is the full message object. */
    abstract fun onYxMessage(type: String, payload: JSONObject, port: Port)

    final override fun onPortMessage(message: Any, port: Port) {
        if (message !is JSONObject) {
            Logger("yx-bridge").debug("Ignoring non-JSON port message: $message")
            return
        }
        val type = message.optString("type", "")
        if (type.isEmpty()) {
            Logger("yx-bridge").debug("Ignoring port message without type: $message")
            return
        }
        onYxMessage(type, message, port)
    }
}

/**
 * The extension background page's native port, process-wide.
 *
 * The background page (yx-bridge-background.js) connects its own native port
 * when it starts and says `yx.bgReady` — on connect and every 15 s after, so
 * a feature that starts later still learns the port (a hello sent before the
 * feature registered its handler would otherwise be lost). [YxBackgroundRouter]
 * stores the port here on every hello; native code sends requests to the
 * background page through it ([YxBridgeController.sendBackgroundMessage])
 * without holding any tab. The port is re-stored on every hello, so a
 * background page that restarts (extension re-installed, runtime restarted)
 * is picked up again without any feature code noticing.
 */
object YxBackgroundPort {
    @Volatile
    var port: Port? = null
}

/**
 * The single shared background-message handler for the YX Bridge port.
 *
 * Mirrors [YxBridgeRouter] for content messages: mozilla-components allows
 * only one background handler per port, so features that each registered
 * their own would silently replace each other. The router is the one
 * engine-level handler; features register per-type [YxBridgeListener]s
 * instead, and all listeners for a type are called. A listener that throws
 * is logged and skipped — it cannot break delivery to the others.
 *
 * The router also captures the background page's port on every `yx.bgReady`
 * hello (see [YxBackgroundPort]) before fanning the message out — even when
 * no feature is currently listening for `yx.bgReady`, the port must be
 * remembered for the next feature that needs it.
 */
object YxBackgroundRouter : YxContentMessageHandler() {
    private val logger = Logger("yx-bridge-bg-router")

    private val listeners = ConcurrentHashMap<String, CopyOnWriteArraySet<YxBridgeListener>>()

    fun addListener(type: String, listener: YxBridgeListener) {
        listeners.getOrPut(type) { CopyOnWriteArraySet() }.add(listener)
    }

    fun removeListener(type: String, listener: YxBridgeListener) {
        listeners[type]?.remove(listener)
    }

    override fun onYxMessage(type: String, payload: JSONObject, port: Port) {
        if (type == "yx.bgReady") {
            YxBackgroundPort.port = port
        }
        listeners[type]?.forEach { listener ->
            try {
                listener(type, payload, port)
            } catch (e: Exception) {
                logger.error("YX Bridge background router listener failed for $type", e)
            }
        }
    }
}
