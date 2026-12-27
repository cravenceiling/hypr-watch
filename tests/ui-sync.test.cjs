const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

const source = readFileSync(path.join(__dirname, '../android/assets/app.js'), 'utf8');

function rig() {
  const nodes = new Map();
  const $ = (id) => {
    if (!nodes.has(id)) nodes.set(id, {
      hidden: true, dataset: {}, textContent: '', disabled: false,
      classList: { toggle() {} }, addEventListener() {}, setAttribute() {},
      querySelector() { return $(id + '-span'); },
    });
    return nodes.get(id);
  };
  const state = {
    token: 'test', reachable: true, busy: { sync: false },
    sync: { state: 'idle', running: false, last_success_at: 0 },
    status: { watch: { state: 'connected' }, health: { state: 'idle', ingest: { pending: 0 } } },
  };
  let now = 0;
  let timerId = 0;
  let statusCalls = 0;
  let settingsLoads = 0;
  const timers = new Map();
  const context = vm.createContext({
    $, state, document: { hidden: false }, window: {},
    view: { current: 'settings' }, health: { data: {}, loading: false },
    settings: { loaded: false, loading: false },
    isNum: Number.isFinite, relativeTime: () => 'just now',
    longDateFormat: { format: () => 'Dec 11, 2026' },
    canPoll: () => true, renderWatch() {}, showAccess() {},
    loadHealth() {}, quietRefresh() {},
    loadSettings() { settingsLoads++; },
    hasNativeBridge: () => false,
    setInterval(fn, ms) { const id = ++timerId; timers.set(id, { fn, at: now + ms, interval: ms }); return id; },
    setTimeout(fn, ms) { const id = ++timerId; timers.set(id, { fn, at: now + ms }); return id; },
    clearTimeout(id) { timers.delete(id); },
    async fetch(url) {
      if (url === '/api/status') statusCalls++;
      const data = url === '/api/status' ? { ...state.status, sync: state.sync } : {};
      return { status: 200, ok: true, json: async () => data };
    },
  });
  vm.runInContext(source.slice(source.indexOf('class ApiError'), source.indexOf('function report(')), context);
  vm.runInContext(source.slice(source.indexOf('function setReachable('), source.indexOf("$('retry').addEventListener")), context);
  vm.runInContext(source.slice(source.indexOf('function healthStatusInfo('), source.indexOf("$('range').addEventListener")), context);
  return {
    state, context, $, settingsLoads: () => settingsLoads, statusCalls: () => statusCalls,
    render() { context.renderSync(); },
    async advance(ms) {
      const end = now + ms;
      while (true) {
        const next = [...timers.entries()].filter(([, t]) => t.at <= end).sort((a, b) => a[1].at - b[1].at)[0];
        if (!next) break;
        const [id, timer] = next;
        now = timer.at;
        if (timer.interval) timer.at += timer.interval;
        else timers.delete(id);
        await timer.fn();
      }
      now = end;
    },
  };
}

test('sync progress keeps polling through live heart rate and pairing responses', async () => {
  const r = rig();
  r.state.sync = { state: 'health', running: true, message: 'Fetching health files: 2 of 8' };
  r.render();
  for (let i = 0; i < 12; i++) {
    r.context.setReachable(false);
    await r.context.api(i % 2 ? 'agents' : 'heart-rate/live');
    r.render();
    await r.advance(500);
  }
  assert.equal(r.statusCalls(), 6);
  assert.equal(r.settingsLoads(), 0);
});

test('automatic capture and processing appear in the shared control and get polled', async () => {
  const r = rig();
  r.state.status.health = { state: 'fetching', message: 'Fetching 2 of 8', ingest: { pending: 0 } };
  r.render();
  assert.equal(r.$('sync-title').textContent, 'Fetching 2 of 8');
  assert.equal(r.$('sync-now').disabled, true);
  await r.advance(1000);
  assert.equal(r.statusCalls(), 1);
  r.state.status.health = { state: 'idle', ingest: { running: true, pending: 3 } };
  r.render();
  assert.equal(r.$('sync-title').textContent, 'Processing health files');
  await r.advance(1000);
  assert.equal(r.statusCalls(), 2);
  r.state.status.health.ingest = { running: true, pending: 3, last_error: 'old error' };
  r.render();
  assert.equal(r.$('sync-title').textContent, 'Processing health files');
});

test('automatic errors, deferred files, skipped files and connection state stay visible', () => {
  const r = rig();
  r.state.status.health = {
    state: 'idle', last_error: 'Watch did not list health files', last_error_at: 20, last_success_at: 10,
    deferred: 3, skipped: ['1 health file on the watch is too large to fetch and was left there'],
    ingest: { pending: 1, last_error: 'disk full' },
  };
  r.render();
  assert.equal(r.$('sync-control').dataset.state, 'error');
  assert.match(r.$('sync-detail').textContent, /Last sync failed: Watch did not list health files/);
  assert.match(r.$('sync-detail').textContent, /Couldn't process some synced data: disk full/);
  assert.match(r.$('sync-detail').textContent, /3 files were left for the next sync/);
  assert.match(r.$('sync-detail').textContent, /too large to fetch and was left there/);
  assert.equal(r.$('sync-now').disabled, false);
  r.state.status.watch.state = 'connecting';
  r.render();
  assert.equal(r.$('sync-title').textContent, 'Connecting to watch…');
  r.state.status.watch.state = 'disconnected';
  r.render();
  assert.equal(r.$('sync-title').textContent, 'Watch not connected');
  assert.match(r.$('sync-detail').textContent, /disk full/);
});

test('an automatic success clears stale capture errors from the display', () => {
  const r = rig();
  r.state.status.health = { state: 'idle', last_error: 'old error', last_error_at: 10, last_success_at: 20, ingest: { pending: 0, last_error: 'old ingest error' } };
  r.render();
  assert.equal(r.$('sync-title').textContent, 'Health synced just now');
  assert.equal(r.$('sync-control').dataset.state, 'ok');
  assert.doesNotMatch(r.$('sync-detail').textContent, /old error|old ingest error/);
});


test('a failed user sync displays its health failure once', () => {
  const r = rig();
  const error = 'Watch stopped sending health files; synced 1 of 8';
  r.state.sync = { state: 'failed', running: false, error };
  r.state.status.health = { state: 'idle', last_error: error, last_error_at: 20, ingest: { pending: 0 } };
  r.render();
  assert.equal(r.$('sync-detail').textContent, error);
});

test('pending files without an active worker do not keep polling every second', async () => {
  const r = rig();
  for (const ingest of [{ pending: 3 }, { pending: 3, last_error: 'disk full' }]) {
    r.state.status.health = { state: 'idle', ingest };
    r.render();
    assert.equal(r.$('sync-now').disabled, false);
    await r.advance(5000);
    assert.equal(r.statusCalls(), 0);
  }
  r.state.status.health.ingest.running = true;
  await r.advance(1000);
  assert.equal(r.statusCalls(), 1);
  r.state.status.health.ingest.running = false;
  await r.advance(3000);
  assert.equal(r.statusCalls(), 1);
});

test('a Health load that starts a capture of today follows it and reloads once it ends', async () => {
  const r = rig();
  const server = { watch: { state: 'connected' }, health: { state: 'idle', ingest: { pending: 0 } } };
  let reads = 0;
  let statusCalls = 0;
  r.context.fetch = async (url) => {
    let data = {};
    if (url === '/api/status') {
      statusCalls++;
      data = { ...JSON.parse(JSON.stringify(server)), sync: r.state.sync };
    } else if (url.startsWith('/api/health/days')) {
      // The phone starts a capture of today's files for the first read only; its guard skips the reload's.
      if (++reads === 1) server.health.state = 'listing';
    }
    return { status: 200, ok: true, json: async () => data };
  };
  Object.assign(r.context, { rangeDates: () => ['2026-12-25', '2026-12-26'], seriesBucket: () => 15, renderHealth() {} });
  Object.assign(r.context.health, { seq: 0, range: 2, data: null });
  r.context.view.current = 'health';
  vm.runInContext(source.slice(source.indexOf('async function loadHealth('), source.indexOf('function renderHealth(')), r.context);
  const settle = () => new Promise((resolve) => setImmediate(resolve));

  await r.context.loadHealth();
  await settle();
  assert.equal(r.state.status.health.state, 'listing', 'the load reads the status and sees the capture it started');
  server.health.state = 'idle';
  await r.advance(1000);
  await settle();
  assert.equal(reads, 2, 'the end of that capture reloads Health once');
  const calls = statusCalls;
  await r.advance(30000);
  await settle();
  assert.equal(reads, 2, 'the reload starts no capture, so nothing reloads again');
  assert.equal(statusCalls, calls, 'and the 1 s poll stops');
});
