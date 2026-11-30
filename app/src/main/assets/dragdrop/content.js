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

  function buildFilesForWindow(win, metaList, drop) {
    const pWin = pageWindow(win);
    const useClone = canClone(win);
    const FileCtor = (pWin && typeof pWin.File === "function") ? pWin.File : File;
    const BlobCtor = (pWin && typeof pWin.Blob === "function") ? pWin.Blob : Blob;
    const built = [];

    for (let i = 0; i < metaList.length; i++) {
      const meta = metaList[i] || {};
      const parts = drop ? (drop.get(i) || []) : [];
      const mime = String(meta.mime || "application/octet-stream");
      const fileName = String(meta.name || "file");

      try {
        const pageParts = useClone ? cloneInto(parts, pWin) : parts;
        const optsPlain = { type: mime, lastModified: Date.now() };
        const opts = useClone ? cloneInto(optsPlain, pWin) : optsPlain;
        let file = null;
        try {
          file = new FileCtor(pageParts, fileName, opts);
        } catch (err) {
          const blobOptsPlain = { type: mime };
          const blobOpts = useClone ? cloneInto(blobOptsPlain, pWin) : blobOptsPlain;
          const blob = new BlobCtor(pageParts, blobOpts);
          const blobArr = useClone ? cloneInto([blob], pWin) : [blob];
          file = new FileCtor(blobArr, fileName, opts);
        }
        if (file) built.push(file);
      } catch (fallbackErr) {
        const blob = new Blob(parts, { type: mime });
        built.push(new File([blob], fileName, {
          type: mime,
          lastModified: Date.now()
        }));
      }
    }
    return built;
  }

  function resolveTarget(xRatio, yRatio) {
    let doc = document;
    let win = window;
    let cx = Math.max(0, Math.min(win.innerWidth - 1, Math.round(xRatio * win.innerWidth)));
    let cy = Math.max(0, Math.min(win.innerHeight - 1, Math.round(yRatio * win.innerHeight)));
    let el = doc.elementFromPoint(cx, cy);

    // Drill into same-origin iframes up to 4 levels deep
    for (let depth = 0; depth < 4 && el && el.tagName === "IFRAME"; depth++) {
      try {
        const innerDoc = el.contentDocument;
        const innerWin = el.contentWindow;
        if (!innerDoc || !innerWin) break;
        const rect = el.getBoundingClientRect();
        cx = Math.max(0, Math.min(rect.width - 1, Math.round(cx - rect.left)));
        cy = Math.max(0, Math.min(rect.height - 1, Math.round(cy - rect.top)));
        doc = innerDoc;
        win = innerWin;
        el = doc.elementFromPoint(cx, cy);
      } catch (err) {
        break;
      }
    }

    if (!el) {
      el = doc.body || doc.documentElement;
    }
    return { doc, win, el, cx, cy };
  }

  function findNearbyFileInput(doc, startEl) {
    if (!startEl) return null;
    if (startEl.tagName === "INPUT" && startEl.type === "file" && !startEl.disabled) {
      return startEl;
    }
    const label = startEl.closest ? startEl.closest("label") : null;
    if (label) {
      if (label.control && label.control.tagName === "INPUT"
          && label.control.type === "file" && !label.control.disabled) {
        return label.control;
      }
      if (label.htmlFor) {
        const byId = doc.getElementById(label.htmlFor);
        if (byId && byId.tagName === "INPUT" && byId.type === "file" && !byId.disabled) {
          return byId;
        }
      }
      const inLabel = label.querySelector('input[type="file"]:not([disabled])');
      if (inLabel) return inLabel;
    }
    if (startEl.querySelector) {
      const inside = startEl.querySelector('input[type="file"]:not([disabled])');
      if (inside) return inside;
    }
    let cur = startEl.parentElement;
    for (let i = 0; i < 4 && cur; i++) {
      const inputs = cur.querySelectorAll('input[type="file"]:not([disabled])');
      if (inputs.length === 1) return inputs[0];
      cur = cur.parentElement;
    }
    const allInputs = doc.querySelectorAll('input[type="file"]:not([disabled])');
    if (allInputs.length === 1) return allInputs[0];
    return null;
  }

  function createPageDataTransfer(win, fileObjs, maxCount) {
    const pWin = pageWindow(win);
    const DtCtor = (pWin && typeof pWin.DataTransfer === "function") ? pWin.DataTransfer : DataTransfer;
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

  function createPageEventInit(win, dt, cx, cy) {
    const pWin = pageWindow(win);
    const raw = {
      bubbles: true,
      cancelable: true,
      composed: true,
      view: pWin,
      dataTransfer: dt,
      clientX: cx,
      clientY: cy,
      screenX: cx,
      screenY: cy
    };
    return canClone(win) ? cloneInto(raw, pWin, { cloneFunctions: false }) : raw;
  }

  function assignFilesToInput(win, input, files) {
    try {
      const pWin = pageWindow(win);
      const useClone = canClone(win);
      const count = input.multiple ? files.length : Math.min(1, files.length);
      const dt = createPageDataTransfer(win, files, count);
      const rawInput = unwrapElement(input);
      const filesDesc = Object.getOwnPropertyDescriptor(HTMLInputElement.prototype, "files");
      if (filesDesc && typeof filesDesc.set === "function") {
        filesDesc.set.call(rawInput, dt.files);
      } else {
        rawInput.files = dt.files;
      }

      const EvCtor = (pWin && typeof pWin.Event === "function") ? pWin.Event : Event;
      const evOpts = useClone ? cloneInto({ bubbles: true }, pWin) : { bubbles: true };
      dispatchInPage(input, new EvCtor("input", evOpts));
      dispatchInPage(input, new EvCtor("change", evOpts));
      return !!(rawInput.files && rawInput.files.length > 0);
    } catch (e) {
      return false;
    }
  }

  function performDrop(target, fileObjs) {
    const { doc, win, el, cx, cy } = target;
    if (!el) return false;

    const pWin = pageWindow(win);
    const DragEvCtor = (pWin && pWin.DragEvent) ? pWin.DragEvent : DragEvent;
    const dt = createPageDataTransfer(win, fileObjs);
    const eventInit = createPageEventInit(win, dt, cx, cy);

    const directInput = (el.tagName === "INPUT" && el.type === "file" && !el.disabled) ? el : null;

    try {
      dispatchInPage(el, new DragEvCtor("dragenter", eventInit));
    } catch (ignored) {}
    try {
      dispatchInPage(el, new DragEvCtor("dragover", eventInit));
    } catch (ignored) {}

    let dropHandled = false;
    try {
      const dropEvent = new DragEvCtor("drop", eventInit);
      dispatchInPage(el, dropEvent);
      dropHandled = !!dropEvent.defaultPrevented;
    } catch (ignored) {}

    let inputAssigned = false;
    if (directInput) {
      inputAssigned = assignFilesToInput(win, directInput, fileObjs);
    } else if (!dropHandled) {
      const nearby = findNearbyFileInput(doc, el);
      if (nearby) {
        inputAssigned = assignFilesToInput(win, nearby, fileObjs);
      }
    }

    return dropHandled || inputAssigned;
  }

  function handleMessage(msg) {
    if (!msg || !msg.type) return;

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
      const builtFiles = buildFilesForWindow(target.win, metaList, drop ? drop.files : null);

      let handled = false;
      try {
        handled = builtFiles.length > 0 && performDrop(target, builtFiles);
      } catch (err) {
        handled = false;
      }

      if (port) {
        try {
          port.postMessage({
            type: "dropResult",
            dropId: msg.dropId,
            handled: handled,
            fileCount: builtFiles.length
          });
        } catch (ignored) {}
      }
    }
  }

  connect();
})();
