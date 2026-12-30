const { test } = require('node:test');
const assert = require('node:assert/strict');
const { readFileSync } = require('node:fs');
const vm = require('node:vm');
const path = require('node:path');

const source = readFileSync(path.join(__dirname, '../android/assets/app.js'), 'utf8');
const slice = (from, to) => source.slice(source.indexOf(from), source.indexOf(to));

// Just enough DOM for the note list: elements, text nodes, attributes, and child order.
class Node {
  constructor(tag) {
    this.tagName = tag;
    this.childNodes = [];
    this.parentNode = null;
    this.dataset = {};
    this.attributes = new Map();
    this.style = { paddingBottom: '' };
  }
  get firstChild() { return this.childNodes[0] || null; }
  get nextSibling() {
    const siblings = this.parentNode ? this.parentNode.childNodes : [];
    return siblings[siblings.indexOf(this) + 1] || null;
  }
  get textContent() { return this.tagName === '#text' ? this.data : this.childNodes.map((n) => n.textContent).join(''); }
  set textContent(text) { this.childNodes.forEach((n) => (n.parentNode = null)); this.childNodes = []; this.append(new Text(text)); }
  append(...nodes) { for (const n of nodes) this.insertBefore(n, null); }
  insertBefore(node, ref) {
    if (node.parentNode) node.remove();
    node.parentNode = this;
    this.childNodes.splice(ref ? this.childNodes.indexOf(ref) : this.childNodes.length, 0, node);
  }
  remove() { this.parentNode.childNodes.splice(this.parentNode.childNodes.indexOf(this), 1); this.parentNode = null; }
  setAttribute(name, value) { this.attributes.set(name, String(value)); }
  hasAttribute(name) { return this.attributes.has(name); }
  removeAttribute(name) { this.attributes.delete(name); }
  addEventListener() {}
  querySelector(selector) {
    for (const child of this.childNodes) {
      if (child.tagName === '#text') continue;
      if (selector.startsWith('.') ? (child.className || '').split(' ').includes(selector.slice(1)) : child.tagName === selector) return child;
      const found = child.querySelector(selector);
      if (found) return found;
    }
    return null;
  }
}
class Text extends Node {
  constructor(data) { super('#text'); this.data = String(data); }
}

function html(node) {
  if (node.tagName === '#text') return node.data;
  const props = ['className', 'type', 'dir', 'title', 'dateTime'].filter((k) => node[k]).map((k) => `${k}="${node[k]}"`);
  const data = Object.entries(node.dataset).map(([k, v]) => `data-${k}="${v}"`);
  const attrs = [...node.attributes].sort().map(([k, v]) => `${k}="${v}"`);
  const style = node.style.paddingBottom ? [`style:padding-bottom="${node.style.paddingBottom}"`] : [];
  return `<${node.tagName} ${[...props, ...data, ...attrs, ...style].join(' ')}>${node.childNodes.map(html).join('')}</${node.tagName}>`;
}

const NOW = Date.UTC(2026, 5, 15, 12, 0);
const note = (n, fields = {}) => ({
  id: 'id-' + n, title: 'Note ' + n, body: 'Body of note ' + n, watch_title: '', watch_fingerprint: null,
  watch_state: null, done: false, watch_enabled: false, updated_at: NOW - n * 60_000, watch_id: null, ...fields,
});

function rig(notes, { doneOpen = false } = {}) {
  const ids = new Map();
  const $ = (id) => {
    if (!ids.has(id)) ids.set(id, Object.assign(new Node('div'), { value: '', hidden: false, open: false }));
    return ids.get(id);
  };
  // The list starts with loading skeletons and the whitespace between them, as in index.html.
  $('notes').append(new Text('\n  '), Object.assign(new Node('li'), { className: 'skeleton' }), new Text('\n'));
  const clock = { now: NOW };
  // Chunk timers run only when a test flushes them, so a test can act between chunks.
  const timers = new Map();
  let timerId = 0;
  const state = { notes, selectedId: null, status: { watch: { state: 'connected' }, silent_notes_supported: true } };
  const context = vm.createContext({
    $, state, navigator: { language: 'en-US' }, Intl, isMobile: () => false,
    storage: { get: () => (doneOpen ? '1' : '') }, DONE_OPEN_KEY: 'done-open', CSS: { escape: (s) => s },
    setTimeout: (fn) => { timers.set(++timerId, fn); return timerId; },
    clearTimeout: (id) => timers.delete(id),
    Date: class extends Date { constructor(...a) { super(...(a.length ? a : [clock.now])); } static now() { return clock.now; } },
    document: {
      activeElement: null, querySelector: () => null,
      createElement: (tag) => new Node(tag), createElementNS: (ns, tag) => new Node(tag), createTextNode: (t) => new Text(t),
    },
  });
  vm.runInContext(slice('function watchConnected(', '/* ---------- Note list'), context);
  vm.runInContext(slice('function svgIcon(', "$('search').addEventListener('input', renderNotes);"), context);
  const list = (id) => $(id).childNodes;
  const step = () => {
    const [id, fn] = timers.entries().next().value;
    timers.delete(id);
    fn();
  };
  const flush = () => { while (timers.size) step(); };
  return {
    state, clock, context, list, $,
    // render and search finish the chunked build; start and step leave it partway.
    render() { context.renderNotes(); flush(); },
    search(text) { $('search').value = text; context.renderNotes(); flush(); },
    start() { context.renderNotes(); },
    step, flush,
    // What one render building every card at once shows.
    oneShot(id) {
      const query = $('search').value.trim().toLocaleLowerCase();
      const shown = state.notes.filter((n) => n.done === (id === 'done-notes'))
        .filter((n) => !query || [n.title, n.body, n.watch_title].join('\n').toLocaleLowerCase().includes(query));
      return shown.map((n) => html(context.noteItem(n, context.watchInfo(n)))).join('');
    },
    padding(id) { return $(id).style.paddingBottom; },
    // What the old renderer built: a fresh card for every shown note.
    fresh(id) { return list(id).map((n) => html(context.noteItem(state.notes.find((x) => x.id === n.dataset.id), context.watchInfo(state.notes.find((x) => x.id === n.dataset.id))))).join(''); },
    shown(id) { return list(id).map((n) => n.dataset.id).join(' '); },
    html(id) { return list(id).map(html).join(''); },
    count: () => $('count').textContent,
  };
}

test('kept cards match freshly built ones through edits, searches, selection, deletes and clock ticks', () => {
  const r = rig([note(1), note(2, { watch_enabled: true }), note(3), note(4, { done: true }), note(5, { body: '' })]);
  r.render();
  assert.equal(r.shown('notes'), 'id-1 id-2 id-3 id-5');
  assert.equal(r.shown('done-notes'), 'id-4');
  assert.equal(r.list('notes').every((n) => n.className.startsWith('note')), true, 'skeletons and whitespace are gone');
  const first = r.list('notes').slice();

  r.search('note 3');
  assert.equal(r.shown('notes'), 'id-3');
  assert.equal(r.count(), '1 of 4');
  assert.equal(r.list('notes')[0], first[2], 'search reuses the card');
  r.search('');
  assert.deepEqual(r.list('notes'), first, 'clearing the search puts the same cards back');

  r.state.selectedId = 'id-2';
  r.render();
  assert.equal(r.list('notes')[1], first[1]);
  assert.equal(r.list('notes')[1].querySelector('.note-open').attributes.get('aria-current'), 'true');
  r.state.selectedId = 'id-3';
  r.render();
  assert.equal(r.list('notes')[1].querySelector('.note-open').hasAttribute('aria-current'), false);
  assert.equal(r.html('notes'), r.fresh('notes'));

  r.state.status = { watch: { state: 'disconnected' }, silent_notes_supported: true };
  r.render();
  assert.equal(r.list('notes')[1].querySelector('.chip').textContent, 'Waiting for watch');
  assert.notEqual(r.list('notes')[1], first[1], 'a chip change rebuilds that card');
  assert.equal(r.list('notes')[0], first[0], 'and only that card');

  r.state.notes = [note(3, { title: 'Edited', updated_at: NOW }), note(1), note(2, { watch_enabled: true }), note(4, { done: true })];
  r.render();
  assert.equal(r.shown('notes'), 'id-3 id-1 id-2');
  assert.equal(r.list('notes')[0].querySelector('.note-open').textContent, 'Edited');
  assert.equal(r.list('notes')[1], first[0]);
  assert.equal(r.html('notes'), r.fresh('notes'));
  assert.equal(r.html('done-notes'), r.fresh('done-notes'));

  assert.equal(r.list('notes')[1].querySelector('time').textContent, '1 min. ago');
  r.clock.now += 5 * 60_000;
  r.render();
  assert.equal(r.list('notes')[1].querySelector('time').textContent, '6 min. ago');
  assert.equal(r.list('notes')[0].querySelector('time').textContent, '5 min. ago');
  assert.equal(r.html('notes'), r.fresh('notes'));

  r.state.notes = [note(1), note(4, { done: false, updated_at: NOW + 1 })];
  r.render();
  assert.equal(r.shown('notes'), 'id-1 id-4');
  assert.equal(r.shown('done-notes'), '');
  assert.deepEqual([...vm.runInContext('noteCards', r.context).keys()].sort(), ['id-1', 'id-4'], 'deleted notes leave the cache');
  assert.equal(r.html('notes'), r.fresh('notes'));
});

test('a card is rebuilt when body, watch title or done change without a new updated_at', () => {
  const r = rig([note(1), note(2), note(3)]);
  r.render();
  const [first, second, third] = r.list('notes');

  r.state.notes = [note(1, { body: 'Fresh body text' }), note(2, { watch_title: 'Wrist label' }), note(3, { done: true })];
  r.render();
  assert.equal(r.shown('notes'), 'id-1 id-2');
  assert.equal(r.shown('done-notes'), 'id-3');
  assert.notEqual(r.list('notes')[0], first);
  assert.notEqual(r.list('notes')[1], second);
  assert.notEqual(r.list('done-notes')[0], third);
  assert.equal(r.list('notes')[0].querySelector('.note-body').textContent, 'Fresh body text');
  assert.equal(r.list('done-notes')[0].className, 'note is-done');
  assert.equal(r.list('done-notes')[0].querySelector('.check').attributes.get('aria-label'), 'Reopen: Note 3');
  assert.equal(r.html('notes'), r.fresh('notes'));
  assert.equal(r.html('done-notes'), r.fresh('done-notes'));

  r.search('fresh body');
  assert.equal(r.shown('notes'), 'id-1');
  r.search('body of note 1');
  assert.equal(r.shown('notes'), '');
  r.search('wrist label');
  assert.equal(r.shown('notes'), 'id-2');
});

// n open notes and n done ones, interleaved, with every chip, a selected card and text a search can find.
function manyNotes(n) {
  const states = [null, 'watch_full', 'needs_watch_title', 'completed_on_watch', 'removed_on_watch', 'watch_changed'];
  return Array.from({ length: 2 * n }, (_, i) => note(i, {
    done: i % 2 === 1,
    body: i % 7 === 0 ? 'Buy milk and eggs' : 'Body of note ' + i,
    watch_title: i % 11 === 0 ? 'Milk run' : '',
    watch_enabled: i % 3 === 0,
    watch_id: i % 4 === 0 ? i : null,
    watch_state: states[i % states.length],
  }));
}

test('a chunked build ends with the same lists one render of every card shows', () => {
  for (const n of [0, 1, 40, 41, 2000]) {
    for (const query of ['', 'MILK']) {
      for (const doneOpen of [false, true]) {
        const label = `${n} notes, search "${query}", done ${doneOpen ? 'open' : 'closed'}`;
        const r = rig(manyNotes(n), { doneOpen });
        r.state.selectedId = 'id-' + Math.max(0, 2 * n - 4);
        r.$('search').value = query;
        r.start();
        const firstActive = r.list('notes').filter((c) => c.className.startsWith('note')).length;
        r.flush();
        const active = r.oneShot('notes');
        const done = r.oneShot('done-notes');
        const activeCount = (active.match(/<li /g) || []).length;
        const doneCount = (done.match(/<li /g) || []).length;
        assert.equal(firstActive, Math.min(40, activeCount), label);
        assert.equal(r.html('notes'), active, label);
        assert.equal(r.html('done-notes'), done, label);
        assert.equal(r.padding('notes'), '', label);
        assert.equal(r.padding('done-notes'), '', label);
        assert.equal(r.$('done-section').open, query ? doneCount > 0 : doneOpen, label);
        assert.equal(r.count(), query ? `${activeCount} of ${n}` : String(n), label);
      }
    }
  }
  const r = rig(manyNotes(2000));
  r.state.selectedId = 'id-3993';
  r.start();
  assert.equal(r.list('notes').length, 40);
  assert.equal(r.padding('notes'), '188160px', '1960 cards to come at 96px each');
  assert.equal(r.list('done-notes').length, 40);
  assert.equal(r.padding('done-notes'), '188160px');
  r.step();
  assert.equal(r.list('notes').length, 540);
  assert.equal(r.padding('notes'), '140160px');
  r.flush();
  assert.equal(r.padding('notes'), '');
  assert.equal(r.list('notes').length, 2000);
  assert.equal(r.list('done-notes').length, 2000);
  assert.equal(r.list('done-notes')[1996].querySelector('.note-open').attributes.get('aria-current'), 'true');
  r.search('milk');
  assert.equal(r.shown('notes').split(' ').length, 442);
  assert.equal(r.shown('done-notes').split(' ').length, 442);
});

test('polls, edits, searches, selection and clock ticks between chunks leave no stale or duplicate cards', () => {
  const r = rig(manyNotes(1000));
  r.start();
  r.step();
  assert.equal(r.list('notes').length, 540);
  const kept = r.list('notes')[0];

  // A poll mid-build: note 2 is edited, note 4 deleted, note 1600 (not built yet) moves to the top, note 6 is done.
  const notes = manyNotes(1000).filter((n) => n.id !== 'id-4');
  notes.find((n) => n.id === 'id-2').title = 'Edited title';
  notes.find((n) => n.id === 'id-6').done = true;
  const moved = notes.find((n) => n.id === 'id-1600');
  moved.updated_at = NOW + 1;
  r.state.notes = [moved, ...notes.filter((n) => n !== moved)];
  r.start();
  assert.equal(r.list('notes').length, 540, 'a poll keeps every card already shown');
  assert.equal(r.shown('notes').split(' ').slice(0, 4).join(' '), 'id-1600 id-0 id-2 id-8');
  assert.ok(r.list('notes')[1] === kept, 'an unchanged card is kept');
  assert.equal(r.list('notes')[2].querySelector('.note-open').textContent, 'Edited title');
  r.step();

  r.clock.now += 5 * 60_000;
  r.start();
  r.step();
  r.state.selectedId = 'id-1990';
  r.$('search').value = 'note 1';
  r.start();
  assert.equal(r.list('notes').length, 40, 'a new search starts over from the first cards');
  r.step();
  r.$('search').value = '';
  r.start();
  r.step();
  r.state.notes = r.state.notes.filter((n) => n.id !== 'id-1000');
  r.start();
  r.flush();

  assert.equal(r.html('notes'), r.oneShot('notes'));
  assert.equal(r.html('done-notes'), r.oneShot('done-notes'));
  assert.equal(r.list('notes').length, 997);
  assert.equal(r.list('done-notes').length, 1001);
  assert.equal(new Set(r.shown('notes').split(' ')).size, 997);
  assert.equal(r.list('notes').find((c) => c.dataset.id === 'id-1990').querySelector('.note-open').attributes.get('aria-current'), 'true');
  assert.equal(r.list('notes')[1].querySelector('time').textContent, '5 min. ago', 'cards built before the tick show the new time');
  const cached = [...vm.runInContext('noteCards', r.context).keys()];
  assert.equal(cached.includes('id-4') || cached.includes('id-1000'), false, 'deleted notes leave the cache');

  // After the build, a poll places every card in the one render, as before.
  r.state.notes = r.state.notes.slice();
  r.start();
  assert.equal(r.list('notes').length, 997);
  assert.equal(r.html('notes'), r.oneShot('notes'));
});

test('a poll mid-build keeps the focused card even when a new note pushes it past the cards shown', () => {
  const r = rig(manyNotes(1000));
  r.start();
  r.step();
  const focused = r.list('notes')[539];
  vm.runInContext('document', r.context).activeElement = { closest: () => focused, dataset: { role: 'open' } };

  r.state.notes = [note(5000, { title: 'New note', updated_at: NOW + 1 }), ...r.state.notes];
  r.start();
  assert.equal(r.list('notes').length, 541);
  assert.ok(r.list('notes')[540] === focused, 'the focused card stays in the list');
  r.flush();
  assert.equal(r.html('notes'), r.oneShot('notes'));
});
