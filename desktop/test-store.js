// node desktop/test-store.js : checks the storage-folder code on whatever OS runs it
const fs = require('fs'), os = require('os'), path = require('path'), assert = require('assert');
const { makeStore } = require('./store.js');
(async () => {
  const root = fs.mkdtempSync(path.join(os.tmpdir(), 'fufstore-'));
  let cur = root;
  const s = makeStore(() => cur);
  assert.strictEqual(s.base(), path.join(root, 'Fufcord'));
  assert.strictEqual(await s.read('team/workspace.json'), null);
  assert.deepStrictEqual(await s.list('team/files'), []);
  assert.strictEqual(await s.stat('team/workspace.json'), 0);
  const m = await s.write('team/files/design doc~abc123.png', new Uint8Array([1, 2, 3, 250]));
  assert.ok(m > 0);
  const r = await s.read('team/files/design doc~abc123.png');
  assert.deepStrictEqual(Array.from(r.bytes), [1, 2, 3, 250]); assert.strictEqual(r.mtime, m);
  assert.strictEqual(await s.stat('team/files/design doc~abc123.png'), m);
  assert.deepStrictEqual(await s.list('team/files'), ['design doc~abc123.png']);
  assert.ok(fs.existsSync(path.join(root, 'Fufcord', 'team', 'files', 'design doc~abc123.png')));
  // nothing may escape the folder
  for (const bad of ['../x', 'team/../../x', '/etc/passwd', 'C:/x', 'team/..', 'a/b/c/d/e', '', 'team//x', 'team/x.', 'team\\..\\x', '..', 'team/nul:', 'a/b\0c']) {
    assert.strictEqual(s.resolve(bad), '', 'should refuse ' + JSON.stringify(bad));
    assert.strictEqual(await s.write(bad, new Uint8Array([1])), -2);
    assert.ok(!(await s.read(bad)));
  }
  assert.ok(!fs.existsSync(path.join(root, 'x')) && !fs.existsSync(path.join(path.dirname(root), 'x')));
  assert.strictEqual(await s.delDir('team/files'), false);          // only whole lobby folders
  assert.strictEqual(await s.del('team/files/design doc~abc123.png'), true);
  assert.deepStrictEqual(await s.list('team/files'), []);
  await s.write('team~0123456789abcdef/workspace.json', Buffer.from('{}'));
  assert.strictEqual(await s.delDir('team~0123456789abcdef'), true);
  // a link inside the folder that points outside must not be followed
  const outside = fs.mkdtempSync(path.join(os.tmpdir(), 'fufout-'));
  fs.writeFileSync(path.join(outside, 'secret.txt'), 'x');
  let linked = false;
  try { fs.symlinkSync(outside, path.join(root, 'Fufcord', 'sneaky'), 'junction'); linked = true; } catch (e) { console.log('(could not make a link here, skipping that check)'); }
  if (linked) {
    assert.strictEqual(await s.read('sneaky/secret.txt'), null);
    assert.strictEqual(await s.write('sneaky/new.txt', new Uint8Array([1])), -2);
    assert.ok(!fs.existsSync(path.join(outside, 'new.txt')));
    assert.strictEqual(await s.del('sneaky/secret.txt'), false);
    assert.strictEqual(await s.delDir('sneaky'), false);
    assert.ok(fs.existsSync(path.join(outside, 'secret.txt')));
  }
  fs.rmSync(outside, { recursive: true, force: true });
  // an oversized file is "can't use", never "no file"
  fs.mkdirSync(path.join(root, 'Fufcord', 'big'), { recursive: true });
  const fd = fs.openSync(path.join(root, 'Fufcord', 'big', 'workspace.json'), 'w'); fs.ftruncateSync(fd, 65 * 1024 * 1024); fs.closeSync(fd);
  assert.strictEqual(await s.read('big/workspace.json'), false);
  assert.strictEqual(await s.delDir('big'), true);
  assert.ok(!fs.existsSync(path.join(root, 'Fufcord', 'team~0123456789abcdef')));
  // a folder already called Fufcord is used as is
  cur = path.join(root, 'Fufcord'); assert.strictEqual(s.base(), cur);
  // unreachable folder (NAS switched off)
  cur = path.join(root, 'gone');
  assert.strictEqual(await s.read('team/workspace.json'), false);
  assert.strictEqual(await s.write('team/workspace.json', new Uint8Array([1])), 0);
  assert.strictEqual(await s.list('team/files'), null);
  assert.strictEqual(await s.stat('team/workspace.json'), -1);
  assert.ok(!fs.existsSync(cur), 'must not recreate a missing folder');
  cur = ''; assert.strictEqual(s.base(), ''); assert.ok((await s.write('team/a', new Uint8Array([1]))) <= 0);
  fs.rmSync(root, { recursive: true, force: true });
  console.log('STORE TEST PASS');
})().catch(e => { console.error('STORE TEST FAIL', e); process.exit(1); });
