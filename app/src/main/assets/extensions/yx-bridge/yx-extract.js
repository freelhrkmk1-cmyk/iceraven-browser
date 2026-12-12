/* This Source Code Form is subject to the terms of the Mozilla Public
 * License, v. 2.0. If a copy of the MPL was not distributed with this
 * file, You can obtain one at http://mozilla.org/MPL/2.0/. */

/* YX Bridge — shared chapter-text extraction.
 *
 * Loaded BEFORE the script that uses it, in two places:
 *   - content script:  manifest content_scripts js: ["yx-extract.js",
 *     "yx-bridge-content.js"] — extraction runs in the page, in the
 *     user's logged-in session (scan + single-chapter fetch).
 *   - background page: manifest background scripts: ["yx-extract.js",
 *     "yx-bridge-background.js"] — extraction runs WITHOUT any tab:
 *     the background page fetches chapter URLs itself, so a novel
 *     download keeps running while the user browses normally, the tab
 *     is closed, or the app is in the background (see
 *     YX_BRIDGE_PROTOCOL.md, "Background download").
 *
 * The two callers MUST NOT drift: every rule and selector lives here,
 * once. The content script and the background script only differ in
 * HOW they get a chapter URL's HTML (page fetch vs background fetch)
 * and WHERE they send the text (content port vs background port).
 *
 * Pure functions only: no `window`, no `document`, no `location` —
 * everything the extraction needs comes in as a parameter (the
 * document, the chapter URL's host). In particular `siteRule` takes
 * the host as an argument: a background page's `location` is the
 * extension page, not the novel site.
 *
 * Exposes one global: `YXExtract`.
 */
var YXExtract = (function () {
  "use strict";

  var MAX_FOLLOW_PAGES = 10; // max "next page" hops inside one multi-page chapter.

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
    // WordPress multipage novels: complete list is select.chapter-jump in
    // the content script; h1 repeats the novel title on every page, so use
    // no extracted chapter title and preserve the scan's "Chương N".
    { host: "doctruyen14.biz", content: ".entry-content", title: ".yx-no-chapter-title" },
    // generic Chinese aggregators
    { host: "xswang", list: "#list a", content: "#content", title: "h1" },
  ];

  function siteRule(host) {
    host = host || "";
    for (var i = 0; i < SITE_RULES.length; i++) {
      if (host.indexOf(SITE_RULES[i].host) !== -1) {
        return SITE_RULES[i];
      }
    }
    return null;
  }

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

  function textOf(node) {
    return (node && node.textContent ? node.textContent : "").replace(/\s+/g, " ").trim();
  }

  function absoluteUrl(href, base) {
    try {
      return new URL(href, base).href;
    } catch (e) {
      return null;
    }
  }

  function isHttpUrl(url) {
    return typeof url === "string" && /^https?:\/\//i.test(url);
  }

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
    // If the parsed document cannot provide a TreeWalker (should not happen in a
    // real browser), fall back to the plain text so extraction still returns
    // something instead of throwing.
    var ownerDoc = node.ownerDocument;
    var clone = cleanContentNode(node);
    if (!ownerDoc || typeof ownerDoc.createTreeWalker !== "function" ||
        typeof ownerDoc.createTextNode !== "function") {
      var t = (clone.textContent || "").replace(/[ \t]+/g, " ").trim();
      return t;
    }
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
        var tt = (b.textContent || "").replace(/[ \t]+/g, " ").trim();
        if (tt) {
          parts.push(tt);
        }
      });
    } else {
      var tt2 = (clone.textContent || "").replace(/[ \t]+/g, " ").trim();
      if (tt2) {
        parts.push(tt2);
      }
    }
    return parts.join("\n\n");
  }

  // Extracts the chapter title + text from a parsed chapter document.
  // `host` is the chapter URL's host (drives the per-site rule); the caller
  // derives it from the URL — never from `location`, which in a background
  // page is the extension page, not the novel site.
  // Returns { paywalled, text, title }.
  function extractFromDocument(doc, host) {
    if (looksPaywalled(doc)) {
      return { paywalled: true, text: "", title: "" };
    }
    var rule = siteRule(host);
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

  function nextPageUrl(doc, baseUrl) {
    var links = doc.querySelectorAll("a[href]");
    for (var i = 0; i < links.length; i++) {
      var t = textOf(links[i]);
      if (/^下一页|下一頁|next/i.test(t)) {
        return absoluteUrl(links[i].getAttribute("href") || "", baseUrl);
      }
    }
    return null;
  }

  function hostOf(url) {
    try {
      return new URL(url).hostname || "";
    } catch (e) {
      return "";
    }
  }

  // Fetches one chapter URL in the caller's session and returns its full
  // text, following "next page" links inside the chapter (max 10 hops).
  // `fetchImpl` is the caller's fetch (content script and background page
  // both pass the global fetch with { credentials: "include" } — the
  // extension's host permission lets the request carry the site's cookies
  // and read the response in either context).
  // Resolves { title, text }; rejects { code, message } with the protocol
  // error codes (login_required / http_error / empty_chapter / fetch_failed).
  function fetchChapterText(url, fetchImpl) {
    if (!isHttpUrl(url)) {
      return Promise.reject({ code: "bad_url", message: "Not an http(s) chapter URL: " + url });
    }
    var host = hostOf(url);
    var fullText = "";
    var chapterTitle = "";

    function fetchOne(pageUrl, hops) {
      return fetchImpl(pageUrl, { credentials: "include" })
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
          var extracted = extractFromDocument(doc, host);
          if (extracted.paywalled) {
            throw { code: "login_required", message: "Paywalled / login-required chapter" };
          }
          if (!chapterTitle && extracted.title) {
            chapterTitle = extracted.title;
          }
          if (extracted.text) {
            fullText += (fullText ? "\n\n" : "") + extracted.text;
          }
          var next = nextPageUrl(doc, pageUrl);
          if (next && next !== pageUrl && hops < MAX_FOLLOW_PAGES) {
            return fetchOne(next, hops + 1);
          }
        });
    }

    return fetchOne(url, 0)
      .then(function () {
        if (!fullText.trim()) {
          throw { code: "empty_chapter", message: "No readable text in chapter: " + url };
        }
        return { title: chapterTitle, text: fullText };
      })
      .catch(function (e) {
        if (e && e.code) {
          throw e;
        }
        throw { code: "fetch_failed", message: String(e && e.message || e) };
      });
  }

  return {
    fetchChapterText: fetchChapterText,
    extractFromDocument: extractFromDocument,
    nextPageUrl: nextPageUrl,
    looksPaywalled: looksPaywalled,
    siteRuleFor: siteRule,
    hostOf: hostOf,
    isHttpUrl: isHttpUrl,
  };
})();
