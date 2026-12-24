// Loaded on the configured server only. New Web clients have these hooks built in.
if (document.documentElement.dataset.remoteArt || !document.getElementById("artworkImg")) return;
const art = createRemoteArt();
const original = window.fetch.bind(window);
let devices = [];
window.fetch = async function(input, options) {
  const response = await original(input,options);
  const url = new URL(response.url || location.href);
  if (url.origin !== location.origin || !response.ok ||
      !/^\/api\/(control|receipt|state|devices)$/.test(url.pathname)) return response;
  const read = response.json.bind(response);
  response.json = async () => {
    const json = await read();
    try {
      const auth = new Headers(options?.headers || input?.headers).get("authorization");
      await art.prepare(url.href,json,auth);
      const rows = json?.zones || json?.devices || json?.result?.zones;
      if (Array.isArray(rows)) devices = rows;
    } catch {}
    return json;
  };
  return response;
};
const scope = () => JSON.stringify([localStorage.getItem("listening_room_output"),localStorage.getItem("listening_room_library_scope")]);
const badges = createLocalBadges(async fields=>{
  const [target,library] = JSON.parse(scope());
  const suffix = target && target!=="browser" && library!=="cloud" ? "?device="+encodeURIComponent(target) : "";
  const headers = {"Content-Type":"application/json"};
  const key = localStorage.getItem("listening_room_web_auth");
  if (key) headers.Authorization = "Bearer "+key;
  const response = await original("/api/control"+suffix,{method:"POST",headers,redirect:"error",
    signal:AbortSignal.timeout(8000),body:JSON.stringify({op:"library",...fields})});
  if (!response.ok) throw Error();
  const data = await response.json();
  if (!data.command || data.result) return data.result || data;
  const reply = await original("/api/receipt"+suffix+"&command="+encodeURIComponent(data.command)+"&wait=1",
    {headers,redirect:"error",signal:AbortSignal.timeout(13000)});
  return (await reply.json()).result || {};
},scope);
function decorate(row) {
  const text=selector=>row.querySelector(selector)?.textContent?.trim() || "";
  if (row.matches(".zone-card-top,.cloud-device")) {
    const name=text(".zone-name,.name"), detail=text(".zone-np,.np");
    const matches=devices.filter(d=>(d.name || d.id)===name && d.nowPlaying?.title && detail.includes(d.nowPlaying.title));
    if (matches.length!==1) return;
    const track=matches[0].nowPlaying;
    let src=track.coverUrl || track.cover;
    if (/^[a-f\d-]{36}$/i.test(src)) src="https://resources.tidal.com/images/"+src.replace(/-/g,"/")+"/160x160.jpg";
    if (/^(?:blob:|https?:\/\/|\/artwork\/[rm]\/|\/api\/artwork\/)/i.test(src)) art.thumbnail(row,track,src);
    return;
  }
  if (row.querySelector(".ai-card-source-tag")) {
    if (!text(".ai-card-source-tag").includes("本地"))
      badges.observe(row,{title:text(".card-title"),artist:text(".sub-artist")},true);
    return;
  }
  const source = text(".search-result-source");
  if (source==="本地") return;
  const cloud = document.querySelector('[data-lib="qobuz"][aria-current=true],[data-lib^="tidal-"][aria-current=true]');
  if(!source && !cloud && !row.closest("#searchTrackList,#searchCardsGrid")) return;
  if(row.matches(".track-row")) {
    badges.observe(row.querySelector(".track-title-wrap"),{title:text(".track-title"),artist:text(".track-subtitle").split(" · ")[0]});
  } else if(!row.querySelector(".artist,.btn-card-delete") &&
    (!source || document.querySelector('[data-search-kind="ALBUM"][aria-current=true]'))) {
    badges.observe(row,{title:text(".card-title"),artist:text(".card-subtitle").replace(/^(TIDAL|Qobuz|网易云) · /,"").split(" · ")[0]},true);
  }
}
const selector=".zone-card-top,.cloud-device,.track-row,.card-item";
document.querySelectorAll(selector).forEach(decorate);
new MutationObserver(records=>{
  for(const r of records) for(const el of r.addedNodes) if(el.nodeType===1) {
    if(el.matches(selector)) decorate(el);
    el.querySelectorAll(selector).forEach(decorate);
  }
}).observe(document.body,{childList:true,subtree:true});
