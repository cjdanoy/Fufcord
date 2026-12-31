// The only bridge between the Fufcord page and the desktop shell.
const { contextBridge, ipcRenderer } = require('electron');
contextBridge.exposeInMainWorld('fufDesktop', {
  isDesktop: true,
  setOnTop: on => ipcRenderer.invoke('fuf:onTop', !!on),
  info: () => ipcRenderer.invoke('fuf:info'),
  flash: () => ipcRenderer.send('fuf:flash'),
  retry: () => ipcRenderer.send('fuf:retry'),
  onMuteHotkey: cb => { ipcRenderer.on('fuf:muteHotkey', () => { try { cb(); } catch (e) {} }); },
  sysAudio: {
    start: () => ipcRenderer.invoke('fuf:sysAudioStart'),
    stop: () => ipcRenderer.send('fuf:sysAudioStop'),
    onData: cb => { ipcRenderer.on('fuf:sysAudio', (ev, bytes) => { try { cb(bytes); } catch (e) {} }); },
    onEnd: cb => { ipcRenderer.on('fuf:sysAudioEnd', (ev, why) => { try { cb(String(why || '')); } catch (e) {} }); }
  },
  store: {
    info: () => ipcRenderer.invoke('fuf:storeInfo'),
    pick: () => ipcRenderer.invoke('fuf:storePick'),
    clear: () => ipcRenderer.invoke('fuf:storeClear'),
    read: rel => ipcRenderer.invoke('fuf:storeRead', String(rel)),
    write: (rel, bytes) => ipcRenderer.invoke('fuf:storeWrite', String(rel), bytes),
    stat: rel => ipcRenderer.invoke('fuf:storeStat', String(rel)),
    list: rel => ipcRenderer.invoke('fuf:storeList', String(rel)),
    del: rel => ipcRenderer.invoke('fuf:storeDel', String(rel)),
    delDir: name => ipcRenderer.invoke('fuf:storeDelDir', String(name)),
    reveal: rel => ipcRenderer.send('fuf:storeReveal', String(rel))
  },
  ptt: {
    watch: vk => ipcRenderer.send('fuf:pttWatch', Number(vk) | 0),
    stop: () => ipcRenderer.send('fuf:pttStop'),
    onState: cb => { ipcRenderer.on('fuf:pttState', (ev, down) => { try { cb(!!down); } catch (e) {} }); }
  },
  onClipHotkey: cb => { ipcRenderer.on('fuf:clipHotkey', (ev, n) => { try { cb(Number(n)); } catch (e) {} }); }
});
