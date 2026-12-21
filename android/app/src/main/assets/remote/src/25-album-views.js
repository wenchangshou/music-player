  // --- Album views and cover zoom ---
  // Album lists (library, artist pages, search) show as a three-column grid, a list with the cover
  // beside two lines of text, or a slideshow of one album at a time, like the app. The choice is
  // remembered in this browser. Covers open full screen from album pages and the player.
  const ALBUM_VIEW_KEY = "tidal_album_view";
  const ALBUM_VIEWS = [["grid", "网格"], ["list", "列表"], ["slides", "幻灯片"]];
  let albumView = "grid";
  try {
    const saved = localStorage.getItem(ALBUM_VIEW_KEY);
    if (ALBUM_VIEWS.some(([key]) => key === saved)) albumView = saved;
  } catch {}
  const albumContainers = new Set();

  function slideIndex(container) {
    const width = container.clientWidth || 1;
    return Math.round(container.scrollLeft / width);
  }

  function slideCount(container) {
    return container.querySelectorAll(":scope > .card-item").length;
  }

  function updateSlideCounter(container) {
    const bar = container.previousElementSibling;
    const counter = bar && bar.querySelector(".album-slide-count");
    if (!counter) return;
    const total = slideCount(container);
    counter.textContent = total ? `${Math.min(total, slideIndex(container) + 1)} / ${total}` : "";
  }

  function stepSlide(container, step) {
    const total = slideCount(container);
    if (!total) return;
    const next = (slideIndex(container) + step + total) % total;
    container.scrollTo({ left: next * container.clientWidth, behavior: "smooth" });
  }

  function albumViewBar(container) {
    const bar = document.createElement("div");
    bar.className = "album-view-bar";
    const modes = document.createElement("div");
    modes.className = "album-view-modes";
    modes.setAttribute("role", "group");
    modes.setAttribute("aria-label", "显示方式");
    for (const [key, name] of ALBUM_VIEWS) {
      const button = document.createElement("button");
      button.type = "button";
      button.dataset.albumView = key;
      button.textContent = name;
      button.addEventListener("click", () => setAlbumView(key));
      modes.appendChild(button);
    }
    const nav = document.createElement("div");
    nav.className = "album-slide-nav";
    nav.innerHTML = `<button type="button" class="ghost" aria-label="上一张">‹</button>
      <span class="album-slide-count"></span>
      <button type="button" class="ghost" aria-label="下一张">›</button>`;
    const [previous, next] = nav.querySelectorAll("button");
    previous.addEventListener("click", () => stepSlide(container, -1));
    next.addEventListener("click", () => stepSlide(container, 1));
    bar.append(modes, nav);
    let pending = 0;
    container.addEventListener("scroll", () => {
      cancelAnimationFrame(pending);
      pending = requestAnimationFrame(() => updateSlideCounter(container));
    }, { passive: true });
    return bar;
  }

  /** Call after filling {@code container}: album, artist and playlist cards take the chosen view. */
  function applyAlbumView(container, isAlbums) {
    if (!container) return;
    let bar = container.previousElementSibling;
    if (!bar || !bar.classList.contains("album-view-bar")) {
      if (!isAlbums) return;
      bar = albumViewBar(container);
      container.before(bar);
    }
    container.classList.toggle("album-view", isAlbums);
    for (const [key] of ALBUM_VIEWS) container.classList.toggle(`view-${key}`, isAlbums && albumView === key);
    bar.hidden = !isAlbums;
    bar.classList.toggle("slides", isAlbums && albumView === "slides");
    bar.querySelectorAll("[data-album-view]").forEach(button =>
      button.setAttribute("aria-pressed", String(button.dataset.albumView === albumView)));
    if (isAlbums) albumContainers.add(container);
    else albumContainers.delete(container);
    container.scrollLeft = 0;
    updateSlideCounter(container);
  }

  function setAlbumView(key) {
    albumView = key;
    try { localStorage.setItem(ALBUM_VIEW_KEY, key); } catch {}
    for (const container of albumContainers) {
      if (!container.isConnected) {
        albumContainers.delete(container);
        continue;
      }
      applyAlbumView(container, true);
    }
  }

  function sanitizeCoverDownloadName(title, ext = ".jpg") {
    const clean = String(title || "ListeningRoom_Cover")
      .trim()
      .replace(/[\\/:*?"<>|\r\n\t]+/g, "_")
      .replace(/\s+/g, " ")
      .slice(0, 60)
      .trim();
    return (clean || "ListeningRoom_Cover") + "_cover" + ext;
  }

  async function downloadZoomedCover(url, title, btn) {
    if (!url) return;
    const origHtml = btn ? btn.innerHTML : "";
    if (btn) {
      btn.disabled = true;
      btn.textContent = "正在下载原图…";
    }
    try {
      const resp = await fetch(url, { credentials: "same-origin" });
      if (!resp.ok) throw new Error(`HTTP ${resp.status}`);
      const blob = await resp.blob();
      const ct = (blob.type || resp.headers.get("content-type") || "").toLowerCase();
      const ext = ct.includes("png") ? ".png" : ct.includes("webp") ? ".webp" : ".jpg";
      const objUrl = URL.createObjectURL(blob);
      const a = document.createElement("a");
      a.href = objUrl;
      a.download = sanitizeCoverDownloadName(title, ext);
      document.body.appendChild(a);
      a.click();
      a.remove();
      setTimeout(() => URL.revokeObjectURL(objUrl), 5000);
      if (typeof toast === "function") toast("已开始下载高清封面", "i-download");
    } catch (_) {
      // Cross-origin fallback: open direct image download / tab
      const a = document.createElement("a");
      a.href = url;
      a.target = "_blank";
      a.rel = "noopener";
      a.download = sanitizeCoverDownloadName(title, ".jpg");
      document.body.appendChild(a);
      a.click();
      a.remove();
    } finally {
      if (btn) {
        btn.disabled = false;
        btn.innerHTML = origHtml;
      }
    }
  }

  function zoomCover(url, title) {
    if (!url) return;
    const hdUrl = largeCover(url);
    const overlay = document.createElement("div");
    overlay.className = "cover-zoom";
    overlay.setAttribute("role", "dialog");
    overlay.setAttribute("aria-label", "封面大图，点按关闭");

    const top = document.createElement("div");
    top.className = "cover-zoom-top";
    top.addEventListener("click", e => e.stopPropagation());
    const titleBox = document.createElement("div");
    titleBox.className = "cover-zoom-title";
    const strong = document.createElement("strong");
    strong.textContent = title || "专辑封面";
    const dim = document.createElement("small");
    dim.textContent = "正在加载高清原图…";
    titleBox.append(strong, dim);

    const closeBtn = document.createElement("button");
    closeBtn.type = "button";
    closeBtn.className = "cover-zoom-close";
    closeBtn.setAttribute("aria-label", "关闭封面大图");
    closeBtn.textContent = "✕";
    top.append(titleBox, closeBtn);

    const img = document.createElement("img");
    img.alt = title || "";
    img.src = hdUrl;
    img.addEventListener("load", () => {
      if (img.naturalWidth && img.naturalHeight) {
        dim.textContent = `${img.naturalWidth} × ${img.naturalHeight}`;
      }
    });
    img.addEventListener("error", () => {
      if (img.src !== url) img.src = url;
    });
    img.addEventListener("click", e => {
      e.stopPropagation();
      img.classList.toggle("zoomed");
    });

    const bar = document.createElement("div");
    bar.className = "cover-zoom-bar";
    bar.addEventListener("click", e => e.stopPropagation());
    const dlBtn = document.createElement("button");
    dlBtn.type = "button";
    dlBtn.className = "cover-zoom-btn";
    dlBtn.innerHTML = '<svg class="icon"><use href="#i-download"/></svg> 下载原图封面';
    dlBtn.addEventListener("click", () => downloadZoomedCover(img.currentSrc || hdUrl, title, dlBtn));

    const zoomBtn = document.createElement("button");
    zoomBtn.type = "button";
    zoomBtn.className = "cover-zoom-btn";
    zoomBtn.textContent = "放大 / 还原";
    zoomBtn.addEventListener("click", () => img.classList.toggle("zoomed"));
    bar.append(dlBtn, zoomBtn);

    overlay.append(top, img, bar);
    const close = () => {
      overlay.remove();
      document.removeEventListener("keydown", onKey);
    };
    const onKey = e => { if (e.key === "Escape") close(); };
    closeBtn.addEventListener("click", close);
    overlay.addEventListener("click", close);
    document.addEventListener("keydown", onKey);
    document.body.appendChild(overlay);
  }

  /** The best copy of a shown cover: server raw original, TIDAL 1280px, NetEase master, Qobuz max. */
  function largeCover(src) {
    if (!src) return "";
    if (/\/(?:api\/artwork\/-?\d+|artwork\/m\/[^/?]+\.jpg)(?:\?|$)/i.test(src)) {
      if (!/[?&]raw=1(?:&|$)/.test(src)) {
        return src + (src.includes("?") ? "&raw=1" : "?raw=1");
      }
      return src;
    }
    if (/(?:126\.net|music\.163\.com)/i.test(src)) {
      return src.split("?")[0];
    }
    if (/static\.qobuz\.com/i.test(src)) {
      return src.replace(/_(?:230|300|600)\.jpg$/i, "_max.jpg");
    }
    return src.replace(/\/\d+x\d+\.jpg$/i, "/1280x1280.jpg").replace(/param=\d+y\d+/, "param=1280y1280");
  }

  $("albumHeroArtwork")?.addEventListener("click", () => {
    const img = $("albumHeroArtwork").querySelector("img");
    if (img && !img.hidden && img.src) zoomCover(largeCover(img.src), $("albumHeroTitle")?.textContent);
  });
  // Add an explicit zoom button on player covers & enable single-click zoom on fullscreen cover
  for (const [box, image] of [["artworkBox", "artworkImg"], ["fsArtworkBox", "fsArtworkImg"]]) {
    const el = $(box);
    if (!el) continue;
    el.addEventListener("contextmenu", e => {
      const img = $(image);
      if (!img || img.hidden || !img.src) return;
      e.preventDefault();
      zoomCover(largeCover(img.src), img.alt);
    });
    if (!el.querySelector(".cover-zoom-trigger")) {
      if (getComputedStyle(el).position === "static") el.style.position = "relative";
      const zBtn = document.createElement("button");
      zBtn.type = "button";
      zBtn.className = "cover-zoom-trigger";
      zBtn.title = "放大 / 下载高清封面";
      zBtn.setAttribute("aria-label", "放大 / 下载高清封面");
      zBtn.innerHTML = '<svg class="icon" style="width:15px;height:15px;"><use href="#i-search"/></svg>';
      zBtn.addEventListener("click", e => {
        e.stopPropagation();
        const img = $(image);
        if (img && !img.hidden && img.src) zoomCover(largeCover(img.src), img.alt);
      });
      el.appendChild(zBtn);
    }
  }
  $("fsArtworkBox")?.addEventListener("click", e => {
    if (e.target?.closest?.("button")) return;
    const img = $("fsArtworkImg");
    if (img && !img.hidden && img.src) zoomCover(largeCover(img.src), img.alt);
  });
