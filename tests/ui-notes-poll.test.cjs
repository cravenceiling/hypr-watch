const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');
const source = readFileSync(path.join(__dirname, '../android/assets/app.js'), 'utf8');

function rig() {
  const state = { token: 'test', notes: [], notesEtag: '', notesKey: '', renderKey: '', refreshSeq: 0, writeSeq: 0 };
  const requests = [];
  const replies = [];
  const status = { watch: { state: 'connected' }, sync: {}, silent_notes_supported: true };
  let now = 120000;
  let renders = 0;
  let parses = 0;
  const context = vm.createContext({
    state, setTimeout, clearTimeout, Date: { now: () => now },
    setReachable() {}, hasNativeBridge: () => false, showAccess() {},
    view: { current: 'notes' }, renderNotes() { renders++; },
    renderWatch() {}, renderDevice() {}, renderSync() {}, syncEditorWithServer() {}, onFeatureStatus() {},
    async fetch(url, options) {
      requests.push({ url, ...options });
      if (url === '/api/status') return { status: 200, ok: true, json: async () => status };
      const reply = await replies.shift();
      if (reply instanceof Error) throw reply;
      return {
        status: reply.status, ok: reply.status === 200,
        headers: { get: () => reply.etag || '' },
        async json() { parses++; if (reply.parseError) throw new Error('Truncated JSON'); return { notes: reply.notes }; },
      };
    },
  });
  vm.runInContext(source.slice(source.indexOf('class ApiError'), source.indexOf('function report(')), context);
  vm.runInContext(source.slice(source.indexOf('async function refresh()'), source.indexOf('async function quietRefresh()')), context);
  return { state, status, setNow(value) { now = value; }, requests, replies, context, renders: () => renders, parses: () => parses, refresh: () => context.refresh() };
}

test('a 200 list supplies the validator, a 304 keeps the list and skips JSON parsing, an edit replaces it', async () => {
  const r = rig();
  const notes = [{ id: 'one', title: 'Milk' }];
  r.replies.push({ status: 200, etag: '"one"', notes });
  await r.refresh();
  assert.equal(r.requests[0].headers['If-None-Match'], undefined);
  assert.equal(r.state.notes, notes);
  r.replies.push({ status: 304 });
  await r.refresh();
  assert.equal(r.requests[2].headers['If-None-Match'], '"one"');
  assert.equal(r.state.notes, notes);
  assert.equal(r.parses(), 1);
  assert.equal(r.renders(), 1);
  r.replies.push({ status: 200, etag: '"two"', notes: [{ id: 'one', title: 'Bread' }] });
  await r.refresh();
  assert.equal(r.state.notes[0].title, 'Bread');
  assert.equal(r.state.notesEtag, '"two"');
  assert.equal(r.renders(), 2);
});

test('servers without an ETag keep working and an empty list can be revalidated', async () => {
  const r = rig();
  r.replies.push({ status: 200, notes: [] });
  await r.refresh();
  assert.equal(r.state.notesEtag, '');
  r.replies.push({ status: 200, etag: '"empty"', notes: [] });
  await r.refresh();
  r.replies.push({ status: 304 });
  await r.refresh();
  assert.equal(r.state.notes.length, 0);
  assert.equal(r.state.loaded, true);
});

test('an overtaken refresh cannot replace the list or its validator', async () => {
  const r = rig();
  let release;
  r.replies.push(new Promise(resolve => { release = resolve; }));
  const older = r.refresh();
  r.replies.push({ status: 200, etag: '"newer"', notes: [{ title: 'New' }] });
  await r.refresh();
  release({ status: 200, etag: '"older"', notes: [{ title: 'Old' }] });
  await older;
  assert.equal(r.state.notesEtag, '"newer"');
  assert.equal(r.state.notes[0].title, 'New');
});

test('a refresh overtaken by a write cannot advance its validator', async () => {
  const r = rig();
  let release;
  r.replies.push(new Promise(resolve => { release = resolve; }));
  const pending = r.refresh();
  r.state.writeSeq++;
  release({ status: 200, etag: '"old"', notes: [{ title: 'Old' }] });
  await pending;
  assert.equal(r.state.notesEtag, '');
  assert.equal(r.state.notes.length, 0);
});

test('a dropped connection preserves the list and validator for retry', async () => {
  const r = rig();
  const notes = [{ title: 'Milk' }];
  r.replies.push({ status: 200, etag: '"one"', notes });
  await r.refresh();
  r.replies.push(new Error('connection closed'));
  await assert.rejects(r.refresh());
  assert.equal(r.state.notes, notes);
  assert.equal(r.state.notesEtag, '"one"');
  r.replies.push({ status: 304 });
  await r.refresh();
  assert.equal(r.requests.at(-2).headers['If-None-Match'], '"one"');
});

test('a no-op sync write may change the validator without repainting the list', async () => {
  const r = rig();
  r.replies.push({ status: 200, etag: '"one"', notes: [{ title: 'Milk' }] });
  await r.refresh();
  r.replies.push({ status: 200, etag: '"two"', notes: [{ title: 'Milk' }] });
  await r.refresh();
  assert.equal(r.state.notesEtag, '"two"');
  assert.equal(r.renders(), 1);
});

test('a response cut off during JSON parsing cannot cache its new validator', async () => {
  const r = rig();
  const notes = [{ title: 'Milk' }];
  r.replies.push({ status: 200, etag: '"one"', notes });
  await r.refresh();
  r.replies.push({ status: 200, etag: '"two"', parseError: true });
  await assert.rejects(r.refresh());
  assert.equal(r.state.notes, notes);
  assert.equal(r.state.notesEtag, '"one"');
  r.replies.push({ status: 200, etag: '"two"', notes: [{ title: 'Bread' }] });
  await r.refresh();
  assert.equal(r.requests.at(-2).headers['If-None-Match'], '"one"');
  assert.equal(r.state.notes[0].title, 'Bread');
});

test('304 polls still repaint watch chips and relative times when their inputs change', async () => {
  const r = rig();
  r.replies.push({ status: 200, etag: '"one"', notes: [{ title: 'Milk' }] });
  await r.refresh();
  r.status.watch.state = 'disconnected';
  r.replies.push({ status: 304 });
  await r.refresh();
  assert.equal(r.renders(), 2);
  r.status.silent_notes_supported = false;
  r.replies.push({ status: 304 });
  await r.refresh();
  assert.equal(r.renders(), 3);
  r.setNow(180000);
  r.replies.push({ status: 304 });
  await r.refresh();
  assert.equal(r.renders(), 4);
});
