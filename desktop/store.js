// Fufcord's storage folder: plain files in a folder the user picked (a drive or a NAS share).
// Every path the page asks for is checked here so it can never leave that folder.
const fs = require('fs');
const fsp = fs.promises;
const path = require('path');

const SEG = /^[A-Za-z0-9._~ -]{1,140}$/;
const MAX = 64 * 1024 * 1024;

function makeStore(getRoot) {
  const base = () => { const r = getRoot(); return r ? (path.basename(r).toLowerCase() === 'fufcord' ? r : path.join(r, 'Fufcord')) : ''; };
  function resolve(rel, maxSegs) {
    const b = base();
    if (!b || typeof rel !== 'string' || rel.length > 400) return '';
    const segs = rel.split('/');
    if (!segs.length || segs.length > (maxSegs || 4)) return '';
    for (const s of segs) if (!SEG.test(s) || s === '.' || s === '..' || /[. ]$/.test(s) || /^ /.test(s)) return '';
    const full = path.join(b, ...segs), back = path.relative(b, full);
    if (!back || back.startsWith('..') || path.isAbsolute(back)) return '';
    return full;
  }
  const rootOk = async () => { const r = getRoot(); if (!r) return false; try { return (await fsp.stat(r)).isDirectory(); } catch (e) { return false; } };
  return {
    base, resolve, rootOk,
    // -> { bytes, mtime } | null (no such file) | false (folder unreachable)
    async read(rel) {
      const f = resolve(rel); if (!f) return null;
      try {
        const st = await fsp.stat(f);
        if (!st.isFile() || st.size > MAX) return null;
        return { bytes: await fsp.readFile(f), mtime: Math.round(st.mtimeMs) || 1 };
      } catch (e) { return (await rootOk()) ? null : false; }
    },
    // -> modified time, or 0 if it didn't save
    async write(rel, bytes) {
      const f = resolve(rel);
      if (!f || !bytes || bytes.length > MAX || !(await rootOk())) return 0;
      const tmp = f + '.part';
      try {
        await fsp.mkdir(path.dirname(f), { recursive: true });
        await fsp.writeFile(tmp, Buffer.from(bytes));
        await fsp.rename(tmp, f);
        return Math.round((await fsp.stat(f)).mtimeMs) || 1;
      } catch (e) { try { await fsp.unlink(tmp); } catch (e2) {} return 0; }
    },
    // -> modified time | 0 (no such file) | -1 (folder unreachable)
    async stat(rel) {
      const f = resolve(rel); if (!f) return 0;
      try { const st = await fsp.stat(f); return st.isFile() ? (Math.round(st.mtimeMs) || 1) : 0; }
      catch (e) { return (await rootOk()) ? 0 : -1; }
    },
    // -> file names | null (folder unreachable)
    async list(rel) {
      const f = resolve(rel); if (!f) return [];
      try { return (await fsp.readdir(f, { withFileTypes: true })).filter(e => e.isFile() && !e.name.endsWith('.part')).map(e => e.name); }
      catch (e) { return (await rootOk()) ? [] : null; }
    },
    async del(rel) { const f = resolve(rel); if (!f) return false; try { await fsp.unlink(f); return true; } catch (e) { return false; } },
    // removes one lobby's folder (a single name directly inside the Fufcord folder)
    async delDir(name) { const f = resolve(name, 1); if (!f) return false; try { await fsp.rm(f, { recursive: true, force: true }); return true; } catch (e) { return false; } }
  };
}
module.exports = { makeStore };
