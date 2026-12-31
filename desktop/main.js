// Fufcord desktop shell.
// Loads the live app (so both of you are always on the same version, and it
// updates itself), and adds the things a browser tab can't do: a real
// always-on-top window, its own screen picker with system audio, a global
// mute hotkey, and taskbar flashing.
const { app, BrowserWindow, session, desktopCapturer, ipcMain, shell, globalShortcut, Menu, dialog } = require('electron');
const path = require('path');
const { spawn } = require('child_process');

const APP_URL = 'https://cjdanoy.github.io/Fufcord/';
const MUTE_KEY = 'CommandOrControl+Shift+M';
const ALLOWED = ['media', 'display-capture', 'notifications', 'fullscreen', 'speaker-selection',
  'clipboard-sanitized-write', 'window-management', 'pointerLock'];

let win = null;
let picker = null;
let pickerSources = [];
let pickerResolve = null;
let wantSound = false;
let pickerAsksSound = false;      // remembered "share computer sound" choice; off by default
let lastPick = null;        // { source, at } so a quick picture-only retry doesn't reopen the picker

const isOurs = url => typeof url === 'string' && url.startsWith(APP_URL);
// The only local page the app ever shows is its own "you're offline" page.
const OFFLINE_PAGE = path.normalize(path.join(__dirname, 'offline.html')).toLowerCase();
const isLocal = url => {
  try { const u = new URL(url); return u.protocol === 'file:' && path.normalize(require('url').fileURLToPath(u)).toLowerCase() === OFFLINE_PAGE; }
  catch (e) { return false; }
};
const APP_ORIGIN = new URL(APP_URL).origin;

app.setAppUserModelId('com.cjdanoy.fufcord');
app.commandLine.appendSwitch('autoplay-policy', 'no-user-gesture-required');

// "Fufcord.exe --selftest-audio" (used by the automated test, not by people): starts the sound
// helper exactly the way a screen share does, listens for a few seconds, writes what it heard to a
// file and quits. Proves the packaged app can find, launch and read the helper.
function audioSelfTest() {
  const fs = require('fs');
  const outFile = process.env.FUF_SELFTEST_OUT || path.join(app.getPath('temp'), 'fuf-selftest.json');
  const res = { exe: path.join(process.resourcesPath, 'fufaudio.exe'), exists: false, header: false, mode: 0, rate: 0, bytes: 0, peak: 0, error: '' };
  const finish = code => { try { fs.writeFileSync(outFile, JSON.stringify(res)); } catch (e) {} app.exit(code); };
  try {
    res.exists = fs.existsSync(res.exe);
    const child = spawn(res.exe, [String(process.pid)], { windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
    let buf = Buffer.alloc(0), err = '';
    child.stdout.on('data', d => { buf = Buffer.concat([buf, d]); });
    child.stderr.on('data', d => { err += d; });
    child.on('error', e => { res.error = String((e && e.message) || e); finish(1); });
    setTimeout(() => {
      try { child.kill(); } catch (e) {}
      res.error = err.trim(); res.bytes = buf.length;
      if (buf.length >= 12 && buf.toString('latin1', 0, 4) === 'FUFA') {
        res.header = true; res.rate = buf.readUInt32LE(4); res.mode = buf.readUInt32LE(8);
        for (let i = 12; i + 1 < buf.length; i += 14) res.peak = Math.max(res.peak, Math.abs(buf.readInt16LE(i)));
      }
      finish(res.header && res.peak > 2000 ? 0 : 1);
    }, 3500);
  } catch (e) { res.error = String((e && e.message) || e); finish(1); }
}

if (process.argv.includes('--selftest-audio')) {
  app.whenReady().then(audioSelfTest);
} else if (!app.requestSingleInstanceLock()) {
  app.quit();
} else {
  app.on('second-instance', () => {
    if (!win) return;
    if (win.isMinimized()) win.restore();
    win.show(); win.focus();
  });
  app.whenReady().then(start);
}

function start() {
  Menu.setApplicationMenu(null);
  const ses = session.defaultSession;

  // Only our own page gets mic / screen / notifications.
  ses.setPermissionRequestHandler((wc, permission, cb, details) => {
    const url = (details && details.requestingUrl) || wc.getURL();
    cb(isOurs(url) && ALLOWED.includes(permission));
  });
  ses.setPermissionCheckHandler((wc, permission, origin) => {
    return ALLOWED.includes(permission) && typeof origin === 'string' && origin.replace(/\/$/, '') === APP_ORIGIN;
  });

  // Electron has no built-in "choose what to share" dialog, so we show our own.
  ses.setDisplayMediaRequestHandler((request, callback) => {
    if (!request.frame || !isOurs(request.frame.url)) { callback(null); return; }
    // If sound capture just failed, the page immediately asks again without sound:
    // hand back the same thing they picked instead of showing the picker twice.
    if (!request.audioRequested && lastPick && Date.now() - lastPick.at < 15000) {
      const again = lastPick.source; lastPick = null;
      try { callback({ video: again }); } catch (e) {}
      return;
    }
    pickerAsksSound = !!request.audioRequested;
    pickSource().then(choice => {
      if (!choice) { callback(null); return; }
      lastPick = { source: choice.source, at: Date.now() };
      const streams = { video: choice.source };
      if (choice.audio && request.audioRequested && process.platform === 'win32') streams.audio = 'loopback';
      try { callback(streams); } catch (e) { /* page went away while picking */ }
    }).catch(() => { try { callback(null); } catch (e) {} });
  });

  createWindow();
  try { globalShortcut.register(MUTE_KEY, () => { if (win) win.webContents.send('fuf:muteHotkey'); }); } catch (e) {}
  // Ctrl+Alt+1..8 fire your recorded voice clips from any app.
  for (let n = 1; n <= 8; n++) {
    try { globalShortcut.register('CommandOrControl+Alt+' + n, () => { if (win) win.webContents.send('fuf:clipHotkey', n); }); } catch (e) {}
  }
}

function createWindow() {
  win = new BrowserWindow({
    width: 1440, height: 900, minWidth: 420, minHeight: 300,
    backgroundColor: '#f2e8cf', show: false, title: 'Fufcord',
    icon: path.join(__dirname, 'icon.png'),
    webPreferences: {
      preload: path.join(__dirname, 'preload.js'),
      contextIsolation: true, nodeIntegration: false, sandbox: true,
      backgroundThrottling: false   // keep the call and stream smooth when another app is in front
    }
  });
  win.once('ready-to-show', () => win.show());
  win.on('focus', () => win.flashFrame(false));
  win.on('closed', () => { win = null; if (picker) picker.close(); });

  const wc = win.webContents;
  // Links to anywhere else open in the normal browser, never inside the app.
  wc.setWindowOpenHandler(({ url }) => {
    if (/^https?:\/\//i.test(url)) shell.openExternal(url);
    return { action: 'deny' };
  });
  wc.on('will-navigate', (ev, url) => {
    if (isOurs(url) || isLocal(url)) return;
    ev.preventDefault();
    if (/^https?:\/\//i.test(url)) shell.openExternal(url);
  });
  wc.on('did-navigate', () => { stopSysAudio(); stopPtt(); });      // a reloaded page starts its helpers again itself
  wc.on('did-fail-load', (ev, code, desc, url, isMainFrame) => {
    if (isMainFrame && code !== -3) win.loadFile(path.join(__dirname, 'offline.html'));
  });
  // F5 = reload, Ctrl+Shift+I = dev tools (handy when something's busted).
  wc.on('before-input-event', (ev, input) => {
    if (input.type !== 'keyDown') return;
    if (input.key === 'F5') { ev.preventDefault(); if (isOurs(wc.getURL())) wc.reloadIgnoringCache(); else win.loadURL(APP_URL); }
    else if (input.control && input.shift && input.key.toLowerCase() === 'i') { ev.preventDefault(); wc.toggleDevTools(); }
  });
  win.loadURL(APP_URL);
}

// ---- messages from the app page ----
const fromApp = ev => win && ev.sender === win.webContents && (isOurs(ev.senderFrame && ev.senderFrame.url) || isLocal(ev.senderFrame && ev.senderFrame.url));

ipcMain.handle('fuf:onTop', (ev, on) => {
  if (!fromApp(ev)) return false;
  win.setAlwaysOnTop(!!on, 'screen-saver');
  win.setVisibleOnAllWorkspaces(!!on, { visibleOnFullScreen: true });
  return win.isAlwaysOnTop();
});
ipcMain.handle('fuf:info', ev => fromApp(ev) ? { version: app.getVersion(), electron: process.versions.electron, chrome: process.versions.chrome, muteKey: 'Ctrl+Shift+M' } : null);
ipcMain.on('fuf:flash', ev => { if (fromApp(ev) && !win.isFocused()) win.flashFrame(true); });
ipcMain.on('fuf:retry', ev => { if (win && ev.sender === win.webContents) win.loadURL(APP_URL); });

// ---- screen / window picker ----
function pickSource() {
  return desktopCapturer.getSources({ types: ['screen', 'window'], thumbnailSize: { width: 320, height: 200 } }).then(sources => {
    if (!win) return null;
    pickerSources = sources.filter(s => s.name !== 'Fufcord - choose what to share');
    return new Promise(resolve => {
      pickerResolve = resolve;
      if (picker) { picker.close(); }
      picker = new BrowserWindow({
        parent: win, modal: true, width: 820, height: 620, minWidth: 520, minHeight: 400,
        backgroundColor: '#f2e8cf', title: 'Fufcord - choose what to share', autoHideMenuBar: true,
        webPreferences: { preload: path.join(__dirname, 'picker-preload.js'), contextIsolation: true, nodeIntegration: false, sandbox: true }
      });
      const mine = picker;
      mine.on('closed', () => {
        if (picker === mine) picker = null;
        if (pickerResolve === resolve) { pickerResolve = null; resolve(null); }
      });
      mine.loadFile(path.join(__dirname, 'picker.html'));
    });
  });
}
const fromPicker = ev => picker && ev.sender === picker.webContents;
ipcMain.handle('picker:sources', ev => fromPicker(ev) ? { sound: wantSound, askSound: pickerAsksSound, sources: pickerSources.map(s => ({
  id: s.id, name: s.name, isScreen: s.id.startsWith('screen:'), thumb: s.thumbnail.isEmpty() ? '' : s.thumbnail.toDataURL()
})) } : { sound: false, askSound: false, sources: [] });
ipcMain.on('picker:choose', (ev, id, audio) => {
  if (!fromPicker(ev)) return;
  const source = pickerSources.find(s => s.id === id);
  wantSound = !!audio;
  const resolve = pickerResolve;
  pickerResolve = null;
  if (resolve) resolve(source ? { source, audio: !!audio } : null);
  if (picker) picker.close();
});
ipcMain.on('picker:cancel', ev => { if (fromPicker(ev) && picker) picker.close(); });

// ---- computer sound for screen shares ----
// Chromium's own "share system audio" fails on some audio hardware, so the app ships a tiny
// helper (fufaudio.exe) that asks Windows for the audio directly and pipes it in here.
let helper = null;
function stopSysAudio() {
  const h = helper;
  helper = null;
  if (h) { try { h.kill(); } catch (e) {} }
}
ipcMain.handle('fuf:sysAudioStart', ev => new Promise(resolve => {
  if (!fromApp(ev)) { resolve({ error: 'not allowed' }); return; }
  if (process.platform !== 'win32') { resolve({ error: 'computer sound is Windows-only' }); return; }
  stopSysAudio();
  let child;
  try {
    child = spawn(path.join(process.resourcesPath, 'fufaudio.exe'), [String(process.pid)], { windowsHide: true, stdio: ['ignore', 'pipe', 'pipe'] });
  } catch (e) { resolve({ error: String((e && e.message) || e) }); return; }
  helper = child;
  let answered = false, head = Buffer.alloc(0), rest = Buffer.alloc(0), errText = '';
  const answer = v => { if (!answered) { answered = true; clearTimeout(timer); resolve(v); } };
  const timer = setTimeout(() => {
    answer({ error: 'the sound helper did not start' + (errText ? ' (' + errText.trim() + ')' : '') });
    if (helper === child) stopSysAudio();
  }, 6000);
  child.stderr.on('data', d => { errText = (errText + d.toString()).slice(-300); });
  child.on('error', e => { if (helper === child) helper = null; answer({ error: String((e && e.message) || e) }); });
  child.on('exit', code => {
    const was = helper === child;
    if (was) helper = null;
    const late = answered;
    answer({ error: 'the sound helper quit (' + code + ') ' + errText.trim() });
    if (late && was && win) win.webContents.send('fuf:sysAudioEnd', errText.trim());
  });
  child.stdout.on('data', chunk => {
    if (!answered) {
      head = Buffer.concat([head, chunk]);
      if (head.length < 12) return;
      if (head.toString('latin1', 0, 4) !== 'FUFA') { answer({ error: 'the sound helper sent something unexpected' }); if (helper === child) stopSysAudio(); return; }
      chunk = head.subarray(12);
      answer({ rate: head.readUInt32LE(4), mode: head.readUInt32LE(8) });
    }
    if (helper !== child || !win || !chunk.length) return;
    const data = rest.length ? Buffer.concat([rest, chunk]) : chunk;
    const usable = data.length - (data.length % 4);          // whole stereo frames only
    rest = Buffer.from(data.subarray(usable));
    if (!usable) return;
    const out = new Uint8Array(usable);                       // its own exact-size buffer, cheap to send
    out.set(data.subarray(0, usable));
    win.webContents.send('fuf:sysAudio', out);
  });
}));
ipcMain.on('fuf:sysAudioStop', ev => { if (win && ev.sender === win.webContents) stopSysAudio(); });

// ---------- storage folder ----------
// Where Fufcord keeps a lobby's chat, files and drawings when the user picks a folder (a drive
// or a NAS share). Only a folder chosen in the system's own folder dialog is ever used.
const { makeStore } = require('./store.js');
const storeCfg = () => path.join(app.getPath('userData'), 'fuf-store.json');
let storeRoot = '';
try { const c = JSON.parse(require('fs').readFileSync(storeCfg(), 'utf8')); if (c && typeof c.root === 'string') storeRoot = c.root; } catch (e) {}
const fufStore = makeStore(() => storeRoot);
function saveStoreRoot(r) { storeRoot = r || ''; try { require('fs').writeFileSync(storeCfg(), JSON.stringify({ root: storeRoot })); } catch (e) {} }
const storeInfo = async () => ({ root: storeRoot, base: fufStore.base(), ok: await fufStore.rootOk() });
ipcMain.handle('fuf:storeInfo', ev => fromApp(ev) ? storeInfo() : null);
ipcMain.handle('fuf:storePick', async ev => {
  if (!fromApp(ev)) return null;
  const r = await dialog.showOpenDialog(win, { title: 'Where should Fufcord keep its files?', buttonLabel: 'Use this folder', defaultPath: storeRoot || undefined, properties: ['openDirectory', 'createDirectory'] });
  if (r.canceled || !r.filePaths || !r.filePaths[0]) return null;
  saveStoreRoot(r.filePaths[0]);
  return storeInfo();
});
ipcMain.handle('fuf:storeClear', ev => { if (fromApp(ev)) saveStoreRoot(''); return true; });
ipcMain.handle('fuf:storeRead', (ev, rel) => fromApp(ev) ? fufStore.read(rel) : null);
ipcMain.handle('fuf:storeWrite', (ev, rel, bytes) => fromApp(ev) ? fufStore.write(rel, bytes) : 0);
ipcMain.handle('fuf:storeStat', (ev, rel) => fromApp(ev) ? fufStore.stat(rel) : 0);
ipcMain.handle('fuf:storeList', (ev, rel) => fromApp(ev) ? fufStore.list(rel) : []);
ipcMain.handle('fuf:storeDel', (ev, rel) => fromApp(ev) ? fufStore.del(rel) : false);
ipcMain.handle('fuf:storeDelDir', (ev, name) => fromApp(ev) ? fufStore.delDir(name) : false);
ipcMain.on('fuf:storeReveal', (ev, rel) => {
  if (!fromApp(ev)) return;
  const f = fufStore.resolve(String(rel || ''));
  if (!f) return;
  require('fs').stat(f, (err, st) => { if (err) return; if (st.isDirectory()) shell.openPath(f); else shell.showItemInFolder(f); });
});

// ---------- push to talk from any program ----------
// A tiny helper (fufkey.exe) watches the one key you picked and reports down / up.
let pttChild = null;
function stopPtt() { const c = pttChild; pttChild = null; if (c) { try { c.kill(); } catch (e) {} } }
ipcMain.on('fuf:pttWatch', (ev, vk) => {
  if (!win || ev.sender !== win.webContents || !fromApp(ev)) return;
  vk = Number(vk) | 0;
  stopPtt();
  if (process.platform !== 'win32' || vk < 1 || vk > 255) return;
  let child;
  try { child = spawn(path.join(process.resourcesPath, 'fufkey.exe'), [String(vk), String(process.pid)], { windowsHide: true, stdio: ['ignore', 'pipe', 'ignore'] }); }
  catch (e) { return; }
  pttChild = child;
  let buf = '';
  child.stdout.on('data', d => {
    buf += d.toString('latin1');
    const lines = buf.split(/\r?\n/); buf = lines.pop();
    for (const l of lines) if ((l === '1' || l === '0') && pttChild === child && win && !win.isDestroyed()) win.webContents.send('fuf:pttState', l === '1');
  });
  child.on('error', () => { if (pttChild === child) pttChild = null; });
  child.on('exit', () => { if (pttChild === child) { pttChild = null; if (win && !win.isDestroyed()) win.webContents.send('fuf:pttState', false); } });
});
ipcMain.on('fuf:pttStop', ev => { if (win && ev.sender === win.webContents) stopPtt(); });

app.on('will-quit', () => { stopSysAudio(); stopPtt(); globalShortcut.unregisterAll(); });
app.on('window-all-closed', () => app.quit());
