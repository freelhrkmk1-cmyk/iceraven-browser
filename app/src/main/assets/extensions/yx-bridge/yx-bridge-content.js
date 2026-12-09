/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

/* YX Bridge content script.
 *
 * Shared dispatcher + novel TXT extraction. Runs in every http(s) page
 * (content_scripts, document_idle) but does NOTHING until the native side
 * sends a request over the "yxNovel" native port.
 *
 * Message protocol (full spec: YX_BRIDGE_PROTOCOL.md in the yxbridge package):
 *   - Every message is a JSON object with a `type` field ("yx.*") and a
 *     `requestId` the native side uses to correlate replies.
 *   - Native -> content:  "yx.scan", "yx.fetchChapter", "yx.extractCurrent",
 *                          "yx.scanMedia", "yx.charTapEnable", "yx.charTapDisable"
 *   - Content -> native:  "yx.scanResult", "yx.chapterChunk", "yx.chapterEnd",
 *                          "yx.mediaResult", "yx.ready", "yx.charAtPoint",
 *                          "yx.charTapEnabled", "yx.charTapDisabled", "yx.error"
 *
 * The script stays inert until the native side talks to it: on connect it only
 * sends one tiny `yx.ready` hello (no DOM reads/writes, no network). The
 * tap-a-character click listener (Phase 2, see below) is installed only after
 * the native side sends `yx.charTapEnable`.
 *
 * All fetching uses fetch(url, { credentials: "include" }) inside the page,
 * so chapters the user is logged in for can be read. Nothing is sent to any
 * third party; results only go back over the native port to the app.
 */
(function () {
  "use strict";

  var PORT_NAME = "yxNovel";
  var CHUNK_SIZE = 48 * 1024; // native port messages stay small; chapters are chunked.
  var MAX_FOLLOW_PAGES = 10; // max "next page" hops inside one multi-page chapter.

  var port = null;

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
    port.onMessage.addListener(onNativeMessage);
    // Hello: tells the native side this page has a live bridge port, so it can
    // enable page features (currently: tap-a-character). Tiny on purpose —
    // no page data, no DOM reads. The native side may answer with feature
    // enable messages; if nobody listens, this is silently dropped.
    post({ type: "yx.ready" });
  }

  function post(message) {
    if (port) {
      try {
        port.postMessage(message);
      } catch (e) {
        /* port is gone (page navigating away); nothing to do. */
      }
    }
  }

  function fail(requestId, code, detail) {
    post({ type: "yx.error", requestId: requestId, code: code, message: detail || code });
  }

  function onNativeMessage(message) {
    if (!message || typeof message.type !== "string") {
      return;
    }
    switch (message.type) {
      case "yx.scan":
        handleScan(message.requestId);
        break;
      case "yx.fetchChapter":
        handleFetchChapter(message.requestId, message.url);
        break;
      case "yx.extractCurrent":
        handleExtractCurrent(message.requestId);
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
      default:
        fail(message.requestId, "unknown_type", "Unsupported message type: " + message.type);
    }
  }

  /* ------------------------------------------------------------------ */
  /* Small DOM helpers                                                   */
  /* ------------------------------------------------------------------ */

  function textOf(node) {
    return (node && node.textContent ? node.textContent : "").replace(/\s+/g, " ").trim();
  }

  function absoluteUrl(href) {
    try {
      return new URL(href, location.href).href;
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
    // Chapter links usually read like "第123章 ...", "Chương 123 ...", "Chapter 12".
    if (/第\s*\d+\s*[章節节回]/.test(title)) return true;
    if (/^\s*(chương|chuong)\s*\d+/i.test(title)) return true;
    if (/^\s*chapter\s*\d+/i.test(title)) return true;
    // Fallback: short link text inside a chapter-list container (checked by caller).
    if (title.length <= 40 && /(章|chương|chapter)/i.test(title)) return true;
    return false;
  }

  /* ------------------------------------------------------------------ */
  /* Per-site rules. Add a rule here when a site needs special handling. */
  /* Each rule: host substring match, optional selectors.                */
  /* ------------------------------------------------------------------ */

  var SITE_RULES = [
    // qidian.com — chapter list: #j-catalogWrap links; content: .read-content j_readContent
    { host: "qidian.com", list: "#j-catalogWrap a, .volume-list a, .catalog-list a", content: ".read-content", title: "h1, .text-head h1" },
    // jjwxc.net — content: #oneboolt / .noveltext
    { host: "jjwxc.net", content: ".noveltext, #oneboolt", title: "h1" },
    // 69shu / 69shuba
    { host: "69shu", list: ".catalog a, #catalog a", content: ".txtnav, #content, .content", title: "h1" },
    // biquge variants (biquge, bqg, biququ, etc.)
    { host: "biqu", list: "#list a, .list-chapter a, #chapters a", content: "#content, .content, #chaptercontent", title: "h1" },
    // uukanshu
    { host: "uukanshu", list: "#chapterList a, .chapter-list a", content: "#content, .content", title: "h1" },
    // truyenfull / truyenyy / Vietnamese novel sites
    { host: "truyenfull", list: "#list-chapter a, .list-chapter a", content: "#chapter-c, .chapter-c", title: "h1, .chapter-title" },
    { host: "truyenyy", list: ".list-chapter a", content: "#chapter-content, .chapter-content", title: "h1" },
    // generic Chinese aggregators
    { host: "xswang", list: "#list a", content: "#content", title: "h1" },
  ];

  function siteRule() {
    var host = location.hostname || "";
    for (var i = 0; i < SITE_RULES.length; i++) {
      if (host.indexOf(SITE_RULES[i].host) !== -1) {
        return SITE_RULES[i];
      }
    }
    return null;
  }

  var GENERIC_LIST_SELECTORS = [
    "#list a", ".list-chapter a", "#chapterList a", ".chapter-list a",
    "#catalog a", ".catalog a", ".volume-list a", ".directory a", "#directory a",
  ];
  var GENERIC_CONTENT_SELECTORS = [
    "#content", ".content", "#chaptercontent", "#chapter-content",
    ".chapter-content", ".read-content", ".noveltext", "#chapter-c",
    "article", ".article", "main",
  ];
  var REMOVE_SELECTORS = [
    "script", "style", "noscript", "iframe", "ins",
    ".ad", ".ads", "[class*=ad-]", "[id*=ad-]", "[class*=banner]", "[class*=recommend]",
    ".hidden", "[style*='display: none']", "[style*='display:none']",
    ".chapter-nav", ".page-nav", ".pagination",
  ];

  /* ------------------------------------------------------------------ */
  /* Chapter-list scanning                                               */
  /* ------------------------------------------------------------------ */

  function collectLinksFrom(root, selectorList) {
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
        var url = absoluteUrl(a.getAttribute("href") || "");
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
  function collectLinksHeuristic(root) {
    var best = [];
    var links = root.querySelectorAll("a[href]");
    var buckets = new Map();
    links.forEach(function (a) {
      if (!isProbablyChapterLink(a)) {
        return;
      }
      var url = absoluteUrl(a.getAttribute("href") || "");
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

  function handleScan(requestId) {
    try {
      var rule = siteRule();
      var selectors = rule && rule.list ? [rule.list] : GENERIC_LIST_SELECTORS;
      var chapters = collectLinksFrom(document, selectors);
      if (chapters.length === 0) {
        chapters = collectLinksHeuristic(document);
      }
      if (chapters.length > 0) {
        post({
          type: "yx.scanResult",
          requestId: requestId,
          title: pageTitle(),
          url: location.href,
          source: "page",
          chapters: chapters,
        });
        return;
      }
      // No list on this page (probably a chapter page): follow the TOC link.
      var tocUrl = findTocLink(document);
      if (!tocUrl) {
        post({
          type: "yx.scanResult",
          requestId: requestId,
          title: pageTitle(),
          url: location.href,
          source: "page",
          chapters: [],
        });
        return;
      }
      fetch(tocUrl, { credentials: "include" })
        .then(function (resp) {
          if (!resp.ok) {
            throw new Error("HTTP " + resp.status);
          }
          return resp.text();
        })
        .then(function (html) {
          var doc = new DOMParser().parseFromString(html, "text/html");
          var tocChapters = collectLinksFrom(doc, selectors);
          if (tocChapters.length === 0) {
            tocChapters = collectLinksHeuristic(doc);
          }
          var titleEl = doc.querySelector("h1");
          post({
            type: "yx.scanResult",
            requestId: requestId,
            title: titleEl ? textOf(titleEl) : pageTitle(),
            url: tocUrl,
            source: "toc",
            chapters: tocChapters,
          });
        })
        .catch(function (e) {
          fail(requestId, "toc_fetch_failed", String(e && e.message || e));
        });
    } catch (e) {
      fail(requestId, "scan_failed", String(e && e.message || e));
    }
  }

  /* ------------------------------------------------------------------ */
  /* Chapter text extraction                                             */
  /* ------------------------------------------------------------------ */

  function looksPaywalled(doc) {
    // textContent (not innerText): works on DOMParser docs too.
    var bodyText = (doc.body ? doc.body.textContent || "" : "").slice(0, 2000);
    return /请登录|請登錄|需要订阅|VIP章节|本章为付费章节|请先登录/i.test(bodyText);
  }

  function cleanContentNode(node) {
    var clone = node.cloneNode(true);
    REMOVE_SELECTORS.forEach(function (sel) {
      var bad;
      try {
        bad = clone.querySelectorAll(sel);
      } catch (e) {
        return;
      }
      bad.forEach(function (el) {
        el.remove();
      });
    });
    return clone;
  }

  function nodeToText(node) {
    // Turn <br> into newlines and block elements into paragraphs, then read text.
    // Use the node's own document: fetched chapters are parsed docs, not this page.
    var ownerDoc = node.ownerDocument || document;
    var clone = cleanContentNode(node);
    clone.querySelectorAll("br").forEach(function (br) {
      br.replaceWith(ownerDoc.createTextNode("\n"));
    });
    var parts = [];
    var walker = ownerDoc.createTreeWalker(clone, NodeFilter.SHOW_ELEMENT, null);
    var blocks = [];
    var current = walker.currentNode;
    while (current) {
      var tag = current.tagName;
      if (tag === "P" || tag === "DIV" || tag === "H1" || tag === "H2" || tag === "H3" || tag === "LI") {
        blocks.push(current);
      }
      current = walker.nextNode();
    }
    // Keep only leaf blocks: an outer <div> holding <p>s would duplicate their text.
    var leafBlocks = blocks.filter(function (b) {
      return !b.querySelector("p, div, h1, h2, h3, li");
    });
    if (leafBlocks.length > 0) {
      leafBlocks.forEach(function (b) {
        var t = (b.textContent || "").replace(/[ \t]+/g, " ").trim();
        if (t) {
          parts.push(t);
        }
      });
    } else {
      var t = (clone.textContent || "").replace(/[ \t]+/g, " ").trim();
      if (t) {
        parts.push(t);
      }
    }
    return parts.join("\n\n");
  }

  function extractFromDocument(doc) {
    if (looksPaywalled(doc)) {
      return { paywalled: true, text: "", title: "" };
    }
    var rule = siteRule();
    var selectors = rule && rule.content ? [rule.content] : GENERIC_CONTENT_SELECTORS;
    var best = null;
    var bestLen = 0;
    selectors.forEach(function (sel) {
      var nodes;
      try {
        nodes = doc.querySelectorAll(sel);
      } catch (e) {
        return;
      }
      nodes.forEach(function (n) {
        var len = (n.textContent || "").length;
        if (len > bestLen) {
          bestLen = len;
          best = n;
        }
      });
    });
    if (!best) {
      // Last resort: the whole body minus obvious chrome.
      best = doc.body;
    }
    var title = "";
    var titleSelectors = (rule && rule.title) || "h1";
    var titleEl = doc.querySelector(titleSelectors);
    if (titleEl) {
      title = textOf(titleEl);
    }
    return { paywalled: false, text: nodeToText(best), title: title };
  }

  function nextPageUrl(doc) {
    var links = doc.querySelectorAll("a[href]");
    for (var i = 0; i < links.length; i++) {
      var t = textOf(links[i]);
      if (/^下一页|下一頁|next/i.test(t)) {
        return absoluteUrl(links[i].getAttribute("href") || "");
      }
    }
    return null;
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
    if (!isHttpUrl(url)) {
      fail(requestId, "bad_url", "Not an http(s) chapter URL: " + url);
      return;
    }
    var fullText = "";
    var chapterTitle = "";
    var hops = 0;
    var currentUrl = url;

    function fetchOne(pageUrl) {
      return fetch(pageUrl, { credentials: "include" })
        .then(function (resp) {
          if (resp.status === 401 || resp.status === 403) {
            throw { code: "login_required", message: "HTTP " + resp.status };
          }
          if (!resp.ok) {
            throw { code: "http_error", message: "HTTP " + resp.status };
          }
          return resp.text();
        })
        .then(function (html) {
          var doc = new DOMParser().parseFromString(html, "text/html");
          var extracted = extractFromDocument(doc);
          if (extracted.paywalled) {
            throw { code: "login_required", message: "Paywalled / login-required chapter" };
          }
          if (!chapterTitle && extracted.title) {
            chapterTitle = extracted.title;
          }
          if (extracted.text) {
            fullText += (fullText ? "\n\n" : "") + extracted.text;
          }
          var next = nextPageUrl(doc);
          if (next && next !== pageUrl && hops < MAX_FOLLOW_PAGES) {
            hops++;
            return fetchOne(next);
          }
        });
    }

    fetchOne(currentUrl)
      .then(function () {
        if (!fullText.trim()) {
          fail(requestId, "empty_chapter", "No readable text in chapter: " + url);
          return;
        }
        sendChapter(requestId, chapterTitle, fullText);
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
      var extracted = extractFromDocument(document);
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
  /*  - `blob:` URLs cannot be downloaded directly; for those items the  */
  /*    native side must use yt-dlp against the page URL instead.        */
  /*  - `.m3u8` / `.mpd` manifests must also go through yt-dlp (the     */
  /*    segmented downloader only handles plain media files).            */
  /*  - The list is capped (MAX_MEDIA_ITEMS) and titles truncated so a   */
  /*    single yx.mediaResult message stays small.                       */
  /* ------------------------------------------------------------------ */

  var MAX_MEDIA_ITEMS = 100;
  var MAX_MEDIA_TITLE = 120;
  var MEDIA_EXTENSIONS = /\.(mp4|m4v|webm|mkv|mov|avi|flv|mp3|m4a|flac|wav|ogg|opus|aac)([?#]|$)/i;
  var MANIFEST_EXTENSIONS = /\.(m3u8|mpd)([?#]|$)/i;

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
          add(kind, src, title, duration);
        }
        el.querySelectorAll("source[src]").forEach(function (source) {
          add(kind, source.getAttribute("src") || "", title, duration);
        });
      });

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

      post({
        type: "yx.mediaResult",
        requestId: requestId,
        pageUrl: location.href,
        pageTitle: pageTitle(),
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

  connect();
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
  });
})();
