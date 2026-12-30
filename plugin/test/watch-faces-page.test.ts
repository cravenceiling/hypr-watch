import assert from 'node:assert/strict';
import { readFileSync } from 'node:fs';
import { test } from 'node:test';
import { createContext, runInContext } from 'node:vm';

const source = readFileSync(new URL('../../android/assets/app.js', import.meta.url), 'utf8');
const section = source.slice(source.indexOf('/* ---------- Settings: watch faces'), source.indexOf('/* ---------- Settings: editable lists'));
// Every stub settles at once, so one macrotask turn drains the preview queue.
const idle = () => new Promise((resolve) => setImmediate(resolve));

class Element {
  id = '';
  open = false;
  hidden = false;
  isConnected = true;
  textContent = '';
  className = '';
  dataset: Record<string, string> = {};
  style: Record<string, string> = {};
  children: Element[] = [];
  listeners = new Map<string, () => void>();
  classList = { contains: () => false, toggle: () => {}, add: () => {}, remove: () => {} };
  append(...nodes: Element[]) { this.children.push(...nodes); }
  replaceChildren(...nodes: Element[]) { this.children = nodes; }
  after() {}
  setAttribute() {}
  removeAttribute() {}
  addEventListener(name: string, listener: () => void) { this.listeners.set(name, listener); }
  getContext() { return { drawImage() {} }; }
  querySelector(selector: string): Element | undefined {
    // showView moves the shared sync control under the view's header.
    if (selector.startsWith(':scope > .top')) return new Element();
    for (const child of this.children) {
      if (child.className.split(' ').includes(selector.slice(1))) return child;
      const nested = child.querySelector(selector);
      if (nested) return nested;
    }
    return undefined;
  }
}

function page(overrides: Record<string, unknown> = {}) {
  const nodes = new Map<string, Element>();
  const get = (id: string) => {
    if (!nodes.has(id)) nodes.set(id, Object.assign(new Element(), { id }));
    return nodes.get(id)!;
  };
  const requests: string[] = [];
  const previews: string[] = [];
  const status: { install: null | Record<string, unknown> } = { install: null };
  const timers = new Map<number, { callback: () => void; ms: number }>();
  let timerId = 0;
  const context = createContext({
    $: get, view: { current: 'notes', scroll: {} }, state: { token: 'test' },
    featureStatus: (key: string) => key === 'watch_faces' ? status : null,
    watchConnected: () => true, linkState: () => 'connected',
    document: { createElement: () => new Element(), createTextNode: () => new Element(), hidden: false, documentElement: { dataset: {} }, querySelectorAll: () => [] },
    element: (_tag: string, className = '') => Object.assign(new Element(), { className }), svgIcon: () => new Element(),
    window: { addEventListener() {}, scrollTo() {} },
    VIEW_PANES: {}, hideChartTips() {}, scheduleNotifPoll() {}, syncLiveHeartRate() {}, loadSettings() {},
    setNote() {}, setSummary() {}, clearTimeout: (id: number) => timers.delete(id),
    setTimeout: (callback: () => void, ms: number) => { timers.set(++timerId, { callback, ms }); return timerId; },
    createImageBitmap: async () => ({}), errorText: (error: Error) => error.message,
    sentence: (value: string) => value, isNum: (value: unknown) => typeof value === 'number',
    api: async (path: string) => {
      requests.push(path);
      return path.startsWith('watch-faces/catalog')
        ? { faces: [], page: 1, has_more: false }
        : { faces: [{ id: '999', name: 'Built in', active: true }], supported: true };
    },
    fetch: async (path: string) => {
      previews.push(path);
      return { ok: false, json: async () => ({ error: 'This watch face is not in the catalog' }) };
    },
    ...overrides,
  });
  runInContext(section, context);
  runInContext(source.slice(source.indexOf('function showView('), source.indexOf('\nfunction goToView(')), context);
  const run = (code: string) => runInContext(code, context);
  return { get, run, requests, previews, status, timers };
}

test('installed previews and catalog stay idle until Watch faces opens; misses last for the session', async () => {
  const { get, run, requests, previews } = page();
  await run('loadFaces()');
  await idle();
  await run('loadFaceCatalog()');
  assert.deepEqual(previews, []);
  assert.deepEqual(requests, ['watch-faces']);

  run("view.current = 'settings'; renderFaces()");
  await idle();
  assert.deepEqual(previews, []);
  get('sec-faces').open = true;
  get('sec-faces').listeners.get('toggle')!();
  await idle();
  assert.equal(previews.length, 1);
  assert.ok(requests.some(path => path.startsWith('watch-faces/catalog?')));
  run('renderFaces()');
  await idle();
  assert.equal(previews.length, 1);

  get('sec-faces').open = false;
  run("faceBitmaps.clear(); renderFaces()");
  await idle();
  assert.equal(previews.length, 1);
});

test('desktop layout leaves Watch faces closed until explicitly opened', () => {
  const face = Object.assign(new Element(), { id: 'sec-faces' });
  const other = Object.assign(new Element(), { id: 'sec-other' });
  const summaries = new Map([[face, {}], [other, {}]]);
  const folds = [face, other].map(fold => Object.assign(fold, { querySelector: () => summaries.get(fold) }));
  const context = createContext({ document: { querySelectorAll: () => folds }, foldMemory: () => ({}), isMobile: () => false });
  const apply = source.slice(source.indexOf('function applyFolds()'), source.indexOf("\ndocument.querySelectorAll('details.fold').forEach"));
  runInContext(apply + '\napplyFolds()', context);
  assert.equal(face.open, false);
  assert.equal(other.open, true);
});

test('job ownership survives the download handoff even when the first upload poll is terminal', () => {
  const { run, status, get } = page();
  run("faceInstall.watched = 'job-123'; faceInstall.lastState = 'job-123:downloading'; loadFaces = () => {}; faceCatalog.selected = {id: '123'}");
  status.install = { job_id: 'job-123', started_at: 200, id: '123', name: 'Example', state: 'done', verified: true, active: true };
  run('renderFaceInstall()');
  assert.equal(get('face-result').children.length, 2);
  assert.equal(get('face-detail-status').textContent, 'Installed on your watch');
  status.install = { job_id: 'job-124', id: '124', state: 'failed', error: 'failed' };
  run('renderCatalogInstall()');
  assert.equal(get('face-detail-status').textContent, '');
  run('renderFaceInstall()');
  assert.equal(get('face-result').children.length, 0);
});

test('catalog install POST errors survive finally and status polls until the shown job changes', async () => {
  for (const error of [
    { status: 409, message: 'This face is already installed' },
    { status: 504, message: 'The watch took too long to answer' },
    { status: 503, message: 'Watch is not connected' },
  ]) {
    for (const previousId of [null, '123', '999']) {
      const { run, get, status } = page({ api: async () => { throw Object.assign(new Error(error.message), { status: error.status }); } });
      if (previousId) status.install = { job_id: 'old-job', id: previousId, state: 'done' };
      run("faceCatalog.selected = {id: '123'}; renderCatalogInstall()");
      await get('face-detail-install').listeners.get('click')!();
      assert.equal(get('face-detail-status').textContent, error.message);
      run('renderCatalogInstall()');
      assert.equal(get('face-detail-status').textContent, error.message);
      status.install = { job_id: 'new-job', id: '123', state: 'downloading', percent: 10 };
      run('renderCatalogInstall()');
      assert.equal(get('face-detail-status').textContent, 'Downloading… 10%');
    }
  }
});

test('catalog cards resume skipped previews when Settings or Watch faces reopens', async () => {
  for (const hidden of ['settings', 'fold']) {
    let requests = 0;
    const { get, run } = page({ fetch: async () => { requests++; return { ok: true, blob: async () => ({}) }; } });
    get('sec-faces').open = true;
    run("view.current = 'settings'; faceCatalog.page = 1; faceCatalog.items = [{id: '123', name: 'Example', size: 1000}]; renderFaceCatalog()");
    const card = get('catalog-list').children[0];
    if (hidden === 'settings') run("view.current = 'notes'");
    else get('sec-faces').open = false;
    await idle();
    assert.equal(requests, 0);
    if (hidden === 'settings') run("showView('settings')");
    else {
      get('sec-faces').open = true;
      get('sec-faces').listeners.get('toggle')!();
    }
    await idle();
    assert.equal(requests, 1);
    assert.equal(get('catalog-list').children[0], card);
    assert.equal(card.querySelector('.face-preview')!.children[1].hidden, false);
  }
});

test('transient preview failures retry with backoff and stop after three retries', async () => {
  for (const recovers of [false, true]) {
    let requests = 0;
    const { get, run, timers } = page({ fetch: async () => {
      requests++;
      return { ok: recovers && requests === 4, status: requests % 2 ? 409 : 503, json: async () => ({ error: 'Try again' }), blob: async () => ({}) };
    } });
    get('sec-faces').open = true;
    run("view.current = 'settings'; faceCatalog.items = [{id: '123', name: 'Example', size: 1000}]; renderFaceCatalog()");
    await idle();
    for (const ms of [1000, 2000, 4000]) {
      assert.equal(timers.size, 1);
      const [id, timer] = [...timers][0];
      assert.equal(timer.ms, ms);
      run('renderFaceCatalog()');
      await idle();
      assert.equal(timers.size, 1);
      timers.delete(id);
      timer.callback();
      await idle();
    }
    assert.equal(requests, 4);
    assert.equal(timers.size, 0);
    run('renderFaceCatalog()');
    await idle();
    assert.equal(requests, 4);
    const canvas = get('catalog-list').children[0].querySelector('.face-preview')!.children[1];
    assert.equal(canvas.hidden, !recovers);
  }
});

test('preview retries pause when hidden and resume without resetting the attempt count', async () => {
  let requests = 0;
  const { get, run, timers } = page({ fetch: async () => {
    requests++;
    return { ok: false, status: 503, json: async () => ({ error: 'Try again' }) };
  } });
  get('sec-faces').open = true;
  run("view.current = 'settings'; faceCatalog.items = [{id: '123', name: 'Example', size: 1000}]; renderFaceCatalog()");
  await idle();
  run("view.current = 'notes'");
  const [id, timer] = [...timers][0];
  timers.delete(id);
  timer.callback();
  await idle();
  assert.equal(requests, 1);
  assert.equal(timers.size, 0);
  run("showView('settings')");
  await idle();
  assert.equal(requests, 2);
  assert.equal([...timers.values()][0].ms, 2000);
});

test('catalog previews load two at a time in order, and a 409 retries without blocking the rest', async () => {
  const fetches: { path: string; resolve: (response: unknown) => void }[] = [];
  const { get, run, timers } = page({ fetch: (path: string) => new Promise((resolve) => fetches.push({ path, resolve })) });
  const ok = { ok: true, status: 200, blob: async () => ({}) };
  get('sec-faces').open = true;
  run("view.current = 'settings'; faceCatalog.items = [1, 2, 3, 4, 5].map((id) => ({id: String(id), name: 'Face ' + id, size: 1000})); renderFaceCatalog()");
  await idle();
  assert.deepEqual(fetches.map((f) => f.path), ['/api/watch-faces/catalog/1/preview/0', '/api/watch-faces/catalog/2/preview/0']);
  fetches[1].resolve({ ok: false, status: 409, json: async () => ({ error: 'Another preview is loading; try again' }) });
  await idle();
  assert.equal(fetches.length, 3);
  assert.equal(fetches[2].path, '/api/watch-faces/catalog/3/preview/0');
  assert.deepEqual([...timers.values()].map((t) => t.ms), [1000]);
  for (const f of [fetches[0], fetches[2]]) f.resolve(ok);
  await idle();
  assert.deepEqual(fetches.slice(3).map((f) => f.path), ['/api/watch-faces/catalog/4/preview/0', '/api/watch-faces/catalog/5/preview/0']);
  for (const f of fetches.slice(3)) f.resolve(ok);
  const [id, timer] = [...timers][0];
  timers.delete(id);
  timer.callback();
  await idle();
  assert.equal(fetches[5].path, '/api/watch-faces/catalog/2/preview/0');
  fetches[5].resolve(ok);
  await idle();
  assert.equal(fetches.length, 6);
  assert.deepEqual(get('catalog-list').children.map((card) => card.querySelector('.face-preview')!.children[1].hidden), [false, false, false, false, false]);
});
