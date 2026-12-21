const { contextBridge, ipcRenderer } = require("electron");

contextBridge.exposeInMainWorld("lyricsOverlay", {
  onUpdate: (cb) => ipcRenderer.on("lyrics-update", (_ev, data) => cb(data)),
  sendAction: (action) => ipcRenderer.send("lyrics:action", action),
});
