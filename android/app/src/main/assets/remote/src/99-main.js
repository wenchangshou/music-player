  // --- Theme ---
  const THEME_STORAGE_KEY = "listening_room_theme";
  function applyTheme(theme) {
    const light = theme === "light";
    if (light) document.documentElement.setAttribute("data-theme", "light");
    else document.documentElement.removeAttribute("data-theme");
    const meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.setAttribute("content", light ? "#f8f7f4" : "#111213");
    const iconHref = light ? "#i-moon" : "#i-sun";
    const label = light ? "切换暗色主题" : "切换亮色主题";
    for (const id of ["btnThemeToggle", "btnMobileTheme"]) {
      const btn = $(id);
      if (btn) {
        btn.title = label;
        btn.setAttribute("aria-label", label);
        const use = btn.querySelector("use");
        if (use) use.setAttribute("href", iconHref);
      }
    }
  }
  function toggleTheme() {
    const next = document.documentElement.getAttribute("data-theme") === "light" ? "dark" : "light";
    try { localStorage.setItem(THEME_STORAGE_KEY, next); } catch (_) {}
    applyTheme(next);
  }
  function initTheme() {
    let saved = "dark";
    try {
      saved = localStorage.getItem(THEME_STORAGE_KEY) || "dark";
    } catch (_) {}
    applyTheme(saved);
    $("btnThemeToggle")?.addEventListener("click", toggleTheme);
    $("btnMobileTheme")?.addEventListener("click", toggleTheme);
  }

  function initShellInteractions() {
    // Mirror #status into mobile topbar automatically
    const statusEl = $("status");
    const mobStatus = $("mobileStatus");
    const mobDot = $("mobileStatusDot");
    const mobText = $("mobileStatusText");
    if (statusEl && mobStatus && mobText) {
      const syncStatus = () => {
        const ok = statusEl.classList.contains("ok");
        mobStatus.classList.toggle("ok", ok);
        mobDot?.classList.toggle("ok", ok);
        mobText.textContent = statusEl.textContent || "";
      };
      syncStatus();
      new MutationObserver(syncStatus).observe(statusEl, { childList: true, characterData: true, subtree: true, attributes: true });
    }

    // Mobile topbar quick triggers
    $("btnMobileDevices")?.addEventListener("click", () => $("btnDevices")?.click());
    $("btnMobileSettings")?.addEventListener("click", () => $("btnAiSettings")?.click());

    // Mood Radio Modal
    const openMoodModal = () => {
      renderAiMoodRadioChips("aiMoodRadioChipsLib");
      $("moodRadioModal")?.classList.add("active");
    };
    const closeMoodModal = () => $("moodRadioModal")?.classList.remove("active");
    $("btnOpenMoodModal")?.addEventListener("click", openMoodModal);
    $("btnMobileMood")?.addEventListener("click", openMoodModal);
    $("btnMoodModalClose")?.addEventListener("click", closeMoodModal);
    $("moodRadioModal")?.addEventListener("click", e => {
      if (e.target === $("moodRadioModal")) closeMoodModal();
    });

    // Library Tools Popover
    const toolsBtn = $("btnLibTools");
    const toolsMenu = $("libToolsMenu");
    if (toolsBtn && toolsMenu) {
      toolsBtn.addEventListener("click", e => {
        e.stopPropagation();
        const nextOpen = toolsMenu.hidden;
        toolsMenu.hidden = !nextOpen;
        toolsBtn.setAttribute("aria-expanded", String(nextOpen));
      });
      toolsMenu.addEventListener("click", () => {
        setTimeout(() => {
          toolsMenu.hidden = true;
          toolsBtn.setAttribute("aria-expanded", "false");
        }, 80);
      });
      document.addEventListener("click", e => {
        if (!toolsMenu.hidden && !e.target.closest("#libToolsWrap")) {
          toolsMenu.hidden = true;
          toolsBtn.setAttribute("aria-expanded", "false");
        }
      });
    }

    // Global keyboard shortcuts ('/' focuses search, Space toggles play when not typing)
    document.addEventListener("keydown", e => {
      if (typeof vsOpen !== "undefined" && vsOpen) return;
      const tag = document.activeElement?.tagName;
      const inInput = tag === "INPUT" || tag === "TEXTAREA" || tag === "SELECT" || document.activeElement?.isContentEditable;
      if (e.key === "/" && !inInput && !e.metaKey && !e.ctrlKey && !e.altKey) {
        e.preventDefault();
        showView("search");
        setTimeout(() => $("globalSearchInput")?.focus(), 50);
      } else if (e.key === " " && !inInput && !e.metaKey && !e.ctrlKey && !e.altKey && document.activeElement?.tagName !== "BUTTON") {
        e.preventDefault();
        if (webPlayerMode && typeof toggleWebAudioImmediate === "function") toggleWebAudioImmediate();
        call("toggle");
      } else if (e.key === "Escape") {
        closeMoodModal();
        $("sourcesModal")?.classList.remove("active");
        if (toolsMenu && !toolsMenu.hidden) toolsMenu.hidden = true;
      }
    });
  }

  // --- Init ---
  window.addEventListener("DOMContentLoaded", () => {
    initTheme();
    initShellInteractions();
    if (typeof mountWebPlayer === "function") mountWebPlayer();
    if (typeof syncStageViewportLayout === "function") syncStageViewportLayout();
    startProgressTicker();
    mountAiChat();
    mountOutputSwitcher();
    if (central) {
      mountCloud();
      cloudStart();
    } else if (webPlayerMode) {
      mountWebAuth();
      webStart();
    } else if (sharedCode) {
      pair(sharedCode);
    } else if (!key) {
      requireLanPair("请先在手机配对");
    } else {
      pollState();
      loadDownloads();
      applyRouteFromHash(location.hash);
    }
  });

})();

