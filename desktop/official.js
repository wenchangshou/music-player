// Only the local Electron main process handles TIDAL OAuth. No server account
// pool is used for personalized data. Access is forgotten when the app closes.
const crypto = require("node:crypto");
const http = require("node:http");
const redirect = "http://127.0.0.1:43827/callback";
const mixes = new Map([
  ["daily", "userDiscoveryMixes"],
  ["mix", "userDailyMixes"],
  ["new", "userNewReleaseMixes"],
]);
const sites = new Map([
  ["tidal", "https://listen.tidal.com/"],
  ["qobuz", "https://play.qobuz.com/discover"],
]);
const random = () => crypto.randomBytes(32).toString("base64url");
function authorize(clientId, open) {
  const verifier = random(),
    state = random();
  const params = new URLSearchParams({
    client_id: clientId,
    response_type: "code",
    redirect_uri: redirect,
    scope: "r_usr recommendations.read",
    state,
    code_challenge_method: "S256",
    code_challenge: crypto.createHash("sha256").update(verifier).digest("base64url"),
  });
  return new Promise((resolve, reject) => {
    const close = () => {
      clearTimeout(timer);
      server.close();
      server.closeAllConnections();
    };
    const fail = () => {
      close();
      reject(new Error("授权未完成，请检查回调地址和应用权限"));
    };
    let consumed = false;
    const server = http.createServer(async (req, res) => {
      if (!req.url.startsWith("/callback?")) return res.writeHead(404).end();
      const u = new URL(req.url, "http://127.0.0.1:43827");
      if (
        consumed ||
        req.method !== "GET" ||
        u.pathname !== "/callback" ||
        u.searchParams.get("state") !== state
      )
        return res.writeHead(400).end();
      consumed = true;
      res
        .writeHead(200, { "Content-Type": "text/plain; charset=utf-8", "Cache-Control": "no-store" })
        .end("请回到听音室查看授权结果。");
      const code = u.searchParams.get("code");
      if (!code) return fail();
      try {
        const response = await fetch("https://auth.tidal.com/v1/oauth2/token", {
          method: "POST",
          redirect: "error",
          signal: AbortSignal.timeout(20000),
          body: new URLSearchParams({
            client_id: clientId,
            grant_type: "authorization_code",
            redirect_uri: redirect,
            code,
            code_verifier: verifier,
          }),
        });
        const data = await response.json();
        if (!response.ok || !data.access_token) return fail();
        close();
        resolve(data.access_token);
      } catch {
        fail();
      }
    });
    const timer = setTimeout(fail, 180000);
    server.once("error", fail);
    server.listen(43827, "127.0.0.1", () => open("https://login.tidal.com/authorize?" + params).catch(fail));
  });
}
function entries(doc, feed) {
  const objects = new Map((doc.included || []).map((x) => [x.type + ":" + x.id, x]));
  const get = (ref) => objects.get(ref.type + ":" + ref.id) || ref;
  const rows = [];
  function add(ref, section = "") {
    const obj = get(ref),
      a = obj.attributes || {};
    if (!["albums", "tracks", "playlists"].includes(obj.type) || !obj.id || !(a.title || a.name)) return;
    rows.push({
      id: String(obj.id),
      kind: { albums: "ALBUM", tracks: "TRACK", playlists: "PLAYLIST" }[obj.type],
      title: a.title || a.name,
      artist: a.artistName || obj.relationships?.artists?.data?.map(get).map(x=>x.attributes?.name).filter(Boolean).join(", ") || "",
      section,
    });
  }
  if (["home", "charts", "releases"].includes(feed)) {
    for (const mod of objects.values()) {
      if (mod.type !== "dynamicModules") continue;
      const section = mod.attributes?.title || "";
      if (feed === "charts" && !/(charts?|top\s?\d+|most streamed|排行榜|热榜|榜单)/i.test(section)) continue;
      if (
        feed === "releases" &&
        !/(new (albums|releases|music|arrivals)|新碟|新专辑|新發行|新发行|新上架)/i.test(section)
      )
        continue;
      for (const item of mod.relationships?.items?.data || []) add(item, section);
    }
  } else for (const ref of doc.data || []) add(ref);
  return rows;
}
function official(open, clientId) {
  let token = "",
    pending = false,
    generation = 0;
  return async (feed, id) => {
    if (sites.has(feed)) {
      await open(sites.get(feed));
      return {};
    }
    if (feed === "logout") {
      generation++;
      token = "";
      return {};
    }
    if (feed === "login") {
      if (!clientId) throw new Error("尚未配置 TIDAL 开发者 Client ID，请先使用官方首页。");
      if (pending) throw new Error("请完成浏览器中的授权");
      pending = true;
      try {
        const attempt = generation;
        const access = await authorize(clientId, open);
        if (attempt !== generation) throw new Error("已取消授权");
        token = access;
      } finally {
        pending = false;
      }
      return {};
    }
    if (!token) throw new Error("请先授权 TIDAL 推荐，或打开官方首页");
    let path,
      params = { include: "items" };
    if (mixes.has(feed)) path = mixes.get(feed) + "/me/relationships/items";
    else if (["home", "charts", "releases"].includes(feed)) {
      path = "dynamicPages";
      params = {
        clientVersion: "2026.12.1",
        deviceType: "DESKTOP",
        systemType: "DESKTOP",
        "filter[pageType]": feed === "home" ? "HOME" : "HOME_EDITORIAL",
        "filter[subject]": "users:me",
        include: "modules.items",
      };
    } else if (["PLAYLIST", "ALBUM"].includes(feed) && /^[a-zA-Z0-9-]{1,80}$/.test(id)) {
      path = (feed === "PLAYLIST" ? "playlists/" : "albums/") + id + "/relationships/items";
    } else throw new Error("此栏目不可用");
    const response = await fetch("https://openapi.tidal.com/v2/" + path + "?" + new URLSearchParams(params), {
      headers: { Authorization: "Bearer " + token, Accept: "application/vnd.api+json" },
      signal: AbortSignal.timeout(20000),
      redirect: "error",
    });
    if (response.status === 401) {
      token = "";
      throw new Error("授权已失效，请重新授权");
    }
    if (response.status === 403) throw new Error("应用需要 recommendations.read 权限");
    if (!response.ok) throw new Error("TIDAL 未返回此栏目 (HTTP " + response.status + ")");
    return { items: entries(await response.json(), feed) };
  };
}
module.exports = { official, entries };
