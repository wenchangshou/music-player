const { ipcRenderer } = require("electron");
window.addEventListener("DOMContentLoaded",()=>{
  const el=id=>document.getElementById(id);
  for(const button of document.querySelectorAll("[data-action]"))
    button.onclick=()=>ipcRenderer.send("mini:action",button.dataset.action);
  window.onkeydown=e=>{ if(e.key==="Escape") ipcRenderer.send("mini:action","hide"); };
  const clock=n=>Math.floor(n/60)+":"+String(Math.floor(n%60)).padStart(2,"0");
  const bar=el("bar");
  let state, dragging=false, target;
  function preview(t) {
    bar.value=t;
    el("time").textContent=state.duration?clock(t)+" / "+clock(state.duration):"—";
    bar.setAttribute("aria-valuetext",el("time").textContent);
  }
  function seek(t) {
    if(!state?.seekable) return;
    target=Math.max(0,Math.min(state.duration,t));
    preview(target);
    ipcRenderer.send("mini:action","seek",target,state.session);
  }
  bar.oninput=()=>{ dragging=true; preview(bar.valueAsNumber); };
  bar.onchange=()=>{ dragging=false; seek(bar.valueAsNumber); };
  bar.onpointercancel=bar.onblur=()=>{ dragging=false; };
  el("back").onclick=()=>seek((target??state.time)-10);
  el("forward").onclick=()=>seek((target??state.time)+10);
  ipcRenderer.on("mini:state",(_,m)=>{
    const a=m.status;
    el("title").textContent=m.title||"听音室";
    el("artist").textContent=[m.artist,m.album].filter(Boolean).join("  ·  ")||"选择曲目开始播放";
    el("lyric").textContent=m.lyric||"";
    el("toggle").textContent=m.playing?"Ⅱ":"▶";
    el("toggle").ariaLabel=m.playing?"暂停":"播放";
    if(state?.session!==m.session || !m.seekable) { dragging=false; target=undefined; }
    if(a.serial!==state?.status.serial) target=undefined;
    state=m;
    bar.disabled=el("back").disabled=el("forward").disabled=!m.seekable;
    bar.max=m.duration||1;
    if(!dragging) preview(target??m.time);
    const rate=n=>Number((n/1000).toFixed(2))+" kHz";
    el("state").textContent=a.error||a.interrupted||(a.ended?"播放结束":a.retry?"网络重试 "+a.retry+"/2":a.waiting?"连接设备":a.downloading?"正在缓冲":m.playing?"播放中":"已暂停");
    el("source").textContent=a.dop?"DSD"+a.dop+" · "+a.dop*44100/1e6+" MHz":a.codec&&a.source?a.codec+" · "+a.bits+" bit / "+rate(a.source):"—";
    el("buffer").textContent=a.bufferMiB?(a.cacheHit?"磁盘命中":"网络读取")+" · 预读 "+a.bufferMiB+" MiB":"—";
    el("next").textContent=a.warmed?"下一首已预读":"等待队列";
    el("path").textContent=a.owner?(a.dop?"DoP":"PCM")+" · "+a.hardwareBits+" bit / "+rate(a.rate):m.device?"未占用":"系统共享";
    el("device").textContent=m.device?m.device+(m.connected===false?" · 已断开":a.owner?" · 独占":""):"系统默认输出";
    el("volume").textContent=a.owner?(a.muted?"静音":Number.isFinite(a.db)?a.db.toFixed(1)+" dB":"—"):"—";
  });
  ipcRenderer.on("mini:cleared",()=>{el("clear").textContent="已清理";setTimeout(()=>el("clear").textContent="清理缓存",1800);});
});
