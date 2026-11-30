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

  function zoomCover(url, title) {
    if (!url) return;
    const overlay = document.createElement("div");
    overlay.className = "cover-zoom";
    overlay.setAttribute("role", "dialog");
    overlay.setAttribute("aria-label", "封面大图，点按关闭");
    const img = document.createElement("img");
    img.alt = title || "";
    img.src = url;
    overlay.appendChild(img);
    const close = () => {
      overlay.remove();
      document.removeEventListener("keydown", onKey);
    };
    const onKey = e => { if (e.key === "Escape") close(); };
    overlay.addEventListener("click", close);
    document.addEventListener("keydown", onKey);
    document.body.appendChild(overlay);
  }

  /** The best copy of a shown cover: TIDAL and 网易云 images at 1280 px, others as they are. */
  function largeCover(src) {
    if (!src) return "";
    return src.replace(/\/\d+x\d+\.jpg$/i, "/1280x1280.jpg").replace(/param=\d+y\d+/, "param=1280y1280");
  }

  $("albumHeroArtwork")?.addEventListener("click", () => {
    const img = $("albumHeroArtwork").querySelector("img");
    if (img && !img.hidden && img.src) zoomCover(largeCover(img.src), $("albumHeroTitle")?.textContent);
  });
  // The player covers switch to lyrics on a tap, so a long press (or right click) enlarges them.
  for (const [box, image] of [["artworkBox", "artworkImg"], ["fsArtworkBox", "fsArtworkImg"]]) {
    $(box)?.addEventListener("contextmenu", e => {
      const img = $(image);
      if (!img || img.hidden || !img.src) return;
      e.preventDefault();
      zoomCover(largeCover(img.src), img.alt);
    });
  }
