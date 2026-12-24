// This code runs in the desktop isolated world. No editorial or fallback catalog.
(() => {
  const $ = (id) => document.getElementById(id);
  const anchor = $("librarySubnavBar"),
    controls = $("tidalControls");
  if (!anchor || !controls || !window.lrOfficial || $("lrDiscover")) return;
  const nav = ["tidal-collections", "qobuz"].map((key) =>
    document.querySelector('.nav-item[data-lib="' + key + '"]'),
  );
  const el = (tag, text, cls) => {
    const e = document.createElement(tag);
    if (text) e.textContent = text;
    if (cls) e.className = cls;
    return e;
  };
  function button(label, fn) {
    const b = el("button", label);
    b.type = "button";
    b.onclick = (e) => {
      if (e.isTrusted) fn();
    };
    return b;
  }
  const root = el("section");
  root.id = "lrDiscover";
  const header = el("div", "", "lr-row"),
    tabs = el("div", "", "lr-row lr-tags"),
    status = el("small"),
    list = el("div", "", "lr-picks");
  status.setAttribute("role", "status");
  root.append(header, tabs, status, list);
  let provider = "",
    revision = 0;
  async function control(fields) {
    if (document.documentElement.dataset.central === "1") throw Error("请先将播放端切换到本浏览器");
    const headers = { "Content-Type": "application/json" };
    const auth=localStorage.getItem("listening_room_web_auth");
    if (auth) headers.Authorization="Bearer "+auth;
    const cid = sessionStorage.getItem("listening_room_client_id");
    if (cid) headers["X-Client-ID"] = cid;
    const res = await fetch("/api/control", {
      method: "POST",
      headers,
      body: JSON.stringify({ op: "library", ...fields }),
      signal: AbortSignal.timeout(30000),
    });
    const body = await res.json();
    if (!res.ok || body.error) throw Error(body.error || "服务器未返回结果");
    return body;
  }
  const badges=createLocalBadges(control,()=>location.origin);
  async function official(feed, id) {
    const data = await window.lrOfficial.request(feed, id);
    if (data.error) throw Error(data.error);
    return data;
  }
  async function run(title, task) {
    const rev = ++revision;
    list.replaceChildren();
    status.textContent = title + " · 加载中…";
    try {
      const rows = await task();
      if (rev !== revision) return;
      if (typeof rows === "string") {
        status.textContent = rows;
        return;
      }
      if (!rows?.length) {
        status.textContent = title + " · 平台暂无可用内容，请尝试其他栏目或官方首页。";
        return;
      }
      status.textContent = title + " · " + rows.length + " 项";
      rows.forEach((item) => {
        const isTrack = item.kind === "TRACK";
        const b = button("", async () => {
          if (!isTrack) {
            run(item.title, async () => {
              if (provider === "tidal") return (await official(item.kind, item.id)).items;
              const data = await control({ action: "qobuz-collection", kind: "ALBUM", collection: item.id });
              return (data.tracks || []).map((track) => ({
                title: track.title,
                section: track.artist,
                kind: "TRACK",
                track,
                id: track.id,
              }));
            });
            return;
          }
          const current = revision;
          try {
            b.disabled = true;
            const id = Number(item.id);
            if (!Number.isSafeInteger(id) || id <= 0) throw Error("曲目编号不可用");
            await control({ action: "song", id, mode: "play", ...(item.track ? { track: item.track } : {}) });
            if (current === revision) status.textContent = "已请求播放 · " + item.title;
          } catch (e) {
            if (current === revision) status.textContent = e.message;
          } finally {
            b.disabled = false;
          }
        });
        const label = { PLAYLIST: "歌单", ALBUM: "专辑", TRACK: "播放" }[item.kind];
        b.title = [item.title, item.section, label].filter(Boolean).join(" · ");
        b.append(el("span", item.title), el("span", [label, item.section].filter(Boolean).join(" · ")));
        list.append(b);
        if (item.kind==="ALBUM" || isTrack)
          badges.observe(b, item.track || item, !isTrack);
      });
    } catch (e) {
      if (rev === revision) status.textContent = e.message;
    }
  }
  function render() {
    const tidal = provider === "tidal",
      name = tidal ? "TIDAL" : "Qobuz";
    header.replaceChildren(
      el("strong", name + " 官方发现"),
      button("官方首页 ↗", () => official(provider).catch((e) => (status.textContent = e.message))),
    );
    tabs.replaceChildren();
    list.replaceChildren();
    if (tidal) {
      header.append(
        button("授权推荐", () =>
          run("TIDAL 授权", async () => {
            await official("login");
            return "授权成功，请选择栏目。";
          }),
        ),
        button("断开", () =>
          run("断开", async () => {
            await official("logout");
            return "已清除本次授权。";
          }),
        ),
      );
      status.textContent = "推荐来自单独授权的 TIDAL 账号。热门榜单仅显示官方首页返回的榜单。";
    } else {
      status.textContent = "新碟与热门专辑来自 Qobuz。个人推荐和 Mix 请在官方首页登录查看。";
    }
    const choices = tidal
      ? [
          ["home", "为你推荐"],
          ["daily", "每日发现"],
          ["mix", "我的 Mix"],
          ["new", "我的新发行"],
          ["releases", "新碟上架"],
          ["charts", "热门榜单"],
        ]
      : [
          ["new", "新碟上架"],
          ["top", "热门专辑"],
        ];
    for (const [feed, title] of choices) {
      const b = button(title, () => {
        for (const t of tabs.children) t.setAttribute("aria-pressed", String(t === b));
        run(title, async () => {
          if (tidal) return (await official(feed)).items;
          const data = await control(
            feed === "new"
              ? { action: "qobuz-collections", kind: "ALBUM", query: "", offset: 0 }
              : { action: "qobuz-discovery", feed },
          );
          if (!Array.isArray(data.collections) || (feed === "top" && data.feed !== feed))
            throw Error("当前服务器不支持此栏目，请升级服务端或打开官方首页。");
          return data.collections.map((a) => ({
            id: a.id,
            kind: "ALBUM",
            title: a.title,
            artist: a.artist || a.subtitle,
            section: a.subtitle || a.artist,
          }));
        });
      });
      tabs.append(b);
    }
  }
  function sync() {
    const index = nav.findIndex((n) => n && !n.hidden && n.getAttribute("aria-current") === "true");
    const active =
      index >= 0 &&
      !controls.hidden &&
      !$("viewLibrary")?.hidden &&
      $("libraryDetailView")?.hidden !== false &&
      $("btnLibBack")?.hidden !== false;
    const next = active ? ["tidal", "qobuz"][index] : "";
    if (provider === next) return;
    revision++;
    provider = next;
    if (!provider) {
      root.remove();
      list.replaceChildren();
      return;
    }
    anchor.after(root);
    render();
  }
  const observer = new MutationObserver(sync);
  for (const n of [...nav, controls, $("viewLibrary"), $("libraryDetailView"), $("btnLibBack")]) {
    if (n) observer.observe(n, { attributes: true, attributeFilter: ["hidden", "aria-current"] });
  }
  sync();
})();
