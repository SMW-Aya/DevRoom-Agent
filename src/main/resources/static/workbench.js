const $ = (id) => document.getElementById(id);
const roles = { PRODUCT: '产品', BACKEND: '后端', QA: '测试' };
const names = { USER: '你', SYSTEM: '系统', ASSISTANT: '个人助理', ...roles };
const shortNames = { USER: '你', SYSTEM: '系', ASSISTANT: '助', PRODUCT: '产', BACKEND: '后', QA: '测' };
const kinds = { DECISION: '决策建议', QUESTION: '待定问题', ACCEPTANCE: '验收项' };
const businessAuthors = new Set(['USER', ...Object.keys(roles)]);
const dateTime = new Intl.DateTimeFormat('zh-CN', { dateStyle: 'short', timeStyle: 'short' });

let projects = [];
let project;
let view;
let projectScope;
let projectsLoading = false;
let mentions = null;
let dialogSubmit = null;
let dialogOwner = null;
const pendingMessages = new Map();

function element(tag, content = '', className = '') {
  const node = document.createElement(tag);
  node.textContent = content;
  if (className) node.className = className;
  return node;
}

function button(label, action, className = '') {
  const node = element('button', label, className);
  node.type = 'button';
  node.addEventListener('click', action);
  return node;
}

function empty(label) {
  return element('p', label, 'empty');
}

function showError(container, error, retry, retryLabel = '重试') {
  const box = element('div', error.message, 'error');
  box.setAttribute('role', 'alert');
  if (retry) box.append(button(retryLabel, retry, 'subtle'));
  container.replaceChildren(box);
}

function formatDate(value) {
  if (!value) return '';
  const date = new Date(value);
  return Number.isNaN(date.valueOf()) ? '' : dateTime.format(date);
}

async function api(path, { method = 'GET', body, signal } = {}) {
  const controller = new AbortController();
  const cancel = () => controller.abort();
  if (signal?.aborted) cancel();
  signal?.addEventListener('abort', cancel, { once: true });
  const timer = setTimeout(cancel, 65000);
  try {
    const response = await fetch('/api' + path, {
      method, signal: controller.signal, cache: 'no-store',
      headers: body === undefined ? {} : { 'Content-Type': 'application/json' },
      body: body === undefined ? undefined : JSON.stringify(body)
    });
    if (response.status === 204) return null;
    const data = await response.json().catch(() => null);
    if (!response.ok) {
      const error = new Error(data?.detail || data?.message || `请求失败（HTTP ${response.status}）`);
      error.code = data?.code;
      error.status = response.status;
      throw error;
    }
    if (data === null) throw new Error('服务返回了无法读取的数据，请重试。');
    return data;
  } catch (error) {
    if (error.name === 'AbortError') throw new Error('请求等待超时，请重试。');
    if (error instanceof TypeError) throw new Error('连接服务失败，请检查网络后重试。');
    throw error;
  } finally {
    clearTimeout(timer);
    signal?.removeEventListener('abort', cancel);
  }
}

const projectPath = (id) => '/projects/' + encodeURIComponent(id);
const viewPath = (scope) => projectPath(scope.projectId) +
  (scope.type === 'room' ? '/rooms/' : '/assistant/conversations/') + encodeURIComponent(scope.id);

function locationState() {
  const params = new URLSearchParams(location.hash.slice(1));
  return { projectId: params.get('project'), type: params.get('view'), id: params.get('id'), target: Number(params.get('message')) || null };
}

function updateLocation() {
  const params = new URLSearchParams();
  if (project) params.set('project', project.id);
  if (view?.id) {
    params.set('view', view.type);
    params.set('id', view.id);
    if (view.sourceSeq) params.set('message', view.sourceSeq);
  }
  history.replaceState(null, '', params.size ? '#' + params : location.pathname);
}

function setPanel(name, open) {
  if (open) setPanel(name === 'review' ? 'navigation' : 'review', false);
  $('workspace').classList.toggle('show-' + name, open);
  $(name === 'review' ? 'review-toggle' : 'nav-toggle').setAttribute('aria-expanded', String(open));
}

async function loadMode() {
  const mode = $('mode');
  mode.textContent = '正在读取模式';
  try {
    const settings = await api('/settings');
    mode.textContent = settings.demo ? '演示模式' : '真实模型模式';
  } catch {
    mode.replaceChildren(button('模式读取失败 · 重试', loadMode, 'subtle'));
  }
}

async function loadProjects() {
  if (projectsLoading) return;
  projectsLoading = true;
  $('navigation-error').replaceChildren();
  try {
    projects = await api('/projects');
    if (project) return;
    const route = locationState();
    const current = projects.find((item) => item.id === route.projectId) || projects[0];
    if (current) selectProject(current, current.id === route.projectId ? route : null);
    else renderProjects();
  } catch (error) {
    showError($('navigation-error'), error, loadProjects);
  } finally {
    projectsLoading = false;
  }
}

function renderProjects() {
  $('project').replaceChildren(...projects.map((item) => new Option(item.name, item.id)));
  $('project').disabled = projects.length === 0;
  if (project) $('project').value = project.id;
  $('new-room').disabled = $('new-conversation').disabled = $('refresh-records').disabled = !project;
}

function selectProject(next, route = null) {
  projectScope?.controller.abort();
  project = next;
  projectScope = {
    id: next.id, controller: new AbortController(), rooms: [], conversations: [],
    records: [], recordsLoaded: false, recordRequest: 0, listRequests: {}
  };
  renderProjects();
  $('navigation-error').replaceChildren();
  $('records').replaceChildren(empty('正在读取项目记录…'));
  const hasView = route?.id && ['room', 'assistant'].includes(route.type);
  openView(hasView ? route.type : null, hasView ? route.id : null, '', route?.target);
  loadList(projectScope, 'room');
  loadList(projectScope, 'assistant');
  loadRecords(projectScope);
}

function listElement(type) {
  return $(listKey(type));
}

function listKey(type) {
  return type === 'room' ? 'rooms' : 'conversations';
}

const conversationTitle = (item) => item.goal || '对话 · ' + formatDate(item.createdAt);

function renderList(scope, type) {
  const key = listKey(type);
  const items = scope[key];
  listElement(type).replaceChildren(...(items.length ? items.map((item) => {
    const label = type === 'room' ? item.title : conversationTitle(item);
    const entry = button(label, () => openView(type, item.id, label));
    if (view?.type === type && view.id === item.id) entry.setAttribute('aria-current', 'true');
    return entry;
  }) : [empty(type === 'room' ? '暂无评审室' : '暂无个人对话')]));
}

async function loadList(scope, type) {
  const key = listKey(type);
  const request = (scope.listRequests[type] || 0) + 1;
  scope.listRequests[type] = request;
  if (scope[key].length === 0) listElement(type).replaceChildren(empty('正在读取…'));
  try {
    const items = await api(projectPath(scope.id) + (type === 'room' ? '/rooms' : '/assistant/conversations'),
      { signal: scope.controller.signal });
    if (scope !== projectScope || request !== scope.listRequests[type]) return;
    scope[key] = items;
    renderList(scope, type);
  } catch (error) {
    if (scope === projectScope && request === scope.listRequests[type]) {
      showError(listElement(type), error, () => loadList(scope, type));
    }
  }
}

function closeStream(scope) {
  clearTimeout(scope?.reconnectTimer);
  if (scope?.stream) {
    scope.stream.close();
    scope.stream = null;
  }
}

function openView(type, id, title = '', sourceSeq = null) {
  closeStream(view);
  view?.controller.abort();
  if ($('dialog').open) $('dialog').close();
  const scope = {
    type, id, title, projectId: project?.id, controller: new AbortController(),
    snapshot: null, transcript: null, sourceSeq, jumpPending: sourceSeq,
    streamStatus: '', sending: false, replyTo: null, working: false,
    drafts: [], draft: null, draftItems: [], draftLoad: 0
  };
  view = scope;
  if (project) updateLocation();
  setPanel('navigation', false);
  setPanel('review', false);
  hideMentions();
  $('context').textContent = project ? `${project.name} / ${type === 'room' ? '评审室' : type === 'assistant' ? '个人对话' : '工作台'}` : '';
  $('title').textContent = title || (type === 'room' ? '评审室' : type === 'assistant' ? '个人助理' : '方案评审工作台');
  for (const name of ['chat-error', 'draft-error', 'drafts', 'members']) $(name).replaceChildren();
  $('message').value = pendingFor(scope)?.body || pendingFor(scope)?.question || '';
  $('message').placeholder = type === 'room' ? '写下你的方案，或用 @ 点名角色…' : '问问本版确定了什么，下一步做什么…';
  if (pendingFor(scope)?.replyToSeq) scope.replyTo = pendingFor(scope).replyToSeq;
  $('composer').hidden = true;
  $('members-section').hidden = $('draft-section').hidden = type !== 'room';
  $('generate').textContent = '生成草稿';
  $('goal').hidden = $('open-from-goal').hidden = type !== 'assistant';
  if (projectScope) {
    for (const itemType of ['room', 'assistant']) {
      if (projectScope[listKey(itemType)].length) renderList(projectScope, itemType);
    }
  }
  $('timeline').replaceChildren(empty(type ? '正在读取会话…' : '选择左侧的评审室或个人对话，也可以发起一场新评审。'));
  renderStatus(scope);
  renderComposer(scope);
  if (type === 'room') {
    renderMembers(scope);
    loadRoom(scope, true);
    loadDrafts(scope);
  } else if (type === 'assistant') {
    loadAssistant(scope);
  }
}

async function loadRoom(scope, subscribe = false) {
  try {
    const snapshot = await api(viewPath(scope), { signal: scope.controller.signal });
    if (view !== scope) return;
    applySnapshot(scope, snapshot);
    if (subscribe && !scope.stream) connect(scope);
  } catch (error) {
    if (view !== scope) return;
    if (!scope.snapshot) showError($('timeline'), error, () => loadRoom(scope, true));
    else showError($('chat-error'), error, () => loadRoom(scope, subscribe));
    renderStatus(scope);
  }
}

function connect(scope) {
  const stream = new EventSource('/api' + viewPath(scope) + '/events');
  scope.stream = stream;
  if (scope.streamStatus !== 'reconnecting') scope.streamStatus = 'connecting';
  renderStatus(scope);
  const current = () => view === scope && scope.stream === stream;
  stream.addEventListener('snapshot', (event) => {
    if (!current()) return;
    const reconnected = scope.streamStatus === 'reconnecting';
    scope.streamStatus = 'connected';
    applySnapshot(scope, JSON.parse(event.data));
    if (reconnected) {
      loadRecords(projectScope);
      if (!scope.working) loadDrafts(scope);
    }
  });
  stream.onerror = () => {
    if (!current()) return;
    scope.streamStatus = 'reconnecting';
    renderStatus(scope);
    if (stream.readyState === EventSource.CLOSED) {
      closeStream(scope);
      scope.reconnectTimer = setTimeout(() => {
        if (view === scope && !scope.stream) connect(scope);
      }, 2000);
    }
  };
}

function applySnapshot(scope, snapshot) {
  if (view !== scope || snapshot.room.projectId !== scope.projectId || snapshot.room.id !== scope.id) return;
  if (scope.snapshot && snapshot.room.revision <= scope.snapshot.room.revision) {
    renderStatus(scope);
    return;
  }
  const previous = scope.snapshot;
  const room = snapshot.room;
  scope.snapshot = snapshot;
  $('title').textContent = room.title;
  const localMessage = pendingFor(scope);
  const delivered = snapshot.messages.find((message) => localMessage && message.requestId === localMessage.requestId);
  if (delivered) {
    if (scope.interrupting) scope.interruptSeq = delivered.seq;
    finishSend(scope, localMessage);
  }
  if (!previous || previous.messages.at(-1)?.seq !== snapshot.messages.at(-1)?.seq) {
    renderRoomMessages(scope, !previous);
  }
  renderStatus(scope);
  renderMembers(scope);
  renderComposer(scope);
  updateDraftControls(scope);
}

async function loadAssistant(scope, forceBottom = false) {
  try {
    const transcript = await api(viewPath(scope), { signal: scope.controller.signal });
    if (view !== scope) return;
    const initial = !scope.transcript;
    scope.transcript = transcript;
    $('title').textContent = transcript.conversation.goal || '个人助理';
    const pending = pendingFor(scope);
    if (pending && transcript.turns.some((turn) => turn.requestId === pending.requestId)) finishSend(scope, pending);
    renderAssistantMessages(scope, initial || forceBottom);
    renderStatus(scope);
    renderComposer(scope);
  } catch (error) {
    if (view !== scope) return;
    showError($(scope.transcript ? 'chat-error' : 'timeline'), error, () => loadAssistant(scope, forceBottom));
    renderStatus(scope);
  }
}

function renderStatus(scope) {
  const room = scope.snapshot?.room;
  const status = $('status');
  let state = room?.status || '';
  let description = '';
  if (scope.streamStatus === 'reconnecting') {
    description = '连接中断 · 正在重连';
    state = 'FAILED';
  } else if (scope.streamStatus === 'connecting') {
    description = '正在连接实时消息';
  } else if (scope.sending) {
    state = 'WAIT_REPLY';
    description = scope.interrupting ? '正在提交插话…' : scope.type === 'assistant' ? '等待助理回复…' : '正在发送…';
  } else if (room) {
    const last = scope.snapshot.messages.at(-1);
    const role = roles[room.nextRole] || '成员';
    if (state === 'RUNNING' && last?.author === 'USER') {
      description = scope.interruptSeq === last.seq ? `用户插话 · 等待${role}回复` : `等待${role}回复`;
      state = 'WAIT_REPLY';
    } else if (state === 'RUNNING') description = `正在讨论 · 轮到${role}`;
    else if (state === 'FAILED') description = '模型失败 · 可以重新点名继续';
    else if (state === 'SUMMARIZING') description = '正在生成摘要';
    else description = room.turnReason === 'PAUSED' ? '已暂停 · 发送消息可继续' : '等待发言';
  } else if (scope.transcript) description = '等待提问';
  status.dataset.state = state;
  status.textContent = description;
  $('pause').hidden = scope.type !== 'room';
  $('pause').disabled = !['RUNNING', 'SUMMARIZING'].includes(room?.status) || scope.pausing;
  $('goal').disabled = $('open-from-goal').disabled = !scope.transcript;
}

function renderMembers(scope) {
  const next = scope.snapshot?.room.nextRole;
  const running = scope.snapshot?.room.status === 'RUNNING';
  $('members').replaceChildren(...Object.entries(roles).map(([role, label]) => {
    const row = element('div', '', 'member');
    row.append(avatar(role), element('span', label + ' Agent'),
      element('small', running && next === role ? '本轮发言' : '待命'));
    return row;
  }));
}

function avatar(role) {
  const badge = element('span', shortNames[role] || '·', 'avatar');
  badge.dataset.role = role;
  badge.setAttribute('aria-hidden', 'true');
  return badge;
}

function messageRow(author, body, date) {
  const row = element('article', '', 'message');
  const content = element('div');
  const meta = element('div', '', 'message-meta');
  meta.append(element('strong', names[author] || author), element('time', formatDate(date)));
  const text = element('p', '', 'body-text');
  for (const part of body.split(/(@产品|@后端|@测试)/g)) {
    text.append(/^@(产品|后端|测试)$/.test(part) ? element('span', part, 'mention-text') : document.createTextNode(part));
  }
  content.append(meta, text);
  row.append(avatar(author), content);
  return { row, content, meta };
}

function renderRoomMessages(scope, forceBottom) {
  const rows = scope.snapshot.messages.map((message) => {
    const { row, content, meta } = messageRow(message.author, message.body, message.sentAt);
    row.id = 'message-' + message.seq;
    row.tabIndex = -1;
    meta.append(element('small', '#' + message.seq));
    if (message.author !== 'SYSTEM') {
      meta.append(button('引用', () => {
        if (pendingFor(scope)) {
          $('message').focus();
          return;
        }
        scope.replyTo = message.seq;
        renderComposer(scope);
        $('message').focus();
      }, 'subtle'));
    }
    if (message.replyToSeq) {
      content.insertBefore(sourceLinks([{ roomId: scope.id, seq: message.replyToSeq }], '回复'), content.lastChild);
    }
    if (message.selectionSourceSeq) {
      const label = message.selectionReason === 'MENTION' ? '点名依据' : '发言依据';
      content.append(sourceLinks([{ roomId: scope.id, seq: message.selectionSourceSeq }], label));
    }
    return row;
  });
  replaceTimeline(scope, rows, '暂无消息。发一条消息开始评审。', forceBottom);
}

function renderAssistantMessages(scope, forceBottom) {
  const rows = scope.transcript.turns.flatMap((turn) => {
    const question = messageRow('USER', turn.question, turn.createdAt);
    const answer = messageRow('ASSISTANT', turn.answer.text, turn.createdAt);
    const evidence = ['decisions', 'pendingQuestions', 'openTodos', 'completedTodos'].flatMap((key) => turn.answer[key] || []);
    if (evidence.length) {
      const details = element('details');
      details.open = true;
      details.append(element('summary', '回答来源'));
      for (const record of evidence) {
        const ref = element('div', '', 'record');
        ref.append(element('p', record.text), sourceLinks(record.sources));
        details.append(ref);
      }
      answer.content.append(details);
    }
    return [question.row, answer.row];
  });
  replaceTimeline(scope, rows, '新对话已就绪。可以问「本版确定了什么」或「下一步做什么」。', forceBottom);
}

function replaceTimeline(scope, rows, blank, forceBottom) {
  const list = $('timeline');
  const nearBottom = list.scrollHeight - list.clientHeight - list.scrollTop < 80;
  const oldPosition = list.scrollTop;
  const focused = document.activeElement;
  const focusedRow = focused?.closest('.message')?.id;
  const focusedIndex = focusedRow ? [...$(focusedRow).querySelectorAll('button')].indexOf(focused) : -1;
  list.replaceChildren(...(rows.length ? rows : [empty(blank)]));
  if (scope.sourceSeq) $('message-' + scope.sourceSeq)?.classList.add('target');
  if (scope.jumpPending) {
    const seq = scope.jumpPending;
    scope.jumpPending = null;
    revealMessage(scope, seq);
  } else {
    list.scrollTop = forceBottom || (nearBottom && !scope.sourceSeq) ? list.scrollHeight : oldPosition;
    if (focusedIndex >= 0) $(focusedRow)?.querySelectorAll('button')[focusedIndex]?.focus({ preventScroll: true });
    else if (focusedRow) $(focusedRow)?.focus({ preventScroll: true });
  }
}

function sourceLinks(sources, label = '来源') {
  const links = element('div', '', 'sources');
  for (const source of sources || []) {
    const link = button(`${label} #${source.seq}`, () => jumpTo(source), 'subtle');
    if (source.body) link.title = source.body;
    links.append(link);
  }
  return links;
}

function jumpTo(source) {
  if (view.type === 'room' && view.id === source.roomId && view.snapshot) {
    setPanel('review', false);
    revealMessage(view, source.seq);
  } else {
    openView('room', source.roomId, '', source.seq);
  }
}

function revealMessage(scope, seq) {
  const row = $('message-' + seq);
  if (!row) {
    showError($('chat-error'), new Error(`当前房间没有找到消息 #${seq}。`));
    return;
  }
  $('timeline').querySelector('.target')?.classList.remove('target');
  scope.sourceSeq = seq;
  updateLocation();
  row.classList.add('target');
  row.scrollIntoView({ block: 'center' });
  row.focus({ preventScroll: true });
}

function pendingKey(scope) {
  return `devroom.pending.${scope.projectId}.${scope.type}.${scope.id}`;
}

function pendingFor(scope) {
  if (!scope?.id) return null;
  const key = pendingKey(scope);
  if (pendingMessages.has(key)) return pendingMessages.get(key);
  try {
    return JSON.parse(sessionStorage.getItem(key));
  } catch {
    return null;
  }
}

function setPending(scope, payload) {
  const key = pendingKey(scope);
  pendingMessages.set(key, payload);
  try {
    if (payload) sessionStorage.setItem(key, JSON.stringify(payload));
    else sessionStorage.removeItem(key);
  } catch {
    // Keep the request available in memory if browser storage is disabled.
  }
}

function renderComposer(scope) {
  $('composer').hidden = !scope.snapshot && !scope.transcript;
  const inRoom = scope.type === 'room';
  $('mention').hidden = !inRoom;
  const pending = pendingFor(scope);
  $('message').readOnly = Boolean(pending);
  $('send').disabled = scope.sending;
  $('mention').disabled = Boolean(pending);
  $('send').textContent = scope.sending ? '发送中…' : pending ? '重试发送' :
    scope.snapshot?.room.status === 'RUNNING' ? '插话' : '发送';
  const quoted = scope.snapshot?.messages.find((entry) => entry.seq === scope.replyTo);
  $('reference').hidden = !quoted;
  if (quoted) {
    const cancel = button('取消引用', () => {
      scope.replyTo = null;
      renderComposer(scope);
      $('message').focus();
    }, 'subtle');
    cancel.disabled = Boolean(pending);
    $('reference').replaceChildren(element('span', `引用 #${quoted.seq} ${quoted.body}`, 'quote-preview'), cancel);
  }
}

function finishSend(scope, payload) {
  if (view !== scope || pendingFor(scope)?.requestId !== payload.requestId) return;
  setPending(scope, null);
  scope.replyTo = null;
  $('message').value = '';
  $('chat-error').replaceChildren();
}

function requestId() {
  if (crypto.randomUUID) return crypto.randomUUID();
  const bytes = crypto.getRandomValues(new Uint8Array(16));
  bytes[6] = (bytes[6] & 15) | 64;
  bytes[8] = (bytes[8] & 63) | 128;
  const hex = Array.from(bytes, (byte) => byte.toString(16).padStart(2, '0')).join('');
  return `${hex.slice(0, 8)}-${hex.slice(8, 12)}-${hex.slice(12, 16)}-${hex.slice(16, 20)}-${hex.slice(20)}`;
}

async function sendMessage(event) {
  event?.preventDefault();
  const scope = view;
  if (!scope?.id || scope.sending || (!scope.snapshot && !scope.transcript)) return;
  const text = $('message').value.trim();
  const inRoom = scope.type === 'room';
  let payload = pendingFor(scope);
  if (!payload) {
    if (!text) {
      $('message').focus();
      return;
    }
    payload = inRoom ? { body: text, requestId: requestId(), replyToSeq: scope.replyTo } :
      { question: text, requestId: requestId() };
    setPending(scope, payload);
  }
  hideMentions();
  scope.sending = true;
  scope.interrupting = scope.snapshot?.room.status === 'RUNNING';
  scope.sourceSeq = null;
  updateLocation();
  $('chat-error').replaceChildren();
  renderComposer(scope);
  renderStatus(scope);
  try {
    const result = await api(viewPath(scope) + (inRoom ? '/messages' : '/turns'), { method: 'POST', body: payload });
    finishSend(scope, payload);
    if (view !== scope) return;
    if (inRoom) {
      if (scope.interrupting) scope.interruptSeq = result.seq;
      $('timeline').querySelector('.target')?.classList.remove('target');
      $('timeline').scrollTop = $('timeline').scrollHeight;
      await loadRoom(scope, true);
    } else {
      await loadAssistant(scope, true);
    }
  } catch (error) {
    if (view !== scope || pendingFor(scope)?.requestId !== payload.requestId) return;
    const rejected = error.status >= 400 && error.status < 500 && error.status !== 408 && error.status !== 429;
    if (rejected) setPending(scope, null);
    showError($('chat-error'), error, rejected ? null : () => {
      setPending(scope, null);
      $('chat-error').replaceChildren();
      renderComposer(scope);
      $('message').focus();
    }, '放弃本次重试');
  } finally {
    scope.sending = false;
    scope.interrupting = false;
    if (view === scope) {
      renderComposer(scope);
      renderStatus(scope);
    }
  }
}

function hideMentions() {
  mentions = null;
  $('mention-options').hidden = true;
  $('message').removeAttribute('aria-describedby');
}

function showMentions(start, end, filter = '') {
  const options = Object.values(roles).filter((role) => role.startsWith(filter));
  if (!options.length) return hideMentions();
  mentions = { start, end, options, index: 0 };
  const popup = $('mention-options');
  popup.replaceChildren(...options.map((label, index) => {
    const choice = button('@' + label, () => chooseMention(label), index === 0 ? 'picked' : '');
    choice.addEventListener('pointerdown', (event) => event.preventDefault());
    return choice;
  }));
  popup.hidden = false;
  $('message').setAttribute('aria-describedby', 'mention-options');
}

function chooseMention(label) {
  const input = $('message');
  const current = mentions;
  if (!current) return;
  const value = `@${label} `;
  if (input.value.length - (current.end - current.start) + value.length <= input.maxLength) {
    input.setRangeText(value, current.start, current.end, 'end');
  }
  hideMentions();
  input.focus();
}

function checkMentionInput() {
  const input = $('message');
  if (view?.type !== 'room' || input.readOnly) return;
  const cursor = input.selectionStart;
  const match = input.value.slice(0, cursor).match(/@([^\s@]{0,2})$/u);
  if (match) showMentions(cursor - match[0].length, cursor, match[1]);
  else hideMentions();
}

function composerKey(event) {
  if (event.isComposing || event.keyCode === 229) return;
  if (mentions && ['ArrowDown', 'ArrowUp', 'Enter', 'Tab', 'Escape'].includes(event.key)) {
    if (event.shiftKey && ['Enter', 'Tab'].includes(event.key)) {
      hideMentions();
      return;
    }
    event.preventDefault();
    if (event.key === 'Escape') return hideMentions();
    if (event.key === 'Enter' || event.key === 'Tab') return chooseMention(mentions.options[mentions.index]);
    const direction = event.key === 'ArrowDown' ? 1 : -1;
    mentions.index = (mentions.index + direction + mentions.options.length) % mentions.options.length;
    [...$('mention-options').children].forEach((node, index) => node.classList.toggle('picked', index === mentions.index));
    return;
  }
  if (event.key === 'Enter' && !event.shiftKey) {
    event.preventDefault();
    sendMessage();
  }
}

async function pauseRoom() {
  const scope = view;
  scope.pausing = true;
  renderStatus(scope);
  try {
    await api(viewPath(scope) + '/pause', { method: 'POST' });
    if (view === scope) {
      $('chat-error').replaceChildren();
      await loadRoom(scope, true);
    }
  } catch (error) {
    if (view === scope) showError($('chat-error'), error, pauseRoom);
  } finally {
    scope.pausing = false;
    if (view === scope) renderStatus(scope);
  }
}

async function loadRecords(scope) {
  if (!scope) return;
  const request = ++scope.recordRequest;
  const host = $('records');
  try {
    const records = await api(projectPath(scope.id) + '/review-records?includeSuperseded=true', { signal: scope.controller.signal });
    if (scope !== projectScope || request !== scope.recordRequest) return;
    scope.records = records;
    scope.recordsLoaded = true;
    renderRecords(scope);
  } catch (error) {
    if (scope !== projectScope || request !== scope.recordRequest) return;
    showError(host, error, () => loadRecords(scope));
  }
}

function recordRows(scope, records) {
  return records.map((record) => {
    const row = element('div', '', 'record');
    row.append(element('p', record.text), sourceLinks(record.sources));
    if (record.status === 'OPEN') {
      const complete = button('标为完成', async () => {
        complete.disabled = true;
        const errorBox = element('div');
        row.querySelector('.error')?.remove();
        try {
          await api(projectPath(scope.id) + '/review-records/' + encodeURIComponent(record.id) + '/complete', { method: 'POST' });
          if (scope === projectScope) loadRecords(scope);
        } catch (error) {
          if (scope !== projectScope) return;
          complete.disabled = false;
          row.append(errorBox);
          showError(errorBox, error);
        }
      });
      row.append(complete);
    } else if (record.status === 'SUPERSEDED') {
      row.prepend(element('span', '已被取代', 'badge'));
    }
    return row;
  });
}

function renderRecords(scope) {
  const host = $('records');
  host.replaceChildren();
  if (!scope.records.length) {
    host.append(empty('暂无记录。确认评审草稿后，这里会显示决定、问题和待办。'));
    return;
  }
  for (const [status, label] of Object.entries({ ACTIVE: '已确认决定', PENDING: '待定问题', OPEN: '待办', DONE: '已完成', SUPERSEDED: '历史决定' })) {
    const items = scope.records.filter((item) => item.status === status);
    if (!items.length && ['DONE', 'SUPERSEDED'].includes(status)) continue;
    const group = element(['DONE', 'SUPERSEDED'].includes(status) ? 'details' : 'div', '', 'record-group');
    group.append(element(group.tagName === 'DETAILS' ? 'summary' : 'h3', label),
      ...(items.length ? recordRows(scope, items) : [empty('暂无')]));
    host.append(group);
  }
}

async function loadDrafts(scope, keepEditor = true) {
  const request = ++scope.draftLoad;
  if (!scope.draft) $('drafts').replaceChildren(empty('正在读取草稿…'));
  try {
    const drafts = await api(viewPath(scope) + '/drafts', { signal: scope.controller.signal });
    if (view !== scope || request !== scope.draftLoad) return;
    scope.drafts = drafts;
    if (scope.draft && keepEditor) return;
    selectDraft(scope, drafts.find((draft) => draft.id === scope.draft?.id) || drafts[0]);
  } catch (error) {
    if (view === scope && request === scope.draftLoad) {
      if (!scope.draft) $('drafts').replaceChildren(empty('草稿暂不可用。'));
      showError($('draft-error'), error, () => loadDrafts(scope, keepEditor));
    }
  }
}

function selectDraft(scope, draft) {
  scope.draft = draft;
  scope.draftItems = draft ? draft.items.map((item) => ({ ...item })) : [];
  scope.dirty = false;
  $('draft-error').replaceChildren();
  renderDraft(scope);
}

function changeDraft(scope, draft) {
  if (scope.dirty && scope.draft?.id !== draft.id && !window.confirm('切换草稿将放弃本次未保存的修改。继续切换？')) {
    $('draft-history').value = scope.draft.id;
    return;
  }
  selectDraft(scope, draft);
}

function updateDraftControls(scope) {
  const running = ['RUNNING', 'SUMMARIZING'].includes(scope.snapshot?.room.status);
  const lastBusiness = scope.snapshot?.messages.findLast((message) => businessAuthors.has(message.author));
  const stale = scope.draft?.status === 'DRAFT' && lastBusiness?.seq > scope.draft.transcriptVersion;
  $('generate').disabled = !lastBusiness || running || scope.working;
  if ($('draft-state')) {
    $('draft-state').textContent = stale ? '讨论已有新消息，请生成并复核新版草稿。' : '';
    $('draft-state').hidden = !stale;
  }
  if ($('confirm-draft')) $('confirm-draft').disabled = scope.working || running || stale;
  if ($('save-draft')) $('save-draft').disabled = scope.working;
}

function renderDraft(scope) {
  const host = $('drafts');
  const draft = scope.draft;
  if (!draft) {
    host.replaceChildren(empty('讨论告一段落后，可从当前消息生成草稿。'));
    updateDraftControls(scope);
    return;
  }
  const history = element('select');
  history.id = 'draft-history';
  history.disabled = scope.working;
  history.setAttribute('aria-label', '草稿历史');
  history.append(...scope.drafts.map((item) => new Option(
    `${item.status === 'CONFIRMED' ? '已确认' : '草稿'} · 消息 #${item.transcriptVersion} · ${formatDate(item.createdAt)}`, item.id)));
  history.value = draft.id;
  history.addEventListener('change', () => changeDraft(scope, scope.drafts.find((item) => item.id === history.value)));
  const notice = element('p', '', 'error');
  notice.id = 'draft-state';
  notice.setAttribute('role', 'status');
  const editing = draft.status === 'DRAFT';
  const form = element('form');
  form.addEventListener('submit', (event) => event.preventDefault());
  scope.draftItems.forEach((item, index) => {
    const row = element('div', '', 'draft-item');
    const label = element('label');
    const itemTitle = kinds[item.kind] + ' ' + (index + 1);
    label.append(element('strong', itemTitle));
    row.append(label);
    if (editing) {
      const input = element('textarea');
      input.value = item.text;
      input.maxLength = 400;
      input.required = true;
      input.disabled = scope.working;
      input.setAttribute('aria-label', itemTitle);
      input.addEventListener('input', () => {
        item.text = input.value;
        scope.dirty = true;
      });
      label.append(input);
      if (item.kind !== 'QUESTION') {
        const field = element('label', '', 'check');
        const pick = element('input');
        pick.type = 'checkbox';
        pick.checked = item.selected;
        pick.disabled = scope.working;
        pick.addEventListener('change', () => {
          item.selected = pick.checked;
          scope.dirty = true;
        });
        field.append(pick, document.createTextNode(item.kind === 'DECISION' ? '确认此决定' : '创建待办'));
        row.append(field);
      } else row.append(element('small', '确认草稿后保留为待定'));
    } else {
      row.append(element('p', item.text, 'body-text'));
      row.append(element('small', item.kind === 'QUESTION' ? '已保留为待定' : item.selected ? '已写入项目记录' : '未选中'));
    }
    row.append(sourceLinks(item.sources));
    form.append(row);
  });
  const original = element('details');
  original.append(element('summary', '查看原稿'));
  for (const item of draft.originalItems) {
    const row = element('div', '', 'record');
    row.append(element('strong', kinds[item.kind]), element('p', item.text, 'body-text'), sourceLinks(item.sources));
    original.append(row);
  }
  host.replaceChildren(history, notice, form);
  if (editing) {
    const actions = element('div', '', 'draft-actions');
    const save = button('保存修改', () => {
      if (form.reportValidity()) submitDraft(scope, false);
    });
    save.id = 'save-draft';
    const confirm = button('确认所选', () => {
      if (form.reportValidity()) submitDraft(scope, true);
    }, 'primary');
    confirm.id = 'confirm-draft';
    actions.append(save, confirm);
    host.append(actions);
  }
  host.append(original);
  updateDraftControls(scope);
}

function rememberDraft(scope, draft) {
  scope.drafts = [draft, ...scope.drafts.filter((item) => item.id !== draft.id)];
}

function withDraftWork(scope, action, retry) {
  if (scope.working) return;
  scope.working = true;
  ++scope.draftLoad;
  $('draft-error').replaceChildren();
  updateDraftControls(scope);
  for (const control of $('drafts').querySelectorAll('select, textarea, input')) control.disabled = true;
  return action().catch((error) => {
    if (view !== scope) return;
    const conflict = ['DRAFT_EDIT_CONFLICT', 'DRAFT_CONFIRMED'].includes(error.code);
    showError($('draft-error'), error,
      error.code === 'DRAFT_STALE' ? null : conflict ? () => loadDrafts(scope, false) : retry,
      conflict ? '读取服务器版本' : '重试');
  }).finally(() => {
    scope.working = false;
    if (view !== scope) return;
    for (const control of $('drafts').querySelectorAll('select, textarea, input')) control.disabled = false;
    updateDraftControls(scope);
  });
}

function generateDraft() {
  const scope = view;
  if (scope.working) return;
  if (scope.dirty && !window.confirm('生成新草稿将放弃本次未保存的修改。继续生成？')) return;
  const generate = $('generate');
  generate.textContent = '生成中…';
  withDraftWork(scope, async () => {
    const draft = await api(viewPath(scope) + '/drafts', { method: 'POST' });
    if (view !== scope) return;
    rememberDraft(scope, draft);
    selectDraft(scope, draft);
  }, generateDraft)?.finally(() => {
    if (view === scope) generate.textContent = '生成草稿';
  });
}

function submitDraft(scope, confirm) {
  if (scope.draftItems.some((item) => !item.text.trim())) {
    showError($('draft-error'), new Error('请为每条草稿填写正文。'));
    return;
  }
  const base = viewPath(scope) + '/drafts/' + encodeURIComponent(scope.draft.id);
  withDraftWork(scope, async () => {
    if (!confirm || scope.dirty) {
      const saved = await api(base, { method: 'PUT', body: { editVersion: scope.draft.editVersion, items: scope.draftItems } });
      if (view !== scope) return;
      rememberDraft(scope, saved);
      selectDraft(scope, saved);
    }
    if (confirm) {
      const result = await api(base + '/confirm', { method: 'POST', body: { editVersion: scope.draft.editVersion } });
      if (view !== scope) return;
      rememberDraft(scope, result);
      selectDraft(scope, result);
      loadRecords(projectScope);
    }
  }, () => submitDraft(scope, confirm));
}

function field(label, name, { multiline = false, max = 100, value = '', required = false } = {}) {
  const wrapper = element('label');
  const input = element(multiline ? 'textarea' : 'input');
  input.name = name;
  input.value = value;
  input.maxLength = max;
  input.required = required;
  if (multiline) input.rows = 3;
  wrapper.append(element('span', label), input);
  return wrapper;
}

function checkField(label, name, value) {
  const wrapper = element('label', '', 'check');
  const input = element('input');
  input.type = 'checkbox';
  input.name = name;
  input.value = value;
  wrapper.append(input, document.createTextNode(label));
  return wrapper;
}

function dialog(title, action, fields, submit) {
  $('dialog-title').textContent = title;
  $('dialog-fields').replaceChildren(...fields);
  $('dialog-error').replaceChildren();
  $('dialog-submit').textContent = action;
  $('dialog-submit').disabled = false;
  dialogSubmit = submit;
  dialogOwner = {};
  $('dialog').showModal();
}

async function handleDialog(event) {
  event.preventDefault();
  const owner = dialogOwner;
  $('dialog-submit').disabled = true;
  $('dialog-error').replaceChildren();
  const data = new FormData(event.currentTarget);
  try {
    const after = await dialogSubmit(data);
    if (owner !== dialogOwner || !$('dialog').open) return;
    $('dialog').close();
    after?.();
  } catch (error) {
    if (owner === dialogOwner && $('dialog').open) showError($('dialog-error'), error);
  } finally {
    if (owner === dialogOwner) $('dialog-submit').disabled = false;
  }
}

function requiredText(data, name, label) {
  const value = data.get(name)?.trim();
  if (!value) throw new Error('请输入' + label + '。');
  return value;
}

function newProject() {
  dialog('新建项目', '创建项目', [
    field('项目名称', 'name', { required: true }),
    field('项目约束（选填）', 'constraints', { multiline: true, max: 3000 })
  ], async (data) => {
    const created = await api('/projects', { method: 'POST', body: {
      name: requiredText(data, 'name', '项目名称'), constraints: data.get('constraints').trim()
    } });
    return () => {
      projects = [...projects, created];
      selectProject(created);
    };
  });
}

function newRoom() {
  const scope = projectScope;
  dialog('发起评审', '创建评审室', [field('评审室名称', 'title', { required: true })], async (data) => {
    const created = await api(projectPath(scope.id) + '/rooms', { method: 'POST', body: {
      title: requiredText(data, 'title', '评审室名称')
    } });
    return () => {
      openView('room', created.id, created.title);
      loadList(scope, 'room');
    };
  });
}

async function newConversation() {
  const scope = projectScope;
  $('new-conversation').disabled = true;
  $('navigation-error').replaceChildren();
  try {
    const created = await api(projectPath(scope.id) + '/assistant/conversations', { method: 'POST' });
    if (scope !== projectScope) return;
    openView('assistant', created.id);
    loadList(scope, 'assistant');
  } catch (error) {
    if (scope === projectScope) showError($('navigation-error'), error, newConversation);
  } finally {
    if (scope === projectScope) $('new-conversation').disabled = false;
  }
}

function editGoal() {
  const scope = view;
  const currentProject = projectScope;
  dialog('评审目标', '保存目标', [field('希望评审什么？', 'goal', {
    multiline: true, max: 1000, value: scope.transcript.conversation.goal || ''
  })], async (data) => {
    await api(viewPath(scope) + '/goal', { method: 'PUT', body: { goal: data.get('goal').trim() || null } });
    return () => {
      loadAssistant(scope);
      loadList(currentProject, 'assistant');
    };
  });
}

async function openFromGoal() {
  const scope = view;
  const currentProject = projectScope;
  const activeGoal = scope.transcript.conversation.goal;
  if (!activeGoal) {
    editGoal();
    return;
  }
  if (!currentProject.recordsLoaded) {
    showError($('chat-error'), new Error('项目背景尚未读取，请先重新读取项目记录。'), async () => {
      await loadRecords(currentProject);
      if (scope === view && currentProject.recordsLoaded) openFromGoal();
    });
    return;
  }
  const background = currentProject.records.filter((item) => item.status !== 'SUPERSEDED');
  dialog('从评审目标发起评审', '创建并发送开场', [
    element('p', activeGoal, 'body-text'),
    field('评审室名称', 'title', { required: true, value: activeGoal.slice(0, 100) }),
    ...(project.constraints ? [checkField('包含项目约束', 'constraints', 'yes')] : []),
    ...(background.length ? [element('p', '选择开场背景（最多 12 条）', 'muted')] : []),
    ...background.map((item) => checkField(item.text, 'record', item.id))
  ], async (data) => {
    const ids = data.getAll('record');
    if (ids.length > 12) throw new Error('最多选择 12 条项目记录。');
    const created = await api(viewPath(scope) + '/rooms', { method: 'POST', body: {
      title: requiredText(data, 'title', '评审室名称'), backgroundRecordIds: ids,
      includeProjectConstraints: data.has('constraints')
    } });
    return () => {
      openView('room', created.room.id, created.room.title);
      loadList(currentProject, 'room');
    };
  });
}

$('project').addEventListener('change', () => selectProject(projects.find((item) => item.id === $('project').value)));
$('nav-toggle').addEventListener('click', () => setPanel('navigation', !$('workspace').classList.contains('show-navigation')));
$('review-toggle').addEventListener('click', () => setPanel('review', !$('workspace').classList.contains('show-review')));
$('new-project').addEventListener('click', newProject);
$('new-room').addEventListener('click', newRoom);
$('new-conversation').addEventListener('click', newConversation);
$('refresh-records').addEventListener('click', () => loadRecords(projectScope));
$('generate').addEventListener('click', generateDraft);
$('pause').addEventListener('click', pauseRoom);
$('goal').addEventListener('click', editGoal);
$('open-from-goal').addEventListener('click', openFromGoal);
$('dialog-form').addEventListener('submit', handleDialog);
$('dialog-cancel').addEventListener('click', () => $('dialog').close());
$('dialog').addEventListener('cancel', (event) => {
  if ($('dialog-submit').disabled) event.preventDefault();
});
$('send-form').addEventListener('submit', sendMessage);
$('message').addEventListener('input', checkMentionInput);
$('message').addEventListener('keydown', composerKey);
$('message').addEventListener('click', checkMentionInput);
$('message').addEventListener('blur', (event) => {
  if (!$('mention-options').contains(event.relatedTarget)) hideMentions();
});
$('mention').addEventListener('click', () => {
  const input = $('message');
  input.focus();
  const cursor = input.selectionStart;
  const current = input.value.slice(0, cursor).match(/@([^\s@]{0,2})$/u);
  if (current) showMentions(cursor - current[0].length, cursor, current[1]);
  else showMentions(cursor, input.selectionEnd);
});
window.addEventListener('pagehide', () => {
  clearTimeout(view?.reconnectTimer);
  closeStream(view);
});
window.addEventListener('pageshow', (event) => {
  if (event.persisted && view?.type === 'room') loadRoom(view, true);
});
window.addEventListener('offline', () => {
  if (view?.type !== 'room') return;
  clearTimeout(view.reconnectTimer);
  closeStream(view);
  view.streamStatus = 'reconnecting';
  renderStatus(view);
});
window.addEventListener('online', () => {
  if (view?.type === 'room' && !view.stream) connect(view);
});
openView(null, null);
loadMode();
loadProjects();
