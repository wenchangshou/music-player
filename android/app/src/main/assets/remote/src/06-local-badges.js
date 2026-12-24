  function createLocalBadges(read, scope) {
    const cache = new Map(), jobs = [], items = new WeakMap();
    let running = 0;
    const clean = text => String(text || "").normalize("NFKC").toLowerCase()
      .replace(/\.(flac|dsf|dff|wav|mp3|m4a|ape)$/i, "")
      .replace(/\s*(?:[（(\[【-]|–|—)\s*(?:\d{4}\s+)?(?:re-?master(?:ed)?|deluxe|expanded|anniversary|special edition|hi-?res|lossless|无损|豪华版|重制版|纪念版|高清版|\d+\s*bit|dsd\d+)(?:[ /.,-]*(?:edition|version|\d{2,4}(?:\.\d+)?(?:khz)?|版))*[)\]】]?\s*$/i,"").trim();
    const norm = s => clean(s).normalize("NFKD").replace(/\p{M}/gu,"").replace(/[^\p{L}\p{N}]/gu,"");
    const lead = s => String(s || "").split(/\s+·\s+|\s+(?:feat\.?|ft\.?|with)\s+|[,，、;；]/i)[0].trim();
    function similar(a,b) {
      if (!a || !b) return false;
      if (a === b) return true;
      if (Math.min(a.length,b.length)<8 || Math.abs(a.length-b.length)>1) return false;
      if (a.replace(/\D/g,"")!==b.replace(/\D/g,"")) return false;
      if (a.length>b.length) [a,b]=[b,a];
      let i=0;
      while(i<a.length && a[i]===b[i]) i++;
      return a.slice(i + Number(a.length===b.length)) === b.slice(i+1);
    }
    function match(item, local) {
      const a=norm(item.title), b=norm(local.title);
      if (!item.albumCard && item.duration>0 && local.duration>0 &&
          Math.abs(item.duration-local.duration)>3) return "";
      const artist=norm(lead(item.artist)), credit=norm(lead(local.artist || local.detail));
      if (!similar(a,b) || (artist && credit && !similar(artist,credit))) return "";
      if (!artist || !credit) return a===b && a.length>=5 ? "疑似已有" : "";
      if (a!==b || artist!==credit) return "疑似已有";
      if (item.albumCard) return "本地有收录";
      return "本地已有";
    }
    async function check(node, item) {
      const context=scope();
      const artist=lead(item.artist);
      const query=(artist && !/^(various artists|群星|未知艺人)$/i.test(artist) ? artist : clean(item.title))
        .replace(/[^\p{L}\p{N}]+/gu," ").trim().slice(0,70);
      if (!query) return;
      const key=JSON.stringify([context,item.albumCard,query.toLowerCase()]);
      let entry=cache.get(key);
      if (!entry || entry.until<Date.now()) {
        if (cache.size>=80) cache.delete(cache.keys().next().value);
        const album=item.albumCard;
        const result=read({action:"local",category:album?1:0,query,includeClassical:true,limit:album?120:500})
          .then(res=>(album ? res.groups : res.tracks) || []);
        entry={result,until:Date.now()+60000};
        cache.set(key,entry);
        result.catch(()=>cache.delete(key));
      }
      const rows=await entry.result;
      if (scope()!==context || !node.isConnected || items.get(node)!==item) return;
      let label="", found;
      for(const row of rows) {
        const hit=match(item,row);
        if (!hit) continue;
        label=hit;
        found=row;
        if (hit!=="疑似已有") break;
      }
      node.querySelector(".lr-owned")?.remove();
      if(!label) return;
      const tag=document.createElement("span");
      tag.className="lr-owned";
      tag.textContent=item.albumCard && label==="本地有收录" && found.count ? "本地 "+found.count+" 首" : label;
      tag.style.cssText="display:inline-block;align-self:flex-start;max-width:100%;flex:none;border-radius:5px;padding:2px 5px;font:500 11px/1.35 system-ui;white-space:nowrap;color:"+
        (label==="疑似已有"?"#ffdc98;background:#614923":"#b5f5d6;background:#174d40");
      tag.title=[found.title,found.artist||found.detail,item.albumCard && found.count ? "本地收录 "+found.count+" 首，未核对整张专辑" : found.album].filter(Boolean).join(" · ");
      if (node.querySelector(".ai-card-source-tag")) node.querySelector(".card-subtitle").after(tag);
      else node.append(tag);
    }
    function drain() {
      while(running<2 && jobs.length) {
        const node=jobs.shift();
        if (!node.isConnected) continue;
        running++;
        check(node,items.get(node)).catch(()=>{}).finally(()=>{running--;drain();});
      }
    }
    const observer=typeof IntersectionObserver==="function" && new IntersectionObserver(entries=>{
      for(const e of entries) if(e.isIntersecting) {
        observer.unobserve(e.target);
        jobs.push(e.target);
      }
      drain();
    });
    function observe(node, row, albumCard=false) {
      if(!node || !row?.title || row.isLocal || row.kind==="local" || row.source==="local" || row.searchSourceName==="本地") return;
      items.set(node,{title:row.title,duration:Number(row.duration),artist:row.artist || row.subtitle || row.detail, albumCard});
      if(observer) observer.observe(node);
      else { jobs.push(node); queueMicrotask(drain); }
    }
    return { observe, match };
  }
