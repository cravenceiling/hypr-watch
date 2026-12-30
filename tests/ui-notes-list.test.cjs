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
  return `<${node.tagName} ${[...props, ...data, ...attrs].join(' ')}>${node.childNodes.map(html).join('')}</${node.tagName}>`;
}

const NOW = Date.UTC(2026, 5, 15, 12, 0);
const note = (n, fields = {}) => ({
  id: 'id-' + n, title: 'Note ' + n, body: 'Body of note ' + n, watch_title: '', watch_fingerprint: null,
  watch_state: null, done: false, watch_enabled: false, updated_at: NOW - n * 60_000, watch_id: null, ...fields,
});

function rig(notes) {
  const ids = new Map();
  const $ = (id) => {
    if (!ids.has(id)) ids.set(id, Object.assign(new Node('div'), { value: '', hidden: false, open: false }));
    return ids.get(id);
  };
  // The list starts with loading skeletons and the whitespace between them, as in index.html.
  $('notes').append(new Text('\n  '), Object.assign(new Node('li'), { className: 'skeleton' }), new Text('\n'));
  const clock = { now: NOW };
  const state = { notes, selectedId: null, status: { watch: { state: 'connected' }, silent_notes_supported: true } };
  const context = vm.createContext({
    $, state, navigator: { language: 'en-US' }, Intl, isMobile: () => false,
    storage: { get: () => '' }, DONE_OPEN_KEY: 'done-open', CSS: { escape: (s) => s },
    Date: class extends Date { constructor(...a) { super(...(a.length ? a : [clock.now])); } static now() { return clock.now; } },
    document: {
      activeElement: null, querySelector: () => null,
      createElement: (tag) => new Node(tag), createElementNS: (ns, tag) => new Node(tag), createTextNode: (t) => new Text(t),
    },
  });
  vm.runInContext(slice('function watchConnected(', '/* ---------- Note list'), context);
  vm.runInContext(slice('function svgIcon(', "$('search').addEventListener('input', renderNotes);"), context);
  const list = (id) => $(id).childNodes;
  return {
    state, clock, context, list,
    render() { context.renderNotes(); },
    search(text) { $('search').value = text; context.renderNotes(); },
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
