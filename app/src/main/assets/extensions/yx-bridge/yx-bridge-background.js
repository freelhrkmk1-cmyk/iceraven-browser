/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

/* YX Bridge background page.
 *
 * Runs WITHOUT any tab: it is the extension's background script, so it
 * lives as long as the browser runtime does. Its one job is fetching
 * novel chapters for the background download (see YX_BRIDGE_PROTOCOL.md,
 * "Background download"): the native side sends `yx.fetchChapter`
 * requests over this page's native port, and this page fetches the
 * chapter in the extension's session and streams the text back in
 * chunks. No tab is involved at any point — the user can browse
 * normally, close the tab, or put the app in the background while a
 * download runs.
 *
 * Session: fetching uses YXExtract.fetchChapterText, i.e. fetch(url,
 * { credentials: "include" }) from the background page. The extension's
 * host permission (<all_urls>) lets that request carry the site's
 * cookies and read the response — the same session the user browses
 * with, including logged-in / VIP chapters the user can read. Chapters
 * that need login / payment fail with `login_required`, exactly like
 * the content-script fetch does. No cookies are ever read or sent to
 * native code; only the extracted chapter text goes back over the port.
 *
 * Port bootstrap (read before changing): the native side can only send
 * to this page once it holds this page's port, and it only learns the
 * port when this page says hello. So this page posts `yx.bgReady` on
 * connect AND every BG_READY_INTERVAL_MS afterwards, until the native
 * side sends its first request (after that the port is known and the
 * hello is just a cheap keep-alive the native side ignores). Without
 * the repeat, a worker that starts after this page connected would
 * wait forever for a hello that already happened.
 *
 * Message protocol (same types as the content script where they
 * overlap; full spec: YX_BRIDGE_PROTOCOL.md):
 *   - Native -> background: "yx.fetchChapter" {requestId, url},
 *     "yx.ping" {requestId}
 *   - Background -> native: "yx.bgReady" (hello, no requestId),
 *     "yx.chapterChunk" {requestId, index, total, text},
 *     "yx.chapterEnd" {requestId, title, length},
 *     "yx.error" {requestId, code, message}, "yx.pong" {requestId}
 *
 * Loaded after yx-extract.js (manifest background scripts); needs the
 * `YXExtract` global. Stays inert if the manifest record is stale (see
 * the guard below — same rule as the content script).
 */
(function () {
  "use strict";

  /* Stale-record guard: same rule as the content script. Gecko's
   * ensureBuiltIn only installs an extension id that is not installed
   * yet, so an app update does not re-read the manifest. If this page
   * runs under a record WITHOUT the geckoViewAddons permission (or with
   * an old version), connectNative can never succeed — stay inert so it
   * cannot shadow the current record's instance. Fail-open: if the
   * manifest cannot be read at all, run normally. */
  var EXPECTED_BRIDGE_VERSION = "1.0.4";
  try {
    var selfManifest = (typeof browser !== "undefined" && browser.runtime && browser.runtime.getManifest)
      ? browser.runtime.getManifest()
      : null;
    var selfPerms = (selfManifest && selfManifest.permissions) ? selfManifest.permissions : null;
    var selfVersion = (selfManifest && selfManifest.version) ? selfManifest.version : null;
    if (selfPerms && selfPerms.indexOf("geckoViewAddons") === -1) {
      return;
    }
    if (selfVersion && selfVersion !== EXPECTED_BRIDGE_VERSION) {
      return;
    }
  } catch (e) {
    /* manifest unreadable — fail open, run normally. */
  }

  var PORT_NAME = "yxNovel";
  var CHUNK_SIZE = 48 * 1024; // native port messages stay small; chapters are chunked.
  var BG_READY_INTERVAL_MS = 15000; // repeat yx.bgReady until native sends a job.

  var port = null;
  var readyTimer = null;

  function post(message) {
    if (port) {
      try {
        port.postMessage(message);
      } catch (e) {
        /* port is gone; the next bgReady re-establishes it. */
      }
    }
  }

  function fail(requestId, code, detail) {
    post({ type: "yx.error", requestId: requestId, code: code, message: detail || code });
  }

  function sendChapter(requestId, title, text) {
    var total = Math.max(1, Math.ceil(text.length / CHUNK_SIZE));
    for (var i = 0; i < total; i++) {
      post({
        type: "yx.chapterChunk",
        requestId: requestId,
        index: i,
        total: total,
        text: text.slice(i * CHUNK_SIZE, (i + 1) * CHUNK_SIZE),
      });
    }
    post({ type: "yx.chapterEnd", requestId: requestId, title: title, length: text.length });
  }

  function handleFetchChapter(requestId, url) {
    if (typeof YXExtract === "undefined" || !YXExtract.fetchChapterText) {
      fail(requestId, "fetch_failed", "Chapter extractor not loaded");
      return;
    }
    YXExtract.fetchChapterText(url, fetch)
      .then(function (result) {
        sendChapter(requestId, result.title, result.text);
      })
      .catch(function (e) {
        if (e && e.code) {
          fail(requestId, e.code, e.message);
        } else {
          fail(requestId, "fetch_failed", String(e && e.message || e));
        }
      });
  }

  function onNativeMessage(message) {
    if (!message || typeof message.type !== "string") {
      return;
    }
    switch (message.type) {
      case "yx.fetchChapter":
        handleFetchChapter(message.requestId, message.url);
        break;
      case "yx.ping":
        post({ type: "yx.pong", requestId: message.requestId });
        break;
      default:
        fail(message.requestId, "unknown_type", "Unsupported message type: " + message.type);
    }
  }

  function connect() {
    try {
      port = browser.runtime.connectNative(PORT_NAME);
    } catch (e) {
      port = null;
      return;
    }
    port.onMessage.addListener(onNativeMessage);
    // Hello: tells the native side this page has a live background port.
    // Repeated (see the header) so a worker starting later still learns
    // the port; the native side just re-stores it.
    post({ type: "yx.bgReady" });
    try {
      if (readyTimer === null && typeof setInterval === "function") {
        readyTimer = setInterval(function () {
          post({ type: "yx.bgReady" });
        }, BG_READY_INTERVAL_MS);
      }
    } catch (e) {
      /* no timers — the connect-time hello already went out. */
    }
  }

  connect();
})();
