(function () {
  if (window.__spoonGeckoDropInit) return;
  window.__spoonGeckoDropInit = true;

  const PORT_NAME = "spoongeckoDrop";
  const MAX_DROP_BYTES = 50 * 1024 * 1024;
  const pendingDrops = new Map();
  const BACKOFF_MS = [1000, 4000, 12000];
  let port = null;
  let reconnectTimer = null;
  let reconnectAttempt = 0;
  let pageHidden = false;
  let lastFaviconSentKey = "";
  let spaFaviconTimer = null;

  function resolveAbsUrl(raw) {
    if (!raw) return "";
    try {
      const u = new URL(raw, document.baseURI || location.href);
      if (u.protocol === "http:" || u.protocol === "https:" || u.protocol === "data:") {
        return u.href;
      }
    } catch (ignored) {}
    return "";
  }

  function isSvgCandidate(href, typeAttr) {
    if (typeAttr && typeAttr.toLowerCase().indexOf("svg") !== -1) return true;
    const lower = href.toLowerCase();
    if (lower.startsWith("data:image/svg+xml")) return true;
    const q = lower.indexOf("?");
    const h = lower.indexOf("#");
    let end = lower.length;
    if (q !== -1 && q < end) end = q;
    if (h !== -1 && h < end) end = h;
    return lower.slice(0, end).endsWith(".svg");
  }

  function parseMaxIconSize(sizesAttr) {
    if (!sizesAttr) return 0;
    const parts = String(sizesAttr).trim().toLowerCase().split(/\s+/);
    let best = 0;
    for (let i = 0; i < parts.length; i++) {
      const m = parts[i].match(/^(\d+)x(\d+)$/);
      if (m) {
        const w = parseInt(m[1], 10);
        const h = parseInt(m[2], 10);
        const sz = Math.max(w || 0, h || 0);
        if (sz > best) best = sz;
      }
    }
    return best;
  }

  function pickBestFaviconUrl() {
    const links = document.querySelectorAll(
      'link[rel~="icon"], link[rel~="apple-touch-icon"], link[rel~="apple-touch-icon-precomposed"]'
    );
    let bestUrl = "";
    let bestScore = -1;
    for (let i = 0; i < links.length; i++) {
      const link = links[i];
      const rawHref = link.getAttribute("href");
      if (!rawHref) continue;
      const abs = resolveAbsUrl(rawHref.trim());
      if (!abs) continue;
      const typeAttr = link.getAttribute("type") || "";
      if (isSvgCandidate(abs, typeAttr)) continue;

      const rel = (link.getAttribute("rel") || "").toLowerCase();
      let score = rel.indexOf("apple-touch-icon") !== -1 ? 40 : 60;
      const sz = parseMaxIconSize(link.getAttribute("sizes"));
      if (sz >= 32 && sz <= 128) score += 30;
      else if (sz > 128 && sz <= 256) score += 20;
      else if (sz > 0 && sz < 32) score += 10;
      else if (sz > 256) score += 12;

      const lower = abs.toLowerCase();
      if (lower.indexOf(".png") !== -1 || typeAttr.toLowerCase().indexOf("png") !== -1) score += 8;
      else if (lower.indexOf(".webp") !== -1 || typeAttr.toLowerCase().indexOf("webp") !== -1) score += 6;
      else if (lower.indexOf(".ico") !== -1) score += 4;

      if (score > bestScore) {
        bestScore = score;
        bestUrl = abs;
      }
    }
    return bestUrl;
  }

  function sendFavicon(force) {
    if (!port || pageHidden) return;
    const proto = location && location.protocol;
    if (proto !== "http:" && proto !== "https:") return;
    const pageUrl = location.href || "";
    const iconUrl = pickBestFaviconUrl();
    const fallbackUrl = location.origin ? (location.origin + "/favicon.ico") : "";
    const key = pageUrl + "|" + iconUrl;
    if (!force && key === lastFaviconSentKey) return;
    lastFaviconSentKey = key;
    try {
      port.postMessage({
        type: "favicon",
        pageUrl: pageUrl,
        iconUrl: iconUrl,
        fallbackUrl: fallbackUrl
      });
    } catch (ignored) {}
  }

  function scheduleSpaFaviconCheck() {
    if (spaFaviconTimer) clearTimeout(spaFaviconTimer);
    spaFaviconTimer = setTimeout(() => {
      spaFaviconTimer = null;
      sendFavicon(false);
    }, 300);
  }

  function clearReconnectTimer() {
    if (reconnectTimer) {
      clearTimeout(reconnectTimer);
      reconnectTimer = null;
    }
  }

  function scheduleReconnect() {
    if (reconnectTimer || pageHidden || reconnectAttempt >= BACKOFF_MS.length) return;
    const delay = BACKOFF_MS[reconnectAttempt++];
    reconnectTimer = setTimeout(() => {
      reconnectTimer = null;
      if (!pageHidden) connect();
    }, delay);
  }

  function disconnectPort() {
    clearReconnectTimer();
    if (spaFaviconTimer) {
      clearTimeout(spaFaviconTimer);
      spaFaviconTimer = null;
    }
    if (port) {
      try {
        port.disconnect();
      } catch (ignored) {}
      port = null;
    }
    pendingDrops.clear();
  }

  function connect() {
    if (port || pageHidden) return;
    try {
      port = browser.runtime.connectNative(PORT_NAME);
      reconnectAttempt = 0;
      port.onMessage.addListener(handleMessage);
      port.onDisconnect.addListener(() => {
        port = null;
        pendingDrops.clear();
        scheduleReconnect();
      });
      sendFavicon(true);
    } catch (e) {
      port = null;
      scheduleReconnect();
    }
  }

  window.addEventListener("pageshow", () => {
    pageHidden = false;
    reconnectAttempt = 0;
    if (!port) connect();
    else sendFavicon(false);
  });

  window.addEventListener("popstate", scheduleSpaFaviconCheck);

  window.addEventListener("pagehide", () => {
    pageHidden = true;
    clearPendingTextSelectRestore();
    clearPendingStyleRestore();
    disconnectPort();
  });

  function decodeBase64ToBytes(b64) {
    const bin = atob(b64);
    const len = bin.length;
    const out = new Uint8Array(len);
    for (let i = 0; i < len; i++) {
      out[i] = bin.charCodeAt(i);
    }
    return out;
  }

  function pageWindow(win) {
    return (win && win.wrappedJSObject) ? win.wrappedJSObject : win;
  }

  function canClone(win) {
    return typeof cloneInto === "function" && !!win && !!win.wrappedJSObject;
  }

  function unwrapElement(el) {
    return (el && el.wrappedJSObject) ? el.wrappedJSObject : el;
  }

  function dispatchInPage(el, event) {
    const rawEl = unwrapElement(el);
    try {
      return EventTarget.prototype.dispatchEvent.call(rawEl, event);
    } catch (e) {
      try {
        return rawEl.dispatchEvent(event);
      } catch (e2) {
        return el.dispatchEvent(event);
      }
    }
  }

  function createPageObject(pWin) {
    return (pWin && typeof pWin.Object === "function") ? new pWin.Object() : {};
  }

  function buildFilesForWindow(win, metaList, drop, usePageScope) {
    const pWin = usePageScope ? pageWindow(win) : win;
    const useClone = usePageScope && canClone(win);
    const FileCtor = (usePageScope && pWin && typeof pWin.File === "function") ? pWin.File : File;
    const BlobCtor = (usePageScope && pWin && typeof pWin.Blob === "function") ? pWin.Blob : Blob;
    const built = [];

    for (let i = 0; i < metaList.length; i++) {
      const meta = metaList[i] || {};
      const parts = drop ? (drop.get(i) || []) : [];
      const mime = String(meta.mime || "application/octet-stream");
      const fileName = String(meta.name || "file");

      try {
        const pageParts = useClone ? cloneInto(parts, pWin) : parts;
        const opts = useClone ? createPageObject(pWin) : {};
        opts.type = mime;
        opts.lastModified = Date.now();
        let file = null;
        try {
          file = new FileCtor(pageParts, fileName, opts);
        } catch (err) {
          const blobOpts = useClone ? createPageObject(pWin) : {};
          blobOpts.type = mime;
          const blob = new BlobCtor(pageParts, blobOpts);
          const blobArr = useClone ? cloneInto([blob], pWin) : [blob];
          file = new FileCtor(blobArr, fileName, opts);
        }
        if (file) built.push(file);
      } catch (fallbackErr) {
        try {
          const blob = new Blob(parts, { type: mime });
          built.push(new File([blob], fileName, {
            type: mime,
            lastModified: Date.now()
          }));
        } catch (ignored) {}
      }
    }
    return built;
  }

  function collectStackAtPoint(rootNode, x, y, out) {
    if (!rootNode) return;
    let stack = null;
    try {
      if (typeof rootNode.elementsFromPoint === "function") {
        stack = rootNode.elementsFromPoint(x, y);
      } else if (typeof rootNode.elementFromPoint === "function") {
        const single = rootNode.elementFromPoint(x, y);
        if (single) stack = [single];
      }
    } catch (ignored) {}
    if (!stack || stack.length === 0) return;
    for (let i = 0; i < stack.length; i++) {
      const node = stack[i];
      if (!node) continue;
      if (node.shadowRoot) {
        collectStackAtPoint(node.shadowRoot, x, y, out);
      }
      if (out.indexOf(node) === -1) {
        out.push(node);
      }
    }
  }

  function resolveTarget(xRatio, yRatio) {
    let doc = document;
    let win = window;
    const vv = win.visualViewport;
    const vw = (vv && vv.width > 0) ? vv.width : Math.max(1, win.innerWidth);
    const vh = (vv && vv.height > 0) ? vv.height : Math.max(1, win.innerHeight);
    const vOffX = vv ? (vv.offsetLeft || 0) : 0;
    const vOffY = vv ? (vv.offsetTop || 0) : 0;
    let cx = Math.max(0, Math.min(win.innerWidth - 1, Math.round(vOffX + xRatio * vw)));
    let cy = Math.max(0, Math.min(win.innerHeight - 1, Math.round(vOffY + yRatio * vh)));

    let stack = [];
    collectStackAtPoint(doc, cx, cy, stack);
    let el = stack.length > 0 ? stack[0] : null;

    // Drill into same-origin iframes up to 4 levels deep
    for (let depth = 0; depth < 4 && el && el.tagName === "IFRAME"; depth++) {
      try {
        const innerDoc = el.contentDocument;
        const innerWin = el.contentWindow;
        if (!innerDoc || !innerWin) break;
        const rect = el.getBoundingClientRect();
        cx = Math.max(0, Math.min(Math.max(1, rect.width) - 1, Math.round(cx - rect.left)));
        cy = Math.max(0, Math.min(Math.max(1, rect.height) - 1, Math.round(cy - rect.top)));
        doc = innerDoc;
        win = innerWin;
        stack = [];
        collectStackAtPoint(doc, cx, cy, stack);
        el = stack.length > 0 ? stack[0] : null;
      } catch (err) {
        break;
      }
    }

    if (!el) {
      el = doc.body || doc.documentElement;
    }
    if (el && stack.indexOf(el) === -1) {
      stack.unshift(el);
    }
    return { doc, win, el, stack, cx, cy };
  }

  function isEnabledFileInput(el) {
    return !!el && el.tagName === "INPUT"
      && String(el.type || "").toLowerCase() === "file"
      && !el.disabled;
  }

  function collectFileInputsDeep(root, maxNodes) {
    const out = [];
    if (!root || typeof root.querySelectorAll !== "function") return out;
    const limit = maxNodes || 4000;
    let seen = 0;
    const queue = [root];
    while (queue.length > 0 && seen < limit) {
      const cur = queue.shift();
      let direct = null;
      try {
        direct = cur.querySelectorAll('input[type="file"]:not([disabled])');
      } catch (ignored) {}
      if (direct) {
        for (let i = 0; i < direct.length; i++) {
          if (out.indexOf(direct[i]) === -1) out.push(direct[i]);
        }
      }
      let all = null;
      try {
        all = cur.querySelectorAll("*");
      } catch (ignored) {}
      if (all) {
        for (let i = 0; i < all.length && seen < limit; i++) {
          seen++;
          if (all[i].shadowRoot) {
            queue.push(all[i].shadowRoot);
          }
        }
      }
    }
    return out;
  }

  function matchesAcceptToken(token, file) {
    const t = String(token || "").trim().toLowerCase();
    if (!t || t === "*" || t === "*/*") return true;
    const mime = String(file.type || "").toLowerCase();
    const name = String(file.name || "").toLowerCase();
    if (t.startsWith(".")) {
      return name.endsWith(t);
    }
    if (t.endsWith("/*")) {
      const prefix = t.slice(0, -1);
      return mime.startsWith(prefix);
    }
    return mime === t;
  }

  function inputAcceptScore(input, fileObjs) {
    const acceptRaw = input.getAttribute && input.getAttribute("accept");
    if (!acceptRaw || !acceptRaw.trim()) return 1;
    const tokens = acceptRaw.split(",").map(s => s.trim()).filter(Boolean);
    if (tokens.length === 0) return 1;
    let matched = 0;
    for (let i = 0; i < fileObjs.length; i++) {
      const f = fileObjs[i];
      if (tokens.some(tok => matchesAcceptToken(tok, f))) {
        matched++;
      }
    }
    if (matched === fileObjs.length) return 3;
    if (matched > 0) return 2;
    return 0;
  }

  function pickBestInput(candidates, fileObjs, cx, cy) {
    if (!candidates || candidates.length === 0) return null;
    if (candidates.length === 1) {
      const only = candidates[0];
      return inputAcceptScore(only, fileObjs) > 0 ? only : null;
    }
    let best = null;
    let bestRank = -1;
    for (let i = 0; i < candidates.length; i++) {
      const inp = candidates[i];
      const acceptScore = inputAcceptScore(inp, fileObjs);
      if (acceptScore === 0) continue;
      let rank = acceptScore * 1000;
      if (fileObjs.length <= 1 || inp.multiple) rank += 200;
      try {
        const anchor = inp.offsetParent ? inp : (inp.parentElement || inp);
        const r = anchor.getBoundingClientRect();
        if (r && (r.width > 0 || r.height > 0)) {
          const dx = Math.max(r.left - cx, 0, cx - r.right);
          const dy = Math.max(r.top - cy, 0, cy - r.bottom);
          const dist = Math.hypot(dx, dy);
          rank += Math.max(0, 150 - Math.min(150, dist / 8));
        }
      } catch (ignored) {}
      if (rank > bestRank) {
        bestRank = rank;
        best = inp;
      }
    }
    return best;
  }

  function findNearbyFileInput(doc, startEl, stack, cx, cy, fileObjs) {
    if (stack) {
      for (let i = 0; i < stack.length; i++) {
        if (isEnabledFileInput(stack[i])) return stack[i];
      }
    }
    if (isEnabledFileInput(startEl)) return startEl;

    const label = startEl && startEl.closest ? startEl.closest("label") : null;
    if (label) {
      if (isEnabledFileInput(label.control)) return label.control;
      if (label.htmlFor) {
        const byId = doc.getElementById(label.htmlFor);
        if (isEnabledFileInput(byId)) return byId;
      }
      const inLabel = pickBestInput(collectFileInputsDeep(label, 500), fileObjs, cx, cy);
      if (inLabel) return inLabel;
    }

    const inside = pickBestInput(collectFileInputsDeep(startEl, 800), fileObjs, cx, cy);
    if (inside) return inside;

    let cur = startEl ? startEl.parentElement : null;
    for (let i = 0; i < 10 && cur; i++) {
      const inputs = collectFileInputsDeep(cur, 1500);
      const picked = pickBestInput(inputs, fileObjs, cx, cy);
      if (picked) return picked;
      cur = cur.parentElement;
    }

    const form = startEl && startEl.closest ? startEl.closest("form") : null;
    if (form) {
      const inForm = pickBestInput(collectFileInputsDeep(form, 1500), fileObjs, cx, cy);
      if (inForm) return inForm;
    }

    const allInputs = collectFileInputsDeep(doc, 4000);
    return pickBestInput(allInputs, fileObjs, cx, cy);
  }

  function createPageDataTransfer(win, fileObjs, maxCount, usePageScope) {
    const pWin = usePageScope ? pageWindow(win) : win;
    const DtCtor = (usePageScope && pWin && typeof pWin.DataTransfer === "function")
      ? pWin.DataTransfer
      : DataTransfer;
    const dt = new DtCtor();
    const limit = typeof maxCount === "number" ? Math.min(maxCount, fileObjs.length) : fileObjs.length;
    for (let i = 0; i < limit; i++) {
      dt.items.add(fileObjs[i]);
    }
    try {
      dt.effectAllowed = "all";
      dt.dropEffect = "copy";
    } catch (ignored) {}
    return dt;
  }

  function createPageEventInit(win, dt, cx, cy, usePageScope) {
    const pWin = usePageScope ? pageWindow(win) : win;
    const usePageObj = usePageScope && canClone(win);
    const init = usePageObj ? createPageObject(pWin) : {};
    init.bubbles = true;
    init.cancelable = true;
    init.composed = true;
    init.view = usePageObj ? pWin : win;
    init.dataTransfer = dt;
    init.clientX = cx;
    init.clientY = cy;
    init.screenX = cx;
    init.screenY = cy;
    return init;
  }

  function assignFilesToInput(win, input, metaList, drop, pageFiles) {
    const tries = canClone(win) ? [true, false] : [false];
    for (let t = 0; t < tries.length; t++) {
      const usePageScope = tries[t];
      try {
        const files = (usePageScope && pageFiles && pageFiles.length > 0)
          ? pageFiles
          : buildFilesForWindow(win, metaList, drop, usePageScope);
        if (!files || files.length === 0) continue;

        const pWin = usePageScope ? pageWindow(win) : win;
        const count = input.multiple ? files.length : Math.min(1, files.length);
        const dt = createPageDataTransfer(win, files, count, usePageScope);
        const targetInput = usePageScope ? unwrapElement(input) : input;

        let assigned = false;
        try {
          const proto = (usePageScope && pWin && pWin.HTMLInputElement)
            ? pWin.HTMLInputElement.prototype
            : HTMLInputElement.prototype;
          const filesDesc = proto ? Object.getOwnPropertyDescriptor(proto, "files") : null;
          if (filesDesc && typeof filesDesc.set === "function") {
            filesDesc.set.call(targetInput, dt.files);
            assigned = true;
          }
        } catch (ignored) {}

        if (!assigned || !targetInput.files || targetInput.files.length === 0) {
          try {
            targetInput.files = dt.files;
          } catch (ignored) {
            input.files = dt.files;
          }
        }

        const hasFiles = (targetInput.files && targetInput.files.length > 0)
          || (input.files && input.files.length > 0);
        if (!hasFiles) continue;

        const EvCtor = (usePageScope && pWin && typeof pWin.Event === "function") ? pWin.Event : Event;
        const evOpts = (usePageScope && canClone(win)) ? createPageObject(pWin) : {};
        evOpts.bubbles = true;
        evOpts.composed = true;
        if (usePageScope) {
          dispatchInPage(input, new EvCtor("input", evOpts));
          dispatchInPage(input, new EvCtor("change", evOpts));
        } else {
          input.dispatchEvent(new Event("input", { bubbles: true, composed: true }));
          input.dispatchEvent(new Event("change", { bubbles: true, composed: true }));
        }
        return true;
      } catch (ignored) {}
    }
    return false;
  }

  function dispatchDropSequence(win, targetEl, metaList, drop, cx, cy, pageFiles) {
    const tries = canClone(win) ? [true, false] : [false];
    for (let t = 0; t < tries.length; t++) {
      const usePageScope = tries[t];
      try {
        const files = (usePageScope && pageFiles && pageFiles.length > 0)
          ? pageFiles
          : buildFilesForWindow(win, metaList, drop, usePageScope);
        if (!files || files.length === 0) continue;

        const pWin = usePageScope ? pageWindow(win) : win;
        const DragEvCtor = (usePageScope && pWin && typeof pWin.DragEvent === "function")
          ? pWin.DragEvent
          : DragEvent;
        const dt = createPageDataTransfer(win, files, undefined, usePageScope);
        const eventInit = createPageEventInit(win, dt, cx, cy, usePageScope);

        const send = (ev) => usePageScope ? dispatchInPage(targetEl, ev) : targetEl.dispatchEvent(ev);
        try {
          send(new DragEvCtor("dragenter", eventInit));
        } catch (ignored) {}
        try {
          send(new DragEvCtor("dragover", eventInit));
        } catch (ignored) {}

        const dropEvent = new DragEvCtor("drop", eventInit);
        send(dropEvent);
        return { dispatched: true, handled: !!dropEvent.defaultPrevented };
      } catch (ignored) {}
    }
    return { dispatched: false, handled: false };
  }

  function performDrop(target, metaList, drop) {
    const { doc, win, el, stack, cx, cy } = target;
    if (!el) return false;

    const usePageScope = canClone(win);
    const pageFiles = usePageScope ? buildFilesForWindow(win, metaList, drop, true) : [];
    const fallbackFiles = (pageFiles.length === 0)
      ? buildFilesForWindow(win, metaList, drop, false)
      : null;
    const checkFiles = pageFiles.length > 0 ? pageFiles : fallbackFiles;
    if (!checkFiles || checkFiles.length === 0) return false;
    const reuseFiles = pageFiles.length > 0 ? pageFiles : fallbackFiles;

    let directInput = isEnabledFileInput(el) ? el : null;
    if (!directInput && stack) {
      for (let i = 0; i < stack.length; i++) {
        if (isEnabledFileInput(stack[i])) {
          directInput = stack[i];
          break;
        }
      }
    }

    let dropHandled = false;
    const candidates = (stack && stack.length > 0) ? stack : [el];
    for (let i = 0; i < candidates.length && i < 6; i++) {
      const candidate = candidates[i];
      if (!candidate) continue;
      // Avoid duplicate bubbling through ancestors already reached from candidates[0]
      if (i > 0 && candidate.contains && candidate.contains(candidates[0])) continue;
      const res = dispatchDropSequence(win, candidate, metaList, drop, cx, cy, reuseFiles);
      if (res.handled) {
        dropHandled = true;
        break;
      }
    }

    let inputAssigned = false;
    if (directInput) {
      inputAssigned = assignFilesToInput(win, directInput, metaList, drop, reuseFiles);
    } else if (!dropHandled) {
      const nearby = findNearbyFileInput(doc, el, stack, cx, cy, checkFiles);
      if (nearby) {
        inputAssigned = assignFilesToInput(win, nearby, metaList, drop, reuseFiles);
      }
    }

    return dropHandled || inputAssigned;
  }

  let lastCtxTarget = null;
  let lastCtxDoc = null;
  let lastCtxClientX = null;
  let lastCtxClientY = null;
  let lastCtxTime = 0;
  let pendingTextSelectRestore = null;
  let pendingStyleRestore = null;
  const hookedIframeDocs = new WeakSet();

  function recordContextMenu(e) {
    if (!e) return;
    lastCtxTarget = e.composedTarget || e.target || null;
    lastCtxDoc = (lastCtxTarget && lastCtxTarget.ownerDocument) || document;
    lastCtxClientX = typeof e.clientX === "number" ? e.clientX : null;
    lastCtxClientY = typeof e.clientY === "number" ? e.clientY : null;
    lastCtxTime = Date.now();
  }

  function hookIframeContextMenus() {
    let frames = null;
    try {
      frames = document.querySelectorAll("iframe");
    } catch (ignored) {}
    if (!frames) return;
    for (let i = 0; i < frames.length; i++) {
      try {
        const innerDoc = frames[i].contentDocument;
        if (innerDoc && !hookedIframeDocs.has(innerDoc)) {
          hookedIframeDocs.add(innerDoc);
          innerDoc.addEventListener("contextmenu", recordContextMenu, { capture: true, passive: true });
        }
      } catch (ignored) {}
    }
  }

  document.addEventListener("contextmenu", recordContextMenu, { capture: true, passive: true });
  window.addEventListener("pageshow", hookIframeContextMenus, true);
  window.addEventListener("load", hookIframeContextMenus, true);

  function clearPendingTextSelectRestore() {
    if (pendingTextSelectRestore) {
      const fn = pendingTextSelectRestore;
      pendingTextSelectRestore = null;
      try { fn(); } catch (ignored) {}
    }
  }

  function clearPendingStyleRestore() {
    if (pendingStyleRestore) {
      const fn = pendingStyleRestore;
      pendingStyleRestore = null;
      try { fn(); } catch (ignored) {}
    }
  }

  function clamp01(v) {
    if (typeof v !== "number" || !isFinite(v)) return 0.5;
    return Math.max(0, Math.min(1, v));
  }

  function toTopViewportCoords(doc, cx, cy) {
    let x = cx;
    let y = cy;
    let curWin = doc && doc.defaultView ? doc.defaultView : window;
    for (let depth = 0; depth < 6 && curWin && curWin !== window; depth++) {
      try {
        const frame = curWin.frameElement;
        if (!frame) break;
        const rect = frame.getBoundingClientRect();
        x += rect.left;
        y += rect.top;
        curWin = frame.ownerDocument && frame.ownerDocument.defaultView
          ? frame.ownerDocument.defaultView
          : null;
      } catch (ignored) {
        break;
      }
    }
    const vv = window.visualViewport;
    const vw = (vv && vv.width > 0) ? vv.width : Math.max(1, window.innerWidth);
    const vh = (vv && vv.height > 0) ? vv.height : Math.max(1, window.innerHeight);
    const vOffX = vv ? (vv.offsetLeft || 0) : 0;
    const vOffY = vv ? (vv.offsetTop || 0) : 0;
    return {
      xRatio: clamp01((x - vOffX) / vw),
      yRatio: clamp01((y - vOffY) / vh)
    };
  }

  function resolveContextTarget(xRatio, yRatio) {
    const freshCtx = lastCtxTarget && (Date.now() - lastCtxTime) < 15000;
    if (freshCtx && lastCtxDoc && lastCtxDoc.defaultView && lastCtxClientX !== null && lastCtxClientY !== null) {
      try {
        const win = lastCtxDoc.defaultView;
        const stack = [];
        collectStackAtPoint(lastCtxDoc, lastCtxClientX, lastCtxClientY, stack);
        const el = lastCtxTarget.isConnected ? lastCtxTarget : (stack[0] || lastCtxDoc.body || lastCtxDoc.documentElement);
        if (el && stack.indexOf(el) === -1) stack.unshift(el);
        return {
          doc: lastCtxDoc,
          win: win,
          el: el,
          stack: stack,
          cx: lastCtxClientX,
          cy: lastCtxClientY,
          hasExactPoint: true
        };
      } catch (ignored) {}
    }

    let target = resolveTarget(xRatio, yRatio);
    const dpr = window.devicePixelRatio || 1;
    if (dpr > 1.05 && xRatio * dpr <= 1.0 && yRatio * dpr <= 1.0) {
      const hasLinkOrText = target && target.el && (
        (target.el.closest && target.el.closest("a[href]"))
        || (target.el.textContent && target.el.textContent.trim().length > 0)
      );
      if (!hasLinkOrText) {
        const scaled = resolveTarget(xRatio * dpr, yRatio * dpr);
        if (scaled && scaled.el && ((scaled.el.closest && scaled.el.closest("a[href]"))
            || (scaled.el.textContent && scaled.el.textContent.trim().length > 0))) {
          target = scaled;
        }
      }
    }
    target.hasExactPoint = false;
    return target;
  }

  const WORD_CHAR_RE = /[0-9A-Za-z\u00C0-\u024F\u0400-\u04FF\u0600-\u06FF\u0900-\u097F\u4E00-\u9FFF'_-]/;

  function findWordBounds(text, offset) {
    const len = text ? text.length : 0;
    if (len === 0) return null;
    const clamped = Math.max(0, Math.min(len, offset));

    if (typeof Intl !== "undefined" && typeof Intl.Segmenter === "function") {
      try {
        const seg = new Intl.Segmenter(undefined, { granularity: "word" });
        let best = null;
        let bestDist = Infinity;
        for (const item of seg.segment(text)) {
          if (!item.isWordLike) continue;
          const start = item.index;
          const end = start + item.segment.length;
          if (clamped >= start && clamped <= end) {
            return { start: start, end: end };
          }
          const dist = clamped < start ? (start - clamped) : (clamped - end);
          if (dist < bestDist) {
            bestDist = dist;
            best = { start: start, end: end };
          }
        }
        if (best) return best;
      } catch (ignored) {}
    }

    let idx = clamped;
    if (idx >= len || !WORD_CHAR_RE.test(text.charAt(idx))) {
      if (idx > 0 && WORD_CHAR_RE.test(text.charAt(idx - 1))) {
        idx = idx - 1;
      } else {
        let found = -1;
        for (let d = 1; d < len; d++) {
          if (idx + d < len && WORD_CHAR_RE.test(text.charAt(idx + d))) {
            found = idx + d;
            break;
          }
          if (idx - d >= 0 && WORD_CHAR_RE.test(text.charAt(idx - d))) {
            found = idx - d;
            break;
          }
        }
        idx = found;
      }
    }

    if (idx >= 0) {
      let start = idx;
      let end = idx + 1;
      while (start > 0 && WORD_CHAR_RE.test(text.charAt(start - 1))) start--;
      while (end < len && WORD_CHAR_RE.test(text.charAt(end))) end++;
      if (end > start) return { start: start, end: end };
    }

    let s = 0;
    let e = len;
    while (s < e && /\s/.test(text.charAt(s))) s++;
    while (e > s && /\s/.test(text.charAt(e - 1))) e--;
    return e > s ? { start: s, end: e } : null;
  }

  function findBestTextPoint(doc, rootEl, cx, cy) {
    try {
      if (typeof doc.caretPositionFromPoint === "function") {
        const pos = doc.caretPositionFromPoint(cx, cy);
        if (pos && pos.offsetNode && pos.offsetNode.nodeType === 3
            && pos.offsetNode.nodeValue && pos.offsetNode.nodeValue.trim().length > 0) {
          return { node: pos.offsetNode, offset: pos.offset || 0 };
        }
      }
    } catch (ignored) {}

    try {
      if (typeof doc.caretRangeFromPoint === "function") {
        const r = doc.caretRangeFromPoint(cx, cy);
        if (r && r.startContainer && r.startContainer.nodeType === 3
            && r.startContainer.nodeValue && r.startContainer.nodeValue.trim().length > 0) {
          return { node: r.startContainer, offset: r.startOffset || 0 };
        }
      }
    } catch (ignored) {}

    const anchor = (rootEl && rootEl.closest && rootEl.closest("a")) || rootEl;
    if (!anchor) return null;

    let bestNode = null;
    let bestDist = Infinity;
    try {
      const walker = doc.createTreeWalker(anchor, NodeFilter.SHOW_TEXT);
      let node;
      while ((node = walker.nextNode())) {
        if (!node.nodeValue || !node.nodeValue.trim()) continue;
        const r = doc.createRange();
        r.selectNodeContents(node);
        const rects = r.getClientRects();
        if (!rects || rects.length === 0) continue;
        for (let i = 0; i < rects.length; i++) {
          const rect = rects[i];
          if (rect.width <= 0 && rect.height <= 0) continue;
          const dx = Math.max(rect.left - cx, 0, cx - rect.right);
          const dy = Math.max(rect.top - cy, 0, cy - rect.bottom);
          const d2 = dx * dx + dy * dy;
          if (d2 < bestDist) {
            bestDist = d2;
            bestNode = node;
          }
        }
      }
    } catch (ignored) {}

    if (bestNode) {
      return { node: bestNode, offset: 0 };
    }
    return null;
  }

  function trySelectWordAt(doc, win, rootEl, cx, cy) {
    if (!doc || !win || typeof win.getSelection !== "function") return false;
    const hit = findBestTextPoint(doc, rootEl, cx, cy);
    if (!hit || !hit.node || !hit.node.nodeValue) return false;

    const bounds = findWordBounds(hit.node.nodeValue, hit.offset);
    if (!bounds || bounds.end <= bounds.start) return false;

    try {
      const range = doc.createRange();
      range.setStart(hit.node, bounds.start);
      range.setEnd(hit.node, bounds.end);
      const sel = win.getSelection();
      if (!sel) return false;
      sel.removeAllRanges();
      sel.addRange(range);
      return !sel.isCollapsed && String(sel.toString() || "").trim().length > 0;
    } catch (ignored) {
      return false;
    }
  }

  function armTextSelectAt(xRatio, yRatio, doJsSelect) {
    clearPendingTextSelectRestore();
    clearPendingStyleRestore();
    hookIframeContextMenus();

    const target = resolveContextTarget(xRatio, yRatio);
    const docs = [document];
    if (target.doc && target.doc !== document) {
      docs.push(target.doc);
    }
    const topCoords = toTopViewportCoords(target.doc || document, target.cx, target.cy);

    const savedHrefs = [];
    const savedHrefSet = [];
    function collectHrefFrom(node) {
      let cur = node;
      while (cur) {
        if (cur.nodeType === 1 && typeof cur.hasAttribute === "function" && cur.hasAttribute("href")) {
          if (savedHrefSet.indexOf(cur) === -1) {
            savedHrefSet.push(cur);
            savedHrefs.push({ el: cur, href: cur.getAttribute("href") });
          }
        }
        if (cur.parentElement) {
          cur = cur.parentElement;
        } else if (cur.parentNode && cur.parentNode.host) {
          cur = cur.parentNode.host;
        } else {
          cur = null;
        }
      }
    }

    if (target.stack) {
      for (let i = 0; i < target.stack.length; i++) collectHrefFrom(target.stack[i]);
    }
    collectHrefFrom(target.el);
    if (lastCtxTarget && (Date.now() - lastCtxTime) < 15000) {
      collectHrefFrom(lastCtxTarget);
    }

    const savedSelectStyles = [];
    const savedStyleSet = [];
    function allowSelectOn(node) {
      let cur = node;
      let steps = 0;
      while (cur && steps < 12) {
        if (cur.nodeType === 1 && cur.style && savedStyleSet.indexOf(cur) === -1) {
          let blocked = false;
          try {
            const win = (cur.ownerDocument && cur.ownerDocument.defaultView) || target.win || window;
            const cs = win.getComputedStyle(cur);
            if (cs && (cs.userSelect === "none" || cs.webkitUserSelect === "none")) {
              blocked = true;
            }
          } catch (ignored) {}
          if (blocked) {
            savedStyleSet.push(cur);
            savedSelectStyles.push({
              el: cur,
              usVal: cur.style.getPropertyValue("user-select"),
              usPri: cur.style.getPropertyPriority("user-select"),
              wusVal: cur.style.getPropertyValue("-webkit-user-select"),
              wusPri: cur.style.getPropertyPriority("-webkit-user-select")
            });
            try {
              cur.style.setProperty("user-select", "text", "important");
              cur.style.setProperty("-webkit-user-select", "text", "important");
            } catch (ignored) {}
          }
        }
        cur = cur.parentElement || (cur.parentNode && cur.parentNode.host) || null;
        steps++;
      }
    }
    allowSelectOn(target.el);
    if (lastCtxTarget && (Date.now() - lastCtxTime) < 15000) {
      allowSelectOn(lastCtxTarget);
    }

    if (savedSelectStyles.length > 0) {
      let styleRestored = false;
      let styleTimer = null;
      const armedAt = Date.now();
      const targetDoc = target.doc || document;
      const targetWin = target.win || window;
      const restoreStyles = () => {
        if (styleRestored) return;
        styleRestored = true;
        if (styleTimer) {
          clearTimeout(styleTimer);
          styleTimer = null;
        }
        try {
          targetDoc.removeEventListener("selectionchange", onSelectionChanged, true);
        } catch (ignored) {}
        for (let i = 0; i < savedSelectStyles.length; i++) {
          const st = savedSelectStyles[i];
          try {
            if (st.usVal) st.el.style.setProperty("user-select", st.usVal, st.usPri);
            else st.el.style.removeProperty("user-select");
            if (st.wusVal) st.el.style.setProperty("-webkit-user-select", st.wusVal, st.wusPri);
            else st.el.style.removeProperty("-webkit-user-select");
          } catch (ignored) {}
        }
        if (pendingStyleRestore === restoreStyles) {
          pendingStyleRestore = null;
        }
      };
      const onSelectionChanged = () => {
        if (Date.now() - armedAt < 1200) return;
        try {
          const sel = targetWin.getSelection ? targetWin.getSelection() : null;
          if (!sel || sel.isCollapsed) {
            restoreStyles();
          }
        } catch (ignored) {}
      };
      try {
        targetDoc.addEventListener("selectionchange", onSelectionChanged, true);
      } catch (ignored) {}
      pendingStyleRestore = restoreStyles;
      styleTimer = setTimeout(restoreStyles, 60000);
    }

    for (let i = 0; i < savedHrefs.length; i++) {
      try {
        savedHrefs[i].el.removeAttribute("href");
      } catch (ignored) {}
    }

    const blockClick = (e) => {
      try {
        e.preventDefault();
        e.stopImmediatePropagation();
      } catch (ignored) {}
    };
    for (let i = 0; i < docs.length; i++) {
      try {
        docs[i].addEventListener("click", blockClick, true);
        docs[i].addEventListener("auxclick", blockClick, true);
      } catch (ignored) {}
    }

    let restored = false;
    let timer = null;
    const restore = () => {
      if (restored) return;
      restored = true;
      if (timer) {
        clearTimeout(timer);
        timer = null;
      }
      for (let i = 0; i < docs.length; i++) {
        try {
          docs[i].removeEventListener("click", blockClick, true);
          docs[i].removeEventListener("auxclick", blockClick, true);
        } catch (ignored) {}
      }
      for (let i = 0; i < savedHrefs.length; i++) {
        const entry = savedHrefs[i];
        try {
          if (entry.href !== null && entry.el && !entry.el.hasAttribute("href")) {
            entry.el.setAttribute("href", entry.href);
          }
        } catch (ignored) {}
      }
      if (pendingTextSelectRestore === restore) {
        pendingTextSelectRestore = null;
      }
    };
    pendingTextSelectRestore = restore;
    timer = setTimeout(restore, 2200);

    let selected = false;
    if (doJsSelect) {
      const selectRoot = (lastCtxTarget && (Date.now() - lastCtxTime) < 15000 && lastCtxTarget.isConnected)
        ? lastCtxTarget
        : target.el;
      selected = trySelectWordAt(target.doc || document, target.win || window, selectRoot, target.cx, target.cy);
    }

    return {
      armed: true,
      selected: selected,
      hasExactPoint: !!target.hasExactPoint,
      exactXRatio: topCoords.xRatio,
      exactYRatio: topCoords.yRatio
    };
  }

  function clearAllSelections() {
    try {
      const s = window.getSelection();
      if (s) s.removeAllRanges();
    } catch (ignored) {}
    if (lastCtxDoc && lastCtxDoc.defaultView && lastCtxDoc.defaultView !== window) {
      try {
        const s2 = lastCtxDoc.defaultView.getSelection();
        if (s2) s2.removeAllRanges();
      } catch (ignored) {}
    }
  }

  function handleMessage(msg) {
    if (!msg || !msg.type) return;

    if (msg.type === "prepareTextSelect") {
      const xRatio = typeof msg.xRatio === "number" ? msg.xRatio : 0.5;
      const yRatio = typeof msg.yRatio === "number" ? msg.yRatio : 0.5;
      const doJsSelect = msg.selectWord !== false;
      let res = {
        armed: false,
        selected: false,
        hasExactPoint: false,
        exactXRatio: xRatio,
        exactYRatio: yRatio
      };
      try {
        res = armTextSelectAt(xRatio, yRatio, doJsSelect);
      } catch (ignored) {}
      if (port) {
        try {
          port.postMessage({
            type: "textSelectArmed",
            reqId: msg.reqId || "",
            armed: !!res.armed,
            selected: !!res.selected,
            hasExactPoint: !!res.hasExactPoint,
            exactXRatio: res.exactXRatio,
            exactYRatio: res.exactYRatio
          });
        } catch (ignored) {}
      }
      return;
    }

    if (msg.type === "clearTextSelection") {
      clearAllSelections();
      return;
    }

    if (msg.type === "abort") {
      if (msg.dropId) pendingDrops.delete(msg.dropId);
      return;
    }

    if (msg.type === "chunk") {
      let drop = pendingDrops.get(msg.dropId);
      if (!drop) {
        drop = { files: new Map(), totalBytes: 0 };
        pendingDrops.set(msg.dropId, drop);
      }
      if (msg.data) {
        const bytes = decodeBase64ToBytes(msg.data);
        drop.totalBytes += bytes.byteLength;
        if (drop.totalBytes > MAX_DROP_BYTES) {
          pendingDrops.delete(msg.dropId);
          return;
        }
        let parts = drop.files.get(msg.fileIndex);
        if (!parts) {
          parts = [];
          drop.files.set(msg.fileIndex, parts);
        }
        parts.push(bytes);
      }
      return;
    }

    if (msg.type === "commit") {
      const drop = pendingDrops.get(msg.dropId);
      pendingDrops.delete(msg.dropId);

      const metaList = Array.isArray(msg.files) ? msg.files : [];
      const xRatio = typeof msg.xRatio === "number" ? msg.xRatio : 0.5;
      const yRatio = typeof msg.yRatio === "number" ? msg.yRatio : 0.5;
      const target = resolveTarget(xRatio, yRatio);

      let handled = false;
      try {
        handled = metaList.length > 0 && performDrop(target, metaList, drop ? drop.files : null);
      } catch (err) {
        handled = false;
      } finally {
        if (drop && drop.files) drop.files.clear();
      }

      if (port) {
        try {
          port.postMessage({
            type: "dropResult",
            dropId: msg.dropId,
            handled: handled,
            fileCount: metaList.length
          });
        } catch (ignored) {}
      }
    }
  }

  connect();
})();
