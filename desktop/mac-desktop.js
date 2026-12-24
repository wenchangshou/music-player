const { BrowserWindow, ipcMain, screen, powerMonitor } = require("electron");
const { spawn } = require("node:child_process");
const readline = require("node:readline");
const path = require("node:path");

function desktop({ binary, player, config, command, show, tray, playback }) {
  let panel, bridge, retry, wake, quitting=false, sleeping=false, devices, lastSent="";
  let status={}, lastPanel=0, session=0;
  function canSeek() {
    return !!(status.owner && Number.isFinite(status.duration) && status.duration>0 &&
      !status.error && !status.ended && !status.interrupted && !sleeping);
  }
  function seek(seconds, id) {
    if(id!==session || !canSeek() || !Number.isFinite(seconds)) return;
    player.control("seek",Math.max(0,Math.min(status.duration,seconds)));
  }
  function push(force=false) {
    const {title,artist,album,playing,lyric}=playback();
    const audio = {title:String(title||""),artist:String(artist||""),album:String(album||""),
      playing:!!playing && !status.interrupted && !status.error && !status.ended,
      session,seekable:canSeek(),time:Math.floor(status.time||0),duration:status.duration||0};
    const json=JSON.stringify(audio);
    if(json!==lastSent && bridge?.stdin.writable) {
      bridge.stdin.write(json+"\n");
      lastSent=json;
    }
    if(panel?.isVisible() && (force || Date.now()-lastPanel>=300)) {
      lastPanel=Date.now();
      panel.webContents.send("mini:state",{...audio,lyric:String(lyric||""),status,
        device:config().usbName||"", connected:devices?.some(d=>d.id===config().usbCard)});
    }
  }
  function probe() { if(bridge?.stdin.writable) bridge.stdin.write('{"probe":true}\n'); }
  function processEvent(m) {
    if(m.devices) {
      devices=m.devices;
      if(!sleeping && config().usbCard) {
        if(devices.some(d=>d.id===config().usbCard)) player.recover();
        else player.interrupt("DAC 已断开");
      }
      push(true);
    }
    if(m.command==="seek") return seek(m.seconds,m.session);
    if(m.command==="play" || m.command==="pause") {
      if(!!playback().playing!==(m.command==="play")) command("toggle");
    } else if(["toggle","next","previous"].includes(m.command)) command(m.command);
  }
  function launch() {
    bridge=spawn(binary,["--bridge"],{stdio:["pipe","pipe","ignore"]});
    bridge.stdin.on("error",()=>{});
    bridge.on("error",()=>{});
    readline.createInterface({input:bridge.stdout}).on("line",line=>{
      try { processEvent(JSON.parse(line)); } catch {}
    });
    bridge.on("close",()=>{ if(!quitting) retry=setTimeout(launch,5000); });
    lastSent="";
    push();
  }
  function suspend() {
    sleeping=true;
    clearTimeout(wake);
    player.interrupt("睡眠暂停");
  }
  function resume() {
    clearTimeout(wake);
    wake=setTimeout(()=>{ sleeping=false; probe(); },1200);
  }
  function toggle() {
    if(panel?.isVisible()) return panel.hide();
    if(!panel) {
      panel=new BrowserWindow({width:352,height:496,frame:false,resizable:false,show:false,
        alwaysOnTop:true,skipTaskbar:true,backgroundColor:"#151916",
        webPreferences:{sandbox:true,contextIsolation:true,nodeIntegration:false,preload:path.join(__dirname,"mini-preload.js")}});
      panel.webContents.setWindowOpenHandler(()=>({action:"deny"}));
      panel.webContents.on("will-navigate",ev=>ev.preventDefault());
      panel.webContents.on("did-finish-load",()=>push(true));
      panel.on("blur",()=>panel?.hide());
      panel.on("closed",()=>{panel=null;});
      panel.loadFile(path.join(__dirname,"mini.html"));
    }
    const b=tray().getBounds(), work=screen.getDisplayMatching(b).workArea;
    panel.setPosition(Math.min(work.x+work.width-360,Math.max(work.x+8,Math.round(b.x+b.width/2-176))),work.y+6);
    panel.show();
    push(true);
  }
  ipcMain.on("mini:action",(ev,action,seconds,id)=>{
    if(!panel || ev.sender!==panel.webContents || ev.senderFrame!==ev.sender.mainFrame) return;
    if(action==="seek") return seek(seconds,id);
    if(action==="open") {panel.hide();show();}
    if(action==="hide") panel.hide();
    if(["toggle","next","previous"].includes(action)) command(action);
    if(action==="clear") player.clearCache().then(()=>panel?.webContents.send("mini:cleared"));
  });
  powerMonitor.on("suspend",suspend);
  powerMonitor.on("resume",resume);
  launch();
  return {
    toggle,push,
    state(m) {
      if(m.downloading || m.reset) { session++; status={}; }
      Object.assign(status,m);
      if(m.interrupted) status.owner=null;
      if(m.rate) status.waiting=status.downloading=false;
      if(m.ended || m.error) status.owner=null;
      push(m.time===undefined || m.seeked);
    },
    close() {
      quitting=true;
      clearTimeout(retry); clearTimeout(wake);
      bridge?.stdin.end();
      panel?.destroy();
      powerMonitor.off("suspend",suspend);
      powerMonitor.off("resume",resume);
    }
  };
}
module.exports = { desktop };
