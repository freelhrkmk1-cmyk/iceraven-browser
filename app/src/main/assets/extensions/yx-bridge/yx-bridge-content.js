/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

/* YX Bridge content script.
 *
 * Shared dispatcher + novel TXT extraction. Runs in every http(s) page
 * (content_scripts, document_idle, all_frames) but does NOTHING until the
 * native side sends a request over the "yxNovel" native port.
 *
 * MULTI-FRAME (important): the manifest sets "all_frames": true, so this
 * script runs in the top frame AND in every iframe (e.g. the video player
 * on hoathinh3d.si lives in an iframe). But the native side can only send
 * to ONE port per tab: mozilla-components keeps a single stored port per
 * (port name, session), and each frame that connects OVERWRITES it, so the
 * stored port is whichever frame connected last — usually an iframe, almost
 * never reliably the top frame. Incoming messages, on the other hand, reach
 * the native router from EVERY frame (the message delegate is session-level).
 *
 * So a request the native side sends may land in ANY frame. To make sure
 * it reaches the frame that can answer it, every frame that receives a
 * request FANS IT OUT across the whole frame tree with window.postMessage
 * (parent + every child <iframe>), once per requestId — see forwardRequest.
 * Then each frame acts only if its role allows it:
 *   - yx.scanMedia: EVERY frame scans its own document and replies with
 *     its own media (the native side merges the replies).
 *   - yx.scan / yx.fetchChapter / yx.extractCurrent: TOP FRAME ONLY — the
 *     chapter list and chapter text live in the top document, and letting
 *     every frame fetch the same chapter would interleave duplicate chunks.
 *   - yx.charTapEnable / yx.charTapDisable: every frame installs/removes
 *     its own tap listener (taps inside iframes report too).
 * Replies carry `top` (and `frameUrl` for media) so the native side can
 * tell which frame answered.
 *
 * Message protocol (full spec: YX_BRIDGE_PROTOCOL.md in the yxbridge package):
 *   - Every message is a JSON object with a `type` field ("yx.*") and a
 *     `requestId` the native side uses to correlate replies.
 *   - Native -> content:  "yx.scan", "yx.fetchChapter", "yx.extractCurrent",
 *                          "yx.scanMedia", "yx.charTapEnable", "yx.charTapDisable"
 *   - Content -> native:  "yx.scanResult", "yx.chapterChunk", "yx.chapterEnd",
 *                          "yx.mediaResult", "yx.ready", "yx.charAtPoint",
 *                          "yx.charTapEnabled", "yx.charTapDisabled", "yx.error",
 *                          "yx.scanProgress" (progress of a long scan; not a reply)
 *
 * Chapter-text extraction lives in yx-extract.js (loaded before this file,
 * manifest content_scripts js): the background page
 * (yx-bridge-background.js) uses the same extraction, so a novel download
 * can fetch chapters without any tab. The rules there are the single
 * source of truth — do NOT duplicate selectors here.
 *
 * The script stays inert until the native side talks to it: on connect it only
 * sends one tiny `yx.ready` hello (no DOM reads/writes, no network). The
 * tap-a-character click listener (Phase 2, see below) is installed only after
 * the native side sends `yx.charTapEnable`. The floating video download button
 * (see "Floating download button" below) is the one deliberate exception: it is
 * a DOM element the script owns, shown only while a video is visible, and it
 * only observes page mutations — it never reads page text or sends anything
 * until the user taps it.
 *
 * All fetching uses fetch(url, { credentials: "include" }) inside the page,
 * so chapters the user is logged in for can be read. Nothing is sent to any
 * third party; results only go back over the native port to the app.
 */
(function () {
  "use strict";

  /* ------------------------------------------------------------------ */
  /* Stale-record guard.                                                  */
  /*                                                                     */
  /* Gecko's ensureBuiltIn only installs the extension if it is not     */
  /* installed yet, so an app update does not re-read the manifest: a    */
  /* profile that already has the old record keeps its old permissions.  */
  /* The bridge therefore uses a NEW extension id on every manifest     */
  /* change (see manifest.json), but the old record's content script     */
  /* still injects from the same asset directory. If this script         */
  /* instance runs under a record WITHOUT the geckoViewAddons            */
  /* permission, connectNative can never succeed there — stay inert so   */
  /* it cannot shadow the current record's instance (duplicate floating */
  /* button / duplicate fan-out). Fail-open: if the manifest cannot be  */
  /* read at all, run normally.                                          */
  /* ------------------------------------------------------------------ */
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

  // True only in the top-level document. window.top is readable cross-origin
  // (the comparison itself never throws); an opaque-origin iframe still gets
  // a correct false here.
  var IS_TOP = window === window.top;

  var port = null;

  /* Enlarge the ResourceTiming buffer so a long video's manifest entry
   * survives longer (hoathinh3d.si, 2026-12-10: the ~150-entry default
   * buffer is evicted by segment fetches during a 25-minute video).
   * Best-effort only; a page that lacks the API must never break the
   * bridge. Installed at load so it applies before the player fetches. */
  try {
    if (performance && typeof performance.setResourceTimingBufferSize === "function") {
      performance.setResourceTimingBufferSize(1000);
    }
  } catch (e) {
    /* ignore */
  }

  /* ------------------------------------------------------------------ */
  /* Frame fan-out                                                       */
  /*                                                                     */
  /* The native side's message reaches exactly one frame (see the header: */
  /* one stored port per tab, last frame to connect wins). That frame    */
  /* must spread the request across the whole frame tree, or a request   */
  /* that lands in an ad iframe would never reach the player iframe or   */
  /* the top frame. window.postMessage works cross-origin in both        */
  /* directions (child -> parent, parent -> child iframe), and every     */
  /* frame runs this same script, so one fan-out covers the whole tree:  */
  /* each frame forwards once per requestId, then acts per its role.     */
  /* The `seenRequests` guard stops loops (parent <-> child) and         */
  /* duplicate handling when a frame hears the same request twice.       */
  /* ------------------------------------------------------------------ */

  var SEEN_REQUESTS_MAX = 100;
  var seenRequests = {};

  function markSeen(requestId) {
    if (!requestId || seenRequests[requestId]) {
      return false;
    }
    seenRequests[requestId] = true;
    var keys = Object.keys(seenRequests);
    if (keys.length > SEEN_REQUESTS_MAX) {
      delete seenRequests[keys[0]];
    }
    return true;
  }

  function forwardRequest(message) {
    // Spread a copy to the parent (climbs toward the top frame) and to
    // every child <iframe> (fans down). Each frame that gets a copy
    // forwards it further, so the whole tree is covered from any start.
    var out = { yxBridgeForward: true, type: message.type, requestId: message.requestId };
    if (message.url) {
      out.url = message.url;
    }
    try {
      if (window.parent && window.parent !== window) {
        window.parent.postMessage(out, "*");
      }
    } catch (e) {
      /* posting to the parent is allowed cross-origin; ignore failures. */
    }
    try {
      var frames = document.querySelectorAll("iframe");
      for (var i = 0; i < frames.length; i++) {
        try {
          var cw = frames[i].contentWindow;
          if (cw) {
            cw.postMessage(out, "*");
          }
        } catch (e) {
          /* ignore one bad iframe */
        }
      }
    } catch (e) {
      /* ignore */
    }
  }

  function onForwardedMessage(event) {
    var data = event && event.data;
    if (!data) {
      return;
    }
    // Pill-tap relay (see onVideoButtonTap): a child frame whose own port
    // is dead hands its tap upward. The top frame posts it on its own
    // port; a middle frame passes it further up. One direction only
    // (child -> parent), so it cannot loop; the native dialog guard drops
    // a duplicate if the direct tap already got through.
    if (data.yxVideoTapRelay === true && typeof data.url === "string") {
      if (IS_TOP) {
        if (!port) {
          connect();
        }
        post({ type: "yx.videoDownloadTap", url: data.url, title: data.title || "" });
      } else if (window.parent && window.parent !== window) {
        try {
          window.parent.postMessage(data, "*");
        } catch (e) {
          /* ignore */
        }
      }
      return;
    }
    if (data.yxBridgeForward !== true || typeof data.type !== "string") {
      return;
    }
    dispatchRequest(data);
  }

  /* ------------------------------------------------------------------ */
  /* Port plumbing                                                       */
  /* ------------------------------------------------------------------ */

  function connect() {
    try {
      port = browser.runtime.connectNative(PORT_NAME);
    } catch (e) {
      port = null;
      return;
    }
    try {
      // A port the native side drops (session re-registered, extension
      // re-installed, tab restored after a crash) must not stay a non-null
      // dead object: post() would then throw on every tap and the pill
      // would silently stop working until the next navigation. Null it on
      // disconnect so the next send reconnects first (floating pill tap
      // dead on yanhh3d.you, 2026-12-10).
      if (port.onDisconnect && typeof port.onDisconnect.addListener === "function") {
        port.onDisconnect.addListener(function () {
          port = null;
        });
      }
    } catch (e) {
      /* a runtime without onDisconnect still works: post() detects a dead port. */
    }
    port.onMessage.addListener(onNativeMessage);
    // Hello: tells the native side this page has a live bridge port, so it can
    // enable page features (currently: tap-a-character). Tiny on purpose —
    // no page data, no DOM reads. The native side may answer with feature
    // enable messages; if nobody listens, this is silently dropped.
    post({ type: "yx.ready" });
  }

  // Returns true when the message was handed to a live port. A dead port
  // (native side dropped it) makes postMessage throw: null the port so the
  // next send reconnects instead of failing silently forever.
  function post(message) {
    if (!port) {
      return false;
    }
    try {
      port.postMessage(message);
      return true;
    } catch (e) {
      port = null;
      return false;
    }
  }

  function fail(requestId, code, detail) {
    post({ type: "yx.error", requestId: requestId, code: code, message: detail || code });
  }

  function onNativeMessage(message) {
    dispatchRequest(message);
  }

  // One entry point for requests from EITHER source: the native port
  // (onNativeMessage) or a forwarded copy from another frame
  // (onForwardedMessage). A request is handled at most once per frame:
  // the first arrival marks it seen, fans it out, and acts on it; any
  // later copy (looping back from a parent/child) is dropped.
  function dispatchRequest(message) {
    if (!message || typeof message.type !== "string") {
      return;
    }
    var requestId = message.requestId;
    switch (message.type) {
      case "yx.scan":
      case "yx.fetchChapter":
      case "yx.extractCurrent":
      case "yx.scanMedia":
      case "yx.charTapEnable":
      case "yx.charTapDisable":
      case "yx.ping":
        if (!markSeen(requestId)) {
          return;
        }
        forwardRequest(message);
        handleRequestLocally(message);
        break;
      default:
        fail(requestId, "unknown_type", "Unsupported message type: " + message.type);
    }
  }

  // Acts on a request in THIS frame, per the frame-role rules (see the
  // header). Novel requests run in the top frame only; media scans and
  // tap listeners run in every frame.
  function handleRequestLocally(message) {
    switch (message.type) {
      case "yx.scan":
        if (IS_TOP) {
          handleScan(message.requestId);
        }
        break;
      case "yx.fetchChapter":
        if (IS_TOP) {
          handleFetchChapter(message.requestId, message.url);
        }
        break;
      case "yx.extractCurrent":
        if (IS_TOP) {
          handleExtractCurrent(message.requestId);
        }
        break;
      case "yx.scanMedia":
        handleScanMedia(message.requestId);
        break;
      case "yx.charTapEnable":
        enableCharTap(message.requestId);
        break;
      case "yx.charTapDisable":
        disableCharTap(message.requestId);
        break;
      case "yx.ping":
        post({ type: "yx.pong", requestId: message.requestId });
        break;
    }
  }

  /* ------------------------------------------------------------------ */
  /* Small DOM helpers                                                   */
  /* ------------------------------------------------------------------ */

  function textOf(node) {
    return (node && node.textContent ? node.textContent : "").replace(/\s+/g, " ").trim();
  }

  // `base` is the page the href came from: for links in a FETCHED document
  // (TOC pages) it must be that document's URL, not this page's — a
  // relative "?page=3" pagination link would otherwise resolve against the
  // chapter page the user is reading. Defaults to this page.
  function absoluteUrl(href, base) {
    try {
      return new URL(href, base || location.href).href;
    } catch (e) {
      return null;
    }
  }

  function isHttpUrl(url) {
    return typeof url === "string" && /^https?:\/\//i.test(url);
  }

  function isProbablyChapterLink(a) {
    var title = textOf(a);
    var href = a.getAttribute("href") || "";
    if (!title || !href || href.charAt(0) === "#" || /^javascript:/i.test(href)) {
      return false;
    }
    // Recommendation cards often say only "659 chương" (a count, not a
    // chapter), and prev/next labels are navigation. Accepting either made
    // MeTruyenChu's 8 suggested novels look like an 8-chapter novel.
    if (/^\d[\d.,]*\s*(chương|chuong|chapters?)$/i.test(title)) return false;
    if (/^(《|«|‹|<|\s)*(chương trước|chương tiếp|chương sau|previous chapter|next chapter)(》|»|›|>|\s)*$/i.test(title)) return false;
    // Chapter links usually read like "第123章 ...", "Chương 123 ...", "Chapter 12".
    if (/第\s*\d+\s*[章節节回]/.test(title)) return true;
    if (/^\s*(chương|chuong)\s*\d+/i.test(title)) return true;
    if (/^\s*chapter\s*\d+/i.test(title)) return true;
    // Fallback: short link text inside a chapter-list container (checked by caller).
    if (title.length <= 40 && /(章|chương|chapter)/i.test(title)) return true;
    return false;
  }

  /* Chapter-text extraction (selectors, per-site rules, paywall check)
   * lives in yx-extract.js (loaded before this file) — the background
   * page uses the same code, so the rules must not be duplicated here. */


  var GENERIC_LIST_SELECTORS = [
    "#list a", ".list-chapter a", "#chapterList a", "#chapter-list a", ".chapter-list a",
    "#catalog a", ".catalog a", ".volume-list a", ".directory a", "#directory a",
  ];
  /* ------------------------------------------------------------------ */
  /* Chapter-list scanning                                               */
  /* ------------------------------------------------------------------ */

  function collectLinksFrom(root, selectorList, baseUrl) {
    var seen = {};
    var out = [];
    selectorList.forEach(function (sel) {
      var nodes;
      try {
        nodes = root.querySelectorAll(sel);
      } catch (e) {
        return;
      }
      nodes.forEach(function (a) {
        var url = absoluteUrl(a.getAttribute("href") || "", baseUrl);
        if (!isHttpUrl(url) || seen[url]) {
          return;
        }
        if (!isProbablyChapterLink(a)) {
          return;
        }
        seen[url] = true;
        out.push({ title: textOf(a), url: url });
      });
    });
    return out;
  }

  // Score every container by how many chapter-like links it holds; the
  // biggest cluster is almost always the real chapter list.
  function collectLinksHeuristic(root, baseUrl) {
    var best = [];
    var links = root.querySelectorAll("a[href]");
    var buckets = new Map();
    links.forEach(function (a) {
      if (!isProbablyChapterLink(a)) {
        return;
      }
      var url = absoluteUrl(a.getAttribute("href") || "", baseUrl);
      if (!isHttpUrl(url)) {
        return;
      }
      var container = a.parentElement;
      for (var depth = 0; depth < 4 && container; depth++) {
        var key = container.tagName + ":" + (container.className || "") + ":" + depth;
        var bucket = buckets.get(key);
        if (!bucket) {
          bucket = { seen: {}, list: [] };
          buckets.set(key, bucket);
        }
        if (!bucket.seen[url]) {
          bucket.seen[url] = true;
          bucket.list.push({ title: textOf(a), url: url });
        }
        container = container.parentElement;
      }
    });
    buckets.forEach(function (bucket) {
      if (bucket.list.length > best.length) {
        best = bucket.list;
      }
    });
    return best;
  }

  function findTocLink(root) {
    var links = root.querySelectorAll("a[href]");
    for (var i = 0; i < links.length; i++) {
      var t = textOf(links[i]);
      if (/目录|目錄|章节列表|章節目錄|mục lục|danh sách chương/i.test(t)) {
        var url = absoluteUrl(links[i].getAttribute("href") || "");
        if (isHttpUrl(url)) {
          return url;
        }
      }
    }
    return null;
  }

  function pageTitle() {
    var h1 = document.querySelector("h1");
    if (h1 && textOf(h1)) {
      return textOf(h1);
    }
    return (document.title || "").replace(/\s*[-_|].*$/, "").trim() || document.title || location.hostname;
  }

  var MAX_TOC_PAGES = 120; // safety cap on TOC pagination (~120 pages x 50 chapters).
  var TOC_FETCH_BATCH = 6; // parallel TOC page fetches per batch (keeps a
  // 100-page TOC inside the native scan timeout).

  function httpError(status) {
    var e = new Error("HTTP " + status);
    e.status = status;
    return e;
  }

  // Retry transient failures only (network, 429, 5xx). MeTruyenChu was
  // intermittently returning ASP.NET 500s on 2026-12-12; a single one must
  // not turn a 6,104-chapter scan into the chapter page's recommendations.
  function withScanRetry(factory, attempts) {
    attempts = attempts || 3;
    function attempt(n) {
      return Promise.resolve().then(factory).catch(function (e) {
        var status = e && e.status;
        var transient = !status || status === 429 || status >= 500;
        if (!transient || n >= attempts) throw e;
        return new Promise(function (resolve) {
          setTimeout(resolve, n === 1 ? 500 : 1500);
        }).then(function () { return attempt(n + 1); });
      });
    }
    return attempt(1);
  }

  // Fetch a page and parse it into a document. Rejects on HTTP error.
  function fetchDocument(url) {
    return fetch(url, { credentials: "include" })
      .then(function (resp) {
        if (!resp.ok) {
          throw httpError(resp.status);
        }
        return resp.text();
      })
      .then(function (html) {
        return new DOMParser().parseFromString(html, "text/html");
      });
  }

  // Fetch a chapter-list page that may be a JSON envelope instead of HTML.
  // Some novel sites load TOC pages by AJAX and answer {"data": "<html>…"} —
  // MeTruyenChu's /get/listchap/{bookId}?page={n} does exactly that. If the
  // response parses as JSON with a string `data` field, parse THAT as the
  // document; otherwise fall back to parsing the raw text as HTML.
  function fetchListPage(url) {
    return fetch(url, { credentials: "include" })
      .then(function (resp) {
        if (!resp.ok) {
          throw httpError(resp.status);
        }
        return resp.text();
      })
      .then(function (text) {
        var html = text;
        try {
          var parsed = JSON.parse(text);
          if (parsed && typeof parsed.data === "string") {
            html = parsed.data;
          }
        } catch (e) {
          /* not JSON — treat the raw text as HTML */
        }
        return new DOMParser().parseFromString(html, "text/html");
      });
  }

  // Chapter links in one document (fetched or live). `baseUrl` is the
  // document's own URL, so relative links resolve against it.
  function collectChaptersFromDoc(doc, selectors, baseUrl) {
    var selected = collectLinksFrom(doc, selectors, baseUrl);
    var heuristic = collectLinksHeuristic(doc, baseUrl);
    // A small "latest chapters" box can match a generic selector while the
    // real list uses an unknown container. Do not let the first non-zero
    // candidate win automatically; require a clearly larger cluster before
    // overriding an explicit selector, to limit recommendation junk.
    if (selected.length === 0 ||
        (selected.length < 20 && heuristic.length >= Math.max(10, selected.length * 2))) {
      return heuristic;
    }
    return selected;
  }

  // WordPress multipage novels (verified structurally on doctruyen14.biz,
  // 2026-12-12) put the complete list in select.chapter-jump options, not
  // anchors: data-url-tpl contains a page token, data-url-page1 is chapter 1.
  // Archive pagination uses a different class and is deliberately excluded.
  function collectChapterJumpSelect(doc, baseUrl) {
    var selects = doc.querySelectorAll("select");
    for (var i = 0; i < selects.length; i++) {
      var sel = selects[i];
      var classes = (" " + (sel.className || "") + " ");
      if (classes.indexOf(" chapter-jump ") === -1) continue;
      var tpl = sel.getAttribute("data-url-tpl") || "";
      var token = sel.getAttribute("data-page-token") || "999999";
      var page1 = sel.getAttribute("data-url-page1") || "";
      if (!tpl || !token || tpl.indexOf(token) === -1) continue;
      var origin;
      try { origin = new URL(baseUrl).origin; } catch (e) { continue; }
      var byNumber = {};
      var options = sel.querySelectorAll("option");
      options.forEach(function (opt) {
        var raw = opt.getAttribute("value") || "";
        if (!/^\d+$/.test(raw)) return;
        var n = parseInt(raw, 10);
        if (n < 1 || byNumber[n]) return;
        var built = n === 1 && page1 ? page1 : tpl.split(token).join(String(n));
        var url = absoluteUrl(built, baseUrl);
        if (!isHttpUrl(url)) return;
        try { if (new URL(url).origin !== origin) return; } catch (e) { return; }
        var label = textOf(opt);
        byNumber[n] = {
          title: /^ch\.?\s*\d+\s*\/\s*\d+$/i.test(label) || !label ? "Chương " + n : label,
          url: url,
        };
      });
      var chapters = Object.keys(byNumber).map(Number).sort(function (a,b) { return a-b; })
        .map(function (n) { return byNumber[n]; });
      if (chapters.length >= 2) return chapters;
    }
    return [];
  }

  // "Next page" link inside a TOC document: rel=next, or a link whose whole
  // text is a bare next-page label. Deliberately NOT "next chapter"
  // (下一章 / Chương tiếp): those move between chapters, not TOC pages.
  function findNextPageUrl(doc, currentUrl) {
    var links = doc.querySelectorAll("a[href]");
    var nextText = /^(下一页|下一頁|trang sau|trang tiếp|next page|next|»|›)$/i;
    for (var i = 0; i < links.length; i++) {
      var rel = "";
      try {
        rel = (links[i].getAttribute("rel") || "").toLowerCase();
      } catch (e) {
        /* ignore */
      }
      if (rel === "next") {
        var u = absoluteUrl(links[i].getAttribute("href") || "", currentUrl);
        if (isHttpUrl(u) && u !== currentUrl) {
          return u;
        }
      }
    }
    for (var j = 0; j < links.length; j++) {
      if (nextText.test(textOf(links[j]).trim())) {
        var u2 = absoluteUrl(links[j].getAttribute("href") || "", currentUrl);
        if (isHttpUrl(u2) && u2 !== currentUrl) {
          return u2;
        }
      }
    }
    return null;
  }

  // Replace the page-number token in a pagination URL with "{n}".
  // Supported shapes: ?page=N / &page=N, /trang-N, /page/N, trailing /N.
  function pageUrlTemplate(url, page) {
    if (/([?&]page=)\d+/.test(url)) {
      return url.replace(/([?&]page=)\d+/, "$1{n}");
    }
    if (/(\/trang-)\d+/.test(url)) {
      return url.replace(/(\/trang-)\d+/, "$1{n}");
    }
    if (/(\/page\/)\d+/.test(url)) {
      return url.replace(/(\/page\/)\d+/, "$1{n}");
    }
    if (/(\/)\d+(\/?)$/.test(url) && url.indexOf("/" + page) !== -1) {
      return url.replace(/(\/)\d+(\/?)$/, "$1{n}$2");
    }
    return null;
  }

  // Numbered TOC pagination: { maxPage, urlFor(page) } or null. Built only
  // from real links on the page: the href of the highest-numbered link
  // gives the URL template. Returns null when there are fewer than two
  // numbered links (no usable pagination).
  function parseNumberedPagination(doc, currentUrl) {
    var numbered = [];
    var links = doc.querySelectorAll("a[href]");
    links.forEach(function (a) {
      var t = textOf(a).trim();
      if (!/^\d+$/.test(t)) {
        return;
      }
      var n = parseInt(t, 10);
      if (n < 1 || n > 10000) {
        return;
      }
      var abs = absoluteUrl(a.getAttribute("href") || "", currentUrl);
      if (!isHttpUrl(abs)) {
        return;
      }
      numbered.push({ page: n, url: abs });
    });
    if (numbered.length < 2) {
      return null;
    }
    var maxPage = 0;
    numbered.forEach(function (e) {
      if (e.page > maxPage) {
        maxPage = e.page;
      }
    });
    if (maxPage < 2) {
      return null;
    }
    var sample = null;
    numbered.forEach(function (e) {
      if (e.page === maxPage) {
        sample = e;
      }
    });
    if (!sample) {
      return null;
    }
    var template = pageUrlTemplate(sample.url, sample.page);
    if (!template) {
      return null;
    }
    return {
      maxPage: maxPage,
      urlFor: function (n) {
        return template.replace("{n}", String(n));
      },
    };
  }

  // Total chapter count stated on a novel page ("Số chương : 6104"), or 0.
  // Vietnamese sites write thousands with "." or "," ("6.104" = 6104), so
  // both separators are stripped before parsing.
  function parseTotalChapters(doc) {
    var text = "";
    try {
      text = (doc.body ? doc.body.textContent || "" : "");
    } catch (e) {
      return 0;
    }
    var m = /Số chương\s*:?\s*([\d.,]+)/i.exec(text);
    if (!m) {
      return 0;
    }
    var n = parseInt(m[1].replace(/[.,]/g, ""), 10);
    return isNaN(n) || n < 1 ? 0 : n;
  }

  // JS-driven TOC pagination (MeTruyenChu, verified live 2026-12-10): the
  // numbered page links have NO usable href — every one is
  // href="javascript:void(0)" with onclick="page(BOOKID, N)" — and clicking
  // one calls a global function that AJAX-loads the page:
  //   function page(t, e) { $.ajax({ url: "/get/listchap/" + t + "?page=" + e, ... }) }
  // The endpoint answers {"data": "<html>…100 chapter links…"}.
  // Detect it from the live document: (1) a numbered link whose onclick
  // calls fn(BOOKID, PAGE), (2) an inline script defining that function
  // with an AJAX url built as "PREFIX" + idVar + "?page=" + pageVar.
  // Returns { urlFor(page), totalPages } (totalPages 0 = unknown: fetch
  // sequentially until a short/empty page) or null when not detected.
  // SITE-DEPENDENT: the onclick + endpoint shape is one site's JS; if the
  // site changes it, this returns null and the scan falls back to the
  // URL-pagination / modal paths below — never a crash, never a fake total.
  function findJsPagination(doc, docUrl) {
    var fnName = null;
    var bookId = null;
    var onclickPages = [];
    var links = doc.querySelectorAll("a[href]");
    for (var i = 0; i < links.length; i++) {
      var onclick = "";
      try {
        onclick = links[i].getAttribute("onclick") || "";
      } catch (e) {
        /* ignore */
      }
      var m = /([A-Za-z_$][\w$]*)\(\s*(\d+)\s*,\s*(\d+)\s*\)/.exec(onclick);
      if (m) {
        if (!fnName) { fnName = m[1]; bookId = m[2]; }
        if (m[1] === fnName && m[2] === bookId) onclickPages.push(parseInt(m[3], 10));
      }
    }
    if (!fnName || !bookId) {
      return null;
    }
    // Find the function's AJAX url template in the inline scripts.
    var prefix = null;
    var middle = null;
    var scripts = doc.querySelectorAll("script");
    var fnRe = new RegExp("function\\s+" + fnName + "\\s*\\(");
    var urlRe = /url\s*:\s*["']([^"']*)["']\s*\+\s*[A-Za-z_$][\w$]*\s*\+\s*["']([^"']*)["']\s*\+\s*[A-Za-z_$][\w$]*/;
    for (var j = 0; j < scripts.length; j++) {
      var src = "";
      try {
        src = scripts[j].textContent || "";
      } catch (e) {
        /* ignore */
      }
      if (src.indexOf("function") === -1 || !fnRe.test(src)) {
        continue;
      }
      var u = urlRe.exec(src);
      if (u) {
        prefix = u[1];
        middle = u[2];
        break;
      }
    }
    if (prefix === null || middle === null) {
      return null;
    }
    var origin = "";
    try {
      origin = new URL(docUrl).origin;
    } catch (e) {
      origin = "";
    }
    if (!origin) {
      return null;
    }
    // Total pages are computed by the caller: ceil(totalChapters / chapters
    // on the first page). 0 chapters stated = unknown total.
    return {
      urlFor: function (n) {
        return origin + prefix + bookId + middle + String(n);
      },
      totalChapters: parseTotalChapters(doc),
      // The site's own "last page" onclick is authoritative. MeTruyenChu
      // states 6,104 chapters but has 61 list pages (some chapters are not
      // listed); ceil(6104/100)=62 used to request a non-existent page.
      totalPages: onclickPages.length ? Math.max.apply(null, onclickPages) : 0,
    };
  }

  // Walk EVERY page of a table of contents starting from `firstDoc` (already
  // fetched) at `firstUrl`, collecting + deduping chapter links across all
  // pages, in page order. Numbered pagination (when present) is fetched in
  // parallel batches; otherwise "next page" links are followed one by one.
  // Stops at MAX_TOC_PAGES, on a fetch error, or (sequential mode only)
  // when a page adds no new chapters. Returns a Promise of the merged list.
  function paginateToc(firstDoc, firstUrl, selectors) {
    var seen = {};
    var all = [];
    seen["__page__" + firstUrl] = true;
    function addChapters(chapters) {
      var added = 0;
      chapters.forEach(function (c) {
        if (!seen[c.url]) {
          seen[c.url] = true;
          all.push(c);
          added++;
        }
      });
      return added;
    }
    addChapters(collectChaptersFromDoc(firstDoc, selectors, firstUrl));

    var numbered = parseNumberedPagination(firstDoc, firstUrl);
    if (numbered && numbered.maxPage > 1) {
      var pages = [];
      for (var p = 2; p <= numbered.maxPage && pages.length < MAX_TOC_PAGES - 1; p++) {
        pages.push(p);
      }
      // Fetch in parallel batches, in page order; a failed page stops the
      // batches after it (a 404 past the last real page means the end).
      var chain = Promise.resolve(true);
      for (var b = 0; b < pages.length; b += TOC_FETCH_BATCH) {
        (function (batch) {
          chain = chain.then(function (keepGoing) {
            if (!keepGoing) {
              return false;
            }
            return Promise.all(batch.map(function (page) {
              return fetchDocument(numbered.urlFor(page))
                .then(function (doc) {
                  return { page: page, doc: doc };
                })
                .catch(function () {
                  return { page: page, doc: null };
                });
            })).then(function (results) {
              var ok = true;
              results.sort(function (a, b) {
                return a.page - b.page;
              });
              for (var i = 0; i < results.length; i++) {
                if (!results[i].doc) {
                  ok = false;
                  break;
                }
                addChapters(collectChaptersFromDoc(results[i].doc, selectors, numbered.urlFor(results[i].page)));
              }
              return ok;
            });
          });
        })(pages.slice(b, b + TOC_FETCH_BATCH));
      }
      return chain.then(function () {
        return all;
      });
    }

    // No numbered pagination: follow "next page" links one by one.
    var currentDoc = firstDoc;
    var currentUrl = firstUrl;
    var hops = 0;
    function nextStep() {
      if (hops >= MAX_TOC_PAGES - 1) {
        return Promise.resolve(all);
      }
      var nextUrl = findNextPageUrl(currentDoc, currentUrl);
      if (!nextUrl || seen["__page__" + nextUrl]) {
        return Promise.resolve(all);
      }
      seen["__page__" + nextUrl] = true;
      hops++;
      return fetchDocument(nextUrl).then(function (doc) {
        var added = addChapters(collectChaptersFromDoc(doc, selectors, nextUrl));
        if (added === 0) {
          return all;
        }
        currentDoc = doc;
        currentUrl = nextUrl;
        return nextStep();
      }).catch(function () {
        return all;
      });
    }
    return nextStep();
  }

  // Walk a JS-paginated TOC (see findJsPagination): page 1 is already in
  // `firstDoc`; pages 2..N come from the site's AJAX list endpoint, each
  // answering {"data": "<html>…"} (or plain HTML). When the total chapter
  // count is known, totalPages = ceil(total / chapters-on-page-1) and pages
  // are fetched in parallel batches of TOC_FETCH_BATCH; otherwise pages are
  // fetched one by one until a page adds no new chapters or comes back
  // short (fewer than a full page), capped at MAX_TOC_PAGES.
  // Posts yx.scanProgress {page, totalPages, chapters} after each batch/page
  // so the dialog can show real progress ("Đang quét trang 12/62…") instead
  // of a stuck spinner. Returns a Promise of the merged list.
  function paginateJsToc(firstDoc, firstUrl, selectors, jsPag, requestId) {
    var seen = {};
    var all = [];
    function addChapters(chapters) {
      var added = 0;
      chapters.forEach(function (c) {
        if (!seen[c.url]) {
          seen[c.url] = true;
          all.push(c);
          added++;
        }
      });
      return added;
    }
    function progress(page, totalPages) {
      post({
        type: "yx.scanProgress",
        requestId: requestId,
        page: page,
        totalPages: totalPages,
        chapters: all.length,
      });
    }
    var firstChapters = collectChaptersFromDoc(firstDoc, selectors, firstUrl);
    addChapters(firstChapters);
    var perPage = firstChapters.length;
    var totalPages = 0;
    if (jsPag.totalPages > 0) {
      totalPages = jsPag.totalPages;
    } else if (jsPag.totalChapters > 0 && perPage > 0) {
      totalPages = Math.ceil(jsPag.totalChapters / perPage);
    }
    progress(1, totalPages);

    if (totalPages > 1) {
      var pages = [];
      for (var p = 2; p <= totalPages && pages.length < MAX_TOC_PAGES - 1; p++) {
        pages.push(p);
      }
      var missingPages = [];
      var chain = Promise.resolve();
      for (var b = 0; b < pages.length; b += TOC_FETCH_BATCH) {
        (function (batch) {
          chain = chain.then(function () {
            return Promise.all(batch.map(function (page) {
              return withScanRetry(function () { return fetchListPage(jsPag.urlFor(page)); })
                .then(function (doc) { return { page: page, doc: doc }; })
                .catch(function () { return { page: page, doc: null }; });
            })).then(function (results) {
              results.sort(function (a, b) { return a.page - b.page; });
              // Keep later successful pages even if one page fails; the old
              // break discarded everything after the first transient 500.
              results.forEach(function (result) {
                if (!result.doc) { missingPages.push(result.page); return; }
                addChapters(collectChaptersFromDoc(result.doc, selectors, jsPag.urlFor(result.page)));
              });
              progress(batch[batch.length - 1], totalPages);
            });
          });
        })(pages.slice(b, b + TOC_FETCH_BATCH));
      }
      return chain.then(function () {
        if (missingPages.length) {
          var e = new Error("Trang mục lục lỗi sau khi thử lại: " + missingPages.join(", ") +
            ". Trang web đang lỗi, hãy thử quét lại sau.");
          e.code = "scan_incomplete";
          throw e;
        }
        return all;
      });
    }

    // Total unknown: fetch pages one by one until one comes back short or
    // empty (the last page), or adds no new chapters.
    if (totalPages === 1 || perPage === 0) {
      return Promise.resolve(all);
    }
    var currentPage = 1;
    function nextPageStep() {
      if (currentPage >= MAX_TOC_PAGES) {
        return Promise.resolve(all);
      }
      var next = currentPage + 1;
      return withScanRetry(function () { return fetchListPage(jsPag.urlFor(next)); }).then(function (doc) {
        var found = collectChaptersFromDoc(doc, selectors, jsPag.urlFor(next));
        var added = addChapters(found);
        currentPage = next;
        progress(currentPage, 0);
        if (added === 0 || found.length < perPage) {
          return all;
        }
        return nextPageStep();
      }).catch(function () {
        return all;
      });
    }
    return nextPageStep();
  }

  // Novel page URL derived from a chapter page: chapter URLs carry the novel
  // slug as the path segment before /chuong-N-code
  // (…/vo-than-chua-te/chuong-201-lkizrYzBDDMw -> …/vo-than-chua-te).
  // Only used when the current page IS a chapter page (its URL contains
  // /chuong-N); a TOC page's own chapter links must not trigger this.
  function findNovelPageUrl() {
    try {
      var current = new URL(location.href);
      var m = /^(.*\/[^\/]+)\/chuong-\d+(?:[-\/]|$)/.exec(current.pathname);
      if (!m) return null;
      current.pathname = m[1];
      current.search = "";
      current.hash = "";
      return current.href;
    } catch (e) {
      return null;
    }
  }

  // Is this element (probably) visible? Used to avoid clicking a hidden
  // chapter-list button. getComputedStyle may not exist in some contexts —
  // then assume visible.
  function isVisible(el) {
    try {
      if (typeof window.getComputedStyle === "function") {
        var cs = window.getComputedStyle(el);
        if (cs && (cs.display === "none" || cs.visibility === "hidden")) {
          return false;
        }
      }
    } catch (e) {
      /* ignore — assume visible */
    }
    return true;
  }

  // Stepping stone for chapter pages whose site hides the TOC behind a
  // button instead of a link (MeTruyenChu: <a class="btn-dschuong"> opens
  // the "Danh sách chương" modal with the 100 links of the block holding
  // the current chapter). Clicks the button, waits for the modal's list to
  // load, collects its chapter links, then closes the modal again so the
  // page is left as found. Returns a Promise of the collected chapters
  // (possibly []) — never throws. Only 100 chapters (one block), NOT the
  // whole novel; the endpoint path above is what gets all of them.
  function collectFromChapterModal() {
    return new Promise(function (resolve) {
      var btn = null;
      var candidates = document.querySelectorAll(
        ".btn-dschuong, [class*='dschuong'], [class*='chapter-list-btn'], [class*='btn-toc']",
      );
      for (var i = 0; i < candidates.length; i++) {
        if (isVisible(candidates[i])) {
          btn = candidates[i];
          break;
        }
      }
      if (!btn) {
        // Generic hamburger: an element whose text is ☰/≡, or a bars icon.
        var all = document.querySelectorAll("a, button, [role='button']");
        for (var j = 0; j < all.length; j++) {
          var t = textOf(all[j]);
          if (t === "☰" || t === "≡") {
            if (isVisible(all[j])) {
              btn = all[j];
              break;
            }
          }
        }
      }
      if (!btn) {
        resolve([]);
        return;
      }
      var modal = null;
      function findModal() {
        var byId = null;
        try {
          byId = document.querySelector("#browse-chapter");
        } catch (e) {
          byId = null;
        }
        if (byId) {
          return byId;
        }
        // Fallback: smallest element whose text contains the modal title and
        // which holds chapter links.
        var els = document.querySelectorAll("div, section, aside");
        for (var k = 0; k < els.length; k++) {
          try {
            if ((els[k].textContent || "").indexOf("Danh sách chương") !== -1 &&
              els[k].querySelectorAll("a[href]").length > 0) {
              return els[k];
            }
          } catch (e) {
            /* ignore */
          }
        }
        return null;
      }
      function closeModal() {
        try {
          if (!modal) {
            return;
          }
          var closer = modal.querySelector(".b-close, [title='Đóng'], [title='Close']");
          if (closer && typeof closer.click === "function") {
            closer.click();
          }
        } catch (e) {
          /* best effort only — a modal left open is not a scan failure */
        }
      }
      try {
        btn.click();
      } catch (e) {
        resolve([]);
        return;
      }
      var waited = 0;
      var timer = setInterval(function () {
        waited += 150;
        modal = findModal();
        var chapters = [];
        if (modal) {
          chapters = collectLinksFrom(modal, GENERIC_LIST_SELECTORS);
          if (chapters.length === 0) {
            chapters = collectLinksHeuristic(modal);
          }
        }
        if (chapters.length > 0 || waited >= 15000) {
          clearInterval(timer);
          closeModal();
          resolve(chapters);
        }
      }, 150);
    });
  }

  function handleScan(requestId) {
    try {
      var rule = YXExtract.siteRuleFor(location.hostname);
      var selectors = rule && rule.list ? [rule.list] : GENERIC_LIST_SELECTORS;
      var tocUrl = findTocLink(document);
      var selectChapters = collectChapterJumpSelect(document, location.href);
      var onPageChapters = collectChaptersFromDoc(document, selectors, location.href);

      function reply(chapters, title, url, source) {
        post({
          type: "yx.scanResult",
          requestId: requestId,
          title: title,
          url: url,
          source: source,
          top: IS_TOP,
          chapters: chapters,
        });
      }

      if (selectChapters.length > 0) {
        reply(selectChapters, pageTitle(), location.href, "page");
        return;
      }

      // Last resort for chapter pages: open the site's chapter-list modal
      // (100 links of the block holding the current chapter), else the links
      // on this page. Never reports zero while the page has links.
      function modalFallback() {
        if (/\/chuong-\d+/.test(location.href)) {
          collectFromChapterModal().then(function (modalChapters) {
            if (modalChapters.length > 0) {
              reply(modalChapters, pageTitle(), location.href, "modal");
            } else {
              reply(onPageChapters, pageTitle(), location.href, "page");
            }
          });
        } else {
          reply(onPageChapters, pageTitle(), location.href, "page");
        }
      }

      // Walk one TOC document to its end: JS/AJAX pagination first (its
      // numbered links may be javascript: with no fetchable URL at all),
      // then URL pagination. An empty result falls back to the modal /
      // on-page links rather than reporting zero.
      function scanTocDoc(tocDoc, url, title, onEmpty) {
        var jsPag = findJsPagination(tocDoc, url);
        var walker = jsPag
          ? paginateJsToc(tocDoc, url, selectors, jsPag, requestId)
          : paginateToc(tocDoc, url, selectors);
        walker.then(function (chapters) {
          if (chapters.length === 0) {
            (onEmpty || modalFallback)();
          } else {
            reply(chapters, title, url, "toc");
          }
        }).catch(function (e) {
          fail(requestId, (e && e.code) || "scan_failed", String(e && e.message || e));
        });
      }

      // The table of contents is authoritative: a chapter page only carries
      // a partial list (MeTruyenChu chapter pages show a handful of chapter
      // links — 8 for a 4000+ chapter novel, 2026-12-10), so whenever a TOC
      // link exists, follow it and walk EVERY TOC page instead of trusting
      // the current page's list.
      if (tocUrl && tocUrl !== location.href) {
        withScanRetry(function () { return fetchDocument(tocUrl); })
          .then(function (tocDoc) {
            var titleEl = tocDoc.querySelector("h1");
            var tocTitle = titleEl ? textOf(titleEl) : pageTitle();
            scanTocDoc(tocDoc, tocUrl, tocTitle);
          })
          .catch(function (e) {
            fail(requestId, "toc_fetch_failed", String(e && e.message || e));
          });
        return;
      }

      // No text "mục lục" link. On a chapter page, the novel page itself
      // IS the table of contents: derive its URL from a chapter link and
      // fetch it — its JS pagination is what reaches all 6,104 chapters.
      // (A chapter page's own TOC button is only a hamburger with no link
      // text, so findTocLink can never see it.)
      var novelUrl = findNovelPageUrl();
      if (novelUrl && novelUrl !== location.href) {
        function derivedPageFailed(e) {
          // A modal block is a real (partial) chapter list; recommendations
          // on the chapter page are not. If the modal is empty too, say the
          // site failed instead of presenting on-page junk as a full scan.
          collectFromChapterModal().then(function (modalChapters) {
            if (modalChapters.length > 0) {
              reply(modalChapters, pageTitle(), location.href, "modal");
            } else {
              fail(requestId, "toc_fetch_failed",
                "Không tải được danh sách chương (" + String(e && e.message || e || "trang truyện rỗng") +
                "). Trang web đang lỗi, hãy thử lại sau.");
            }
          });
        }
        withScanRetry(function () { return fetchDocument(novelUrl); })
          .then(function (tocDoc) {
            var titleEl = tocDoc.querySelector("h1");
            var tocTitle = titleEl ? textOf(titleEl) : pageTitle();
            scanTocDoc(tocDoc, novelUrl, tocTitle, function () {
              derivedPageFailed(new Error("trang truyện không có danh sách chương"));
            });
          })
          .catch(derivedPageFailed);
        return;
      }

      // No (other) TOC link and not a chapter page: this page IS the list
      // (novel main page or a TOC page). Still paginate — the list may span
      // several pages, by URL or by JS/AJAX.
      if (onPageChapters.length > 0) {
        var jsPag = findJsPagination(document, location.href);
        var walker = jsPag
          ? paginateJsToc(document, location.href, selectors, jsPag, requestId)
          : paginateToc(document, location.href, selectors);
        walker.then(function (chapters) {
          reply(chapters, pageTitle(), location.href, "page");
        }).catch(function (e) {
          fail(requestId, (e && e.code) || "scan_failed", String(e && e.message || e));
        });
        return;
      }

      // Nothing on this page at all: a chapter page may still have its
      // modal; otherwise report empty honestly.
      modalFallback();
    } catch (e) {
      fail(requestId, (e && e.code) || "scan_failed", String(e && e.message || e));
    }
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
    // Fetching + extraction live in yx-extract.js (shared with the
    // background page, which fetches chapters without any tab). This
    // handler only validates the URL and streams the result back.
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

  function handleExtractCurrent(requestId) {
    try {
      var extracted = YXExtract.extractFromDocument(document, location.hostname);
      if (extracted.paywalled) {
        fail(requestId, "login_required", "Paywalled / login-required chapter");
        return;
      }
      if (!extracted.text.trim()) {
        fail(requestId, "empty_chapter", "No readable text on this page");
        return;
      }
      sendChapter(requestId, extracted.title || pageTitle(), extracted.text);
    } catch (e) {
      fail(requestId, "extract_failed", String(e && e.message || e));
    }
  }

  /* ------------------------------------------------------------------ */
  /* Media capture (YX "Tải video")                                      */
  /*                                                                     */
  /* Collects downloadable media on the current page: <video>/<audio>    */
  /* elements (incl. their <source> children) and plain links to media   */
  /* files or HLS/DASH manifests. Only metadata is sent back over the    */
  /* port — URLs, titles, guessed MIME types — never cookies, page HTML   */
  /* or media bytes.                                                     */
  /*                                                                     */
  /* Notes for the native side:                                          */
  /*  - `blob:` URLs cannot be downloaded directly; a blob: video first  */
  /*    tries to recover its real manifest URL (findManifestUrlInPage).  */
  /*    When no manifest is found, the native side may use yt-dlp       */
  /*    against the page URL ONLY on hosts yt-dlp supports (YouTube /    */
  /*    TikTok / Facebook); on any other host it must say plainly that  */
  /*    no direct link exists instead of failing with "Unsupported URL". */
  /*  - `.m3u8` / `.mpd` manifests must also go through yt-dlp (the     */
  /*    segmented downloader only handles plain media files).            */
  /*  - A manifest URL may carry a trailing path after the extension,    */
  /*    e.g. ".../playlist.m3u8/stream" (yanhh3d.you, 2026-12-10: the   */
  /*    bare .m3u8 returns the HTML player page; only ...m3u8/stream is */
  /*    a real manifest). The scan keeps that suffix — never truncate a  */
  /*    manifest URL at ".m3u8" / ".mpd".                                */
  /*  - The list is capped (MAX_MEDIA_ITEMS) and titles truncated so a   */
  /*    single yx.mediaResult message stays small.                       */
  /* ------------------------------------------------------------------ */

  var MAX_MEDIA_ITEMS = 100;
  var MAX_MEDIA_TITLE = 120;
  var MEDIA_EXTENSIONS = /\.(mp4|m4v|webm|mkv|mov|avi|flv|mp3|m4a|flac|wav|ogg|opus|aac)([?#]|$)/i;
  // NOTE the trailing [/]: some CDNs serve the master playlist at
  // ".../playlist.m3u8/stream" (yanhh3d.you, 2026-12-10), so the
  // extension may be followed by a path segment, not just ?/# / end.
  var MANIFEST_EXTENSIONS = /\.(m3u8|mpd)([?#\/]|$)/i;

  function mediaMimeType(url) {
    var m = /\.([a-z0-9]+)([?#]|$)/i.exec(url || "");
    if (!m) {
      return null;
    }
    switch (m[1].toLowerCase()) {
      case "mp4": case "m4v": return "video/mp4";
      case "webm": return "video/webm";
      case "mkv": return "video/x-matroska";
      case "mov": return "video/quicktime";
      case "mp3": return "audio/mpeg";
      case "m4a": return "audio/mp4";
      case "flac": return "audio/flac";
      case "wav": return "audio/wav";
      case "ogg": case "opus": return "audio/ogg";
      case "aac": return "audio/aac";
      case "m3u8": return "application/x-mpegURL";
      case "mpd": return "application/dash+xml";
      default: return null;
    }
  }

  // A manifest URL found anywhere in a page string (player config, data
  // attribute, JSON blob). Deliberately NOT global, so exec() is stateless.
  var MANIFEST_URL_PATTERN = /https?:\/\/[^\s"'\\<>]+\.(?:m3u8|mpd)(?:[?#][^\s"'\\<>]*)?/i;
  var MANIFEST_URL_PATTERN_G = /https?:\/\/[^\s"'\\<>]+\.(?:m3u8|mpd)(?:[?#][^\s"'\\<>]*)?/gi;

  // Image / tracking-pixel extensions: never a video stream, even when the
  // URL carries a manifest-looking query parameter (yanhh3d.you, 2026-12-10:
  // JWPlayer's ping.gif telemetry URL carries the playing page URL — the
  // bare .m3u8 — in a query parameter, so the manifest pattern matched the
  // whole tracking-pixel URL and the dialog listed it as a stream).
  var IMAGE_EXTENSIONS = /\.(gif|png|jpe?g|webp|svg|ico|bmp|avif)([?#]|$)/i;

  // True when `url` is a real manifest URL: the .m3u8/.mpd extension sits
  // in the PATH (before any ?query / #fragment), optionally followed by a
  // further path segment (".../playlist.m3u8/stream"), and the path is not
  // an image/tracking pixel. A URL whose extension only appears inside a
  // query parameter (".../ping.gif?pu=https%3A%2F%2F...%2F...m3u8") is NOT
  // a manifest, however the pattern matched it.
  function isManifestUrl(url) {
    if (!url || typeof url !== "string") {
      return false;
    }
    var path = url.split(/[?#]/, 1)[0];
    if (IMAGE_EXTENSIONS.test(path)) {
      return false;
    }
    return /\.(m3u8|mpd)(\/|$)/i.test(path);
  }

  // True when `url` points at an image or tracking pixel rather than media:
  // the PATH (before ?/#) ends with an image extension. Used as a choke
  // point in add() so a .gif can never be listed as a stream, whichever
  // scan path produced it.
  function isJunkMediaUrl(url) {
    if (!url || typeof url !== "string") {
      return false;
    }
    var path = url.split(/[?#]/, 1)[0];
    return IMAGE_EXTENSIONS.test(path);
  }

  // Some CDNs serve the master playlist at ".../playlist.m3u8/stream"
  // (yanhh3d.you, 2026-12-10: the bare .m3u8 returns the HTML player
  // page; only ...m3u8/stream is a real HLS manifest). MANIFEST_URL_PATTERN
  // stops at ".m3u8", so extend a match with the trailing "/..." path
  // segment from the same source string (up to whitespace, quote, or
  // angle bracket — a following ?query / #fragment rides along).
  function extendManifestUrl(source, match) {
    var end = match.index + match[0].length;
    if (source.charAt(end) !== "/") {
      return match[0];
    }
    var tail = /^\/[^\s"'\\<>]*/.exec(source.slice(end));
    return tail ? match[0] + tail[0] : match[0];
  }

  // A manifest URL found in an arbitrary string (attribute value, script
  // text, performance entry name). Prefers a clean whole-string URL,
  // falls back to the first manifest-URL pattern match (with its trailing
  // path kept, see extendManifestUrl). Returns null when nothing fits.
  // Every candidate is validated with isManifestUrl: the extension must be
  // in the URL's path, not merely inside a query parameter (a tracking
  // pixel carrying "...m3u8" in ?pu=... is not a manifest — yanhh3d.you,
  // 2026-12-10). When the first pattern match is invalid, later matches
  // in the same string are tried (a script block can hold both a ping URL
  // and the real manifest).
  function manifestUrlFromString(value) {
    if (!value) {
      return null;
    }
    // Whole-string URL only when the string IS one URL token (no spaces,
    // quotes, braces — a script block or JSON blob is not a URL, and the
    // lenient URL parser would otherwise "resolve" it into garbage).
    if (/^[^\s"'\\<>{}]+$/.test(value) && MANIFEST_EXTENSIONS.test(value)) {
      var abs = absoluteUrl(value);
      if (abs && isManifestUrl(abs)) {
        return abs;
      }
    }
    MANIFEST_URL_PATTERN_G.lastIndex = 0;
    var m;
    while ((m = MANIFEST_URL_PATTERN_G.exec(value)) !== null) {
      var candidate = extendManifestUrl(value, m);
      if (isManifestUrl(candidate)) {
        return candidate;
      }
    }
    return null;
  }

  /* Recover the real stream URL for a <video> whose currentSrc is a blob:
   * URL (HLS/DASH via hls.js / JW Player / Video.js). A blob: URL cannot
   * leave the page, and yt-dlp cannot extract most hosts' pages either —
   * feeding it the page URL fails with "Unsupported URL" (hoathinh3d.si,
   * 2026-12-10). The manifest is usually reachable from the DOM itself:
   *  1. a data-* attribute on the video element or an ancestor
   *     (data-source / data-url / data-src, sometimes JSON-ish), then
   *  2. the Resource Timing timeline: the player MUST fetch the manifest
   *     over the network to play, so its URL shows up in
   *     performance.getEntriesByType("resource") even when the page never
   *     prints it in the DOM (dynamic players, external player bundles —
   *     hoathinh3d.si, 2026-12-10), then
   *  3. an inline <script> holding the player config.
   * Returns an absolute http(s) manifest URL, or null when nothing is found.
   * The first script match wins: a wrong manifest is still strictly better
   * than a blob: URL (which can never download), and the picker shows the
   * video title so a mismatch is visible before downloading. */
  // Early manifest capture (hoathinh3d.si, 2026-12-10): the ResourceTiming
  // buffer is capped and a long video's segment fetches evict the manifest
  // entry long before the user opens the download dialog. Record the FIRST
  // manifest URL this frame ever fetches, the moment it appears, so the
  // scan can still report it after eviction. Installed at load;
  // buffered:true also catches entries fetched before injection (if still
  // in the buffer). Best-effort only — a frame without PerformanceObserver
  // simply has no capture. The first manifest fetched is the master
  // playlist the player started with, so it is the right one to keep.
  var capturedManifestUrl = null;
  function installManifestCapture() {
    try {
      if (typeof PerformanceObserver !== "function" || !performance || typeof performance.getEntriesByType !== "function") {
        return;
      }
      var observer = new PerformanceObserver(function (list) {
        try {
          var entries = (list && list.getEntries && list.getEntries()) || [];
          for (var i = 0; i < entries.length; i++) {
            if (capturedManifestUrl) {
              return;
            }
            var name = entries[i] && entries[i].name;
            if (!name) {
              continue;
            }
            var found = manifestUrlFromString(name);
            if (found) {
              capturedManifestUrl = found;
            }
          }
        } catch (e) {
          /* ignore */
        }
      });
      observer.observe({ type: "resource", buffered: true });
    } catch (e) {
      /* PerformanceObserver unavailable — ignore */
    }
  }
  installManifestCapture();

  function findManifestUrlInPerformance() {
    // A manifest captured when it was fetched beats a timeline that may
    // already have evicted it (see installManifestCapture).
    if (capturedManifestUrl) {
      return capturedManifestUrl;
    }
    // Entries are chronological, so the FIRST manifest entry is the master
    // playlist the player started with. Caveat: the timeline buffer is
    // capped (~150 entries by default, raised to 1000 at load) and old
    // entries are evicted — on a long video the manifest may already be
    // gone by the time the user opens the dialog. Best-effort only;
    // callers fall back to the DOM / script search. Each frame has its
    // own timeline, and yx.scanMedia runs in every frame, so the player
    // iframe's own entries are checked too.
    try {
      if (!performance || typeof performance.getEntriesByType !== "function") {
        return null;
      }
      var entries = performance.getEntriesByType("resource") || [];
      for (var i = 0; i < entries.length; i++) {
        var name = entries[i] && entries[i].name;
        if (!name) {
          continue;
        }
        var found = manifestUrlFromString(name);
        if (found) {
          return found;
        }
      }
    } catch (e) {
      /* performance unavailable — ignore */
    }
    return null;
  }

  function findManifestUrlInPage(videoEl) {
    var el = videoEl;
    while (el) {
      try {
        var attrs = el.attributes;
        if (attrs) {
          for (var i = 0; i < attrs.length; i++) {
            var value = (attrs[i] && attrs[i].value) || "";
            var found = manifestUrlFromString(value);
            if (found) {
              return found;
            }
          }
        }
      } catch (e) {
        /* ignore one bad element */
      }
      if (el === document.documentElement) {
        break;
      }
      el = el.parentElement;
    }
    var perf = findManifestUrlInPerformance();
    if (perf) {
      return perf;
    }
    try {
      var scripts = document.querySelectorAll("script");
      for (var s = 0; s < scripts.length; s++) {
        var text = scripts[s].textContent || "";
        var found = manifestUrlFromString(text);
        if (found) {
          return found;
        }
      }
    } catch (e) {
      /* ignore */
    }
    return null;
  }

  // Direct media file URL in an inline <script> (yanhh3d.you LINK2 "HD",
  // 2026-12-10: the JWPlayer page sets sources:[{file: "<signed fbcdn
  // mp4>"}]). Fallback only, used when no manifest was recovered for a
  // blob: video — a wrong file is still better than a blob: URL that can
  // never download, and the picker shows the video title so a mismatch is
  // visible before downloading.
  function findMediaUrlInScripts() {
    try {
      var scripts = document.querySelectorAll("script");
      for (var s = 0; s < scripts.length; s++) {
        var text = scripts[s].textContent || "";
        if (!text) {
          continue;
        }
        var m = /https?:\/\/[^\s"'\\<>]+\.(?:mp4|m4v|webm|mkv|mov|mp3|m4a)(?:[?#][^\s"'\\<>]*)?/i.exec(text);
        if (m) {
          return m[0];
        }
      }
    } catch (e) {
      /* ignore */
    }
    return null;
  }

  function handleScanMedia(requestId) {
    try {
      var seen = {};
      var items = [];

      function add(kind, rawUrl, title, durationSeconds) {
        if (items.length >= MAX_MEDIA_ITEMS) {
          return;
        }
        if (!rawUrl) {
          return;
        }
        var isBlob = rawUrl.indexOf("blob:") === 0;
        var url = isBlob ? rawUrl : absoluteUrl(rawUrl);
        if (!url || (!isBlob && !isHttpUrl(url) && url.indexOf("data:") !== 0)) {
          return;
        }
        if (url.indexOf("data:") === 0) {
          return; // inline data: URLs are not downloadable files.
        }
        if (!isBlob && isJunkMediaUrl(url)) {
          return; // image / tracking pixel (e.g. JWPlayer ping.gif) is never a stream.
        }
        var key = kind + "|" + url;
        if (seen[key]) {
          return;
        }
        seen[key] = true;
        items.push({
          kind: kind,
          url: url,
          title: (title || "").slice(0, MAX_MEDIA_TITLE),
          mimeType: isBlob ? null : mediaMimeType(url),
          isBlob: isBlob,
          durationSeconds: durationSeconds || null,
        });
      }

      // <video> / <audio> elements and their <source> children. currentSrc
      // is the URL the element actually plays (may be blob: on YouTube /
      // TikTok / Facebook — the native side routes those through yt-dlp).
      // A blob: src is unusable outside the page, so first try to recover
      // the real manifest URL (player config / data attribute); only when
      // nothing is found is the blob: item reported (the native side then
      // either extracts the page on a supported host or says plainly that
      // no direct link exists — never feeds the page URL to yt-dlp blindly).
      var mediaEls = document.querySelectorAll("video, audio");
      mediaEls.forEach(function (el) {
        var kind = el.tagName.toLowerCase() === "video" ? "video" : "audio";
        var title = el.getAttribute("title") || el.getAttribute("aria-label") || "";
        var duration = null;
        try {
          if (isFinite(el.duration) && el.duration > 0) {
            duration = Math.round(el.duration);
          }
        } catch (e) {
          duration = null;
        }
        var src = "";
        try {
          src = el.currentSrc || el.getAttribute("src") || "";
        } catch (e) {
          src = el.getAttribute("src") || "";
        }
        if (src) {
          if (src.indexOf("blob:") === 0) {
            var real = findManifestUrlInPage(el);
            if (real) {
              add("manifest", real, title, duration);
            } else {
              // No manifest anywhere: a direct media file named in an
              // inline script (signed mp4) is still downloadable.
              var media = findMediaUrlInScripts();
              if (media) {
                add("file", media, title, duration);
              } else {
                add(kind, src, title, duration);
              }
            }
          } else {
            add(kind, src, title, duration);
          }
        }
        el.querySelectorAll("source[src]").forEach(function (source) {
          add(kind, source.getAttribute("src") || "", title, duration);
        });
      });

      // Stream URLs in data-* attributes, document-wide (yanhh3d.you,
      // 2026-12-10: the server buttons carry data-src="...m3u8" and the
      // player div carries data-stream="...m3u8/stream"; the top frame
      // has no <video> and no <a href> to the stream at all). This finds
      // the manifest in the top frame even before playback starts, and in
      // the player iframe via its #player[data-stream]. Direct media files
      // in data-src are picked up too (signed mp4 links).
      try {
        document.querySelectorAll("[data-src],[data-stream],[data-url]").forEach(function (dataEl) {
          var dataTitle = "";
          try {
            dataTitle = dataEl.getAttribute("title") || textOf(dataEl) || "";
          } catch (e) {
            dataTitle = "";
          }
          ["data-src", "data-stream", "data-url"].forEach(function (attr) {
            var value = "";
            try {
              value = dataEl.getAttribute(attr) || "";
            } catch (e) {
              value = "";
            }
            if (!value) {
              return;
            }
            var manifest = manifestUrlFromString(value);
            if (manifest) {
              add("manifest", manifest, dataTitle, null);
              return;
            }
            if (MEDIA_EXTENSIONS.test(value)) {
              add("file", value, dataTitle, null);
            }
          });
        });
      } catch (e) {
        /* a page that breaks this scan must never break the bridge */
      }

      // Plain links to media files and HLS/DASH manifests.
      var links = document.querySelectorAll("a[href]");
      links.forEach(function (a) {
        var href = a.getAttribute("href") || "";
        if (MANIFEST_EXTENSIONS.test(href)) {
          add("manifest", href, textOf(a), null);
        } else if (MEDIA_EXTENSIONS.test(href)) {
          add("file", href, textOf(a), null);
        }
      });

      // Last resort when nothing above found anything (a playing video
      // whose manifest is not in the DOM at scan time): the manifest the
      // player fetched is either still in the ResourceTiming timeline or
      // was captured by the PerformanceObserver when it first appeared
      // (see installManifestCapture) — either way findManifestUrlInPerformance
      // returns it. This is what makes a scan succeed on a page where the
      // video is already playing but the DOM scan came up empty.
      if (items.length === 0) {
        var perfManifest = findManifestUrlInPerformance();
        if (perfManifest) {
          add("manifest", perfManifest, "", null);
        }
      }

      post({
        type: "yx.mediaResult",
        requestId: requestId,
        pageUrl: location.href,
        pageTitle: pageTitle(),
        top: IS_TOP,
        frameUrl: location.href,
        items: items,
      });
    } catch (e) {
      fail(requestId, "scan_media_failed", String(e && e.message || e));
    }
  }

  /* ------------------------------------------------------------------ */
  /* Tap-a-character (YX Chinese learning Phase 2)                       */
  /*                                                                     */
  /* The native side sends `yx.charTapEnable` (once per page, in reply  */
  /* to our `yx.ready` hello, or when the tab becomes selected); only    */
  /* then is the click listener installed. Until then this section is    */
  /* dead code — the script stays inert, per the protocol rules.         */
  /*                                                                     */
  /* Gesture rules (least invasive by design):                           */
  /*  - The listener is passive: it never calls preventDefault() or      */
  /*    stopPropagation(), so taps on links, buttons and inputs behave   */
  /*    exactly as before. It only *observes* the click.                */
  /*  - Taps whose target is inside an interactive element (link,        */
  /*    button, input, select, textarea, video/audio, …) are ignored.   */
  /*  - Only a tap that lands on a CJK character reports anything.      */
  /*  - Double-tap-to-zoom is not hijacked: the lookup is scheduled      */
  /*    280 ms after the click and cancelled if a `dblclick` arrives.    */
  /*  - A tap that dismisses a text selection (long-press select, then   */
  /*    tap elsewhere) does not trigger a lookup within 700 ms of the    */
  /*    selection existing.                                               */
  /*  - What leaves the page: one small event `{char, word, context}` —  */
  /*    plain text only, no HTML, no cookies, no URLs. The native side  */
  /*    looks the word up offline and shows the same bottom sheet as     */
  /*    Phase 1's long-press lookup.                                     */
  /* ------------------------------------------------------------------ */

  var charTapEnabled = false;
  var charTapPendingTimer = null;
  var lastSelectionMs = 0;
  var CHAR_TAP_DELAY_MS = 280; // > double-tap window, so dblclick can cancel us.
  var CHAR_TAP_SELECTION_GRACE_MS = 700;
  var MAX_WORD_CHARS = 8; // matches OpenCidianDictionary.MAX_WORD_LENGTH.
  var CJK_RE = /[㐀-䶿一-鿿豈-﫿]/;
  var INTERACTIVE_SELECTOR =
    "a, button, input, select, textarea, [role='button'], " +
    "[contenteditable='true'], summary, label, video, audio";

  function isCjkChar(ch) {
    return typeof ch === "string" && ch.length === 1 && CJK_RE.test(ch);
  }

  function onCharTapSelectionChange() {
    var sel = window.getSelection();
    if (sel && !sel.isCollapsed) {
      lastSelectionMs = Date.now();
    }
  }

  // The character under (x, y), via caretRangeFromPoint. Falls back to the
  // first CJK run of a short element under the point (only when the caret API
  // is missing); returns null when there is no CJK text under the tap.
  function charAtPoint(x, y) {
    try {
      if (typeof document.caretRangeFromPoint === "function") {
        var range = document.caretRangeFromPoint(x, y);
        if (range) {
          var node = range.startContainer;
          var offset = range.startOffset;
          if (node && node.nodeType === Node.TEXT_NODE) {
            var text = node.nodeValue || "";
            if (offset < text.length) {
              return { text: text, offset: offset };
            }
          }
        }
      }
    } catch (e) {
      /* fall through to elementFromPoint */
    }
    try {
      var el = document.elementFromPoint(x, y);
      if (el) {
        var t = el.textContent || "";
        // Only trust a short element: a big container's first CJK run is
        // usually far from where the user actually tapped.
        if (t.length <= 200) {
          var m = /[㐀-䶿一-鿿豈-﫿]+/.exec(t);
          if (m) {
            return { text: m[0], offset: 0 };
          }
        }
      }
    } catch (e) {
      /* no character found */
    }
    return null;
  }

  // The dictionary word starting at the tapped character: the CJK run from
  // the tap offset, capped at MAX_WORD_CHARS. The native side tries the whole
  // word, then its longest prefix, so a tap mid-word still finds the word.
  function wordStartingAt(text, offset) {
    var word = "";
    for (var i = offset; i < text.length && word.length < MAX_WORD_CHARS; i++) {
      var ch = text[i];
      if (!isCjkChar(ch)) {
        break;
      }
      word += ch;
    }
    return word;
  }

  function cancelPendingCharLookup() {
    if (charTapPendingTimer !== null) {
      clearTimeout(charTapPendingTimer);
      charTapPendingTimer = null;
    }
  }

  function onCharTapClick(event) {
    if (!charTapEnabled || event.defaultPrevented) {
      return;
    }
    if (event.button !== 0) {
      return; // primary button only.
    }
    if (event.metaKey || event.ctrlKey || event.shiftKey || event.altKey) {
      return;
    }
    var target = event.target;
    if (target && target.closest) {
      try {
        if (target.closest(INTERACTIVE_SELECTOR)) {
          return;
        }
      } catch (e) {
        return;
      }
    }
    if (Date.now() - lastSelectionMs < CHAR_TAP_SELECTION_GRACE_MS) {
      return; // this tap is probably dismissing a text selection.
    }
    var x = event.clientX;
    var y = event.clientY;
    cancelPendingCharLookup();
    charTapPendingTimer = setTimeout(function () {
      charTapPendingTimer = null;
      var hit = charAtPoint(x, y);
      if (!hit) {
        return;
      }
      var ch = hit.text[hit.offset];
      if (!isCjkChar(ch)) {
        return;
      }
      var word = wordStartingAt(hit.text, hit.offset);
      if (!word) {
        return;
      }
      var context = hit.text.slice(
        Math.max(0, hit.offset - 10),
        Math.min(hit.text.length, hit.offset + word.length + 10),
      );
      // Event, not a request: the sheet the native side shows IS the reply,
      // so no requestId and no yx.error is expected for this type.
      post({ type: "yx.charAtPoint", char: ch, word: word, context: context });
    }, CHAR_TAP_DELAY_MS);
  }

  function enableCharTap(requestId) {
    try {
      if (!charTapEnabled) {
        charTapEnabled = true;
        document.addEventListener("click", onCharTapClick, true);
        document.addEventListener("dblclick", cancelPendingCharLookup, true);
        document.addEventListener("selectionchange", onCharTapSelectionChange, true);
      }
      post({ type: "yx.charTapEnabled", requestId: requestId });
    } catch (e) {
      fail(requestId, "char_tap_failed", String(e && e.message || e));
    }
  }

  function disableCharTap(requestId) {
    try {
      if (charTapEnabled) {
        charTapEnabled = false;
        cancelPendingCharLookup();
        document.removeEventListener("click", onCharTapClick, true);
        document.removeEventListener("dblclick", cancelPendingCharLookup, true);
        document.removeEventListener("selectionchange", onCharTapSelectionChange, true);
      }
      post({ type: "yx.charTapDisabled", requestId: requestId });
    } catch (e) {
      fail(requestId, "char_tap_failed", String(e && e.message || e));
    }
  }

  /* ------------------------------------------------------------------ */
  /* Floating download button (YX "Tải video", IDM-style)               */
  /*                                                                     */
  /* A small button glued to the top-right corner of the biggest visible */
  /* <video> on the page — one tap opens the download dialog, no menu    */
  /* diving. It is a plain DOM element this script owns: it never calls  */
  /* preventDefault/stopPropagation on PAGE events, only on its own      */
  /* clicks (so a tap on the button does not also toggle play).          */
  /*                                                                     */
  /* Rules:                                                              */
  /*  - Shown only while a video with a real source is visible: at      */
  /*    least 160x90 px on screen and at least partly in the viewport.  */
  /*  - Top-right corner (playback controls live at the bottom), small, */
  /*    semi-transparent, never wider than the video itself.            */
  /*  - Dismissible: the x hides it until the next navigation (a new     */
  /*    document gets a fresh script instance).                          */
  /*  - A MutationObserver watches for videos being added/removed or    */
  /*    getting a source; scroll/resize re-positions the button. All    */
  /*    observers are passive and debounced so they cannot jank the page.*/
  /*  - Tap sends `yx.videoDownloadTap` {url, title} over the native    */
  /*    port; the app opens the same download dialog (direct URL, so    */
  /*    no page scan is needed). If the port is gone the tap does        */
  /*    nothing — the menu entry still works.                            */
  /* ------------------------------------------------------------------ */

  var videoButtonEl = null;
  var videoButtonDismissed = false;
  var videoButtonVideo = null;
  var videoButtonRafPending = false;
  var videoButtonCheckTimer = null;
  var VIDEO_BUTTON_MIN_W = 160;
  var VIDEO_BUTTON_MIN_H = 90;
  var VIDEO_BUTTON_CHECK_DEBOUNCE_MS = 300;

  function videoButtonStyle() {
    return "position:fixed;z-index:2147483647;display:flex;align-items:center;" +
      "gap:6px;padding:6px 10px;border-radius:18px;border:1px solid rgba(255,255,255,0.35);" +
      "background:rgba(88,28,135,0.92);color:#fff;font-size:13px;font-weight:600;" +
      "font-family:sans-serif;line-height:1;cursor:pointer;opacity:0.95;" +
      "box-shadow:0 2px 8px rgba(0,0,0,0.45);white-space:nowrap;" +
      "user-select:none;-webkit-user-select:none;touch-action:manipulation;";
  }

  function videoButtonDismissStyle() {
    return "display:flex;align-items:center;justify-content:center;" +
      "width:16px;height:16px;border-radius:50%;background:rgba(255,255,255,0.22);" +
      "color:#fff;font-size:11px;line-height:1;cursor:pointer;";
  }

  function bestVisibleVideo() {
    var best = null;
    var bestArea = 0;
    var videos = document.querySelectorAll("video");
    for (var i = 0; i < videos.length; i++) {
      var el = videos[i];
      var src = "";
      try {
        src = el.currentSrc || el.getAttribute("src") || "";
      } catch (e) {
        src = "";
      }
      if (!src) {
        var source = el.querySelector("source[src]");
        if (source) {
          src = source.getAttribute("src") || "";
        }
      }
      if (!src) {
        continue;
      }
      var rect;
      try {
        rect = el.getBoundingClientRect();
      } catch (e) {
        continue;
      }
      if (rect.width < VIDEO_BUTTON_MIN_W || rect.height < VIDEO_BUTTON_MIN_H) {
        continue;
      }
      var visibleW = Math.min(rect.right, window.innerWidth) - Math.max(rect.left, 0);
      var visibleH = Math.min(rect.bottom, window.innerHeight) - Math.max(rect.top, 0);
      if (visibleW < VIDEO_BUTTON_MIN_W || visibleH < VIDEO_BUTTON_MIN_H) {
        continue;
      }
      var area = visibleW * visibleH;
      if (area > bestArea) {
        bestArea = area;
        best = el;
      }
    }
    return best;
  }

  function videoButtonRect(video) {
    try {
      return video.getBoundingClientRect();
    } catch (e) {
      return null;
    }
  }

  function positionVideoButton() {
    if (!videoButtonEl || !videoButtonVideo || videoButtonDismissed) {
      return;
    }
    var rect = videoButtonRect(videoButtonVideo);
    if (!rect || rect.width < VIDEO_BUTTON_MIN_W || rect.height < VIDEO_BUTTON_MIN_H) {
      hideVideoButton();
      return;
    }
    var visibleW = Math.min(rect.right, window.innerWidth) - Math.max(rect.left, 0);
    var visibleH = Math.min(rect.bottom, window.innerHeight) - Math.max(rect.top, 0);
    if (visibleW < VIDEO_BUTTON_MIN_W || visibleH < VIDEO_BUTTON_MIN_H) {
      hideVideoButton();
      return;
    }
    var right = Math.max(8, window.innerWidth - rect.right + 10);
    var top = Math.max(8, rect.top + 10);
    videoButtonEl.style.right = right + "px";
    videoButtonEl.style.top = top + "px";
  }

  function showVideoButton(video) {
    if (videoButtonDismissed) {
      return;
    }
    var src = "";
    try {
      src = video.currentSrc || video.getAttribute("src") || "";
    } catch (e) {
      src = "";
    }
    if (!src) {
      var source = video.querySelector("source[src]");
      if (source) {
        src = source.getAttribute("src") || "";
      }
    }
    if (!src) {
      return;
    }
    if (!videoButtonEl) {
      var btn = document.createElement("div");
      btn.setAttribute("id", "yx-video-download-btn");
      try {
        btn.style.cssText = videoButtonStyle();
      } catch (e) {
        /* unstyled fallback still shows the label */
      }
      var label = document.createElement("span");
      label.textContent = "↓ Tải video";
      btn.appendChild(label);
      var dismiss = document.createElement("span");
      dismiss.textContent = "×";
      try {
        dismiss.style.cssText = videoButtonDismissStyle();
      } catch (e) {
        /* ignore */
      }
      dismiss.addEventListener("click", function (event) {
        event.stopPropagation();
        event.preventDefault();
        videoButtonDismissed = true;
        hideVideoButton();
      });
      btn.appendChild(dismiss);
      btn.addEventListener("click", function (event) {
        event.stopPropagation();
        event.preventDefault();
        onVideoButtonTap();
      });
      videoButtonEl = btn;
      try {
        (document.body || document.documentElement).appendChild(btn);
      } catch (e) {
        videoButtonEl = null;
        return;
      }
    }
    videoButtonVideo = video;
    videoButtonEl.style.display = "flex";
    positionVideoButton();
  }

  function hideVideoButton() {
    if (videoButtonEl) {
      try {
        videoButtonEl.style.display = "none";
      } catch (e) {
        /* ignore */
      }
    }
    videoButtonVideo = null;
  }

  function onVideoButtonTap() {
    if (!videoButtonVideo) {
      return;
    }
    var src = "";
    try {
      src = videoButtonVideo.currentSrc || videoButtonVideo.getAttribute("src") || "";
    } catch (e) {
      src = "";
    }
    if (!src) {
      var source = videoButtonVideo.querySelector("source[src]");
      if (source) {
        src = source.getAttribute("src") || "";
      }
    }
    if (!src) {
      return;
    }
    // A blob: src cannot leave the page: try to recover the real manifest
    // URL first, so the tap opens the dialog with a downloadable link
    // instead of a dead blob: URL (hoathinh3d.si, 2026-12-10). When nothing
    // is found the blob: URL is still posted — the native side then scans
    // the page (non-hard host) or extracts it (YouTube/TikTok/Facebook),
    // and reports a plain error rather than a yt-dlp failure.
    if (src.indexOf("blob:") === 0) {
      var real = findManifestUrlInPage(videoButtonVideo);
      if (real) {
        src = real;
      }
    }
    var title = "";
    try {
      title = videoButtonVideo.getAttribute("title") || videoButtonVideo.getAttribute("aria-label") || document.title || "";
    } catch (e) {
      title = "";
    }
    // The tap must reach the native side even when this frame's port died
    // (native side dropped it, session re-registered, tab restored after
    // a crash): reconnect once and retry; if that still fails, hand the
    // tap to the top frame, whose port may still be alive. A tap that
    // silently goes nowhere is the "nút tải ở ngoài bấm không được"
    // failure (yanhh3d.you, 2026-12-10) — every path here is tried before
    // giving up.
    var tap = { type: "yx.videoDownloadTap", url: src, title: title };
    if (!port) {
      connect();
    }
    if (!post(tap)) {
      connect();
      if (!post(tap) && !IS_TOP) {
        try {
          window.parent.postMessage({ yxVideoTapRelay: true, url: src, title: title }, "*");
        } catch (e) {
          /* nowhere left to send it */
        }
      }
    }
  }

  function refreshVideoButton() {
    if (videoButtonDismissed) {
      return;
    }
    var video = bestVisibleVideo();
    if (!video) {
      hideVideoButton();
      return;
    }
    if (videoButtonEl && videoButtonVideo === video && videoButtonEl.style.display !== "none") {
      positionVideoButton();
      return;
    }
    showVideoButton(video);
  }

  function scheduleVideoButtonCheck() {
    if (videoButtonCheckTimer !== null) {
      return;
    }
    videoButtonCheckTimer = setTimeout(function () {
      videoButtonCheckTimer = null;
      try {
        refreshVideoButton();
      } catch (e) {
        /* a page that breaks observation must never break the bridge */
      }
    }, VIDEO_BUTTON_CHECK_DEBOUNCE_MS);
  }

  function requestVideoButtonReposition() {
    if (videoButtonRafPending) {
      return;
    }
    videoButtonRafPending = true;
    var raf = window.requestAnimationFrame || function (cb) { return setTimeout(cb, 100); };
    raf(function () {
      videoButtonRafPending = false;
      try {
        if (videoButtonEl && videoButtonEl.style.display !== "none") {
          positionVideoButton();
        }
      } catch (e) {
        /* ignore */
      }
    });
  }

  function startVideoButtonObserver() {
    try {
      if (typeof MutationObserver === "function") {
        var observer = new MutationObserver(function () {
          scheduleVideoButtonCheck();
        });
        observer.observe(document.documentElement || document, {
          childList: true,
          subtree: true,
          attributes: true,
          attributeFilter: ["src"],
        });
      }
    } catch (e) {
      /* observation is best-effort; the initial check below still runs */
    }
    window.addEventListener("scroll", requestVideoButtonReposition, true);
    window.addEventListener("resize", requestVideoButtonReposition);
    scheduleVideoButtonCheck();
  }

  /* ------------------------------------------------------------------ */

  connect();
  // Fan-out listener: a request forwarded by another frame in this tab
  // arrives as a window message (see forwardRequest / onForwardedMessage).
  window.addEventListener("message", onForwardedMessage);
  window.addEventListener("pageshow", function () {
    if (!port) {
      connect();
    }
  });
  window.addEventListener("pagehide", function () {
    if (port) {
      try {
        port.disconnect();
      } catch (e) {
        /* ignore */
      }
      port = null;
    }
    hideVideoButton();
  });
  startVideoButtonObserver();
})();
