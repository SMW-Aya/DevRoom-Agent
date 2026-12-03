const fs = require('node:fs');
const vm = require('node:vm');
const assert = require('node:assert/strict');
const html = fs.readFileSync('src/main/resources/static/index.html', 'utf8');
const code = fs.readFileSync('src/main/resources/static/workbench.js', 'utf8');
const children = new Map();
function node(tagName) {
  return {
    tagName: tagName.toUpperCase(), children: [], dataset: {}, value: '', textContent: '',
    attributes: {}, scrollHeight: 100, clientHeight: 100, scrollTop: 0, hidden: false,
    classList: { add() {}, remove() {}, toggle() {} }, selectionStart: 0, selectionEnd: 0,
    setAttribute(k, v) { this.attributes[k] = v; },
    removeAttribute(k) { delete this.attributes[k]; },
    addEventListener() {}, replaceChildren(...items) { this.children = []; this.append(...items); },
    append(...items) { this.children.push(...items); for (const item of items) if (item?.id) children.set(item.id, item); },
    get lastChild() { return this.children.at(-1); }, insertBefore(el) { this.children.splice(this.children.length - 1, 0, el); },
    closest() { return null; }, querySelector() { return null; }, querySelectorAll() { return []; }, scrollIntoView() { this.scrolled = true; },
    focus() { document.activeElement = this; }, contains() { return false; }
  };
}
for (const match of html.matchAll(/<([a-z]+)[^>]* id="([^"]+)"/g)) children.set(match[2], node(match[1]));
const document = { getElementById: (id) => children.get(id), createElement: node, createTextNode: (text) => text };
const location = { hash: '#project=A&view=room&id=one&message=1', pathname: '/' };
const history = { replaceState: (_data, _title, url) => location.hash = url.startsWith('#') ? url : '' };
const storage = new Map();
const sessionStorage = { getItem: key => storage.get(key) || null, setItem: (key, value) => storage.set(key, value), removeItem: key => storage.delete(key) };
const streams = [];
class EventSource {
  static CLOSED = 2;
  readyState = 0;
  constructor(path) { this.path = path; this.handlers = {}; streams.push(this); }
  addEventListener(name, handler) { this.handlers[name] = handler; }
  emit(snapshot) { this.handlers.snapshot({data: JSON.stringify(snapshot)}); }
  close() { this.closed = true; }
}
const messages = [];
const window = { addEventListener() {} };
let outcome = 'discard';
const snapshot = (id, seqs, state = 'WAITING') => ({
  room: { id, projectId: 'A', revision: seqs.length, title: id, status: state, nextRole: 'QA' },
  messages: seqs.map((seq) => ({ seq, body: 'test ' + seq, author: 'USER' }))
});
const fetch = async (path, options) => {
  const result = data => ({ ok: true, status: 200, json: async () => data });
  if (path.endsWith('/settings')) return result({demo: true});
  if (path.endsWith('/projects')) return result([{id:'A', name:'活动报名'}]);
  if (path.endsWith('/messages')) {
    messages.push(JSON.parse(options.body));
    if (outcome === 'discard') throw new TypeError('offline');
    return result({seq:2});
  }
  if (path.endsWith('/rooms/one')) return result(snapshot('one', [1]));
  if (path.endsWith('/rooms/two')) return result(snapshot('two', []));
  return result([]);
};
const ctx = vm.createContext({document, window, URLSearchParams, location, history, sessionStorage, EventSource, fetch,
  Option: function Option() {}, setTimeout, clearTimeout, AbortController, crypto: require('node:crypto').webcrypto,
  assert, streams, messages, snapshot});
vm.runInContext(code, ctx);
const run = (script) => vm.runInContext(script, ctx);
(async () => {
  await new Promise(setImmediate);
  assert.match(location.hash, /id=one.*message=1/);
  assert.equal(children.get('message-1').scrolled, true);
  assert.equal(streams.length, 1);
  run("$('message').value = '@测试 重试'");
  await run('sendMessage()');
  assert.equal(children.get('send').textContent, '重试发送');
  await run('sendMessage()');
  assert.equal(messages.length, 2);
  assert.deepEqual(messages[0], messages[1]);
  outcome = 'ok';
  await run('sendMessage()');
  assert.equal(messages[2].requestId, messages[0].requestId);
  assert.equal(children.get('message').value, '');
  streams[0].onerror();
  assert.match(children.get('status').textContent, /正在重连/);
  streams[0].emit(snapshot('one', [1, 2], 'FAILED'));
  assert.match(children.get('status').textContent, /模型失败/);
  const before = children.get('timeline').children.length;
  streams[0].emit(snapshot('one', [1, 2], 'FAILED'));
  streams[0].emit(snapshot('one', [1]));
  assert.equal(children.get('timeline').children.length, before);
  run("openView('room', 'two')");
  await new Promise(setImmediate);
  assert.equal(streams[0].closed, true);
  streams[0].emit(snapshot('one', [1,2,3]));
  assert.equal(children.get('title').textContent, 'two');
  assert.match(children.get('timeline').children[0].textContent, /暂无消息/);
  console.log('Client checks passed for deep links, request ID reuse, reconnect, stale snapshots, model failure and room isolation.');
})().catch((error) => { console.error(error); process.exitCode = 1; });
