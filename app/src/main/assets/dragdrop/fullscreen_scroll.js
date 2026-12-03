(() => {
  if (window.__spoongeckoFsScrollGuard) return;
  window.__spoongeckoFsScrollGuard = true;

  const ANCHOR_VIEWPORT_FRAC = 0.25;
  const MIN_SCROLL_TO_PRESERVE = 40;
  const MIN_NORMAL_SCROLL_TO_PRESERVE = 60;
  const MIN_WIDTH_CHANGE_PX = 40;
  const ROTATION_LOCK_MS = 550;
  const PASS_DELAYS_MS = [0, 80, 220, 420];

  let snapshot = null;
  let pendingLostSnapshot = null;
  let lastUserInputTime = 0;
  let rotatingLockUntil = 0;
  let restoreEpoch = 0;
  let pendingTimers = [];
  let pendingRafId = 0;
  let captureRafId = 0;
  let pendingCaptureScroller = null;

  function getOrient() {
    try {
      if (screen && screen.orientation && typeof screen.orientation.angle === 'number') {
        return screen.orientation.angle;
      }
      if (typeof window.orientation === 'number') {
        return window.orientation;
      }
    } catch (e) {}
    return window.innerWidth >= window.innerHeight ? 90 : 0;
  }

  let lastViewport = {
    w: window.innerWidth || 0,
    h: window.innerHeight || 0,
    orient: getOrient()
  };

  function getFullscreenElement() {
    return document.fullscreenElement ||
      document.mozFullScreenElement ||
      document.webkitFullscreenElement ||
      null;
  }

  function isMediaElement(el) {
    if (!el || el.nodeType !== 1) return false;
    const tag = el.tagName;
    return tag === 'VIDEO' || tag === 'AUDIO';
  }

  function getRootScroller() {
    return document.scrollingElement || document.documentElement || document.body;
  }

  function isRootScroller(el) {
    return el === document.scrollingElement ||
      el === document.documentElement ||
      el === document.body;
  }

  function isFullViewportOverlay(el) {
    if (!el || el.nodeType !== 1 || !el.isConnected || isRootScroller(el)) return false;
    try {
      const vw = window.innerWidth || 1;
      const vh = window.innerHeight || 1;
      let cur = el;
      for (let depth = 0; cur && !isRootScroller(cur) && depth < 4; depth++, cur = cur.parentElement) {
        const style = window.getComputedStyle(cur);
        if (style.position === 'fixed') {
          const rect = cur.getBoundingClientRect();
          if (rect.width >= vw * 0.85 &&
              rect.height >= vh * 0.85 &&
              rect.top <= 40 &&
              rect.left <= 40) {
            return true;
          }
          break;
        }
      }
      return false;
    } catch (e) {
      return false;
    }
  }

  function getScrollerMetrics(scroller) {
    const root = isRootScroller(scroller);
    if (root) {
      const ch = window.innerHeight || scroller.clientHeight || 0;
      const cw = window.innerWidth || scroller.clientWidth || 0;
      const top = typeof window.scrollY === 'number' ? window.scrollY : (scroller.scrollTop || 0);
      const maxScroll = Math.max(0, (scroller.scrollHeight || 0) - ch);
      return {
        scrollTop: top,
        clientHeight: ch,
        clientWidth: cw,
        vpTop: 0,
        vpLeft: 0,
        scrollHeight: scroller.scrollHeight || 0,
        maxScroll
      };
    }
    const rect = scroller.getBoundingClientRect();
    const ch = scroller.clientHeight || rect.height || 0;
    const cw = scroller.clientWidth || rect.width || 0;
    const maxScroll = Math.max(0, (scroller.scrollHeight || 0) - ch);
    return {
      scrollTop: scroller.scrollTop || 0,
      clientHeight: ch,
      clientWidth: cw,
      vpTop: rect.top,
      vpLeft: rect.left,
      scrollHeight: scroller.scrollHeight || 0,
      maxScroll
    };
  }

  function isViewportSizedScroller(el, minFraction) {
    if (!el || el.nodeType !== 1 || !el.isConnected) return false;
    const vw = window.innerWidth || 1;
    const vh = window.innerHeight || 1;
    const root = isRootScroller(el);
    const ch = root ? vh : (el.clientHeight || 0);
    const cw = root ? vw : (el.clientWidth || 0);
    if (cw < vw * minFraction || ch < vh * minFraction) return false;
    if ((el.scrollHeight || 0) <= ch + 20) return false;
    try {
      const style = window.getComputedStyle(el);
      if (style.display === 'none' || style.visibility === 'hidden') return false;
      if (!root) {
        const oy = style.overflowY;
        if (oy !== 'auto' && oy !== 'scroll' && oy !== 'overlay') return false;
      }
    } catch (e) {
      return false;
    }
    return true;
  }

  function isEligibleScroller(el, fsEl) {
    if (!el || el.nodeType !== 1 || !el.isConnected) return false;
    if (fsEl) {
      if (isMediaElement(fsEl)) return false;
      const related = el === fsEl ||
        fsEl.contains(el) ||
        el.contains(fsEl) ||
        (isRootScroller(el) && (fsEl === document.documentElement || fsEl === document.body));
      if (!related) return false;
      return isViewportSizedScroller(el, 0.45);
    }
    if (isFullViewportOverlay(el)) {
      return isViewportSizedScroller(el, 0.45);
    }
    if (isRootScroller(el)) {
      return isViewportSizedScroller(el, 0.45);
    }
    return isViewportSizedScroller(el, 0.65);
  }

  function hasFixedAncestorInside(el, scroller) {
    let cur = el;
    while (cur && cur !== scroller) {
      try {
        const pos = window.getComputedStyle(cur).position;
        if (pos === 'fixed' || pos === 'sticky') return true;
      } catch (e) {}
      cur = cur.parentElement;
    }
    return false;
  }

  function binarySearchPanel(panels, refY) {
    if (!panels || panels.length === 0) return null;
    let lo = 0;
    let hi = panels.length - 1;
    let best = null;
    while (lo <= hi) {
      const mid = (lo + hi) >> 1;
      const el = panels[mid];
      const r = el.getBoundingClientRect();
      if (r.height < 16 || r.width < 32) {
        lo = mid + 1;
        continue;
      }
      if (r.top <= refY && r.bottom >= refY) {
        return { el, rect: r };
      }
      if (r.bottom < refY) {
        best = { el, rect: r };
        lo = mid + 1;
      } else {
        if (!best) best = { el, rect: r };
        hi = mid - 1;
      }
    }
    if (best && best.rect && best.rect.height >= 16) return best;
    return null;
  }

  function findAnchor(scroller, m) {
    const vpWidth = m.clientWidth;
    const vpHeight = m.clientHeight;
    if (vpWidth <= 0 || vpHeight <= 0) return { anchorEl: null, anchorFrac: 0, hasMediaPanels: false };

    const refY = m.vpTop + vpHeight * ANCHOR_VIEWPORT_FRAC;
    const probeX = m.vpLeft + vpWidth * 0.5;
    const probeYs = [refY, m.vpTop + vpHeight * 0.42, m.vpTop + vpHeight * 0.14];
    const docRootScroller = isRootScroller(scroller);
    let containerCandidate = null;

    if (typeof document.elementsFromPoint === 'function') {
      for (let p = 0; p < probeYs.length; p++) {
        const py = probeYs[p];
        if (py < 0 || py > (window.innerHeight || vpHeight)) continue;
        const hits = document.elementsFromPoint(probeX, py);
        for (let i = 0; i < hits.length; i++) {
          const hit = hits[i];
          if (!hit || hit === scroller) continue;
          if (!docRootScroller && !scroller.contains(hit)) continue;
          if (docRootScroller && (hit === document.documentElement || hit === document.body)) continue;
          if (hasFixedAncestorInside(hit, scroller)) continue;

          const tag = hit.tagName;
          if (tag === 'IMG' || tag === 'CANVAS' || tag === 'SVG') {
            const rect = hit.getBoundingClientRect();
            if (rect.height >= 16 && rect.width >= 32) {
              const frac = Math.max(0, Math.min(1, (refY - rect.top) / rect.height));
              return { anchorEl: hit, anchorFrac: frac, hasMediaPanels: true };
            }
          }
          if (!containerCandidate) {
            const rect = hit.getBoundingClientRect();
            if (rect.height >= 24) {
              containerCandidate = { el: hit, rect };
            }
          }
        }
      }
    }

    // Handle pirate manga sites that set pointer-events: none on panel images
    // or wrap panels inside a tall container.
    const searchRoot = (containerCandidate && containerCandidate.el) ? containerCandidate.el : scroller;
    let panels = null;
    try {
      panels = searchRoot.querySelectorAll('img, canvas');
    } catch (e) {}
    const hasMediaPanels = !!(panels && panels.length > 0);
    if (hasMediaPanels && panels.length <= 2500) {
      const hitPanel = binarySearchPanel(panels, refY);
      if (hitPanel && !hasFixedAncestorInside(hitPanel.el, scroller)) {
        const frac = Math.max(0, Math.min(1, (refY - hitPanel.rect.top) / hitPanel.rect.height));
        return { anchorEl: hitPanel.el, anchorFrac: frac, hasMediaPanels: true };
      }
    }

    if (containerCandidate && containerCandidate.rect.height < (m.scrollHeight * 0.65)) {
      const rect = containerCandidate.rect;
      const frac = Math.max(0, Math.min(1, (refY - rect.top) / rect.height));
      return { anchorEl: containerCandidate.el, anchorFrac: frac, hasMediaPanels };
    }

    return { anchorEl: null, anchorFrac: 0, hasMediaPanels };
  }

  function hasViewportChanged() {
    const newW = window.innerWidth || 0;
    const newOrient = getOrient();
    return newOrient !== lastViewport.orient ||
      Math.abs(newW - lastViewport.w) >= MIN_WIDTH_CHANGE_PX;
  }

  function buildSnapshot(scroller, withAnchor) {
    const fsEl = getFullscreenElement();
    if (!isEligibleScroller(scroller, fsEl)) return null;
    const m = getScrollerMetrics(scroller);
    if (m.scrollTop <= MIN_SCROLL_TO_PRESERVE || m.maxScroll <= 10) return null;

    const anchor = withAnchor
      ? findAnchor(scroller, m)
      : { anchorEl: null, anchorFrac: 0, hasMediaPanels: false };

    return {
      scroller,
      href: location.href,
      scrollTop: m.scrollTop,
      maxScroll: m.maxScroll,
      ratio: Math.max(0, Math.min(1, m.scrollTop / m.maxScroll)),
      anchorEl: anchor.anchorEl,
      anchorFrac: anchor.anchorFrac,
      wasFullscreen: !!fsEl,
      wasFullOverlay: !fsEl && isFullViewportOverlay(scroller),
      hasMediaPanels: anchor.hasMediaPanels,
      time: Date.now()
    };
  }

  function scheduleAnchorCapture(scroller) {
    pendingCaptureScroller = scroller;
    if (captureRafId) return;
    captureRafId = requestAnimationFrame(() => {
      captureRafId = 0;
      const target = pendingCaptureScroller;
      pendingCaptureScroller = null;
      if (!target) return;
      if (hasViewportChanged()) {
        handleViewportChange();
        return;
      }
      if (Date.now() < rotatingLockUntil) return;
      const fresh = buildSnapshot(target, true);
      if (fresh) {
        snapshot = fresh;
      }
    });
  }

  function onScroll(e) {
    if (hasViewportChanged()) {
      handleViewportChange();
      return;
    }
    const now = Date.now();
    if (now < rotatingLockUntil) return;

    const target = (e.target === document || e.target === window)
      ? getRootScroller()
      : e.target;
    const fsEl = getFullscreenElement();
    if (!isEligibleScroller(target, fsEl)) return;

    const m = getScrollerMetrics(target);
    if (m.scrollTop <= 4 &&
        snapshot &&
        snapshot.scroller === target &&
        snapshot.scrollTop > MIN_SCROLL_TO_PRESERVE &&
        (now - lastUserInputTime) > 350) {
      pendingLostSnapshot = { snap: snapshot, savedAt: now };
      return;
    }

    if (m.scrollTop > MIN_SCROLL_TO_PRESERVE) {
      pendingLostSnapshot = null;
      if (!snapshot || snapshot.scroller !== target || snapshot.href !== location.href) {
        const quick = buildSnapshot(target, false);
        if (quick) snapshot = quick;
      }
      scheduleAnchorCapture(target);
    } else if (snapshot && snapshot.scroller === target && (now - lastUserInputTime) <= 350) {
      snapshot = null;
    }
  }

  function cancelPendingRestores() {
    restoreEpoch++;
    if (pendingRafId) {
      cancelAnimationFrame(pendingRafId);
      pendingRafId = 0;
    }
    for (let i = 0; i < pendingTimers.length; i++) {
      clearTimeout(pendingTimers[i]);
    }
    pendingTimers = [];
  }

  function onUserInput() {
    lastUserInputTime = Date.now();
    if (pendingTimers.length > 0 || pendingRafId) {
      cancelPendingRestores();
      rotatingLockUntil = 0;
    }
  }

  function findReplacementScroller(snap) {
    const fsEl = getFullscreenElement();
    if (snap.scroller && snap.scroller.isConnected && isEligibleScroller(snap.scroller, fsEl)) {
      return snap.scroller;
    }
    if (snap.anchorEl && snap.anchorEl.isConnected) {
      let cur = snap.anchorEl.parentElement;
      while (cur) {
        if (isEligibleScroller(cur, fsEl)) return cur;
        cur = cur.parentElement;
      }
    }
    if (fsEl && !isMediaElement(fsEl)) {
      if (isEligibleScroller(fsEl, fsEl)) return fsEl;
      const root = getRootScroller();
      if (isEligibleScroller(root, fsEl)) return root;
      try {
        const divs = fsEl.querySelectorAll('div, main, section');
        for (let i = 0; i < divs.length && i < 80; i++) {
          if (isEligibleScroller(divs[i], fsEl)) return divs[i];
        }
      } catch (e) {}
      return null;
    }
    // Normal mode fallback when responsive layout switches between an inner/fixed
    // container and document.scrollingElement across portrait/landscape.
    if (typeof document.elementsFromPoint === 'function') {
      const vw = window.innerWidth || 0;
      const vh = window.innerHeight || 0;
      if (vw > 0 && vh > 0) {
        const hits = document.elementsFromPoint(vw * 0.5, vh * 0.5);
        for (let i = 0; i < hits.length; i++) {
          let cur = hits[i];
          while (cur) {
            if (isEligibleScroller(cur, null)) return cur;
            cur = cur.parentElement;
          }
        }
      }
    }
    const root = getRootScroller();
    if (isEligibleScroller(root, null)) return root;
    return null;
  }

  function setScrollTopInstant(scroller, top) {
    const target = Math.max(0, Math.round(top));
    if (isRootScroller(scroller)) {
      try {
        window.scrollTo({ left: window.scrollX || 0, top: target, behavior: 'instant' });
        return;
      } catch (e) {}
      scroller.scrollTop = target;
    } else {
      try {
        scroller.scrollTo({ left: scroller.scrollLeft || 0, top: target, behavior: 'instant' });
        return;
      } catch (e) {}
      scroller.scrollTop = target;
    }
  }

  function performRestorePass(myEpoch, snap, isFinalPass) {
    if (myEpoch !== restoreEpoch) return;
    if (!snap || snap.href !== location.href) return;

    const fsEl = getFullscreenElement();
    if (fsEl && isMediaElement(fsEl)) return;

    const scroller = findReplacementScroller(snap);
    if (!scroller) return;

    const m = getScrollerMetrics(scroller);
    if (m.maxScroll <= 10) return;

    const switchedScroller = scroller !== snap.scroller;
    let targetTop = null;
    if (snap.anchorEl && snap.anchorEl.isConnected &&
        (isRootScroller(scroller) || scroller.contains(snap.anchorEl))) {
      const elRect = snap.anchorEl.getBoundingClientRect();
      if (elRect.height >= 16 && elRect.width >= 32) {
        const docOffsetInScroller = m.scrollTop + (elRect.top - m.vpTop);
        targetTop = docOffsetInScroller +
          (elRect.height * snap.anchorFrac) -
          (m.clientHeight * ANCHOR_VIEWPORT_FRAC);
      }
    }
    if (targetTop === null || !isFinite(targetTop)) {
      targetTop = snap.ratio * m.maxScroll;
    }
    targetTop = Math.max(0, Math.min(m.maxScroll, targetTop));

    const isFullscreenOrOverlay = !!fsEl || snap.wasFullOverlay;
    const minScroll = isFullscreenOrOverlay ? MIN_SCROLL_TO_PRESERVE : MIN_NORMAL_SCROLL_TO_PRESERVE;
    const jumpedToTop = m.scrollTop <= 4 && snap.scrollTop > minScroll;
    const anchorDriftThreshold = fsEl ? 48 : 64;
    const drifted = Math.abs(m.scrollTop - targetTop) > anchorDriftThreshold;

    let shouldRestore = false;
    if (isFullscreenOrOverlay) {
      shouldRestore = jumpedToTop || (fsEl ? drifted : (snap.hasMediaPanels && drifted));
    } else {
      // In normal scrolling mode, never fight Gecko's native ScrollAnchor when it
      // already preserved scroll position on the same scroller. Only intervene if
      // scroll dropped to top or the layout switched to a different scroll container.
      shouldRestore = jumpedToTop || (switchedScroller && (m.scrollTop <= 4 || drifted));
    }

    if (shouldRestore && Math.abs(m.scrollTop - targetTop) > 4) {
      setScrollTopInstant(scroller, targetTop);
    }

    if (isFinalPass && myEpoch === restoreEpoch) {
      rotatingLockUntil = 0;
      const settled = buildSnapshot(scroller, true);
      if (settled) {
        snapshot = settled;
      }
    }
  }

  function handleViewportChange() {
    const now = Date.now();
    const newW = window.innerWidth || 0;
    const newH = window.innerHeight || 0;
    const newOrient = getOrient();
    const widthChanged = Math.abs(newW - lastViewport.w) >= MIN_WIDTH_CHANGE_PX;
    const orientChanged = newOrient !== lastViewport.orient;

    if (!widthChanged && !orientChanged) {
      lastViewport.h = newH;
      return;
    }

    lastViewport = { w: newW, h: newH, orient: newOrient };

    let snap = snapshot;
    if (pendingLostSnapshot &&
        (now - pendingLostSnapshot.savedAt) < 600 &&
        (!snap || snap.scrollTop <= MIN_SCROLL_TO_PRESERVE)) {
      snap = pendingLostSnapshot.snap;
    }
    pendingLostSnapshot = null;

    if (!snap || snap.scrollTop <= MIN_SCROLL_TO_PRESERVE || snap.href !== location.href) {
      return;
    }

    const fsEl = getFullscreenElement();
    if (fsEl && isMediaElement(fsEl)) return;

    cancelPendingRestores();
    const myEpoch = restoreEpoch;
    rotatingLockUntil = now + ROTATION_LOCK_MS;

    pendingRafId = requestAnimationFrame(() => {
      pendingRafId = 0;
      performRestorePass(myEpoch, snap, false);
    });

    for (let i = 1; i < PASS_DELAYS_MS.length; i++) {
      const delay = PASS_DELAYS_MS[i];
      const isFinal = i === PASS_DELAYS_MS.length - 1;
      const tid = setTimeout(() => {
        performRestorePass(myEpoch, snap, isFinal);
      }, delay);
      pendingTimers.push(tid);
    }
  }

  function onFullscreenChange() {
    pendingLostSnapshot = null;
    cancelPendingRestores();
    rotatingLockUntil = 0;
    const fsEl = getFullscreenElement();
    if (!fsEl && snapshot && snapshot.wasFullscreen) {
      const prevScroller = snapshot.scroller;
      requestAnimationFrame(() => {
        if (!snapshot || hasViewportChanged()) return;
        snapshot = (prevScroller && prevScroller.isConnected)
          ? buildSnapshot(prevScroller, true)
          : null;
      });
    }
  }

  window.addEventListener('scroll', onScroll, { passive: true, capture: true });
  window.addEventListener('touchstart', onUserInput, { passive: true, capture: true });
  window.addEventListener('pointerdown', onUserInput, { passive: true, capture: true });
  window.addEventListener('wheel', onUserInput, { passive: true, capture: true });
  window.addEventListener('keydown', onUserInput, { passive: true, capture: true });
  window.addEventListener('orientationchange', handleViewportChange, { passive: true });
  window.addEventListener('resize', handleViewportChange, { passive: true });
  if (window.visualViewport && typeof window.visualViewport.addEventListener === 'function') {
    window.visualViewport.addEventListener('resize', handleViewportChange, { passive: true });
  }
  if (typeof screen !== 'undefined' && screen.orientation &&
      typeof screen.orientation.addEventListener === 'function') {
    screen.orientation.addEventListener('change', handleViewportChange, { passive: true });
  }
  document.addEventListener('fullscreenchange', onFullscreenChange, { passive: true });
  document.addEventListener('mozfullscreenchange', onFullscreenChange, { passive: true });
  document.addEventListener('webkitfullscreenchange', onFullscreenChange, { passive: true });
})();
