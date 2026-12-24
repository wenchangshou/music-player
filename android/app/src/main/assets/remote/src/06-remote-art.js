  // A relay thumbnail belongs to the logged-in listener. An <img> cannot
  // send the bearer header that /api/state used. Keep it out of image URLs.
  function createRemoteArt() {
    const cache = new Map(), pending = new WeakMap();
    let account;
    const relay = /^\/artwork\/r\/[\w-]{24}\.jpg$/;
    const mirror = /^\/artwork\/m\/[\w-]{16,40}\.jpg(?:\?v=[\w.-]+)?$/;
    function reset() {
      for (const entry of cache.values()) if (entry.url) URL.revokeObjectURL(entry.url);
      cache.clear();
    }
    window.addEventListener("pagehide", e => { if (!e.persisted) reset(); });
    async function deviceCover(device, id, headers, signal) {
      const suffix = "?device="+encodeURIComponent(device);
      const opts = { headers, signal, mode:"same-origin", redirect:"error" };
      const request = await fetch("/api/control"+suffix,{...opts, method:"POST",
        headers:{...headers,"Content-Type":"application/json"},body:JSON.stringify({op:"artwork",id})});
      if (!request.ok) throw Error();
      const data = await request.json();
      let result = data.result;
      if (!result && data.command) {
        const reply = await fetch("/api/receipt"+suffix+"&command="+encodeURIComponent(data.command)+"&wait=1",opts);
        if (!reply.ok) throw Error();
        result = (await reply.json()).result;
      }
      if (!result?.jpeg || result.jpeg.length>700000) throw Error();
      const bytes = Uint8Array.from(atob(result.jpeg), c=>c.charCodeAt(0));
      if (bytes[0]!==255 || bytes[1]!==216) throw Error();
      return new Blob([bytes],{type:"image/jpeg"});
    }
    function load(path, auth, device, id) {
      if (auth !== account) { reset(); account = auth; }
      const known = cache.get(path);
      if (known && (!known.retry || known.retry > Date.now())) {
        cache.delete(path);
        cache.set(path, known);
        return known.promise;
      }
      if (cache.size >= 64) {
        const first = cache.keys().next().value;
        const old = cache.get(first);
        if (old.url) URL.revokeObjectURL(old.url);
        cache.delete(first);
      }
      const entry = {};
      cache.set(path, entry);
      entry.promise = (async () => {
        const controller = new AbortController();
        const timeout = setTimeout(() => controller.abort(), 6000);
        try {
          const headers = auth ? {Authorization:auth} : {};
          let blob;
          if (device) blob = await deviceCover(device,id,headers,controller.signal);
          else {
            const res = await fetch(path, { headers, redirect:"error", mode:"same-origin",
              signal:controller.signal, cache:"no-store" });
            if (!res.ok || !/^image\/jpeg\b/i.test(res.headers.get("content-type") || "")) throw Error();
            blob = await res.blob();
          }
          if (cache.get(path) !== entry || !blob.size || blob.size > 512*1024) throw Error();
          entry.url = URL.createObjectURL(blob);
          return entry.url;
        } catch {
          entry.retry = Date.now() + (device ? 60000 : 5000);
          return "";
        } finally { clearTimeout(timeout); }
      })();
      return entry.promise;
    }
    function choose(track, queued) {
      const choices = [track.coverUrl, track.cover, queued?.coverUrl, queued?.cover];
      return choices.find(x => relay.test(x)) || choices.find(x => mirror.test(x)) ||
        choices.find(x => typeof x === "string" && /^(https?:\/\/|[a-f\d-]{36}$)/i.test(x)) || "";
    }
    async function prepare(path, data, auth) {
      const url = new URL(path, location.href);
      if (url.origin !== location.origin || !data) return;
      const state = data.result || data;
      const tasks = [];
      function resolve(track, queued, device) {
        if (!track) return;
        const cover = choose(track, queued);
        if (!cover) {
          const id=Number(track.id);
          if (device && id && Number.isSafeInteger(id) &&
              (track.kind==="local" || track.isLocal || track.cover==="/api/artwork/"+id)) {
            tasks.push(load(JSON.stringify([device,id]),auth,device,id).then(src=>{
              if (src) track.coverUrl=src;
            }));
          }
          return;
        }
        if (!relay.test(cover)) {
          if (mirror.test(cover) || !track.cover && !track.coverUrl) track.cover = cover;
          if (mirror.test(cover)) track.coverUrl = cover;
          return;
        }
        tasks.push(load(cover, auth).then(src => {
          if (src) track.coverUrl = src;
          else if (mirror.test(queued?.cover)) track.coverUrl = queued.cover;
        }));
      }
      if (url.searchParams.has("device")) {
        const queued = state.queue?.[state.index];
        const track = state.nowPlaying || queued;
        resolve(track, track?.id != null && String(track.id) === String(queued?.id) ? queued : null, url.searchParams.get("device"));
      }
      const devices = state.zones || state.devices;
      if (Array.isArray(devices)) for (const d of devices) if (d.id !== "browser") resolve(d.nowPlaying,null,d.id);
      // A slow thumbnail can finish after the card has been mounted.
      if (tasks.length && Array.isArray(devices)) {
        const ready = Promise.all(tasks);
        for (const d of devices) if (d.nowPlaying) pending.set(d.nowPlaying,ready);
      }
      // Never stall transport on a slow cover. The next poll reuses the completed load.
      if (tasks.length) await Promise.race([Promise.all(tasks), new Promise(done => setTimeout(done, 180))]);
    }
    function thumbnail(row, track, url) {
      if (!track?.title || row.querySelector(".remote-cover")) return;
      if (pending.has(track) && !track.coverUrl && (relay.test(url) || !url || url.startsWith("/api/artwork/"))) {
        const ready = pending.get(track);
        pending.delete(track);
        ready.then(()=>{ if(row.isConnected && track.coverUrl) thumbnail(row,track,track.coverUrl); });
        return;
      }
      if (!url) return;
      const img = document.createElement("img");
      img.className = "remote-cover";
      img.alt = "";
      img.width = img.height = 44;
      img.style.cssText = "object-fit:cover;border-radius:6px;flex:none;align-self:center";
      const cloud = row.matches(".cloud-device");
      img.onerror = () => { img.remove(); if (cloud) row.style.gridTemplateColumns = ""; };
      if (cloud) row.style.gridTemplateColumns = "10px 44px minmax(0,1fr) auto";
      row.insertBefore(img, row.querySelector(cloud ? ".info" : ".zone-info"));
      img.src = url;
    }
    return { prepare, thumbnail };
  }
