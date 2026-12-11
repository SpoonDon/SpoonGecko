(function () {
  if (typeof window === "undefined" || window.__spoonGeckoBgMediaInit) return;
  window.__spoonGeckoBgMediaInit = true;

  const pageWin = window.wrappedJSObject ? window.wrappedJSObject : window;
  const isXray = pageWin !== window && typeof exportFunction === "function";

  const MEDIA_HOST_SUFFIXES = [
    "youtube.com",
    "youtu.be",
    "youtube-nocookie.com",
    "vimeo.com",
    "dailymotion.com",
    "twitch.tv",
    "soundcloud.com",
    "mixcloud.com",
    "bandcamp.com",
    "bilibili.com",
    "kick.com",
    "rumble.com",
    "odysee.com",
    "spotify.com",
    "deezer.com",
    "tidal.com",
    "music.apple.com",
    "podcasts.apple.com",
    "nicovideo.jp"
  ];

  const ENDED_GRACE_MS = 90000;
  const PLAY_INTENT_GRACE_MS = 15000;

  let lastMediaPlayAt = 0;
  let lastMediaEndedAt = 0;
  let manualForegroundPause = false;
  const trackedMedia = new Set();

  function getHostname() {
    try {
      return (location.hostname || "").toLowerCase();
    } catch (e) {
      return "";
    }
  }

  function isKnownMediaHost() {
    const host = getHostname();
    if (!host) return false;
    for (let i = 0; i < MEDIA_HOST_SUFFIXES.length; i++) {
      const suffix = MEDIA_HOST_SUFFIXES[i];
      if (host === suffix || host.endsWith("." + suffix)) {
        return true;
      }
    }
    return false;
  }

  const knownMediaHost = isKnownMediaHost();
  const isYouTubeHost = (() => {
    const host = getHostname();
    return host === "youtube.com" || host.endsWith(".youtube.com") || host === "youtu.be";
  })();

  function toPageFn(fn) {
    return isXray ? exportFunction(fn, pageWin) : fn;
  }

  function toPageObj() {
    return isXray ? new pageWin.Object() : {};
  }

  // Read native getters from the content script's Xray Document.prototype (or saved pre-patch
  // descriptors if non-Xray) so calling nativeHidden() never recurses into our page getter.
  const xrayDocProto = typeof Document !== "undefined" ? Document.prototype : null;
  const pageDocProto = pageWin.Document && pageWin.Document.prototype;
  const nativeHiddenDesc = xrayDocProto
    ? Object.getOwnPropertyDescriptor(xrayDocProto, "hidden")
    : (pageDocProto ? Object.getOwnPropertyDescriptor(pageDocProto, "hidden") : null);
  const nativeVisDesc = xrayDocProto
    ? Object.getOwnPropertyDescriptor(xrayDocProto, "visibilityState")
    : (pageDocProto ? Object.getOwnPropertyDescriptor(pageDocProto, "visibilityState") : null);

  const origHiddenGet = nativeHiddenDesc && typeof nativeHiddenDesc.get === "function"
    ? nativeHiddenDesc.get
    : null;
  const origVisGet = nativeVisDesc && typeof nativeVisDesc.get === "function"
    ? nativeVisDesc.get
    : null;

  function nativeHidden() {
    try {
      if (isXray) return !!document.hidden;
      return origHiddenGet ? !!origHiddenGet.call(document) : false;
    } catch (e) {
      return false;
    }
  }

  function nativeVisibilityState() {
    try {
      if (isXray) return document.visibilityState || "visible";
      return origVisGet ? origVisGet.call(document) : "visible";
    } catch (e) {
      return "visible";
    }
  }

  function trackElement(el) {
    if (!el || trackedMedia.has(el)) return;
    if (trackedMedia.size >= 24) {
      const first = trackedMedia.values().next().value;
      if (first) trackedMedia.delete(first);
    }
    trackedMedia.add(el);
  }

  function isElementPlaying(el) {
    try {
      return !!(el && el.paused === false && el.ended === false);
    } catch (e) {
      return false;
    }
  }

  function hasActiveMedia() {
    if (knownMediaHost) return true;
    const now = Date.now();
    for (const el of trackedMedia) {
      if (isElementPlaying(el)) return true;
    }
    try {
      const mediaEls = document.querySelectorAll("video, audio");
      for (let i = 0; i < mediaEls.length; i++) {
        const el = mediaEls[i];
        if (isElementPlaying(el)) return true;
        if (el.autoplay) return true;
      }
    } catch (ignored) {}
    if (!manualForegroundPause && lastMediaPlayAt > 0 && (now - lastMediaPlayAt) <= PLAY_INTENT_GRACE_MS) {
      return true;
    }
    if (!manualForegroundPause && lastMediaEndedAt > 0 && (now - lastMediaEndedAt) <= ENDED_GRACE_MS) {
      return true;
    }
    return false;
  }

  function shouldKeepVisible() {
    if (!nativeHidden()) return false;
    return hasActiveMedia();
  }

  function defineDocGetter(prop, getter) {
    const defProp = (pageWin.Object && pageWin.Object.defineProperty)
      ? pageWin.Object.defineProperty
      : Object.defineProperty;
    const targets = [];
    if (pageWin.document) targets.push(pageWin.document);
    if (pageDocProto) targets.push(pageDocProto);
    for (let i = 0; i < targets.length; i++) {
      try {
        const desc = toPageObj();
        desc.get = toPageFn(getter);
        desc.configurable = true;
        desc.enumerable = true;
        defProp(targets[i], prop, desc);
        return true;
      } catch (ignored) {}
    }
    return false;
  }

  defineDocGetter("hidden", function () {
    return shouldKeepVisible() ? false : nativeHidden();
  });
  defineDocGetter("visibilityState", function () {
    return shouldKeepVisible() ? "visible" : nativeVisibilityState();
  });

  // Only patch vendor-prefixed visibility properties if the page/engine actually exposes them.
  try {
    if ("webkitHidden" in document) {
      const origWebkitHiddenDesc = xrayDocProto
        ? Object.getOwnPropertyDescriptor(xrayDocProto, "webkitHidden")
        : null;
      const origWebkitHiddenGet = origWebkitHiddenDesc && origWebkitHiddenDesc.get;
      defineDocGetter("webkitHidden", function () {
        if (shouldKeepVisible()) return false;
        try {
          if (isXray) return !!document.webkitHidden;
          if (origWebkitHiddenGet) return !!origWebkitHiddenGet.call(document);
        } catch (ignored) {}
        return nativeHidden();
      });
    }
    if ("webkitVisibilityState" in document) {
      const origWebkitVisDesc = xrayDocProto
        ? Object.getOwnPropertyDescriptor(xrayDocProto, "webkitVisibilityState")
        : null;
      const origWebkitVisGet = origWebkitVisDesc && origWebkitVisDesc.get;
      defineDocGetter("webkitVisibilityState", function () {
        if (shouldKeepVisible()) return "visible";
        try {
          if (isXray) return document.webkitVisibilityState;
          if (origWebkitVisGet) return origWebkitVisGet.call(document);
        } catch (ignored) {}
        return nativeVisibilityState();
      });
    }
  } catch (ignored) {}

  function isMediaNode(target) {
    if (!target) return false;
    const tag = target.tagName;
    return tag === "VIDEO" || tag === "AUDIO";
  }

  document.addEventListener("play", (e) => {
    if (!isMediaNode(e.target)) return;
    lastMediaPlayAt = Date.now();
    manualForegroundPause = false;
    trackElement(e.target);
  }, true);

  document.addEventListener("playing", (e) => {
    if (!isMediaNode(e.target)) return;
    lastMediaPlayAt = Date.now();
    manualForegroundPause = false;
    trackElement(e.target);
  }, true);

  document.addEventListener("seeking", (e) => {
    if (!isMediaNode(e.target)) return;
    lastMediaPlayAt = Date.now();
    manualForegroundPause = false;
    trackElement(e.target);
  }, true);

  document.addEventListener("ended", (e) => {
    if (!isMediaNode(e.target)) return;
    lastMediaEndedAt = Date.now();
    manualForegroundPause = false;
    trackElement(e.target);
  }, true);

  document.addEventListener("pause", (e) => {
    if (!isMediaNode(e.target)) return;
    try {
      if (!nativeHidden() && !e.target.ended) {
        manualForegroundPause = true;
      }
    } catch (ignored) {}
  }, true);

  // Stop visibilitychange listeners on window/document in capture phase when media is active.
  function onVisibilityEvent(e) {
    try {
      if (hasActiveMedia()) {
        e.stopImmediatePropagation();
      }
    } catch (ignored) {}
  }

  window.addEventListener("visibilitychange", onVisibilityEvent, true);
  document.addEventListener("visibilitychange", onVisibilityEvent, true);
  if ("webkitHidden" in document || "webkitVisibilityState" in document) {
    window.addEventListener("webkitvisibilitychange", onVisibilityEvent, true);
    document.addEventListener("webkitvisibilitychange", onVisibilityEvent, true);
  }

  // Keep YouTube's internal idle timestamp fresh while playing in background so it doesn't
  // halt playlist autoplay with "Video paused. Continue watching?".
  if (isYouTubeHost) {
    setInterval(() => {
      try {
        if (nativeHidden() && typeof pageWin._lact === "number") {
          pageWin._lact = pageWin.Date ? pageWin.Date.now() : Date.now();
        }
      } catch (ignored) {}
    }, 60000);
  }
})();
