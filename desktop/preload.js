const { contextBridge, ipcRenderer } = require("electron");

contextBridge.exposeInMainWorld("listeningRoomDesktop", {
  isDesktop: true,
  platform: process.platform,
  getConfig: () => ipcRenderer.invoke("desktop:get-config"),
  windowControl: (action) => ipcRenderer.invoke("desktop:window-control", action),
  setServerOrigin: (url) => ipcRenderer.invoke("desktop:set-server", url),
  toggleLyricsWindow: (forceState) => ipcRenderer.invoke("desktop:toggle-lyrics", forceState),
  setLyricsLock: (locked) => ipcRenderer.invoke("desktop:set-lyrics-lock", locked),
  setLyricsFontSize: (size) => ipcRenderer.invoke("desktop:set-lyrics-font", size),
  pushPlaybackState: (state) => ipcRenderer.send("desktop:playback-state", state),
  onDesktopCommand: (cb) => {
    if (typeof cb !== "function") return;
    ipcRenderer.on("desktop-command", (_ev, data) => cb(data));
  },
  onWindowState: (cb) => {
    if (typeof cb !== "function") return;
    ipcRenderer.on("window-state", (_ev, data) => cb(data));
  },
});
