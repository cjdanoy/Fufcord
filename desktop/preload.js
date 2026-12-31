// The only bridge between the Fufcord page and the desktop shell.
const { contextBridge, ipcRenderer } = require('electron');
contextBridge.exposeInMainWorld('fufDesktop', {
  isDesktop: true,
  setOnTop: on => ipcRenderer.invoke('fuf:onTop', !!on),
  info: () => ipcRenderer.invoke('fuf:info'),
  flash: () => ipcRenderer.send('fuf:flash'),
  retry: () => ipcRenderer.send('fuf:retry'),
  onMuteHotkey: cb => { ipcRenderer.on('fuf:muteHotkey', () => { try { cb(); } catch (e) {} }); },
  onClipHotkey: cb => { ipcRenderer.on('fuf:clipHotkey', (ev, n) => { try { cb(Number(n)); } catch (e) {} }); }
});
