const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

const source = readFileSync(path.join(__dirname, '../android/assets/app.js'), 'utf8');

function rig() {
  const nodes = new Map();
  const listeners = new Map();
  const $ = (id) => {
    if (!nodes.has(id)) nodes.set(id, {
      hidden: true, dataset: {}, textContent: '', disabled: false, attributes: {},
      classList: { toggle() {}, contains() { return false; } }, addEventListener() {},
      setAttribute(key, value) { this.attributes[key] = value; }, after() {},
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
  let holdHealth = false;
  const requests = [];
  const pending = [];
  const timers = new Map();
  const entries = [null];
  let entry = 0;
  const history = {
    get state() { return entries[entry]; },
    pushState(value) { entries.splice(++entry, entries.length, value); },
    replaceState(value) { entries[entry] = value; },
    back() { this.go(-1); },
    go(delta) {
      entry += delta;
      for (const fn of listeners.get('popstate') || []) fn();
    },
  };
  const context = vm.createContext({
    $, state, history,
    document: { hidden: false, documentElement: { dataset: {} }, querySelectorAll: () => [] },
    window: { scrollY: 0, scrollTo() {}, addEventListener(name, fn) {
      if (!listeners.has(name)) listeners.set(name, []);
      listeners.get(name).push(fn);
    } },
    view: { current: 'settings', scroll: {}, pending: null },
    health: { data: {}, loading: false, seq: 0, range: 7 },
    editor: $('editor'),
    settings: { loaded: false, loading: false },
    isNum: Number.isFinite, relativeTime: () => 'just now',
    longDateFormat: { format: () => 'Dec 11, 2026' },
    canPoll: () => true, renderWatch() {}, showAccess() {},
    quietRefresh() {}, renderHealth() {}, renderFaceCatalog() {},
    hideChartTips() {}, scheduleNotifPoll() {}, syncLiveHeartRate() {},
    isMobile: () => false,
    rangeDates: (days) => Array.from({ length: days }, (_, i) => new Date(Date.UTC(2026, 11, 27 - days + i)).toISOString().slice(0, 10)),
    SERIES_POINT_BUDGET: 1500, SERIES_POINT_CAP: 40000,
    loadSettings() { settingsLoads++; },
    hasNativeBridge: () => false,
    setInterval(fn, ms) { const id = ++timerId; timers.set(id, { fn, at: now + ms, interval: ms }); return id; },
    setTimeout(fn, ms) { const id = ++timerId; timers.set(id, { fn, at: now + ms }); return id; },
    clearTimeout(id) { timers.delete(id); },
    async fetch(url) {
      requests.push(url);
      if (url === '/api/status') statusCalls++;
      if (holdHealth && url.startsWith('/api/health/')) {
        return new Promise((resolve) => pending.push({ url, resolve }));
      }
      const data = url === '/api/status' ? { ...state.status, sync: state.sync } : {};
      return { status: 200, ok: true, json: async () => data };
    },
  });
  vm.runInContext(source.slice(source.indexOf('class ApiError'), source.indexOf('function report(')), context);
  vm.runInContext(source.slice(source.indexOf('function setReachable('), source.indexOf("$('retry').addEventListener")), context);
  vm.runInContext(source.slice(source.indexOf('function healthStatusInfo('), source.indexOf("$('range').addEventListener")), context);
  vm.runInContext(source.slice(source.indexOf('const VIEWS'), source.indexOf('const view =')), context);
  vm.runInContext(source.slice(source.indexOf('function viewFromHistory('), source.indexOf('/* ---------- Formatting')), context);
  vm.runInContext(source.slice(source.indexOf('function seriesBucket('), source.indexOf('function renderHealth(')), context);
  return {
    state, context, $, settingsLoads: () => settingsLoads, statusCalls: () => statusCalls,
    requests, pending, history,
    holdHealth() { holdHealth = true; },
    async settle(batch, value = {}) {
      for (const request of batch) request.resolve({ status: 200, ok: true, json: async () => value });
      await new Promise(setImmediate);
    },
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

test('each Health navigation loads the six routes once', async () => {
  const r = rig();
  r.context.view.current = 'notes';
  r.context.health.data = null;
  r.context.goToView('health');
  await new Promise(setImmediate);
  // A load also reads /api/status afterwards to follow any capture of today it started.
  const healthRoutes = () => r.requests.filter((url) => url.startsWith('/api/health/'));
  const routes = [
    '/api/health/days?from=2026-12-20&to=2026-12-26',
    '/api/health/series?metric=heart_rate&bucket=15&from=2026-12-20&to=2026-12-26',
    '/api/health/sleep?from=2026-12-20&to=2026-12-26',
    '/api/health/workouts?from=2026-12-20&to=2026-12-26',
    '/api/health/profile',
    '/api/health/sleep/scores?from=2026-12-20&to=2026-12-26',
  ];
  assert.deepEqual(healthRoutes(), routes);
  r.requests.length = 0;
  r.context.goToView('notes');
  r.context.goToView('health');
  await new Promise(setImmediate);
  assert.deepEqual(healthRoutes(), routes);
});

test('returning to Health starts a new load while an earlier one is still stuck', async () => {
  const r = rig();
  r.holdHealth();
  r.context.view.current = 'notes';
  r.context.health.data = null;
  r.context.goToView('health');
  r.context.goToView('notes');
  r.context.goToView('health');
  await new Promise(setImmediate);
  assert.equal(r.requests.filter((url) => url.startsWith('/api/health/')).length, 12);
});

test('leaving sleep for Settings skips Health and preserves Back to Notes', () => {
  const r = rig();
  r.context.view.current = 'sleep';
  r.history.pushState({ view: 'health' });
  r.history.pushState({ view: 'sleep', date: '2026-12-26' });
  r.context.goToView('settings');
  assert.equal(r.context.view.current, 'settings');
  assert.equal(r.settingsLoads(), 1);
  assert.deepEqual(r.requests, []);
  assert.equal(r.history.state.view, 'settings');
  r.history.back();
  assert.equal(r.context.view.current, 'notes');
});

test('a newer range wins when the previous Health request finishes last', async () => {
  const r = rig();
  r.holdHealth();
  const old = r.context.loadHealth();
  r.context.health.range = 90;
  const current = r.context.loadHealth();
  await r.settle(r.pending.slice(6), { marker: 'current' });
  await current;
  assert.equal(r.context.health.data.dates.length, 90);
  assert.equal(r.context.health.data.days.value.marker, 'current');
  await r.settle(r.pending.slice(0, 6), { marker: 'old' });
  await old;
  assert.equal(r.context.health.data.dates.length, 90);
  assert.equal(r.context.health.data.days.value.marker, 'current');
  assert.equal(r.context.health.loading, false);
  assert.equal(r.$('health-body').attributes['aria-busy'], 'false');
});

test('finishing health processing refreshes even while an older load is pending', async () => {
  const r = rig();
  r.context.view.current = 'health';
  r.holdHealth();
  const old = r.context.loadHealth();
  r.state.status.health.ingest = { running: true, pending: 1 };
  r.render();
  r.state.status.health.ingest = { running: false, pending: 0 };
  r.render();
  assert.equal(r.requests.length, 12);
  await r.settle(r.pending.slice(6), { marker: 'after sync' });
  await r.settle(r.pending.slice(0, 6), { marker: 'before sync' });
  await old;
  assert.equal(r.context.health.data.days.value.marker, 'after sync');
});
